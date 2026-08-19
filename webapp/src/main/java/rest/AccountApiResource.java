package rest;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import io.vertx.ext.web.RoutingContext;

import model.GpgKey;
import model.Namespace;
import model.User;
import util.DnsVerifier;
import util.PgpVerifier;

import org.jboss.logging.Logger;

@Path("/api/account")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class AccountApiResource {

    private static final Logger log = Logger.getLogger(AccountApiResource.class);

    @Inject
    RoutingContext routingContext;

    @Inject
    DnsVerifier dnsVerifier;

    public record GpgKeyRequest(String fingerprint) {
    }

    public record GpgKeyResponse(String fingerprint, String keyId) {
    }

    public record NamespaceClaimRequest(String groupId) {
    }

    public record NamespaceResponse(String groupId, String domain,
            String verificationToken, boolean verified) {
    }

    public record NamespaceVerifyRequest(String groupId) {
    }

    public record ErrorBody(String error) {
    }

    @POST
    @Path("/gpg-keys")
    @Transactional
    public Response addGpgKey(GpgKeyRequest request) {
        User user = routingContext.get("authenticatedUser");

        if (request.fingerprint() == null || request.fingerprint().isBlank()) {
            return Response.status(400).entity(new ErrorBody("Fingerprint is required")).build();
        }

        String trimmed = request.fingerprint().strip().toUpperCase().replaceAll("\\s+", "");
        if (!trimmed.matches("[0-9A-F]{40,64}")) {
            return Response.status(400)
                    .entity(new ErrorBody("Invalid fingerprint format. Expected 40 hex characters."))
                    .build();
        }

        try {
            String armoredKey = PgpVerifier.fetchKeyFromKeyserver(trimmed);
            if (armoredKey == null) {
                return Response.status(400)
                        .entity(new ErrorBody("Key not found on any public keyserver. "
                                + "Upload your key at https://keys.openpgp.org/upload "
                                + "and verify your email address."))
                        .build();
            }

            PgpVerifier.ParsedKey parsed = PgpVerifier.parsePublicKey(armoredKey);

            GpgKey existing = GpgKey.findByUserAndFingerprint(user, parsed.fingerprint());
            if (existing != null) {
                existing.keyId = parsed.keyId();
                existing.publicKeyArmored = armoredKey;
                log.infof("GPG key refreshed via API for user %s: %s", user.email, parsed.fingerprint());
                return Response.ok(new GpgKeyResponse(parsed.fingerprint(), parsed.keyId())).build();
            }

            GpgKey gpgKey = new GpgKey();
            gpgKey.user = user;
            gpgKey.fingerprint = parsed.fingerprint();
            gpgKey.keyId = parsed.keyId();
            gpgKey.publicKeyArmored = armoredKey;
            gpgKey.createdAt = LocalDateTime.now();
            gpgKey.persist();

            log.infof("GPG key added via API for user %s: %s", user.email, parsed.fingerprint());
            return Response.ok(new GpgKeyResponse(parsed.fingerprint(), parsed.keyId())).build();
        } catch (Exception e) {
            return Response.status(400)
                    .entity(new ErrorBody("Failed to process key: " + e.getMessage()))
                    .build();
        }
    }

    @GET
    @Path("/gpg-keys")
    @Transactional
    public List<GpgKeyResponse> listGpgKeys() {
        User user = routingContext.get("authenticatedUser");
        return GpgKey.findByUser(user).stream()
                .map(k -> new GpgKeyResponse(k.fingerprint, k.keyId))
                .toList();
    }

    @POST
    @Path("/namespaces")
    @Transactional
    public Response claimNamespace(NamespaceClaimRequest request) {
        User user = routingContext.get("authenticatedUser");

        if (request.groupId() == null || request.groupId().isBlank()) {
            return Response.status(400).entity(new ErrorBody("Group ID is required")).build();
        }

        String trimmed = request.groupId().strip().toLowerCase();
        if (!trimmed.matches("[a-z][a-z0-9]*(\\.[a-z][a-z0-9]*)+")) {
            return Response.status(400)
                    .entity(new ErrorBody("Invalid group ID. Use reverse-domain notation "
                            + "with at least two segments (e.g. io.quarkus)."))
                    .build();
        }

        Namespace existing = Namespace.findByGroupId(trimmed);
        if (existing != null) {
            if (existing.user.id.equals(user.id)) {
                return Response.ok(new NamespaceResponse(existing.groupId, existing.domain,
                        existing.verificationToken, existing.verified)).build();
            }
            return Response.status(409)
                    .entity(new ErrorBody("This namespace is already claimed by another user"))
                    .build();
        }

        Namespace ns = new Namespace();
        ns.user = user;
        ns.groupId = trimmed;
        ns.domain = Namespace.groupIdToDomain(trimmed);
        ns.verified = false;
        ns.verificationToken = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        ns.createdAt = LocalDateTime.now();
        ns.persist();

        log.infof("Namespace claimed via API by %s: %s (domain: %s)", user.email, trimmed, ns.domain);
        return Response.ok(new NamespaceResponse(ns.groupId, ns.domain,
                ns.verificationToken, ns.verified)).build();
    }

    @POST
    @Path("/namespaces/verify")
    @Transactional
    public Response verifyNamespace(NamespaceVerifyRequest request) {
        User user = routingContext.get("authenticatedUser");

        if (request.groupId() == null || request.groupId().isBlank()) {
            return Response.status(400).entity(new ErrorBody("Group ID is required")).build();
        }

        String trimmed = request.groupId().strip().toLowerCase();
        Namespace ns = Namespace.findByGroupId(trimmed);
        if (ns == null || !ns.user.id.equals(user.id)) {
            return Response.status(404)
                    .entity(new ErrorBody("Namespace not found or not owned by you"))
                    .build();
        }

        if (ns.verified) {
            return Response.ok(new NamespaceResponse(ns.groupId, ns.domain,
                    ns.verificationToken, true)).build();
        }

        if (dnsVerifier.verifyTxtRecord(ns.domain, ns.verificationToken)) {
            ns.verified = true;
            ns.verifiedAt = LocalDateTime.now();
            log.infof("Namespace verified via API for %s: %s", user.email, ns.groupId);
            return Response.ok(new NamespaceResponse(ns.groupId, ns.domain,
                    ns.verificationToken, true)).build();
        }

        return Response.status(400)
                .entity(new ErrorBody("DNS TXT record not found. Add a TXT record to "
                        + ns.domain + " with value: subway-verification=" + ns.verificationToken))
                .build();
    }

    public record MockDnsRequest(String groupId) {
    }

    @POST
    @Path("/namespaces/mock-dns")
    @Transactional
    public Response mockNamespaceDns(MockDnsRequest request) {
        if (!dnsVerifier.isMockEnabled()) {
            return Response.status(403)
                    .entity(new ErrorBody("Mock DNS is only available in DEV/TEST mode"))
                    .build();
        }
        User user = routingContext.get("authenticatedUser");

        if (request.groupId() == null || request.groupId().isBlank()) {
            return Response.status(400).entity(new ErrorBody("Group ID is required")).build();
        }

        String trimmed = request.groupId().strip().toLowerCase();
        Namespace ns = Namespace.findByGroupId(trimmed);
        if (ns == null || !ns.user.id.equals(user.id)) {
            return Response.status(404)
                    .entity(new ErrorBody("Namespace not found or not owned by you"))
                    .build();
        }

        if (ns.verified) {
            return Response.ok(new NamespaceResponse(ns.groupId, ns.domain,
                    ns.verificationToken, true)).build();
        }

        dnsVerifier.addMockTxtRecord(ns.domain, "subway-verification=" + ns.verificationToken);
        return Response.ok(new NamespaceResponse(ns.groupId, ns.domain,
                ns.verificationToken, false)).build();
    }

    @GET
    @Path("/namespaces")
    @Transactional
    public List<NamespaceResponse> listNamespaces() {
        User user = routingContext.get("authenticatedUser");
        return Namespace.findByUser(user).stream()
                .map(ns -> new NamespaceResponse(ns.groupId, ns.domain,
                        ns.verificationToken, ns.verified))
                .toList();
    }
}
