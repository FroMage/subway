package model;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToMany;
import jakarta.persistence.Table;

import io.quarkus.hibernate.orm.panache.PanacheEntity;

@Table(name = "staging_repository")
@Entity
public class StagingRepository extends PanacheEntity {

    public enum StagingStatus {
        OPEN,
        VALIDATED,
        PUBLISHING,
        PUBLISHED,
        DEPLOYED,
        FAILED
    }

    @ManyToOne(optional = false)
    @JoinColumn(name = "user_id")
    public User user;

    public String releaseId;

    public LocalDateTime createdAt;

    public LocalDateTime deployedAt;

    public String originIp;

    @Enumerated(EnumType.STRING)
    public StagingStatus status;

    @Column(columnDefinition = "text")
    public String errorsJson;

    @OneToMany(mappedBy = "stagingRepository")
    public List<StagingFile> files;

    public static List<StagingRepository> findByUserOrderByCreatedAtDesc(User user) {
        return find("user = ?1 order by createdAt desc", user).list();
    }

    public static StagingRepository findByReleaseId(String releaseId) {
        return find("releaseId", releaseId).firstResult();
    }

    public static StagingRepository findByReleaseIdAndUser(String releaseId, User user) {
        return find("releaseId = ?1 and user.id = ?2", releaseId, user.id).firstResult();
    }

    public static List<StagingRepository> findByStatus(StagingStatus status) {
        return find("status = ?1 order by deployedAt", status).list();
    }
}
