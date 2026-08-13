package rest;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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

    public record DirectoryEntry(String name, String fullPath, boolean directory,
            Long size, String sha256, LocalDateTime receivedAt) {
    }

    public record BreadcrumbEntry(String name, String path) {
    }

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance list(User user, List<UploadSummary> uploads);

        public static native TemplateInstance detail(User user, UploadSummary upload,
                List<DirectoryEntry> entries, List<BreadcrumbEntry> breadcrumbs);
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
        return browseInternal(id, "");
    }

    @Path("/{id}/{path:.+}")
    public TemplateInstance browse(@RestPath long id, @RestPath String path) {
        return browseInternal(id, path);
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
                    entries.add(new DirectoryEntry(dirName, fullDirPath, true, null, null, null));
                }
            } else {
                entries.add(new DirectoryEntry(relativePath, null, false, file.size, file.sha256, file.receivedAt));
            }
        }

        // Directories first, then files, alphabetically within each group
        entries.sort(Comparator.comparing((DirectoryEntry e) -> !e.directory())
                .thenComparing(DirectoryEntry::name));

        List<BreadcrumbEntry> breadcrumbs = new ArrayList<>();
        if (!prefix.isEmpty()) {
            String cleanPrefix = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
            String[] parts = cleanPrefix.split("/");
            StringBuilder pathBuilder = new StringBuilder();
            for (String part : parts) {
                if (!pathBuilder.isEmpty()) {
                    pathBuilder.append("/");
                }
                pathBuilder.append(part);
                breadcrumbs.add(new BreadcrumbEntry(part, pathBuilder.toString()));
            }
        }

        long totalSize = receivedFiles.stream().mapToLong(f -> f.size).sum();
        UploadSummary summary = new UploadSummary(repo.id, repo.releaseId, repo.createdAt,
                repo.deployedAt, repo.originIp, repo.status.name(), receivedFiles.size(), totalSize);

        return Templates.detail(getUser(), summary, entries, breadcrumbs);
    }
}
