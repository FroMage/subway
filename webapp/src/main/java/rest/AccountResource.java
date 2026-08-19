package rest;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import io.quarkiverse.renarde.security.ControllerWithUser;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import io.quarkus.security.Authenticated;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.UriInfo;

import model.GpgKey;
import model.Namespace;
import model.PATAccessLog;
import model.PersonalAccessToken;
import model.User;
import model.VerifiedEmail;

import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;

import util.DnsVerifier;
import util.EmailService;
import util.PATAuthService;
import util.PgpVerifier;

@Authenticated
@Path("/account")
public class AccountResource extends ControllerWithUser<User> {

    private static final Logger log = Logger.getLogger(AccountResource.class);

    public record PatView(long id, String name, LocalDateTime createdAt, LocalDateTime lastUsedAt, String lastUsedIp) {
    }

    public record GpgKeyEmailStatus(String userId, String email, boolean verified, Long pendingEmailId) {
    }

    public record GpgKeyView(long id, String fingerprint, String keyId,
            List<GpgKeyEmailStatus> emailStatuses,
            String algorithm, int bitStrength, LocalDateTime keyCreatedAt, LocalDateTime expiresAt,
            LocalDateTime addedAt) {

        public String type() {
            if (algorithm.startsWith("Ed") || algorithm.startsWith("X")) {
                return algorithm;
            }
            return algorithm + " " + bitStrength;
        }
    }

    public record VerifiedEmailView(long id, String email, boolean verified,
            LocalDateTime createdAt, LocalDateTime verifiedAt) {
    }

    public record NamespaceView(long id, String groupId, String domain, boolean verified,
            String verificationToken, LocalDateTime createdAt, LocalDateTime verifiedAt,
            boolean mocked) {
    }

    @Inject
    PATAuthService authService;

    @Inject
    DnsVerifier dnsVerifier;

    @Inject
    EmailService emailService;

    @Context
    UriInfo uriInfo;

    @CheckedTemplate
    static class Templates {
        public static native TemplateInstance security(User user, List<PatView> tokens, String newToken,
                List<GpgKeyView> gpgKeys, List<VerifiedEmailView> emails, List<NamespaceView> namespaces,
                boolean devMode);
    }

