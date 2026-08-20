package rest;

import java.time.LocalDateTime;

import io.quarkiverse.renarde.security.ControllerWithUser;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.Authenticated;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;

import jakarta.ws.rs.PathParam;

import model.DeviceCode;
import model.User;

import org.jboss.resteasy.reactive.RestForm;

import util.PATAuthService;

@Authenticated
@Path("/device")
public class DevicePageResource extends ControllerWithUser<User> {

    @Inject
    PATAuthService authService;

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance device(User user, String code, String error,
                String success);
    }

    @Path("/")
    public TemplateInstance device() {
        return Templates.device(getUser(), null, null, null);
    }

    @Path("/{userCode: [A-Za-z]{4}-[0-9]{4}}")
    public TemplateInstance deviceWithCode(@PathParam("userCode") String userCode) {
        return Templates.device(getUser(), userCode, null, null);
    }

    @GET
    @Path("/approve")
    public TemplateInstance approveGet() {
        return Templates.device(getUser(), null, null, null);
    }

    @POST
    @Transactional
    @Path("/approve")
    public TemplateInstance approve(@RestForm String userCode) {
        if (userCode == null || userCode.isBlank()) {
            return Templates.device(getUser(), null, "Please enter a code.", null);
        }

        String trimmed = userCode.trim().toUpperCase();
        DeviceCode dc = DeviceCode.findByUserCode(trimmed);

        if (dc == null) {
            return Templates.device(getUser(), trimmed, "Unknown code. Please check and try again.", null);
        }

        if (dc.expiresAt.isBefore(LocalDateTime.now())) {
            return Templates.device(getUser(), trimmed, "This code has expired. Please request a new one from the CLI.", null);
        }

        if (dc.approvedBy != null) {
            return Templates.device(getUser(), trimmed, "This code has already been used.", null);
        }

        dc.approvedBy = getUser();
        String rawToken = authService.createToken(getUser(), dc.tokenName);
        dc.generatedToken = rawToken;

        return Templates.device(getUser(), null, null,
                "Approved! Token '" + dc.tokenName + "' has been created. You can close this page and return to the CLI.");
    }
}
