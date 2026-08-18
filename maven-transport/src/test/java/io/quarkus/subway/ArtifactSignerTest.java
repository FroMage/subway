package io.quarkus.subway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.Security;
import java.util.concurrent.ThreadLocalRandom;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openpgp.PGPObjectFactory;
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ArtifactSignerTest {

    @BeforeAll
    static void setup() {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    @Test
    void signProducesValidSignature() throws Exception {
        ArtifactSigner signer = ArtifactSigner.create();

        byte[] content = new byte[50_000];
        ThreadLocalRandom.current().nextBytes(content);

        byte[] sig = signer.sign(content);
        String sigStr = new String(sig);
        assertThat(sigStr).startsWith("-----BEGIN PGP SIGNATURE-----");
        assertThat(sigStr).contains("-----END PGP SIGNATURE-----");

        verifySignature(content, sig);
    }

    @Test
    void signMultipleFiles() throws Exception {
        ArtifactSigner signer = ArtifactSigner.create();

        for (int i = 0; i < 10; i++) {
            byte[] content = new byte[1000 + i * 5000];
            ThreadLocalRandom.current().nextBytes(content);

            byte[] sig = signer.sign(content);
            verifySignature(content, sig);
        }
    }

    @Test
    void signSmallFile() throws Exception {
        ArtifactSigner signer = ArtifactSigner.create();

        byte[] content = "hello".getBytes();
        byte[] sig = signer.sign(content);
        verifySignature(content, sig);
    }

    private void verifySignature(byte[] content, byte[] sig) throws Exception {
        Process proc = new ProcessBuilder("gpg", "--export", "--armor")
                .redirectErrorStream(true).start();
        byte[] pubKey = proc.getInputStream().readAllBytes();
        proc.waitFor();

        PGPPublicKeyRingCollection pubRings;
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(pubKey))) {
            pubRings = new PGPPublicKeyRingCollection(in, new JcaKeyFingerprintCalculator());
        }

        PGPSignature pgpSig;
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(sig))) {
            PGPObjectFactory factory = new PGPObjectFactory(in, new JcaKeyFingerprintCalculator());
            PGPSignatureList sigList = (PGPSignatureList) factory.nextObject();
            pgpSig = sigList.get(0);
        }

        pgpSig.init(new JcaPGPContentVerifierBuilderProvider().setProvider("BC"),
                pubRings.getPublicKey(pgpSig.getKeyID()));
        pgpSig.update(content);
        assertThat(pgpSig.verify()).as("GPG signature should verify").isTrue();
    }
}