    @Path("/security")
    public TemplateInstance security() {
        return Templates.security(getUser(), buildPatViews(), null, buildGpgKeyViews(),
                buildEmailViews(), buildNamespaceViews(), dnsVerifier.isMockEnabled());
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
    public void addGpgKey(@RestForm String fingerprint) {
        String trimmed = fingerprint.strip().toUpperCase().replaceAll("\\s+", "");
        if (trimmed.isEmpty()) {
            flash("gpgError", "Fingerprint is required");
            security();
            return;
        }

        if (!trimmed.matches("[0-9A-F]{40,64}")) {
            flash("gpgError", "Invalid fingerprint format. Expected 40 hex characters.");
            security();
            return;
        }

        try {
            String armoredKey = PgpVerifier.fetchKeyFromKeyserver(trimmed);
            if (armoredKey == null) {
                flash("gpgError", "Key not found on any public keyserver. "
                        + "You must publish your key before registering it here.");
                security();
                return;
            }

            PgpVerifier.ParsedKey parsed = PgpVerifier.parsePublicKey(armoredKey);

            GpgKey existing = GpgKey.findByUserAndFingerprint(getUser(), parsed.fingerprint());
            if (existing != null) {
                existing.keyId = parsed.keyId();
                existing.publicKeyArmored = armoredKey;
                flash("gpgSuccess", "GPG key refreshed: " + parsed.fingerprint());
                log.infof("GPG key refreshed for user %s: %s", getUser().email, parsed.fingerprint());
            } else {
                GpgKey gpgKey = new GpgKey();
                gpgKey.user = getUser();
                gpgKey.fingerprint = parsed.fingerprint();
                gpgKey.keyId = parsed.keyId();
                gpgKey.publicKeyArmored = armoredKey;
                gpgKey.createdAt = LocalDateTime.now();
                gpgKey.persist();

                flash("gpgSuccess", "GPG key added: " + parsed.fingerprint());
                log.infof("GPG key added for user %s: %s", getUser().email, parsed.fingerprint());
            }
        } catch (Exception e) {
            flash("gpgError", "Failed to process key: " + e.getMessage());
            log.warnf("Failed to add GPG key for user %s with fingerprint %s: %s",
                    getUser().email, trimmed, e.getMessage());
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

    @POST
    @Path("/security/add-email")
    public void addEmail(@RestForm String email) {
        String trimmed = email.strip().toLowerCase();
        if (trimmed.isEmpty()) {
            flash("emailError", "Email address is required");
            security();
            return;
        }

        VerifiedEmail existing = VerifiedEmail.findByUserAndEmail(getUser(), trimmed);
        if (existing != null) {
            if (existing.verified) {
                flash("emailError", "This email is already verified");
            } else {
                flash("emailError", "This email is already pending verification");
            }
            security();
            return;
        }

        VerifiedEmail ve = new VerifiedEmail();
        ve.user = getUser();
        ve.email = trimmed;
        ve.verified = false;
        ve.verificationToken = UUID.randomUUID().toString();
        ve.tokenCreatedAt = LocalDateTime.now();
        ve.createdAt = LocalDateTime.now();
        ve.persist();

        sendVerificationEmail(ve);

        flash("emailSuccess", "Verification email sent to " + trimmed);
        security();
    }

    @Transactional
    @Path("/security/verify-email")
    public TemplateInstance verifyEmail(@QueryParam("token") String token) {
        if (token == null || token.isEmpty()) {
            flash("emailError", "Invalid verification link");
            return security();
        }

        VerifiedEmail ve = VerifiedEmail.findByToken(token);
        if (ve == null) {
            flash("emailError", "Invalid or expired verification link");
            return security();
        }
        if (!ve.user.id.equals(getUser().id)) {
            flash("emailError", "This verification link belongs to a different account");
            return security();
        }
        if (ve.verified) {
            flash("emailSuccess", ve.email + " is already verified");
            return security();
        }

        ve.verified = true;
        ve.verifiedAt = LocalDateTime.now();
        ve.verificationToken = null;

        flash("emailSuccess", ve.email + " has been verified!");
        return security();
    }

    @POST
    @Path("/security/resend-verification")
    public void resendVerification(@RestForm long emailId) {
        VerifiedEmail ve = VerifiedEmail.findById(emailId);
        if (ve != null && ve.user.id.equals(getUser().id) && !ve.verified) {
            ve.verificationToken = UUID.randomUUID().toString();
            ve.tokenCreatedAt = LocalDateTime.now();

            sendVerificationEmail(ve);

            flash("emailSuccess", "Verification email resent to " + ve.email);
        }
        security();
    }

    @POST
    @Path("/security/delete-email")
    public void deleteEmail(@RestForm long emailId) {
        VerifiedEmail ve = VerifiedEmail.findById(emailId);
        if (ve != null && ve.user.id.equals(getUser().id)) {
            ve.delete();
        }
        security();
    }

    @POST
    @Path("/security/claim-namespace")
    public void claimNamespace(@RestForm String groupId) {
        String trimmed = groupId.strip().toLowerCase();
        if (trimmed.isEmpty()) {
            flash("nsError", "Group ID is required");
            security();
            return;
        }

        if (!trimmed.matches("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+")) {
            flash("nsError", "Invalid group ID. Use reverse-domain notation with at least two segments (e.g. io.quarkus).");
            security();
            return;
        }

        Namespace existing = Namespace.findByGroupId(trimmed);
        if (existing != null) {
            if (existing.user.id.equals(getUser().id)) {
                flash("nsError", "You have already claimed this namespace");
            } else {
                flash("nsError", "This namespace is already claimed by another user");
            }
            security();
            return;
        }

        Namespace ns = new Namespace();
        ns.user = getUser();
        ns.groupId = trimmed;
        ns.domain = Namespace.groupIdToDomain(trimmed);
        ns.verified = false;
        ns.verificationToken = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        ns.createdAt = LocalDateTime.now();
        ns.persist();

        flash("nsSuccess", "Namespace claimed. Add a DNS TXT record to verify ownership.");
        log.infof("Namespace claimed by %s: %s (domain: %s)", getUser().email, trimmed, ns.domain);
        security();
    }

    @POST
    @Path("/security/verify-namespace")
    public void verifyNamespace(@RestForm long namespaceId) {
        Namespace ns = Namespace.findById(namespaceId);
        if (ns == null || !ns.user.id.equals(getUser().id)) {
            security();
            return;
        }
        if (ns.verified) {
            flash("nsSuccess", ns.groupId + " is already verified");
            security();
            return;
        }

        if (dnsVerifier.verifyTxtRecord(ns.domain, ns.verificationToken)) {
            ns.verified = true;
            ns.verifiedAt = LocalDateTime.now();
            flash("nsSuccess", ns.groupId + " has been verified!");
            log.infof("Namespace verified for %s: %s", getUser().email, ns.groupId);
        } else {
            flash("nsError", "DNS TXT record not found. Add a TXT record to " + ns.domain
                    + " with value: subway-verification=" + ns.verificationToken);
        }
        security();
    }

    @POST
    @Path("/security/delete-namespace")
    public void deleteNamespace(@RestForm long namespaceId) {
        Namespace ns = Namespace.findById(namespaceId);
        if (ns != null && ns.user.id.equals(getUser().id)) {
            ns.delete();
        }
        security();
    }

    @POST
    @Path("/security/mock-namespace-dns")
    public void mockNamespaceDns(@RestForm long namespaceId) {
        if (!dnsVerifier.isMockEnabled()) {
            security();
            return;
        }
        Namespace ns = Namespace.findById(namespaceId);
        if (ns == null || !ns.user.id.equals(getUser().id)) {
            security();
            return;
        }
        if (ns.verified) {
            flash("nsSuccess", ns.groupId + " is already verified");
            security();
            return;
        }
        dnsVerifier.addMockTxtRecord(ns.domain, "subway-verification=" + ns.verificationToken);
        flash("nsSuccess", "Mock DNS record added for " + ns.domain + " — click Check DNS to verify.");
        security();
    }

    private void sendVerificationEmail(VerifiedEmail ve) {
        String verifyUrl = uriInfo.getBaseUri() + "account/security/verify-email?token="
                + ve.verificationToken;
        emailService.sendVerificationEmail(ve.email, getUser().name, verifyUrl);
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
        List<VerifiedEmail> allEmails = VerifiedEmail.findByUser(getUser());
        Map<String, VerifiedEmail> emailMap = allEmails.stream()
                .collect(Collectors.toMap(ve -> ve.email.toLowerCase(), ve -> ve, (a, b) -> a));

        List<GpgKeyView> views = new ArrayList<>();
        for (GpgKey key : keys) {
            List<GpgKeyEmailStatus> emailStatuses = new ArrayList<>();
            String algorithm = "Unknown";
            int bitStrength = 0;
            LocalDateTime keyCreatedAt = null;
            LocalDateTime expiresAt = null;
            try {
                PgpVerifier.ParsedKey parsed = PgpVerifier.parsePublicKey(key.publicKeyArmored);
                algorithm = parsed.algorithm();
                bitStrength = parsed.bitStrength();
                keyCreatedAt = LocalDateTime.ofInstant(parsed.createdAt(), ZoneId.systemDefault());
                if (parsed.expiresAt() != null) {
                    expiresAt = LocalDateTime.ofInstant(parsed.expiresAt(), ZoneId.systemDefault());
                }
                for (String uid : parsed.userIds()) {
                    String email = PgpVerifier.extractEmail(uid);
                    if (email != null) {
                        VerifiedEmail ve = emailMap.get(email.toLowerCase());
                        boolean verified = ve != null && ve.verified;
                        Long pendingId = (ve != null && !ve.verified) ? ve.id : null;
                        emailStatuses.add(new GpgKeyEmailStatus(uid, email, verified, pendingId));
                    } else {
                        emailStatuses.add(new GpgKeyEmailStatus(uid, null, false, null));
                    }
                }
            } catch (Exception ignored) {
            }
            views.add(new GpgKeyView(key.id, key.fingerprint, key.keyId, emailStatuses,
                    algorithm, bitStrength, keyCreatedAt, expiresAt, key.createdAt));
        }
        return views;
    }

    private List<VerifiedEmailView> buildEmailViews() {
        List<VerifiedEmail> emails = VerifiedEmail.findByUser(getUser());
        return emails.stream()
                .map(e -> new VerifiedEmailView(e.id, e.email, e.verified, e.createdAt, e.verifiedAt))
                .toList();
    }

    private List<NamespaceView> buildNamespaceViews() {
        List<Namespace> namespaces = Namespace.findByUser(getUser());
        return namespaces.stream()
                .map(ns -> new NamespaceView(ns.id, ns.groupId, ns.domain, ns.verified,
                        ns.verificationToken, ns.createdAt, ns.verifiedAt,
                        !ns.verified && dnsVerifier.hasMockTxtRecord(ns.domain, ns.verificationToken)))
                .toList();
    }
}
