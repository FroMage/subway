package model;

import java.util.List;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import io.quarkus.hibernate.orm.panache.PanacheEntity;

@Table(name = "module_metadata")
@Entity
public class ModuleMetadata extends PanacheEntity {

    @ManyToOne(optional = false)
    @JoinColumn(name = "staging_repository_id")
    public StagingRepository stagingRepository;

    public String groupId;
    public String artifactId;
    public String version;
    public String packaging;

    public String name;
    @Column(columnDefinition = "text")
    public String description;

    public String parentGroupId;
    public String parentArtifactId;
    public String parentVersion;

    @Column(columnDefinition = "text")
    public String dependenciesJson;

    @Column(columnDefinition = "text")
    public String managedDependenciesJson;

    @Column(columnDefinition = "text")
    public String licensesJson;

    public String url;

    @Column(columnDefinition = "text")
    public String developersJson;

    public String javaVersion;

    public String scmUrl;

    public boolean resolutionSuccessful;

    public static List<ModuleMetadata> findByRepository(StagingRepository repo) {
        return find("stagingRepository = ?1 order by groupId, artifactId, version", repo).list();
    }

    public static List<ModuleMetadata> findPublished() {
        return find("stagingRepository.status = ?1 order by groupId, artifactId, version",
                StagingRepository.StagingStatus.PUBLISHED).list();
    }

    public static long countPublished() {
        return count("stagingRepository.status = ?1",
                StagingRepository.StagingStatus.PUBLISHED);
    }

    public static List<ModuleMetadata> findRecentPublished(int limit) {
        return find("stagingRepository.status = ?1 order by stagingRepository.deployedAt desc",
                StagingRepository.StagingStatus.PUBLISHED).page(0, limit).list();
    }

    public static List<ModuleMetadata> searchPublished(String query) {
        String pattern = "%" + query.toLowerCase() + "%";
        return find("stagingRepository.status = ?1 and (lower(groupId) like ?2 or lower(artifactId) like ?2) order by groupId, artifactId, version",
                StagingRepository.StagingStatus.PUBLISHED, pattern).list();
    }

    public static ModuleMetadata findPublishedByGav(String groupId, String artifactId, String version) {
        return find("stagingRepository.status = ?1 and groupId = ?2 and artifactId = ?3 and version = ?4",
                StagingRepository.StagingStatus.PUBLISHED, groupId, artifactId, version).firstResult();
    }

    public static List<ModuleMetadata> findPublishedByGroupId(String groupId) {
        return find("stagingRepository.status = ?1 and groupId = ?2 order by artifactId, version",
                StagingRepository.StagingStatus.PUBLISHED, groupId).list();
    }

    public static List<ModuleMetadata> findPublishedByGroupIdAndArtifactId(String groupId, String artifactId) {
        return find("stagingRepository.status = ?1 and groupId = ?2 and artifactId = ?3 order by version",
                StagingRepository.StagingStatus.PUBLISHED, groupId, artifactId).list();
    }

    public static List<ModuleMetadata> findPublishedDependents(String groupId, String artifactId) {
        return find("stagingRepository.status = ?1 and "
                        + "(dependenciesJson like ?2 or managedDependenciesJson like ?2) "
                        + "order by groupId, artifactId, version",
                StagingRepository.StagingStatus.PUBLISHED,
                "%\"groupId\":\"" + groupId + "\",\"artifactId\":\"" + artifactId + "\"%").list();
    }

    public static ModuleMetadata findByRepositoryAndId(StagingRepository repo, long moduleId) {
        return find("id = ?1 and stagingRepository = ?2", moduleId, repo).firstResult();
    }

    public static ModuleMetadata findByRepositoryAndGav(StagingRepository repo,
            String groupId, String artifactId, String version) {
        return find("stagingRepository = ?1 and groupId = ?2 and artifactId = ?3 and version = ?4",
                repo, groupId, artifactId, version).firstResult();
    }
}
