package rest;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.CoreMatchers.containsString;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.inject.Inject;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.quarkiverse.renarde.oidc.test.MockGoogleOidc;
import io.quarkiverse.renarde.oidc.test.RenardeCookieFilter;
import io.quarkus.mailer.MockMailbox;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import model.Namespace;
import model.PersonalAccessToken;
import model.User;
import model.VerifiedEmail;

@MockGoogleOidc
@QuarkusTest
class AccountResourceTest {

    @Inject
    MockMailbox mailbox;

    private RenardeCookieFilter cookieFilter;

    @BeforeEach
    void setup() {
        cookieFilter = new RenardeCookieFilter();
        follow("/_renarde/security/login-google", cookieFilter);
        mailbox.clear();
    }

    @Test
    void securityPageIsAccessible() {
        given()
                .filter(cookieFilter)
                .get("/account/security")
                .then()
                .statusCode(200)
                .body(containsString("Personal Access Tokens"))
                .body(containsString("Create Token"));
    }

    @Test
    void createTokenAppearsInListing() {
        given()
                .filter(cookieFilter)
                .formParam("tokenName", "ci-pipeline-token")
                .post("/account/security/create-token")
                .then()
                .statusCode(200);

        given()
                .filter(cookieFilter)
                .get("/account/security")
                .then()
                .statusCode(200)
                .body(containsString("ci-pipeline-token"));
    }

    @Test
    void createdTokenExistsInDatabase() {
        given()
                .filter(cookieFilter)
                .formParam("tokenName", "db-check-token")
                .post("/account/security/create-token")
                .then()
                .statusCode(200);

        List<PersonalAccessToken> tokens = QuarkusTransaction.requiringNew().call(() -> {
            User user = User.find("email", "google@example.com").firstResult();
            return PersonalAccessToken.findByUser(user);
        });
        assertThat(tokens).anyMatch(t -> "db-check-token".equals(t.name));
    }

    @Test
    void deleteTokenRemovesIt() {
        // Create a token
        given()
                .filter(cookieFilter)
                .formParam("tokenName", "to-delete-token")
                .post("/account/security/create-token")
                .then()
                .statusCode(200);

        // Find the token id
        long tokenId = QuarkusTransaction.requiringNew().call(() -> {
            User user = User.find("email", "google@example.com").firstResult();
            return PersonalAccessToken.findByUser(user).stream()
                    .filter(t -> "to-delete-token".equals(t.name))
                    .findFirst()
                    .orElseThrow()
                    .id;
        });

        // Delete it
        given()
                .filter(cookieFilter)
                .formParam("tokenId", tokenId)
                .post("/account/security/delete-token")
                .then()
                .statusCode(200);

        // Verify the token is gone
        boolean exists = QuarkusTransaction.requiringNew().call(() -> {
            PersonalAccessToken pat = PersonalAccessToken.findById(tokenId);
            return pat != null;
        });
        assertThat(exists).isFalse();
    }

    @Test
    void deleteOtherUsersTokenIsIgnored() {
        // Create a token for a different user
        long otherTokenId = QuarkusTransaction.requiringNew().call(() -> {
            User other = User.find("email", "other-acct@example.com").firstResult();
            if (other == null) {
                other = new User();
                other.tenantId = "test";
                other.authId = "other-acct-user";
                other.email = "other-acct@example.com";
                other.name = "Other Account User";
                other.createdAt = LocalDateTime.now();
                other.lastLoginAt = LocalDateTime.now();
                other.persist();
            }

            PersonalAccessToken pat = new PersonalAccessToken();
            pat.user = other;
            pat.name = "other-users-token";
            pat.tokenHash = "fakehash_acct_" + System.nanoTime();
            pat.createdAt = LocalDateTime.now();
            pat.persist();
            return pat.id;
        });

        // Try to delete the other user's token
        given()
                .filter(cookieFilter)
                .formParam("tokenId", otherTokenId)
                .post("/account/security/delete-token")
                .then()
                .statusCode(200);

        // Verify the token still exists
        boolean exists = QuarkusTransaction.requiringNew().call(() -> {
            PersonalAccessToken pat = PersonalAccessToken.findById(otherTokenId);
            return pat != null;
        });
        assertThat(exists).as("Other user's token should not be deleted").isTrue();
    }

