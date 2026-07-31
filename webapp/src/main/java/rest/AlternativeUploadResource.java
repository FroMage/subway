package rest;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.quarkus.arc.profile.IfBuildProfile;
import io.smallrye.common.annotation.Blocking;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;

import jakarta.inject.Inject;

import org.jboss.logging.Logger;

@IfBuildProfile("benchmarks")
@Path("/api")
public class AlternativeUploadResource {

    private static final Logger log = Logger.getLogger(AlternativeUploadResource.class);
    private static final Pattern MANIFEST_ENTRY = Pattern.compile(
            "\"path\"\\s*:\\s*\"([^\"]+)\".*?\"size\"\\s*:\\s*(\\d+).*?\"sha256\"\\s*:\\s*\"([^\"]+)\"");

    @Inject
    UploadState state;

    // --- v1: single-shot ZIP upload (buffered byte[] body) ---

    public record Stats(int files, long bytes, int modules, double seconds, String message) {
    }

    @POST
    @Path("/upload-zip")
    @Consumes(MediaType.APPLICATION_OCTET_STREAM)
    @Produces(MediaType.APPLICATION_JSON)
    public Stats uploadZip(@QueryParam("releaseId") String releaseId, byte[] body) throws IOException {
        Instant start = Instant.now();

        Map<String, UploadResource.ManifestInfo> manifest = new ConcurrentHashMap<>();
        int files = 0;
        long totalBytes = 0;
        int failed = 0;

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(body))) {
            ZipEntry ze;
            while ((ze = zis.getNextEntry()) != null) {
                if (ze.isDirectory()) {
                    continue;
                }
                if ("__manifest.json".equals(ze.getName())) {
                    String json = new String(zis.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    Matcher m = MANIFEST_ENTRY.matcher(json);
                    while (m.find()) {
                        manifest.put(m.group(1),
                                new UploadResource.ManifestInfo(m.group(1), Long.parseLong(m.group(2)), m.group(3)));
                    }
                    continue;
                }
                byte[] content = zis.readAllBytes();
                UploadResource.ManifestInfo expected = manifest.get(ze.getName());
                if (expected == null) {
                    failed++;
                    continue;
                }
                String actualSha256 = sha256(content);
                if (!actualSha256.equals(expected.sha256())) {
                    log.warnf("REST ZIP checksum mismatch for '%s'", ze.getName());
                    failed++;
                    continue;
                }
                files++;
                totalBytes += content.length;
            }
        }

        double seconds = Duration.between(start, Instant.now()).toMillis() / 1000.0;
        String msg = String.format("REST ZIP upload: %d files, %s in %.1fs (%d failed)",
                files, UploadResource.humanReadableSize(totalBytes), seconds, failed);
        log.info(msg);

        return new Stats(files, totalBytes, 0, seconds, msg);
    }

    // --- v2 streaming ZIP upload ---

    public record UploadResult(int received, int failed) {
    }

    @POST
    @Path("/v2/upload")
    @Blocking
    @Consumes(MediaType.APPLICATION_OCTET_STREAM)
    @Produces(MediaType.APPLICATION_JSON)
    public UploadResult v2Upload(@QueryParam("releaseId") String releaseId,
            @QueryParam("failAfter") Integer failAfter,
            @QueryParam("failMode") String failMode,
            @Context io.vertx.core.http.HttpServerRequest httpServerRequest,
            InputStream body) throws IOException {
        Map<String, UploadResource.ManifestInfo> manifest = state.getManifest(releaseId);
        if (manifest == null) {
            log.warnf("v2 upload: no manifest for release '%s'", releaseId);
            return new UploadResult(0, 0);
        }

        int received = 0;
        int failed = 0;

        try (ZipInputStream zis = new ZipInputStream(body)) {
            ZipEntry ze;
            while ((ze = zis.getNextEntry()) != null) {
                if (ze.isDirectory()) {
                    continue;
                }
                byte[] content = zis.readAllBytes();
                UploadResource.ManifestInfo expected = manifest.get(ze.getName());
                if (expected == null) {
                    log.warnf("v2 upload: unknown path '%s' in release '%s'", ze.getName(), releaseId);
                    failed++;
                    continue;
                }
                String actualSha256 = sha256(content);
                if (!actualSha256.equals(expected.sha256())) {
                    log.warnf("v2 upload: checksum mismatch for '%s'", ze.getName());
                    failed++;
                    continue;
                }
                state.recordReceived(releaseId, ze.getName(), content.length);
                received++;

                if (failAfter != null && received >= failAfter) {
                    if ("drop".equals(failMode)) {
                        httpServerRequest.connection().close();
                    }
                    throw new IOException("Injected failure after " + received + " files");
                }
            }
        }

        log.infof("v2 upload: release '%s', %d received, %d failed", releaseId, received, failed);
        return new UploadResult(received, failed);
    }

    // --- v2 binary frame upload ---

    @POST
    @Path("/v2/upload-binary")
    @Blocking
    @Consumes(MediaType.APPLICATION_OCTET_STREAM)
    @Produces(MediaType.APPLICATION_JSON)
    public UploadResult v2UploadBinary(@QueryParam("releaseId") String releaseId,
            @QueryParam("failAfter") Integer failAfter,
            @QueryParam("failMode") String failMode,
            @Context io.vertx.core.http.HttpServerRequest httpServerRequest,
            InputStream body) throws IOException {
        Map<String, UploadResource.ManifestInfo> manifest = state.getManifest(releaseId);
        if (manifest == null) {
            log.warnf("v2 upload-binary: no manifest for release '%s'", releaseId);
            return new UploadResult(0, 0);
        }

        int received = 0;
        int failed = 0;
        java.io.DataInputStream dis = new java.io.DataInputStream(body);

        try {
            while (true) {
                int pathLen;
                try {
                    pathLen = dis.readUnsignedShort();
                } catch (java.io.EOFException e) {
                    break;
                }
                byte[] pathBytes = dis.readNBytes(pathLen);
                String path = new String(pathBytes, java.nio.charset.StandardCharsets.UTF_8);
                int contentLen = dis.readInt();
                byte[] content = dis.readNBytes(contentLen);

                UploadResource.ManifestInfo expected = manifest.get(path);
                if (expected == null) {
                    log.warnf("v2 upload-binary: unknown path '%s'", path);
                    failed++;
                    continue;
                }
                String actualSha256 = sha256(content);
                if (!actualSha256.equals(expected.sha256())) {
                    log.warnf("v2 upload-binary: checksum mismatch for '%s'", path);
                    failed++;
                    continue;
                }
                state.recordReceived(releaseId, path, content.length);
                received++;

                if (failAfter != null && received >= failAfter) {
                    if ("drop".equals(failMode)) {
                        httpServerRequest.connection().close();
                    }
                    throw new IOException("Injected failure after " + received + " files");
                }
            }
        } finally {
            dis.close();
        }

        log.infof("v2 upload-binary: release '%s', %d received, %d failed", releaseId, received, failed);
        return new UploadResult(received, failed);
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
