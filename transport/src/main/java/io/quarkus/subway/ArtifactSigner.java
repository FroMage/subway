package io.quarkus.subway;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Security;
import java.util.Iterator;

import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPPrivateKey;
import org.bouncycastle.openpgp.PGPSecretKey;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPSecretKeyRingCollection;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureGenerator;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.operator.jcajce.JcaKeyFingerprintCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyDecryptorBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class ArtifactSigner {

    private static final Logger log = LoggerFactory.getLogger(ArtifactSigner.class);

    private final PGPSecretKey secretKey;
    private final PGPPrivateKey privateKey;

    private ArtifactSigner(PGPSecretKey secretKey, PGPPrivateKey privateKey) {
        this.secretKey = secretKey;
        this.privateKey = privateKey;
    }

    /** Creates a signer from an already-loaded key, bypassing the gpg keyring (used by tests). */
    static ArtifactSigner create(PGPSecretKey secretKey, char[] passphrase) throws IOException {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
        return new ArtifactSigner(secretKey, decryptKey(secretKey, passphrase));
    }

    static ArtifactSigner create() throws IOException {
        if (Security.getProvider("BC") == null) {
            Security.addProvider(new BouncyCastleProvider());
        }

        byte[] keyMaterial;
        String envKey = System.getenv("MAVEN_GPG_KEY");
        if (envKey != null && !envKey.isBlank()) {
            log.debug("Loading GPG key from MAVEN_GPG_KEY environment variable");
            keyMaterial = envKey.getBytes();
            PGPSecretKey secretKey = extractSigningKey(keyMaterial);
            int maxAttempts = 3;
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                char[] passphrase = loadPassphrase(describeKey(secretKey));
                try {
                    PGPPrivateKey privateKey = decryptKey(secretKey, passphrase);
                    return new ArtifactSigner(secretKey, privateKey);
                } catch (IOException e) {
                    if (attempt < maxAttempts && isPassphraseError(e)) {
                        System.err.println("Wrong passphrase. Please try again (" + (maxAttempts - attempt)
                                + " attempt(s) remaining).");
                    } else {
                        throw e;
                    }
                }
            }
            throw new IOException("Failed to decrypt GPG key after " + maxAttempts + " attempts");
        }

        String keyId = findDefaultKeyId();
        String keyDesc = describeKeyId(keyId);
        int maxAttempts = 3;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            char[] passphrase = loadPassphrase(keyDesc);
            try {
                keyMaterial = exportKey(keyId, passphrase);
                PGPSecretKey secretKey = extractSigningKey(keyMaterial);
                PGPPrivateKey privateKey = decryptKey(secretKey, passphrase);
                return new ArtifactSigner(secretKey, privateKey);
            } catch (IOException e) {
                if (attempt < maxAttempts && isPassphraseError(e)) {
                    System.err.println("Wrong passphrase. Please try again (" + (maxAttempts - attempt)
                            + " attempt(s) remaining).");
                } else {
                    throw e;
                }
            }
        }
        throw new IOException("Failed to unlock GPG key after " + maxAttempts + " attempts");
    }

    byte[] sign(byte[] content) throws IOException {
        try {
            PGPSignatureGenerator sigGen = new PGPSignatureGenerator(
                    new JcaPGPContentSignerBuilder(
                            secretKey.getPublicKey().getAlgorithm(), HashAlgorithmTags.SHA256)
                            .setProvider("BC"));
            sigGen.init(PGPSignature.BINARY_DOCUMENT, privateKey);
            sigGen.update(content);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (ArmoredOutputStream armored = new ArmoredOutputStream(out)) {
                sigGen.generate().encode(armored);
            }
            return out.toByteArray();
        } catch (PGPException e) {
            throw new IOException("Failed to sign artifact", e);
        }
    }

    private static byte[] exportKey(String keyId, char[] passphrase) throws IOException {
        log.debug("Exporting GPG key {}", keyId);

        ProcessBuilder pb = new ProcessBuilder(
                "gpg", "--batch", "--pinentry-mode", "loopback",
                "--passphrase-fd", "0",
                "--export-secret-keys", "--armor", keyId);
        pb.redirectErrorStream(false);
        Process proc = pb.start();

        try (OutputStream stdin = proc.getOutputStream()) {
            stdin.write(new String(passphrase).getBytes());
            stdin.flush();
        }

        byte[] keyData;
        byte[] stderr;
        try (InputStream out = proc.getInputStream();
             InputStream err = proc.getErrorStream()) {
            keyData = out.readAllBytes();
            stderr = err.readAllBytes();
        }
        try {
            int exit = proc.waitFor();
            if (exit != 0) {
                throw new IOException("gpg --export-secret-keys failed (exit " + exit + "): "
                        + new String(stderr).trim());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for gpg", e);
        }
        if (keyData.length == 0) {
            throw new IOException(
                    "No GPG signing key found. Either set MAVEN_GPG_KEY or import a key into your GPG keyring.");
        }
        return keyData;
    }

    private static String findDefaultKeyId() throws IOException {
        String configured = readDefaultKeyFromConfig();
        if (configured != null) {
            return configured;
        }
        return findFirstSigningKey();
    }

    private static String readDefaultKeyFromConfig() throws IOException {
        Path gpgConf = Path.of(System.getProperty("user.home"), ".gnupg", "gpg.conf");
        if (!Files.isRegularFile(gpgConf)) {
            return null;
        }
        for (String line : Files.readAllLines(gpgConf)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("default-key")) {
                String value = trimmed.substring("default-key".length()).trim();
                if (!value.isEmpty()) {
                    return value.startsWith("0x") ? value.substring(2) : value;
                }
            }
        }
        return null;
    }

    private static String findFirstSigningKey() throws IOException {
        ProcessBuilder pb = new ProcessBuilder(
                "gpg", "--batch", "--list-secret-keys", "--with-colons");
        pb.redirectErrorStream(false);
        Process proc = pb.start();
        String output;
        try (InputStream in = proc.getInputStream();
             InputStream err = proc.getErrorStream()) {
            output = new String(in.readAllBytes());
            err.readAllBytes();
        }
        try {
            proc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for gpg", e);
        }

        for (String line : output.split("\n")) {
            if (line.startsWith("sec:") || line.startsWith("sec#:")) {
                String[] fields = line.split(":");
                if (fields.length > 4 && !fields[4].isEmpty()) {
                    return fields[4];
                }
            }
        }
        throw new IOException(
                "No GPG signing key found. Either set MAVEN_GPG_KEY or import a key into your GPG keyring.");
    }

    private static PGPSecretKey extractSigningKey(byte[] keyMaterial) throws IOException {
        try (InputStream in = PGPUtil.getDecoderStream(new ByteArrayInputStream(keyMaterial))) {
            PGPSecretKeyRingCollection rings = new PGPSecretKeyRingCollection(
                    in, new JcaKeyFingerprintCalculator());
            for (PGPSecretKeyRing ring : rings) {
                for (PGPSecretKey key : ring) {
                    if (key.isSigningKey()) {
                        log.debug("Using GPG key {}", Long.toHexString(key.getKeyID()).toUpperCase());
                        return key;
                    }
                }
            }
        } catch (PGPException e) {
            throw new IOException("Failed to parse GPG key material", e);
        }
        throw new IOException("No signing key found in provided key material");
    }

    private static String describeKey(PGPSecretKey key) {
        StringBuilder sb = new StringBuilder();
        Iterator<String> uids = key.getUserIDs();
        if (uids.hasNext()) {
            sb.append(uids.next()).append(" ");
        }
        sb.append(String.format("(%016X)", key.getKeyID()));
        return sb.toString();
    }

    private static String describeKeyId(String keyId) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "gpg", "--batch", "--list-keys", "--with-colons", keyId);
            pb.redirectErrorStream(false);
            Process proc = pb.start();
            String output;
            try (InputStream in = proc.getInputStream();
                    InputStream err = proc.getErrorStream()) {
                output = new String(in.readAllBytes());
                err.readAllBytes();
            }
            proc.waitFor();
            for (String line : output.split("\n")) {
                if (line.startsWith("uid:")) {
                    String[] fields = line.split(":");
                    if (fields.length > 9 && !fields[9].isEmpty()) {
                        return fields[9] + " (" + keyId + ")";
                    }
                }
            }
        } catch (Exception e) {
            // fall through
        }
        return keyId;
    }

    private static char[] loadPassphrase(String keyDescription) {
        String envPassphrase = System.getenv("MAVEN_GPG_PASSPHRASE");
        if (envPassphrase != null) {
            return envPassphrase.toCharArray();
        }

        String prompt = "GPG passphrase for " + keyDescription + ": ";
        Console console = System.console();
        if (console != null) {
            char[] pass = console.readPassword(prompt);
            return pass != null ? pass : new char[0];
        }

        try {
            System.out.print(prompt);
            System.out.flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
            String line = reader.readLine();
            return line != null ? line.toCharArray() : new char[0];
        } catch (IOException e) {
            return new char[0];
        }
    }

    private static boolean isPassphraseError(IOException e) {
        String msg = e.getMessage();
        if (msg == null) return false;
        String lower = msg.toLowerCase();
        return lower.contains("passphrase") || lower.contains("bad passphrase")
                || lower.contains("decrypt") || lower.contains("wrong passphrase")
                || lower.contains("unusable secret key");
    }

    private static PGPPrivateKey decryptKey(PGPSecretKey secretKey, char[] passphrase) throws IOException {
        try {
            return secretKey.extractPrivateKey(
                    new JcePBESecretKeyDecryptorBuilder()
                            .setProvider("BC")
                            .build(passphrase));
        } catch (PGPException e) {
            throw new IOException("Failed to decrypt GPG key — wrong passphrase?", e);
        }
    }
}
