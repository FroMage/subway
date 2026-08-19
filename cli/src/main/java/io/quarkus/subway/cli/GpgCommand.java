package io.quarkus.subway.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

@Command(name = "gpg", description = "Register a GPG key with the Subway server")
public class GpgCommand implements Runnable {

    @Option(names = "--server", description = "Subway server URL (uses saved server if omitted)")
    String server;

    @Option(names = "--server-id", defaultValue = "subway", description = "Maven server ID for token lookup (default: subway)")
    String serverId;

    @Parameters(index = "0", arity = "0..1", description = "GPG key fingerprint (auto-detected if omitted)")
    String fingerprint;

    // Visible for testing
    Path settingsPath;
    HttpClient httpClient;

    @Override
    public void run() {
        try {
            doGpg();
        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg == null) {
                msg = e.getClass().getName();
            }
            System.err.println("Error: " + msg);
            System.exit(1);
        }
    }

    void doGpg() throws Exception {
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

        String fp = fingerprint;
        if (fp == null) {
            fp = detectGpgFingerprint();
        }

        fp = fp.strip().toUpperCase().replaceAll("\\s+", "");
        System.out.println("Registering GPG key: " + fp);

        String resolvedServer = LoginCommand.resolveServer(server);
        String baseUrl = resolvedServer.endsWith("/")
                ? resolvedServer.substring(0, resolvedServer.length() - 1) : resolvedServer;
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
            String regFingerprint = LoginCommand.extractJsonString(response.body(), "fingerprint");
            System.out.println("GPG key registered successfully.");
            System.out.println("  Fingerprint: " + regFingerprint);
            System.out.println("  Key ID: " + keyId);
        } else {
            String error = LoginCommand.extractJsonString(response.body(), "error");
            if (error != null) {
                throw new IOException(error);
            }
            throw new IOException("Server returned " + response.statusCode() + ": " + response.body());
        }
    }

    static String detectGpgFingerprint() throws IOException {
        List<String> fingerprints = listSecretKeyFingerprints();
        if (fingerprints.isEmpty()) {
            throw new IOException("No GPG secret keys found. Generate one with 'gpg --gen-key' "
                    + "or specify a fingerprint: subway gpg FINGERPRINT");
        }

        String defaultKey = readDefaultKeyFromGpgConf();
        if (defaultKey != null) {
            String defaultKeyUpper = defaultKey.toUpperCase();
            for (String fp : fingerprints) {
                if (fp.equals(defaultKeyUpper) || fp.endsWith(defaultKeyUpper)) {
                    System.out.println("Using default GPG key from gpg.conf: " + fp);
                    return fp;
                }
            }
        }

        if (fingerprints.size() == 1) {
            System.out.println("Auto-detected GPG key: " + fingerprints.get(0));
            return fingerprints.get(0);
        }
        System.out.println("Multiple GPG keys found:");
        for (int i = 0; i < fingerprints.size(); i++) {
            System.out.println("  " + (i + 1) + ") " + fingerprints.get(i));
        }
        System.out.println("Using first key. To use a different key, specify it explicitly:");
        System.out.println("  subway gpg " + fingerprints.get(1));
        return fingerprints.get(0);
    }

    static String readDefaultKeyFromGpgConf() {
        try {
            Path gpgConf = Path.of(System.getProperty("user.home"), ".gnupg", "gpg.conf");
            if (!Files.isRegularFile(gpgConf)) {
                return null;
            }
            for (String line : Files.readAllLines(gpgConf)) {
                String trimmed = line.strip();
                if (trimmed.startsWith("#") || trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.startsWith("default-key")) {
                    String value = trimmed.substring("default-key".length()).strip();
                    if (!value.isEmpty()) {
                        return value.replaceAll("\\s+", "");
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    static List<String> listSecretKeyFingerprints() throws IOException {
        ProcessBuilder pb = new ProcessBuilder("gpg", "--list-secret-keys", "--with-colons");
        pb.redirectErrorStream(true);
        Process proc = pb.start();

        List<String> fingerprints = new ArrayList<>();
        Pattern fpPattern = Pattern.compile("^fpr:+:([0-9A-F]{40,}):", Pattern.CASE_INSENSITIVE);

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher m = fpPattern.matcher(line);
                if (m.find()) {
                    fingerprints.add(m.group(1).toUpperCase());
                }
            }
        }

        try {
            proc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return fingerprints;
    }
}
