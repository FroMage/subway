package rest;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;

import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import model.User;
import util.DnsVerifier;
import util.PATAuthService;

@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountApiTest {

    @Inject
    PATAuthService authService;

    @Inject
    DnsVerifier dnsVerifier;

    String token;

    @BeforeAll
    @Transactional
    void setup() {
        User user = new User();
        user.tenantId = "test";
        user.authId = "account-api-test";
        user.email = "account-api@example.com";
        user.name = "Account API Test";
        user.createdAt = LocalDateTime.now();
        user.lastLoginAt = LocalDateTime.now();
        user.persist();

        token = authService.createToken(user, "account-api-token");
    }

    @Test
    void claimNamespaceReturnsVerificationToken() {
        String body = given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.testclaim\"}")
                .post("/api/account/namespaces")
                .then()
                .statusCode(200)
                .extract().body().asString();

        assertThat(body).contains("\"groupId\":\"io.quarkus.testclaim\"");
        assertThat(body).contains("\"domain\":\"testclaim.quarkus.io\"");
        assertThat(body).contains("\"verified\":false");
        assertThat(body).contains("\"verificationToken\":");
    }

    @Test
    void claimNamespaceIdempotent() {
        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.idempotent\"}")
                .post("/api/account/namespaces")
                .then()
                .statusCode(200);

        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.idempotent\"}")
                .post("/api/account/namespaces")
                .then()
                .statusCode(200);
    }

    @Test
    void claimNamespaceRejectsInvalidGroupId() {
        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"invalid\"}")
                .post("/api/account/namespaces")
                .then()
                .statusCode(400);
    }

    @Test
    void verifyNamespaceWithMockDns() {
        String claimBody = given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.dnstest\"}")
                .post("/api/account/namespaces")
                .then()
                .statusCode(200)
                .extract().body().asString();

        String verificationToken = extractJson(claimBody, "verificationToken");
        assertThat(verificationToken).isNotNull();

        dnsVerifier.addMockTxtRecord("dnstest.quarkus.io", "subway-verification=" + verificationToken);

        String verifyBody = given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.dnstest\"}")
                .post("/api/account/namespaces/verify")
                .then()
                .statusCode(200)
                .extract().body().asString();

        assertThat(verifyBody).contains("\"verified\":true");
    }

    @Test
    void verifyNamespaceFailsWithoutDns() {
        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.nodns\"}")
                .post("/api/account/namespaces")
                .then()
                .statusCode(200);

        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.nodns\"}")
                .post("/api/account/namespaces/verify")
                .then()
                .statusCode(400);
    }

    @Test
    void listNamespaces() {
        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.listtest\"}")
                .post("/api/account/namespaces")
                .then()
                .statusCode(200);

        String body = given()
                .header("Authorization", "Bearer " + token)
                .get("/api/account/namespaces")
                .then()
                .statusCode(200)
                .extract().body().asString();

        assertThat(body).contains("io.quarkus.listtest");
    }

    @Test
    void mockDnsAndVerifyInDevMode() {
        // Claim
        String claimBody = given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.mockdns\"}")
                .post("/api/account/namespaces")
                .then()
                .statusCode(200)
                .extract().body().asString();

        assertThat(claimBody).contains("\"verified\":false");

        // Mock DNS (works because we're in TEST mode)
        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.mockdns\"}")
                .post("/api/account/namespaces/mock-dns")
                .then()
                .statusCode(200);

        // Verify succeeds now
        String verifyBody = given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.mockdns\"}")
                .post("/api/account/namespaces/verify")
                .then()
                .statusCode(200)
                .extract().body().asString();

        assertThat(verifyBody).contains("\"verified\":true");
    }

    @Test
    void mockDnsRejectsUnownedNamespace() {
        given()
                .header("Authorization", "Bearer " + token)
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.notmine\"}")
                .post("/api/account/namespaces/mock-dns")
                .then()
                .statusCode(404);
    }

    @Test
    void apiRequiresAuth() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"groupId\":\"io.quarkus.noauth\"}")
                .post("/api/account/namespaces")
                .then()
                .statusCode(401);
    }

    private static String extractJson(String json, String key) {
        String search = "\"" + key + "\":\"";
        int start = json.indexOf(search);
        if (start < 0) return null;
        start += search.length();
        int end = json.indexOf("\"", start);
        if (end < 0) return null;
        return json.substring(start, end);
    }
}
