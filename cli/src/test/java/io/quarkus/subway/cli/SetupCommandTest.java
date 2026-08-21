package io.quarkus.subway.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SetupCommandTest {

    @TempDir
    Path tempDir;

    private SetupCommand cmd;

    @BeforeEach
    void setUp() {
        cmd = new SetupCommand();
        cmd.projectDir = tempDir;
        SubwayConfig.configPath = tempDir.resolve("subway-config.properties");
    }

    @AfterEach
    void tearDown() {
        SubwayConfig.configPath = null;
    }

    // --- extractGroupId ---

    @Test
    void extractsGroupIdDirectlyFromProject() {
        String pom = "<project>\n"
                + "  <groupId>io.quarkus.test</groupId>\n"
                + "  <artifactId>my-lib</artifactId>\n"
                + "</project>";
        assertThat(SetupCommand.extractGroupId(pom)).isEqualTo("io.quarkus.test");
    }

    @Test
    void extractsGroupIdFromParentWhenProjectLevelMissing() {
        String pom = "<project>\n"
                + "  <parent>\n"
                + "    <groupId>io.quarkus</groupId>\n"
                + "    <artifactId>quarkus-parent</artifactId>\n"
                + "    <version>1.0</version>\n"
                + "  </parent>\n"
                + "  <artifactId>my-ext</artifactId>\n"
                + "</project>";
        assertThat(SetupCommand.extractGroupId(pom)).isEqualTo("io.quarkus");
    }

    @Test
    void prefersProjectGroupIdOverParent() {
        String pom = "<project>\n"
                + "  <parent>\n"
                + "    <groupId>io.quarkus</groupId>\n"
                + "    <artifactId>quarkus-parent</artifactId>\n"
                + "    <version>1.0</version>\n"
                + "  </parent>\n"
                + "  <groupId>io.quarkus.ext</groupId>\n"
                + "  <artifactId>my-ext</artifactId>\n"
                + "</project>";
        assertThat(SetupCommand.extractGroupId(pom)).isEqualTo("io.quarkus.ext");
    }

    @Test
    void ignoresGroupIdInDependencies() {
        String pom = "<project>\n"
                + "  <parent>\n"
                + "    <groupId>io.quarkus</groupId>\n"
                + "    <artifactId>parent</artifactId>\n"
                + "    <version>1.0</version>\n"
                + "  </parent>\n"
                + "  <artifactId>my-ext</artifactId>\n"
                + "  <dependencies>\n"
                + "    <dependency>\n"
                + "      <groupId>org.apache.commons</groupId>\n"
                + "      <artifactId>commons-lang3</artifactId>\n"
                + "    </dependency>\n"
                + "  </dependencies>\n"
                + "</project>";
        assertThat(SetupCommand.extractGroupId(pom)).isEqualTo("io.quarkus");
    }

    @Test
    void ignoresGroupIdInBuildExtensions() {
        String pom = "<project>\n"
                + "  <parent>\n"
                + "    <groupId>io.quarkus</groupId>\n"
                + "    <artifactId>quarkus-parent</artifactId>\n"
                + "    <version>999-SNAPSHOT</version>\n"
                + "  </parent>\n"
                + "  <artifactId>quarkus-build-parent</artifactId>\n"
                + "  <build>\n"
                + "    <extensions>\n"
                + "      <extension>\n"
                + "        <groupId>io.quarkus.bot</groupId>\n"
                + "        <artifactId>build-reporter-maven-extension</artifactId>\n"
                + "        <version>3.13.1</version>\n"
                + "      </extension>\n"
                + "    </extensions>\n"
                + "  </build>\n"
                + "</project>";
        assertThat(SetupCommand.extractGroupId(pom)).isEqualTo("io.quarkus");
    }

    @Test
    void ignoresGroupIdInPluginManagement() {
        String pom = "<project>\n"
                + "  <groupId>io.quarkus</groupId>\n"
                + "  <artifactId>my-lib</artifactId>\n"
                + "  <build>\n"
                + "    <pluginManagement>\n"
                + "      <plugins>\n"
                + "        <plugin>\n"
                + "          <groupId>org.apache.maven.plugins</groupId>\n"
                + "          <artifactId>maven-compiler-plugin</artifactId>\n"
                + "        </plugin>\n"
                + "      </plugins>\n"
                + "    </pluginManagement>\n"
                + "  </build>\n"
                + "</project>";
        assertThat(SetupCommand.extractGroupId(pom)).isEqualTo("io.quarkus");
    }

    @Test
    void returnsNullForEmptyPom() {
        assertThat(SetupCommand.extractGroupId("<project></project>")).isNull();
    }

    // --- extractServerTarget ---

    @Test
    void extractsHostAndPort() {
        assertThat(SetupCommand.extractServerTarget("http://localhost:8080")).isEqualTo("localhost:8080");
    }

    @Test
    void defaultsTo443ForHttps() {
        assertThat(SetupCommand.extractServerTarget("https://subway.example.com")).isEqualTo("subway.example.com:443");
    }

    @Test
    void defaultsTo80ForHttp() {
        assertThat(SetupCommand.extractServerTarget("http://subway.example.com")).isEqualTo("subway.example.com:80");
    }

    @Test
    void preservesExplicitPort() {
        assertThat(SetupCommand.extractServerTarget("https://subway.example.com:9443"))
                .isEqualTo("subway.example.com:9443");
    }

    // --- setupExtensionsXml ---

    @Test
    void createsExtensionsXmlWhenMissing() throws Exception {
        Path mvnDir = tempDir.resolve(".mvn");
        cmd.setupExtensionsXml(mvnDir);

        String content = Files.readString(mvnDir.resolve("extensions.xml"));
        assertThat(content).contains("subway-njord-extension");
        assertThat(content).contains("<groupId>io.quarkus.subway</groupId>");
    }

    @Test
    void appendsExtensionToExistingFile() throws Exception {
        Path mvnDir = tempDir.resolve(".mvn");
        Files.createDirectories(mvnDir);
        Files.writeString(mvnDir.resolve("extensions.xml"),
                "<extensions>\n"
                        + "    <extension>\n"
                        + "        <groupId>other</groupId>\n"
                        + "        <artifactId>other-ext</artifactId>\n"
                        + "        <version>1.0</version>\n"
                        + "    </extension>\n"
                        + "</extensions>\n");

        cmd.setupExtensionsXml(mvnDir);

        String content = Files.readString(mvnDir.resolve("extensions.xml"));
        assertThat(content).contains("other-ext");
        assertThat(content).contains("subway-njord-extension");
    }

    @Test
    void skipsExtensionWhenAlreadyPresent() throws Exception {
        Path mvnDir = tempDir.resolve(".mvn");
        Files.createDirectories(mvnDir);
        String original = "<extensions>\n"
                + "    <extension>\n"
                + "        <groupId>io.quarkus.subway</groupId>\n"
                + "        <artifactId>subway-njord-extension</artifactId>\n"
                + "        <version>1.0.0-SNAPSHOT</version>\n"
                + "    </extension>\n"
                + "</extensions>\n";
        Files.writeString(mvnDir.resolve("extensions.xml"), original);

        cmd.setupExtensionsXml(mvnDir);

        assertThat(Files.readString(mvnDir.resolve("extensions.xml"))).isEqualTo(original);
    }
}
