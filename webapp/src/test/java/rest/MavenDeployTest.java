package rest;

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
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyEncryptorBuilder;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import util.PATAuthService;
import util.RepositoryStorage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MavenDeployTest {

    @ConfigProperty(name = "quarkus.http.test-port")
    int testPort;

    @Inject
    PATAuthService authService;

    @Inject
    RepositoryStorage repositoryStorage;

    private String testToken;
    private String armoredSecretKey;

    @BeforeAll
    @Transactional
    void setup() throws Exception {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }

        User user = new User();
        user.tenantId = "test";
        user.authId = "mvn-deploy-test-user";
        user.email = "mvn-deploy@example.com";
        user.name = "Maven Deploy Test";
        user.createdAt = LocalDateTime.now();
        user.lastLoginAt = LocalDateTime.now();
        user.persist();

        testToken = authService.createToken(user, "mvn-deploy-test-token");

        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        PGPKeyPair pgpKeyPair = new JcaPGPKeyPair(
                PGPPublicKey.RSA_GENERAL, kpg.generateKeyPair(), new Date());

        PGPSecretKey secretKey = new PGPSecretKey(
                PGPSignature.DEFAULT_CERTIFICATION, pgpKeyPair, "mvn-deploy-test@example.com",
                new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA256),
                null, null,
                new JcaPGPContentSignerBuilder(pgpKeyPair.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256),
                new JcePBESecretKeyEncryptorBuilder(0).build(new char[0]));

        PGPPublicKey pubKey = secretKey.getPublicKey();
        String fingerprint = org.bouncycastle.util.encoders.Hex.toHexString(pubKey.getFingerprint()).toUpperCase();
        String keyId = String.format("%016X", pubKey.getKeyID());

        ByteArrayOutputStream secretOut = new ByteArrayOutputStream();
        try (ArmoredOutputStream aos = new ArmoredOutputStream(secretOut)) {
            new PGPSecretKeyRing(List.of(secretKey)).encode(aos);
        }
        armoredSecretKey = secretOut.toString(StandardCharsets.UTF_8);

        ByteArrayOutputStream pubOut = new ByteArrayOutputStream();
        try (ArmoredOutputStream aos = new ArmoredOutputStream(pubOut)) {
            new PGPPublicKeyRing(List.of(pubKey)).encode(aos);
        }
        String armoredPublicKey = pubOut.toString(StandardCharsets.UTF_8);

        GpgKey gpgKey = new GpgKey();
        gpgKey.user = user;
        gpgKey.fingerprint = fingerprint;
        gpgKey.keyId = keyId;
        gpgKey.publicKeyArmored = armoredPublicKey;
        gpgKey.createdAt = LocalDateTime.now();
        gpgKey.persist();

        VerifiedEmail ve = new VerifiedEmail();
        ve.user = user;
        ve.email = "mvn-deploy-test@example.com";
        ve.verified = true;
        ve.verifiedAt = LocalDateTime.now();
        ve.createdAt = LocalDateTime.now();
        ve.persist();

        Namespace ns = new Namespace();
        ns.user = user;
        ns.groupId = "io.quarkus.subway.test";
        ns.domain = "test.subway.quarkus.io";
        ns.verified = true;
        ns.verifiedAt = LocalDateTime.now();
        ns.createdAt = LocalDateTime.now();
        ns.persist();
    }

    @Test
    void deployRelease() throws Exception {
        Path projectDir = createTestProject("deploy-release", "1.0", testToken);

        MavenResult result = runMavenDeploy(projectDir, testToken);

        assertThat(result.exitCode)
                .as("mvn deploy should succeed.\nOutput:\n%s", result.output)
                .isEqualTo(0);
        assertThat(result.output).contains("BUILD SUCCESS");

        awaitPublished("deploy-release");

        Path pomFile = repositoryStorage.getRepoRoot(false)
                .resolve("io/quarkus/subway/test/deploy-release/1.0/deploy-release-1.0.pom");
        assertThat(pomFile).exists();
    }

    @Test
    void deploySnapshot() throws Exception {
        Path projectDir = createTestProject("deploy-snapshot", "1.0-SNAPSHOT", testToken);

        MavenResult result = runMavenDeploy(projectDir, testToken);

        assertThat(result.exitCode)
                .as("mvn deploy should succeed.\nOutput:\n%s", result.output)
                .isEqualTo(0);
        assertThat(result.output).contains("BUILD SUCCESS");
    }

    @Test
    void redeploySnapshot() throws Exception {
        Path projectDir = createTestProject("redeploy-snap", "1.0-SNAPSHOT", testToken);

        MavenResult first = runMavenDeploy(projectDir, testToken);
        assertThat(first.exitCode)
                .as("first deploy should succeed.\nOutput:\n%s", first.output)
                .isEqualTo(0);

        MavenResult second = runMavenDeploy(projectDir, testToken);
        assertThat(second.exitCode)
                .as("second deploy should succeed.\nOutput:\n%s", second.output)
                .isEqualTo(0);
        assertThat(second.output).contains("BUILD SUCCESS");
    }

    @Test
    void deployFailsWithBadToken() throws Exception {
        Path projectDir = createTestProject("deploy-bad-auth", "1.0");

        MavenResult result = runMavenDeploy(projectDir, "sbwy_bad_token_value_that_does_not_exist_anywhere");

        assertThat(result.exitCode)
                .as("mvn deploy should fail with bad token")
                .isNotEqualTo(0);
    }

    @Test
    void deployFailsWithNoToken() throws Exception {
        Path projectDir = createTestProject("deploy-no-auth", "1.0");

        MavenResult result = runMavenDeploy(projectDir, null);

        assertThat(result.exitCode)
                .as("mvn deploy should fail without token")
                .isNotEqualTo(0);
    }

    @Test
    void deployFailsWithUnregisteredNamespace() throws Exception {
        Path projectDir = createTestProject("deploy-bad-ns", "1.0",
                "com.unauthorized.namespace", "deploy-bad-ns");

        MavenResult result = runMavenDeploy(projectDir, testToken);

        assertThat(result.exitCode)
                .as("mvn deploy should fail with unregistered namespace")
                .isNotEqualTo(0);
    }

    private Path createTestProject(String artifactId, String version) throws IOException {
        return createTestProject(artifactId, version, "io.quarkus.subway.test", artifactId, null);
    }

    private Path createTestProject(String artifactId, String version, String token) throws IOException {
        return createTestProject(artifactId, version, "io.quarkus.subway.test", artifactId, token);
    }

    private Path createTestProject(String artifactId, String version,
            String groupId, String name) throws IOException {
        return createTestProject(artifactId, version, groupId, name, null);
    }

    private Path createTestProject(String artifactId, String version,
            String groupId, String name, String token) throws IOException {
        Path projectDir = Files.createTempDirectory("subway-mvn-test-");

        String pom = "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"\n"
                + "         xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"\n"
                + "         xsi:schemaLocation=\"http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd\">\n"
                + "    <modelVersion>4.0.0</modelVersion>\n"
                + "    <groupId>" + groupId + "</groupId>\n"
                + "    <artifactId>" + artifactId + "</artifactId>\n"
                + "    <version>" + version + "</version>\n"
                + "    <packaging>pom</packaging>\n"
                + "    <name>" + name + "</name>\n"
                + "    <description>Test artifact for Maven deploy integration test</description>\n"
                + "    <url>https://example.com/" + artifactId + "</url>\n"
                + "    <licenses>\n"
                + "        <license><name>Apache-2.0</name></license>\n"
                + "    </licenses>\n"
                + "    <developers>\n"
                + "        <developer><name>Test Developer</name></developer>\n"
                + "    </developers>\n"
                + "    <scm>\n"
                + "        <url>https://example.com/repo</url>\n"
                + "    </scm>\n"
                + "    <distributionManagement>\n"
                + "        <repository>\n"
                + "            <id>subway</id>\n"
                + "            <url>njord:</url>\n"
                + "        </repository>\n"
                + "        <snapshotRepository>\n"
                + "            <id>subway</id>\n"
                + "            <url>njord:</url>\n"
                + "        </snapshotRepository>\n"
                + "    </distributionManagement>\n"
                + "</project>\n";
        Files.writeString(projectDir.resolve("pom.xml"), pom);

        Path mvnDir = projectDir.resolve(".mvn");
        Files.createDirectories(mvnDir);

        String extensionsXml = "<extensions>\n"
                + "    <extension>\n"
                + "        <groupId>io.quarkus.subway</groupId>\n"
                + "        <artifactId>subway-njord-extension</artifactId>\n"
                + "        <version>1.0.0-SNAPSHOT</version>\n"
                + "    </extension>\n"
                + "</extensions>\n";
        Files.writeString(mvnDir.resolve("extensions.xml"), extensionsXml);

        String serverTarget = "localhost:" + testPort;
        String mavenConfig = "-Dnjord.releaseUrl=njord:\n"
                + "-Dnjord.snapshotUrl=njord:\n"
                + "-Dnjord.autoPublish=true\n"
                + "-Dnjord.publisher=subway\n"
                + "-Dnjord.publisher.subway.serverTarget=" + serverTarget + "\n";

        if (token != null) {
            mavenConfig += "-Dnjord.publisher.subway.token=" + token + "\n";
        }

        Files.writeString(mvnDir.resolve("maven.config"), mavenConfig);

        return projectDir;
    }

    private Path createSettingsXml(String token) throws IOException {
        Path settingsFile = Files.createTempFile("subway-test-settings-", ".xml");
        String settings;
        if (token != null) {
            settings = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<settings xmlns=\"http://maven.apache.org/SETTINGS/1.2.0\">\n"
                    + "  <servers>\n"
                    + "    <server>\n"
                    + "      <id>subway</id>\n"
                    + "      <password>" + token + "</password>\n"
                    + "    </server>\n"
                    + "  </servers>\n"
                    + "</settings>\n";
        } else {
            settings = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<settings xmlns=\"http://maven.apache.org/SETTINGS/1.2.0\">\n"
                    + "</settings>\n";
        }
        Files.writeString(settingsFile, settings);
        return settingsFile;
    }

    /** The Maven running this build if known, otherwise whatever {@code mvn} is on the PATH. */
    private static String mvnExecutable() {
        String mavenHome = System.getProperty("maven.home");
        if (mavenHome != null) {
            Path mvn = Path.of(mavenHome, "bin", "mvn");
            if (Files.isExecutable(mvn)) {
                return mvn.toString();
            }
        }
        return "mvn";
    }

    private MavenResult runMavenDeploy(Path projectDir, String token) throws Exception {
        Path settingsFile = createSettingsXml(token);

        ProcessBuilder pb = new ProcessBuilder(
                mvnExecutable(), "deploy",
                "-s", settingsFile.toAbsolutePath().toString(),
                "-B", "-e",
                "--no-transfer-progress");
        pb.directory(projectDir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("MAVEN_GPG_KEY", armoredSecretKey);
        pb.environment().put("MAVEN_GPG_PASSPHRASE", "");

        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = proc.waitFor(120, TimeUnit.SECONDS);
        if (!finished) {
            proc.destroyForcibly();
            return new MavenResult(-1, output + "\n[TIMEOUT after 120s]");
        }

        Files.deleteIfExists(settingsFile);

        return new MavenResult(proc.exitValue(), output);
    }

    private void awaitPublished(String artifactId) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            StagingStatus status = QuarkusTransaction.requiringNew().call(() -> {
                List<StagingRepository> repos = StagingRepository.listAll();
                for (StagingRepository repo : repos) {
                    if (repo.releaseId != null && repo.releaseId.contains(artifactId)) {
                        return repo.status;
                    }
                }
                return null;
            });
            if (status == StagingStatus.PUBLISHED) {
                return;
            }
            if (status == StagingStatus.FAILED) {
                throw new AssertionError("Publish FAILED for " + artifactId);
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Timed out waiting for publish of " + artifactId);
    }

    record MavenResult(int exitCode, String output) {
    }
}
