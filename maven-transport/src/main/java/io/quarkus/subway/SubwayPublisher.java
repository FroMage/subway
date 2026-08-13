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

            List<ManifestEntry> manifest = buildManifest(store);
            log.info("Subway: publishing {} artifacts for release '{}'", manifest.size(), releaseId);

            // Phase 1: Negotiate
            List<String> needed = negotiate(blockingStub, releaseId, manifest);
            log.info("Subway: server needs {} of {} artifacts", needed.size(), manifest.size());

            // Phase 2: Stream upload, re-negotiate until done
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

            // Phase 3: Commit
            commit(blockingStub, releaseId);
            log.info("Subway: release '{}' published successfully", releaseId);

            // Benchmark: async REST upload via Vert.x chunked streaming
            String benchId = releaseId + "-" + System.currentTimeMillis();
            double asyncRestSeconds = benchmarkAsyncRest(benchId + "-async", store, manifest);
            log.info("Subway benchmark: async-rest={}s ({} files)",
                    String.format("%.1f", asyncRestSeconds), manifest.size());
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

    private double benchmarkAsyncRest(String releaseId, ArtifactStore store,
            List<ManifestEntry> manifest) throws IOException {
        log.info("Subway benchmark: starting async-rest upload (Vert.x chunked)");
        long startNanos = System.nanoTime();
        try {
            HttpClient client = HttpClient.newHttpClient();
            String baseUrl = "http://" + config.serverTarget();

            // Phase 1: Negotiate (JDK client — simple request/response)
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

            HttpRequest.Builder negotiateBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v2/negotiate"))
                    .header("Content-Type", "application/json");
            if (config.token() != null) {
                negotiateBuilder.header("Authorization", "Bearer " + config.token());
            }
            HttpRequest negotiateReq = negotiateBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(manifestJson.toString()))
                    .build();
            HttpResponse<String> negotiateResp = client.send(negotiateReq,
                    HttpResponse.BodyHandlers.ofString());
            if (negotiateResp.statusCode() != 200) {
                log.warn("Async REST negotiate failed: {}", negotiateResp.body());
                return -1;
            }

            String neededJson = negotiateResp.body();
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
            log.info("Async REST: server needs {} files", needed.size());

            // Phase 2: Single chunked request via Vert.x HttpClient
            String[] hostPort = config.serverTarget().split(":");
            String host = hostPort[0];
            int port = hostPort.length > 1 ? Integer.parseInt(hostPort[1]) : 80;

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
                        byte[] pathBytes = path.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        byte[] content = is.readAllBytes();
                        io.vertx.core.buffer.Buffer frame = io.vertx.core.buffer.Buffer.buffer(
                                2 + pathBytes.length + 4 + content.length);
                        frame.appendUnsignedShort(pathBytes.length);
                        frame.appendBytes(pathBytes);
                        frame.appendInt(content.length);
                        frame.appendBytes(content);
                        request.write(frame);
                    }
                }

                for (Metadata metadata : store.metadata()) {
                    String path = metadataPath(metadata);
                    if (!needed.contains(path)) {
                        continue;
                    }
                    try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                        byte[] pathBytes = path.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        byte[] content = is.readAllBytes();
                        io.vertx.core.buffer.Buffer frame = io.vertx.core.buffer.Buffer.buffer(
                                2 + pathBytes.length + 4 + content.length);
                        frame.appendUnsignedShort(pathBytes.length);
                        frame.appendBytes(pathBytes);
                        frame.appendInt(content.length);
                        frame.appendBytes(content);
                        request.write(frame);
                    }
                }

                request.end();

                String uploadBody = responseFuture.join();
                log.info("Async REST upload response: {}", uploadBody);
            } finally {
                vertx.close().toCompletionStage().toCompletableFuture().join();
            }

            // Phase 3: Commit (JDK client)
            String commitJson = "{\"releaseId\":\"" + releaseId + "\"}";
            HttpRequest.Builder commitBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/v2/commit"))
                    .header("Content-Type", "application/json");
            if (config.token() != null) {
                commitBuilder.header("Authorization", "Bearer " + config.token());
            }
            HttpRequest commitReq = commitBuilder
                    .POST(HttpRequest.BodyPublishers.ofString(commitJson))
                    .build();
            HttpResponse<String> commitResp = client.send(commitReq,
                    HttpResponse.BodyHandlers.ofString());

            double totalSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
            log.info("Async REST commit response: {} (total client time: {}s)",
                    commitResp.body(), String.format("%.1f", totalSeconds));
            return totalSeconds;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Async REST benchmark interrupted", e);
        }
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
