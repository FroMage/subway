package io.quarkus.subway.cli;

import java.awt.Desktop;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

@Command(name = "setup", description = "Set up a project for publishing to Subway (login, GPG, config, namespace)")
public class SetupCommand implements Runnable {

    @Option(names = "--server", description = "Subway server URL (saved after login)")
    String server;

    @Option(names = "--server-id", defaultValue = "subway", description = "Maven server ID (default: subway)")
    String serverId;

    @Option(names = "--token-name", defaultValue = "MVN", description = "Name for the token (default: MVN)")
    String tokenName;

    @Option(names = "--replace-token", description = "Force obtaining a new token even if one exists")
    boolean replaceToken;

    @Option(names = "--no-browser", description = "Don't open the browser automatically")
    boolean noBrowser;

    @Option(names = "--gpg-fingerprint", description = "GPG key fingerprint (auto-detected if omitted)")
    String gpgFingerprint;

    // Visible for testing
    Path settingsPath;
    Path projectDir;
    HttpClient httpClient;

    @Override
    public void run() {
        try {
            doSetup();
        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg == null) {
                msg = e.getClass().getName();
            }
            System.err.println("Error: " + msg);
            System.exit(1);
        }
    }

    void doSetup() throws Exception {
        if (settingsPath == null) {
            settingsPath = Path.of(System.getProperty("user.home"), ".m2", "settings.xml");
        }
        if (projectDir == null) {
            projectDir = Path.of("").toAbsolutePath();
        }
        if (httpClient == null) {
            httpClient = HttpClient.newHttpClient();
        }

        // Step 1: Login if needed
        String baseUrl = stepLogin();

        // Step 2: GPG key registration (best-effort)
        stepGpg(baseUrl);

        // Step 3: Set up .mvn/ project files
        stepProjectConfig(baseUrl);

        // Step 4: Claim namespace from pom.xml groupId
        stepNamespace(baseUrl);

        System.out.println();
        System.out.println("Setup complete! Publish with: mvn deploy");
    }

    private String stepLogin() throws Exception {
        System.out.println("=== Step 1: Authentication ===");

        String baseUrl;
        if (server != null && !server.isBlank()) {
            baseUrl = server.endsWith("/") ? server.substring(0, server.length() - 1) : server;
        } else {
            String saved = SubwayConfig.getServer();
            if (saved != null) {
                baseUrl = saved;
            } else {
                throw new IOException("No server specified. Use --server to provide the Subway server URL.");
            }
        }

        String existingToken = MavenSettings.readServerPassword(settingsPath, serverId);
        if (existingToken != null && !replaceToken) {
            System.out.println("Already authenticated (token found in " + settingsPath + ")");
            SubwayConfig.saveServer(baseUrl);
            return baseUrl;
        }

        if (existingToken != null) {
            System.out.println("Replacing existing token...");
        }

        System.out.println("No token found. Starting device login...");

        String codeBody = "{\"tokenName\":\"" + escapeJson(tokenName) + "\"}";
        HttpResponse<String> codeResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/device/code"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(codeBody))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        if (codeResponse.statusCode() != 200) {
            throw new IOException("Failed to request device code: " + codeResponse.body());
        }

        String responseBody = codeResponse.body();
        String deviceCode = LoginCommand.extractJsonString(responseBody, "deviceCode");
        String userCode = LoginCommand.extractJsonString(responseBody, "userCode");
        String verificationUriComplete = LoginCommand.extractJsonString(responseBody, "verificationUriComplete");
        int interval = LoginCommand.extractJsonInt(responseBody, "interval", 5);

        if (deviceCode == null || userCode == null || verificationUriComplete == null) {
            throw new IOException("Unexpected response from server: " + responseBody);
        }

        System.out.println();
        System.out.println("  Open this URL in your browser:");
        System.out.println("  " + verificationUriComplete);
        System.out.println();
        System.out.println("  And enter code: " + userCode);
        System.out.println();

        if (!noBrowser) {
            try {
                if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    Desktop.getDesktop().browse(URI.create(verificationUriComplete));
                } else {
                    Runtime.getRuntime().exec(new String[] { "xdg-open", verificationUriComplete });
                }
            } catch (Exception e) {
                System.out.println("  (Could not open browser automatically)");
            }
        }

        System.out.print("Waiting for approval...");
        String tokenBody = "{\"deviceCode\":\"" + escapeJson(deviceCode) + "\"}";

        while (true) {
            Thread.sleep(interval * 1000L);
            System.out.print(".");

            HttpResponse<String> tokenResponse = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/api/device/token"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(tokenBody))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            if (tokenResponse.statusCode() == 200) {
                String accessToken = LoginCommand.extractJsonString(tokenResponse.body(), "accessToken");
                if (accessToken == null) {
                    throw new IOException("Server approved but returned no token: " + tokenResponse.body());
                }
                System.out.println(" approved!");
                MavenSettings.writeServerPassword(settingsPath, serverId, accessToken);
                SubwayConfig.saveServer(baseUrl);
                System.out.println("Token saved to " + settingsPath);
                return baseUrl;
            }

            String error = LoginCommand.extractJsonString(tokenResponse.body(), "error");
            if ("authorization_pending".equals(error)) {
                continue;
            } else if ("expired_token".equals(error)) {
                throw new IOException("The code has expired. Please run setup again.");
            } else {
                throw new IOException("Token request failed: " + error);
            }
        }
    }

    private void stepGpg(String baseUrl) {
        System.out.println();
        System.out.println("=== Step 2: GPG Key ===");

        try {
            String fp = gpgFingerprint;
            if (fp == null) {
                var fingerprints = GpgCommand.listSecretKeyFingerprints();
                if (fingerprints.isEmpty()) {
                    System.out.println("No GPG keys found in keyring. Skipping GPG setup.");
                    System.out.println("  Generate one later with: gpg --gen-key");
                    System.out.println("  Then register it with: subway gpg");
                    return;
                }
                fp = fingerprints.get(0);
                System.out.println("Auto-detected GPG key: " + fp);
            }

            fp = fp.strip().toUpperCase().replaceAll("\\s+", "");
            String token = MavenSettings.readServerPassword(settingsPath, serverId);
            String body = "{\"fingerprint\":\"" + fp + "\"}";

            HttpResponse<String> response = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/api/account/gpg-keys"))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + token)
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                String keyId = LoginCommand.extractJsonString(response.body(), "keyId");
                System.out.println("GPG key registered (key ID: " + keyId + ")");
            } else {
                String error = LoginCommand.extractJsonString(response.body(), "error");
                System.out.println("GPG registration skipped: " + (error != null ? error : response.body()));
            }
        } catch (Exception e) {
            System.out.println("GPG registration skipped: " + e.getMessage());
        }
    }

    private void stepProjectConfig(String baseUrl) throws IOException {
        System.out.println();
        System.out.println("=== Step 3: Project Configuration ===");

        Path mvnDir = projectDir.resolve(".mvn");

        setupExtensionsXml(mvnDir);
        setupMavenConfig(mvnDir, baseUrl);
    }

    void setupExtensionsXml(Path mvnDir) throws IOException {
        Path extensionsFile = mvnDir.resolve("extensions.xml");
        String extensionGav = "subway-njord-extension";

        if (Files.isRegularFile(extensionsFile)) {
            String content = Files.readString(extensionsFile);
            if (content.contains(extensionGav)) {
                System.out.println(".mvn/extensions.xml already has the Subway extension");
                return;
            }
            String entry = "    <extension>\n"
                    + "        <groupId>io.quarkus.subway</groupId>\n"
                    + "        <artifactId>subway-njord-extension</artifactId>\n"
                    + "        <version>1.0.0-SNAPSHOT</version>\n"
                    + "    </extension>\n"
                    + "</extensions>";
            content = content.replace("</extensions>", entry);
            Files.writeString(extensionsFile, content);
            System.out.println(".mvn/extensions.xml updated with Subway extension");
        } else {
            Files.createDirectories(mvnDir);
            String content = "<extensions>\n"
                    + "    <extension>\n"
                    + "        <groupId>io.quarkus.subway</groupId>\n"
                    + "        <artifactId>subway-njord-extension</artifactId>\n"
                    + "        <version>1.0.0-SNAPSHOT</version>\n"
                    + "    </extension>\n"
                    + "</extensions>\n";
            Files.writeString(extensionsFile, content);
            System.out.println(".mvn/extensions.xml created with Subway extension");
        }
    }

    void setupMavenConfig(Path mvnDir, String baseUrl) throws IOException {
        Path configFile = mvnDir.resolve("maven.config");
        String serverTarget = extractServerTarget(baseUrl);

        if (Files.isRegularFile(configFile)) {
            String content = Files.readString(configFile);
            if (content.contains("njord.publisher=subway")) {
                System.out.println(".mvn/maven.config already has Njord/Subway properties");
                return;
            }
            String njordProps = "\n-Dnjord.releaseUrl=njord:\n"
                    + "-Dnjord.snapshotUrl=njord:\n"
                    + "-Dnjord.autoPublish=true\n"
                    + "-Dnjord.publisher=subway\n"
                    + "-Dnjord.publisher.subway.serverTarget=" + serverTarget + "\n";
            Files.writeString(configFile, content + njordProps);
            System.out.println(".mvn/maven.config updated with Njord/Subway properties");
        } else {
            Files.createDirectories(mvnDir);
            String content = "-Dnjord.releaseUrl=njord:\n"
                    + "-Dnjord.snapshotUrl=njord:\n"
                    + "-Dnjord.autoPublish=true\n"
                    + "-Dnjord.publisher=subway\n"
                    + "-Dnjord.publisher.subway.serverTarget=" + serverTarget + "\n";
            Files.writeString(configFile, content);
            System.out.println(".mvn/maven.config created with Njord/Subway properties");
        }
    }

    static String extractServerTarget(String serverUrl) {
        try {
            URI uri = URI.create(serverUrl);
            String host = uri.getHost();
            int port = uri.getPort();
            if (port > 0) {
                return host + ":" + port;
            }
            if ("https".equals(uri.getScheme())) {
                return host + ":443";
            }
            return host + ":80";
        } catch (Exception e) {
            return serverUrl.replaceAll("^https?://", "");
        }
    }

    private void stepNamespace(String baseUrl) throws Exception {
        System.out.println();
        System.out.println("=== Step 4: Namespace ===");

        Path pomFile = projectDir.resolve("pom.xml");
        if (!Files.isRegularFile(pomFile)) {
            System.out.println("No pom.xml found in " + projectDir + ". Skipping namespace setup.");
            return;
        }

        String pomContent = Files.readString(pomFile);
        String groupId = extractGroupId(pomContent);
        if (groupId == null) {
            System.out.println("Could not determine groupId from pom.xml. Skipping namespace setup.");
            return;
        }

        System.out.println("Detected groupId: " + groupId);

        String token = MavenSettings.readServerPassword(settingsPath, serverId);
        String body = "{\"groupId\":\"" + groupId + "\"}";

        HttpResponse<String> claimResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/account/namespaces"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + token)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        if (claimResponse.statusCode() != 200) {
            String error = LoginCommand.extractJsonString(claimResponse.body(), "error");
            System.out.println("Namespace claim failed: " + (error != null ? error : claimResponse.body()));
            return;
        }

        String verified = LoginCommand.extractJsonString(claimResponse.body(), "verified");
        if ("true".equals(verified)) {
            System.out.println("Namespace " + groupId + " is already verified.");
            return;
        }

        System.out.println("Namespace " + groupId + " claimed.");

        // Try mock DNS + verify (succeeds in DEV/TEST mode, fails gracefully in prod)
        HttpResponse<String> mockResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/account/namespaces/mock-dns"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + token)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        if (mockResponse.statusCode() != 200) {
            // Not in dev mode — tell user to verify manually
            String domain = LoginCommand.extractJsonString(claimResponse.body(), "domain");
            String verificationToken = LoginCommand.extractJsonString(claimResponse.body(), "verificationToken");
            System.out.println();
            System.out.println("To verify ownership, add this DNS TXT record to " + domain + ":");
            System.out.println("  subway-verification=" + verificationToken);
            System.out.println();
            System.out.println("Then run: subway namespace verify " + groupId);
            return;
        }

        // Mock succeeded — now verify
        HttpResponse<String> verifyResponse = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/account/namespaces/verify"))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + token)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        if (verifyResponse.statusCode() == 200) {
            System.out.println("Namespace " + groupId + " verified (dev mode — DNS mocked).");
        } else {
            String error = LoginCommand.extractJsonString(verifyResponse.body(), "error");
            System.out.println("Namespace verification failed: " + (error != null ? error : verifyResponse.body()));
        }
    }

    static String extractGroupId(String pomContent) {
        // Remove parent block to avoid matching parent's groupId first
        String withoutParent = pomContent.replaceAll("(?s)<parent>.*?</parent>", "");
        // Remove nested blocks that might contain groupId
        String cleaned = withoutParent.replaceAll("(?s)<dependencies>.*?</dependencies>", "");
        cleaned = cleaned.replaceAll("(?s)<plugins>.*?</plugins>", "");
        cleaned = cleaned.replaceAll("(?s)<profiles>.*?</profiles>", "");

        Matcher m = Pattern.compile("<groupId>([^<]+)</groupId>").matcher(cleaned);
        if (m.find()) {
            return m.group(1).trim();
        }

        // Fall back to parent groupId
        Matcher pm = Pattern.compile("(?s)<parent>.*?<groupId>([^<]+)</groupId>.*?</parent>").matcher(pomContent);
        if (pm.find()) {
            return pm.group(1).trim();
        }

        return null;
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
