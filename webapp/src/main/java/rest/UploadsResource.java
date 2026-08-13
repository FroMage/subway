package rest;

import java.time.LocalDateTime;
import java.util.List;

import io.quarkiverse.renarde.security.ControllerWithUser;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.Authenticated;

import jakarta.ws.rs.Path;

import model.StagingFile;
import model.StagingRepository;
import model.User;

import org.jboss.resteasy.reactive.RestPath;

@Authenticated
@Path("/uploads")
public class UploadsResource extends ControllerWithUser<User> {

    public record UploadSummary(long id, String releaseId, LocalDateTime createdAt,
            LocalDateTime deployedAt, String originIp, String status,
            int fileCount, long totalSize) {
    }

    public record FileDetail(String path, long size, String sha256, LocalDateTime receivedAt) {
    }

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance list(User user, List<UploadSummary> uploads);

        public static native TemplateInstance detail(User user, UploadSummary upload, List<FileDetail> files);
    }

    public TemplateInstance list() {
        List<StagingRepository> repos = StagingRepository.findByUserOrderByCreatedAtDesc(getUser());
        List<UploadSummary> summaries = repos.stream().map(r -> {
            List<StagingFile> files = StagingFile.findByRepository(r);
            long totalSize = files.stream().filter(f -> f.receivedAt != null).mapToLong(f -> f.size).sum();
            int fileCount = (int) files.stream().filter(f -> f.receivedAt != null).count();
            return new UploadSummary(r.id, r.releaseId, r.createdAt, r.deployedAt,
                    r.originIp, r.status.name(), fileCount, totalSize);
        }).toList();
        return Templates.list(getUser(), summaries);
    }

    @Path("/{id}")
    public TemplateInstance detail(@RestPath long id) {
        StagingRepository repo = StagingRepository.findById(id);
        if (repo == null || !repo.user.id.equals(getUser().id)) {
            list();
        }
        List<StagingFile> files = StagingFile.findByRepository(repo);
        List<FileDetail> fileDetails = files.stream()
                .filter(f -> f.receivedAt != null)
                .map(f -> new FileDetail(f.path, f.size, f.sha256, f.receivedAt))
                .toList();
        long totalSize = fileDetails.stream().mapToLong(FileDetail::size).sum();
        UploadSummary summary = new UploadSummary(repo.id, repo.releaseId, repo.createdAt,
                repo.deployedAt, repo.originIp, repo.status.name(), fileDetails.size(), totalSize);
        return Templates.detail(getUser(), summary, fileDetails);
    }
}
