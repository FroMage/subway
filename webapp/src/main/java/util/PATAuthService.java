package util;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.HexFormat;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;

import model.PATAccessLog;
import model.PersonalAccessToken;
import model.User;

@ApplicationScoped
public class PATAuthService {

    @Transactional
    public String createToken(User user, String name) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String rawToken = "sbwy_" + HexFormat.of().formatHex(bytes);

        PersonalAccessToken pat = new PersonalAccessToken();
        pat.user = user;
        pat.name = name;
        pat.tokenHash = sha256(rawToken);
        pat.createdAt = LocalDateTime.now();
        pat.persist();

        return rawToken;
    }

    public PersonalAccessToken validateToken(String rawToken) {
        if (rawToken == null || !rawToken.startsWith("sbwy_")) {
            return null;
        }
        return PersonalAccessToken.findByTokenHash(sha256(rawToken));
    }

    @Transactional
    public void recordAccess(PersonalAccessToken pat, String ipAddress) {
        PATAccessLog log = new PATAccessLog();
        log.pat = pat;
        log.accessTime = LocalDateTime.now();
        log.ipAddress = ipAddress;
        log.persist();
    }

    @Transactional
    public void deleteToken(PersonalAccessToken pat) {
        PATAccessLog.delete("pat", pat);
        pat.delete();
    }

    static String sha256(String input) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(input.getBytes()));
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
