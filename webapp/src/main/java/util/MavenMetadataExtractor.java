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
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import model.CentralArtifactCache;
import model.ModuleMetadata;
import model.StagingFile;
import model.StagingRepository;

import org.apache.maven.model.Dependency;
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

        int depTotal = depsToCheck.size();
        int depIndex = 0;
        for (DepToCheck dtc : depsToCheck) {
            depIndex++;
            String depGav = dtc.dep.getGroupId() + ":" + dtc.dep.getArtifactId() + ":" + dtc.dep.getVersion();
            if (progress != null) {
                progress.onDependencyChecked(depIndex, depTotal, depGav);
            }
            if (!isDependencyAvailable(dtc.dep, allStagingPaths, pomCache, httpClient)) {
                errors.add(dtc.moduleGav + " depends on " + depGav + " which is not available");
            }
        }

        return new ValidationResult(errors);
    }

    private record DepToCheck(String moduleGav, Dependency dep) {
    }

    private boolean isDependencyAvailable(Dependency dep, Set<String> allStagingPaths,
            Map<String, byte[]> pomCache, HttpClient httpClient) {
        String groupId = dep.getGroupId();
        String artifactId = dep.getArtifactId();
        String version = dep.getVersion();

        if (version == null || version.isEmpty()) {
            return true;
        }

        String type = dep.getType();
        if (type == null || type.isEmpty()) {
            type = "jar";
        }
        String ext = "pom".equals(type) ? "pom" : type;

        String path = toArtifactPath(groupId, artifactId, version, ext);
        if (allStagingPaths.contains(path)) {
            return true;
        }

        if (version.endsWith("-SNAPSHOT")) {
            String prefix = groupId.replace('.', '/') + "/" + artifactId + "/";
            for (String p : allStagingPaths) {
                if (p.startsWith(prefix) && p.endsWith("." + ext)
                        && p.contains("/" + artifactId + "-")) {
                    return true;
                }
            }
        }

        if (CentralArtifactCache.exists(groupId, artifactId, version)) {
            return true;
        }

        if (existsInCentral(groupId, artifactId, version, ext, httpClient)) {
            CentralArtifactCache.cache(groupId, artifactId, version);
            return true;
        }

        return false;
    }

    private boolean existsInCentral(String groupId, String artifactId, String version,
            String ext, HttpClient httpClient) {
        if (version.endsWith("-SNAPSHOT")) {
            return false;
        }
        String path = toArtifactPath(groupId, artifactId, version, ext);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(MAVEN_CENTRAL + path))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(15))
                    .build();
            HttpResponse<Void> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (IOException | InterruptedException e) {
            log.debugf("Failed to check %s in Maven Central: %s", path, e.getMessage());
            return false;
        }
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
