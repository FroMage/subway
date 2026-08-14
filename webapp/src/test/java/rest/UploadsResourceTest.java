package rest;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.not;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;

import org.hibernate.engine.jdbc.proxy.BlobProxy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.quarkiverse.renarde.oidc.test.MockGoogleOidc;
import io.quarkiverse.renarde.oidc.test.RenardeCookieFilter;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import model.ModuleMetadata;
import model.StagingFile;
import model.StagingRepository;
import model.User;

@MockGoogleOidc
@QuarkusTest
class UploadsResourceTest {

    private static final String RELEASE_ID = "test-browse-release";
    private static final String POM_PATH = "io/quarkus/test/browse/1.0/browse-1.0.pom";
    private static final String JAR_PATH = "io/quarkus/test/browse/1.0/browse-1.0.jar";
    private static final String SHA1_PATH = "io/quarkus/test/browse/1.0/browse-1.0.pom.sha1";
    private static final byte[] POM_CONTENT = "<project/>".getBytes(StandardCharsets.UTF_8);
    private static final byte[] JAR_CONTENT = new byte[] { 1, 2, 3, 4 };
    private static final byte[] SHA1_CONTENT = "abc123".getBytes(StandardCharsets.UTF_8);

    private static volatile long uploadId;
    private static volatile long moduleId;

    private RenardeCookieFilter cookieFilter;

    @BeforeEach
    void setup() {
        cookieFilter = new RenardeCookieFilter();
        follow("/_renarde/security/login-google", cookieFilter);

        if (uploadId == 0) {
            QuarkusTransaction.requiringNew().run(() -> {
                User user = User.find("email", "google@example.com").firstResult();

                StagingRepository existing = StagingRepository.findByReleaseId(RELEASE_ID);
                if (existing != null) {
                    uploadId = existing.id;
                    return;
                }

                StagingRepository repo = new StagingRepository();
                repo.user = user;
                repo.releaseId = RELEASE_ID;
                repo.createdAt = LocalDateTime.now();
                repo.status = StagingRepository.StagingStatus.DEPLOYED;
                repo.deployedAt = LocalDateTime.now();
                repo.originIp = "127.0.0.1";
                repo.persist();
                uploadId = repo.id;

                createFile(repo, POM_PATH, POM_CONTENT);
                createFile(repo, JAR_PATH, JAR_CONTENT);
                createFile(repo, SHA1_PATH, SHA1_CONTENT);

                ModuleMetadata meta = new ModuleMetadata();
                meta.stagingRepository = repo;
                meta.groupId = "io.quarkus.test";
                meta.artifactId = "browse";
                meta.version = "1.0";
                meta.packaging = "jar";
                meta.name = "Test Browse Module";
                meta.description = "A test module";
                meta.parentGroupId = "io.quarkus";
                meta.parentArtifactId = "quarkus-parent";
                meta.parentVersion = "1.0";
                meta.javaVersion = "17";
                meta.scmUrl = "https://github.com/test/browse";
                meta.resolutionSuccessful = true;
                meta.dependenciesJson = "[{\"groupId\":\"io.quarkus\",\"artifactId\":\"quarkus-core\","
                        + "\"version\":\"3.0.0\",\"type\":\"jar\",\"scope\":\"compile\","
                        + "\"classifier\":null,\"optional\":false}]";
                meta.licensesJson = "[{\"name\":\"Apache-2.0\",\"url\":\"https://www.apache.org/licenses/LICENSE-2.0\"}]";
                meta.persist();
                moduleId = meta.id;
            });
        }
    }

