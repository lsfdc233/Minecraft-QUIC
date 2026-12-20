package top.lsfstudio.quic.transport;

import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.util.io.pem.PemObject;
import org.bouncycastle.util.io.pem.PemWriter;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.Writer;
import java.math.BigInteger;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * TLS identity helpers for the QUIC transport: self-signed RSA-2048 certificates
 * (generated with BouncyCastle), PEM persistence, an in-memory PKCS12 KeyStore for
 * Kwik, and SHA-256 fingerprint formatting.
 *
 * <p>The generated self-signed certificate is intended for the pinned-identity
 * deployment model: the client trusts only the exact leaf certificate fingerprint.
 * It also places each requested host name into the DNS SAN list; this is required
 * because Kwik/agent15's default hostname verifier only matches dNSName entries
 * (and CN), not IP-address SAN entries.</p>
 */
public final class QuicTls {

    /** Alias used by {@link #inMemoryKeyStore(KeyMaterial, char[])}. */
    public static final String DEFAULT_KEY_ALIAS = "server";

    /** Generated RSA key size, fixed by the project requirements. */
    public static final int RSA_KEY_SIZE = 2048;

    private static final BouncyCastleProvider BC = new BouncyCastleProvider();
    private static final SecureRandom RANDOM = new SecureRandom();

    private QuicTls() {
    }

    /** A server certificate chain leaf together with its matching private key. */
    public record KeyMaterial(X509Certificate certificate, PrivateKey privateKey) {
        public KeyMaterial {
            Objects.requireNonNull(certificate, "certificate");
            Objects.requireNonNull(privateKey, "privateKey");
        }

        /** SHA-256 of the DER encoded leaf certificate. */
        public byte[] sha256() {
            return CertificatePin.sha256(certificate);
        }

        /** Lowercase 64-character SHA-256 fingerprint of the leaf certificate. */
        public String sha256Hex() {
            return QuicTls.sha256Hex(certificate);
        }

        /** Endpoint-independent pin for this certificate. */
        public CertificatePin pin() {
            return CertificatePin.of(certificate);
        }
    }

    /** Generates an RSA-2048 self-signed certificate valid for 365 days, SAN = commonName. */
    public static KeyMaterial generateSelfSigned(String commonName) throws GeneralSecurityException, IOException {
        return generateSelfSigned(commonName, Duration.ofDays(365), List.of());
    }

    /** Generates an RSA-2048 self-signed certificate valid for the given duration, SAN = commonName. */
    public static KeyMaterial generateSelfSigned(String commonName, Duration validity)
            throws GeneralSecurityException, IOException {
        return generateSelfSigned(commonName, validity, List.of());
    }

