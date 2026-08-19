package io.quarkus.subway.cli;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

@Command(name = "namespace", description = "Claim and verify a namespace",
        subcommands = {NamespaceCommand.Claim.class, NamespaceCommand.Verify.class,
                NamespaceCommand.List.class})
public class NamespaceCommand implements Runnable {

    @Override
    public void run() {
        new picocli.CommandLine(this).usage(System.out);
    }

    @Command(name = "claim", description = "Claim a group ID namespace")
    static class Claim implements Runnable {

        @Option(names = "--server", description = "Subway server URL (uses saved server if omitted)")
        String server;

        @Option(names = "--server-id", defaultValue = "subway", description = "Maven server ID for token lookup (default: subway)")
        String serverId;

        @Parameters(index = "0", description = "Group ID to claim (e.g. io.quarkus)")
        String groupId;

        // Visible for testing
        Path settingsPath;
        HttpClient httpClient;

        @Override
        public void run() {
            try {
                doClaim();
            } catch (Exception e) {
                String msg = e.getMessage();
                if (msg == null) {
                    msg = e.getClass().getName();
                }
                System.err.println("Error: " + msg);
                System.exit(1);
            }
        }

        void doClaim() throws Exception {
            if (settingsPath == null) {
                settingsPath = Path.of(System.getProperty("user.home"), ".m2", "settings.xml");
            }
            if (httpClient == null) {
                httpClient = HttpClient.newHttpClient();
            }

            String token = MavenSettings.readServerPassword(settingsPath, serverId);
            if (token == null) {
                throw new IOException("No token found for server '" + serverId + "' in " + settingsPath
                        + ". Run 'subway login' first.");
            }

            String resolvedServer = LoginCommand.resolveServer(server);
            String baseUrl = resolvedServer.endsWith("/")
                    ? resolvedServer.substring(0, resolvedServer.length() - 1) : resolvedServer;
            String body = "{\"groupId\":\"" + groupId.strip() + "\"}";

            HttpResponse<String> response = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/api/account/namespaces"))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + token)
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                String domain = LoginCommand.extractJsonString(response.body(), "domain");
                String verificationToken = LoginCommand.extractJsonString(response.body(), "verificationToken");
                String verified = LoginCommand.extractJsonString(response.body(), "verified");

                if ("true".equals(verified)) {
                    System.out.println("Namespace " + groupId + " is already verified.");
                } else {
                    System.out.println("Namespace " + groupId + " claimed successfully.");
                    System.out.println();
                    System.out.println("To verify ownership, add this DNS TXT record to " + domain + ":");
                    System.out.println();
                    System.out.println("  subway-verification=" + verificationToken);
                    System.out.println();
                    System.out.println("Then run: subway namespace verify " + groupId);
                }
            } else {
                String error = LoginCommand.extractJsonString(response.body(), "error");
                if (error != null) {
                    throw new IOException(error);
                }
                throw new IOException("Server returned " + response.statusCode() + ": " + response.body());
            }
        }
    }

    @Command(name = "verify", description = "Verify a claimed namespace via DNS")
    static class Verify implements Runnable {

        @Option(names = "--server", description = "Subway server URL (uses saved server if omitted)")
        String server;

        @Option(names = "--server-id", defaultValue = "subway", description = "Maven server ID for token lookup (default: subway)")
        String serverId;

        @Parameters(index = "0", description = "Group ID to verify (e.g. io.quarkus)")
        String groupId;

        // Visible for testing
        Path settingsPath;
        HttpClient httpClient;

        @Override
        public void run() {
            try {
                doVerify();
            } catch (Exception e) {
                String msg = e.getMessage();
                if (msg == null) {
                    msg = e.getClass().getName();
                }
                System.err.println("Error: " + msg);
                System.exit(1);
            }
        }

        void doVerify() throws Exception {
            if (settingsPath == null) {
                settingsPath = Path.of(System.getProperty("user.home"), ".m2", "settings.xml");
            }
            if (httpClient == null) {
                httpClient = HttpClient.newHttpClient();
            }

            String token = MavenSettings.readServerPassword(settingsPath, serverId);
            if (token == null) {
                throw new IOException("No token found for server '" + serverId + "' in " + settingsPath
                        + ". Run 'subway login' first.");
            }

            String resolvedServer = LoginCommand.resolveServer(server);
            String baseUrl = resolvedServer.endsWith("/")
                    ? resolvedServer.substring(0, resolvedServer.length() - 1) : resolvedServer;
            String body = "{\"groupId\":\"" + groupId.strip() + "\"}";

            HttpResponse<String> response = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/api/account/namespaces/verify"))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + token)
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                System.out.println("Namespace " + groupId + " verified successfully!");
            } else {
                String error = LoginCommand.extractJsonString(response.body(), "error");
                if (error != null) {
                    throw new IOException(error);
                }
                throw new IOException("Server returned " + response.statusCode() + ": " + response.body());
            }
        }
    }

    @Command(name = "list", description = "List your claimed namespaces")
    static class List implements Runnable {

        @Option(names = "--server", description = "Subway server URL (uses saved server if omitted)")
        String server;

        @Option(names = "--server-id", defaultValue = "subway", description = "Maven server ID for token lookup (default: subway)")
        String serverId;

        // Visible for testing
        Path settingsPath;
        HttpClient httpClient;

        @Override
        public void run() {
            try {
                doList();
            } catch (Exception e) {
                String msg = e.getMessage();
                if (msg == null) {
                    msg = e.getClass().getName();
                }
                System.err.println("Error: " + msg);
                System.exit(1);
            }
        }

        void doList() throws Exception {
            if (settingsPath == null) {
                settingsPath = Path.of(System.getProperty("user.home"), ".m2", "settings.xml");
            }
            if (httpClient == null) {
                httpClient = HttpClient.newHttpClient();
            }

            String token = MavenSettings.readServerPassword(settingsPath, serverId);
            if (token == null) {
                throw new IOException("No token found for server '" + serverId + "' in " + settingsPath
                        + ". Run 'subway login' first.");
            }

            String resolvedServer = LoginCommand.resolveServer(server);
            String baseUrl = resolvedServer.endsWith("/")
                    ? resolvedServer.substring(0, resolvedServer.length() - 1) : resolvedServer;

            HttpResponse<String> response = httpClient.send(
                    HttpRequest.newBuilder()
                            .uri(URI.create(baseUrl + "/api/account/namespaces"))
                            .header("Authorization", "Bearer " + token)
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                String body = response.body();
                if ("[]".equals(body.strip())) {
                    System.out.println("No namespaces claimed yet.");
                    return;
                }
                java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                        "\\{[^}]*\"groupId\":\"([^\"]+)\"[^}]*\"verified\":(true|false)[^}]*\\}");
                java.util.regex.Matcher m = p.matcher(body);
                System.out.println("Your namespaces:");
                while (m.find()) {
                    String gid = m.group(1);
                    boolean verified = "true".equals(m.group(2));
                    System.out.println("  " + gid + (verified ? " (verified)" : " (pending)"));
                }
            } else {
                String error = LoginCommand.extractJsonString(response.body(), "error");
                if (error != null) {
                    throw new IOException(error);
                }
                throw new IOException("Server returned " + response.statusCode() + ": " + response.body());
            }
        }
    }
}
