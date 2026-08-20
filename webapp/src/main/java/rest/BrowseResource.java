package rest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.quarkiverse.renarde.Controller;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.core.Response;

import model.ModuleMetadata;

import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestPath;

import util.RepositoryStorage;

@jakarta.ws.rs.Path("/browse")
public class BrowseResource extends Controller {

    private static final Logger log = Logger.getLogger(BrowseResource.class);

    @Inject
    RepositoryStorage storage;

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance index(List<ModuleInfo> releaseModules,
                List<ModuleInfo> snapshotModules);

        public static native TemplateInstance files(String repoType, List<FileEntry> entries,
                List<BreadcrumbEntry> breadcrumbs, String currentPath);

        public static native TemplateInstance viewFile(String repoType, String filePath,
                String fileName, String content, long fileSize,
                List<BreadcrumbEntry> breadcrumbs, String parentPath);
    }

    public record ModuleInfo(String groupId, String artifactId, String latestVersion,
            String releaseVersion, List<String> versions, String path) {
    }

    public record FileEntry(String name, String fullPath, boolean directory, boolean viewable,
            long size) {
    }

    public record BreadcrumbEntry(String name, String path) {
    }

    @jakarta.ws.rs.Path("/")
    @Transactional
    public TemplateInstance index() {
        List<ModuleMetadata> published = ModuleMetadata.findPublished();

        Map<String, ModuleInfo> releaseMap = new LinkedHashMap<>();
        Map<String, ModuleInfo> snapshotMap = new LinkedHashMap<>();

        for (ModuleMetadata m : published) {
            boolean snapshot = m.version != null && m.version.endsWith("-SNAPSHOT");
            Map<String, ModuleInfo> map = snapshot ? snapshotMap : releaseMap;
            String key = m.groupId + ":" + m.artifactId;
            ModuleInfo existing = map.get(key);
            String path = m.groupId.replace('.', '/') + "/" + m.artifactId;

            if (existing == null) {
                List<String> versions = new ArrayList<>();
                versions.add(m.version);
                map.put(key, new ModuleInfo(m.groupId, m.artifactId, m.version,
                        snapshot ? null : m.version, versions, path));
            } else {
                existing.versions().add(m.version);
                String latest = m.version;
                String release = snapshot ? existing.releaseVersion()
                        : (existing.releaseVersion() == null ? m.version : m.version);
                map.put(key, new ModuleInfo(m.groupId, m.artifactId, latest,
                        release, existing.versions(), path));
            }
        }

        List<ModuleInfo> releaseModules = new ArrayList<>(releaseMap.values());
        List<ModuleInfo> snapshotModules = new ArrayList<>(snapshotMap.values());
        return Templates.index(releaseModules, snapshotModules);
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
            return index();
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
            return index();
        }

        boolean snapshot = "snapshots".equals(repoType);
        Path file = storage.getRepoRoot(snapshot).resolve(filePath);
        if (!Files.isRegularFile(file)) {
            return index();
        }

        String fileName = filePath.substring(filePath.lastIndexOf('/') + 1);
        long fileSize;
        try {
            fileSize = Files.size(file);
        } catch (IOException e) {
            return index();
        }

        String content = null;
        if (isTextFile(fileName) && fileSize < 1024 * 1024) {
            try {
                content = Files.readString(file, StandardCharsets.UTF_8);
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
}
