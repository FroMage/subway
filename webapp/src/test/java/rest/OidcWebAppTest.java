package rest;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.not;

import java.util.List;

import org.apache.http.client.CookieStore;
import org.apache.http.cookie.Cookie;
import org.junit.jupiter.api.Test;

import io.quarkiverse.renarde.oidc.test.MockGoogleOidc;
import io.quarkiverse.renarde.oidc.test.RenardeCookieFilter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import model.User;
import model.VerifiedEmail;

@MockGoogleOidc
@QuarkusTest
public class OidcWebAppTest {

    @TestHTTPResource
    String url;

    @Test
    public void testLandingPageAccessibleWithoutLogin() {
        given()
                .when()
                .get("/")
                .then()
                .statusCode(200)
                .body(containsString("Welcome to Subway"))
                .body(containsString("Login with Google"));
    }

    @Test
    public void testProtectedPageRedirectsWhenNotAuthenticated() {
        given()
                .when()
                .redirects().follow(false)
                .get("/ProtectedResource/protectedPage")
                .then()
                .statusCode(302);
    }

    @Test
    public void testGoogleLoginFlowCreatesUserAndRedirectsToProtected() {
        RenardeCookieFilter cookieFilter = new RenardeCookieFilter();

        ValidatableResponse response = follow("/_renarde/security/login-google", cookieFilter);

        response.statusCode(200)
                .body(containsString("Dashboard"))
                .body(containsString("Foo Bar"))
                .body(containsString("google@example.com"));

        assertThat(findCookie(cookieFilter.getCookieStore(), "q_session_google")).isNotNull();
    }

    @Test
    public void testNavbarShowsUserAfterLogin() {
        RenardeCookieFilter cookieFilter = new RenardeCookieFilter();
        follow("/_renarde/security/login-google", cookieFilter);

        given()
                .when()
                .filter(cookieFilter)
                .get("/")
                .then()
                .statusCode(200)
                .body(containsString("Foo Bar"))
                .body(not(containsString("Login with Google")))
                .body(containsString("Logout"));
    }

    @Test
    public void testProtectedPageAccessibleAfterLogin() {
        RenardeCookieFilter cookieFilter = new RenardeCookieFilter();
        follow("/_renarde/security/login-google", cookieFilter);

        given()
                .when()
                .filter(cookieFilter)
                .get("/ProtectedResource/protectedPage")
                .then()
                .statusCode(200)
                .body(containsString("Dashboard"))
                .body(containsString("Foo Bar"));
    }

    @Test
    public void testOidcLoginCreatesVerifiedEmail() {
        RenardeCookieFilter cookieFilter = new RenardeCookieFilter();
        follow("/_renarde/security/login-google", cookieFilter);

        List<VerifiedEmail> emails = QuarkusTransaction.requiringNew().call(() -> {
            User user = User.find("email", "google@example.com").firstResult();
            assertThat(user).isNotNull();
            return VerifiedEmail.findVerifiedByUser(user);
        });

        assertThat(emails).anyMatch(ve -> "google@example.com".equals(ve.email) && ve.verified);
    }

    @Test
    public void testLogoutClearsSession() {
        RenardeCookieFilter cookieFilter = new RenardeCookieFilter();
        follow("/_renarde/security/login-google", cookieFilter);

        List<String> setCookies = given()
                .when()
                .filter(cookieFilter)
                .redirects().follow(false)
                .get("/_renarde/security/logout")
                .then()
                .statusCode(303)
                .extract().headers()
                .getValues("Set-Cookie");

        assertThat(setCookies.stream().anyMatch(c -> c.startsWith("q_session_google=") && c.contains("Max-Age=0")))
                .as("Session cookie should be cleared on logout")
                .isTrue();
    }

    private ValidatableResponse follow(String uri, RenardeCookieFilter cookieFilter) {
        do {
            if (uri.startsWith("https://")) {
                uri = "http" + uri.substring(5);
            }
            ValidatableResponse response = given()
                    .when()
                    .filter(cookieFilter)
                    .urlEncodingEnabled(false)
                    .redirects().follow(false)
                    .log().ifValidationFails()
                    .get(uri)
                    .then()
                    .log().ifValidationFails();
            ExtractableResponse<Response> extract = response.extract();
            if (extract.statusCode() == 302 || extract.statusCode() == 303) {
                uri = extract.header("Location");
            } else {
                return response;
            }
        } while (true);
    }

    private Cookie findCookie(CookieStore cookieStore, String name) {
        for (Cookie cookie : cookieStore.getCookies()) {
            if (cookie.getName().equals(name)) {
                return cookie;
            }
        }
        return null;
    }
}
