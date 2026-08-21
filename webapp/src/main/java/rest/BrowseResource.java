package rest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import io.quarkiverse.renarde.Controller;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.core.Response;

import model.ModuleMetadata;

import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestPath;

import util.MavenMetadataExtractor;
import util.RepositoryStorage;

@jakarta.ws.rs.Path("/browse")
public class BrowseResource extends Controller {

    private static final Logger log = Logger.getLogger(BrowseResource.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject
    RepositoryStorage storage;

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance files(String repoType, List<FileEntry> entries,
                List<BreadcrumbEntry> breadcrumbs, String currentPath);

        public static native TemplateInstance viewFile(String repoType, String filePath,
                String fileName, String content, long fileSize,
                List<BreadcrumbEntry> breadcrumbs, String parentPath);

        public static native TemplateInstance moduleDetail(ModuleMetadata module,
                List<EnrichedDep> dependencies,
                List<EnrichedDep> managedDependencies,
                List<MavenMetadataExtractor.LicenseInfo> licenses,
                List<FileEntry> files, String browsePath, boolean snapshot,
                List<DependentModule> dependents);

        public static native TemplateInstance modulesByGroup(String groupId,
                List<ModuleVersionSummary> modules);

        public static native TemplateInstance moduleVersions(String groupId, String artifactId,
                List<ModuleVersionInfo> versions);
    }

    public record EnrichedDep(String groupId, String artifactId, String version,
            String type, String scope, String classifier, boolean optional, boolean local) {
    }

    public record ModuleVersionSummary(String artifactId, String latestVersion,
            String description, int versionCount, LocalDateTime publishedAt) {
    }

    public record ModuleVersionInfo(String version, String packaging, String description,
            boolean snapshot, LocalDateTime publishedAt) {
    }

    public record FileEntry(String name, String fullPath, boolean directory, boolean viewable,
            long size) {
    }

    public record DependentModule(String groupId, String artifactId, String version) {
    }

    public record BreadcrumbEntry(String name, String path) {
    }

    @jakarta.ws.rs.Path("/module/{groupId}")
    @Transactional
    public TemplateInstance modulesByGroup(@RestPath String groupId) {
        List<ModuleMetadata> all = ModuleMetadata.findPublishedByGroupId(groupId);
        if (all.isEmpty()) {
            redirect(PublicResource.class).index(null);
            return null;
        }

        Map<String, List<ModuleMetadata>> byArtifact = new LinkedHashMap<>();
        for (ModuleMetadata m : all) {
            byArtifact.computeIfAbsent(m.artifactId, k -> new ArrayList<>()).add(m);
        }

        List<ModuleVersionSummary> modules = new ArrayList<>();
        for (var entry : byArtifact.entrySet()) {
            Map<String, ModuleMetadata> uniqueVersions = deduplicateVersions(entry.getValue());
            ModuleMetadata latest = new ArrayList<>(uniqueVersions.values())
                    .get(uniqueVersions.size() - 1);
            modules.add(new ModuleVersionSummary(entry.getKey(), latest.version,
                    latest.description, uniqueVersions.size(),
                    latest.stagingRepository.deployedAt));
        }

        return Templates.modulesByGroup(groupId, modules);
    }

    @jakarta.ws.rs.Path("/module/{groupId}/{artifactId}")
    @Transactional
    public TemplateInstance moduleVersions(@RestPath String groupId, @RestPath String artifactId) {
        List<ModuleMetadata> all = ModuleMetadata.findPublishedByGroupIdAndArtifactId(
                groupId, artifactId);
        if (all.isEmpty()) {
            redirect(PublicResource.class).index(null);
            return null;
        }

        Map<String, ModuleMetadata> uniqueVersions = deduplicateVersions(all);
        List<ModuleVersionInfo> versions = uniqueVersions.values().stream()
                .map(m -> new ModuleVersionInfo(m.version, m.packaging, m.description,
                        m.version.endsWith("-SNAPSHOT"), m.stagingRepository.deployedAt))
                .toList();

        return Templates.moduleVersions(groupId, artifactId, versions);
    }

    private Map<String, ModuleMetadata> deduplicateVersions(List<ModuleMetadata> modules) {
        Map<String, ModuleMetadata> unique = new LinkedHashMap<>();
        for (ModuleMetadata m : modules) {
            ModuleMetadata existing = unique.get(m.version);
            if (existing == null || (m.stagingRepository.deployedAt != null
                    && (existing.stagingRepository.deployedAt == null
                    || m.stagingRepository.deployedAt.isAfter(existing.stagingRepository.deployedAt)))) {
                unique.put(m.version, m);
            }
        }
        return unique;
    }

