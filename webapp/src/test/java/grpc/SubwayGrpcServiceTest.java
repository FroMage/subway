package grpc;

import com.google.protobuf.ByteString;
import io.grpc.Channel;
import io.grpc.stub.StreamObserver;
import io.quarkus.grpc.GrpcClient;
import io.quarkus.subway.proto.CommitRequest;
import io.quarkus.subway.proto.CommitResponse;
import io.quarkus.subway.proto.FileEntry;
import io.quarkus.subway.proto.ManifestEntry;
import io.quarkus.subway.proto.NegotiateRequest;
import io.quarkus.subway.proto.NegotiateResponse;
import io.quarkus.subway.proto.SubwayServiceGrpc;
import io.quarkus.subway.proto.UploadResponse;
import io.quarkus.test.junit.QuarkusTest;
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

@QuarkusTest
class SubwayGrpcServiceTest {

    @GrpcClient("subway")
    Channel channel;

    @Test
    void fullProtocolNegotiateUploadCommit() throws Exception {
        SubwayServiceGrpc.SubwayServiceBlockingStub blockingStub =
                SubwayServiceGrpc.newBlockingStub(channel);
        SubwayServiceGrpc.SubwayServiceStub asyncStub =
                SubwayServiceGrpc.newStub(channel);

        String releaseId = "test-release-001";
        byte[] pomContent = "<project/>".getBytes(StandardCharsets.UTF_8);
        byte[] jarContent = "fake-jar-bytes".getBytes(StandardCharsets.UTF_8);

        ManifestEntry pomEntry = ManifestEntry.newBuilder()
                .setPath("io/quarkus/test/sample/1.0/sample-1.0.pom")
                .setSize(pomContent.length)
                .setSha256(sha256(pomContent))
                .build();
        ManifestEntry jarEntry = ManifestEntry.newBuilder()
                .setPath("io/quarkus/test/sample/1.0/sample-1.0.jar")
                .setSize(jarContent.length)
                .setSha256(sha256(jarContent))
                .build();

        NegotiateResponse negotiateResponse = blockingStub.negotiate(
                NegotiateRequest.newBuilder()
                        .setReleaseId(releaseId)
                        .addAllEntries(List.of(pomEntry, jarEntry))
                        .build());

        assertThat(negotiateResponse.getNeedAll()).isTrue();
        assertThat(negotiateResponse.getNeededList()).isEmpty();
        assertThat(negotiateResponse.getAlreadyHave()).isEqualTo(0);

        UploadResponse uploadResponse = streamFiles(asyncStub, releaseId, Map.of(
                pomEntry.getPath(), pomContent,
                jarEntry.getPath(), jarContent));

        assertThat(uploadResponse.getReceived()).isEqualTo(2);
        assertThat(uploadResponse.getFailed()).isEqualTo(0);

        NegotiateResponse reNegotiate = blockingStub.negotiate(
                NegotiateRequest.newBuilder()
                        .setReleaseId(releaseId)
                        .addAllEntries(List.of(pomEntry, jarEntry))
                        .build());
        assertThat(reNegotiate.getNeedAll()).isFalse();
        assertThat(reNegotiate.getNeededList()).isEmpty();
        assertThat(reNegotiate.getAlreadyHave()).isEqualTo(2);

        CommitResponse commitResponse = blockingStub.commit(
                CommitRequest.newBuilder().setReleaseId(releaseId).build());

        assertThat(commitResponse.getSuccess()).isTrue();
        assertThat(commitResponse.getMessage()).contains("Published 2 files");
        assertThat(commitResponse.getMissingList()).isEmpty();
    }

    @Test
    void commitFailsWhenFileMissing() throws Exception {
        SubwayServiceGrpc.SubwayServiceBlockingStub blockingStub =
                SubwayServiceGrpc.newBlockingStub(channel);
        SubwayServiceGrpc.SubwayServiceStub asyncStub =
                SubwayServiceGrpc.newStub(channel);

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

        streamFiles(asyncStub, releaseId, Map.of(pomEntry.getPath(), pomContent));

        CommitResponse commitResponse = blockingStub.commit(
                CommitRequest.newBuilder().setReleaseId(releaseId).build());

        assertThat(commitResponse.getSuccess()).isFalse();
        assertThat(commitResponse.getMissingList()).contains(jarEntry.getPath());
    }

    private UploadResponse streamFiles(SubwayServiceGrpc.SubwayServiceStub asyncStub,
            String releaseId, Map<String, byte[]> files) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<UploadResponse> result = new AtomicReference<>();
        StreamObserver<FileEntry> req = asyncStub.streamUpload(new StreamObserver<>() {
            @Override
            public void onNext(UploadResponse response) {
                result.set(response);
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
        return result.get();
    }

    private static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }
}
