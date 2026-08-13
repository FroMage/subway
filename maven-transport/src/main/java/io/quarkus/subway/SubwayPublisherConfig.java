package io.quarkus.subway;

import java.util.Map;

import eu.maveniverse.maven.njord.shared.SessionConfig;

public class SubwayPublisherConfig {

    private static final String KEY_PREFIX = "njord.publisher.subway.";
    private static final String SERVER_ID = "subway";

    private final String serverTarget;
    private final String token;
    private final boolean benchmarks;

    public SubwayPublisherConfig(SessionConfig config) {
        this.serverTarget = getProperty(config, "serverTarget");

        String propertyToken = getProperty(config, "token");
        if (propertyToken != null) {
            this.token = propertyToken;
        } else {
            this.token = getServerPassword(config);
        }

        this.benchmarks = "true".equalsIgnoreCase(getProperty(config, "benchmarks"));
    }

    /** gRPC target in host:port form, e.g. "repo.quarkus.io:9090" */
    public String serverTarget() {
        return serverTarget;
    }

    public String token() {
        return token;
    }

    public boolean benchmarks() {
        return benchmarks;
    }

    private static String getServerPassword(SessionConfig config) {
        return config.serverConfiguration(SERVER_ID)
                .map(m -> m.get("password"))
                .orElse(null);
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
