package model;

import java.sql.Blob;
import java.time.LocalDateTime;
import java.util.List;

import jakarta.persistence.Entity;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Lob;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import io.quarkus.hibernate.orm.panache.PanacheEntity;

@Table(name = "staging_file")
@Entity
public class StagingFile extends PanacheEntity {

    @ManyToOne(optional = false)
    @JoinColumn(name = "staging_repository_id")
    public StagingRepository stagingRepository;

    public String path;

    public long size;

    public String sha256;

    @Lob
    public Blob content;

    public LocalDateTime receivedAt;

    public static List<StagingFile> findByRepository(StagingRepository repo) {
        return find("stagingRepository", repo).list();
    }

    public static StagingFile findByRepositoryAndPath(StagingRepository repo, String path) {
        return find("stagingRepository = ?1 and path = ?2", repo, path).firstResult();
    }

    public static long countReceivedByRepository(StagingRepository repo) {
        return count("stagingRepository = ?1 and receivedAt is not null", repo);
    }

    public static List<StagingFile> findPublishedByPathPrefix(String prefix) {
        return find("stagingRepository.status = ?1 and path like ?2 order by path",
                StagingRepository.StagingStatus.PUBLISHED, prefix + "%").list();
    }

    public static List<StagingFile> findPublishedByPathPrefixAndType(String prefix, boolean snapshot) {
        String snapshotFilter = snapshot
                ? "and stagingRepository in (select m.stagingRepository from ModuleMetadata m where m.version like '%-SNAPSHOT')"
                : "and stagingRepository not in (select m.stagingRepository from ModuleMetadata m where m.version like '%-SNAPSHOT')";
        return find("stagingRepository.status = ?1 and path like ?2 " + snapshotFilter + " order by path",
                StagingRepository.StagingStatus.PUBLISHED, prefix + "%").list();
    }

    public static List<StagingFile> findPublishedByPath(String path) {
        return find("stagingRepository.status = ?1 and path = ?2",
                StagingRepository.StagingStatus.PUBLISHED, path).list();
    }

    public static StagingFile findPublishedByPathAndType(String path, boolean snapshot) {
        String snapshotFilter = snapshot
                ? "and stagingRepository in (select m.stagingRepository from ModuleMetadata m where m.version like '%-SNAPSHOT')"
                : "and stagingRepository not in (select m.stagingRepository from ModuleMetadata m where m.version like '%-SNAPSHOT')";
        return find("stagingRepository.status = ?1 and path = ?2 " + snapshotFilter,
                StagingRepository.StagingStatus.PUBLISHED, path).firstResult();
    }
}
