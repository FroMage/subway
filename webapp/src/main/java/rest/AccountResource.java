package rest;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import io.quarkiverse.renarde.security.ControllerWithUser;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.Authenticated;

import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;

import model.PATAccessLog;
import model.PersonalAccessToken;
import model.User;

import org.jboss.resteasy.reactive.RestForm;

import util.PATAuthService;

@Authenticated
@Path("/account")
public class AccountResource extends ControllerWithUser<User> {

    public record PatView(long id, String name, LocalDateTime createdAt, LocalDateTime lastUsedAt, String lastUsedIp) {
    }

    @Inject
    PATAuthService authService;

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance security(User user, List<PatView> tokens, String newToken);
    }

    @Path("/security")
    public TemplateInstance security() {
        return Templates.security(getUser(), buildPatViews(), null);
    }

    @POST
    @Path("/security/create-token")
    public void createToken(@RestForm String tokenName) {
        String rawToken = authService.createToken(getUser(), tokenName);
        flash("newToken", rawToken);
        security();
    }

    @POST
    @Path("/security/delete-token")
    public void deleteToken(@RestForm long tokenId) {
        PersonalAccessToken pat = PersonalAccessToken.findById(tokenId);
        if (pat != null && pat.user.id.equals(getUser().id)) {
            authService.deleteToken(pat);
        }
        security();
    }

    private List<PatView> buildPatViews() {
        List<PersonalAccessToken> pats = PersonalAccessToken.findByUser(getUser());
        List<PatView> views = new ArrayList<>();
        for (PersonalAccessToken pat : pats) {
            PATAccessLog latest = PATAccessLog.findLatestByPat(pat);
            views.add(new PatView(
                    pat.id,
                    pat.name,
                    pat.createdAt,
                    latest != null ? latest.accessTime : null,
                    latest != null ? latest.ipAddress : null));
        }
        return views;
    }
}
