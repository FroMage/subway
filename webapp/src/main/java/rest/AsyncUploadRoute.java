package rest;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import io.vertx.core.buffer.Buffer;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ManagedContext;

import model.PersonalAccessToken;
import model.StagingFile;
import model.StagingRepository;
import model.User;
import util.PATAuthService;

import org.jboss.logging.Logger;

@ApplicationScoped
public class AsyncUploadRoute {

    private static final Logger log = Logger.getLogger(AsyncUploadRoute.class);

    @Inject
    PATAuthService authService;

    @Inject
    StagingService stagingService;

    void registerRoutes(@Observes Router router) {
        router.post("/api/v2/upload-async")
                .order(0)
                .blockingHandler(this::authenticateRequest);
        router.post("/api/v2/upload-async")
                .order(1)
                .handler(this::handleUploadStream);
    }

    private void authenticateRequest(RoutingContext rc) {
        String auth = rc.request().getHeader("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            rc.response().setStatusCode(401)
                    .putHeader("Content-Type", "application/json")
                    .end("{\"error\":\"Missing or invalid Authorization header\"}");
            return;
        }

        String rawToken = auth.substring("Bearer ".length());

        ManagedContext requestContext = Arc.container().requestContext();
        requestContext.activate();
        try {
            PersonalAccessToken pat = authService.validateToken(rawToken);
            if (pat == null) {
                rc.response().setStatusCode(401)
                        .putHeader("Content-Type", "application/json")
                        .end("{\"error\":\"Invalid token\"}");
                return;
            }

            String ip = rc.request().remoteAddress().host();
            authService.recordAccess(pat, ip);

            rc.put("authenticatedUser", pat.user);
            rc.put("originIp", ip);

            String releaseId = rc.queryParams().get("releaseId");
            if (releaseId != null) {
                StagingRepository repo = StagingRepository.findByReleaseIdAndUser(
                        releaseId, pat.user);
                if (repo != null) {
                    Map<String, UploadResource.ManifestInfo> manifest = new HashMap<>();
                    for (StagingFile f : StagingFile.findByRepository(repo)) {
                        manifest.put(f.path, new UploadResource.ManifestInfo(f.path, f.size, f.sha256));
                    }
                    rc.put("manifest", manifest);
                }
            }
        } finally {
            requestContext.terminate();
        }
        rc.next();
    }

    private void handleUploadStream(RoutingContext rc) {
        String releaseId = rc.queryParams().get("releaseId");
        if (releaseId == null) {
            rc.response().setStatusCode(400)
                    .putHeader("Content-Type", "application/json")
                    .end("{\"received\":0,\"failed\":0}");
            return;
        }

        @SuppressWarnings("unchecked")
        Map<String, UploadResource.ManifestInfo> manifest = rc.get("manifest");
        if (manifest == null) {
            rc.response().setStatusCode(400)
                    .putHeader("Content-Type", "application/json")
                    .end("{\"received\":0,\"failed\":0}");
            return;
        }

        User user = rc.get("authenticatedUser");

        String failAfterStr = rc.queryParams().get("failAfter");
        Integer failAfter = failAfterStr != null ? Integer.parseInt(failAfterStr) : null;
        String failMode = rc.queryParams().get("failMode");

        var parser = new Object() {
            Buffer buf = Buffer.buffer();
            int pos = 0;
            int received = 0;
            int failed = 0;
            boolean aborted = false;
            List<StagingService.FileEntry> files = new ArrayList<>();
        };

        rc.request().handler(chunk -> {
            if (parser.aborted) return;
            parser.buf.appendBuffer(chunk);

            while (true) {
                int remaining = parser.buf.length() - parser.pos;
                if (remaining < 2) break;

                int pathLen = parser.buf.getUnsignedShort(parser.pos);
                if (remaining < 2 + pathLen + 4) break;

                int contentLen = parser.buf.getInt(parser.pos + 2 + pathLen);
                int frameSize = 2 + pathLen + 4 + contentLen;
                if (remaining < frameSize) break;

                String path = parser.buf.getString(parser.pos + 2, parser.pos + 2 + pathLen);
                byte[] content = parser.buf.getBytes(parser.pos + 2 + pathLen + 4,
                        parser.pos + frameSize);
                parser.pos += frameSize;

                UploadResource.ManifestInfo expected = manifest.get(path);
                if (expected == null) {
                    parser.failed++;
                    continue;
                }
                String actualSha256 = sha256(content);
                if (!actualSha256.equals(expected.sha256())) {
                    log.warnf("v2 upload-async: checksum mismatch for '%s'", path);
                    parser.failed++;
                    continue;
                }
                parser.files.add(new StagingService.FileEntry(path, content.length, actualSha256, content));
                parser.received++;

                if (failAfter != null && parser.received >= failAfter) {
                    parser.aborted = true;
                    rc.vertx().<Void>executeBlocking(() -> {
                        stagingService.persistFiles(releaseId, parser.files, user);
                        return null;
                    }).onComplete(ar -> {
                        if ("drop".equals(failMode)) {
                            rc.request().connection().close();
                        } else {
                            rc.response().setStatusCode(500)
                                    .putHeader("Content-Type", "application/json")
                                    .end(String.format("{\"received\":%d,\"failed\":%d}",
                                            parser.received, parser.failed));
                        }
                    });
                    return;
                }
            }

            if (parser.pos > 1024 * 1024) {
                parser.buf = parser.buf.getBuffer(parser.pos, parser.buf.length());
                parser.pos = 0;
            }
        });

        rc.request().endHandler(v -> {
            if (parser.aborted) return;
            log.infof("v2 upload-async: release '%s', %d received, %d failed",
                    releaseId, parser.received, parser.failed);
            if (parser.files.isEmpty()) {
                rc.response()
                        .putHeader("Content-Type", "application/json")
                        .end(String.format("{\"received\":%d,\"failed\":%d}",
                                parser.received, parser.failed));
                return;
            }
            final int received = parser.received;
            final int failed = parser.failed;
            rc.vertx().<Void>executeBlocking(() -> {
                stagingService.persistFiles(releaseId, parser.files, user);
                return null;
            }).onComplete(ar -> {
                rc.response()
                        .putHeader("Content-Type", "application/json")
                        .end(String.format("{\"received\":%d,\"failed\":%d}",
                                received, failed));
            });
        });
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
