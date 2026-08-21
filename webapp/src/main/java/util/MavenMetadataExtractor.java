package util;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import model.CentralArtifactCache;
import model.GpgKey;
import model.ModuleMetadata;
import model.Namespace;
import model.StagingFile;
import model.StagingRepository;
import model.User;
import model.VerifiedEmail;

import org.apache.maven.model.Dependency;
import org.apache.maven.model.Developer;
import org.apache.maven.model.Model;
import org.apache.maven.model.Parent;
import org.apache.maven.model.Repository;
import org.apache.maven.model.building.DefaultModelBuilderFactory;
import org.apache.maven.model.building.DefaultModelBuildingRequest;
import org.apache.maven.model.building.ModelBuilder;
import org.apache.maven.model.building.ModelBuildingException;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.model.building.ModelBuildingResult;
import org.apache.maven.model.building.ModelSource;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.model.resolution.InvalidRepositoryException;
import org.apache.maven.model.resolution.ModelResolver;
import org.apache.maven.model.resolution.UnresolvableModelException;
import org.jboss.logging.Logger;

@ApplicationScoped
public class MavenMetadataExtractor {

    private static final Logger log = Logger.getLogger(MavenMetadataExtractor.class);
    private static final String MAVEN_CENTRAL = "https://repo1.maven.org/maven2/";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record ValidationResult(List<String> errors) {
        public boolean success() {
            return errors.isEmpty();
        }
    }

    public interface ValidationProgress {
        void onPomParsed(int current, int total, String name);
        void onDependencyChecked(int current, int total, String name);
        void onSignatureChecked(int current, int total, String name);
    }

    @Transactional
    public ValidationResult extractAndValidate(StagingRepository repo) {
        return extractAndValidate(repo, null);
    }

