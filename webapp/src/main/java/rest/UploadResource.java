package rest;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import jakarta.transaction.Transactional;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import jakarta.inject.Inject;

import io.vertx.ext.web.RoutingContext;

import model.StagingFile;
import model.StagingRepository;
import model.StagingRepository.StagingStatus;
import model.User;
import util.MavenMetadataExtractor;

import org.jboss.logging.Logger;

@Path("/api")
public class UploadResource {

    private static final Logger log = Logger.getLogger(UploadResource.class);

    @Inject
    RoutingContext routingContext;

    @Inject
    MavenMetadataExtractor metadataExtractor;

    // --- v2: streaming protocol (negotiate → upload-async → commit) ---

    public record NegotiateRequest(String releaseId, List<ManifestInfo> entries) {
    }

    public record NegotiateResponse(boolean needAll, List<String> needed, int alreadyHave) {
    }

    public record CommitRequest(String releaseId) {
    }

    public record CommitResponse(boolean success, String message, List<String> missing,
            List<String> errors) {
    }

    @POST
    @Path("/v2/negotiate")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Transactional
    public NegotiateResponse v2Negotiate(NegotiateRequest request) {
        String releaseId = request.releaseId();

        StagingRepository repo = StagingRepository.findByReleaseId(releaseId);
        if (repo == null) {
            User user = routingContext.get("authenticatedUser");
            String ip = routingContext.get("originIp");

            repo = new StagingRepository();
            repo.user = user;
            repo.releaseId = releaseId;
            repo.createdAt = LocalDateTime.now();
            repo.originIp = ip;
            repo.status = StagingStatus.OPEN;
            repo.persist();

            for (ManifestInfo entry : request.entries()) {
                StagingFile sf = new StagingFile();
                sf.stagingRepository = repo;
                sf.path = entry.path();
                sf.size = entry.size();
                sf.sha256 = entry.sha256();
                sf.persist();
            }

            log.infof("v2 negotiate: release '%s', %d entries, need all (first upload)",
                    releaseId, request.entries().size());
            return new NegotiateResponse(true, List.of(), 0);
        }

        List<StagingFile> files = StagingFile.findByRepository(repo);
        int alreadyHave = 0;
        List<String> needed = new ArrayList<>();
        for (StagingFile sf : files) {
            if (sf.receivedAt != null) {
                alreadyHave++;
            } else {
                needed.add(sf.path);
            }
        }

        log.infof("v2 negotiate: release '%s', %d entries, %d needed, %d already have",
                releaseId, files.size(), needed.size(), alreadyHave);

        return new NegotiateResponse(false, needed, alreadyHave);
    }

    @POST
    @Path("/v2/commit")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Transactional
    public CommitResponse v2Commit(CommitRequest request) {
        String releaseId = request.releaseId();
        StagingRepository repo = StagingRepository.findByReleaseId(releaseId);

        if (repo == null) {
            return new CommitResponse(false, "No staging repository for release " + releaseId, List.of(), List.of());
        }

        List<StagingFile> files = StagingFile.findByRepository(repo);
        List<String> missing = new ArrayList<>();
        long totalBytes = 0;
        for (StagingFile sf : files) {
            if (sf.receivedAt == null) {
                missing.add(sf.path);
            } else {
                totalBytes += sf.size;
            }
        }

        if (!missing.isEmpty()) {
            return new CommitResponse(false, "Missing " + missing.size() + " artifacts",
                    missing, List.of());
        }

        MavenMetadataExtractor.ValidationResult validation = metadataExtractor.extractAndValidate(repo);

        repo.deployedAt = LocalDateTime.now();
        double seconds = Duration.between(
                repo.createdAt.atZone(ZoneId.systemDefault()).toInstant(),
                repo.deployedAt.atZone(ZoneId.systemDefault()).toInstant()).toMillis() / 1000.0;

        if (validation.success()) {
            repo.status = StagingStatus.DEPLOYED;
            String msg = String.format("v2 upload: %d files, %s in %.1fs",
                    files.size(), humanReadableSize(totalBytes), seconds);
            log.info(msg);
            return new CommitResponse(true, msg, List.of(), List.of());
        } else {
            repo.status = StagingStatus.FAILED;
            repo.errorsJson = MavenMetadataExtractor.toErrorsJson(validation.errors());
            String msg = String.format("Validation failed with %d error(s)",
                    validation.errors().size());
            log.warnf("v2 commit failed for %s: %s", releaseId, msg);
            return new CommitResponse(false, msg, List.of(), validation.errors());
        }
    }

    // --- shared ---

    public record ManifestInfo(String path, long size, String sha256) {
    }

    static String humanReadableSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        } else if (bytes < 1024 * 1024) {
            return String.format("%.1f KB", bytes / 1024.0);
        } else if (bytes < 1024L * 1024 * 1024) {
            return String.format("%.1f MB", bytes / (1024.0 * 1024));
        } else {
            return String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024));
        }
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
