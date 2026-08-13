package io.quarkus.subway.client;

public record ManifestEntry(String path, long size, String sha256) {

    public static ManifestEntry of(String path, byte[] content) {
        return new ManifestEntry(path, content.length, SubwayClient.sha256Hex(content));
    }
}
