package util;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import org.bouncycastle.bcpg.ArmoredInputStream;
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

public class PgpVerifier {

    public record ParsedKey(String fingerprint, String keyId, List<String> userIds) {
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

            return new ParsedKey(fingerprint, keyIdHex, userIds);
        }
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
}
