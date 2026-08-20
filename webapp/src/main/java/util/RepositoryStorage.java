package util;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.StartupEvent;

import model.StagingRepository;

import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

@ApplicationScoped
public class RepositoryStorage {

    private static final Logger log = Logger.getLogger(RepositoryStorage.class);
    private static final DateTimeFormatter TIMESTAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    @ConfigProperty(name = "subway.repo.dir", defaultValue = "${user.home}/.subway/repo")
    String repoDir;

    void onStartup(@Observes StartupEvent ev) {
        LaunchMode mode = LaunchMode.current();
        if (mode != LaunchMode.DEVELOPMENT && mode != LaunchMode.TEST) {
            return;
        }
        long published = QuarkusTransaction.requiringNew().call(() ->
                StagingRepository.count("status", StagingRepository.StagingStatus.PUBLISHED));
        if (published > 0) {
            return;
        }
        Path root = Path.of(repoDir);
        if (!Files.isDirectory(root)) {
            return;
        }
        try {
            deleteDirectoryContents(root);
            log.info("Cleared stale repository directory (fresh DB in dev/test mode)");
        } catch (IOException e) {
            log.warn("Failed to clear stale repository directory", e);
        }
    }

    private static void deleteDirectoryContents(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder())
                    .filter(p -> !p.equals(dir))
                    .forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    });
        }
    }

    public record FileEntry(String path, byte[] content) {
    }

    public void publish(String releaseId, List<FileEntry> files) throws IOException {
        boolean isSnapshot = files.stream()
                .filter(f -> f.path.endsWith(".pom"))
                .anyMatch(f -> f.path.contains("-SNAPSHOT"));
        Path repoRoot = Path.of(repoDir, isSnapshot ? "snapshots" : "releases");

        for (FileEntry file : files) {
            Path target = repoRoot.resolve(file.path);
            Files.createDirectories(target.getParent());
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.write(tmp, file.content);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            generateHashFiles(target, file.content);
        }

        Set<String> updatedModules = new LinkedHashSet<>();
        for (FileEntry file : files) {
            if (file.path.endsWith(".pom")) {
                String dir = file.path.substring(0, file.path.lastIndexOf('/'));
                String moduleDir = dir.substring(0, dir.lastIndexOf('/'));
                updatedModules.add(moduleDir);
            }
        }

        for (String moduleDir : updatedModules) {
            updateMavenMetadata(repoRoot, moduleDir);
            if (isSnapshot) {
                updateSnapshotVersionMetadata(repoRoot, moduleDir);
            }
        }

        log.infof("Published %d files to %s repository: %s",
                files.size(), isSnapshot ? "snapshots" : "releases", releaseId);
    }

    private void updateMavenMetadata(Path repoRoot, String moduleDir) throws IOException {
        Path moduleBase = repoRoot.resolve(moduleDir);
        if (!Files.isDirectory(moduleBase)) {
            return;
        }

        String[] parts = moduleDir.split("/");
        String artifactId = parts[parts.length - 1];
        StringBuilder groupId = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) groupId.append('.');
            groupId.append(parts[i]);
        }

        List<String> versions = new ArrayList<>();
        try (var dirs = Files.list(moduleBase)) {
            dirs.filter(Files::isDirectory)
                    .map(p -> p.getFileName().toString())
                    .sorted(this::compareVersions)
                    .forEach(versions::add);
        }

        if (versions.isEmpty()) {
            return;
        }

        String latest = versions.get(versions.size() - 1);
        String release = versions.stream()
                .filter(v -> !v.endsWith("-SNAPSHOT"))
                .reduce((a, b) -> b)
                .orElse(null);

        StringWriter sw = new StringWriter();
        sw.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sw.write("<metadata>\n");
        sw.write("  <groupId>" + groupId + "</groupId>\n");
        sw.write("  <artifactId>" + artifactId + "</artifactId>\n");
        sw.write("  <versioning>\n");
        sw.write("    <latest>" + latest + "</latest>\n");
        if (release != null) {
            sw.write("    <release>" + release + "</release>\n");
        }
        sw.write("    <versions>\n");
        for (String v : versions) {
            sw.write("      <version>" + v + "</version>\n");
        }
        sw.write("    </versions>\n");
        sw.write("    <lastUpdated>" + TIMESTAMP_FMT.format(LocalDateTime.now()) + "</lastUpdated>\n");
        sw.write("  </versioning>\n");
        sw.write("</metadata>\n");

        byte[] metadataBytes = sw.toString().getBytes(StandardCharsets.UTF_8);
        Path metadataPath = moduleBase.resolve("maven-metadata.xml");
        writeAtomically(metadataPath, metadataBytes);
        generateHashFiles(metadataPath, metadataBytes);
    }

    private void writeAtomically(Path target, byte[] content) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, content);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    int compareVersions(String a, String b) {
        String[] pa = a.replace("-SNAPSHOT", "").split("\\.");
        String[] pb = b.replace("-SNAPSHOT", "").split("\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int na = i < pa.length ? parseSegment(pa[i]) : 0;
            int nb = i < pb.length ? parseSegment(pb[i]) : 0;
            if (na != nb) return Integer.compare(na, nb);
        }
        boolean aSnap = a.endsWith("-SNAPSHOT");
        boolean bSnap = b.endsWith("-SNAPSHOT");
        if (aSnap != bSnap) return aSnap ? -1 : 1;
        return 0;
    }

    private static int parseSegment(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static final Pattern SNAPSHOT_TS_PATTERN =
            Pattern.compile(".*-(\\d{8}\\.\\d{6})-(\\d+)\\..+");

    private void updateSnapshotVersionMetadata(Path repoRoot, String moduleDir) throws IOException {
        Path moduleBase = repoRoot.resolve(moduleDir);
        if (!Files.isDirectory(moduleBase)) {
            return;
        }

        String[] parts = moduleDir.split("/");
        String artifactId = parts[parts.length - 1];
        StringBuilder groupId = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) groupId.append('.');
            groupId.append(parts[i]);
        }

        try (var dirs = Files.list(moduleBase)) {
            dirs.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().endsWith("-SNAPSHOT"))
                    .forEach(versionDir -> {
                        try {
                            writeSnapshotVersionMetadata(versionDir, groupId.toString(),
                                    artifactId, versionDir.getFileName().toString());
                        } catch (IOException e) {
                            log.warnf("Failed to update snapshot version metadata: %s", versionDir);
                        }
                    });
        }
    }

    private void writeSnapshotVersionMetadata(Path versionDir, String groupIdStr,
            String artifactId, String baseVersion) throws IOException {
        Pattern tsPattern = Pattern.compile(
                Pattern.quote(artifactId) + "-(\\d{8}\\.\\d{6})-(\\d+)\\..+");

        String latestTimestamp = null;
        int latestBuild = 0;

        try (var fileStream = Files.list(versionDir)) {
            for (Path file : (Iterable<Path>) fileStream::iterator) {
                if (!Files.isRegularFile(file)) continue;
                Matcher m = tsPattern.matcher(file.getFileName().toString());
                if (m.matches()) {
                    String ts = m.group(1);
                    int bn = Integer.parseInt(m.group(2));
                    if (bn > latestBuild || (bn == latestBuild && ts.compareTo(latestTimestamp) > 0)) {
                        latestTimestamp = ts;
                        latestBuild = bn;
                    }
                }
            }
        }

        if (latestTimestamp == null) {
            return;
        }

        StringWriter sw = new StringWriter();
        sw.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sw.write("<metadata>\n");
        sw.write("  <groupId>" + groupIdStr + "</groupId>\n");
        sw.write("  <artifactId>" + artifactId + "</artifactId>\n");
        sw.write("  <version>" + baseVersion + "</version>\n");
        sw.write("  <versioning>\n");
        sw.write("    <snapshot>\n");
        sw.write("      <timestamp>" + latestTimestamp + "</timestamp>\n");
        sw.write("      <buildNumber>" + latestBuild + "</buildNumber>\n");
        sw.write("    </snapshot>\n");
        sw.write("    <lastUpdated>" + latestTimestamp.replace(".", "") + "</lastUpdated>\n");
        sw.write("  </versioning>\n");
        sw.write("</metadata>\n");

        byte[] metadataBytes = sw.toString().getBytes(StandardCharsets.UTF_8);
        Path metadataPath = versionDir.resolve("maven-metadata.xml");
        writeAtomically(metadataPath, metadataBytes);
        generateHashFiles(metadataPath, metadataBytes);
    }

    private void generateHashFiles(Path target, byte[] content) throws IOException {
        writeHash(target, content, "MD5", ".md5");
        writeHash(target, content, "SHA-1", ".sha1");
        writeHash(target, content, "SHA-256", ".sha256");
        writeHash(target, content, "SHA-512", ".sha512");
    }

    private void writeHash(Path target, byte[] content, String algorithm, String suffix)
            throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance(algorithm);
            String hash = HexFormat.of().formatHex(digest.digest(content));
            writeAtomically(Path.of(target + suffix), hash.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    public Path getRepoRoot(boolean snapshot) {
        return Path.of(repoDir, snapshot ? "snapshots" : "releases");
    }
}
