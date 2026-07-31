package rest;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import jakarta.inject.Inject;

import org.jboss.logging.Logger;

@Path("/api")
public class UploadResource {

    private static final Logger log = Logger.getLogger(UploadResource.class);

    @Inject
    UploadState state;

    // --- v2: streaming protocol (negotiate → upload-async → commit) ---

    public record NegotiateRequest(String releaseId, List<ManifestInfo> entries) {
    }

    public record NegotiateResponse(boolean needAll, List<String> needed, int alreadyHave) {
    }

    public record CommitRequest(String releaseId) {
    }

    public record CommitResponse(boolean success, String message, List<String> missing) {
    }

    @POST
    @Path("/v2/negotiate")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public NegotiateResponse v2Negotiate(NegotiateRequest request) {
        String releaseId = request.releaseId();

        Map<String, ManifestInfo> indexed = new ConcurrentHashMap<>();
        for (ManifestInfo entry : request.entries()) {
            indexed.put(entry.path(), entry);
        }
        state.putManifest(releaseId, indexed);
        state.recordStartTime(releaseId);

        Set<String> alreadyReceived = state.getReceived(releaseId);

        if (alreadyReceived.isEmpty()) {
            log.infof("v2 negotiate: release '%s', %d entries, need all (first upload)",
                    releaseId, request.entries().size());
            return new NegotiateResponse(true, List.of(), 0);
        }

        List<String> needed = new ArrayList<>();
        for (ManifestInfo entry : request.entries()) {
            if (!alreadyReceived.contains(entry.path())) {
                needed.add(entry.path());
            }
        }

        log.infof("v2 negotiate: release '%s', %d entries, %d needed, %d already have",
                releaseId, request.entries().size(), needed.size(), alreadyReceived.size());

        return new NegotiateResponse(false, needed, alreadyReceived.size());
    }

    @POST
    @Path("/v2/commit")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public CommitResponse v2Commit(CommitRequest request) {
        String releaseId = request.releaseId();
        Map<String, ManifestInfo> manifest = state.getManifest(releaseId);

        if (manifest == null) {
            return new CommitResponse(false, "No manifest for release " + releaseId, List.of());
        }

        Set<String> receivedPaths = state.getReceived(releaseId);
        List<String> missing = new ArrayList<>();
        for (String path : manifest.keySet()) {
            if (!receivedPaths.contains(path)) {
                missing.add(path);
            }
        }

        if (missing.isEmpty()) {
            long bytes = state.totalBytes(releaseId);
            double seconds = Duration.between(
                    state.getStartTime(releaseId), Instant.now()).toMillis() / 1000.0;
            String msg = String.format("v2 upload: %d files, %s in %.1fs",
                    manifest.size(), humanReadableSize(bytes), seconds);
            log.info(msg);
            return new CommitResponse(true, msg, List.of());
        } else {
            return new CommitResponse(false, "Missing " + missing.size() + " artifacts", missing);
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
