package io.quarkus.subway;

import eu.maveniverse.maven.njord.shared.SessionConfig;

import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.repository.Authentication;
import org.eclipse.aether.repository.AuthenticationContext;
import org.eclipse.aether.repository.AuthenticationSelector;
import org.eclipse.aether.repository.RemoteRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SubwayPublisherConfig {

    private static final Logger log = LoggerFactory.getLogger(SubwayPublisherConfig.class);

    private static final String KEY_PREFIX = "njord.publisher.subway.";
    private static final String SERVER_ID = "subway";

    private final String serverTarget;
    private final String token;

    public SubwayPublisherConfig(SessionConfig config) {
        this.serverTarget = getProperty(config, "serverTarget");

        String propertyToken = getProperty(config, "token");
        if (propertyToken != null) {
            log.debug("Subway: using token from njord.publisher.subway.token property");
            this.token = propertyToken;
        } else {
            this.token = getServerPassword(config);
            if (this.token != null) {
                log.debug("Subway: using token from settings.xml server '{}'", SERVER_ID);
            } else {
                log.warn("Subway: no token found. Set njord.publisher.subway.token or add a <server>"
                        + " with <id>{}</id> to settings.xml. Run 'subway login' to set up authentication.",
                        SERVER_ID);
            }
        }
    }

    public String serverTarget() {
        return serverTarget;
    }

    public String token() {
        return token;
    }

    private static String getServerPassword(SessionConfig config) {
        RepositorySystemSession session = config.session();
        log.info("Subway: session type = {}", session.getClass().getName());

        AuthenticationSelector selector = session.getAuthenticationSelector();
        log.info("Subway: authSelector type = {}", selector != null ? selector.getClass().getName() : "null");

        RemoteRepository repo = new RemoteRepository.Builder(SERVER_ID, "default", "https://dummy").build();

        if (selector != null) {
            Authentication auth = selector.getAuthentication(repo);
            log.info("Subway: auth for server '{}' = {}", SERVER_ID,
                    auth != null ? auth.getClass().getName() : "null");
        }

        try (AuthenticationContext ctx = AuthenticationContext.forRepository(session, repo)) {
            log.info("Subway: AuthenticationContext = {}", ctx != null ? "present" : "null");
            if (ctx != null) {
                String password = ctx.get(AuthenticationContext.PASSWORD);
                log.info("Subway: password from context = {}", password != null ? "(set, length=" + password.length() + ")" : "null");
                return password;
            }
        }

        log.info("Subway: also checking serverConfiguration('{}')...", SERVER_ID);
        config.serverConfiguration(SERVER_ID).ifPresent(m ->
                log.info("Subway: serverConfiguration keys = {}", m.keySet()));

        return null;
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
