package grpc;

import io.grpc.stub.StreamObserver;
import io.quarkus.grpc.GrpcService;
import io.quarkus.subway.proto.CommitRequest;
import io.quarkus.subway.proto.CommitResponse;
import io.quarkus.subway.proto.FileEntry;
import io.quarkus.subway.proto.ManifestEntry;
import io.quarkus.subway.proto.NegotiateRequest;
import io.quarkus.subway.proto.NegotiateResponse;
import io.quarkus.subway.proto.SubwayServiceGrpc;
import io.quarkus.subway.proto.UploadResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import org.jboss.logging.Logger;

@GrpcService
public class SubwayGrpcService extends SubwayServiceGrpc.SubwayServiceImplBase {

    private static final Logger log = Logger.getLogger(SubwayGrpcService.class);

    private final Map<String, Map<String, ManifestEntry>> manifests = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> received = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> totalBytes = new ConcurrentHashMap<>();
    private final Map<String, Instant> startTimes = new ConcurrentHashMap<>();

    @Override
    public void negotiate(NegotiateRequest request, StreamObserver<NegotiateResponse> responseObserver) {
        String releaseId = request.getReleaseId();

        Map<String, ManifestEntry> indexed = new ConcurrentHashMap<>();
        for (ManifestEntry entry : request.getEntriesList()) {
            indexed.put(entry.getPath(), entry);
        }
        manifests.put(releaseId, indexed);
        startTimes.putIfAbsent(releaseId, Instant.now());

        Set<String> alreadyReceived = received.getOrDefault(releaseId, Set.of());

        NegotiateResponse.Builder response = NegotiateResponse.newBuilder()
                .setAlreadyHave(alreadyReceived.size());

        if (alreadyReceived.isEmpty()) {
            response.setNeedAll(true);
        } else {
            for (ManifestEntry entry : request.getEntriesList()) {
                if (!alreadyReceived.contains(entry.getPath())) {
                    response.addNeeded(entry.getPath());
                }
            }
        }

        responseObserver.onNext(response.build());
        responseObserver.onCompleted();
    }

    @Override
    public StreamObserver<FileEntry> streamUpload(StreamObserver<UploadResponse> responseObserver) {
        return new StreamObserver<>() {
            int receivedCount = 0;
            int failed = 0;

            @Override
            public void onNext(FileEntry entry) {
                String releaseId = entry.getReleaseId();
                Map<String, ManifestEntry> manifest = manifests.get(releaseId);
                if (manifest == null) {
                    log.warnf("Upload for unknown release '%s', path '%s'", releaseId, entry.getPath());
                    failed++;
                    return;
                }

                ManifestEntry expected = manifest.get(entry.getPath());
                if (expected == null) {
                    log.warnf("Upload for unknown path '%s' in release '%s'", entry.getPath(), releaseId);
                    failed++;
                    return;
                }

                String actualSha256 = sha256(entry.getContent().toByteArray());
                if (!actualSha256.equals(expected.getSha256())) {
                    log.warnf("Checksum mismatch for '%s': expected %s, got %s",
                            entry.getPath(), expected.getSha256(), actualSha256);
                    failed++;
                    return;
                }

                received.computeIfAbsent(releaseId, k -> ConcurrentHashMap.newKeySet())
                        .add(entry.getPath());
                totalBytes.computeIfAbsent(releaseId, k -> new LongAdder())
                        .add(entry.getContent().size());
                receivedCount++;
            }

            @Override
            public void onError(Throwable t) {
                responseObserver.onError(t);
            }

            @Override
            public void onCompleted() {
                responseObserver.onNext(UploadResponse.newBuilder()
                        .setReceived(receivedCount)
                        .setFailed(failed)
                        .build());
                responseObserver.onCompleted();
            }
        };
    }

    @Override
    public void commit(CommitRequest request, StreamObserver<CommitResponse> responseObserver) {
        String releaseId = request.getReleaseId();
        Map<String, ManifestEntry> manifest = manifests.get(releaseId);

        if (manifest == null) {
            responseObserver.onNext(CommitResponse.newBuilder()
                    .setSuccess(false)
                    .setMessage("No manifest found for release " + releaseId)
                    .build());
            responseObserver.onCompleted();
            return;
        }

        Set<String> receivedPaths = received.getOrDefault(releaseId, Set.of());
        List<String> missing = new ArrayList<>();

        for (String path : manifest.keySet()) {
            if (!receivedPaths.contains(path)) {
                missing.add(path);
            }
        }

        if (missing.isEmpty()) {
            long bytes = totalBytes.getOrDefault(releaseId, new LongAdder()).sum();
            Duration duration = Duration.between(startTimes.getOrDefault(releaseId, Instant.now()), Instant.now());
            String stats = String.format("Published %d files, %s in %.1fs",
                    manifest.size(), humanReadableSize(bytes), duration.toMillis() / 1000.0);
            log.info(stats);
            responseObserver.onNext(CommitResponse.newBuilder()
                    .setSuccess(true)
                    .setMessage(stats)
                    .build());
        } else {
            responseObserver.onNext(CommitResponse.newBuilder()
                    .setSuccess(false)
                    .setMessage("Missing or corrupt artifacts")
                    .addAllMissing(missing)
                    .build());
        }
        responseObserver.onCompleted();
    }

    static String humanReadableSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        } else if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        } else if (bytes < 1024L * 1024 * 1024) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024));
        } else {
            return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
        }
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
