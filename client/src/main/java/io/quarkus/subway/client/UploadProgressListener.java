package io.quarkus.subway.client;

@FunctionalInterface
public interface UploadProgressListener {

    void onFileUploaded(String path, long size, int current, int total);
}
