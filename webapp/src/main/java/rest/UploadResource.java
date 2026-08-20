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
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import jakarta.transaction.Transactional;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import jakarta.inject.Inject;

import io.quarkus.narayana.jta.QuarkusTransaction;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import io.vertx.ext.web.RoutingContext;

import model.GpgKey;
import model.ModuleMetadata;
import model.StagingFile;
import model.StagingRepository;
import model.StagingRepository.StagingStatus;
import model.User;
import model.VerifiedEmail;
import util.MavenMetadataExtractor;
import util.PgpVerifier;
import util.PublishService;

import io.smallrye.common.annotation.Blocking;

import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestStreamElementType;

@Path("/api")
public class UploadResource {

    private static final Logger log = Logger.getLogger(UploadResource.class);

    @Inject
    RoutingContext routingContext;

    @Inject
    MavenMetadataExtractor metadataExtractor;

    @Inject
    PublishService publishService;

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

        if (repo != null && (repo.status == StagingStatus.PUBLISHED
                || repo.status == StagingStatus.FAILED)) {
            ModuleMetadata.delete("stagingRepository", repo);
            StagingFile.delete("stagingRepository", repo);
            repo.status = StagingStatus.OPEN;
            repo.createdAt = LocalDateTime.now();
            repo.deployedAt = null;
            repo.errorsJson = null;

            for (ManifestInfo entry : request.entries()) {
                StagingFile sf = new StagingFile();
                sf.stagingRepository = repo;
                sf.path = entry.path();
                sf.size = entry.size();
                sf.sha256 = entry.sha256();
                sf.persist();
            }

            log.infof("v2 negotiate: release '%s', %d entries, need all (re-deploy)",
                    releaseId, request.entries().size());
            return new NegotiateResponse(true, List.of(), 0);
        }

        if (repo == null) {
            User user = routingContext.get("authenticatedUser");

            List<GpgKey> userKeys = GpgKey.findByUser(user);
            if (userKeys.isEmpty()) {
                throw new jakarta.ws.rs.WebApplicationException(
                        jakarta.ws.rs.core.Response.status(jakarta.ws.rs.core.Response.Status.BAD_REQUEST)
                                .entity("No GPG keys registered. Upload your public key at Account > Security before publishing.")
                                .build());
            }

            Set<String> verifiedEmails = VerifiedEmail.findVerifiedByUser(user).stream()
                    .map(ve -> ve.email.toLowerCase())
                    .collect(Collectors.toSet());
            boolean hasVerifiedKey = userKeys.stream().anyMatch(k -> {
                try {
                    PgpVerifier.ParsedKey parsed = PgpVerifier.parsePublicKey(k.publicKeyArmored);
                    return parsed.userIds().stream()
                            .map(PgpVerifier::extractEmail)
                            .filter(Objects::nonNull)
                            .anyMatch(email -> verifiedEmails.contains(email.toLowerCase()));
                } catch (Exception e) {
                    return false;
                }
            });
            if (!hasVerifiedKey) {
                throw new jakarta.ws.rs.WebApplicationException(
                        jakarta.ws.rs.core.Response.status(jakarta.ws.rs.core.Response.Status.BAD_REQUEST)
                                .entity("No GPG keys with verified emails. Verify at least one email on your GPG key at Account > Security.")
                                .build());
            }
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
    @Blocking
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.SERVER_SENT_EVENTS)
    @RestStreamElementType(MediaType.TEXT_PLAIN)
    public Multi<String> v2Commit(CommitRequest request) {
        return Multi.createFrom().<String>emitter(emitter -> {
            try {
                String releaseId = request.releaseId();

                long publishRepoId = QuarkusTransaction.requiringNew().call(() -> {
                    StagingRepository repo = StagingRepository.findByReleaseId(releaseId);
                    if (repo == null) {
                        emitter.emit(completeEvent(false,
                                "No staging repository for release " + releaseId,
                                List.of(), List.of()));
                        return -1L;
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
                        emitter.emit(completeEvent(false,
                                "Missing " + missing.size() + " artifacts",
                                missing, List.of()));
                        return -1L;
                    }

                    MavenMetadataExtractor.ValidationProgress progress =
                            new MavenMetadataExtractor.ValidationProgress() {
                                @Override
                                public void onPomParsed(int current, int total, String name) {
                                    emitter.emit(progressEvent("parse", current, total, name));
                                }

                                @Override
                                public void onDependencyChecked(int current, int total, String name) {
                                    emitter.emit(progressEvent("dependency", current, total, name));
                                }

                                @Override
                                public void onSignatureChecked(int current, int total, String name) {
                                    emitter.emit(progressEvent("signature", current, total, name));
                                }
                            };

                    MavenMetadataExtractor.ValidationResult validation =
                            metadataExtractor.extractAndValidate(repo, progress);

                    repo.deployedAt = LocalDateTime.now();
                    double seconds = Duration.between(
                            repo.createdAt.atZone(ZoneId.systemDefault()).toInstant(),
                            repo.deployedAt.atZone(ZoneId.systemDefault()).toInstant()).toMillis() / 1000.0;

                    if (validation.success()) {
                        repo.status = StagingStatus.VALIDATED;
                        String msg = String.format("v2 upload: %d files, %s in %.1fs",
                                files.size(), humanReadableSize(totalBytes), seconds);
                        log.info(msg);
                        emitter.emit(completeEvent(true, msg, List.of(), List.of()));
                        return repo.id;
                    } else {
                        repo.status = StagingStatus.FAILED;
                        repo.errorsJson = MavenMetadataExtractor.toErrorsJson(validation.errors());
                        String msg = String.format("Validation failed with %d error(s)",
                                validation.errors().size());
                        log.warnf("v2 commit failed for %s: %s", releaseId, msg);
                        emitter.emit(completeEvent(false, msg, List.of(), validation.errors()));
                        return -1L;
                    }
                });
                if (publishRepoId > 0) {
                    publishService.enqueue(publishRepoId);
                }
            } catch (Exception e) {
                emitter.emit(completeEvent(false, "Internal error: " + e.getMessage(),
                        List.of(), List.of()));
            }
            emitter.complete();
        }).runSubscriptionOn(Infrastructure.getDefaultWorkerPool());
    }

    private static String progressEvent(String type, int current, int total, String name) {
        return "{\"type\":\"" + type + "\",\"current\":" + current
                + ",\"total\":" + total + ",\"name\":\"" + escapeJson(name) + "\"}";
    }

    private static String completeEvent(boolean success, String message,
            List<String> missing, List<String> errors) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"type\":\"complete\",\"success\":").append(success);
        sb.append(",\"message\":\"").append(escapeJson(message)).append("\"");
        sb.append(",\"missing\":").append(toJsonArray(missing));
        sb.append(",\"errors\":").append(toJsonArray(errors));
        sb.append("}");
        return sb.toString();
    }

    private static String toJsonArray(List<String> items) {
        if (items.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append("\"").append(escapeJson(items.get(i))).append("\"");
        }
        sb.append("]");
        return sb.toString();
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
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
