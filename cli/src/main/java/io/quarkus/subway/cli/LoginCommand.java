package io.quarkus.subway.cli;

import java.awt.Desktop;
import java.io.IOException;
import java.io.StringWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

@Command(name = "login", description = "Authenticate with a Subway server")
public class LoginCommand implements Runnable {

    @Option(names = "--server", description = "Subway server URL (saved after first login)")
    String server;

    @Option(names = "--replace", description = "Replace existing token")
    boolean replace;

    @Option(names = "--token-name", defaultValue = "MVN", description = "Name for the token (default: MVN)")
    String tokenName;

    @Option(names = "--server-id", defaultValue = "subway", description = "Maven server ID (default: subway)")
    String serverId;

    @Option(names = "--no-browser", description = "Don't open the browser automatically")
    boolean noBrowser;

    // Visible for testing
    Path settingsPath;
    HttpClient httpClient;

    @Override
    public void run() {
        try {
            doLogin();
        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg == null) {
                msg = e.getClass().getName();
            }
            System.err.println("Error: " + msg);
            System.exit(1);
        }
    }

    void doLogin() throws Exception {
        if (settingsPath == null) {
            settingsPath = Path.of(System.getProperty("user.home"), ".m2", "settings.xml");
        }
        if (httpClient == null) {
            httpClient = HttpClient.newHttpClient();
        }

        String resolvedServer = resolveServer(server);

        String existingToken = MavenSettings.readServerPassword(settingsPath, serverId);
        if (existingToken != null && !replace) {
            System.err.println("A token for server '" + serverId + "' already exists in " + settingsPath);
            System.err.println("Use --replace to replace it.");
            return;
        }

        String baseUrl = resolvedServer.endsWith("/")
                ? resolvedServer.substring(0, resolvedServer.length() - 1) : resolvedServer;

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
        String deviceCode = extractJsonString(responseBody, "deviceCode");
        String userCode = extractJsonString(responseBody, "userCode");
        String verificationUriComplete = extractJsonString(responseBody, "verificationUriComplete");
        int interval = extractJsonInt(responseBody, "interval", 5);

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
                    Runtime.getRuntime().exec(new String[]{"xdg-open", verificationUriComplete});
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
                String accessToken = extractJsonString(tokenResponse.body(), "accessToken");
                if (accessToken == null) {
                    throw new IOException("Server approved but returned no token: " + tokenResponse.body());
                }
                System.out.println(" approved!");
                System.out.println();

                MavenSettings.writeServerPassword(settingsPath, serverId, accessToken);
                SubwayConfig.saveServer(baseUrl);
                System.out.println("Token saved to " + settingsPath + " (server: " + serverId + ")");
                return;
            }

            String error = extractJsonString(tokenResponse.body(), "error");
            if ("authorization_pending".equals(error)) {
                continue;
            } else if ("expired_token".equals(error)) {
                System.out.println(" expired!");
                System.err.println("The code has expired. Please run 'subway login' again.");
                return;
            } else {
                throw new IOException("Token request failed: " + error);
            }
        }
    }

    static String extractJsonString(String json, String key) {
        String search = "\"" + key + "\":\"";
        int start = json.indexOf(search);
        if (start < 0) return null;
        start += search.length();
        int end = json.indexOf("\"", start);
        if (end < 0) return null;
        return json.substring(start, end);
    }

    static int extractJsonInt(String json, String key, int defaultValue) {
        String search = "\"" + key + "\":";
        int start = json.indexOf(search);
        if (start < 0) return defaultValue;
        start += search.length();
        int end = start;
        while (end < json.length() && Character.isDigit(json.charAt(end))) {
            end++;
        }
        if (end == start) return defaultValue;
        return Integer.parseInt(json.substring(start, end));
    }

    static String resolveServer(String explicit) throws IOException {
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        String saved = SubwayConfig.getServer();
        if (saved != null) {
            return saved;
        }
        throw new IOException("No server specified. Use --server or run 'subway login --server=...' first.");
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
