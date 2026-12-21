package io.quarkus.subway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.util.Date;
import java.util.concurrent.ThreadLocalRandom;

import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openpgp.PGPObjectFactory;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags;
import org.bouncycastle.openpgp.PGPKeyPair;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.operator.PGPDigestCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyEncryptorBuilder;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ArtifactSignerTest {

    private static final char[] PASSPHRASE = "test".toCharArray();

    private static PGPSecretKey secretKey;

    @BeforeAll
    static void setup() throws Exception {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        // Generate a throwaway key in memory so the tests never touch the user's gpg keyring.
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        PGPKeyPair keyPair = new JcaPGPKeyPair(PGPPublicKey.RSA_GENERAL, kpg.generateKeyPair(), new Date());
        PGPDigestCalculator sha1 = new JcaPGPDigestCalculatorProviderBuilder().build().get(HashAlgorithmTags.SHA1);
        secretKey = new PGPSecretKey(PGPSignature.DEFAULT_CERTIFICATION, keyPair, "Test <test@example.com>", sha1, null,
                null,
                new JcaPGPContentSignerBuilder(keyPair.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256),
                new JcePBESecretKeyEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256, sha1)
                        .setProvider("BC").build(PASSPHRASE));
    }

    @Test
    void signProducesValidSignature() throws Exception {
        ArtifactSigner signer = ArtifactSigner.create(secretKey, PASSPHRASE);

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
        ArtifactSigner signer = ArtifactSigner.create(secretKey, PASSPHRASE);

        for (int i = 0; i < 10; i++) {
            byte[] content = new byte[1000 + i * 5000];
            ThreadLocalRandom.current().nextBytes(content);

            byte[] sig = signer.sign(content);
            verifySignature(content, sig);
        }
    }

    @Test
    void signSmallFile() throws Exception {
        ArtifactSigner signer = ArtifactSigner.create(secretKey, PASSPHRASE);

        byte[] content = "hello".getBytes();
        byte[] sig = signer.sign(content);
        verifySignature(content, sig);
    }

    private void verifySignature(byte[] content, byte[] sig) throws Exception {
        PGPSignature pgpSig;
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(sig))) {
            PGPObjectFactory factory = new PGPObjectFactory(in, new JcaKeyFingerprintCalculator());
            PGPSignatureList sigList = (PGPSignatureList) factory.nextObject();
            pgpSig = sigList.get(0);
        }

        pgpSig.init(new JcaPGPContentVerifierBuilderProvider().setProvider("BC"),
                secretKey.getPublicKey());
        pgpSig.update(content);
        assertThat(pgpSig.verify()).as("GPG signature should verify").isTrue();
    }
}
