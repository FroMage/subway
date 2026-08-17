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

@Table(name = "verified_email",
        uniqueConstraints = @UniqueConstraint(columnNames = { "user_id", "email" }))
@Entity
public class VerifiedEmail extends PanacheEntity {

    @ManyToOne(optional = false)
    @JoinColumn(name = "user_id")
    public User user;

    public String email;

    public boolean verified;

    @Column(name = "verification_token")
    public String verificationToken;

    public LocalDateTime tokenCreatedAt;

    public LocalDateTime verifiedAt;

    public LocalDateTime createdAt;

    public static List<VerifiedEmail> findByUser(User user) {
        return find("user = ?1 order by createdAt desc", user).list();
    }

    public static VerifiedEmail findByUserAndEmail(User user, String email) {
        return find("user = ?1 and email = ?2", user, email).firstResult();
    }

    public static VerifiedEmail findByToken(String token) {
        return find("verificationToken", token).firstResult();
    }

    public static List<VerifiedEmail> findVerifiedByUser(User user) {
        return find("user = ?1 and verified = true", user).list();
    }
}
