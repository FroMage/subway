package util;

import java.net.URI;
import java.time.LocalDateTime;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import io.quarkiverse.renarde.oidc.RenardeOidcHandler;
import io.quarkiverse.renarde.oidc.RenardeOidcSecurity;
import io.quarkiverse.renarde.router.Router;
import io.quarkiverse.renarde.security.RenardeSecurity;
import model.User;
import model.VerifiedEmail;

@ApplicationScoped
public class OidcHandler implements RenardeOidcHandler {

    @Inject
    RenardeOidcSecurity oidcSecurity;

    @Inject
    RenardeSecurity security;

    @Transactional
    @Override
    public void oidcSuccess(String tenantId, String authId) {
        User user = User.findByOidc(tenantId, authId);
        if (user == null) {
            user = new User();
            user.tenantId = tenantId;
            user.authId = authId;
            user.email = oidcSecurity.getOidcEmail();
            String firstName = oidcSecurity.getOidcFirstName();
            String lastName = oidcSecurity.getOidcLastName();
            user.name = ((firstName != null ? firstName : "")
                    + (lastName != null ? " " + lastName : "")).trim();
            user.createdAt = LocalDateTime.now();
            user.lastLoginAt = LocalDateTime.now();
            user.persist();

            VerifiedEmail ve = new VerifiedEmail();
            ve.user = user;
            ve.email = user.email;
            ve.verified = true;
            ve.verifiedAt = LocalDateTime.now();
            ve.createdAt = LocalDateTime.now();
            ve.persist();
        } else {
            user.lastLoginAt = LocalDateTime.now();
        }
        URI defaultTarget = Router.getAbsoluteURI(rest.ProtectedResource::protectedPage);
        security.redirectAfterLogin(defaultTarget);
    }

    @Transactional
    @Override
    public void loginWithOidcSession(String tenantId, String authId) {
        User user = User.findByOidc(tenantId, authId);
        if (user != null) {
            user.lastLoginAt = LocalDateTime.now();
        }
        URI defaultTarget = Router.getAbsoluteURI(rest.ProtectedResource::protectedPage);
        security.redirectAfterLogin(defaultTarget);
    }
}
