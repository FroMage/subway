package io.quarkus.subway.client;

@FunctionalInterface
public interface CommitProgressListener {

    void onProgress(String phase, int current, int total, String name);
}
