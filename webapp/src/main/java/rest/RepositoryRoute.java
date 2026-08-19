package rest;

import java.nio.file.Files;
import java.nio.file.Path;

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
