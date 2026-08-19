package model;

import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import io.quarkus.hibernate.orm.panache.PanacheEntity;

@Table(name = "device_code")
@Entity
public class DeviceCode extends PanacheEntity {

    @Column(unique = true)
    public String deviceCode;

    @Column(unique = true)
    public String userCode;

    public String tokenName;

    public LocalDateTime createdAt;

    public LocalDateTime expiresAt;

    @ManyToOne
    @JoinColumn(name = "approved_by_id")
    public User approvedBy;

    public String generatedToken;

    public boolean consumed;

    public static DeviceCode findByDeviceCode(String deviceCode) {
        return find("deviceCode", deviceCode).firstResult();
    }

    public static DeviceCode findByUserCode(String userCode) {
        return find("userCode", userCode).firstResult();
    }
}
