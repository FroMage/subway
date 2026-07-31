package io.quarkus.subway.it;

import io.grpc.stub.StreamObserver;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class FakeSubwayService extends SubwayServiceGrpc.SubwayServiceImplBase {

    private final Map<String, List<ManifestEntry>> manifests = new ConcurrentHashMap<>();
    private final Map<String, Map<String, byte[]>> files = new ConcurrentHashMap<>();
    private final Set<String> committed = ConcurrentHashMap.newKeySet();

    @Override
    public void negotiate(NegotiateRequest request, StreamObserver<NegotiateResponse> responseObserver) {
        String releaseId = request.getReleaseId();
        manifests.put(releaseId, request.getEntriesList());

        Map<String, byte[]> received = files.getOrDefault(releaseId, Map.of());

        NegotiateResponse.Builder response = NegotiateResponse.newBuilder()
                .setAlreadyHave(received.size());

        if (received.isEmpty()) {
            response.setNeedAll(true);
        } else {
            for (ManifestEntry entry : request.getEntriesList()) {
                if (!received.containsKey(entry.getPath())) {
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
            int received = 0;
            int failed = 0;

            @Override
            public void onNext(FileEntry entry) {
                files.computeIfAbsent(entry.getReleaseId(), k -> new ConcurrentHashMap<>())
                        .put(entry.getPath(), entry.getContent().toByteArray());
                received++;
            }

            @Override
            public void onError(Throwable t) {
                responseObserver.onError(t);
            }

            @Override
            public void onCompleted() {
                responseObserver.onNext(UploadResponse.newBuilder()
                        .setReceived(received)
                        .setFailed(failed)
                        .build());
                responseObserver.onCompleted();
            }
        };
    }

    @Override
    public void commit(CommitRequest request, StreamObserver<CommitResponse> responseObserver) {
        String releaseId = request.getReleaseId();
        List<ManifestEntry> manifest = manifests.get(releaseId);

        if (manifest == null) {
            responseObserver.onNext(CommitResponse.newBuilder()
                    .setSuccess(false)
                    .setMessage("No manifest found for release " + releaseId)
                    .build());
            responseObserver.onCompleted();
            return;
        }

        Map<String, byte[]> received = files.getOrDefault(releaseId, Map.of());
        List<String> missing = new ArrayList<>();

        for (ManifestEntry entry : manifest) {
            byte[] content = received.get(entry.getPath());
            if (content == null) {
                missing.add(entry.getPath());
            } else if (!sha256(content).equals(entry.getSha256())) {
                missing.add(entry.getPath());
            }
        }

        if (missing.isEmpty()) {
            committed.add(releaseId);
            responseObserver.onNext(CommitResponse.newBuilder()
                    .setSuccess(true)
                    .setMessage("Published " + received.size() + " artifacts")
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

    public Map<String, byte[]> getReceivedFiles(String releaseId) {
        return files.getOrDefault(releaseId, Collections.emptyMap());
    }

    public byte[] getFileContent(String releaseId, String path) {
        return files.getOrDefault(releaseId, Map.of()).get(path);
    }

    public boolean isCommitted(String releaseId) {
        return committed.contains(releaseId);
    }

    public Set<String> getReleaseIds() {
        return manifests.keySet();
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
