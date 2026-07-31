package rest;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

import jakarta.inject.Singleton;

@Singleton
public class UploadState {

    private final Map<String, Map<String, UploadResource.ManifestInfo>> manifests = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> received = new ConcurrentHashMap<>();
    private final Map<String, LongAdder> bytes = new ConcurrentHashMap<>();
    private final Map<String, Instant> startTimes = new ConcurrentHashMap<>();

    public Map<String, UploadResource.ManifestInfo> getManifest(String releaseId) {
        return manifests.get(releaseId);
    }

    public void putManifest(String releaseId, Map<String, UploadResource.ManifestInfo> manifest) {
        manifests.put(releaseId, manifest);
    }

    public Set<String> getReceived(String releaseId) {
        return received.getOrDefault(releaseId, Set.of());
    }

    public void recordReceived(String releaseId, String path, long fileBytes) {
        received.computeIfAbsent(releaseId, k -> ConcurrentHashMap.newKeySet())
                .add(path);
        bytes.computeIfAbsent(releaseId, k -> new LongAdder())
                .add(fileBytes);
    }

    public void recordStartTime(String releaseId) {
        startTimes.putIfAbsent(releaseId, Instant.now());
    }

    public long totalBytes(String releaseId) {
        return bytes.getOrDefault(releaseId, new LongAdder()).sum();
    }

    public Instant getStartTime(String releaseId) {
        return startTimes.getOrDefault(releaseId, Instant.now());
    }
}
