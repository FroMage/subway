package io.quarkus.subway;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import eu.maveniverse.maven.njord.shared.SessionConfig;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SubwayPublisherConfig {

    private static final Logger log = LoggerFactory.getLogger(SubwayPublisherConfig.class);

    private static final String KEY_PREFIX = "njord.publisher.subway.";
    private static final String CONFIG_DIR = ".config/subway";
    private static final String CONFIG_FILE = "config.properties";

    private final String serverTarget;
    private final String token;

    public SubwayPublisherConfig(SessionConfig config) {
        Properties userConfig = loadUserConfig();

        String propertyTarget = getProperty(config, "serverTarget");
        if (propertyTarget != null) {
            this.serverTarget = propertyTarget;
        } else {
            String serverUrl = userConfig.getProperty("server");
            if (serverUrl != null) {
                this.serverTarget = extractServerTarget(serverUrl);
                log.debug("Subway: using server target from {}", configPath());
            } else {
                this.serverTarget = null;
            }
        }

        String propertyToken = getProperty(config, "token");
        if (propertyToken != null) {
            log.debug("Subway: using token from njord.publisher.subway.token property");
            this.token = propertyToken;
        } else {
            String configToken = userConfig.getProperty("token");
            if (configToken != null) {
                log.debug("Subway: using token from {}", configPath());
                this.token = configToken;
            } else {
                log.warn("Subway: no token found. Run 'subway login' to set up authentication.");
                this.token = null;
            }
        }
    }

    public String serverTarget() {
        return serverTarget;
    }

    public String token() {
        return token;
    }

    private static Properties loadUserConfig() {
        Properties props = new Properties();
        Path path = configPath();
        if (Files.isRegularFile(path)) {
            try (var reader = Files.newBufferedReader(path)) {
                props.load(reader);
            } catch (IOException e) {
                log.debug("Subway: failed to read {}: {}", path, e.getMessage());
            }
        }
        return props;
    }

    private static Path configPath() {
        return Path.of(System.getProperty("user.home"), CONFIG_DIR, CONFIG_FILE);
    }

    static String extractServerTarget(String serverUrl) {
        try {
            URI uri = URI.create(serverUrl);
            String host = uri.getHost();
            int port = uri.getPort();
            if (port > 0) {
                return host + ":" + port;
            }
            if ("https".equals(uri.getScheme())) {
                return host + ":443";
            }
            return host + ":80";
        } catch (Exception e) {
            return serverUrl.replaceAll("^https?://", "");
        }
    }

    private static String getProperty(SessionConfig config, String key) {
        String fullKey = KEY_PREFIX + key;
        String value = config.effectiveProperties().get(fullKey);
        return value != null ? value.trim() : null;
    }
}