    @Test
    void browseRootShowsTopLevelDirectory() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId)
                .then()
                .statusCode(200)
                .body(containsString("io/</a>"))
                .body(containsString(RELEASE_ID));
    }

    @Test
    void browseSubdirectoryShowsFiles() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/io/quarkus/test/browse/1.0")
                .then()
                .statusCode(200)
                .body(containsString("browse-1.0.pom"))
                .body(containsString("browse-1.0.jar"))
                .body(containsString("browse-1.0.pom.sha1"));
    }

    @Test
    void browseShowsBreadcrumbs() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/io/quarkus")
                .then()
                .statusCode(200)
                .body(containsString("breadcrumb"))
                .body(containsString(">io</a>"))
                .body(containsString("breadcrumb-item active"));
    }

    @Test
    void browseDirectoryShowsDownloadButtonsForFiles() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/io/quarkus/test/browse/1.0")
                .then()
                .statusCode(200)
                .body(containsString("/raw/" + POM_PATH))
                .body(containsString("Download"));
    }

    @Test
    void textFilesLinkToViewAndBinaryFilesLinkToRaw() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/io/quarkus/test/browse/1.0")
                .then()
                .statusCode(200)
                .body(containsString("/view/" + POM_PATH))
                .body(containsString("/raw/" + JAR_PATH))
                .body(not(containsString("/view/" + JAR_PATH)));
    }

    @Test
    void viewTextFileShowsContent() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/view/" + POM_PATH)
                .then()
                .statusCode(200)
                .body(containsString("browse-1.0.pom"))
                .body(containsString("&lt;project/&gt;"))
                .body(containsString("Download"))
                .body(not(containsString("Binary file")));
    }

    @Test
    void viewBinaryFileShowsBinaryMessage() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/view/" + JAR_PATH)
                .then()
                .statusCode(200)
                .body(containsString("browse-1.0.jar"))
                .body(containsString("Binary file"))
                .body(containsString("Download"));
    }

    @Test
    void viewFileShowsBreadcrumbs() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/view/" + POM_PATH)
                .then()
                .statusCode(200)
                .body(containsString("breadcrumb"))
                .body(containsString(">Files</a>"))
                .body(containsString(">browse-1.0.pom<"));
    }

    @Test
    void downloadFileReturnsContentWithProperHeaders() {
        byte[] body = given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/raw/" + POM_PATH)
                .then()
                .statusCode(200)
                .header("Content-Disposition", containsString("browse-1.0.pom"))
                .header("Content-Type", containsString("application/octet-stream"))
                .extract().body().asByteArray();

        assertThat(body).isEqualTo(POM_CONTENT);
    }

    @Test
    void downloadBinaryFileReturnsRawBytes() {
        byte[] body = given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/raw/" + JAR_PATH)
                .then()
                .statusCode(200)
                .header("Content-Disposition", containsString("browse-1.0.jar"))
                .extract().body().asByteArray();

        assertThat(body).isEqualTo(JAR_CONTENT);
    }

    @Test
    void detailPageShowsModuleListing() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId)
                .then()
                .statusCode(200)
                .body(containsString("Modules"))
                .body(containsString("io.quarkus.test"))
                .body(containsString("browse"))
                .body(containsString("1.0"))
                .body(containsString("/module/" + moduleId));
    }

    @Test
    void moduleDetailShowsMetadata() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/module/" + moduleId)
                .then()
                .statusCode(200)
                .body(containsString("io.quarkus.test"))
                .body(containsString("browse"))
                .body(containsString("1.0"))
                .body(containsString("Test Browse Module"))
                .body(containsString("A test module"))
                .body(containsString("quarkus-parent"))
                .body(containsString("Java Version"))
                .body(containsString("17"));
    }

    @Test
    void moduleDetailShowsDependencies() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/module/" + moduleId)
                .then()
                .statusCode(200)
                .body(containsString("Dependencies"))
                .body(containsString("quarkus-core"))
                .body(containsString("3.0.0"))
                .body(containsString("mvnrepository.com/artifact/io.quarkus/quarkus-core/3.0.0"))
                .body(containsString("central.sonatype.com/artifact/io.quarkus/quarkus-core/3.0.0"))
                .body(containsString("repo1.maven.org/maven2/io/quarkus/quarkus-core/3.0.0/"));
    }

    @Test
    void moduleDetailShowsLicenses() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/module/" + moduleId)
                .then()
                .statusCode(200)
                .body(containsString("Licenses"))
                .body(containsString("Apache-2.0"));
    }

    @Test
    void moduleDetailShowsScmLink() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/module/" + moduleId)
                .then()
                .statusCode(200)
                .body(containsString("https://github.com/test/browse"));
    }

    @Test
    void moduleDetailShowsPublishedFiles() {
        given()
                .filter(cookieFilter)
                .get("/uploads/" + uploadId + "/module/" + moduleId)
                .then()
                .statusCode(200)
                .body(containsString("Published Files"))
                .body(containsString("browse-1.0.pom"))
                .body(containsString("browse-1.0.jar"))
                .body(containsString("Download"))
                .body(containsString("/uploads/" + uploadId + "/io/quarkus/test/browse/1.0"))
                .body(containsString("Browse folder"));
    }

    @Test
    void failedUploadShowsErrorsOnDetailPage() {
        long failedId = QuarkusTransaction.requiringNew().call(() -> {
            User user = User.find("email", "google@example.com").firstResult();

            StagingRepository repo = new StagingRepository();
            repo.user = user;
            repo.releaseId = "test-failed-release";
            repo.createdAt = LocalDateTime.now();
            repo.status = StagingRepository.StagingStatus.FAILED;
            repo.originIp = "127.0.0.1";
            repo.errorsJson = "[\"Failed to resolve POM test.pom\",\"dep:missing:1.0 not available\"]";
            repo.persist();

            createFile(repo, "io/test/fail/1.0/fail-1.0.pom", "<project/>".getBytes(StandardCharsets.UTF_8));
            return repo.id;
        });

        given()
                .filter(cookieFilter)
                .get("/uploads/" + failedId)
                .then()
                .statusCode(200)
                .body(containsString("FAILED"))
                .body(containsString("bg-danger"))
                .body(containsString("Validation Errors"))
                .body(containsString("Failed to resolve POM test.pom"))
                .body(containsString("dep:missing:1.0 not available"));
    }

    @Test
    void uploadListShowsUpload() {
        given()
                .filter(cookieFilter)
                .get("/uploads/list")
                .then()
                .statusCode(200)
                .body(containsString(RELEASE_ID));
    }

    private void createFile(StagingRepository repo, String path, byte[] content) {
        StagingFile file = new StagingFile();
        file.stagingRepository = repo;
        file.path = path;
        file.size = content.length;
        file.sha256 = sha256(content);
        file.content = BlobProxy.generateProxy(content);
        file.receivedAt = LocalDateTime.now();
        file.persist();
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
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