    public ValidationResult extractAndValidate(StagingRepository repo, ValidationProgress progress) {
        List<String> errors = new ArrayList<>();

        List<StagingFile> files = StagingFile.findByRepository(repo);
        Map<String, byte[]> pomCache = new HashMap<>();
        Set<String> allStagingPaths = new HashSet<>();

        for (StagingFile sf : files) {
            if (sf.receivedAt != null) {
                allStagingPaths.add(sf.path);
                if (sf.path.endsWith(".pom")) {
                    byte[] content = readBlob(sf.content);
                    if (content != null) {
                        pomCache.put(sf.path, content);
                    }
                }
            }
        }

        if (pomCache.isEmpty()) {
            errors.add("No POM files found in upload");
            return new ValidationResult(errors);
        }

        ModelBuilder modelBuilder = new DefaultModelBuilderFactory().newInstance();
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        List<Model> effectiveModels = new ArrayList<>();
        int pomCount = pomCache.size();
        int pomIndex = 0;

        for (Map.Entry<String, byte[]> entry : pomCache.entrySet()) {
            String path = entry.getKey();
            byte[] pomBytes = entry.getValue();
            pomIndex++;
            String pomName = path.substring(path.lastIndexOf('/') + 1);

            if (progress != null) {
                progress.onPomParsed(pomIndex, pomCount, pomName);
            }

            try {
                StagingModelResolver resolver = new StagingModelResolver(pomCache, httpClient);

                DefaultModelBuildingRequest request = new DefaultModelBuildingRequest();
                request.setModelSource(new ByteArrayModelSource(path, pomBytes));
                request.setModelResolver(resolver);
                request.setValidationLevel(ModelBuildingRequest.VALIDATION_LEVEL_MINIMAL);
                request.setProcessPlugins(false);
                request.setSystemProperties(System.getProperties());

                ModelBuildingResult result = modelBuilder.build(request);
                Model effectiveModel = result.getEffectiveModel();
                Model rawModel = result.getRawModel();

                persistModule(repo, effectiveModel, rawModel, true);
                effectiveModels.add(effectiveModel);
                validatePomMetadata(effectiveModel, path, errors);
            } catch (ModelBuildingException e) {
                String errorMsg = "Failed to resolve POM " + path + ": " + summarizeModelError(e);
                errors.add(errorMsg);
                log.warnf(errorMsg);
                persistFromRawPom(repo, pomBytes, path);
            }
        }

        List<DepToCheck> depsToCheck = new ArrayList<>();
        for (Model model : effectiveModels) {
            String moduleGav = model.getGroupId() + ":" + model.getArtifactId() + ":" + model.getVersion();
            for (Dependency dep : model.getDependencies()) {
                if ("test".equals(dep.getScope()) || "system".equals(dep.getScope())
                        || "provided".equals(dep.getScope())) {
                    continue;
                }
                depsToCheck.add(new DepToCheck(moduleGav, dep));
            }
        }

        Map<String, List<DepToCheck>> depsByGav = new LinkedHashMap<>();
        for (DepToCheck dtc : depsToCheck) {
            String v = dtc.dep.getVersion();
            if (v == null || v.isEmpty()) {
                continue;
            }
            String gavKey = dtc.dep.getGroupId() + ":" + dtc.dep.getArtifactId() + ":" + v;
            depsByGav.computeIfAbsent(gavKey, k -> new ArrayList<>()).add(dtc);
        }

        Set<String> nonStagingGavs = new HashSet<>();
        for (String gavKey : depsByGav.keySet()) {
            String[] parts = gavKey.split(":");
            if (!isInStaging(parts[0], parts[1], parts[2], allStagingPaths)) {
                nonStagingGavs.add(gavKey);
            }
        }

        Set<String> cachedGavs = CentralArtifactCache.findExistingGavKeys(nonStagingGavs);

        Set<String> needCentralCheck = new HashSet<>();
        for (String gavKey : nonStagingGavs) {
            if (cachedGavs.contains(gavKey)) {
                continue;
            }
            if (!gavKey.substring(gavKey.lastIndexOf(':') + 1).endsWith("-SNAPSHOT")) {
                needCentralCheck.add(gavKey);
            }
        }

        Set<String> extraRepoUrls = new HashSet<>();
        for (Model model : effectiveModels) {
            if (model.getRepositories() != null) {
                for (Repository repo2 : model.getRepositories()) {
                    String url = repo2.getUrl();
                    if (url != null && !url.contains("repo.maven.apache.org")
                            && !url.contains("repo1.maven.org")) {
                        if (!url.endsWith("/")) {
                            url += "/";
                        }
                        extraRepoUrls.add(url);
                    }
                }
            }
        }

        Set<String> foundInCentral = checkCentralBatch(needCentralCheck, httpClient, progress);
        for (String gavKey : foundInCentral) {
            String[] parts = gavKey.split(":");
            CentralArtifactCache.cache(parts[0], parts[1], parts[2]);
            cachedGavs.add(gavKey);
        }

        if (!extraRepoUrls.isEmpty()) {
            Set<String> stillMissing = new HashSet<>(needCentralCheck);
            stillMissing.removeAll(foundInCentral);
            if (!stillMissing.isEmpty()) {
                Set<String> foundInExtra = checkExtraRepositories(stillMissing, extraRepoUrls,
                        httpClient);
                for (String gavKey : foundInExtra) {
                    String[] parts = gavKey.split(":");
                    CentralArtifactCache.cache(parts[0], parts[1], parts[2]);
                    cachedGavs.add(gavKey);
                }
            }
        }

        Set<String> unavailableGavs = new HashSet<>();
        for (String gavKey : depsByGav.keySet()) {
            String[] parts = gavKey.split(":");
            if (isInStaging(parts[0], parts[1], parts[2], allStagingPaths)) {
                continue;
            }
            if (cachedGavs.contains(gavKey)) {
                continue;
            }
            unavailableGavs.add(gavKey);
        }
        for (String gavKey : unavailableGavs) {
            Set<String> reportedModules = new HashSet<>();
            for (DepToCheck dtc : depsByGav.get(gavKey)) {
                if (reportedModules.add(dtc.moduleGav)) {
                    errors.add(dtc.moduleGav + " depends on " + gavKey
                            + " which is not available");
                }
            }
        }

        validateVersionConsistency(effectiveModels, errors);
        validateAlreadyPublished(effectiveModels, errors);
        validateNamespaceOwnership(repo.user, effectiveModels, errors);
        validateFileOwnership(pomCache, allStagingPaths, errors);
        validateRequiredArtifacts(effectiveModels, allStagingPaths, errors);
        validateSignatures(repo, files, allStagingPaths, progress, errors);

        return new ValidationResult(errors);
    }

