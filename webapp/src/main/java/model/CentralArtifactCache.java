package model;

import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import io.quarkus.hibernate.orm.panache.PanacheEntity;

@Table(name = "central_artifact_cache",
        uniqueConstraints = @UniqueConstraint(columnNames = { "groupId", "artifactId", "version" }))
@Entity
public class CentralArtifactCache extends PanacheEntity {

    public String groupId;
    public String artifactId;
    public String version;

    public static boolean exists(String groupId, String artifactId, String version) {
        return count("groupId = ?1 and artifactId = ?2 and version = ?3",
                groupId, artifactId, version) > 0;
    }

    public static void cache(String groupId, String artifactId, String version) {
        if (!exists(groupId, artifactId, version)) {
            CentralArtifactCache entry = new CentralArtifactCache();
            entry.groupId = groupId;
            entry.artifactId = artifactId;
            entry.version = version;
            entry.persist();
        }
    }
}
