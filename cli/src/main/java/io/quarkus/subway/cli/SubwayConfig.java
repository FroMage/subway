package io.quarkus.subway.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public class SubwayConfig {

    private static final String CONFIG_DIR = ".config/subway";
    private static final String CONFIG_FILE = "config.properties";

    static Path configPath;

    static Path getConfigPath() {
        if (configPath != null) {
            return configPath;
        }
        return Path.of(System.getProperty("user.home"), CONFIG_DIR, CONFIG_FILE);
    }

    public static void saveServer(String server) throws IOException {
        Properties props = load();
        props.setProperty("server", server);
        save(props);
    }

    public static String getServer() {
        try {
            Properties props = load();
            return props.getProperty("server");
        } catch (IOException e) {
            return null;
        }
    }

    public static void saveToken(String token) throws IOException {
        Properties props = load();
        props.setProperty("token", token);
        save(props);
    }

    public static String getToken() {
        try {
            Properties props = load();
            return props.getProperty("token");
        } catch (IOException e) {
            return null;
        }
    }

    private static Properties load() throws IOException {
        Properties props = new Properties();
        Path path = getConfigPath();
        if (Files.isRegularFile(path)) {
            try (var reader = Files.newBufferedReader(path)) {
                props.load(reader);
            }
        }
        return props;
    }

    private static void save(Properties props) throws IOException {
        Path path = getConfigPath();
        Files.createDirectories(path.getParent());
        try (var writer = Files.newBufferedWriter(path)) {
            props.store(writer, "Subway CLI configuration");
        }
    }
}
