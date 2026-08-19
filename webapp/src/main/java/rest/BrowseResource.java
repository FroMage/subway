package rest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.quarkiverse.renarde.Controller;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.core.Response;

import model.ModuleMetadata;
import model.StagingFile;

import org.jboss.resteasy.reactive.RestPath;

import util.RepositoryStorage;

@jakarta.ws.rs.Path("/browse")
public class BrowseResource extends Controller {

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

        String prefix = path.isEmpty() ? "" : path + "/";
        List<StagingFile> files = StagingFile.findPublishedByPathPrefix(prefix);

        Set<String> seenDirs = new LinkedHashSet<>();
        List<FileEntry> entries = new ArrayList<>();

        for (StagingFile sf : files) {
            if (!isCorrectRepo(sf, repoType)) {
                continue;
            }

            String relativePath = prefix.isEmpty() ? sf.path : sf.path.substring(prefix.length());
            int slashIndex = relativePath.indexOf('/');
            if (slashIndex >= 0) {
                String dirName = relativePath.substring(0, slashIndex);
                if (seenDirs.add(dirName)) {
                    String fullDirPath = prefix + dirName;
                    entries.add(new FileEntry(dirName, fullDirPath, true, false, 0));
                }
            } else {
                entries.add(new FileEntry(relativePath, sf.path, false,
                        isTextFile(relativePath), sf.size));
            }
        }

        entries.sort(Comparator.comparing((FileEntry e) -> !e.directory())
                .thenComparing(FileEntry::name));

        List<BreadcrumbEntry> breadcrumbs = buildBreadcrumbs(
                prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix);
        return Templates.files(repoType, entries, breadcrumbs, path);
    }

    private TemplateInstance viewFileInternal(String repoType, String filePath) {
        if (filePath.contains("..")) {
            return index();
        }

        List<StagingFile> matches = StagingFile.findPublishedByPath(filePath);
        StagingFile sf = matches.stream()
                .filter(f -> isCorrectRepo(f, repoType))
                .findFirst().orElse(null);
        if (sf == null) {
            return index();
        }

        String fileName = filePath.substring(filePath.lastIndexOf('/') + 1);

        String content = null;
        if (isTextFile(fileName) && sf.size < 1024 * 1024) {
            boolean snapshot = "snapshots".equals(repoType);
            Path file = storage.getRepoRoot(snapshot).resolve(filePath);
            if (Files.isRegularFile(file)) {
                try {
                    content = Files.readString(file, StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                }
            }
        }

        String parentPath = filePath.contains("/")
                ? filePath.substring(0, filePath.lastIndexOf('/'))
                : "";

        List<BreadcrumbEntry> breadcrumbs = buildBreadcrumbs(filePath);
        return Templates.viewFile(repoType, filePath, fileName, content, sf.size,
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

    private static boolean isCorrectRepo(StagingFile sf, String repoType) {
        boolean isSnapshot = sf.path.contains("-SNAPSHOT");
        return "snapshots".equals(repoType) == isSnapshot;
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
