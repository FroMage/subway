package rest;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import io.quarkiverse.renarde.security.ControllerWithUser;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.Authenticated;

import jakarta.inject.Inject;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;

import model.GpgKey;
import model.PATAccessLog;
import model.PersonalAccessToken;
import model.User;

import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;

import util.PATAuthService;
import util.PgpVerifier;

@Authenticated
@Path("/account")
public class AccountResource extends ControllerWithUser<User> {

    private static final Logger log = Logger.getLogger(AccountResource.class);

    public record PatView(long id, String name, LocalDateTime createdAt, LocalDateTime lastUsedAt, String lastUsedIp) {
    }

    public record GpgKeyView(long id, String fingerprint, String keyId, List<String> userIds,
            String algorithm, int bitStrength, LocalDateTime keyCreatedAt, LocalDateTime expiresAt,
            LocalDateTime addedAt) {

        public String type() {
            if (algorithm.startsWith("Ed") || algorithm.startsWith("X")) {
                return algorithm;
            }
            return algorithm + " " + bitStrength;
        }
    }

    @Inject
    PATAuthService authService;

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance security(User user, List<PatView> tokens, String newToken,
                List<GpgKeyView> gpgKeys);
    }

    @Path("/security")
    public TemplateInstance security() {
        return Templates.security(getUser(), buildPatViews(), null, buildGpgKeyViews());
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

    @POST
    @Path("/security/add-gpg-key")
    public void addGpgKey(@RestForm String publicKey) {
        String trimmed = publicKey.strip();
        if (trimmed.isEmpty()) {
            flash("gpgError", "Public key is required");
            security();
            return;
        }

        try {
            PgpVerifier.ParsedKey parsed = PgpVerifier.parsePublicKey(trimmed);

            GpgKey existing = GpgKey.findByUserAndFingerprint(getUser(), parsed.fingerprint());
            if (existing != null) {
                flash("gpgError", "This key is already registered (fingerprint: " + parsed.fingerprint() + ")");
                security();
                return;
            }

            if (!PgpVerifier.isKeyOnKeyserver(parsed.fingerprint())) {
                flash("gpgError", "This key was not found on any public keyserver. "
                        + "You must publish your key before registering it here. "
                        + "See the instructions below for how to upload your key.");
                security();
                return;
            }

            GpgKey gpgKey = new GpgKey();
            gpgKey.user = getUser();
            gpgKey.fingerprint = parsed.fingerprint();
            gpgKey.keyId = parsed.keyId();
            gpgKey.publicKeyArmored = trimmed;
            gpgKey.createdAt = LocalDateTime.now();
            gpgKey.persist();

            flash("gpgSuccess", "GPG key added: " + parsed.fingerprint());
            log.infof("GPG key added for user %s: %s", getUser().email, parsed.fingerprint());
        } catch (Exception e) {
            flash("gpgError", "Invalid PGP public key: " + e.getMessage());
            log.warnf("Failed to parse GPG key for user %s: %s", getUser().email, e.getMessage());
        }
        security();
    }

    @POST
    @Path("/security/delete-gpg-key")
    public void deleteGpgKey(@RestForm long keyId) {
        GpgKey gpgKey = GpgKey.findById(keyId);
        if (gpgKey != null && gpgKey.user.id.equals(getUser().id)) {
            gpgKey.delete();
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

    private List<GpgKeyView> buildGpgKeyViews() {
        List<GpgKey> keys = GpgKey.findByUser(getUser());
        List<GpgKeyView> views = new ArrayList<>();
        for (GpgKey key : keys) {
            List<String> userIds = List.of();
            String algorithm = "Unknown";
            int bitStrength = 0;
            LocalDateTime keyCreatedAt = null;
            LocalDateTime expiresAt = null;
            try {
                PgpVerifier.ParsedKey parsed = PgpVerifier.parsePublicKey(key.publicKeyArmored);
                userIds = parsed.userIds();
                algorithm = parsed.algorithm();
                bitStrength = parsed.bitStrength();
                keyCreatedAt = LocalDateTime.ofInstant(parsed.createdAt(), ZoneId.systemDefault());
                if (parsed.expiresAt() != null) {
                    expiresAt = LocalDateTime.ofInstant(parsed.expiresAt(), ZoneId.systemDefault());
                }
            } catch (Exception ignored) {
            }
            views.add(new GpgKeyView(key.id, key.fingerprint, key.keyId, userIds,
                    algorithm, bitStrength, keyCreatedAt, expiresAt, key.createdAt));
        }
        return views;
    }
}
