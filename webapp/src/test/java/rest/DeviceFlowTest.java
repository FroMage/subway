package rest;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import jakarta.inject.Inject;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.quarkiverse.renarde.oidc.test.MockGoogleOidc;
import io.quarkiverse.renarde.oidc.test.RenardeCookieFilter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import model.DeviceCode;
import model.PersonalAccessToken;
import model.User;
import util.PATAuthService;

@MockGoogleOidc
@QuarkusTest
class DeviceFlowTest {

    @Inject
    PATAuthService authService;

    private RenardeCookieFilter cookieFilter;

    @BeforeEach
    void setup() {
        cookieFilter = new RenardeCookieFilter();
        follow("/_renarde/security/login-google", cookieFilter);
    }

    @Test
    void fullDeviceFlow() {
        String codeResponse = given()
                .contentType(ContentType.JSON)
                .body("{\"tokenName\":\"test-device\"}")
                .post("/api/device/code")
                .then()
                .statusCode(200)
                .extract().body().asString();

        String deviceCode = extractJson(codeResponse, "deviceCode");
        String userCode = extractJson(codeResponse, "userCode");
        assertThat(deviceCode).isNotNull();
        assertThat(userCode).matches("[A-Z]{4}-[0-9]{4}");

        given()
                .contentType(ContentType.JSON)
                .body("{\"deviceCode\":\"" + deviceCode + "\"}")
                .post("/api/device/token")
                .then()
                .statusCode(400)
                .extract().body().asString().contains("authorization_pending");

        given()
                .filter(cookieFilter)
                .formParam("userCode", userCode)
                .post("/device/approve")
                .then()
                .statusCode(200);

        String tokenResponse = given()
                .contentType(ContentType.JSON)
                .body("{\"deviceCode\":\"" + deviceCode + "\"}")
                .post("/api/device/token")
                .then()
                .statusCode(200)
                .extract().body().asString();

        String accessToken = extractJson(tokenResponse, "accessToken");
        assertThat(accessToken).startsWith("sbwy_");

        PersonalAccessToken pat = authService.validateToken(accessToken);
        assertThat(pat).isNotNull();
        assertThat(pat.name).isEqualTo("test-device");
    }

    @Test
    void tokenCanOnlyBeConsumedOnce() {
        String codeResponse = given()
                .contentType(ContentType.JSON)
                .body("{\"tokenName\":\"once-only\"}")
                .post("/api/device/code")
                .then()
                .statusCode(200)
                .extract().body().asString();

        String deviceCode = extractJson(codeResponse, "deviceCode");
        String userCode = extractJson(codeResponse, "userCode");

        given()
                .filter(cookieFilter)
                .formParam("userCode", userCode)
                .post("/device/approve")
                .then()
                .statusCode(200);

        given()
                .contentType(ContentType.JSON)
                .body("{\"deviceCode\":\"" + deviceCode + "\"}")
                .post("/api/device/token")
                .then()
                .statusCode(200);

        given()
                .contentType(ContentType.JSON)
                .body("{\"deviceCode\":\"" + deviceCode + "\"}")
                .post("/api/device/token")
                .then()
                .statusCode(400);
    }

    @Test
    void invalidDeviceCodeReturnsError() {
        given()
                .contentType(ContentType.JSON)
                .body("{\"deviceCode\":\"nonexistent\"}")
                .post("/api/device/token")
                .then()
                .statusCode(400);
    }

    @Test
    void approvalPageRequiresAuth() {
        given()
                .redirects().follow(false)
                .get("/device")
                .then()
                .statusCode(302);
    }

    @Test
    void approvalRejectsInvalidCode() {
        String body = given()
                .filter(cookieFilter)
                .formParam("userCode", "ZZZZ-9999")
                .post("/device/approve")
                .then()
                .statusCode(200)
                .extract().body().asString();

        assertThat(body).contains("Unknown code");
    }

    @Test
    void defaultTokenNameIsMVN() {
        String codeResponse = given()
                .contentType(ContentType.JSON)
                .body("{}")
                .post("/api/device/code")
                .then()
                .statusCode(200)
                .extract().body().asString();

        String deviceCode = extractJson(codeResponse, "deviceCode");
        String userCode = extractJson(codeResponse, "userCode");

        given()
                .filter(cookieFilter)
                .formParam("userCode", userCode)
                .post("/device/approve")
                .then()
                .statusCode(200);

        String tokenResponse = given()
                .contentType(ContentType.JSON)
                .body("{\"deviceCode\":\"" + deviceCode + "\"}")
                .post("/api/device/token")
                .then()
                .statusCode(200)
                .extract().body().asString();

        String tokenName = extractJson(tokenResponse, "tokenName");
        assertThat(tokenName).isEqualTo("MVN");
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