    /**
     * Generates an RSA-2048 self-signed certificate.
     *
     * @param commonName          subject and issuer CN; also included as a DNS SAN
     * @param validity            positive certificate lifetime
     * @param alternativeNames    additional DNS names (IP literals are also emitted as
     *                            IP SANs and, for Kwik's verifier, as DNS SAN strings)
     */
    public static KeyMaterial generateSelfSigned(String commonName, Duration validity,
                                                  Collection<String> alternativeNames)
            throws GeneralSecurityException, IOException {
        String cn = requireText(commonName, "commonName");
        Objects.requireNonNull(validity, "validity");
        if (validity.isZero() || validity.isNegative()) {
            throw new IllegalArgumentException("Certificate validity must be positive");
        }
        long now = System.currentTimeMillis();
        long notAfterMillis;
        try {
            notAfterMillis = Math.addExact(now, validity.toMillis());
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Certificate validity is too large", e);
        }
        Date notBefore = new Date(now - 5L * 60_000L);
        Date notAfter = new Date(notAfterMillis);

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(RSA_KEY_SIZE, RANDOM);
        KeyPair keyPair = generator.generateKeyPair();

        X500Name subject = new X500NameBuilder(BCStyle.INSTANCE)
                .addRDN(BCStyle.CN, cn)
                .build();
        BigInteger serial = new BigInteger(128, RANDOM);
        if (serial.signum() <= 0) {
            serial = serial.add(BigInteger.ONE);
        }

        JcaX509v3CertificateBuilder builder =
                new JcaX509v3CertificateBuilder(subject, serial, notBefore, notAfter, subject, keyPair.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        builder.addExtension(Extension.keyUsage, true,
                new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
        builder.addExtension(Extension.extendedKeyUsage, false,
                new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));

        Set<String> names = new LinkedHashSet<>();
        names.add(cn);
        if (alternativeNames != null) {
            for (String name : alternativeNames) {
                if (name != null && !name.isBlank()) {
                    names.add(name.trim());
                }
            }
        }
        List<GeneralName> sans = new ArrayList<>();
        for (String name : names) {
            sans.add(new GeneralName(GeneralName.dNSName, name));
            if (isIpLiteral(name)) {
                sans.add(new GeneralName(GeneralName.iPAddress, name));
            }
        }
        builder.addExtension(Extension.subjectAlternativeName, false,
                new GeneralNames(sans.toArray(new GeneralName[0])));

        ContentSigner signer;
        try {
            signer = new JcaContentSignerBuilder("SHA256withRSA").setProvider(BC).build(keyPair.getPrivate());
        } catch (OperatorCreationException e) {
            throw new GeneralSecurityException("Cannot create certificate signer", e);
        }
        X509Certificate certificate;
        X509CertificateHolder holder = builder.build(signer);
        certificate = new JcaX509CertificateConverter().setProvider(BC).getCertificate(holder);
        verifyKeyPair(certificate, keyPair.getPrivate());
        return new KeyMaterial(certificate, keyPair.getPrivate());
    }

    /**
     * Writes the leaf certificate and the unencrypted PKCS#8 private key as PEM files.
     * The private-key file gets owner-only permissions where the filesystem supports POSIX
     * permissions. Production deployments should also protect it at the OS level.
     */
    public static void savePem(Path certificatePem, Path privateKeyPem, KeyMaterial material) throws IOException {
        Objects.requireNonNull(certificatePem, "certificatePem");
        Objects.requireNonNull(privateKeyPem, "privateKeyPem");
        Objects.requireNonNull(material, "material");
        byte[] encodedCertificate;
        try {
            encodedCertificate = material.certificate().getEncoded();
        } catch (CertificateEncodingException e) {
            throw new IOException("Cannot encode certificate", e);
        }
        writePem(certificatePem, "CERTIFICATE", encodedCertificate);
        writePem(privateKeyPem, "PRIVATE KEY", material.privateKey().getEncoded());
        try {
            Files.setPosixFilePermissions(privateKeyPem, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows and filesystems without POSIX permissions: document-level protection is required.
        }
    }

    /**
     * Reads PEM certificate and private-key files written by {@link #savePem} or by
     * standard OpenSSL tooling (PKCS#8 "PRIVATE KEY" and PKCS#1 "RSA PRIVATE KEY").
     * Encrypted private keys are not supported.
     */
    public static KeyMaterial loadPem(Path certificatePem, Path privateKeyPem)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(certificatePem, "certificatePem");
        Objects.requireNonNull(privateKeyPem, "privateKeyPem");
        X509Certificate certificate = readCertificate(certificatePem);
        PrivateKey privateKey = readPrivateKey(privateKeyPem);
        verifyKeyPair(certificate, privateKey);
        return new KeyMaterial(certificate, privateKey);
    }

    /** Creates an in-memory PKCS12 KeyStore for Kwik using {@link #DEFAULT_KEY_ALIAS}. */
    public static KeyStore inMemoryKeyStore(KeyMaterial material, char[] keyPassword)
            throws GeneralSecurityException, IOException {
        return inMemoryKeyStore(material, DEFAULT_KEY_ALIAS, keyPassword);
    }

    /** Creates an in-memory PKCS12 KeyStore for Kwik under the given alias. */
    public static KeyStore inMemoryKeyStore(KeyMaterial material, String alias, char[] keyPassword)
            throws GeneralSecurityException, IOException {
        Objects.requireNonNull(material, "material");
        String keyAlias = requireText(alias, "alias");
        Objects.requireNonNull(keyPassword, "keyPassword");
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry(keyAlias, material.privateKey(), keyPassword,
                new Certificate[]{material.certificate()});
        return keyStore;
    }

    /** Lowercase 64-character SHA-256 hex fingerprint of the certificate DER. */
    public static String sha256Hex(X509Certificate certificate) {
        return HexFormat.of().formatHex(CertificatePin.sha256(certificate));
    }

    /** Lowercase SHA-256 hex of arbitrary bytes. */
    public static String sha256Hex(byte[] data) {
        Objects.requireNonNull(data, "data");
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java runtime", e);
        }
    }

    private static X509Certificate readCertificate(Path certificatePem) throws IOException, GeneralSecurityException {
        try (InputStream in = Files.newInputStream(certificatePem)) {
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            Certificate certificate = factory.generateCertificate(in);
            if (!(certificate instanceof X509Certificate x509)) {
                throw new GeneralSecurityException("Not an X.509 certificate: " + certificatePem);
            }
            return x509;
        }
    }

    private static PrivateKey readPrivateKey(Path privateKeyPem) throws IOException, GeneralSecurityException {
        try (Reader reader = Files.newBufferedReader(privateKeyPem, StandardCharsets.UTF_8);
             PEMParser parser = new PEMParser(reader)) {
            Object object = parser.readObject();
            if (object == null) {
                throw new IOException("No PEM object found in " + privateKeyPem);
            }
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter().setProvider(BC);
            if (object instanceof PrivateKeyInfo privateKeyInfo) {
                return converter.getPrivateKey(privateKeyInfo);
            }
            if (object instanceof PEMKeyPair pemKeyPair) {
                return converter.getKeyPair(pemKeyPair).getPrivate();
            }
            throw new IOException("Unsupported private-key PEM object " + object.getClass().getName()
                    + " in " + privateKeyPem + " (encrypted keys are not supported)");
        }
    }

    private static void writePem(Path path, String type, byte[] der) throws IOException {
        Path absolute = path.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (Writer fileWriter = Files.newBufferedWriter(absolute, StandardCharsets.UTF_8);
             PemWriter pemWriter = new PemWriter(fileWriter)) {
            pemWriter.writeObject(new PemObject(type, der));
        }
    }

    private static void verifyKeyPair(X509Certificate certificate, PrivateKey privateKey)
            throws GeneralSecurityException {
        byte[] challenge = new byte[32];
        RANDOM.nextBytes(challenge);
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(privateKey);
        signature.update(challenge);
        byte[] signed = signature.sign();
        signature.initVerify(certificate.getPublicKey());
        signature.update(challenge);
        if (!signature.verify(signed)) {
            throw new GeneralSecurityException("Private key does not match the certificate public key");
        }
    }

    private static boolean isIpLiteral(String value) {
        if (value.indexOf(':') >= 0) {
            if (!value.matches("[0-9a-fA-F:.]+")) {
                return false;
            }
            try {
                return InetAddress.getByName(value) instanceof Inet6Address;
            } catch (UnknownHostException e) {
                return false;
            }
        }
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) {
                    return false;
                }
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value.trim();
    }
}
