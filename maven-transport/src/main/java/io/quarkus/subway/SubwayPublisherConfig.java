package io.quarkus.subway;

import eu.maveniverse.maven.njord.shared.SessionConfig;

public class SubwayPublisherConfig {

    private static final String KEY_PREFIX = "njord.publisher.subway.";

    private final String serverTarget;
    private final String token;

    public SubwayPublisherConfig(SessionConfig config) {
        this.serverTarget = getProperty(config, "serverTarget");
        this.token = getProperty(config, "token");
    }

    /** gRPC target in host:port form, e.g. "repo.quarkus.io:9090" */
    public String serverTarget() {
        return serverTarget;
    }

    public String token() {
        return token;
    }

    private static String requireProperty(SessionConfig config, String key) {
        String fullKey = KEY_PREFIX + key;
        String value = config.effectiveProperties().get(fullKey);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Required property '" + fullKey + "' is not set");
        }
        return value.trim();
    }

    private static String getProperty(SessionConfig config, String key) {
        String fullKey = KEY_PREFIX + key;
        String value = config.effectiveProperties().get(fullKey);
        return value != null ? value.trim() : null;
    }
}
