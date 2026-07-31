package io.quarkus.subway;

import eu.maveniverse.maven.njord.shared.store.ArtifactStore;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.google.protobuf.ByteString;
import io.grpc.stub.StreamObserver;
import io.quarkus.subway.proto.ManifestEntry;
import io.quarkus.subway.proto.ModuleArtifact;
import io.quarkus.subway.proto.ModuleBundle;
import io.quarkus.subway.proto.SubwayServiceGrpc;
import io.quarkus.subway.proto.UploadStats;
import io.quarkus.subway.proto.ZipUploadRequest;

import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.metadata.Metadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Alternative upload benchmark methods that are NOT used by default.
 * These were the original ZIP-at-once, streaming ZIP, binary frame, and gRPC
 * upload strategies, superseded by the async Vert.x chunked approach.
 */
public class AlternativeBenchmarks {

    private static final Logger log = LoggerFactory.getLogger(AlternativeBenchmarks.class);

    static byte[] buildZip(ArtifactStore store, List<ManifestEntry> manifest) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("__manifest.json"));
            StringBuilder json = new StringBuilder("[");
            for (int i = 0; i < manifest.size(); i++) {
                ManifestEntry e = manifest.get(i);
                if (i > 0) json.append(",");
                json.append(String.format("{\"path\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}",
                        e.getPath(), e.getSize(), e.getSha256()));
            }
            json.append("]");
            zos.write(json.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zos.closeEntry();

            for (Artifact artifact : store.artifacts()) {
                String path = SubwayPublisher.artifactPath(artifact);
                try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                    zos.putNextEntry(new ZipEntry(path));
                    is.transferTo(zos);
                    zos.closeEntry();
                }
            }
            for (Metadata metadata : store.metadata()) {
                String path = SubwayPublisher.metadataPath(metadata);
                try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                    zos.putNextEntry(new ZipEntry(path));
                    is.transferTo(zos);
                    zos.closeEntry();
                }
            }
        }
        return baos.toByteArray();
    }

    static UploadStats benchmarkZipGrpc(SubwayServiceGrpc.SubwayServiceBlockingStub stub,
            String releaseId, List<ManifestEntry> manifest, byte[] zipBytes) {
        log.info("Subway benchmark: starting zip-grpc upload ({} bytes)", zipBytes.length);
        ZipUploadRequest request = ZipUploadRequest.newBuilder()
                .setReleaseId(releaseId)
                .setZipContent(ByteString.copyFrom(zipBytes))
                .addAllEntries(manifest)
                .build();
        try {
            return stub.withDeadlineAfter(120, TimeUnit.SECONDS).uploadZip(request);
        } catch (io.grpc.StatusRuntimeException e) {
            log.warn("Subway benchmark: zip-grpc failed: {}", e.getStatus());
            return UploadStats.newBuilder().setMessage("zip-grpc failed: " + e.getStatus()).setSeconds(-1).build();
        }
    }

    static UploadStats benchmarkZipRest(String releaseId, List<ManifestEntry> manifest,
            ArtifactStore store, byte[] zipBytes, String serverTarget) throws IOException {
        log.info("Subway benchmark: starting zip-rest upload ({} bytes)", zipBytes.length);
        try {
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://" + serverTarget + "/api/upload-zip?releaseId=" + releaseId))
                    .header("Content-Type", "application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(zipBytes))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Subway benchmark: REST upload failed with status {}: {}", response.statusCode(), response.body());
                return UploadStats.newBuilder().setMessage("REST failed: " + response.statusCode()).build();
            }
            String body = response.body();
            double seconds = parseJsonDouble(body, "seconds");
            int files = parseJsonInt(body, "files");
            long bytes = parseJsonLong(body, "bytes");
            String message = parseJsonString(body, "message");
            return UploadStats.newBuilder()
                    .setFiles(files).setBytes(bytes).setSeconds(seconds).setMessage(message)
                    .build();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("REST upload interrupted", e);
        }
    }

    static double benchmarkStreamingRest(String releaseId, ArtifactStore store,
            List<ManifestEntry> manifest, String serverTarget) throws IOException {
        log.info("Subway benchmark: starting streaming-rest upload");
        long startNanos = System.nanoTime();
        try {
            HttpClient client = HttpClient.newHttpClient();
            String baseUrl = "http://" + serverTarget;

            StringBuilder manifestJson = new StringBuilder("{\"releaseId\":\"").append(releaseId)
                    .append("\",\"entries\":[");
            for (int i = 0; i < manifest.size(); i++) {
                ManifestEntry e = manifest.get(i);
                if (i > 0) manifestJson.append(",");
                manifestJson.append(String.format(
                        "{\"path\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}",
                        e.getPath(), e.getSize(), e.getSha256()));
            }
            manifestJson.append("]}");

            HttpRequest negotiateReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v2/negotiate"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(manifestJson.toString()))
                    .build();
            HttpResponse<String> negotiateResp = client.send(negotiateReq,
                    HttpResponse.BodyHandlers.ofString());
            if (negotiateResp.statusCode() != 200) {
                log.warn("Streaming REST negotiate failed: {}", negotiateResp.body());
                return -1;
            }

            String neededJson = negotiateResp.body();
            Set<String> needed = parseNeeded(neededJson, manifest);
            log.info("Streaming REST: server needs {} files (needAll={})",
                    needed.size(), neededJson.contains("\"needAll\":true"));

            PipedInputStream pis = new PipedInputStream(1024 * 1024);
            PipedOutputStream pos = new PipedOutputStream(pis);
            AtomicReference<Throwable> writerError = new AtomicReference<>();

            Thread writer = new Thread(() -> {
                try (ZipOutputStream zos = new ZipOutputStream(pos)) {
                    zos.setMethod(ZipOutputStream.STORED);
                    for (Artifact artifact : store.artifacts()) {
                        String path = SubwayPublisher.artifactPath(artifact);
                        if (!needed.contains(path)) continue;
                        try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                            byte[] content = is.readAllBytes();
                            ZipEntry ze = new ZipEntry(path);
                            ze.setSize(content.length);
                            ze.setCompressedSize(content.length);
                            ze.setCrc(crc32(content));
                            zos.putNextEntry(ze);
                            zos.write(content);
                            zos.closeEntry();
                        }
                    }
                    for (Metadata metadata : store.metadata()) {
                        String path = SubwayPublisher.metadataPath(metadata);
                        if (!needed.contains(path)) continue;
                        try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                            byte[] content = is.readAllBytes();
                            ZipEntry ze = new ZipEntry(path);
                            ze.setSize(content.length);
                            ze.setCompressedSize(content.length);
                            ze.setCrc(crc32(content));
                            zos.putNextEntry(ze);
                            zos.write(content);
                            zos.closeEntry();
                        }
                    }
                } catch (IOException e) {
                    writerError.set(e);
                }
            });
            writer.start();

            HttpRequest uploadReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v2/upload?releaseId=" + releaseId))
                    .header("Content-Type", "application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofInputStream(() -> pis))
                    .build();
            HttpResponse<String> uploadResp = client.send(uploadReq, HttpResponse.BodyHandlers.ofString());

            writer.join();
            if (writerError.get() != null) throw new IOException("ZIP writer thread failed", writerError.get());
            if (uploadResp.statusCode() != 200) {
                log.warn("Streaming REST upload failed: {}", uploadResp.body());
                return -1;
            }
            log.info("Streaming REST upload response: {}", uploadResp.body());

            String commitJson = "{\"releaseId\":\"" + releaseId + "\"}";
            HttpRequest commitReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v2/commit"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(commitJson))
                    .build();
            HttpResponse<String> commitResp = client.send(commitReq, HttpResponse.BodyHandlers.ofString());

            double totalSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
            log.info("Streaming REST commit response: {} (total client time: {}s)",
                    commitResp.body(), String.format("%.1f", totalSeconds));
            return totalSeconds;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Streaming REST benchmark interrupted", e);
        }
    }

    static double benchmarkBinaryRest(String releaseId, ArtifactStore store,
            List<ManifestEntry> manifest, String serverTarget) throws IOException {
        log.info("Subway benchmark: starting binary-rest upload");
        long startNanos = System.nanoTime();
        try {
            HttpClient client = HttpClient.newHttpClient();
            String baseUrl = "http://" + serverTarget;

            StringBuilder manifestJson = new StringBuilder("{\"releaseId\":\"").append(releaseId)
                    .append("\",\"entries\":[");
            for (int i = 0; i < manifest.size(); i++) {
                ManifestEntry e = manifest.get(i);
                if (i > 0) manifestJson.append(",");
                manifestJson.append(String.format(
                        "{\"path\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}",
                        e.getPath(), e.getSize(), e.getSha256()));
            }
            manifestJson.append("]}");

            HttpRequest negotiateReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v2/negotiate"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(manifestJson.toString()))
                    .build();
            HttpResponse<String> negotiateResp = client.send(negotiateReq,
                    HttpResponse.BodyHandlers.ofString());
            if (negotiateResp.statusCode() != 200) {
                log.warn("Binary REST negotiate failed: {}", negotiateResp.body());
                return -1;
            }

            String neededJson = negotiateResp.body();
            Set<String> needed = parseNeeded(neededJson, manifest);
            log.info("Binary REST: server needs {} files", needed.size());

            PipedInputStream pis = new PipedInputStream(1024 * 1024);
            PipedOutputStream pos = new PipedOutputStream(pis);
            AtomicReference<Throwable> writerError = new AtomicReference<>();

            Thread writer = new Thread(() -> {
                try (DataOutputStream dos = new DataOutputStream(pos)) {
                    for (Artifact artifact : store.artifacts()) {
                        String path = SubwayPublisher.artifactPath(artifact);
                        if (!needed.contains(path)) continue;
                        try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                            byte[] pathBytes = path.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            byte[] content = is.readAllBytes();
                            dos.writeShort(pathBytes.length);
                            dos.write(pathBytes);
                            dos.writeInt(content.length);
                            dos.write(content);
                        }
                    }
                    for (Metadata metadata : store.metadata()) {
                        String path = SubwayPublisher.metadataPath(metadata);
                        if (!needed.contains(path)) continue;
                        try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                            byte[] pathBytes = path.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                            byte[] content = is.readAllBytes();
                            dos.writeShort(pathBytes.length);
                            dos.write(pathBytes);
                            dos.writeInt(content.length);
                            dos.write(content);
                        }
                    }
                } catch (IOException e) {
                    writerError.set(e);
                }
            });
            writer.start();

            HttpRequest uploadReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v2/upload-binary?releaseId=" + releaseId))
                    .header("Content-Type", "application/octet-stream")
                    .POST(HttpRequest.BodyPublishers.ofInputStream(() -> pis))
                    .build();
            HttpResponse<String> uploadResp = client.send(uploadReq, HttpResponse.BodyHandlers.ofString());

            writer.join();
            if (writerError.get() != null) throw new IOException("Binary writer thread failed", writerError.get());
            if (uploadResp.statusCode() != 200) {
                log.warn("Binary REST upload failed: {}", uploadResp.body());
                return -1;
            }
            log.info("Binary REST upload response: {}", uploadResp.body());

            String commitJson = "{\"releaseId\":\"" + releaseId + "\"}";
            HttpRequest commitReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v2/commit"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(commitJson))
                    .build();
            HttpResponse<String> commitResp = client.send(commitReq, HttpResponse.BodyHandlers.ofString());

            double totalSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
            log.info("Binary REST commit response: {} (total client time: {}s)",
                    commitResp.body(), String.format("%.1f", totalSeconds));
            return totalSeconds;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Binary REST benchmark interrupted", e);
        }
    }

    static UploadStats benchmarkModules(SubwayServiceGrpc.SubwayServiceStub stub,
            ArtifactStore store, String releaseId) throws IOException {
        log.info("Subway benchmark: starting per-module upload");

        Map<String, List<ModuleArtifact>> modules = new LinkedHashMap<>();

        for (Artifact artifact : store.artifacts()) {
            String path = SubwayPublisher.artifactPath(artifact);
            String moduleId = artifact.getGroupId() + ":" + artifact.getArtifactId() + ":" + artifact.getVersion();
            try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                byte[] content = is.readAllBytes();
                modules.computeIfAbsent(moduleId, k -> new ArrayList<>())
                        .add(ModuleArtifact.newBuilder()
                                .setPath(path)
                                .setContent(ByteString.copyFrom(content))
                                .setSha256(SubwayPublisher.sha256Hex(content))
                                .build());
            }
        }

        for (Metadata metadata : store.metadata()) {
            String path = SubwayPublisher.metadataPath(metadata);
            String moduleId = metadata.getGroupId() + ":" +
                    (metadata.getArtifactId() != null ? metadata.getArtifactId() : "") + ":" +
                    (metadata.getVersion() != null ? metadata.getVersion() : "");
            try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                byte[] content = is.readAllBytes();
                modules.computeIfAbsent(moduleId, k -> new ArrayList<>())
                        .add(ModuleArtifact.newBuilder()
                                .setPath(path)
                                .setContent(ByteString.copyFrom(content))
                                .setSha256(SubwayPublisher.sha256Hex(content))
                                .build());
            }
        }

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<UploadStats> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();

        StreamObserver<ModuleBundle> requestObserver = stub.uploadModules(new StreamObserver<>() {
            @Override public void onNext(UploadStats stats) { result.set(stats); }
            @Override public void onError(Throwable t) { error.set(t); latch.countDown(); }
            @Override public void onCompleted() { latch.countDown(); }
        });

        for (Map.Entry<String, List<ModuleArtifact>> entry : modules.entrySet()) {
            requestObserver.onNext(ModuleBundle.newBuilder()
                    .setReleaseId(releaseId)
                    .setModuleId(entry.getKey())
                    .addAllArtifacts(entry.getValue())
                    .build());
        }
        requestObserver.onCompleted();

        try {
            if (!latch.await(30, TimeUnit.MINUTES)) throw new IOException("Module upload timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Module upload interrupted", e);
        }

        if (error.get() != null) throw new IOException("Module upload failed", error.get());
        return result.get();
    }

    private static Set<String> parseNeeded(String neededJson, List<ManifestEntry> manifest) {
        Set<String> needed = new HashSet<>();
        if (neededJson.contains("\"needAll\":true")) {
            for (ManifestEntry e : manifest) {
                needed.add(e.getPath());
            }
        } else {
            int idx = neededJson.indexOf("\"needed\"");
            if (idx >= 0) {
                int arrStart = neededJson.indexOf("[", idx);
                int arrEnd = neededJson.indexOf("]", arrStart);
                if (arrStart >= 0 && arrEnd >= 0) {
                    String arr = neededJson.substring(arrStart + 1, arrEnd);
                    for (String part : arr.split(",")) {
                        String trimmed = part.trim();
                        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                            needed.add(trimmed.substring(1, trimmed.length() - 1));
                        }
                    }
                }
            }
        }
        return needed;
    }

    private static long crc32(byte[] data) {
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(data);
        return crc.getValue();
    }

    private static double parseJsonDouble(String json, String key) {
        String search = "\"" + key + "\":";
        int idx = json.indexOf(search);
        if (idx < 0) return 0;
        int start = idx + search.length();
        int end = json.indexOf(",", start);
        if (end < 0) end = json.indexOf("}", start);
        return Double.parseDouble(json.substring(start, end).trim());
    }

    private static int parseJsonInt(String json, String key) {
        return (int) parseJsonDouble(json, key);
    }

    private static long parseJsonLong(String json, String key) {
        return (long) parseJsonDouble(json, key);
    }

    private static String parseJsonString(String json, String key) {
        String search = "\"" + key + "\":\"";
        int idx = json.indexOf(search);
        if (idx < 0) return "";
        int start = idx + search.length();
        int end = json.indexOf("\"", start);
        return json.substring(start, end);
    }
}
