package rest;

import io.quarkus.test.junit.QuarkusTest;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UploadResourceTest {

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
        user.authId = "upload-test-user";
        user.email = "upload-test@example.com";
        user.name = "Upload Test User";
        user.createdAt = LocalDateTime.now();
        user.lastLoginAt = LocalDateTime.now();
        user.persist();
        testToken = authService.createToken(user, "upload-test-token");
    }

    @Test
    void asyncStreamUpload() throws Exception {
        String releaseId = "rest-test-async-stream";
        byte[] pomContent = "<project/>".getBytes(StandardCharsets.UTF_8);
        byte[] jarContent = "fake-jar-bytes".getBytes(StandardCharsets.UTF_8);

        String pomPath = "io/quarkus/test/async-stream/1.0/stream-1.0.pom";
        String jarPath = "io/quarkus/test/async-stream/1.0/stream-1.0.jar";

        String manifest = manifestJson(releaseId,
                entry(pomPath, pomContent),
                entry(jarPath, jarContent));
        post("/api/v2/negotiate", "application/json", manifest);

        byte[] frames = buildBinaryFrames(pomPath, pomContent, jarPath, jarContent);
        String uploadBody = postBinary("/api/v2/upload-async?releaseId=" + releaseId, frames);
        assertThat(uploadBody).contains("\"received\":2");
        assertThat(uploadBody).contains("\"failed\":0");

        String commitBody = post("/api/v2/commit", "application/json",
                "{\"releaseId\":\"" + releaseId + "\"}");
        assertThat(commitBody).contains("\"success\":true");
        assertThat(commitBody).contains("\"missing\":[]");
    }

    @Test
    void asyncStreamRejectsChecksumMismatch() throws Exception {
        String releaseId = "rest-test-async-corrupt";
        byte[] realContent = "real-content".getBytes(StandardCharsets.UTF_8);
        byte[] corruptContent = "wrong-content".getBytes(StandardCharsets.UTF_8);
        String path = "io/quarkus/test/async-corrupt/1.0/corrupt-1.0.txt";

        String manifest = manifestJson(releaseId, entry(path, realContent));
        post("/api/v2/negotiate", "application/json", manifest);

        byte[] frames = buildBinaryFrames(path, corruptContent);
        String uploadBody = postBinary("/api/v2/upload-async?releaseId=" + releaseId, frames);
        assertThat(uploadBody).contains("\"received\":0");
        assertThat(uploadBody).contains("\"failed\":1");
    }

    @Test
    void asyncStreamManyFiles() throws Exception {
        String releaseId = "rest-test-async-many";
        int fileCount = 20;
        String[] paths = new String[fileCount];
        byte[][] contents = new byte[fileCount][];
        String[] entries = new String[fileCount];

        for (int i = 0; i < fileCount; i++) {
            contents[i] = ("content-" + i).getBytes(StandardCharsets.UTF_8);
            paths[i] = "io/quarkus/test/async-many/" + i + "/file-" + i + ".txt";
            entries[i] = entry(paths[i], contents[i]);
        }

        String manifest = manifestJson(releaseId, entries);
        post("/api/v2/negotiate", "application/json", manifest);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        for (int i = 0; i < fileCount; i++) {
            byte[] pathBytes = paths[i].getBytes(StandardCharsets.UTF_8);
            dos.writeShort(pathBytes.length);
            dos.write(pathBytes);
            dos.writeInt(contents[i].length);
            dos.write(contents[i]);
        }
        dos.flush();

        String uploadBody = postBinary("/api/v2/upload-async?releaseId=" + releaseId, baos.toByteArray());
        assertThat(uploadBody).contains("\"received\":20");
        assertThat(uploadBody).contains("\"failed\":0");

        String commitBody = post("/api/v2/commit", "application/json",
                "{\"releaseId\":\"" + releaseId + "\"}");
        assertThat(commitBody).contains("\"success\":true");
        assertThat(commitBody).contains("\"missing\":[]");
    }

    // --- resilience tests: server-side failures ---

    @Test
    void resilience_serverException25_async() throws Exception {
        resilience("exc25-async", 5, "exception", false);
    }

    @Test
    void resilience_serverException90_async() throws Exception {
        resilience("exc90-async", 18, "exception", false);
    }

    @Test
    void resilience_serverDrop_async() throws Exception {
        resilience("drop-async", 10, "drop", false);
    }

    // --- resilience tests: client-side disconnect ---

    @Test
    void resilience_clientDisconnect_async() throws Exception {
        resilience("client-async", 10, null, true);
    }

    // --- resilience infrastructure ---

    private void resilience(String label, int failAfter, String failMode,
            boolean clientSideFailure) throws Exception {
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
            sendWithClientDisconnect(releaseId, paths, contents, failAfter);
        } else {
            sendWithServerFailure(releaseId, paths, contents, failAfter, failMode);
        }

        Thread.sleep(100);

        String reNeg = post("/api/v2/negotiate", "application/json", manifest);
        assertThat(reNeg).contains("\"needAll\":false");
        assertThat(reNeg).contains("\"alreadyHave\":" + failAfter);

        List<String> needed = parseNeeded(reNeg);
        assertThat(needed).hasSize(fileCount - failAfter);

        // Upload remaining files
        String[] neededPaths = new String[needed.size()];
        byte[][] neededContents = new byte[needed.size()][];
        for (int n = 0; n < needed.size(); n++) {
            for (int i = 0; i < paths.length; i++) {
                if (paths[i].equals(needed.get(n))) {
                    neededPaths[n] = paths[i];
                    neededContents[n] = contents[i];
                    break;
                }
            }
        }
        byte[] frames = buildAllBinaryFrames(neededPaths, neededContents);
        postBinary("/api/v2/upload-async?releaseId=" + releaseId, frames);

        String commitBody = post("/api/v2/commit", "application/json",
                "{\"releaseId\":\"" + releaseId + "\"}");
        assertThat(commitBody).contains("\"success\":true");
        assertThat(commitBody).contains("\"missing\":[]");
    }

    private void sendWithServerFailure(String releaseId, String[] paths,
            byte[][] contents, int failAfter, String failMode) throws Exception {
        byte[] body = buildAllBinaryFrames(paths, contents);
        String url = "/api/v2/upload-async?releaseId=" + releaseId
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

    private void sendWithClientDisconnect(String releaseId, String[] paths,
            byte[][] contents, int completeFiles) throws Exception {
        byte[] partialBody = buildPartialBinaryFrames(paths, contents, completeFiles);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + testPort + "/api/v2/upload-async?releaseId=" + releaseId))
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

    // --- helpers ---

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

    private byte[] buildBinaryFrames(String path1, byte[] content1, String path2, byte[] content2) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        byte[] p1 = path1.getBytes(StandardCharsets.UTF_8);
        dos.writeShort(p1.length);
        dos.write(p1);
        dos.writeInt(content1.length);
        dos.write(content1);
        byte[] p2 = path2.getBytes(StandardCharsets.UTF_8);
        dos.writeShort(p2.length);
        dos.write(p2);
        dos.writeInt(content2.length);
        dos.write(content2);
        dos.flush();
        return baos.toByteArray();
    }

    private byte[] buildBinaryFrames(String path, byte[] content) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(baos);
        byte[] p = path.getBytes(StandardCharsets.UTF_8);
        dos.writeShort(p.length);
        dos.write(p);
        dos.writeInt(content.length);
        dos.write(content);
        dos.flush();
        return baos.toByteArray();
    }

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

    private String entry(String path, byte[] content) throws Exception {
        return String.format("{\"path\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}",
                path, content.length, sha256(content));
    }

    private String manifestJson(String releaseId, String... entries) {
        return "{\"releaseId\":\"" + releaseId + "\",\"entries\":["
                + String.join(",", entries) + "]}";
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

    @Test
    void asyncUpload_returns401_withoutAuth() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + testPort + "/api/v2/upload-async?releaseId=no-auth"))
                .header("Content-Type", "application/octet-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[0]))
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
