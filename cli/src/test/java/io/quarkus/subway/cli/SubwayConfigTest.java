package io.quarkus.subway.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SubwayConfigTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        SubwayConfig.configPath = tempDir.resolve("config.properties");
    }

    @AfterEach
    void tearDown() {
        SubwayConfig.configPath = null;
    }

    @Test
    void returnsNullWhenNoConfigFileExists() {
        assertThat(SubwayConfig.getServer()).isNull();
    }

    @Test
    void savesAndReadsServer() throws Exception {
        SubwayConfig.saveServer("https://subway.example.com");
        assertThat(SubwayConfig.getServer()).isEqualTo("https://subway.example.com");
    }

    @Test
    void overwritesExistingServer() throws Exception {
        SubwayConfig.saveServer("https://old.example.com");
        SubwayConfig.saveServer("https://new.example.com");
        assertThat(SubwayConfig.getServer()).isEqualTo("https://new.example.com");
    }

    @Test
    void createsParentDirectories() throws Exception {
        SubwayConfig.configPath = tempDir.resolve("a/b/config.properties");
        SubwayConfig.saveServer("https://subway.example.com");
        assertThat(Files.isRegularFile(SubwayConfig.configPath)).isTrue();
        assertThat(SubwayConfig.getServer()).isEqualTo("https://subway.example.com");
    }

    @Test
    void preservesOtherProperties() throws Exception {
        SubwayConfig.saveServer("https://subway.example.com");

        // Manually add another property to the file
        var props = new java.util.Properties();
        try (var reader = Files.newBufferedReader(SubwayConfig.configPath)) {
            props.load(reader);
        }
        props.setProperty("other", "value");
        try (var writer = Files.newBufferedWriter(SubwayConfig.configPath)) {
            props.store(writer, null);
        }

        // Saving server again should preserve the other property
        SubwayConfig.saveServer("https://updated.example.com");

        props = new java.util.Properties();
        try (var reader = Files.newBufferedReader(SubwayConfig.configPath)) {
            props.load(reader);
        }
        assertThat(props.getProperty("server")).isEqualTo("https://updated.example.com");
        assertThat(props.getProperty("other")).isEqualTo("value");
    }

    // --- token ---

    @Test
    void returnsNullTokenWhenNoConfigFileExists() {
        assertThat(SubwayConfig.getToken()).isNull();
    }

    @Test
    void savesAndReadsToken() throws Exception {
        SubwayConfig.saveToken("ghp_abc123");
        assertThat(SubwayConfig.getToken()).isEqualTo("ghp_abc123");
    }

    @Test
    void overwritesExistingToken() throws Exception {
        SubwayConfig.saveToken("old-token");
        SubwayConfig.saveToken("new-token");
        assertThat(SubwayConfig.getToken()).isEqualTo("new-token");
    }

    @Test
    void tokenAndServerAreIndependent() throws Exception {
        SubwayConfig.saveServer("https://subway.example.com");
        SubwayConfig.saveToken("my-token");
        assertThat(SubwayConfig.getServer()).isEqualTo("https://subway.example.com");
        assertThat(SubwayConfig.getToken()).isEqualTo("my-token");
    }

    @Test
    void savingTokenPreservesServer() throws Exception {
        SubwayConfig.saveServer("https://subway.example.com");
        SubwayConfig.saveToken("my-token");
        assertThat(SubwayConfig.getServer()).isEqualTo("https://subway.example.com");
    }

    @Test
    void savingServerPreservesToken() throws Exception {
        SubwayConfig.saveToken("my-token");
        SubwayConfig.saveServer("https://subway.example.com");
        assertThat(SubwayConfig.getToken()).isEqualTo("my-token");
    }
}