    private static void validateRequiredArtifacts(List<Model> models, Set<String> allPaths,
            List<String> errors) {
        for (Model model : models) {
            String packaging = model.getPackaging();
            if ("pom".equals(packaging)) {
                continue;
            }
            String gav = model.getGroupId() + ":" + model.getArtifactId() + ":" + model.getVersion();
            String ext = switch (packaging) {
                case "maven-plugin", "maven-archetype", "ejb", "ejb3",
                        "java-source", "javadoc", "bundle" -> "jar";
                default -> packaging;
            };
            if (!hasArtifact(model, "." + ext, allPaths)) {
                errors.add(gav + " is missing required artifact: " + ext);
            }
        }
    }

    private static boolean hasArtifact(Model model, String suffix, Set<String> allPaths) {
        String groupPath = model.getGroupId().replace('.', '/');
        String artifactId = model.getArtifactId();
        String version = model.getVersion();

        String base = groupPath + "/" + artifactId + "/" + version
                + "/" + artifactId + "-" + version;
        if (allPaths.contains(base + suffix)) {
            return true;
        }

        if (version.endsWith("-SNAPSHOT")) {
            String baseVersion = version.substring(0, version.length() - "-SNAPSHOT".length());
            String prefix = groupPath + "/" + artifactId + "/";
            String fileMarker = "/" + artifactId + "-" + baseVersion + "-";
            for (String path : allPaths) {
                if (path.startsWith(prefix) && path.contains(fileMarker)
                        && path.endsWith(suffix)
                        && !path.endsWith("-SNAPSHOT" + suffix)) {
                    String fileName = path.substring(path.lastIndexOf('/') + 1);
                    if (fileName.startsWith(artifactId + "-" + baseVersion + "-")
                            && fileName.endsWith(suffix)) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    private static void validateVersionConsistency(List<Model> models, List<String> errors) {
        List<String> snapshots = new ArrayList<>();
        List<String> releases = new ArrayList<>();
        for (Model model : models) {
            String version = model.getVersion();
            if (version == null) {
                continue;
            }
            String gav = model.getGroupId() + ":" + model.getArtifactId() + ":" + version;
            if (version.endsWith("-SNAPSHOT")) {
                snapshots.add(gav);
            } else {
                releases.add(gav);
            }
        }
        if (!snapshots.isEmpty() && !releases.isEmpty()) {
            errors.add("Upload mixes snapshot and release versions. Snapshots: "
                    + snapshots.get(0) + (snapshots.size() > 1 ? " (+" + (snapshots.size() - 1) + " more)" : "")
                    + ". Releases: "
                    + releases.get(0) + (releases.size() > 1 ? " (+" + (releases.size() - 1) + " more)" : ""));
        }
    }

    private static void validateAlreadyPublished(List<Model> models, List<String> errors) {
        for (Model model : models) {
            String groupId = model.getGroupId();
            String artifactId = model.getArtifactId();
            String version = model.getVersion();
            if (groupId == null || artifactId == null || version == null) {
                continue;
            }
            if (version.endsWith("-SNAPSHOT")) {
                continue;
            }
            ModuleMetadata existing = ModuleMetadata.findPublishedByGav(groupId, artifactId, version);
            if (existing != null) {
                errors.add(groupId + ":" + artifactId + ":" + version
                        + " has already been published and cannot be re-published");
            }
        }
    }

    private static void validateNamespaceOwnership(User user, List<Model> models,
            List<String> errors) {
        for (Model model : models) {
            String groupId = model.getGroupId();
            if (groupId == null) {
                continue;
            }
            if (!Namespace.isGroupIdAllowed(user, groupId)) {
                String gav = groupId + ":" + model.getArtifactId() + ":" + model.getVersion();
                errors.add(gav + " uses group ID '" + groupId
                        + "' which is not a verified namespace on your account");
            }
        }
    }

    private static void validateFileOwnership(Map<String, byte[]> pomCache, Set<String> allPaths,
            List<String> errors) {
        Map<String, String> dirToPrefix = new HashMap<>();
        for (String pomPath : pomCache.keySet()) {
            int lastSlash = pomPath.lastIndexOf('/');
            if (lastSlash <= 0) {
                continue;
            }
            String dir = pomPath.substring(0, lastSlash + 1);
            String pomFilename = pomPath.substring(lastSlash + 1);
            String prefix = pomFilename.substring(0, pomFilename.length() - ".pom".length());
            dirToPrefix.put(dir, prefix);
        }

        for (String path : allPaths) {
            int lastSlash = path.lastIndexOf('/');
            if (lastSlash <= 0) {
                errors.add("Invalid artifact path (no directory structure): " + path);
                continue;
            }

            String dir = path.substring(0, lastSlash + 1);
            String filename = path.substring(lastSlash + 1);

            if (!dirToPrefix.containsKey(dir)) {
                errors.add("File does not belong to any module in this release: " + path);
                continue;
            }

            String expectedPrefix = dirToPrefix.get(dir);
            if (!filename.startsWith(expectedPrefix)) {
                errors.add("Filename does not match module: expected prefix '"
                        + expectedPrefix + "' but got '" + filename + "' in " + path);
            }
        }
    }

    private static void validatePomMetadata(Model model, String path, List<String> errors) {
        String gav = model.getGroupId() + ":" + model.getArtifactId() + ":" + model.getVersion();
        if (isBlank(model.getName())) {
            errors.add(gav + " is missing required POM element: <name>");
        }
        if (isBlank(model.getDescription())) {
            errors.add(gav + " is missing required POM element: <description>");
        }
        if (isBlank(model.getUrl())) {
            errors.add(gav + " is missing required POM element: <url>");
        }
        if (model.getLicenses() == null || model.getLicenses().isEmpty()) {
            errors.add(gav + " is missing required POM element: <licenses>");
        }
        if (model.getDevelopers() == null || model.getDevelopers().isEmpty()) {
            errors.add(gav + " is missing required POM element: <developers>");
        }
        if (model.getScm() == null
                || (isBlank(model.getScm().getUrl()) && isBlank(model.getScm().getConnection()))) {
            errors.add(gav + " is missing required POM element: <scm>");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private void validateSignatures(StagingRepository repo, List<StagingFile> files,
            Set<String> allStagingPaths, ValidationProgress progress, List<String> errors) {
        List<StagingFile> artifactFiles = new ArrayList<>();
        Map<String, StagingFile> filesByPath = new HashMap<>();
        for (StagingFile sf : files) {
            if (sf.receivedAt != null) {
                filesByPath.put(sf.path, sf);
                if (!sf.path.endsWith(".asc") && !sf.path.endsWith(".md5")
                        && !sf.path.endsWith(".sha1") && !sf.path.endsWith(".sha256")
                        && !sf.path.endsWith(".sha512") && !sf.path.endsWith("/maven-metadata.xml")) {
                    artifactFiles.add(sf);
                }
            }
        }

        if (artifactFiles.isEmpty()) {
            return;
        }

        for (StagingFile sf : artifactFiles) {
            if (!allStagingPaths.contains(sf.path + ".asc")) {
                errors.add("Missing GPG signature: " + sf.path + ".asc");
            }
        }

        if (!errors.isEmpty()) {
            return;
        }

        List<GpgKey> userKeys = GpgKey.findByUser(repo.user);
        if (userKeys.isEmpty()) {
            errors.add("No GPG keys registered — upload your public key in Account > Security");
            return;
        }

        Set<String> verifiedEmails = VerifiedEmail.findVerifiedByUser(repo.user).stream()
                .map(ve -> ve.email.toLowerCase())
                .collect(Collectors.toSet());

        List<String> armoredKeys = userKeys.stream()
                .filter(k -> {
                    try {
                        PgpVerifier.ParsedKey parsed = PgpVerifier.parsePublicKey(k.publicKeyArmored);
                        return parsed.userIds().stream()
                                .map(PgpVerifier::extractEmail)
                                .filter(Objects::nonNull)
                                .anyMatch(email -> verifiedEmails.contains(email.toLowerCase()));
                    } catch (Exception e) {
                        return false;
                    }
                })
                .map(k -> k.publicKeyArmored)
                .toList();

        if (armoredKeys.isEmpty()) {
            errors.add("No GPG keys with verified emails — verify at least one email on your GPG key in Account > Security");
            return;
        }

        int total = artifactFiles.size();
        int current = 0;
        for (StagingFile sf : artifactFiles) {
            current++;
            String fileName = sf.path.substring(sf.path.lastIndexOf('/') + 1);
            if (progress != null) {
                progress.onSignatureChecked(current, total, fileName);
            }

            byte[] content = readBlob(sf.content);
            StagingFile ascFile = filesByPath.get(sf.path + ".asc");
            byte[] ascContent = ascFile != null ? readBlob(ascFile.content) : null;

            if (content == null || ascContent == null) {
                errors.add("Cannot read content for signature verification: " + sf.path);
                continue;
            }

            if (!PgpVerifier.verifyDetachedSignature(content, ascContent, armoredKeys)) {
                long sigKeyId = PgpVerifier.extractSignatureKeyId(ascContent);
                String keyIdHex = sigKeyId != 0 ? String.format("%016X", sigKeyId) : "unknown";
                errors.add("GPG signature verification failed for " + sf.path
                        + " (signed with key " + keyIdHex + " which is not registered)");
            }
        }
    }

    private record DepToCheck(String moduleGav, Dependency dep) {
    }

    private static boolean isInStaging(String groupId, String artifactId, String version,
            Set<String> allStagingPaths) {
        String path = toArtifactPath(groupId, artifactId, version, "jar");
        if (allStagingPaths.contains(path)) {
            return true;
        }
        String pomPath = toArtifactPath(groupId, artifactId, version, "pom");
        if (allStagingPaths.contains(pomPath)) {
            return true;
        }
        if (version.endsWith("-SNAPSHOT")) {
            String prefix = groupId.replace('.', '/') + "/" + artifactId + "/";
            for (String p : allStagingPaths) {
                if (p.startsWith(prefix) && p.contains("/" + artifactId + "-")) {
                    return true;
                }
            }
        }
        return false;
    }

    private Set<String> checkCentralBatch(Set<String> gavKeys, HttpClient httpClient,
            ValidationProgress progress) {
        if (gavKeys.isEmpty()) {
            return Set.of();
        }

        int total = gavKeys.size();
        int current = 0;
        int failed = 0;
        Set<String> found = new HashSet<>();
        List<String> gavList = new ArrayList<>(gavKeys);
        int batchSize = 50;

        for (int i = 0; i < gavList.size(); i += batchSize) {
            List<String> batch = gavList.subList(i, Math.min(i + batchSize, gavList.size()));
            Map<String, CompletableFuture<HttpResponse<Void>>> futures = new LinkedHashMap<>();
            for (String gavKey : batch) {
                String[] parts = gavKey.split(":");
                String path = toArtifactPath(parts[0], parts[1], parts[2], "pom");
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(MAVEN_CENTRAL + path))
                        .method("HEAD", HttpRequest.BodyPublishers.noBody())
                        .timeout(Duration.ofSeconds(15))
                        .build();
                futures.put(gavKey, httpClient.sendAsync(request,
                        HttpResponse.BodyHandlers.discarding()));
            }

            for (Map.Entry<String, CompletableFuture<HttpResponse<Void>>> entry : futures.entrySet()) {
                current++;
                if (progress != null) {
                    progress.onDependencyChecked(current, total, entry.getKey());
                }
                try {
                    HttpResponse<Void> resp = entry.getValue().join();
                    if (resp.statusCode() == 200) {
                        found.add(entry.getKey());
                    }
                } catch (Exception e) {
                    failed++;
                    log.warnf("Failed to check %s on Maven Central: %s", entry.getKey(),
                            e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
                }
            }
        }

        if (failed > 0) {
            log.warnf("Maven Central dependency checks: %d succeeded, %d failed out of %d",
                    found.size(), failed, total);
        }

        return found;
    }

    private Set<String> checkExtraRepositories(Set<String> gavKeys, Set<String> repoUrls,
            HttpClient httpClient) {
        Set<String> found = new HashSet<>();
        for (String repoUrl : repoUrls) {
            Set<String> remaining = new HashSet<>(gavKeys);
            remaining.removeAll(found);
            if (remaining.isEmpty()) {
                break;
            }
            log.infof("Checking %d dependencies against %s", remaining.size(), repoUrl);
            List<String> gavList = new ArrayList<>(remaining);
            int batchSize = 50;
            for (int i = 0; i < gavList.size(); i += batchSize) {
                List<String> batch = gavList.subList(i, Math.min(i + batchSize, gavList.size()));
                Map<String, CompletableFuture<HttpResponse<Void>>> futures = new LinkedHashMap<>();
                for (String gavKey : batch) {
                    String[] parts = gavKey.split(":");
                    String path = toArtifactPath(parts[0], parts[1], parts[2], "pom");
                    HttpRequest request = HttpRequest.newBuilder()
                            .uri(URI.create(repoUrl + path))
                            .method("HEAD", HttpRequest.BodyPublishers.noBody())
                            .timeout(Duration.ofSeconds(15))
                            .build();
                    futures.put(gavKey, httpClient.sendAsync(request,
                            HttpResponse.BodyHandlers.discarding()));
                }
                for (Map.Entry<String, CompletableFuture<HttpResponse<Void>>> entry : futures.entrySet()) {
                    try {
                        HttpResponse<Void> resp = entry.getValue().join();
                        if (resp.statusCode() == 200) {
                            found.add(entry.getKey());
                        }
                    } catch (Exception e) {
                        log.warnf("Failed to check %s on %s: %s", entry.getKey(), repoUrl,
                                e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
                    }
                }
            }
        }
        if (!found.isEmpty()) {
            log.infof("Found %d dependencies in extra repositories", found.size());
        }
        return found;
    }

    private static String toArtifactPath(String groupId, String artifactId, String version, String ext) {
        return groupId.replace('.', '/') + "/" + artifactId + "/" + version
                + "/" + artifactId + "-" + version + "." + ext;
    }

    private static String summarizeModelError(ModelBuildingException e) {
        String msg = e.getMessage();
        int idx = msg.indexOf('\n');
        return idx > 0 ? msg.substring(0, idx) : msg;
    }

    private void persistModule(StagingRepository repo, Model effectiveModel, Model rawModel,
            boolean resolved) {
        ModuleMetadata meta = new ModuleMetadata();
        meta.stagingRepository = repo;
        meta.groupId = effectiveModel.getGroupId();
        meta.artifactId = effectiveModel.getArtifactId();
        meta.version = effectiveModel.getVersion();
        meta.packaging = effectiveModel.getPackaging();
        meta.name = effectiveModel.getName();
        meta.description = effectiveModel.getDescription();
        meta.resolutionSuccessful = resolved;

        if (effectiveModel.getParent() != null) {
            meta.parentGroupId = effectiveModel.getParent().getGroupId();
            meta.parentArtifactId = effectiveModel.getParent().getArtifactId();
            meta.parentVersion = effectiveModel.getParent().getVersion();
        }

        meta.dependenciesJson = toJson(effectiveModel.getDependencies().stream()
                .map(MavenMetadataExtractor::toDep).toList());

        boolean rawHasManagedDeps = rawModel.getDependencyManagement() != null
                && !rawModel.getDependencyManagement().getDependencies().isEmpty();
        if (rawHasManagedDeps && effectiveModel.getDependencyManagement() != null) {
            meta.managedDependenciesJson = toJson(
                    effectiveModel.getDependencyManagement().getDependencies().stream()
                            .map(MavenMetadataExtractor::toDep).toList());
        }

        meta.licensesJson = toJson(effectiveModel.getLicenses().stream()
                .map(l -> new LicenseInfo(l.getName(), l.getUrl())).toList());
        meta.developersJson = toJson(effectiveModel.getDevelopers().stream()
                .map(d -> new DeveloperInfo(d.getName(), d.getEmail(),
                        d.getOrganization(), d.getOrganizationUrl())).toList());
        meta.url = effectiveModel.getUrl();

        meta.javaVersion = extractJavaVersion(effectiveModel);
        if (effectiveModel.getScm() != null) {
            meta.scmUrl = effectiveModel.getScm().getUrl();
        }

        meta.persist();
    }

    private void persistFromRawPom(StagingRepository repo, byte[] pomBytes, String path) {
        try {
            MavenXpp3Reader reader = new MavenXpp3Reader();
            Model rawModel = reader.read(new InputStreamReader(
                    new ByteArrayInputStream(pomBytes), StandardCharsets.UTF_8));
            if (rawModel.getGroupId() == null && rawModel.getParent() != null) {
                rawModel.setGroupId(rawModel.getParent().getGroupId());
            }
            if (rawModel.getVersion() == null && rawModel.getParent() != null) {
                rawModel.setVersion(rawModel.getParent().getVersion());
            }
            persistModule(repo, rawModel, rawModel, false);
        } catch (Exception e) {
            log.warnf("Failed to parse raw POM %s: %s", path, e.getMessage());
        }
    }

    private static String extractJavaVersion(Model model) {
        Properties props = model.getProperties();
        if (props == null) {
            return null;
        }
        String release = props.getProperty("maven.compiler.release");
        if (release != null) {
            return release;
        }
        String target = props.getProperty("maven.compiler.target");
        if (target != null) {
            return target;
        }
        return props.getProperty("maven.compiler.source");
    }

    private static DepInfo toDep(Dependency d) {
        return new DepInfo(d.getGroupId(), d.getArtifactId(), d.getVersion(),
                d.getType(), d.getScope(), d.getClassifier(), d.isOptional());
    }

    private static String toJson(Object obj) {
        try {
            String json = MAPPER.writeValueAsString(obj);
            return "[]".equals(json) ? null : json;
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    public static String toErrorsJson(List<String> errors) {
        if (errors == null || errors.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(errors);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static byte[] readBlob(Blob blob) {
        if (blob == null) {
            return null;
        }
        try {
            return blob.getBytes(1, (int) blob.length());
        } catch (SQLException e) {
            log.warn("Failed to read blob", e);
            return null;
        }
    }

    public record DepInfo(String groupId, String artifactId, String version,
            String type, String scope, String classifier, boolean optional) {
    }

    public record LicenseInfo(String name, String url) {
    }

    public record DeveloperInfo(String name, String email, String organization, String organizationUrl) {
    }

    static class ByteArrayModelSource implements ModelSource {
        private final String location;
        private final byte[] content;

        ByteArrayModelSource(String location, byte[] content) {
            this.location = location;
            this.content = content;
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(content);
        }

        @Override
        public String getLocation() {
            return location;
        }
    }

    static class StagingModelResolver implements ModelResolver {
        private final Map<String, byte[]> stagingPoms;
        private final HttpClient httpClient;
        private final Map<String, byte[]> downloadCache = new HashMap<>();

        StagingModelResolver(Map<String, byte[]> stagingPoms, HttpClient httpClient) {
            this.stagingPoms = stagingPoms;
            this.httpClient = httpClient;
        }

        @Override
        public ModelSource resolveModel(String groupId, String artifactId, String version)
                throws UnresolvableModelException {
            String path = toPath(groupId, artifactId, version);
            byte[] content = stagingPoms.get(path);
            if (content != null) {
                return new ByteArrayModelSource(path, content);
            }

            if (version.endsWith("-SNAPSHOT")) {
                Map.Entry<String, byte[]> match = findSnapshotInStaging(groupId, artifactId, version);
                if (match != null) {
                    return new ByteArrayModelSource(match.getKey(), match.getValue());
                }
            }

            content = downloadCache.get(path);
            if (content != null) {
                return new ByteArrayModelSource(path, content);
            }

            content = downloadFromCentral(path);
            if (content != null) {
                downloadCache.put(path, content);
                return new ByteArrayModelSource(path, content);
            }

            throw new UnresolvableModelException(
                    "Could not resolve " + groupId + ":" + artifactId + ":" + version,
                    groupId, artifactId, version);
        }

        private Map.Entry<String, byte[]> findSnapshotInStaging(String groupId, String artifactId,
                String snapshotVersion) {
            String baseVersion = snapshotVersion.substring(0, snapshotVersion.length() - "-SNAPSHOT".length());
            String prefix = groupId.replace('.', '/') + "/" + artifactId + "/" + baseVersion + "-";
            String suffix = ".pom";

            for (Map.Entry<String, byte[]> entry : stagingPoms.entrySet()) {
                String p = entry.getKey();
                if (p.startsWith(prefix) && p.endsWith(suffix)
                        && p.contains("/" + artifactId + "-" + baseVersion + "-")) {
                    return entry;
                }
            }
            return null;
        }

        @Override
        public ModelSource resolveModel(Parent parent) throws UnresolvableModelException {
            return resolveModel(parent.getGroupId(), parent.getArtifactId(), parent.getVersion());
        }

        @Override
        public ModelSource resolveModel(Dependency dependency) throws UnresolvableModelException {
            return resolveModel(dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion());
        }

        @Override
        public void addRepository(Repository repository) throws InvalidRepositoryException {
        }

        @Override
        public void addRepository(Repository repository, boolean replace) throws InvalidRepositoryException {
        }

        @Override
        public ModelResolver newCopy() {
            return new StagingModelResolver(stagingPoms, httpClient);
        }

        private byte[] downloadFromCentral(String path) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(MAVEN_CENTRAL + path))
                        .timeout(Duration.ofSeconds(15))
                        .build();
                HttpResponse<byte[]> response = httpClient.send(request,
                        HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() == 200) {
                    return response.body();
                }
            } catch (IOException | InterruptedException e) {
                log.debugf("Failed to download %s from Maven Central: %s", path, e.getMessage());
            }
            return null;
        }

        private static String toPath(String groupId, String artifactId, String version) {
            return groupId.replace('.', '/') + "/" + artifactId + "/" + version
                    + "/" + artifactId + "-" + version + ".pom";
        }
    }
}
