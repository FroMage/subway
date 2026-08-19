package io.quarkus.subway.cli;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class MavenSettingsTest {

    @TempDir
    Path tempDir;

    @Test
    void writeCreatesNewSettingsFile() throws Exception {
        Path settings = tempDir.resolve("settings.xml");
        MavenSettings.writeServerPassword(settings, "subway", "sbwy_testtoken");

        String content = Files.readString(settings);
        assertThat(content).contains("<id>subway</id>");
        assertThat(content).contains("<password>sbwy_testtoken</password>");

        String password = MavenSettings.readServerPassword(settings, "subway");
        assertThat(password).isEqualTo("sbwy_testtoken");
    }

    @Test
    void readReturnsNullWhenFileDoesNotExist() throws Exception {
        Path settings = tempDir.resolve("nonexistent.xml");
        assertThat(MavenSettings.readServerPassword(settings, "subway")).isNull();
    }

    @Test
    void readReturnsNullWhenServerNotPresent() throws Exception {
        Path settings = tempDir.resolve("settings.xml");
        Files.writeString(settings,
                "<settings><servers><server><id>other</id><password>x</password></server></servers></settings>");
        assertThat(MavenSettings.readServerPassword(settings, "subway")).isNull();
    }

    @Test
    void writeUpdatesExistingServer() throws Exception {
        Path settings = tempDir.resolve("settings.xml");
        Files.writeString(settings,
                "<settings><servers><server><id>subway</id><password>old</password></server></servers></settings>");

        MavenSettings.writeServerPassword(settings, "subway", "new_token");

        String password = MavenSettings.readServerPassword(settings, "subway");
        assertThat(password).isEqualTo("new_token");
    }

    @Test
    void writePreservesOtherServers() throws Exception {
        Path settings = tempDir.resolve("settings.xml");
        Files.writeString(settings,
                "<settings><servers>"
                        + "<server><id>central</id><password>central_pw</password></server>"
                        + "</servers></settings>");

        MavenSettings.writeServerPassword(settings, "subway", "sbwy_token");

        String content = Files.readString(settings);
        assertThat(content).contains("<id>central</id>");
        assertThat(content).contains("<password>central_pw</password>");
        assertThat(content).contains("<id>subway</id>");
        assertThat(content).contains("<password>sbwy_token</password>");
    }

    @Test
    void writeAddsServersElementWhenMissing() throws Exception {
        Path settings = tempDir.resolve("settings.xml");
        Files.writeString(settings, "<settings></settings>");

        MavenSettings.writeServerPassword(settings, "subway", "sbwy_token");

        String password = MavenSettings.readServerPassword(settings, "subway");
        assertThat(password).isEqualTo("sbwy_token");
    }

    @Test
    void writeProducesCleanIndentation() throws Exception {
        Path settings = tempDir.resolve("settings.xml");
        MavenSettings.writeServerPassword(settings, "subway", "sbwy_token");

        String content = Files.readString(settings);
        assertThat(content).doesNotContain("\n\n");
        assertThat(content).contains("  <servers>\n    <server>\n      <id>subway</id>");
    }

    @Test
    void writeCleansBloatedExistingFile() throws Exception {
        Path settings = tempDir.resolve("settings.xml");
        // Simulate the old bloated format with extra newlines
        Files.writeString(settings,
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                        + "<settings xmlns=\"http://maven.apache.org/SETTINGS/1.2.0\">\n"
                        + "\n\n  <servers>\n\n\n    <server>\n\n\n"
                        + "      <id>subway</id>\n\n\n"
                        + "      <password>old</password>\n\n\n"
                        + "    </server>\n\n\n  </servers>\n\n\n</settings>\n");

        MavenSettings.writeServerPassword(settings, "subway", "new_token");

        String content = Files.readString(settings);
        assertThat(content).doesNotContain("\n\n");
        assertThat(MavenSettings.readServerPassword(settings, "subway")).isEqualTo("new_token");
    }

    @Test
    void writeCreatesParentDirectories() throws Exception {
        Path settings = tempDir.resolve("sub/dir/settings.xml");
        MavenSettings.writeServerPassword(settings, "subway", "sbwy_token");

        assertThat(settings).exists();
        String password = MavenSettings.readServerPassword(settings, "subway");
        assertThat(password).isEqualTo("sbwy_token");
    }
}
