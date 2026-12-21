package io.quarkus.subway;

import eu.maveniverse.maven.njord.shared.Session;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisher;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStorePublisherFactorySupport;
import eu.maveniverse.maven.njord.shared.publisher.ArtifactStoreRequirements;

import java.util.Collections;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;

import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.repository.RemoteRepository;

@Singleton
@Named(SubwayPublisherFactory.NAME)
public class SubwayPublisherFactory extends ArtifactStorePublisherFactorySupport {

    public static final String NAME = "subway";

    @Inject
    public SubwayPublisherFactory(RepositorySystem repositorySystem) {
        super(repositorySystem, Collections.emptyMap());
    }

    @Override
    protected ArtifactStorePublisher doCreate(Session session) {
        SubwayPublisherConfig config = new SubwayPublisherConfig(session.config());

        if (config.serverTarget() == null) {
            return null;
        }

        RemoteRepository target = new RemoteRepository.Builder(
                "subway", "default", config.serverTarget())
                .build();

        return new SubwayPublisher(
                session,
                repositorySystem,
                target,
                ArtifactStoreRequirements.NONE,
                config);
    }
}
