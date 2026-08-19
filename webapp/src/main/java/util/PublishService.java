package util;

import java.sql.Blob;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.ConsumeEvent;

import jakarta.enterprise.event.Observes;

import model.ModuleMetadata;
import model.StagingFile;
import model.StagingRepository;
import model.StagingRepository.StagingStatus;

import org.jboss.logging.Logger;

import io.vertx.mutiny.core.Vertx;

@ApplicationScoped
public class PublishService {

    private static final Logger log = Logger.getLogger(PublishService.class);
    static final String PUBLISH_ADDRESS = "subway.publish";

    @Inject
    RepositoryStorage storage;

    @Inject
    Vertx vertx;

    void onStartup(@Observes StartupEvent ev) {
        recoverPending();
    }

    public void enqueue(long repoId) {
        vertx.eventBus().send(PUBLISH_ADDRESS, repoId);
    }

    @ConsumeEvent(value = PUBLISH_ADDRESS, blocking = true)
    void processPublish(long repoId) {
        try {
            String releaseId = QuarkusTransaction.requiringNew().call(() -> {
                StagingRepository repo = StagingRepository.findById(repoId);
                if (repo == null) {
                    log.warnf("Publish: repository %d not found", repoId);
                    return null;
                }
                if (repo.status != StagingStatus.VALIDATED && repo.status != StagingStatus.PUBLISHING) {
                    log.warnf("Publish: repository %d has unexpected status %s", repoId, repo.status);
                    return null;
                }
                repo.status = StagingStatus.PUBLISHING;
                return repo.releaseId;
            });

            if (releaseId == null) {
                return;
            }

            List<String> conflicts = QuarkusTransaction.requiringNew().call(() -> {
                StagingRepository repo = StagingRepository.findById(repoId);
                List<ModuleMetadata> modules = ModuleMetadata.findByRepository(repo);
                List<String> dupes = new ArrayList<>();
                for (ModuleMetadata m : modules) {
                    if (m.version != null && m.version.endsWith("-SNAPSHOT")) {
                        continue;
                    }
                    ModuleMetadata existing = ModuleMetadata.findPublishedByGav(
                            m.groupId, m.artifactId, m.version);
                    if (existing != null) {
                        dupes.add(m.groupId + ":" + m.artifactId + ":" + m.version);
                    }
                }
                return dupes;
            });

            if (!conflicts.isEmpty()) {
                String msg = "Already published: " + String.join(", ", conflicts);
                log.warnf("Publish rejected for %s: %s", releaseId, msg);
                QuarkusTransaction.requiringNew().run(() -> {
                    StagingRepository repo = StagingRepository.findById(repoId);
                    repo.status = StagingStatus.FAILED;
                    repo.errorsJson = "[\"" + msg.replace("\"", "'") + "\"]";
                });
                return;
            }

            List<RepositoryStorage.FileEntry> entries = QuarkusTransaction.requiringNew().call(() -> {
                StagingRepository repo = StagingRepository.findById(repoId);
                List<StagingFile> files = StagingFile.findByRepository(repo);
                List<RepositoryStorage.FileEntry> result = new ArrayList<>();
                for (StagingFile sf : files) {
                    if (sf.receivedAt == null || sf.content == null) {
                        continue;
                    }
                    byte[] content = readBlob(sf.content);
                    if (content != null) {
                        result.add(new RepositoryStorage.FileEntry(sf.path, content));
                    }
                }
                return result;
            });

            storage.publish(releaseId, entries);

            QuarkusTransaction.requiringNew().run(() -> {
                StagingRepository repo = StagingRepository.findById(repoId);
                repo.status = StagingStatus.PUBLISHED;
                repo.deployedAt = LocalDateTime.now();

                List<StagingFile> files = StagingFile.findByRepository(repo);
                for (StagingFile sf : files) {
                    sf.content = null;
                }
            });

            log.infof("Publish complete: %s", releaseId);
        } catch (Exception e) {
            log.errorf(e, "Publish failed for repository %d", repoId);
            QuarkusTransaction.requiringNew().run(() -> {
                StagingRepository repo = StagingRepository.findById(repoId);
                if (repo != null) {
                    repo.status = StagingStatus.FAILED;
                    repo.errorsJson = "[\"Publish failed: " + e.getMessage().replace("\"", "'") + "\"]";
                }
            });
        }
    }

    private void recoverPending() {
        QuarkusTransaction.requiringNew().run(() -> {
            List<StagingRepository> pending = StagingRepository.findByStatus(StagingStatus.VALIDATED);
            List<StagingRepository> inProgress = StagingRepository.findByStatus(StagingStatus.PUBLISHING);
            for (StagingRepository repo : pending) {
                log.infof("Recovering validated repository: %s", repo.releaseId);
                enqueue(repo.id);
            }
            for (StagingRepository repo : inProgress) {
                log.infof("Recovering in-progress repository: %s", repo.releaseId);
                enqueue(repo.id);
            }
        });
    }

    private static byte[] readBlob(Blob blob) {
        try {
            return blob.getBytes(1, (int) blob.length());
        } catch (SQLException e) {
            log.warn("Failed to read blob", e);
            return null;
        }
    }
}
