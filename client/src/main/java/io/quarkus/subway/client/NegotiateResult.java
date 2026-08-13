package io.quarkus.subway.client;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public record NegotiateResult(boolean needAll, List<String> needed, int alreadyHave) {

    public Set<String> neededPaths(List<ManifestEntry> manifest) {
        if (needAll) {
            Set<String> all = new HashSet<>();
            for (ManifestEntry e : manifest) {
                all.add(e.path());
            }
            return all;
        }
        return new HashSet<>(needed);
    }
}
