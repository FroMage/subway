package rest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import io.quarkiverse.renarde.Controller;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;

import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;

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
    public TemplateInstance index() {
        List<ModuleInfo> releaseModules = scanModules(storage.getRepoRoot(false));
        List<ModuleInfo> snapshotModules = scanModules(storage.getRepoRoot(true));
        return Templates.index(releaseModules, snapshotModules);
    }

    @jakarta.ws.rs.Path("/releases")
    public TemplateInstance releasesRoot() {
        return browseDir("releases", "");
    }

    @jakarta.ws.rs.Path("/releases/{path:.+}")
    public TemplateInstance browseReleases(@RestPath String path) {
        return browseDir("releases", path);
    }

    @jakarta.ws.rs.Path("/snapshots")
    public TemplateInstance snapshotsRoot() {
        return browseDir("snapshots", "");
    }

    @jakarta.ws.rs.Path("/snapshots/{path:.+}")
    public TemplateInstance browseSnapshots(@RestPath String path) {
        return browseDir("snapshots", path);
    }

    @jakarta.ws.rs.Path("/releases/view/{filePath:.+}")
    public TemplateInstance viewReleaseFile(@RestPath String filePath) {
        return viewFileInternal("releases", filePath);
    }

    @jakarta.ws.rs.Path("/snapshots/view/{filePath:.+}")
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
        Path repoRoot = storage.getRepoRoot(snapshot);
        Path dir = path.isEmpty() ? repoRoot : repoRoot.resolve(path);

        if (!Files.isDirectory(dir)) {
            if (Files.isRegularFile(dir)) {
                return viewFileInternal(repoType, path);
            }
            return index();
        }

        List<FileEntry> entries = new ArrayList<>();
        try (Stream<Path> children = Files.list(dir)) {
            children.forEach(child -> {
                String name = child.getFileName().toString();
                if (name.endsWith(".tmp")) {
                    return;
                }
                String fullPath = path.isEmpty() ? name : path + "/" + name;
                boolean isDir = Files.isDirectory(child);
                long size = 0;
                if (!isDir) {
                    try {
                        size = Files.size(child);
                    } catch (IOException ignored) {
                    }
                }
                entries.add(new FileEntry(name, fullPath, isDir, !isDir && isTextFile(name), size));
            });
        } catch (IOException e) {
            return index();
        }

        entries.sort(Comparator.comparing((FileEntry e) -> !e.directory())
                .thenComparing(FileEntry::name));

        List<BreadcrumbEntry> breadcrumbs = buildBreadcrumbs(path);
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

        String fileName = file.getFileName().toString();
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
            } catch (IOException ignored) {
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

    private List<ModuleInfo> scanModules(Path repoRoot) {
        List<ModuleInfo> modules = new ArrayList<>();
        if (!Files.isDirectory(repoRoot)) {
            return modules;
        }
        scanForMetadata(repoRoot, repoRoot, modules);
        modules.sort(Comparator.comparing(ModuleInfo::groupId)
                .thenComparing(ModuleInfo::artifactId));
        return modules;
    }

    private void scanForMetadata(Path repoRoot, Path dir, List<ModuleInfo> modules) {
        Path metadataFile = dir.resolve("maven-metadata.xml");
        if (Files.isRegularFile(metadataFile)) {
            ModuleInfo info = parseMetadataFile(repoRoot, metadataFile);
            if (info != null) {
                modules.add(info);
            }
            return;
        }
        try (Stream<Path> children = Files.list(dir)) {
            children.filter(Files::isDirectory).forEach(child ->
                    scanForMetadata(repoRoot, child, modules));
        } catch (IOException ignored) {
        }
    }

    private ModuleInfo parseMetadataFile(Path repoRoot, Path metadataFile) {
        try {
            String xml = Files.readString(metadataFile, StandardCharsets.UTF_8);
            String groupId = extractXmlElement(xml, "groupId");
            String artifactId = extractXmlElement(xml, "artifactId");
            String latest = extractXmlElement(xml, "latest");
            String release = extractXmlElement(xml, "release");

            List<String> versions = new ArrayList<>();
            int idx = 0;
            while (true) {
                int start = xml.indexOf("<version>", idx);
                if (start < 0) break;
                int end = xml.indexOf("</version>", start);
                if (end < 0) break;
                String v = xml.substring(start + 9, end);
                if (!v.equals(latest) && !v.equals(release)) {
                    versions.add(v);
                } else if (!versions.contains(v)) {
                    versions.add(v);
                }
                idx = end + 10;
            }

            String relativePath = repoRoot.relativize(metadataFile.getParent()).toString();
            return new ModuleInfo(groupId, artifactId, latest, release, versions, relativePath);
        } catch (IOException e) {
            return null;
        }
    }

    private static String extractXmlElement(String xml, String element) {
        int start = xml.indexOf("<" + element + ">");
        if (start < 0) return null;
        int end = xml.indexOf("</" + element + ">", start);
        if (end < 0) return null;
        return xml.substring(start + element.length() + 2, end);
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
