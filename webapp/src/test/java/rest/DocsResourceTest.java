package rest;

import static io.restassured.RestAssured.given;
import static org.hamcrest.CoreMatchers.containsString;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

@QuarkusTest
class DocsResourceTest {

    @Test
    void setupPageReturns200() {
        given()
                .redirects().follow(true)
                .when().get("/docs/setup")
                .then()
                .statusCode(200)
                .body(containsString("settings.xml"));
    }

    @Test
    void validationPageReturns200() {
        given()
                .redirects().follow(true)
                .when().get("/docs/validation")
                .then()
                .statusCode(200)
                .body(containsString("GPG"));
    }

    @Test
    void usagePageReturns200() {
        given()
                .redirects().follow(true)
                .when().get("/docs/usage")
                .then()
                .statusCode(200)
                .body(containsString("repository"))
                .body(containsString("settings.xml"))
                .body(containsString("pom.xml"))
                .body(containsString("build.gradle"));
    }
}
