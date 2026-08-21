package io.quarkus.subway.extension;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import javax.inject.Named;
import javax.inject.Singleton;

import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.artifact.repository.ArtifactRepository;
import org.apache.maven.artifact.repository.MavenArtifactRepository;
import org.apache.maven.artifact.repository.layout.DefaultRepositoryLayout;
import org.apache.maven.artifact.repository.ArtifactRepositoryPolicy;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.DefaultRepositorySystemSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Named("subway")
@Singleton
public class SubwayLifecycleParticipant extends AbstractMavenLifecycleParticipant {

    private static final Logger log = LoggerFactory.getLogger(SubwayLifecycleParticipant.class);

    private static final String CONFIG_DIR = ".config/subway";
    private static final String CONFIG_FILE = "config.properties";

    @Override
    public void afterSessionStart(MavenSession session) throws MavenExecutionException {
        Properties userConfig = loadUserConfig();
        String serverUrl = userConfig.getProperty("server");
        String token = userConfig.getProperty("token");

        if (serverUrl == null) {
            log.debug("Subway: no server configured in {}, skipping property injection", configPath());
            return;
        }

        String serverTarget = extractServerTarget(serverUrl);
        log.info("Subway: configuring for server {}", serverTarget);

        Properties userProps = session.getUserProperties();
        setIfAbsent(userProps, "njord.releaseUrl", "njord:");
        setIfAbsent(userProps, "njord.snapshotUrl", "njord:");
        setIfAbsent(userProps, "njord.autoPublish", "true");
        setIfAbsent(userProps, "njord.publisher", "subway");
        setIfAbsent(userProps, "njord.publisher.subway.serverTarget", serverTarget);
        setIfAbsent(userProps, "altDeploymentRepository", "subway::njord:");
        setIfAbsent(userProps, "altSnapshotDeploymentRepository", "subway::njord:");
        if (token != null) {
            setIfAbsent(userProps, "njord.publisher.subway.token", token);
        }

        if (session.getRepositorySession() instanceof DefaultRepositorySystemSession repoSession) {
            setRepoIfAbsent(repoSession, "njord.releaseUrl", "njord:");
            setRepoIfAbsent(repoSession, "njord.snapshotUrl", "njord:");
            setRepoIfAbsent(repoSession, "njord.autoPublish", "true");
            setRepoIfAbsent(repoSession, "njord.publisher", "subway");
            setRepoIfAbsent(repoSession, "njord.publisher.subway.serverTarget", serverTarget);
            setRepoIfAbsent(repoSession, "altDeploymentRepository", "subway::njord:");
            setRepoIfAbsent(repoSession, "altSnapshotDeploymentRepository", "subway::njord:");
            if (token != null) {
                setRepoIfAbsent(repoSession, "njord.publisher.subway.token", token);
            }
        }
    }

    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        Properties userConfig = loadUserConfig();
        String serverUrl = userConfig.getProperty("server");
        if (serverUrl == null) {
            return;
        }

        String repoBaseUrl = serverUrl.endsWith("/") ? serverUrl + "repo" : serverUrl + "/repo";

        for (MavenProject project : session.getProjects()) {
            if (!hasRepository(project, "subway-releases")) {
                ArtifactRepository releases = new MavenArtifactRepository(
                        "subway-releases",
                        repoBaseUrl + "/releases/",
                        new DefaultRepositoryLayout(),
                        new ArtifactRepositoryPolicy(false, ArtifactRepositoryPolicy.UPDATE_POLICY_DAILY, ArtifactRepositoryPolicy.CHECKSUM_POLICY_WARN),
                        new ArtifactRepositoryPolicy(true, ArtifactRepositoryPolicy.UPDATE_POLICY_DAILY, ArtifactRepositoryPolicy.CHECKSUM_POLICY_WARN));
                project.getRemoteArtifactRepositories().add(releases);
            }

            if (!hasRepository(project, "subway-snapshots")) {
                ArtifactRepository snapshots = new MavenArtifactRepository(
                        "subway-snapshots",
                        repoBaseUrl + "/snapshots/",
                        new DefaultRepositoryLayout(),
                        new ArtifactRepositoryPolicy(true, ArtifactRepositoryPolicy.UPDATE_POLICY_DAILY, ArtifactRepositoryPolicy.CHECKSUM_POLICY_WARN),
                        new ArtifactRepositoryPolicy(false, ArtifactRepositoryPolicy.UPDATE_POLICY_DAILY, ArtifactRepositoryPolicy.CHECKSUM_POLICY_WARN));
                project.getRemoteArtifactRepositories().add(snapshots);
            }
        }

        log.info("Subway: added release and snapshot repositories from {}", serverUrl);
    }

    private static boolean hasRepository(MavenProject project, String id) {
        for (ArtifactRepository repo : project.getRemoteArtifactRepositories()) {
            if (id.equals(repo.getId())) {
                return true;
            }
        }
        return false;
    }

    private static void setIfAbsent(Properties props, String key, String value) {
        if (props.getProperty(key) == null) {
            props.setProperty(key, value);
        }
    }

    private static void setRepoIfAbsent(DefaultRepositorySystemSession session, String key, String value) {
        if (session.getUserProperties().get(key) == null
                && session.getConfigProperties().get(key) == null) {
            session.setUserProperty(key, value);
            session.setConfigProperty(key, value);
        }
    }

    static String extractServerTarget(String serverUrl) {
        try {
            URI uri = URI.create(serverUrl);
            String host = uri.getHost();
            int port = uri.getPort();
            if (port > 0) {
                return host + ":" + port;
            }
            if ("https".equals(uri.getScheme())) {
                return host + ":443";
            }
            return host + ":80";
        } catch (Exception e) {
            return serverUrl.replaceAll("^https?://", "");
        }
    }

    private static Properties loadUserConfig() {
        Properties props = new Properties();
        Path path = configPath();
        if (Files.isRegularFile(path)) {
            try (var reader = Files.newBufferedReader(path)) {
                props.load(reader);
            } catch (IOException e) {
                log.debug("Subway: failed to read {}: {}", path, e.getMessage());
            }
        }
        return props;
    }

    private static Path configPath() {
        return Path.of(System.getProperty("user.home"), CONFIG_DIR, CONFIG_FILE);
    }
}
