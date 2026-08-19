package util;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;

import io.vertx.ext.web.RoutingContext;

import model.PersonalAccessToken;

@Provider
@Priority(Priorities.AUTHENTICATION)
public class PATAuthFilter implements ContainerRequestFilter {

    @Inject
    PATAuthService authService;

    @Inject
    RoutingContext routingContext;

    @Override
    public void filter(ContainerRequestContext ctx) {
        String path = ctx.getUriInfo().getPath();
        if (!path.startsWith("/api/") && !path.startsWith("api/")) {
            return;
        }
        if (path.startsWith("/api/device/") || path.startsWith("api/device/")) {
            return;
        }

        String auth = ctx.getHeaderString("Authorization");
        if (auth == null || !auth.startsWith("Bearer ")) {
            ctx.abortWith(Response.status(Response.Status.UNAUTHORIZED)
                    .type(MediaType.APPLICATION_JSON)
                    .entity("{\"error\":\"Missing or invalid Authorization header\"}")
                    .build());
            return;
        }

        String rawToken = auth.substring("Bearer ".length());
        PersonalAccessToken pat = authService.validateToken(rawToken);
        if (pat == null) {
            ctx.abortWith(Response.status(Response.Status.UNAUTHORIZED)
                    .type(MediaType.APPLICATION_JSON)
                    .entity("{\"error\":\"Invalid token\"}")
                    .build());
            return;
        }

        String ip = routingContext.request().remoteAddress().host();
        authService.recordAccess(pat, ip);

        routingContext.put("authenticatedUser", pat.user);
        routingContext.put("originIp", ip);
    }
}
