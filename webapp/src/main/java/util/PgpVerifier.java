package util;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import org.bouncycastle.bcpg.ArmoredInputStream;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.openpgp.PGPCompressedData;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPObjectFactory;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider;
import org.bouncycastle.util.encoders.Hex;

import org.jboss.logging.Logger;

public class PgpVerifier {

    private static final Logger log = Logger.getLogger(PgpVerifier.class);

    // Ubuntu first: keys.openpgp.org strips user IDs unless the owner verified on their site
    private static final String[] KEYSERVERS = {
            "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x",
            "https://keys.openpgp.org/vks/v1/by-fingerprint/",
    };

    public record ParsedKey(String fingerprint, String keyId, List<String> userIds,
            String algorithm, int bitStrength, Instant createdAt, Instant expiresAt) {
    }

    public static ParsedKey parsePublicKey(String armoredKey) throws IOException, PGPException {
        try (InputStream in = new ArmoredInputStream(
                new ByteArrayInputStream(armoredKey.getBytes(StandardCharsets.UTF_8)))) {
            PGPPublicKeyRing keyRing = new PGPPublicKeyRing(in, new JcaKeyFingerprintCalculator());
            PGPPublicKey masterKey = keyRing.getPublicKey();
            String fingerprint = Hex.toHexString(masterKey.getFingerprint()).toUpperCase();
            String keyIdHex = String.format("%016X", masterKey.getKeyID());

            List<String> userIds = new ArrayList<>();
            Iterator<String> it = masterKey.getUserIDs();
            while (it.hasNext()) {
                userIds.add(it.next());
            }

            String algorithm = algorithmName(masterKey.getAlgorithm());
            int bitStrength = masterKey.getBitStrength();
            Instant createdAt = masterKey.getCreationTime().toInstant();
            long validSeconds = masterKey.getValidSeconds();
            Instant expiresAt = validSeconds > 0 ? createdAt.plusSeconds(validSeconds) : null;

            return new ParsedKey(fingerprint, keyIdHex, userIds, algorithm, bitStrength, createdAt, expiresAt);
        }
    }

    private static String algorithmName(int algorithm) {
        return switch (algorithm) {
            case PublicKeyAlgorithmTags.RSA_GENERAL, PublicKeyAlgorithmTags.RSA_SIGN,
                    PublicKeyAlgorithmTags.RSA_ENCRYPT -> "RSA";
            case PublicKeyAlgorithmTags.DSA -> "DSA";
            case PublicKeyAlgorithmTags.ECDSA -> "ECDSA";
            case PublicKeyAlgorithmTags.EDDSA_LEGACY -> "EdDSA";
            case PublicKeyAlgorithmTags.Ed25519 -> "Ed25519";
            case PublicKeyAlgorithmTags.Ed448 -> "Ed448";
            case PublicKeyAlgorithmTags.ECDH -> "ECDH";
            case PublicKeyAlgorithmTags.ELGAMAL_ENCRYPT,
                    PublicKeyAlgorithmTags.ELGAMAL_GENERAL -> "ElGamal";
            case PublicKeyAlgorithmTags.X25519 -> "X25519";
            case PublicKeyAlgorithmTags.X448 -> "X448";
            default -> "Unknown (" + algorithm + ")";
        };
    }

    public static boolean verifyDetachedSignature(byte[] content, byte[] ascSignature,
            List<String> armoredPublicKeys) {
        try {
            PGPSignature sig = extractSignature(ascSignature);
            if (sig == null) {
                return false;
            }
            long sigKeyId = sig.getKeyID();

            for (String armoredKey : armoredPublicKeys) {
                PGPPublicKey verifyKey = findKeyById(armoredKey, sigKeyId);
                if (verifyKey != null) {
                    sig.init(new JcaPGPContentVerifierBuilderProvider(), verifyKey);
                    sig.update(content);
                    if (sig.verify()) {
                        return true;
                    }
                }
            }
            return false;
        } catch (IOException | PGPException e) {
            return false;
        }
    }

    public static long extractSignatureKeyId(byte[] ascSignature) {
        try {
            PGPSignature sig = extractSignature(ascSignature);
            return sig != null ? sig.getKeyID() : 0;
        } catch (IOException | PGPException e) {
            return 0;
        }
    }

    private static PGPSignature extractSignature(byte[] ascSignature) throws IOException, PGPException {
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(ascSignature))) {
            PGPObjectFactory factory = new PGPObjectFactory(in, new JcaKeyFingerprintCalculator());
            Object obj = factory.nextObject();
            if (obj instanceof PGPCompressedData compressed) {
                factory = new PGPObjectFactory(compressed.getDataStream(), new JcaKeyFingerprintCalculator());
                obj = factory.nextObject();
            }
            if (obj instanceof PGPSignatureList sigList && !sigList.isEmpty()) {
                return sigList.get(0);
            }
            return null;
        }
    }

    private static PGPPublicKey findKeyById(String armoredKey, long keyId) throws IOException {
        try (InputStream in = new ArmoredInputStream(
                new ByteArrayInputStream(armoredKey.getBytes(StandardCharsets.UTF_8)))) {
            PGPPublicKeyRing keyRing = new PGPPublicKeyRing(in, new JcaKeyFingerprintCalculator());
            Iterator<PGPPublicKey> keys = keyRing.getPublicKeys();
            while (keys.hasNext()) {
                PGPPublicKey key = keys.next();
                if (key.getKeyID() == keyId) {
                    return key;
                }
            }
            return null;
        }
    }

    public static String fetchKeyFromKeyserver(String fingerprint) {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        String fallback = null;
        for (String baseUrl : KEYSERVERS) {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + fingerprint))
                        .timeout(Duration.ofSeconds(15))
                        .GET()
                        .build();
                HttpResponse<String> response = client.send(request,
                        HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200
                        && response.body().contains("BEGIN PGP PUBLIC KEY BLOCK")) {
                    String armored = response.body().strip();
                    try {
                        ParsedKey parsed = parsePublicKey(armored);
                        if (!parsed.userIds().isEmpty()) {
                            return armored;
                        }
                    } catch (Exception ignored) {
                    }
                    if (fallback == null) {
                        fallback = armored;
                    }
                }
            } catch (IOException | InterruptedException e) {
                log.debugf("Keyserver fetch failed for %s at %s: %s",
                        fingerprint, baseUrl, e.getMessage());
            }
        }
        return fallback;
    }

    public static boolean isKeyOnKeyserver(String fingerprint) {
        return fetchKeyFromKeyserver(fingerprint) != null;
    }

    public static String extractEmail(String userId) {
        int start = userId.indexOf('<');
        int end = userId.indexOf('>');
        if (start >= 0 && end > start) {
            return userId.substring(start + 1, end).trim();
        }
        if (userId.contains("@")) {
            return userId.trim();
        }
        return null;
    }
}
