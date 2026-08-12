package model;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.Set;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

import io.quarkiverse.renarde.security.RenardeUser;
import io.quarkus.hibernate.orm.panache.PanacheEntity;

@Table(name = "user_entity")
@Entity
public class User extends PanacheEntity implements RenardeUser {

    public String tenantId;
    public String authId;
    public String email;
    @Column(name = "display_name")
    public String name;
    public LocalDateTime createdAt;
    public LocalDateTime lastLoginAt;

    @Override
    public Set<String> roles() {
        return Collections.emptySet();
    }

    @Override
    public String userId() {
        return name;
    }

    @Override
    public boolean registered() {
        return true;
    }

    public static User findByOidc(String tenantId, String authId) {
        return find("tenantId = ?1 AND authId = ?2", tenantId, authId).firstResult();
    }
}