    @jakarta.ws.rs.Path("/module/{groupId}/{artifactId}/{version}")
    @Transactional
    public TemplateInstance moduleDetail(@RestPath String groupId, @RestPath String artifactId,
            @RestPath String version) {
        ModuleMetadata module = ModuleMetadata.findPublishedByGav(groupId, artifactId, version);
        if (module == null) {
            redirect(PublicResource.class).index(null);
            return null;
        }

        List<MavenMetadataExtractor.DepInfo> dependencies = parseJson(module.dependenciesJson,
                new TypeReference<>() {});
        List<MavenMetadataExtractor.DepInfo> managedDependencies = parseJson(module.managedDependenciesJson,
                new TypeReference<>() {});
        List<MavenMetadataExtractor.LicenseInfo> licenses = parseJson(module.licensesJson,
                new TypeReference<>() {});

        Set<String> localGavs = collectLocalGavs(dependencies, managedDependencies);

        boolean snapshot = version.endsWith("-SNAPSHOT");
        String moduleDir = groupId.replace('.', '/') + "/" + artifactId + "/" + version;
        String browsePath = (snapshot ? "snapshots" : "releases") + "/" + moduleDir;

        Path versionPath = storage.getRepoRoot(snapshot).resolve(
                groupId.replace('.', '/') + "/" + artifactId + "/" + version);
        List<FileEntry> files = new ArrayList<>();
        if (Files.isDirectory(versionPath)) {
            try (var stream = Files.list(versionPath)) {
                stream.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(p -> {
                            String name = p.getFileName().toString();
                            try {
                                files.add(new FileEntry(name, moduleDir + "/" + name,
                                        false, isTextFile(name), Files.size(p)));
                            } catch (IOException e) {
                                log.debugf("Skipping unreadable file: %s", p);
                            }
                        });
            } catch (IOException e) {
                log.warnf("Failed to list directory: %s", versionPath);
            }
        }

        List<EnrichedDep> enrichedDeps = enrichDeps(dependencies, localGavs);
        List<EnrichedDep> enrichedManaged = enrichDeps(managedDependencies, localGavs);

        Map<String, DependentModule> depMap = new LinkedHashMap<>();
        for (ModuleMetadata dep : ModuleMetadata.findPublishedDependents(groupId, artifactId)) {
            String key = dep.groupId + ":" + dep.artifactId + ":" + dep.version;
            depMap.putIfAbsent(key, new DependentModule(dep.groupId, dep.artifactId, dep.version));
        }
        List<DependentModule> dependents = new ArrayList<>(depMap.values());

        return Templates.moduleDetail(module, enrichedDeps, enrichedManaged,
                licenses, files, browsePath, snapshot, dependents);
    }

    private Set<String> collectLocalGavs(List<MavenMetadataExtractor.DepInfo> deps,
            List<MavenMetadataExtractor.DepInfo> managed) {
        Set<String> candidates = new java.util.HashSet<>();
        for (var d : deps) {
            if (d.version() != null) candidates.add(d.groupId() + ":" + d.artifactId() + ":" + d.version());
        }
        for (var d : managed) {
            if (d.version() != null) candidates.add(d.groupId() + ":" + d.artifactId() + ":" + d.version());
        }

        Set<String> local = new java.util.HashSet<>();
        for (String gav : candidates) {
            String[] parts = gav.split(":");
            if (ModuleMetadata.findPublishedByGav(parts[0], parts[1], parts[2]) != null) {
                local.add(gav);
            }
        }
        return local;
    }

    private List<EnrichedDep> enrichDeps(List<MavenMetadataExtractor.DepInfo> deps,
            Set<String> localGavs) {
        return deps.stream().map(d -> {
            boolean local = d.version() != null
                    && localGavs.contains(d.groupId() + ":" + d.artifactId() + ":" + d.version());
            return new EnrichedDep(d.groupId(), d.artifactId(), d.version(),
                    d.type(), d.scope(), d.classifier(), d.optional(), local);
        }).toList();
    }

    @jakarta.ws.rs.Path("/releases")
    @Transactional
    public TemplateInstance releasesRoot() {
        return browseDir("releases", "");
    }

    @jakarta.ws.rs.Path("/releases/{path:.+}")
    @Transactional
    public TemplateInstance browseReleases(@RestPath String path) {
        return browseDir("releases", path);
    }

    @jakarta.ws.rs.Path("/snapshots")
    @Transactional
    public TemplateInstance snapshotsRoot() {
        return browseDir("snapshots", "");
    }

    @jakarta.ws.rs.Path("/snapshots/{path:.+}")
    @Transactional
    public TemplateInstance browseSnapshots(@RestPath String path) {
        return browseDir("snapshots", path);
    }

    @jakarta.ws.rs.Path("/releases/view/{filePath:.+}")
    @Transactional
    public TemplateInstance viewReleaseFile(@RestPath String filePath) {
        return viewFileInternal("releases", filePath);
    }

    @jakarta.ws.rs.Path("/snapshots/view/{filePath:.+}")
    @Transactional
    public TemplateInstance viewSnapshotFile(@RestPath String filePath) {
        return viewFileInternal("snapshots", filePath);
    }

    @jakarta.ws.rs.Path("/releases/raw/{filePath:.+}")
    public Response rawRelease(@RestPath String filePath) {
        return rawFile("releases", filePath);
    }

