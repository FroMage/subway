package rest;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import model.User;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import util.PATAuthService;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

@QuarkusTest
@TestProfile(AlternativeUploadTest.BenchmarksProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AlternativeUploadTest {

    public static class BenchmarksProfile implements QuarkusTestProfile {
        @Override
        public String getConfigProfile() {
            return "benchmarks";
        }
    }

    @ConfigProperty(name = "quarkus.http.test-port")
    int testPort;

    @Inject
    PATAuthService authService;

    private final HttpClient client = HttpClient.newHttpClient();
    private String testToken;

    @BeforeAll
    @Transactional
    void setupTestUser() {
        User user = new User();
        user.tenantId = "test";
        user.authId = "alt-upload-test-user";
        user.email = "alt-upload-test@example.com";
        user.name = "Alt Upload Test User";
        user.createdAt = LocalDateTime.now();
        user.lastLoginAt = LocalDateTime.now();
        user.persist();
        testToken = authService.createToken(user, "alt-upload-test-token");
    }

    // --- v1 ZIP upload test ---

    @Test
    void v1ZipUploadStillWorks() throws Exception {
        byte[] content = "test-data".getBytes(StandardCharsets.UTF_8);
        String path = "io/quarkus/test/v1/1.0/v1-1.0.txt";

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("__manifest.json"));
            String json = String.format("[{\"path\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}]",
                    path, content.length, sha256(content));
            zos.write(json.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry(path));
            zos.write(content);
            zos.closeEntry();
        }

        String body = postBinary("/api/upload-zip?releaseId=v1-test-alt", baos.toByteArray());
        assertThat(body).contains("\"files\":1");
        assertThat(body).contains("0 failed");
    }

    // --- v2 streaming ZIP protocol tests ---

    @Test
    void fullStreamingProtocol() throws Exception {
        String releaseId = "alt-rest-test-full";
        byte[] pomContent = "<project/>".getBytes(StandardCharsets.UTF_8);
        byte[] jarContent = "fake-jar-bytes".getBytes(StandardCharsets.UTF_8);

        String pomPath = "io/quarkus/test/sample/1.0/sample-1.0.pom";
        String jarPath = "io/quarkus/test/sample/1.0/sample-1.0.jar";

        String manifest = manifestJson(releaseId,
                entry(pomPath, pomContent),
                entry(jarPath, jarContent));

        String negotiateBody = post("/api/v2/negotiate", "application/json", manifest);
        assertThat(negotiateBody).contains("\"needAll\":true");
        assertThat(negotiateBody).contains("\"alreadyHave\":0");

        byte[] zip = buildZip(
                new ZipFileEntry(pomPath, pomContent),
                new ZipFileEntry(jarPath, jarContent));

        String uploadBody = postBinary("/api/v2/upload?releaseId=" + releaseId, zip);
        assertThat(uploadBody).contains("\"received\":2");
        assertThat(uploadBody).contains("\"failed\":0");

        String commitBody = post("/api/v2/commit", "application/json",
                "{\"releaseId\":\"" + releaseId + "\"}");
        assertThat(commitBody).contains("\"success\":true");
        assertThat(commitBody).contains("\"missing\":[]");
    }

    @Test
    void negotiateReturnNothingNeededAfterFullUpload() throws Exception {
        String releaseId = "alt-rest-test-renegotiate";
        byte[] content = "hello".getBytes(StandardCharsets.UTF_8);
        String path = "io/quarkus/test/renego/1.0/renego-1.0.txt";

        String manifest = manifestJson(releaseId, entry(path, content));

        String firstNeg = post("/api/v2/negotiate", "application/json", manifest);
        assertThat(firstNeg).contains("\"needAll\":true");

        byte[] zip = buildZip(new ZipFileEntry(path, content));
        postBinary("/api/v2/upload?releaseId=" + releaseId, zip);

        String secondNeg = post("/api/v2/negotiate", "application/json", manifest);
        assertThat(secondNeg).contains("\"needAll\":false");
        assertThat(secondNeg).contains("\"needed\":[]");
        assertThat(secondNeg).contains("\"alreadyHave\":1");
    }

    @Test
    void commitFailsWhenFilesMissing() throws Exception {
        String releaseId = "alt-rest-test-missing";
        byte[] pomContent = "<project/>".getBytes(StandardCharsets.UTF_8);

        String pomPath = "io/quarkus/test/missing/1.0/missing-1.0.pom";
        String jarPath = "io/quarkus/test/missing/1.0/missing-1.0.jar";

        String manifest = manifestJson(releaseId,
                entry(pomPath, pomContent),
                entry(jarPath, "fake-jar".getBytes(StandardCharsets.UTF_8)));

        post("/api/v2/negotiate", "application/json", manifest);

        byte[] zip = buildZip(new ZipFileEntry(pomPath, pomContent));
        postBinary("/api/v2/upload?releaseId=" + releaseId, zip);

        String commitBody = post("/api/v2/commit", "application/json",
                "{\"releaseId\":\"" + releaseId + "\"}");
        assertThat(commitBody).contains("\"success\":false");
        assertThat(commitBody).contains(jarPath);
    }

    @Test
    void retryAfterPartialUpload() throws Exception {
        String releaseId = "alt-rest-test-retry";
        byte[] pomContent = "<project/>".getBytes(StandardCharsets.UTF_8);
        byte[] jarContent = "jar-bytes-here".getBytes(StandardCharsets.UTF_8);

        String pomPath = "io/quarkus/test/retry/1.0/retry-1.0.pom";
        String jarPath = "io/quarkus/test/retry/1.0/retry-1.0.jar";

        String manifest = manifestJson(releaseId,
                entry(pomPath, pomContent),
                entry(jarPath, jarContent));

        String firstNeg = post("/api/v2/negotiate", "application/json", manifest);
        assertThat(firstNeg).contains("\"needAll\":true");

        byte[] partialZip = buildZip(new ZipFileEntry(pomPath, pomContent));
        postBinary("/api/v2/upload?releaseId=" + releaseId, partialZip);

        String reNegBody = post("/api/v2/negotiate", "application/json", manifest);
        assertThat(reNegBody).contains("\"needAll\":false");
        assertThat(reNegBody).contains(jarPath);
        assertThat(reNegBody).doesNotContain(pomPath);
        assertThat(reNegBody).contains("\"alreadyHave\":1");

        byte[] remainingZip = buildZip(new ZipFileEntry(jarPath, jarContent));
        String uploadBody = postBinary("/api/v2/upload?releaseId=" + releaseId, remainingZip);
        assertThat(uploadBody).contains("\"received\":1");

        String commitBody = post("/api/v2/commit", "application/json",
                "{\"releaseId\":\"" + releaseId + "\"}");
        assertThat(commitBody).contains("\"success\":true");
    }

    @Test
    void uploadRejectsCorruptedFile() throws Exception {
        String releaseId = "alt-rest-test-corrupt";
        byte[] realContent = "real-content".getBytes(StandardCharsets.UTF_8);
        byte[] corruptContent = "wrong-content".getBytes(StandardCharsets.UTF_8);

        String path = "io/quarkus/test/corrupt/1.0/corrupt-1.0.txt";

        String manifest = manifestJson(releaseId, entry(path, realContent));
        post("/api/v2/negotiate", "application/json", manifest);

        byte[] zip = buildZip(new ZipFileEntry(path, corruptContent));
        String uploadBody = postBinary("/api/v2/upload?releaseId=" + releaseId, zip);
        assertThat(uploadBody).contains("\"received\":0");
        assertThat(uploadBody).contains("\"failed\":1");

        String commitBody = post("/api/v2/commit", "application/json",
                "{\"releaseId\":\"" + releaseId + "\"}");
        assertThat(commitBody).contains("\"success\":false");
        assertThat(commitBody).contains(path);
    }

    // --- resilience tests: streaming ZIP ---

    @Test
    void resilience_serverException25_streaming() throws Exception {
        resilience("alt-exc25-stream", "/api/v2/upload", UploadFormat.ZIP, 5, "exception", false);
    }

    @Test
    void resilience_serverException90_streaming() throws Exception {
        resilience("alt-exc90-stream", "/api/v2/upload", UploadFormat.ZIP, 18, "exception", false);
    }

    @Test
    void resilience_serverDrop_streaming() throws Exception {
        resilience("alt-drop-stream", "/api/v2/upload", UploadFormat.ZIP, 10, "drop", false);
    }

    // --- resilience tests: binary frames ---

    @Test
    void resilience_serverException25_binary() throws Exception {
        resilience("alt-exc25-binary", "/api/v2/upload-binary", UploadFormat.BINARY, 5, "exception", false);
    }

    @Test
    void resilience_serverException90_binary() throws Exception {
        resilience("alt-exc90-binary", "/api/v2/upload-binary", UploadFormat.BINARY, 18, "exception", false);
    }

    @Test
    void resilience_serverDrop_binary() throws Exception {
        resilience("alt-drop-binary", "/api/v2/upload-binary", UploadFormat.BINARY, 10, "drop", false);
    }

    // --- resilience tests: client disconnect ---

    @Test
    void resilience_clientDisconnect_streaming() throws Exception {
        resilience("alt-client-stream", "/api/v2/upload", UploadFormat.ZIP, 10, null, true);
    }

    @Test
    void resilience_clientDisconnect_binary() throws Exception {
        resilience("alt-client-binary", "/api/v2/upload-binary", UploadFormat.BINARY, 10, null, true);
    }

    // --- resilience infrastructure ---

    enum UploadFormat { ZIP, BINARY }

    private void resilience(String label, String endpoint, UploadFormat format,
            int failAfter, String failMode, boolean clientSideFailure) throws Exception {
        String releaseId = "resil-" + label;
        int fileCount = 20;

        String[] paths = new String[fileCount];
        byte[][] contents = new byte[fileCount][];
        String[] entries = new String[fileCount];

        for (int i = 0; i < fileCount; i++) {
            contents[i] = ("resilience-content-" + i + "-" + releaseId).getBytes(StandardCharsets.UTF_8);
            paths[i] = "io/quarkus/test/" + releaseId + "/" + i + "/file-" + i + ".txt";
            entries[i] = entry(paths[i], contents[i]);
        }

        String manifest = manifestJson(releaseId, entries);
        String firstNeg = post("/api/v2/negotiate", "application/json", manifest);
        assertThat(firstNeg).contains("\"needAll\":true");

        if (clientSideFailure) {
            sendWithClientDisconnect(endpoint, releaseId, paths, contents, format, failAfter);
        } else {
            sendWithServerFailure(endpoint, releaseId, paths, contents, format, failAfter, failMode);
        }

        Thread.sleep(100);

        String reNeg = post("/api/v2/negotiate", "application/json", manifest);
        assertThat(reNeg).contains("\"needAll\":false");
        assertThat(reNeg).contains("\"alreadyHave\":" + failAfter);

        List<String> needed = parseNeeded(reNeg);
        assertThat(needed).hasSize(fileCount - failAfter);

        uploadNeeded(endpoint, releaseId, paths, contents, format, needed);

        String commitBody = post("/api/v2/commit", "application/json",
                "{\"releaseId\":\"" + releaseId + "\"}");
        assertThat(commitBody).contains("\"success\":true");
        assertThat(commitBody).contains("\"missing\":[]");
    }

    private void sendWithServerFailure(String endpoint, String releaseId,
            String[] paths, byte[][] contents, UploadFormat format,
            int failAfter, String failMode) throws Exception {
        byte[] body = buildFullBody(paths, contents, format);
        String url = endpoint + "?releaseId=" + releaseId
                + "&failAfter=" + failAfter + "&failMode=" + failMode;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + testPort + url))
                .header("Content-Type", "application/octet-stream")
                .header("Authorization", "Bearer " + testToken)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

        try {
            HttpResponse<String> resp = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(resp.statusCode()).isIn(200, 500);
        } catch (IOException e) {
            // Expected for "drop" mode
        }
    }

    private void sendWithClientDisconnect(String endpoint, String releaseId,
            String[] paths, byte[][] contents, UploadFormat format,
            int completeFiles) throws Exception {
        byte[] partialBody;
        if (format == UploadFormat.ZIP) {
            partialBody = buildPartialZip(paths, contents, completeFiles);
        } else {
            partialBody = buildPartialBinaryFrames(paths, contents, completeFiles);
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + testPort + endpoint + "?releaseId=" + releaseId))
                .header("Content-Type", "application/octet-stream")
                .header("Authorization", "Bearer " + testToken)
                .POST(HttpRequest.BodyPublishers.ofByteArray(partialBody))
                .build();

        try {
            client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            // Expected if server closes connection
        }
    }

    private byte[] buildFullBody(String[] paths, byte[][] contents, UploadFormat format) throws Exception {
        if (format == UploadFormat.ZIP) {
            ZipFileEntry[] zipEntries = new ZipFileEntry[paths.length];
            for (int i = 0; i < paths.length; i++) {
                zipEntries[i] = new ZipFileEntry(paths[i], contents[i]);
            }
            return buildZip(zipEntries);
        } else {
            return buildAllBinaryFrames(paths, contents);
        }
    }

    private byte[] buildAllBinaryFrames(String[] paths, byte[][] contents) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        for (int i = 0; i < paths.length; i++) {
            byte[] pathBytes = paths[i].getBytes(StandardCharsets.UTF_8);
            dos.writeShort(pathBytes.length);
            dos.write(pathBytes);
            dos.writeInt(contents[i].length);
            dos.write(contents[i]);
        }
        dos.flush();
        return baos.toByteArray();
    }

    private byte[] buildPartialBinaryFrames(String[] paths, byte[][] contents,
            int completeFiles) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        for (int i = 0; i < completeFiles; i++) {
            byte[] pathBytes = paths[i].getBytes(StandardCharsets.UTF_8);
            dos.writeShort(pathBytes.length);
            dos.write(pathBytes);
            dos.writeInt(contents[i].length);
            dos.write(contents[i]);
        }
        dos.writeShort(42);
        dos.flush();
        return baos.toByteArray();
    }

    private byte[] buildPartialZip(String[] paths, byte[][] contents,
            int completeEntries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(baos);
        for (int i = 0; i < completeEntries; i++) {
            zos.putNextEntry(new ZipEntry(paths[i]));
            zos.write(contents[i]);
            zos.closeEntry();
        }
        zos.flush();
        baos.write(new byte[] { 'P', 'K', 3, 4, 0, 0, 0, 0 });
        return baos.toByteArray();
    }

    private void uploadNeeded(String endpoint, String releaseId,
            String[] paths, byte[][] contents, UploadFormat format,
            List<String> needed) throws Exception {
        if (format == UploadFormat.ZIP) {
            List<ZipFileEntry> zipEntries = new ArrayList<>();
            for (String neededPath : needed) {
                for (int i = 0; i < paths.length; i++) {
                    if (paths[i].equals(neededPath)) {
                        zipEntries.add(new ZipFileEntry(paths[i], contents[i]));
                        break;
                    }
                }
            }
            byte[] zip = buildZip(zipEntries.toArray(new ZipFileEntry[0]));
            postBinary(endpoint + "?releaseId=" + releaseId, zip);
        } else {
            List<Integer> indices = new ArrayList<>();
            for (String neededPath : needed) {
                for (int i = 0; i < paths.length; i++) {
                    if (paths[i].equals(neededPath)) {
                        indices.add(i);
                        break;
                    }
                }
            }
            String[] neededPaths = new String[indices.size()];
            byte[][] neededContents = new byte[indices.size()][];
            for (int i = 0; i < indices.size(); i++) {
                neededPaths[i] = paths[indices.get(i)];
                neededContents[i] = contents[indices.get(i)];
            }
            byte[] frames = buildAllBinaryFrames(neededPaths, neededContents);
            postBinary(endpoint + "?releaseId=" + releaseId, frames);
        }
    }

    // --- helpers ---

    private static final Pattern NEEDED_PATTERN = Pattern.compile("\"needed\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern PATH_PATTERN = Pattern.compile("\"([^\"]+)\"");

    private List<String> parseNeeded(String negotiateResponse) {
        Matcher m = NEEDED_PATTERN.matcher(negotiateResponse);
        assertThat(m.find()).isTrue();
        String neededArray = m.group(1);
        List<String> result = new ArrayList<>();
        Matcher pm = PATH_PATTERN.matcher(neededArray);
        while (pm.find()) {
            result.add(pm.group(1));
        }
        return result;
    }

    private record ZipFileEntry(String path, byte[] content) {
    }

    private String entry(String path, byte[] content) throws Exception {
        return String.format("{\"path\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}",
                path, content.length, sha256(content));
    }

    private String manifestJson(String releaseId, String... entries) {
        return "{\"releaseId\":\"" + releaseId + "\",\"entries\":["
                + String.join(",", entries) + "]}";
    }

    private byte[] buildZip(ZipFileEntry... entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (ZipFileEntry entry : entries) {
                zos.putNextEntry(new ZipEntry(entry.path()));
                zos.write(entry.content());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    // --- auth tests ---

    @Test
    void negotiate_returns401_withoutAuth() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + testPort + "/api/v2/negotiate"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"releaseId\":\"no-auth\",\"entries\":[]}"))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void negotiate_returns401_withInvalidToken() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + testPort + "/api/v2/negotiate"))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer sbwy_0000000000000000000000000000000000000000000000000000000000000000")
                .POST(HttpRequest.BodyPublishers.ofString("{\"releaseId\":\"bad-auth\",\"entries\":[]}"))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(401);
    }

    // --- helpers ---

    private String post(String path, String contentType, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + testPort + path))
                .header("Content-Type", contentType)
                .header("Authorization", "Bearer " + testToken)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private String postBinary(String path, byte[] body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + testPort + path))
                .header("Content-Type", "application/octet-stream")
                .header("Authorization", "Bearer " + testToken)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
