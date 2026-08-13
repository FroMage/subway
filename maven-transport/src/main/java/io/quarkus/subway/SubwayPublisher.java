package io.quarkus.subway;

import eu.maveniverse.maven.njord.shared.Session;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisherSupport;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStoreRequirements;
import eu.maveniverse.maven.njord.shared.store.ArtifactStore;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.stub.StreamObserver;
import io.quarkus.subway.proto.CommitRequest;
import io.quarkus.subway.proto.CommitResponse;
import io.quarkus.subway.proto.FileEntry;
import io.quarkus.subway.proto.ManifestEntry;
import io.quarkus.subway.proto.NegotiateRequest;
import io.quarkus.subway.proto.NegotiateResponse;
import io.quarkus.subway.proto.SubwayServiceGrpc;
import io.quarkus.subway.proto.UploadResponse;

import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.metadata.Metadata;
import org.eclipse.aether.repository.RemoteRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SubwayPublisher extends ArtifactStorePublisherSupport {

    private static final Logger log = LoggerFactory.getLogger(SubwayPublisher.class);

    private final SubwayPublisherConfig config;

    public SubwayPublisher(
            Session session,
            RepositorySystem repositorySystem,
            RemoteRepository targetRelease,
            ArtifactStoreRequirements requirements,
            SubwayPublisherConfig config) {
        super(session, repositorySystem,
                SubwayPublisherFactory.NAME, "Subway gRPC publisher with negotiate/upload/commit",
                targetRelease, null, targetRelease, null,
                requirements);
        this.config = config;
    }

    @Override
    protected void doPublish(ArtifactStore store) throws IOException {
        String releaseId = store.name();
        List<ManifestEntry> manifest = buildManifest(store);
        log.info("Subway: publishing {} artifacts for release '{}'", manifest.size(), releaseId);

        if (config.benchmarks()) {
            publishGrpc(store, releaseId, manifest);

            String benchId = releaseId + "-" + System.currentTimeMillis();
            double asyncRestSeconds = publishAsyncRest(benchId + "-async", store, manifest);
            log.info("Subway benchmark: async-rest={}s ({} files)",
                    String.format("%.1f", asyncRestSeconds), manifest.size());
        } else {
            publishAsyncRest(releaseId, store, manifest);
            log.info("Subway: release '{}' published successfully", releaseId);
        }
    }

    private void publishGrpc(ArtifactStore store, String releaseId,
            List<ManifestEntry> manifest) throws IOException {
        ManagedChannel channel = ManagedChannelBuilder
                .forTarget(config.serverTarget())
                .usePlaintext()
                .maxInboundMessageSize(256 * 1024 * 1024)
                .build();

        try {
            SubwayServiceGrpc.SubwayServiceBlockingStub blockingStub =
                    SubwayServiceGrpc.newBlockingStub(channel);
            SubwayServiceGrpc.SubwayServiceStub asyncStub =
                    SubwayServiceGrpc.newStub(channel);

            List<String> needed = negotiate(blockingStub, releaseId, manifest);
            log.info("Subway: server needs {} of {} artifacts", needed.size(), manifest.size());

            while (!needed.isEmpty()) {
                streamUpload(asyncStub, store, releaseId, needed);
                List<String> stillNeeded = negotiate(blockingStub, releaseId, manifest);
                if (stillNeeded.size() >= needed.size()) {
                    throw new PublishFailedException(
                            "Upload made no progress: server still needs " + stillNeeded.size() + " artifacts");
                }
                needed = stillNeeded;
                if (!needed.isEmpty()) {
                    log.info("Subway: {} artifacts still needed, retrying", needed.size());
                }
            }

            commit(blockingStub, releaseId);
            log.info("Subway: release '{}' published successfully via gRPC", releaseId);
        } finally {
            channel.shutdown();
            try {
                channel.awaitTermination(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                channel.shutdownNow();
            }
        }
    }

    private List<ManifestEntry> buildManifest(ArtifactStore store) throws IOException {
        List<ManifestEntry> entries = new ArrayList<>();

        for (Artifact artifact : store.artifacts()) {
            try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                byte[] content = is.readAllBytes();
                entries.add(ManifestEntry.newBuilder()
                        .setPath(artifactPath(artifact))
                        .setSize(content.length)
                        .setSha256(sha256Hex(content))
                        .build());
            }
        }

        for (Metadata metadata : store.metadata()) {
            try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                byte[] content = is.readAllBytes();
                entries.add(ManifestEntry.newBuilder()
                        .setPath(metadataPath(metadata))
                        .setSize(content.length)
                        .setSha256(sha256Hex(content))
                        .build());
            }
        }

        return entries;
    }

    private List<String> negotiate(SubwayServiceGrpc.SubwayServiceBlockingStub stub,
            String releaseId, List<ManifestEntry> manifest) {
        NegotiateRequest request = NegotiateRequest.newBuilder()
                .setReleaseId(releaseId)
                .addAllEntries(manifest)
                .build();

        NegotiateResponse response = stub.negotiate(request);
        if (response.getNeedAll()) {
            return manifest.stream().map(ManifestEntry::getPath).toList();
        }
        return response.getNeededList();
    }

    private void streamUpload(SubwayServiceGrpc.SubwayServiceStub stub,
            ArtifactStore store, String releaseId, List<String> needed) throws IOException {
        Set<String> neededSet = new HashSet<>(needed);
        CountDownLatch finishLatch = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();

        StreamObserver<UploadResponse> responseObserver = new StreamObserver<>() {
            @Override
            public void onNext(UploadResponse response) {
                log.info("Subway: server received {} files, {} failed",
                        response.getReceived(), response.getFailed());
            }

            @Override
            public void onError(Throwable t) {
                error.set(t);
                finishLatch.countDown();
            }

            @Override
            public void onCompleted() {
                finishLatch.countDown();
            }
        };

        StreamObserver<FileEntry> requestObserver = stub.streamUpload(responseObserver);

        try {
            for (Artifact artifact : store.artifacts()) {
                String path = artifactPath(artifact);
                if (!neededSet.contains(path)) {
                    continue;
                }
                try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                    requestObserver.onNext(FileEntry.newBuilder()
                            .setReleaseId(releaseId)
                            .setPath(path)
                            .setContent(ByteString.readFrom(is))
                            .build());
                }
            }

            for (Metadata metadata : store.metadata()) {
                String path = metadataPath(metadata);
                if (!neededSet.contains(path)) {
                    continue;
                }
                try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                    requestObserver.onNext(FileEntry.newBuilder()
                            .setReleaseId(releaseId)
                            .setPath(path)
                            .setContent(ByteString.readFrom(is))
                            .build());
                }
            }

            requestObserver.onCompleted();
        } catch (RuntimeException e) {
            requestObserver.onError(e);
            throw new IOException("Failed during stream upload", e);
        }

        try {
            if (!finishLatch.await(30, TimeUnit.MINUTES)) {
                throw new IOException("Stream upload timed out after 30 minutes");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during stream upload", e);
        }

        if (error.get() != null) {
            throw new IOException("Stream upload failed", error.get());
        }
    }

    private void commit(SubwayServiceGrpc.SubwayServiceBlockingStub stub,
            String releaseId) throws IOException {
        CommitResponse response = stub.commit(
                CommitRequest.newBuilder().setReleaseId(releaseId).build());

        if (!response.getSuccess()) {
            if (!response.getMissingList().isEmpty()) {
                throw new PublishFailedException(
                        "Commit failed: " + response.getMessage()
                                + " — missing: " + response.getMissingList());
            }
            throw new PublishFailedException("Commit failed: " + response.getMessage());
        }
    }

    private double publishAsyncRest(String releaseId, ArtifactStore store,
            List<ManifestEntry> manifest) throws IOException {
        long startNanos = System.nanoTime();
        try {
            HttpClient client = HttpClient.newHttpClient();
            String baseUrl = "http://" + config.serverTarget();
            String manifestJson = buildManifestJson(releaseId, manifest);

            Set<String> needed = restNegotiate(client, baseUrl, manifestJson, manifest);
            log.info("Subway: server needs {} of {} artifacts", needed.size(), manifest.size());

            String[] hostPort = config.serverTarget().split(":");
            String host = hostPort[0];
            int port = hostPort.length > 1 ? Integer.parseInt(hostPort[1]) : 80;

            while (!needed.isEmpty()) {
                restUpload(store, host, port, releaseId, needed);

                Set<String> stillNeeded = restNegotiate(client, baseUrl, manifestJson, manifest);
                if (stillNeeded.size() >= needed.size()) {
                    throw new PublishFailedException(
                            "Upload made no progress: server still needs " + stillNeeded.size() + " artifacts");
                }
                needed = stillNeeded;
                if (!needed.isEmpty()) {
                    log.info("Subway: {} artifacts still needed, retrying", needed.size());
                }
            }

            restCommit(client, baseUrl, releaseId);

            return (System.nanoTime() - startNanos) / 1_000_000_000.0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Subway publish interrupted", e);
        }
    }

    private String buildManifestJson(String releaseId, List<ManifestEntry> manifest) {
        StringBuilder json = new StringBuilder("{\"releaseId\":\"").append(releaseId)
                .append("\",\"entries\":[");
        for (int i = 0; i < manifest.size(); i++) {
            ManifestEntry e = manifest.get(i);
            if (i > 0) json.append(",");
            json.append(String.format(
                    "{\"path\":\"%s\",\"size\":%d,\"sha256\":\"%s\"}",
                    e.getPath(), e.getSize(), e.getSha256()));
        }
        json.append("]}");
        return json.toString();
    }

    private HttpRequest.Builder authenticatedRequest(URI uri) {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(uri);
        if (config.token() != null) {
            builder.header("Authorization", "Bearer " + config.token());
        }
        return builder;
    }

    private Set<String> restNegotiate(HttpClient client, String baseUrl,
            String manifestJson, List<ManifestEntry> manifest)
            throws IOException, InterruptedException {
        HttpRequest req = authenticatedRequest(URI.create(baseUrl + "/api/v2/negotiate"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(manifestJson))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new PublishFailedException("Negotiate failed (HTTP " + resp.statusCode() + "): " + resp.body());
        }

        String body = resp.body();
        Set<String> needed = new HashSet<>();
        if (body.contains("\"needAll\":true")) {
            for (ManifestEntry e : manifest) {
                needed.add(e.getPath());
            }
        } else {
            int idx = body.indexOf("\"needed\"");
            if (idx >= 0) {
                int arrStart = body.indexOf("[", idx);
                int arrEnd = body.indexOf("]", arrStart);
                if (arrStart >= 0 && arrEnd >= 0) {
                    String arr = body.substring(arrStart + 1, arrEnd);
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

    private void restUpload(ArtifactStore store, String host, int port,
            String releaseId, Set<String> needed) throws IOException {
        io.vertx.core.Vertx vertx = io.vertx.core.Vertx.vertx();
        try {
            io.vertx.core.http.HttpClientRequest request = vertx.createHttpClient()
                    .request(io.vertx.core.http.HttpMethod.POST, port, host,
                            "/api/v2/upload-async?releaseId=" + releaseId)
                    .toCompletionStage().toCompletableFuture().join();

            request.setChunked(true);
            request.putHeader("Content-Type", "application/octet-stream");
            if (config.token() != null) {
                request.putHeader("Authorization", "Bearer " + config.token());
            }

            CompletableFuture<String> responseFuture = request.response()
                    .compose(resp -> resp.body())
                    .map(buf -> buf.toString())
                    .toCompletionStage().toCompletableFuture();

            for (Artifact artifact : store.artifacts()) {
                String path = artifactPath(artifact);
                if (!needed.contains(path)) {
                    continue;
                }
                try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                    request.write(buildFrame(path, is.readAllBytes()));
                }
            }

            for (Metadata metadata : store.metadata()) {
                String path = metadataPath(metadata);
                if (!needed.contains(path)) {
                    continue;
                }
                try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                    request.write(buildFrame(path, is.readAllBytes()));
                }
            }

            request.end();

            String uploadBody = responseFuture.join();
            log.info("Subway: upload response: {}", uploadBody);
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().join();
        }
    }

    private static io.vertx.core.buffer.Buffer buildFrame(String path, byte[] content) {
        byte[] pathBytes = path.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        io.vertx.core.buffer.Buffer frame = io.vertx.core.buffer.Buffer.buffer(
                2 + pathBytes.length + 4 + content.length);
        frame.appendUnsignedShort(pathBytes.length);
        frame.appendBytes(pathBytes);
        frame.appendInt(content.length);
        frame.appendBytes(content);
        return frame;
    }

    private void restCommit(HttpClient client, String baseUrl, String releaseId)
            throws IOException, InterruptedException {
        String commitJson = "{\"releaseId\":\"" + releaseId + "\"}";
        HttpRequest req = authenticatedRequest(URI.create(baseUrl + "/api/v2/commit"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(commitJson))
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new PublishFailedException("Commit failed (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        log.info("Subway: commit response: {}", resp.body());
    }

    static String artifactPath(Artifact artifact) {
        StringBuilder sb = new StringBuilder();
        sb.append(artifact.getGroupId().replace('.', '/'));
        sb.append('/').append(artifact.getArtifactId());
        sb.append('/').append(artifact.getVersion());
        sb.append('/').append(artifact.getArtifactId()).append('-').append(artifact.getVersion());
        if (artifact.getClassifier() != null && !artifact.getClassifier().isEmpty()) {
            sb.append('-').append(artifact.getClassifier());
        }
        sb.append('.').append(artifact.getExtension());
        return sb.toString();
    }

    static String metadataPath(Metadata metadata) {
        StringBuilder sb = new StringBuilder();
        sb.append(metadata.getGroupId().replace('.', '/'));
        if (metadata.getArtifactId() != null && !metadata.getArtifactId().isEmpty()) {
            sb.append('/').append(metadata.getArtifactId());
            if (metadata.getVersion() != null && !metadata.getVersion().isEmpty()) {
                sb.append('/').append(metadata.getVersion());
            }
        }
        sb.append('/').append(metadata.getType());
        return sb.toString();
    }

    static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
