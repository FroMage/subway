package io.quarkus.subway;

import eu.maveniverse.maven.njord.shared.Session;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisherSupport;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStoreRequirements;
import eu.maveniverse.maven.njord.shared.store.ArtifactStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.quarkus.subway.client.CommitResult;
import io.quarkus.subway.client.ManifestEntry;
import io.quarkus.subway.client.SubwayClient;
import io.quarkus.subway.client.NegotiateResult;
import io.quarkus.subway.client.UploadEntry;

import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SubwayPublisher extends ArtifactStorePublisherSupport {

    private static final Logger log = LoggerFactory.getLogger(SubwayPublisher.class);

    private final SubwayPublisherConfig config;

    public SubwayPublisher(
            Session session,
            RepositorySystem repositorySystem,
            RemoteRepository targetRelease,
            ArtifactStoreRequirements requirements,
            SubwayPublisherConfig config) {
        super(session, repositorySystem,
                SubwayPublisherFactory.NAME, "Subway publisher with negotiate/upload/commit",
                targetRelease, null, targetRelease, null,
                requirements);
        this.config = config;
    }

    @Override
    protected void doPublish(ArtifactStore store) throws IOException {
        Map<String, byte[]> signatures = signArtifacts(store);
        List<ManifestEntry> manifest = buildManifest(store, signatures);
        String releaseId = store.name() + "-" + manifestHash(manifest);
        TerminalProgress progress = new TerminalProgress();

        try (SubwayClient client = new SubwayClient(config.serverTarget(), config.token())) {
            NegotiateResult result = client.negotiate(releaseId, manifest);
            Set<String> needed = result.neededPaths(manifest);
            progress.negotiating(releaseId, manifest.size(), needed.size());
            progress.negotiateDone();

            while (!needed.isEmpty()) {
                List<UploadEntry> entries = buildUploadEntries(store, needed, signatures);
                client.upload(releaseId, entries, progress::onFileUploaded);

                NegotiateResult retry = client.negotiate(releaseId, manifest);
                Set<String> stillNeeded = retry.neededPaths(manifest);
                if (stillNeeded.size() >= needed.size()) {
                    progress.uploadComplete(manifest.size());
                    throw new PublishFailedException(
                            "Upload made no progress: server still needs " + stillNeeded.size() + " artifacts");
                }
                needed = stillNeeded;
            }
            progress.uploadComplete(manifest.size());

            CommitResult commitResult = client.commit(releaseId, progress::onValidationProgress);
            if (!commitResult.success()) {
                progress.validationFailed();
                if (!commitResult.errors().isEmpty()) {
                    log.error("Subway: validation failed for release '{}':", releaseId);
                    for (String error : commitResult.errors()) {
                        log.error("  - {}", error);
                    }
                }
                throw new PublishFailedException(commitResult.message());
            }
            progress.validationDone();
        }

        long totalBytes = manifest.stream().mapToLong(ManifestEntry::size).sum();
        progress.published(releaseId, manifest.size(), totalBytes);
    }

    private Map<String, byte[]> signArtifacts(ArtifactStore store) throws IOException {
        Set<String> existingPaths = new HashSet<>();
        List<Artifact> toSign = new ArrayList<>();

        for (Artifact artifact : store.artifacts()) {
            existingPaths.add(artifactPath(artifact));
        }

        for (Artifact artifact : store.artifacts()) {
            String ext = artifact.getExtension();
            if (ext.endsWith(".asc") || ext.endsWith(".md5") || ext.endsWith(".sha1")
                    || ext.endsWith(".sha256") || ext.endsWith(".sha512")) {
                continue;
            }
            String sigPath = artifactPath(artifact) + ".asc";
            if (!existingPaths.contains(sigPath)) {
                toSign.add(artifact);
            }
        }

        if (toSign.isEmpty()) {
            return Map.of();
        }

        TerminalProgress progress = new TerminalProgress();
        progress.signing(toSign.size());

        ArtifactSigner signer = ArtifactSigner.create();
        Map<String, byte[]> signatures = new HashMap<>();
        int count = 0;

        for (Artifact artifact : toSign) {
            try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                byte[] content = is.readAllBytes();
                byte[] sig = signer.sign(content);
                String sigPath = artifactPath(artifact) + ".asc";
                signatures.put(sigPath, sig);
            }
            count++;
            progress.onFileSigned(artifactPath(artifact), count, toSign.size());
        }

        progress.signingDone(toSign.size());
        return signatures;
    }

    private List<ManifestEntry> buildManifest(ArtifactStore store, Map<String, byte[]> signatures)
            throws IOException {
        List<ManifestEntry> entries = new ArrayList<>();

        for (Artifact artifact : store.artifacts()) {
            try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                byte[] content = is.readAllBytes();
                entries.add(new ManifestEntry(
                        artifactPath(artifact), content.length, SubwayClient.sha256Hex(content)));
            }
        }

        for (Map.Entry<String, byte[]> sig : signatures.entrySet()) {
            entries.add(new ManifestEntry(
                    sig.getKey(), sig.getValue().length, SubwayClient.sha256Hex(sig.getValue())));
        }

        return entries;
    }

    private List<UploadEntry> buildUploadEntries(ArtifactStore store, Set<String> needed,
            Map<String, byte[]> signatures) throws IOException {
        List<UploadEntry> entries = new ArrayList<>();

        for (Artifact artifact : store.artifacts()) {
            String path = artifactPath(artifact);
            if (!needed.contains(path)) continue;
            try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                entries.add(new UploadEntry(path, is.readAllBytes()));
            }
        }

        for (Map.Entry<String, byte[]> sig : signatures.entrySet()) {
            if (needed.contains(sig.getKey())) {
                entries.add(new UploadEntry(sig.getKey(), sig.getValue()));
            }
        }

        return entries;
    }

    private static String manifestHash(List<ManifestEntry> manifest) {
        StringBuilder sb = new StringBuilder();
        manifest.stream()
                .map(e -> e.path() + ":" + e.sha256())
                .sorted()
                .forEach(s -> sb.append(s).append('\n'));
        return SubwayClient.sha256Hex(
                sb.toString().getBytes(StandardCharsets.UTF_8)).substring(0, 8);
    }

    private static final Pattern TIMESTAMPED_SNAPSHOT =
            Pattern.compile("(.*)-\\d{8}\\.\\d{6}-\\d+$");

    static String artifactPath(Artifact artifact) {
        String version = artifact.getVersion();
        Matcher m = TIMESTAMPED_SNAPSHOT.matcher(version);
        String dirVersion = m.matches() ? m.group(1) + "-SNAPSHOT" : version;

        StringBuilder sb = new StringBuilder();
        sb.append(artifact.getGroupId().replace('.', '/'));
        sb.append('/').append(artifact.getArtifactId());
        sb.append('/').append(dirVersion);
        sb.append('/').append(artifact.getArtifactId()).append('-').append(version);
        if (artifact.getClassifier() != null && !artifact.getClassifier().isEmpty()) {
            sb.append('-').append(artifact.getClassifier());
        }
        sb.append('.').append(artifact.getExtension());
        return sb.toString();
    }

}
