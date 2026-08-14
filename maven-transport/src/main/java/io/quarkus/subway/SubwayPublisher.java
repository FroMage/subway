package io.quarkus.subway;

import eu.maveniverse.maven.njord.shared.Session;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisherSupport;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStoreRequirements;
import eu.maveniverse.maven.njord.shared.store.ArtifactStore;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import io.quarkus.subway.client.CommitResult;
import io.quarkus.subway.client.ManifestEntry;
import io.quarkus.subway.client.SubwayClient;
import io.quarkus.subway.client.NegotiateResult;
import io.quarkus.subway.client.UploadEntry;

import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.metadata.Metadata;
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
        String releaseId = store.name();
        List<ManifestEntry> manifest = buildManifest(store);
        TerminalProgress progress = new TerminalProgress();

        try (SubwayClient client = new SubwayClient(config.serverTarget(), config.token())) {
            NegotiateResult result = client.negotiate(releaseId, manifest);
            Set<String> needed = result.neededPaths(manifest);
            progress.negotiating(releaseId, manifest.size(), needed.size());
            progress.negotiateDone();

            while (!needed.isEmpty()) {
                List<UploadEntry> entries = buildUploadEntries(store, needed);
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

    private List<ManifestEntry> buildManifest(ArtifactStore store) throws IOException {
        List<ManifestEntry> entries = new ArrayList<>();

        for (Artifact artifact : store.artifacts()) {
            try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                byte[] content = is.readAllBytes();
                entries.add(new ManifestEntry(
                        artifactPath(artifact), content.length, SubwayClient.sha256Hex(content)));
            }
        }

        for (Metadata metadata : store.metadata()) {
            try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                byte[] content = is.readAllBytes();
                entries.add(new ManifestEntry(
                        metadataPath(metadata), content.length, SubwayClient.sha256Hex(content)));
            }
        }

        return entries;
    }

    private List<UploadEntry> buildUploadEntries(ArtifactStore store, Set<String> needed)
            throws IOException {
        List<UploadEntry> entries = new ArrayList<>();

        for (Artifact artifact : store.artifacts()) {
            String path = artifactPath(artifact);
            if (!needed.contains(path)) continue;
            try (InputStream is = store.artifactContent(artifact).orElseThrow()) {
                entries.add(new UploadEntry(path, is.readAllBytes()));
            }
        }

        for (Metadata metadata : store.metadata()) {
            String path = metadataPath(metadata);
            if (!needed.contains(path)) continue;
            try (InputStream is = store.metadataContent(metadata).orElseThrow()) {
                entries.add(new UploadEntry(path, is.readAllBytes()));
            }
        }

        return entries;
    }

    static String artifactPath(Artifact artifact) {
        StringBuilder sb = new StringBuilder();
        sb.append(artifact.getGroupId().replace('.', '/'));
        sb.append('/').append(artifact.getArtifactId());
        sb.append('/').append(artifact.getVersion());
        sb.append('/').append(artifact.getArtifactId()).append('-').append(artifact.getVersion());
        if (artifact.getClassifier() != null && !artifact.getClassifier().isEmpty()) {
            sb.append('-').append(artifact.getClassifier());
        }
        sb.append('.').append(artifact.getExtension());
        return sb.toString();
    }

    static String metadataPath(Metadata metadata) {
        StringBuilder sb = new StringBuilder();
        sb.append(metadata.getGroupId().replace('.', '/'));
        if (metadata.getArtifactId() != null && !metadata.getArtifactId().isEmpty()) {
            sb.append('/').append(metadata.getArtifactId());
            if (metadata.getVersion() != null && !metadata.getVersion().isEmpty()) {
                sb.append('/').append(metadata.getVersion());
            }
        }
        sb.append('/').append(metadata.getType());
        return sb.toString();
    }
}
