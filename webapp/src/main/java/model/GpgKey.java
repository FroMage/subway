package model;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import io.quarkus.hibernate.orm.panache.PanacheEntity;

@Table(name = "gpg_key", uniqueConstraints = @UniqueConstraint(columnNames = { "user_id", "fingerprint" }))
@Entity
public class GpgKey extends PanacheEntity {

    @ManyToOne(optional = false)
    @JoinColumn(name = "user_id")
    public User user;

    public String fingerprint;

    public String keyId;

    @Column(columnDefinition = "text")
    public String publicKeyArmored;

    public LocalDateTime createdAt;

    public static List<GpgKey> findByUser(User user) {
        return find("user = ?1 order by createdAt desc", user).list();
    }

    public static GpgKey findByUserAndFingerprint(User user, String fingerprint) {
        return find("user = ?1 and fingerprint = ?2", user, fingerprint).firstResult();
    }
}
