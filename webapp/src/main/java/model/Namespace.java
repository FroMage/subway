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

@Table(name = "namespace",
        uniqueConstraints = @UniqueConstraint(columnNames = { "group_id" }))
@Entity
public class Namespace extends PanacheEntity {

    @ManyToOne(optional = false)
    @JoinColumn(name = "user_id")
    public User user;

    @Column(name = "group_id")
    public String groupId;

    public String domain;

    public boolean verified;

    @Column(name = "verification_token")
    public String verificationToken;

    public LocalDateTime createdAt;

    public LocalDateTime verifiedAt;

    public static List<Namespace> findByUser(User user) {
        return find("user = ?1 order by groupId", user).list();
    }

    public static Namespace findByGroupId(String groupId) {
        return find("groupId", groupId).firstResult();
    }

    public static List<Namespace> findVerifiedByUser(User user) {
        return find("user = ?1 and verified = true", user).list();
    }

    /**
     * Check if any verified namespace owned by the given user covers the specified groupId.
     * A namespace covers a groupId if the groupId equals or starts with the namespace's groupId + ".".
     */
    public static boolean isGroupIdAllowed(User user, String groupId) {
        List<Namespace> namespaces = findVerifiedByUser(user);
        for (Namespace ns : namespaces) {
            if (groupId.equals(ns.groupId) || groupId.startsWith(ns.groupId + ".")) {
                return true;
            }
        }
        return false;
    }

    public static String groupIdToDomain(String groupId) {
        String[] parts = groupId.split("\\.");
        StringBuilder sb = new StringBuilder();
        for (int i = parts.length - 1; i >= 0; i--) {
            if (sb.length() > 0) {
                sb.append('.');
            }
            sb.append(parts[i]);
        }
        return sb.toString();
    }
}
