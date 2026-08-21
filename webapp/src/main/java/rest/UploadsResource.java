package rest;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.quarkiverse.renarde.security.ControllerWithUser;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.Authenticated;

import jakarta.transaction.Transactional;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import model.GpgKey;
import model.ModuleMetadata;
import model.StagingFile;
import model.StagingRepository;
import model.User;
import util.MavenMetadataExtractor;
import util.PgpVerifier;

import org.jboss.resteasy.reactive.RestPath;

@Authenticated
@Path("/uploads")
public class UploadsResource extends ControllerWithUser<User> {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record UploadSummary(long id, String releaseId, LocalDateTime createdAt,
            LocalDateTime deployedAt, String originIp, String status,
            int fileCount, long totalSize, List<String> errors) {
    }

    public record DirectoryEntry(String name, String fullPath, boolean directory, boolean viewable,
            Long size, String sha256, LocalDateTime receivedAt, String signedBy, String signerKeyUrl) {
    }

    public record BreadcrumbEntry(String name, String path) {
    }

    public record ModuleSummary(long id, String groupId, String artifactId, String version,
            String packaging, boolean resolved) {
    }

    public record EnrichedDep(String groupId, String artifactId, String version,
            String type, String scope, String classifier, boolean optional, boolean local) {
    }

    public record DependentModule(String groupId, String artifactId, String version) {
    }

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance list(User user, List<UploadSummary> uploads);

        public static native TemplateInstance detail(User user, UploadSummary upload,
                List<DirectoryEntry> entries, List<BreadcrumbEntry> breadcrumbs,
                List<ModuleSummary> modules);

        public static native TemplateInstance viewFile(User user, UploadSummary upload,
                String filePath, String fileName, String content, boolean viewable,
                long fileSize, List<BreadcrumbEntry> breadcrumbs, String parentPath);

