package rest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.quarkiverse.renarde.Controller;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.Path;

import model.ModuleMetadata;

import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.resteasy.reactive.RestQuery;

public class PublicResource extends Controller {

    @ConfigProperty(name = "quarkus.http.host", defaultValue = "localhost")
    String httpHost;

    @ConfigProperty(name = "quarkus.http.port", defaultValue = "8080")
    int httpPort;

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance index(String repoBaseUrl, String q,
                List<SearchResult> results);
    }

    public record SearchResult(String groupId, String artifactId, String latestVersion,
            String description, boolean snapshot) {
    }

    @Path("/")
    @Transactional
    public TemplateInstance index(@RestQuery String q) {
        String repoBaseUrl = "http://" + httpHost + ":" + httpPort + "/repo";

        List<SearchResult> results = null;
        if (q != null && !q.isBlank()) {
            List<ModuleMetadata> matches = ModuleMetadata.searchPublished(q.trim());

            Map<String, SearchResult> deduplicated = new LinkedHashMap<>();
            for (ModuleMetadata m : matches) {
                boolean snapshot = m.version != null && m.version.endsWith("-SNAPSHOT");
                String key = m.groupId + ":" + m.artifactId + ":" + (snapshot ? "snapshot" : "release");
                deduplicated.putIfAbsent(key, new SearchResult(m.groupId, m.artifactId,
                        m.version, m.description, snapshot));
            }
            results = new ArrayList<>(deduplicated.values());
        }

        return Templates.index(repoBaseUrl, q, results);
    }
}