    @jakarta.ws.rs.Path("/snapshots/raw/{filePath:.+}")
    public Response rawSnapshot(@RestPath String filePath) {
        return rawFile("snapshots", filePath);
    }

    private TemplateInstance browseDir(String repoType, String path) {
        if (path.contains("..")) {
            redirect(PublicResource.class).index(null);
            return null;
        }

        boolean snapshot = "snapshots".equals(repoType);
        Path dirPath = storage.getRepoRoot(snapshot);
        if (!path.isEmpty()) {
            dirPath = dirPath.resolve(path);
        }

        List<FileEntry> entries = new ArrayList<>();
        if (Files.isDirectory(dirPath)) {
            try (var stream = Files.list(dirPath)) {
                stream.forEach(p -> {
                    String name = p.getFileName().toString();
                    String fullPath = path.isEmpty() ? name : path + "/" + name;
                    if (Files.isDirectory(p)) {
                        entries.add(new FileEntry(name, fullPath, true, false, 0));
                    } else {
                        try {
                            long size = Files.size(p);
                            entries.add(new FileEntry(name, fullPath, false,
                                    isTextFile(name), size));
                        } catch (IOException e) {
                            log.debugf("Skipping unreadable file: %s", p);
                        }
                    }
                });
            } catch (IOException e) {
                log.warnf("Failed to list directory: %s", dirPath);
            }
        }

        entries.sort(Comparator.comparing((FileEntry e) -> !e.directory())
                .thenComparing(FileEntry::name));

        String currentPath = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        List<BreadcrumbEntry> breadcrumbs = buildBreadcrumbs(currentPath);
        return Templates.files(repoType, entries, breadcrumbs, path);
    }

    private TemplateInstance viewFileInternal(String repoType, String filePath) {
        if (filePath.contains("..")) {
            redirect(PublicResource.class).index(null);
            return null;
        }

        boolean snapshot = "snapshots".equals(repoType);
        Path file = storage.getRepoRoot(snapshot).resolve(filePath);
        if (!Files.isRegularFile(file)) {
            redirect(PublicResource.class).index(null);
            return null;
        }

        String fileName = filePath.substring(filePath.lastIndexOf('/') + 1);
        long fileSize;
        try {
            fileSize = Files.size(file);
        } catch (IOException e) {
            redirect(PublicResource.class).index(null);
            return null;
        }

        String content = null;
        if (isTextFile(fileName) && fileSize < 1024 * 1024) {
            try {
                content = Files.readString(file, java.nio.charset.StandardCharsets.UTF_8);
            } catch (IOException e) {
                log.warnf("Failed to read file for display: %s — %s", file, e.getMessage());
            }
        }

        String parentPath = filePath.contains("/")
                ? filePath.substring(0, filePath.lastIndexOf('/'))
                : "";

        List<BreadcrumbEntry> breadcrumbs = buildBreadcrumbs(filePath);
        return Templates.viewFile(repoType, filePath, fileName, content, fileSize,
                breadcrumbs, parentPath);
    }

    private Response rawFile(String repoType, String filePath) {
        if (filePath.contains("..")) {
            return Response.status(Response.Status.BAD_REQUEST).build();
        }

        boolean snapshot = "snapshots".equals(repoType);
        Path file = storage.getRepoRoot(snapshot).resolve(filePath);

        if (!Files.isRegularFile(file)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        try {
            byte[] bytes = Files.readAllBytes(file);
            String fileName = file.getFileName().toString();
            return Response.ok(bytes)
                    .header("Content-Disposition", "attachment; filename=\"" + fileName + "\"")
                    .header("Content-Type", "application/octet-stream")
                    .build();
        } catch (IOException e) {
            return Response.serverError().build();
        }
    }

    private List<BreadcrumbEntry> buildBreadcrumbs(String path) {
        List<BreadcrumbEntry> breadcrumbs = new ArrayList<>();
        if (path != null && !path.isEmpty()) {
            String[] parts = path.split("/");
            StringBuilder pathBuilder = new StringBuilder();
            for (String part : parts) {
                if (!pathBuilder.isEmpty()) {
                    pathBuilder.append("/");
                }
                pathBuilder.append(part);
                breadcrumbs.add(new BreadcrumbEntry(part, pathBuilder.toString()));
            }
        }
        return breadcrumbs;
    }

    private static boolean isTextFile(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".pom") || lower.endsWith(".xml") || lower.endsWith(".properties")
                || lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".json")
                || lower.endsWith(".yaml") || lower.endsWith(".yml") || lower.endsWith(".module")
                || lower.endsWith(".asc") || lower.endsWith(".sha1") || lower.endsWith(".sha256")
                || lower.endsWith(".sha512") || lower.endsWith(".md5");
    }

    private static <T> List<T> parseJson(String json, TypeReference<List<T>> typeRef) {
        if (json == null) {
            return List.of();
        }
        try {
            return MAPPER.readValue(json, typeRef);
        } catch (Exception e) {
            return List.of();
        }
    }
}