    @Test
    void addEmailSendsVerification() {
        given()
                .filter(cookieFilter)
                .formParam("email", "newtest@example.com")
                .post("/account/security/add-email")
                .then()
                .statusCode(200);

        assertThat(mailbox.getMailsSentTo("newtest@example.com")).hasSize(1);
        assertThat(mailbox.getMailsSentTo("newtest@example.com").get(0).getSubject())
                .contains("Verify");

        VerifiedEmail ve = QuarkusTransaction.requiringNew().call(() -> {
            User user = User.find("email", "google@example.com").firstResult();
            return VerifiedEmail.findByUserAndEmail(user, "newtest@example.com");
        });
        assertThat(ve).isNotNull();
        assertThat(ve.verified).isFalse();
        assertThat(ve.verificationToken).isNotNull();
    }

    @Test
    void verifyEmailViaToken() {
        given()
                .filter(cookieFilter)
                .formParam("email", "verify-me@example.com")
                .post("/account/security/add-email")
                .then()
                .statusCode(200);

        String token = QuarkusTransaction.requiringNew().call(() -> {
            User user = User.find("email", "google@example.com").firstResult();
            VerifiedEmail ve = VerifiedEmail.findByUserAndEmail(user, "verify-me@example.com");
            return ve.verificationToken;
        });

        given()
                .filter(cookieFilter)
                .queryParam("token", token)
                .get("/account/security/verify-email")
                .then()
                .statusCode(200);

        boolean verified = QuarkusTransaction.requiringNew().call(() -> {
            User user = User.find("email", "google@example.com").firstResult();
            VerifiedEmail ve = VerifiedEmail.findByUserAndEmail(user, "verify-me@example.com");
            return ve.verified;
        });
        assertThat(verified).isTrue();
    }

    @Test
    void mockDnsThenVerifyNamespace() {
        given()
                .filter(cookieFilter)
                .formParam("groupId", "io.quarkus.dnstest")
                .post("/account/security/claim-namespace")
                .then()
                .statusCode(200);

        long nsId = QuarkusTransaction.requiringNew().call(() -> {
            Namespace ns = Namespace.findByGroupId("io.quarkus.dnstest");
            assertThat(ns).isNotNull();
            assertThat(ns.verified).isFalse();
            return ns.id;
        });

        given()
                .filter(cookieFilter)
                .formParam("namespaceId", nsId)
                .post("/account/security/mock-namespace-dns")
                .then()
                .statusCode(200);

        given()
                .filter(cookieFilter)
                .formParam("namespaceId", nsId)
                .post("/account/security/verify-namespace")
                .then()
                .statusCode(200);

        boolean verified = QuarkusTransaction.requiringNew().call(() -> {
            Namespace ns = Namespace.findById(nsId);
            return ns.verified;
        });
        assertThat(verified).as("Namespace should be verified after mock DNS + check").isTrue();
    }

    @Test
    void checkDnsWithoutMockFails() {
        given()
                .filter(cookieFilter)
                .formParam("groupId", "io.quarkus.nomock")
                .post("/account/security/claim-namespace")
                .then()
                .statusCode(200);

        long nsId = QuarkusTransaction.requiringNew().call(() -> {
            Namespace ns = Namespace.findByGroupId("io.quarkus.nomock");
            return ns.id;
        });

        given()
                .filter(cookieFilter)
                .formParam("namespaceId", nsId)
                .post("/account/security/verify-namespace")
                .then()
                .statusCode(200);

        boolean verified = QuarkusTransaction.requiringNew().call(() -> {
            Namespace ns = Namespace.findById(nsId);
            return ns.verified;
        });
        assertThat(verified).as("Namespace should NOT be verified without DNS record").isFalse();
    }

    @Test
    void securityPageShowsMockButtonInTestMode() {
        given()
                .filter(cookieFilter)
                .formParam("groupId", "io.quarkus.mockbtn")
                .post("/account/security/claim-namespace")
                .then()
                .statusCode(200);

        given()
                .filter(cookieFilter)
                .get("/account/security")
                .then()
                .statusCode(200)
                .body(containsString("Mock it"))
                .body(containsString("Check DNS"));
    }

    @Test
    void securityPageRequiresAuthentication() {
        given()
                .redirects().follow(false)
                .get("/account/security")
                .then()
                .statusCode(302);
    }

    private void follow(String uri, RenardeCookieFilter filter) {
        do {
            if (uri.startsWith("https://")) {
                uri = "http" + uri.substring(5);
            }
            ValidatableResponse response = given()
                    .filter(filter)
                    .urlEncodingEnabled(false)
                    .redirects().follow(false)
                    .get(uri)
                    .then();
            ExtractableResponse<Response> extract = response.extract();
            if (extract.statusCode() == 302 || extract.statusCode() == 303) {
                uri = extract.header("Location");
            } else {
                return;
            }
        } while (true);
    }
}
