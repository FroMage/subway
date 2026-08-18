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
     * Most-specific-wins: find the verified namespace with the longest groupId that covers
     * the target, then check if it belongs to the given user. This means a child namespace
     * (com.example.foo) takes priority over a parent (com.example), even if owned by
     * different users — mirroring how DNS subdomain delegation works.
     */
    public static boolean isGroupIdAllowed(User user, String groupId) {
        List<Namespace> allVerified = find("verified = true").list();
        Namespace mostSpecific = null;
        for (Namespace ns : allVerified) {
            if (groupId.equals(ns.groupId) || groupId.startsWith(ns.groupId + ".")) {
                if (mostSpecific == null || ns.groupId.length() > mostSpecific.groupId.length()) {
                    mostSpecific = ns;
                }
            }
        }
        return mostSpecific != null && mostSpecific.user.id.equals(user.id);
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
