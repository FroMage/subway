package rest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import org.jboss.logging.Logger;

import util.RepositoryStorage;

@ApplicationScoped
public class RepositoryRoute {

    private static final Logger log = Logger.getLogger(RepositoryRoute.class);

    @Inject
    RepositoryStorage storage;

    void registerRoutes(@Observes Router router) {
        router.get("/repo/releases/*").handler(rc -> serveFile(rc, false));
        router.get("/repo/snapshots/*").handler(rc -> serveFile(rc, true));
        router.head("/repo/releases/*").handler(rc -> serveFile(rc, false));
        router.head("/repo/snapshots/*").handler(rc -> serveFile(rc, true));
    }

    private void serveFile(RoutingContext rc, boolean snapshot) {
        String prefix = snapshot ? "/repo/snapshots/" : "/repo/releases/";
        String requestPath = rc.request().path();
        if (!requestPath.startsWith(prefix)) {
            rc.response().setStatusCode(404).end();
            return;
        }
        String relativePath = requestPath.substring(prefix.length());
        if (relativePath.isEmpty() || relativePath.contains("..")) {
            rc.response().setStatusCode(400).end();
            return;
        }

        Path file = storage.getRepoRoot(snapshot).resolve(relativePath);
        if (!Files.isRegularFile(file)) {
            rc.response().setStatusCode(404).end();
            return;
        }

        String contentType = guessContentType(relativePath);
        rc.response().putHeader("Content-Type", contentType);

        if (snapshot) {
            rc.response().putHeader("Cache-Control", "no-cache, must-revalidate");
        } else {
            rc.response().putHeader("Cache-Control", "public, max-age=31536000, immutable");
        }

        try {
            FileTime lastModified = Files.getLastModifiedTime(file);
            long epochSeconds = lastModified.toMillis() / 1000;
            rc.response().putHeader("ETag", "\"" + Long.toHexString(epochSeconds) + "-"
                    + Long.toHexString(Files.size(file)) + "\"");
            rc.response().putHeader("Last-Modified",
                    java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(
                            java.time.ZonedDateTime.ofInstant(lastModified.toInstant(),
                                    java.time.ZoneOffset.UTC)));
        } catch (IOException ignored) {
        }

        rc.response().sendFile(file.toString());
    }

    private static String guessContentType(String path) {
        if (path.endsWith(".pom") || path.endsWith(".xml")) {
            return "application/xml";
        } else if (path.endsWith(".jar")) {
            return "application/java-archive";
        } else if (path.endsWith(".asc")) {
            return "text/plain";
        } else if (path.endsWith(".sha1") || path.endsWith(".md5")
                || path.endsWith(".sha256") || path.endsWith(".sha512")) {
            return "text/plain";
        }
        return "application/octet-stream";
    }
}
