package io.quarkus.subway.client;

public record UploadEntry(String path, byte[] content) {
}
