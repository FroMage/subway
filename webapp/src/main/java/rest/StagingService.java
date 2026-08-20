package rest;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;

import model.StagingFile;
import model.StagingRepository;
import model.User;

import org.hibernate.engine.jdbc.proxy.BlobProxy;

@ApplicationScoped
public class StagingService {

    public record FileEntry(String path, long size, String sha256, byte[] content) {
    }

    @Transactional
    public void persistFiles(String releaseId, List<FileEntry> files, User user) {
        StagingRepository repo = StagingRepository.findByReleaseIdAndUser(releaseId, user);
        if (repo == null) {
            return;
        }
        List<StagingFile> existing = StagingFile.findByRepository(repo);
        for (FileEntry entry : files) {
            for (StagingFile sf : existing) {
                if (sf.path.equals(entry.path())) {
                    sf.content = BlobProxy.generateProxy(entry.content());
                    sf.receivedAt = LocalDateTime.now();
                    break;
                }
            }
        }
    }
}
