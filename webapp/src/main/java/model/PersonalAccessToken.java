package model;

import java.time.LocalDateTime;
import java.util.List;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import io.quarkus.hibernate.orm.panache.PanacheEntity;

@Table(name = "personal_access_token")
@Entity
public class PersonalAccessToken extends PanacheEntity {

    @ManyToOne(optional = false)
    @JoinColumn(name = "user_id")
    public User user;

    public String name;

    @Column(name = "token_hash", unique = true)
    public String tokenHash;

    public LocalDateTime createdAt;

    public static PersonalAccessToken findByTokenHash(String hash) {
        return find("tokenHash", hash).firstResult();
    }

    public static List<PersonalAccessToken> findByUser(User user) {
        return find("user", user).list();
    }
}