        public static native TemplateInstance moduleDetail(User user, UploadSummary upload,
                ModuleMetadata module, List<EnrichedDep> dependencies,
                List<EnrichedDep> managedDependencies,
                List<MavenMetadataExtractor.LicenseInfo> licenses,
                List<DirectoryEntry> files, Long parentModuleId, boolean published,
                boolean snapshot, String browsePath,
                List<DependentModule> dependents);
    }

    public TemplateInstance list() {
        List<StagingRepository> repos = StagingRepository.findByUserOrderByCreatedAtDesc(getUser());
        List<UploadSummary> summaries = repos.stream().map(r -> {
            List<StagingFile> files = StagingFile.findByRepository(r);
            return toSummary(r, files);
        }).toList();
        return Templates.list(getUser(), summaries);
    }

    private static UploadSummary toSummary(StagingRepository repo, List<StagingFile> files) {
        List<StagingFile> received = files.stream().filter(f -> f.receivedAt != null).toList();
        long totalSize = received.stream().mapToLong(f -> f.size).sum();
        List<String> errors = parseJson(repo.errorsJson, new TypeReference<>() {});
        return new UploadSummary(repo.id, repo.releaseId, repo.createdAt, repo.deployedAt,
                repo.originIp, repo.status.name(), received.size(), totalSize, errors);
    }

    @Path("/{id}")
    public TemplateInstance detail(@RestPath long id) {
        return browseInternal(id, "");
    }

    @Path("/{id}/{path:.+}")
    public TemplateInstance browse(@RestPath long id, @RestPath String path) {
        return browseInternal(id, path);
    }

    @Transactional
    @Path("/{id}/view/{filePath:.+}")
    public Object viewFile(@RestPath long id, @RestPath String filePath) {
        StagingRepository repo = StagingRepository.findById(id);
        if (repo == null || !repo.user.id.equals(getUser().id)) {
            return list();
        }

        StagingFile file = StagingFile.findByRepositoryAndPath(repo, filePath);
        if (file == null || file.receivedAt == null) {
            return detail(id);
        }

        if (file.content == null && repo.status == StagingRepository.StagingStatus.PUBLISHED) {
            String repoType = filePath.contains("-SNAPSHOT") ? "snapshots" : "releases";
            return Response.seeOther(URI.create("/browse/" + repoType + "/view/" + filePath)).build();
        }

        boolean viewable = isTextFile(filePath);
        String content = null;
        if (viewable && file.content != null) {
            content = new String(readBlob(file.content), StandardCharsets.UTF_8);
        }

        String fileName = filePath.substring(filePath.lastIndexOf('/') + 1);
        String parentPath = filePath.contains("/") ? filePath.substring(0, filePath.lastIndexOf('/')) : "";

        List<BreadcrumbEntry> breadcrumbs = buildBreadcrumbs(filePath);

        List<StagingFile> allFiles = StagingFile.findByRepository(repo);
        UploadSummary summary = toSummary(repo, allFiles);

        return Templates.viewFile(getUser(), summary, filePath, fileName, content, viewable,
                file.size, breadcrumbs, parentPath);
    }

    @Transactional
    @Path("/{id}/raw/{filePath:.+}")
    public Response raw(@RestPath long id, @RestPath String filePath) {
        StagingRepository repo = StagingRepository.findById(id);
        if (repo == null || !repo.user.id.equals(getUser().id)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        StagingFile file = StagingFile.findByRepositoryAndPath(repo, filePath);
        if (file == null || file.receivedAt == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        if (file.content == null && repo.status == StagingRepository.StagingStatus.PUBLISHED) {
            String repoType = filePath.contains("-SNAPSHOT") ? "snapshots" : "releases";
            return Response.seeOther(URI.create("/browse/" + repoType + "/raw/" + filePath)).build();
        }

        if (file.content == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        byte[] bytes = readBlob(file.content);
        String fileName = filePath.substring(filePath.lastIndexOf('/') + 1);
        return Response.ok(bytes)
                .header("Content-Disposition", "attachment; filename=\"" + fileName + "\"")
                .header("Content-Type", "application/octet-stream")
                .build();
    }

    @Transactional
    @Path("/{id}/module/{moduleId}")
    public TemplateInstance moduleDetail(@RestPath long id, @RestPath long moduleId) {
        StagingRepository repo = StagingRepository.findById(id);
        if (repo == null || !repo.user.id.equals(getUser().id)) {
            return list();
        }

        ModuleMetadata module = ModuleMetadata.findByRepositoryAndId(repo, moduleId);
        if (module == null) {
            return detail(id);
        }

        boolean published = repo.status == StagingRepository.StagingStatus.PUBLISHED;
        boolean snapshot = module.version.endsWith("-SNAPSHOT");
        String moduleDir = module.groupId.replace('.', '/') + "/" + module.artifactId + "/" + module.version;
        String browsePath = (snapshot ? "snapshots" : "releases") + "/" + moduleDir;

        List<StagingFile> allFiles = StagingFile.findByRepository(repo);
        UploadSummary summary = toSummary(repo, allFiles);
        List<StagingFile> receivedFiles = allFiles.stream()
                .filter(f -> f.receivedAt != null).toList();

        List<MavenMetadataExtractor.DepInfo> dependencies = parseJson(module.dependenciesJson,
                new TypeReference<>() {});
        List<MavenMetadataExtractor.DepInfo> managedDependencies = parseJson(module.managedDependenciesJson,
                new TypeReference<>() {});
        List<MavenMetadataExtractor.LicenseInfo> licenses = parseJson(module.licensesJson,
                new TypeReference<>() {});

        Set<String> localGavs = collectLocalGavs(dependencies, managedDependencies);
        List<EnrichedDep> enrichedDeps = enrichDeps(dependencies, localGavs);
        List<EnrichedDep> enrichedManaged = enrichDeps(managedDependencies, localGavs);

        String modulePrefix = module.groupId.replace('.', '/') + "/" + module.artifactId + "/";
        List<StagingFile> moduleFiles = receivedFiles.stream()
                .filter(f -> f.path.startsWith(modulePrefix))
                .sorted(Comparator.comparing(f -> f.path))
                .toList();

        Map<Long, GpgKey> keysByKeyId = new HashMap<>();
        for (GpgKey key : GpgKey.findByUser(repo.user)) {
            keysByKeyId.put(Long.parseUnsignedLong(key.keyId, 16), key);
        }

        Map<String, StagingFile> filesByPath = new HashMap<>();
        for (StagingFile f : moduleFiles) {
            filesByPath.put(f.path, f);
        }

        List<DirectoryEntry> files = new ArrayList<>();
        for (StagingFile f : moduleFiles) {
            String fileName = f.path.substring(f.path.lastIndexOf('/') + 1);
            String signedBy = null;
            String signerKeyUrl = null;

            if (!f.path.endsWith(".asc")) {
                StagingFile ascFile = filesByPath.get(f.path + ".asc");
                if (ascFile != null) {
                    byte[] ascContent = readBlob(ascFile.content);
                    if (ascContent != null) {
                        long sigKeyId = PgpVerifier.extractSignatureKeyId(ascContent);
                        if (sigKeyId != 0) {
                            GpgKey matchedKey = keysByKeyId.get(sigKeyId);
                            if (matchedKey != null) {
                                try {
                                    PgpVerifier.ParsedKey parsed = PgpVerifier.parsePublicKey(matchedKey.publicKeyArmored);
                                    if (!parsed.userIds().isEmpty()) {
                                        signedBy = parsed.userIds().get(0);
                                    }
                                    signerKeyUrl = "https://keys.openpgp.org/search?q=" + parsed.fingerprint();
                                } catch (Exception ignored) {
                                    signedBy = "Key " + matchedKey.keyId;
                                }
                            }
                        }
                    }
                }
            }

            files.add(new DirectoryEntry(fileName, f.path, false, isTextFile(f.path),
                    f.size, f.sha256, f.receivedAt, signedBy, signerKeyUrl));
        }

        Long parentModuleId = null;
        if (module.parentGroupId != null) {
            ModuleMetadata parent = ModuleMetadata.findByRepositoryAndGav(repo,
                    module.parentGroupId, module.parentArtifactId, module.parentVersion);
            if (parent != null) {
                parentModuleId = parent.id;
            }
        }

        Map<String, DependentModule> depMap = new java.util.LinkedHashMap<>();
        for (ModuleMetadata dep : ModuleMetadata.findPublishedDependents(module.groupId, module.artifactId)) {
            String key = dep.groupId + ":" + dep.artifactId + ":" + dep.version;
            depMap.putIfAbsent(key, new DependentModule(dep.groupId, dep.artifactId, dep.version));
        }
        List<DependentModule> dependents = new ArrayList<>(depMap.values());

        return Templates.moduleDetail(getUser(), summary, module, enrichedDeps, enrichedManaged,
                licenses, files, parentModuleId, published, snapshot, browsePath, dependents);
    }

    private Set<String> collectLocalGavs(List<MavenMetadataExtractor.DepInfo> deps,
            List<MavenMetadataExtractor.DepInfo> managed) {
        Set<String> candidates = new HashSet<>();
        for (var d : deps) {
            if (d.version() != null) candidates.add(d.groupId() + ":" + d.artifactId() + ":" + d.version());
        }
        for (var d : managed) {
            if (d.version() != null) candidates.add(d.groupId() + ":" + d.artifactId() + ":" + d.version());
        }

        Set<String> local = new HashSet<>();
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

    private TemplateInstance browseInternal(long id, String path) {
        StagingRepository repo = StagingRepository.findById(id);
        if (repo == null || !repo.user.id.equals(getUser().id)) {
            list();
        }

        List<StagingFile> allFiles = StagingFile.findByRepository(repo);
        List<StagingFile> receivedFiles = allFiles.stream()
                .filter(f -> f.receivedAt != null)
                .toList();

        String prefix = path;
        if (!prefix.isEmpty() && !prefix.endsWith("/")) {
            prefix += "/";
        }

        Set<String> seenDirs = new LinkedHashSet<>();
        List<DirectoryEntry> entries = new ArrayList<>();

        for (StagingFile file : receivedFiles) {
            if (!prefix.isEmpty() && !file.path.startsWith(prefix)) {
                continue;
            }
            String relativePath = prefix.isEmpty() ? file.path : file.path.substring(prefix.length());
            int slashIndex = relativePath.indexOf('/');
            if (slashIndex >= 0) {
                String dirName = relativePath.substring(0, slashIndex);
                if (seenDirs.add(dirName)) {
                    String fullDirPath = prefix + dirName;
                    entries.add(new DirectoryEntry(dirName, fullDirPath, true, false, null, null, null, null, null));
                }
            } else {
                entries.add(new DirectoryEntry(relativePath, file.path, false, isTextFile(file.path),
                        file.size, file.sha256, file.receivedAt, null, null));
            }
        }

        // Directories first, then files, alphabetically within each group
        entries.sort(Comparator.comparing((DirectoryEntry e) -> !e.directory())
                .thenComparing(DirectoryEntry::name));

        List<BreadcrumbEntry> breadcrumbs = buildBreadcrumbs(
                prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix);

        UploadSummary summary = toSummary(repo, allFiles);

        List<ModuleSummary> modules = ModuleMetadata.findByRepository(repo).stream()
                .map(m -> new ModuleSummary(m.id, m.groupId, m.artifactId, m.version,
                        m.packaging, m.resolutionSuccessful))
                .toList();

        return Templates.detail(getUser(), summary, entries, breadcrumbs, modules);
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

    private static boolean isTextFile(String path) {
        String lower = path.toLowerCase();
        return lower.endsWith(".pom") || lower.endsWith(".xml") || lower.endsWith(".properties")
                || lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".json")
                || lower.endsWith(".yaml") || lower.endsWith(".yml") || lower.endsWith(".module")
                || lower.endsWith(".asc") || lower.endsWith(".sha1") || lower.endsWith(".sha256")
                || lower.endsWith(".sha512") || lower.endsWith(".md5");
    }

    private static byte[] readBlob(Blob blob) {
        if (blob == null) {
            return null;
        }
        try {
            return blob.getBytes(1, (int) blob.length());
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }
}
