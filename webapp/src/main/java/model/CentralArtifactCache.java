package model;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

    public static Set<String> findExistingGavKeys(Set<String> gavKeys) {
        if (gavKeys.isEmpty()) {
            return Set.of();
        }
        Set<String> found = new HashSet<>();
        List<String> gavList = new ArrayList<>(gavKeys);
        int batchSize = 200;
        for (int i = 0; i < gavList.size(); i += batchSize) {
            List<String> batch = gavList.subList(i, Math.min(i + batchSize, gavList.size()));
            StringBuilder hql = new StringBuilder();
            List<Object> params = new ArrayList<>();
            int paramIdx = 1;
            for (String gav : batch) {
                if (!hql.isEmpty()) {
                    hql.append(" or ");
                }
                String[] parts = gav.split(":");
                hql.append("(groupId = ?").append(paramIdx).append(" and artifactId = ?")
                        .append(paramIdx + 1).append(" and version = ?").append(paramIdx + 2).append(")");
                params.add(parts[0]);
                params.add(parts[1]);
                params.add(parts[2]);
                paramIdx += 3;
            }
            List<CentralArtifactCache> results = list(hql.toString(), params.toArray());
            for (CentralArtifactCache c : results) {
                found.add(c.groupId + ":" + c.artifactId + ":" + c.version);
            }
        }
        return found;
    }
}
