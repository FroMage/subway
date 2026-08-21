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
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.UriInfo;

import model.ModuleMetadata;

import org.jboss.resteasy.reactive.RestQuery;

public class PublicResource extends Controller {

    @Context
    UriInfo uriInfo;

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance index(String repoBaseUrl, String q,
                List<SearchResult> results, long publishedCount,
                List<RecentModule> recentModules);
    }

    public record SearchResult(String groupId, String artifactId, String latestVersion,
            String description, boolean snapshot) {
    }

    public record RecentModule(String groupId, String artifactId, String version,
            String description, boolean snapshot, java.time.LocalDateTime publishedAt) {
    }

    @Path("/")
    @Transactional
    public TemplateInstance index(@RestQuery String q) {
        String repoBaseUrl = uriInfo.getBaseUri().resolve("repo").toString();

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

        long publishedCount = ModuleMetadata.countPublished();

        Map<String, RecentModule> recentDeduplicated = new LinkedHashMap<>();
        for (ModuleMetadata m : ModuleMetadata.findRecentPublished(30)) {
            boolean snapshot = m.version != null && m.version.endsWith("-SNAPSHOT");
            String key = m.groupId + ":" + m.artifactId + ":" + m.version;
            recentDeduplicated.putIfAbsent(key, new RecentModule(m.groupId, m.artifactId,
                    m.version, m.description, snapshot, m.stagingRepository.deployedAt));
            if (recentDeduplicated.size() >= 10) {
                break;
            }
        }
        List<RecentModule> recentModules = new ArrayList<>(recentDeduplicated.values());

        return Templates.index(repoBaseUrl, q, results, publishedCount, recentModules);
    }
}
