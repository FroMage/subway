package model;

import java.time.LocalDateTime;

import jakarta.persistence.Entity;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import io.quarkus.hibernate.orm.panache.PanacheEntity;

@Table(name = "pat_access_log")
@Entity
public class PATAccessLog extends PanacheEntity {

    @ManyToOne(optional = false)
    @JoinColumn(name = "pat_id")
    public PersonalAccessToken pat;

    public LocalDateTime accessTime;

    public String ipAddress;

    public static PATAccessLog findLatestByPat(PersonalAccessToken pat) {
        return find("pat = ?1 order by accessTime desc", pat).firstResult();
    }
}
