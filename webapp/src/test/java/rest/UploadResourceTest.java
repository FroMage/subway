package rest;

import io.quarkus.subway.client.CommitResult;
import io.quarkus.subway.client.ManifestEntry;
import io.quarkus.subway.client.NegotiateResult;
import io.quarkus.subway.client.SubwayClient;
import io.quarkus.subway.client.UnauthorizedException;
import io.quarkus.subway.client.UploadEntry;
import io.quarkus.subway.client.UploadResult;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import model.GpgKey;
import model.Namespace;
import model.StagingRepository;
import model.StagingRepository.StagingStatus;
import model.User;
import model.VerifiedEmail;

import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPPrivateKey;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyDecryptorBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyEncryptorBuilder;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import util.PATAuthService;
import util.RepositoryStorage;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UploadResourceTest {

    @ConfigProperty(name = "quarkus.http.test-port")
    int testPort;

    @Inject
    PATAuthService authService;

    @Inject
    RepositoryStorage repositoryStorage;

    private SubwayClient subwayClient;
    private String testToken;
    private PGPPrivateKey testPrivateKey;
    private PGPPublicKey testPublicKey;
    private String testArmoredKey;
    private String testFingerprint;
    private String testKeyId;

    @BeforeAll
    @Transactional
    void setupTestUser() throws Exception {
        Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());

        User user = new User();
        user.tenantId = "test";
        user.authId = "upload-test-user";
        user.email = "upload-test@example.com";
        user.name = "Upload Test User";
        user.createdAt = LocalDateTime.now();
        user.lastLoginAt = LocalDateTime.now();
        user.persist();
        testToken = authService.createToken(user, "upload-test-token");
        subwayClient = new SubwayClient("localhost:" + testPort, testToken);

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        PGPKeyPair pgpKeyPair = new JcaPGPKeyPair(PGPPublicKey.RSA_GENERAL, kpg.generateKeyPair(), new Date());
        testPublicKey = pgpKeyPair.getPublicKey();

        PGPSecretKey secretKey = new PGPSecretKey(
                PGPSignature.DEFAULT_CERTIFICATION, pgpKeyPair, "test@example.com",
                new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA256),
                null, null,
                new JcaPGPContentSignerBuilder(pgpKeyPair.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256),
                new JcePBESecretKeyEncryptorBuilder(0).build(new char[0]));
        testPrivateKey = secretKey.extractPrivateKey(
                new JcePBESecretKeyDecryptorBuilder().build(new char[0]));

        PGPPublicKey pubKeyWithUid = secretKey.getPublicKey();
        ByteArrayOutputStream armoredOut = new ByteArrayOutputStream();
        try (ArmoredOutputStream aos = new ArmoredOutputStream(armoredOut)) {
            new PGPPublicKeyRing(List.of(pubKeyWithUid)).encode(aos);
        }
        testArmoredKey = armoredOut.toString(StandardCharsets.UTF_8);
        testFingerprint = org.bouncycastle.util.encoders.Hex.toHexString(
                testPublicKey.getFingerprint()).toUpperCase();
        testKeyId = String.format("%016X", testPublicKey.getKeyID());

        GpgKey gpgKey = new GpgKey();
        gpgKey.user = user;
        gpgKey.fingerprint = testFingerprint;
        gpgKey.keyId = testKeyId;
        gpgKey.publicKeyArmored = testArmoredKey;
        gpgKey.createdAt = LocalDateTime.now();
        gpgKey.persist();

        VerifiedEmail ve = new VerifiedEmail();
        ve.user = user;
        ve.email = "test@example.com";
        ve.verified = true;
        ve.verifiedAt = LocalDateTime.now();
        ve.createdAt = LocalDateTime.now();
        ve.persist();

        Namespace ns = new Namespace();
        ns.user = user;
        ns.groupId = "io.quarkus.test";
        ns.domain = "test.quarkus.io";
        ns.verified = true;
        ns.verifiedAt = LocalDateTime.now();
        ns.createdAt = LocalDateTime.now();
        ns.persist();
    }

    @AfterAll
    void cleanup() {
        if (subwayClient != null) {
            subwayClient.close();
        }
    }

    @Test
    void asyncStreamUpload() throws Exception {
        String releaseId = "rest-test-async-stream";
        byte[] pomContent = validPom("io.quarkus.test", "async-stream", "1.0");
        byte[] jarContent = "fake-jar-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] sourcesContent = "fake-sources".getBytes(StandardCharsets.UTF_8);
        byte[] javadocContent = "fake-javadoc".getBytes(StandardCharsets.UTF_8);

        String base = "io/quarkus/test/async-stream/1.0/async-stream-1.0";
        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(base + ".pom", pomContent, manifest, uploads);
        addSigned(base + ".jar", jarContent, manifest, uploads);
        addSigned(base + "-sources.jar", sourcesContent, manifest, uploads);
        addSigned(base + "-javadoc.jar", javadocContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        UploadResult result = subwayClient.upload(releaseId, uploads);
        assertThat(result.received()).isEqualTo(8);
        assertThat(result.failed()).isEqualTo(0);

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();
        assertThat(commit.missing()).isEmpty();
    }

    @Test
    void commitStreamsProgressEvents() throws Exception {
        String releaseId = "rest-test-sse-progress";
        byte[] pomContent = validPom("io.quarkus.test", "sse-progress", "1.0", "pom");
        String pomPath = "io/quarkus/test/sse-progress/1.0/sse-progress-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);

        List<String> phases = new ArrayList<>();
        CommitResult commit = subwayClient.commit(releaseId, (phase, current, total, name) -> {
            phases.add(phase + ":" + current + "/" + total);
        });

        assertThat(commit.success()).isTrue();
        assertThat(phases).isNotEmpty();
        assertThat(phases).contains("parse:1/1");
    }

    @Test
    void commitFailsWhenPomIsUnparseable() throws Exception {
        String releaseId = "rest-test-bad-pom";
        byte[] badPom = "this is not xml".getBytes(StandardCharsets.UTF_8);
        String pomPath = "io/quarkus/test/bad-pom/1.0/bad-pom-1.0.pom";

        List<ManifestEntry> manifest = List.of(ManifestEntry.of(pomPath, badPom));
        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, List.of(new UploadEntry(pomPath, badPom)));

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isFalse();
        assertThat(commit.errors()).isNotEmpty();
        assertThat(commit.errors().get(0)).contains("Failed to resolve POM");
    }

    @Test
    void commitFailsWhenDependencyMissing() throws Exception {
        String releaseId = "rest-test-missing-dep";
        byte[] pomContent = ("<project><modelVersion>4.0.0</modelVersion>"
                + "<groupId>io.quarkus.test</groupId><artifactId>missing-dep</artifactId>"
                + "<version>1.0</version><packaging>pom</packaging>"
                + "<name>Missing Dep</name><description>Test</description>"
                + "<url>https://example.com</url>"
                + "<licenses><license><name>Apache-2.0</name></license></licenses>"
                + "<developers><developer><name>Test</name></developer></developers>"
                + "<scm><url>https://example.com/repo</url></scm>"
                + "<dependencies><dependency>"
                + "<groupId>com.nonexistent</groupId><artifactId>does-not-exist</artifactId>"
                + "<version>99.99.99</version>"
                + "</dependency></dependencies></project>").getBytes(StandardCharsets.UTF_8);
        String pomPath = "io/quarkus/test/missing-dep/1.0/missing-dep-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isFalse();
        assertThat(commit.errors()).isNotEmpty();
        assertThat(commit.errors()).anyMatch(e -> e.contains("not available"));
    }

    @Test
    void asyncStreamRejectsChecksumMismatch() throws Exception {
        String releaseId = "rest-test-async-corrupt";
        byte[] realContent = "real-content".getBytes(StandardCharsets.UTF_8);
        byte[] corruptContent = "wrong-content".getBytes(StandardCharsets.UTF_8);
        String path = "io/quarkus/test/async-corrupt/1.0/corrupt-1.0.txt";

        List<ManifestEntry> manifest = List.of(ManifestEntry.of(path, realContent));
        subwayClient.negotiate(releaseId, manifest);

        UploadResult result = subwayClient.upload(releaseId, List.of(
                new UploadEntry(path, corruptContent)));
        assertThat(result.received()).isEqualTo(0);
        assertThat(result.failed()).isEqualTo(1);
    }

    @Test
    void asyncStreamManyFiles() throws Exception {
        String releaseId = "rest-test-async-many";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        buildSignedModules("io.quarkus.test", "async-many", 10, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);

        UploadResult result = subwayClient.upload(releaseId, uploads);
        assertThat(result.received()).isEqualTo(20);
        assertThat(result.failed()).isEqualTo(0);

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();
        assertThat(commit.missing()).isEmpty();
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

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> allEntries = new ArrayList<>();
        buildSignedModules("io.quarkus.test", releaseId, 10, manifest, allEntries);
        int fileCount = manifest.size();

        NegotiateResult firstNeg = subwayClient.negotiate(releaseId, manifest);
        assertThat(firstNeg.needAll()).isTrue();

        if (clientSideFailure) {
            sendWithClientDisconnect(releaseId, allEntries, failAfter);
        } else {
            sendWithServerFailure(releaseId, allEntries, failAfter, failMode);
        }

        Thread.sleep(100);

        NegotiateResult reNeg = subwayClient.negotiate(releaseId, manifest);
        assertThat(reNeg.needAll()).isFalse();
        assertThat(reNeg.alreadyHave()).isEqualTo(failAfter);

        Set<String> neededPaths = reNeg.neededPaths(manifest);
        assertThat(neededPaths).hasSize(fileCount - failAfter);

        List<UploadEntry> retryEntries = allEntries.stream()
                .filter(e -> neededPaths.contains(e.path()))
                .toList();
        subwayClient.upload(releaseId, retryEntries);

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();
        assertThat(commit.missing()).isEmpty();
    }

    private void sendWithServerFailure(String releaseId, List<UploadEntry> entries,
            int failAfter, String failMode) {
        try {
            subwayClient.upload(releaseId, entries,
                    Map.of("failAfter", String.valueOf(failAfter), "failMode", failMode));
        } catch (IOException e) {
            // Expected for server-side failures
        }
    }

    private static byte[] validPom(String groupId, String artifactId, String version) {
        return validPom(groupId, artifactId, version, "jar");
    }

    private static byte[] validPom(String groupId, String artifactId, String version, String packaging) {
        return ("<project><modelVersion>4.0.0</modelVersion>"
                + "<groupId>" + groupId + "</groupId>"
                + "<artifactId>" + artifactId + "</artifactId>"
                + "<version>" + version + "</version>"
                + "<packaging>" + packaging + "</packaging>"
                + "<name>" + artifactId + "</name>"
                + "<description>Test artifact</description>"
                + "<url>https://example.com/" + artifactId + "</url>"
                + "<licenses><license><name>Apache-2.0</name></license></licenses>"
                + "<developers><developer><name>Test Dev</name></developer></developers>"
                + "<scm><url>https://example.com/repo</url></scm>"
                + "</project>").getBytes(StandardCharsets.UTF_8);
    }

    private byte[] sign(byte[] content) throws Exception {
        PGPSignatureGenerator sigGen = new PGPSignatureGenerator(
                new JcaPGPContentSignerBuilder(testPublicKey.getAlgorithm(), HashAlgorithmTags.SHA256));
        sigGen.init(PGPSignature.BINARY_DOCUMENT, testPrivateKey);
        sigGen.update(content);
        PGPSignature sig = sigGen.generate();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ArmoredOutputStream aos = new ArmoredOutputStream(out)) {
            sig.encode(aos);
        }
        return out.toByteArray();
    }

    private void buildSignedModules(String groupId, String baseName, int count,
            List<ManifestEntry> manifest, List<UploadEntry> uploads) throws Exception {
        String groupPath = groupId.replace('.', '/');
        for (int i = 0; i < count; i++) {
            String artifactId = baseName + "-" + i;
            byte[] pomContent = validPom(groupId, artifactId, "1.0", "pom");
            String pomPath = groupPath + "/" + artifactId + "/1.0/" + artifactId + "-1.0.pom";
            addSigned(pomPath, pomContent, manifest, uploads);
        }
    }

    private void addSigned(String path, byte[] content,
            List<ManifestEntry> manifest, List<UploadEntry> uploads) throws Exception {
        byte[] asc = sign(content);
        manifest.add(ManifestEntry.of(path, content));
        manifest.add(ManifestEntry.of(path + ".asc", asc));
        uploads.add(new UploadEntry(path, content));
        uploads.add(new UploadEntry(path + ".asc", asc));
    }

    private void sendWithClientDisconnect(String releaseId, List<UploadEntry> entries,
            int completeFiles) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (int i = 0; i < completeFiles; i++) {
            baos.write(SubwayClient.buildFrameBytes(entries.get(i).path(), entries.get(i).content()));
        }
        DataOutputStream dos = new DataOutputStream(baos);
        dos.writeShort(42);
        dos.flush();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + testPort
                        + "/api/v2/upload-async?releaseId=" + releaseId))
                .header("Content-Type", "application/octet-stream")
                .header("Authorization", "Bearer " + testToken)
                .POST(HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray()))
                .build();
        try {
            client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            // Expected if server closes connection
        }
    }

    @Test
    void negotiateRejectsWhenNoVerifiedEmail() throws Exception {
        String noVerifiedToken = QuarkusTransaction.requiringNew().call(() -> {
            User user2 = new User();
            user2.tenantId = "test";
            user2.authId = "no-verified-email-user";
            user2.email = "noverify@example.com";
            user2.name = "No Verify User";
            user2.createdAt = LocalDateTime.now();
            user2.lastLoginAt = LocalDateTime.now();
            user2.persist();

            GpgKey key = new GpgKey();
            key.user = user2;
            key.fingerprint = testFingerprint;
            key.keyId = testKeyId;
            key.publicKeyArmored = testArmoredKey;
            key.createdAt = LocalDateTime.now();
            key.persist();

            return authService.createToken(user2, "no-verify-token");
        });

        try (SubwayClient noVerifyClient = new SubwayClient("localhost:" + testPort, noVerifiedToken)) {
            assertThatThrownBy(() -> noVerifyClient.negotiate("no-verified-email", List.of()))
                    .hasMessageContaining("verified email");
        }
    }

    // --- validation tests ---

    @Test
    void commitFailsWhenPomMetadataMissing() throws Exception {
        String releaseId = "rest-test-missing-metadata";
        byte[] pomContent = ("<project><modelVersion>4.0.0</modelVersion>"
                + "<groupId>io.quarkus.test</groupId><artifactId>no-meta</artifactId>"
                + "<version>1.0</version></project>").getBytes(StandardCharsets.UTF_8);
        String pomPath = "io/quarkus/test/no-meta/1.0/no-meta-1.0.pom";

        List<ManifestEntry> manifest = List.of(ManifestEntry.of(pomPath, pomContent));
        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, List.of(new UploadEntry(pomPath, pomContent)));

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isFalse();
        assertThat(commit.errors()).anyMatch(e -> e.contains("missing required POM element: <name>"));
        assertThat(commit.errors()).anyMatch(e -> e.contains("missing required POM element: <description>"));
        assertThat(commit.errors()).anyMatch(e -> e.contains("missing required POM element: <url>"));
        assertThat(commit.errors()).anyMatch(e -> e.contains("missing required POM element: <licenses>"));
        assertThat(commit.errors()).anyMatch(e -> e.contains("missing required POM element: <developers>"));
        assertThat(commit.errors()).anyMatch(e -> e.contains("missing required POM element: <scm>"));
    }

    @Test
    void commitFailsWhenSignaturesMissing() throws Exception {
        String releaseId = "rest-test-missing-sig";
        byte[] pomContent = validPom("io.quarkus.test", "no-sig", "1.0", "pom");
        String pomPath = "io/quarkus/test/no-sig/1.0/no-sig-1.0.pom";

        List<ManifestEntry> manifest = List.of(ManifestEntry.of(pomPath, pomContent));
        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, List.of(new UploadEntry(pomPath, pomContent)));

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isFalse();
        assertThat(commit.errors()).anyMatch(e -> e.contains("Missing GPG signature"));
    }

    @Test
    void commitFailsWhenNamespaceNotVerified() throws Exception {
        String releaseId = "rest-test-bad-namespace";
        byte[] pomContent = validPom("com.unauthorized", "sneaky-lib", "1.0", "pom");
        String pomPath = "com/unauthorized/sneaky-lib/1.0/sneaky-lib-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isFalse();
        assertThat(commit.errors()).anyMatch(e -> e.contains("not a verified namespace"));
    }

    @Test
    void commitFailsWhenFileDoesNotBelongToModule() throws Exception {
        String releaseId = "rest-test-orphan-file";
        byte[] pomContent = validPom("io.quarkus.test", "orphan-check", "1.0", "pom");
        String pomPath = "io/quarkus/test/orphan-check/1.0/orphan-check-1.0.pom";
        byte[] strayContent = "stray-file".getBytes(StandardCharsets.UTF_8);
        String strayPath = "io/quarkus/test/other-module/1.0/other-module-1.0.jar";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);
        manifest.add(ManifestEntry.of(strayPath, strayContent));
        uploads.add(new UploadEntry(strayPath, strayContent));

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isFalse();
        assertThat(commit.errors()).anyMatch(e -> e.contains("does not belong to any module"));
    }

    @Test
    void commitFailsWhenFilenameDoesNotFollowConvention() throws Exception {
        String releaseId = "rest-test-bad-filename";
        byte[] pomContent = validPom("io.quarkus.test", "naming-check", "1.0", "pom");
        String pomPath = "io/quarkus/test/naming-check/1.0/naming-check-1.0.pom";
        byte[] badContent = "bad-name".getBytes(StandardCharsets.UTF_8);
        String badPath = "io/quarkus/test/naming-check/1.0/wrong-name.jar";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);
        manifest.add(ManifestEntry.of(badPath, badContent));
        uploads.add(new UploadEntry(badPath, badContent));

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isFalse();
        assertThat(commit.errors()).anyMatch(e -> e.contains("does not match module"));
    }

    @Test
    void commitFailsWhenMixingSnapshotAndRelease() throws Exception {
        String releaseId = "rest-test-mixed-versions";
        byte[] releasePom = validPom("io.quarkus.test", "mixed-release", "1.0", "pom");
        byte[] snapshotPom = validPom("io.quarkus.test", "mixed-snapshot", "2.0-SNAPSHOT", "pom");
        String releasePath = "io/quarkus/test/mixed-release/1.0/mixed-release-1.0.pom";
        String snapshotPath = "io/quarkus/test/mixed-snapshot/2.0-SNAPSHOT/mixed-snapshot-2.0-SNAPSHOT.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(releasePath, releasePom, manifest, uploads);
        addSigned(snapshotPath, snapshotPom, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);

        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isFalse();
        assertThat(commit.errors()).anyMatch(e -> e.contains("mixes snapshot and release"));
    }

    @Test
    void commitRejectsAlreadyPublishedReleaseVersion() throws Exception {
        String releaseId1 = "rest-test-dupe-v1";
        byte[] pomContent = validPom("io.quarkus.test", "dupe-check", "5.0", "pom");
        String pomPath = "io/quarkus/test/dupe-check/5.0/dupe-check-5.0.pom";

        List<ManifestEntry> manifest1 = new ArrayList<>();
        List<UploadEntry> uploads1 = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest1, uploads1);

        subwayClient.negotiate(releaseId1, manifest1);
        subwayClient.upload(releaseId1, uploads1);
        CommitResult commit1 = subwayClient.commit(releaseId1);
        assertThat(commit1.success()).isTrue();

        awaitPublished(releaseId1);

        String releaseId2 = "rest-test-dupe-v2";
        List<ManifestEntry> manifest2 = new ArrayList<>();
        List<UploadEntry> uploads2 = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest2, uploads2);

        subwayClient.negotiate(releaseId2, manifest2);
        subwayClient.upload(releaseId2, uploads2);
        CommitResult commit2 = subwayClient.commit(releaseId2);
        assertThat(commit2.success()).isFalse();
        assertThat(commit2.errors()).anyMatch(e -> e.contains("already been published"));
    }

    // --- cross-user isolation tests ---

    @Test
    void otherUserCannotUploadToStagingRepo() throws Exception {
        String releaseId = "rest-test-cross-upload";
        byte[] pomContent = validPom("io.quarkus.test", "cross-upload", "1.0", "pom");
        String pomPath = "io/quarkus/test/cross-upload/1.0/cross-upload-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);

        String otherToken = createOtherUser("cross-upload-user");
        try (SubwayClient otherClient = new SubwayClient("localhost:" + testPort, otherToken)) {
            assertThatThrownBy(() -> otherClient.upload(releaseId, uploads))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("Upload failed");
        }
    }

    @Test
    void otherUserCannotCommitStagingRepo() throws Exception {
        String releaseId = "rest-test-cross-commit";
        byte[] pomContent = validPom("io.quarkus.test", "cross-commit", "1.0", "pom");
        String pomPath = "io/quarkus/test/cross-commit/1.0/cross-commit-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);

        String otherToken = createOtherUser("cross-commit-user");
        try (SubwayClient otherClient = new SubwayClient("localhost:" + testPort, otherToken)) {
            CommitResult commit = otherClient.commit(releaseId);
            assertThat(commit.success()).isFalse();
            assertThat(commit.message()).contains("No staging repository");
        }
    }

    @Test
    void otherUserNegotiateCreatesOwnRepo() throws Exception {
        String releaseId = "rest-test-cross-negotiate";
        byte[] pomContent = validPom("io.quarkus.test", "cross-negotiate", "1.0", "pom");
        String pomPath = "io/quarkus/test/cross-negotiate/1.0/cross-negotiate-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);

        String otherToken = createOtherUserWithFullSetup("cross-negotiate-user");
        try (SubwayClient otherClient = new SubwayClient("localhost:" + testPort, otherToken)) {
            NegotiateResult otherNeg = otherClient.negotiate(releaseId, manifest);
            assertThat(otherNeg.needAll()).isTrue();
        }
    }

    private String createOtherUser(String name) {
        return QuarkusTransaction.requiringNew().call(() -> {
            User user = new User();
            user.tenantId = "test";
            user.authId = name;
            user.email = name + "@example.com";
            user.name = name;
            user.createdAt = LocalDateTime.now();
            user.lastLoginAt = LocalDateTime.now();
            user.persist();
            return authService.createToken(user, name + "-token");
        });
    }

    private String createOtherUserWithFullSetup(String name) {
        return QuarkusTransaction.requiringNew().call(() -> {
            User user = new User();
            user.tenantId = "test";
            user.authId = name;
            user.email = name + "@example.com";
            user.name = name;
            user.createdAt = LocalDateTime.now();
            user.lastLoginAt = LocalDateTime.now();
            user.persist();

            GpgKey key = new GpgKey();
            key.user = user;
            key.fingerprint = testFingerprint;
            key.keyId = testKeyId;
            key.publicKeyArmored = testArmoredKey;
            key.createdAt = LocalDateTime.now();
            key.persist();

            VerifiedEmail ve = new VerifiedEmail();
            ve.user = user;
            ve.email = "test@example.com";
            ve.verified = true;
            ve.verifiedAt = LocalDateTime.now();
            ve.createdAt = LocalDateTime.now();
            ve.persist();

            return authService.createToken(user, name + "-token");
        });
    }

    // --- auth tests ---

    @Test
    void negotiate_returns401_withoutAuth() {
        try (SubwayClient noAuth = new SubwayClient("localhost:" + testPort, null)) {
            assertThatThrownBy(() -> noAuth.negotiate("no-auth", List.of()))
                    .isInstanceOf(UnauthorizedException.class)
                    .satisfies(e -> assertThat(((UnauthorizedException) e).statusCode()).isEqualTo(401));
        }
    }

    @Test
    void negotiate_returns401_withInvalidToken() {
        try (SubwayClient badAuth = new SubwayClient("localhost:" + testPort,
                "sbwy_0000000000000000000000000000000000000000000000000000000000000000")) {
            assertThatThrownBy(() -> badAuth.negotiate("bad-auth", List.of()))
                    .isInstanceOf(UnauthorizedException.class)
                    .satisfies(e -> assertThat(((UnauthorizedException) e).statusCode()).isEqualTo(401));
        }
    }

    @Test
    void asyncUpload_returns401_withoutAuth() {
        try (SubwayClient noAuth = new SubwayClient("localhost:" + testPort, null)) {
            assertThatThrownBy(() -> noAuth.upload("no-auth", List.of()))
                    .isInstanceOf(UnauthorizedException.class)
                    .satisfies(e -> assertThat(((UnauthorizedException) e).statusCode()).isEqualTo(401));
        }
    }

    // --- publish pipeline tests ---

    @Test
    void publishWritesFilesToFilesystem() throws Exception {
        String releaseId = "rest-test-publish-fs";
        byte[] pomContent = validPom("io.quarkus.test", "publish-fs", "1.0", "pom");
        String pomPath = "io/quarkus/test/publish-fs/1.0/publish-fs-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        Path repoRoot = repositoryStorage.getRepoRoot(false);
        Path pomFile = repoRoot.resolve(pomPath);
        assertThat(pomFile).exists();
        assertThat(Files.readAllBytes(pomFile)).isEqualTo(pomContent);

        Path ascFile = repoRoot.resolve(pomPath + ".asc");
        assertThat(ascFile).exists();
    }

    @Test
    void publishGeneratesMavenMetadata() throws Exception {
        String releaseId = "rest-test-publish-metadata";
        byte[] pomContent = validPom("io.quarkus.test", "publish-metadata", "2.5", "pom");
        String pomPath = "io/quarkus/test/publish-metadata/2.5/publish-metadata-2.5.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        Path metadataFile = repositoryStorage.getRepoRoot(false)
                .resolve("io/quarkus/test/publish-metadata/maven-metadata.xml");
        assertThat(metadataFile).exists();
        String metadata = Files.readString(metadataFile);
        assertThat(metadata).contains("<groupId>io.quarkus.test</groupId>");
        assertThat(metadata).contains("<artifactId>publish-metadata</artifactId>");
        assertThat(metadata).contains("<version>2.5</version>");
        assertThat(metadata).contains("<latest>2.5</latest>");
        assertThat(metadata).contains("<release>2.5</release>");
    }

    @Test
    void publishedFilesServedOverHttp() throws Exception {
        String releaseId = "rest-test-publish-http";
        byte[] pomContent = validPom("io.quarkus.test", "publish-http", "1.0", "pom");
        String pomPath = "io/quarkus/test/publish-http/1.0/publish-http-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        HttpClient httpClient = HttpClient.newHttpClient();

        HttpResponse<byte[]> pomResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort + "/repo/releases/" + pomPath))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(pomResponse.statusCode()).isEqualTo(200);
        assertThat(pomResponse.body()).isEqualTo(pomContent);
        assertThat(pomResponse.headers().firstValue("Content-Type").orElse(""))
                .contains("application/xml");
        assertThat(pomResponse.headers().firstValue("Cache-Control").orElse(""))
                .contains("immutable");
        assertThat(pomResponse.headers().firstValue("ETag").orElse("")).isNotEmpty();
        assertThat(pomResponse.headers().firstValue("Last-Modified").orElse("")).isNotEmpty();

        HttpResponse<String> metaResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/repo/releases/io/quarkus/test/publish-http/maven-metadata.xml"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(metaResponse.statusCode()).isEqualTo(200);
        assertThat(metaResponse.body()).contains("<artifactId>publish-http</artifactId>");

        HttpResponse<String> notFoundResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/repo/releases/no/such/file.pom"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(notFoundResponse.statusCode()).isEqualTo(404);

        HttpResponse<String> traversalResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/repo/releases/../../../etc/passwd"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(traversalResponse.statusCode()).isIn(400, 404);
    }

    @Test
    void publishSetsPublishedStatus() throws Exception {
        String releaseId = "rest-test-publish-status";
        byte[] pomContent = validPom("io.quarkus.test", "publish-status", "1.0", "pom");
        String pomPath = "io/quarkus/test/publish-status/1.0/publish-status-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        StagingStatus status = QuarkusTransaction.requiringNew().call(() -> {
            StagingRepository repo = StagingRepository.findByReleaseId(releaseId);
            return repo.status;
        });
        assertThat(status).isEqualTo(StagingStatus.PUBLISHED);
    }

    @Test
    void searchFindsPublishedModules() throws Exception {
        String releaseId = "rest-test-search-index";
        byte[] pomContent = validPom("io.quarkus.test", "search-index", "3.0", "pom");
        String pomPath = "io/quarkus/test/search-index/3.0/search-index-3.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        HttpClient httpClient = HttpClient.newHttpClient();
        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort + "/?q=search-index"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("search-index");
        assertThat(response.body()).contains("io.quarkus.test");
        assertThat(response.body()).contains("3.0");
    }

    @Test
    void moduleDetailShowsPublishedModule() throws Exception {
        String releaseId = "rest-test-module-detail";
        byte[] pomContent = validPom("io.quarkus.test", "mod-detail", "1.0", "pom");
        String pomPath = "io/quarkus/test/mod-detail/1.0/mod-detail-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        HttpClient httpClient = HttpClient.newHttpClient();
        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/browse/module/io.quarkus.test/mod-detail/1.0"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("io.quarkus.test");
        assertThat(response.body()).contains("mod-detail");
        assertThat(response.body()).contains("1.0");
    }

    @Test
    void browseFilesShowsDirectoryListing() throws Exception {
        String releaseId = "rest-test-browse-files";
        byte[] pomContent = validPom("io.quarkus.test", "browse-files", "1.0", "pom");
        String pomPath = "io/quarkus/test/browse-files/1.0/browse-files-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        HttpClient httpClient = HttpClient.newHttpClient();

        HttpResponse<String> dirResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/browse/releases/io/quarkus/test/browse-files/1.0"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(dirResponse.statusCode()).isEqualTo(200);
        assertThat(dirResponse.body()).contains("browse-files-1.0.pom");
        assertThat(dirResponse.body()).contains("browse-files-1.0.pom.asc");

        HttpResponse<String> viewResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/browse/releases/view/" + pomPath))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(viewResponse.statusCode()).isEqualTo(200);
        assertThat(viewResponse.body()).contains("io.quarkus.test");
        assertThat(viewResponse.body()).contains("browse-files");
    }

    @Test
    void browseSnapshotShowsDirectoryListing() throws Exception {
        String releaseId = "rest-test-browse-snapshot";
        byte[] pomContent = validPom("io.quarkus.test", "browse-snap", "1.0-SNAPSHOT", "pom");
        String pomPath = "io/quarkus/test/browse-snap/1.0-SNAPSHOT/browse-snap-1.0-SNAPSHOT.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        HttpClient httpClient = HttpClient.newHttpClient();

        HttpResponse<String> moduleResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/browse/snapshots/io/quarkus/test/browse-snap"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(moduleResponse.statusCode()).isEqualTo(200);
        assertThat(moduleResponse.body()).doesNotContain("This directory is empty");
        assertThat(moduleResponse.body()).contains("1.0-SNAPSHOT");

        HttpResponse<String> versionResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/browse/snapshots/io/quarkus/test/browse-snap/1.0-SNAPSHOT"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(versionResponse.statusCode()).isEqualTo(200);
        assertThat(versionResponse.body()).contains("browse-snap-1.0-SNAPSHOT.pom");
    }

    @Test
    void modulesByGroupListsArtifacts() throws Exception {
        String releaseId = "rest-test-group-listing";
        byte[] pomContent = validPom("io.quarkus.test", "group-list", "2.0", "pom");
        String pomPath = "io/quarkus/test/group-list/2.0/group-list-2.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        HttpClient httpClient = HttpClient.newHttpClient();
        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/browse/module/io.quarkus.test"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("io.quarkus.test");
        assertThat(response.body()).contains("group-list");
    }

    @Test
    void moduleVersionsListsVersions() throws Exception {
        String releaseId = "rest-test-version-listing";
        byte[] pomContent = validPom("io.quarkus.test", "ver-list", "1.0", "pom");
        String pomPath = "io/quarkus/test/ver-list/1.0/ver-list-1.0.pom";

        List<ManifestEntry> manifest = new ArrayList<>();
        List<UploadEntry> uploads = new ArrayList<>();
        addSigned(pomPath, pomContent, manifest, uploads);

        subwayClient.negotiate(releaseId, manifest);
        subwayClient.upload(releaseId, uploads);
        CommitResult commit = subwayClient.commit(releaseId);
        assertThat(commit.success()).isTrue();

        awaitPublished(releaseId);

        HttpClient httpClient = HttpClient.newHttpClient();
        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + testPort
                                + "/browse/module/io.quarkus.test/ver-list"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("ver-list");
        assertThat(response.body()).contains("1.0");
    }

    private void awaitPublished(String releaseId) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            StagingStatus status = QuarkusTransaction.requiringNew().call(() -> {
                StagingRepository repo = StagingRepository.findByReleaseId(releaseId);
                return repo != null ? repo.status : null;
            });
            if (status == StagingStatus.PUBLISHED || status == StagingStatus.FAILED) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for publish of " + releaseId);
    }
}
