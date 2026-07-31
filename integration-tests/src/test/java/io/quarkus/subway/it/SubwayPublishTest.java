package io.quarkus.subway.it;

import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import io.quarkus.subway.proto.CommitRequest;
import io.quarkus.subway.proto.CommitResponse;
import io.quarkus.subway.proto.FileEntry;
import io.quarkus.subway.proto.ManifestEntry;
import io.quarkus.subway.proto.NegotiateRequest;
import io.quarkus.subway.proto.NegotiateResponse;
import io.quarkus.subway.proto.SubwayServiceGrpc;
import io.quarkus.subway.proto.UploadResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SubwayPublishTest {

    private static Server grpcServer;
    private static FakeSubwayService fakeService;
    private static int serverPort;

    @BeforeAll
    static void startServer() throws Exception {
        fakeService = new FakeSubwayService();
        grpcServer = ServerBuilder.forPort(0)
                .addService(fakeService)
                .build()
                .start();
        serverPort = grpcServer.getPort();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (grpcServer != null) {
            grpcServer.shutdownNow().awaitTermination();
        }
    }

    @Test
    void fullProtocolNegotiateUploadCommit() throws Exception {
        ManagedChannel channel = ManagedChannelBuilder
                .forTarget("localhost:" + serverPort)
                .usePlaintext()
                .build();

        try {
            SubwayServiceGrpc.SubwayServiceBlockingStub blockingStub =
                    SubwayServiceGrpc.newBlockingStub(channel);
            SubwayServiceGrpc.SubwayServiceStub asyncStub =
                    SubwayServiceGrpc.newStub(channel);

            String releaseId = "test-release-001";
            byte[] pomContent = "<project/>".getBytes(StandardCharsets.UTF_8);
            byte[] jarContent = "fake-jar-bytes".getBytes(StandardCharsets.UTF_8);

            ManifestEntry pomEntry = ManifestEntry.newBuilder()
                    .setPath("io/quarkus/subway/test/sample/1.0/sample-1.0.pom")
                    .setSize(pomContent.length)
                    .setSha256(sha256(pomContent))
                    .build();
            ManifestEntry jarEntry = ManifestEntry.newBuilder()
                    .setPath("io/quarkus/subway/test/sample/1.0/sample-1.0.jar")
                    .setSize(jarContent.length)
                    .setSha256(sha256(jarContent))
                    .build();

            // Phase 1: Negotiate — server should need both files
            NegotiateResponse negotiateResponse = blockingStub.negotiate(
                    NegotiateRequest.newBuilder()
                            .setReleaseId(releaseId)
                            .addAllEntries(List.of(pomEntry, jarEntry))
                            .build());

            assertThat(negotiateResponse.getNeedAll())
                    .as("Server should signal needAll on first negotiate")
                    .isTrue();
            assertThat(negotiateResponse.getNeededList()).isEmpty();
            assertThat(negotiateResponse.getAlreadyHave()).isEqualTo(0);

            // Phase 2: Stream upload
            CountDownLatch finishLatch = new CountDownLatch(1);
            AtomicReference<UploadResponse> uploadResult = new AtomicReference<>();
            AtomicReference<Throwable> uploadError = new AtomicReference<>();

            StreamObserver<FileEntry> requestObserver = asyncStub.streamUpload(
                    new StreamObserver<>() {
                        @Override
                        public void onNext(UploadResponse response) {
                            uploadResult.set(response);
                        }

                        @Override
                        public void onError(Throwable t) {
                            uploadError.set(t);
                            finishLatch.countDown();
                        }

                        @Override
                        public void onCompleted() {
                            finishLatch.countDown();
                        }
                    });

            requestObserver.onNext(FileEntry.newBuilder()
                    .setReleaseId(releaseId)
                    .setPath(pomEntry.getPath())
                    .setContent(ByteString.copyFrom(pomContent))
                    .build());

            requestObserver.onNext(FileEntry.newBuilder()
                    .setReleaseId(releaseId)
                    .setPath(jarEntry.getPath())
                    .setContent(ByteString.copyFrom(jarContent))
                    .build());

            requestObserver.onCompleted();
            assertThat(finishLatch.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(uploadError.get()).isNull();
            assertThat(uploadResult.get().getReceived()).isEqualTo(2);
            assertThat(uploadResult.get().getFailed()).isEqualTo(0);

            // Re-negotiate — server should need nothing now
            NegotiateResponse reNegotiate = blockingStub.negotiate(
                    NegotiateRequest.newBuilder()
                            .setReleaseId(releaseId)
                            .addAllEntries(List.of(pomEntry, jarEntry))
                            .build());
            assertThat(reNegotiate.getNeededList())
                    .as("Server should need nothing after upload")
                    .isEmpty();
            assertThat(reNegotiate.getAlreadyHave()).isEqualTo(2);

            // Phase 3: Commit
            CommitResponse commitResponse = blockingStub.commit(
                    CommitRequest.newBuilder().setReleaseId(releaseId).build());

            assertThat(commitResponse.getSuccess()).isTrue();
            assertThat(commitResponse.getMissingList()).isEmpty();

            // Verify server state
            assertThat(fakeService.isCommitted(releaseId)).isTrue();
            Map<String, byte[]> receivedFiles = fakeService.getReceivedFiles(releaseId);
            assertThat(receivedFiles).hasSize(2);
            assertThat(receivedFiles.get(pomEntry.getPath())).isEqualTo(pomContent);
            assertThat(receivedFiles.get(jarEntry.getPath())).isEqualTo(jarContent);
        } finally {
            channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void commitFailsWhenFileMissing() throws Exception {
        ManagedChannel channel = ManagedChannelBuilder
                .forTarget("localhost:" + serverPort)
                .usePlaintext()
                .build();

        try {
            SubwayServiceGrpc.SubwayServiceBlockingStub blockingStub =
                    SubwayServiceGrpc.newBlockingStub(channel);

            String releaseId = "test-release-missing";
            byte[] pomContent = "<project/>".getBytes(StandardCharsets.UTF_8);

            ManifestEntry pomEntry = ManifestEntry.newBuilder()
                    .setPath("io/quarkus/test/missing/1.0/missing-1.0.pom")
                    .setSize(pomContent.length)
                    .setSha256(sha256(pomContent))
                    .build();
            ManifestEntry jarEntry = ManifestEntry.newBuilder()
                    .setPath("io/quarkus/test/missing/1.0/missing-1.0.jar")
                    .setSize(100)
                    .setSha256("deadbeef")
                    .build();

            blockingStub.negotiate(NegotiateRequest.newBuilder()
                    .setReleaseId(releaseId)
                    .addAllEntries(List.of(pomEntry, jarEntry))
                    .build());

            // Upload only the POM, not the JAR
            CountDownLatch latch = new CountDownLatch(1);
            SubwayServiceGrpc.SubwayServiceStub asyncStub = SubwayServiceGrpc.newStub(channel);
            StreamObserver<FileEntry> req = asyncStub.streamUpload(new StreamObserver<>() {
                @Override
                public void onNext(UploadResponse v) {
                }

                @Override
                public void onError(Throwable t) {
                    latch.countDown();
                }

                @Override
                public void onCompleted() {
                    latch.countDown();
                }
            });
            req.onNext(FileEntry.newBuilder()
                    .setReleaseId(releaseId)
                    .setPath(pomEntry.getPath())
                    .setContent(ByteString.copyFrom(pomContent))
                    .build());
            req.onCompleted();
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();

            // Commit should fail — JAR is missing
            CommitResponse commitResponse = blockingStub.commit(
                    CommitRequest.newBuilder().setReleaseId(releaseId).build());

            assertThat(commitResponse.getSuccess()).isFalse();
            assertThat(commitResponse.getMissingList()).contains(jarEntry.getPath());
            assertThat(fakeService.isCommitted(releaseId)).isFalse();
        } finally {
            channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void retryUploadsOnlyMissingFiles() throws Exception {
        ManagedChannel channel = ManagedChannelBuilder
                .forTarget("localhost:" + serverPort)
                .usePlaintext()
                .build();

        try {
            SubwayServiceGrpc.SubwayServiceBlockingStub blockingStub =
                    SubwayServiceGrpc.newBlockingStub(channel);
            SubwayServiceGrpc.SubwayServiceStub asyncStub =
                    SubwayServiceGrpc.newStub(channel);

            String releaseId = "test-release-retry";
            byte[] file1 = "content-1".getBytes(StandardCharsets.UTF_8);
            byte[] file2 = "content-2".getBytes(StandardCharsets.UTF_8);
            byte[] file3 = "content-3".getBytes(StandardCharsets.UTF_8);

            ManifestEntry entry1 = ManifestEntry.newBuilder()
                    .setPath("g/a/1.0/a-1.0.pom").setSize(file1.length).setSha256(sha256(file1)).build();
            ManifestEntry entry2 = ManifestEntry.newBuilder()
                    .setPath("g/a/1.0/a-1.0.jar").setSize(file2.length).setSha256(sha256(file2)).build();
            ManifestEntry entry3 = ManifestEntry.newBuilder()
                    .setPath("g/a/1.0/a-1.0-sources.jar").setSize(file3.length).setSha256(sha256(file3)).build();

            List<ManifestEntry> manifest = List.of(entry1, entry2, entry3);

            // First negotiate — needAll since server has nothing
            NegotiateResponse resp1 = blockingStub.negotiate(
                    NegotiateRequest.newBuilder().setReleaseId(releaseId).addAllEntries(manifest).build());
            assertThat(resp1.getNeedAll()).isTrue();
            assertThat(resp1.getNeededList()).isEmpty();

            // Upload only first two files
            streamFiles(asyncStub, releaseId, Map.of(
                    entry1.getPath(), file1,
                    entry2.getPath(), file2));

            // Re-negotiate — only third file should be needed, needAll=false
            NegotiateResponse resp2 = blockingStub.negotiate(
                    NegotiateRequest.newBuilder().setReleaseId(releaseId).addAllEntries(manifest).build());
            assertThat(resp2.getNeedAll()).isFalse();
            assertThat(resp2.getNeededList()).containsExactly(entry3.getPath());
            assertThat(resp2.getAlreadyHave()).isEqualTo(2);

            // Upload the missing third file
            streamFiles(asyncStub, releaseId, Map.of(entry3.getPath(), file3));

            // Commit should succeed
            CommitResponse commit = blockingStub.commit(
                    CommitRequest.newBuilder().setReleaseId(releaseId).build());
            assertThat(commit.getSuccess()).isTrue();
            assertThat(fakeService.isCommitted(releaseId)).isTrue();
            assertThat(fakeService.getReceivedFiles(releaseId)).hasSize(3);
        } finally {
            channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private void streamFiles(SubwayServiceGrpc.SubwayServiceStub asyncStub,
            String releaseId, Map<String, byte[]> files) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        StreamObserver<FileEntry> req = asyncStub.streamUpload(new StreamObserver<>() {
            @Override
            public void onNext(UploadResponse v) {
            }

            @Override
            public void onError(Throwable t) {
                latch.countDown();
            }

            @Override
            public void onCompleted() {
                latch.countDown();
            }
        });
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            req.onNext(FileEntry.newBuilder()
                    .setReleaseId(releaseId)
                    .setPath(entry.getKey())
                    .setContent(ByteString.copyFrom(entry.getValue()))
                    .build());
        }
        req.onCompleted();
        assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
