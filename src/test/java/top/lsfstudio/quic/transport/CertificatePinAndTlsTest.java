package top.lsfstudio.quic.transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure unit tests for pin parsing, self-signed certificate generation, PEM
 * persistence and the pinned trust manager. No network is involved.
 */
class CertificatePinAndTlsTest {

    private static final String HEX_A = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";

    @Test
    void parsesBareHexScopedPinsAndIpv6Endpoints() {
        CertificatePin bare = CertificatePin.parse(HEX_A);
        assertFalse(bare.isEndpointBound());
        assertEquals(HEX_A, bare.hex());
        assertEquals(32, bare.sha256().length);
        assertTrue(bare.appliesTo("anything.example", 12345));

        CertificatePin scoped = CertificatePin.parse("play.example.com:25565=" + "AB:CD".repeat(16));
        assertEquals("play.example.com", scoped.boundHost());
        assertEquals(25565, scoped.boundPort());
        assertEquals("abcd".repeat(16), scoped.hex());
        assertTrue(scoped.appliesTo("PLAY.EXAMPLE.COM", 25565));
        assertFalse(scoped.appliesTo("play.example.com", 25566));
        assertFalse(scoped.appliesTo("other.example.com", 25565));

        CertificatePin ipv6 = CertificatePin.parse("[::1]:443=" + "01".repeat(32));
        assertEquals("::1", ipv6.boundHost());
        assertEquals(443, ipv6.boundPort());
        assertTrue(ipv6.appliesTo("::1", 443));
        assertEquals(scoped, CertificatePin.parse("play.example.com:25565=" + "ABCD".repeat(16)));

        CertificatePin explicit = CertificatePin.forEndpoint("example.org", 1, HEX_A);
        assertEquals("example.org", explicit.boundHost());
        assertEquals(1, explicit.boundPort());
        assertThrows(IllegalArgumentException.class,
                () -> CertificatePin.parse("host:443=" + "00".repeat(31)));
        assertThrows(IllegalArgumentException.class, () -> CertificatePin.parse("host:99999=" + "00".repeat(32)));
        assertThrows(IllegalArgumentException.class, () -> CertificatePin.parse("2001:db8::1:443=" + "00".repeat(32)));
        assertThrows(IllegalArgumentException.class, () -> CertificatePin.parse("hostwithouthostport=" + "00".repeat(32)));
        assertThrows(IllegalArgumentException.class, () -> CertificatePin.ofHex("zz".repeat(32)));
    }

    @Test
    void parsesPinListsAndIgnoresBlankAndCommentLines() {
        String text = "\n  " + HEX_A + "  ,\n# a comment\n127.0.0.1:25565=" + "01".repeat(32) + ";\n";
        List<CertificatePin> pins = CertificatePin.parseAll(text);
        assertEquals(2, pins.size());
        assertEquals(HEX_A, pins.get(0).hex());
        assertEquals("127.0.0.1", pins.get(1).boundHost());
        assertEquals(25565, pins.get(1).boundPort());
        assertTrue(CertificatePin.parseAll("  \n#only comment\n").isEmpty());
    }

    @Test
    void generatesRsa2048SelfSignedCertificateWithDnsSanAndPersistsPem(@TempDir Path dir) throws Exception {
        QuicTls.KeyMaterial material = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));

        assertTrue(material.certificate().getPublicKey() instanceof RSAPublicKey);
        RSAPublicKey publicKey = (RSAPublicKey) material.certificate().getPublicKey();
        assertEquals(2048, publicKey.getModulus().bitLength());
        assertTrue(material.certificate().getSubjectX500Principal().getName().contains("CN=localhost"));
        assertTrue(material.certificate().getSubjectAlternativeNames().stream()
                .anyMatch(entry -> Integer.valueOf(2).equals(entry.get(0)) && "localhost".equals(entry.get(1))));
        assertEquals(QuicTls.sha256Hex(material.certificate()), material.sha256Hex());
        assertEquals(64, material.sha256Hex().length());
        assertTrue(material.pin().matches(material.certificate()));
        assertEquals(material.sha256Hex(), material.pin().hex());

        Path certFile = dir.resolve("server.crt");
        Path keyFile = dir.resolve("server.key");
        QuicTls.savePem(certFile, keyFile, material);
        String certPem = Files.readString(certFile, StandardCharsets.UTF_8);
        String keyPem = Files.readString(keyFile, StandardCharsets.UTF_8);
        assertTrue(certPem.contains("-----BEGIN CERTIFICATE-----"));
        assertTrue(keyPem.contains("-----BEGIN PRIVATE KEY-----"));

        QuicTls.KeyMaterial loaded = QuicTls.loadPem(certFile, keyFile);
        assertEquals(material.certificate(), loaded.certificate());
        assertEquals(material.pin(), loaded.pin());
        assertArrayEquals(material.sha256(), loaded.sha256());

        KeyStore keyStore = QuicTls.inMemoryKeyStore(loaded, "changeit".toCharArray());
        assertTrue(keyStore.isKeyEntry(QuicTls.DEFAULT_KEY_ALIAS));
        assertNotNull(keyStore.getKey(QuicTls.DEFAULT_KEY_ALIAS, "changeit".toCharArray()));
        assertArrayEquals(loaded.certificate().getEncoded(),
                keyStore.getCertificate(QuicTls.DEFAULT_KEY_ALIAS).getEncoded());
    }

    @Test
    void generatesIpAndDnsSansWhenRequested() throws Exception {
        QuicTls.KeyMaterial material = QuicTls.generateSelfSigned("localhost", Duration.ofDays(1),
                List.of("127.0.0.1", "play.example.com"));
        List<?> sans = material.certificate().getSubjectAlternativeNames().stream()
                .filter(entry -> Integer.valueOf(2).equals(entry.get(0)))
                .map(entry -> entry.get(1))
                .toList();
        assertTrue(sans.contains("localhost"));
        assertTrue(sans.contains("127.0.0.1"));
        assertTrue(sans.contains("play.example.com"));
        assertTrue(material.certificate().getSubjectAlternativeNames().stream()
                .anyMatch(entry -> Integer.valueOf(7).equals(entry.get(0))));
    }

    @Test
    void pinnedTrustManagerAcceptsLeafAndRecordsPinMismatch() throws Exception {
        QuicTls.KeyMaterial material = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));
        QuicTls.KeyMaterial other = QuicTls.generateSelfSigned("localhost", Duration.ofDays(7));
        PinnedTrustManager trustManager = new PinnedTrustManager(material.pin());

        trustManager.checkServerTrusted(new X509Certificate[]{material.certificate()}, "RSA");
        assertNull(trustManager.lastRejection());
        assertFalse(trustManager.rejected());

        CertificateException failure = assertThrows(CertificateException.class,
                () -> trustManager.checkServerTrusted(new X509Certificate[]{other.certificate()}, "RSA"));
        assertTrue(failure.getMessage().contains("fingerprint mismatch"));
        assertNotNull(trustManager.lastRejection());
        assertEquals(SecurityFailureReason.PIN_MISMATCH, trustManager.lastRejection().reason());
        assertTrue(trustManager.rejected());

        // A successful check clears the marker; authType is deliberately ignored.
        trustManager.checkServerTrusted(new X509Certificate[]{material.certificate()}, "ECDSA");
        assertNull(trustManager.lastRejection());

        PinnedTrustManager empty = new PinnedTrustManager(material.pin());
        assertThrows(CertificateException.class, () -> empty.checkServerTrusted(new X509Certificate[0], "RSA"));
        assertEquals(SecurityFailureReason.NO_SERVER_CERTIFICATE, empty.lastRejection().reason());
    }

    @Test
    void generatesServerIdentityWithSpacesInCommonNameAndIpAndDnsSans() throws Exception {
        // This mirrors QuicServerService's production identity generation call.
        QuicTls.KeyMaterial material = QuicTls.generateSelfSigned(
                "LSF QUIC Server", Duration.ofDays(3650), List.of("localhost", "127.0.0.1"));
        assertTrue(material.certificate().getSubjectX500Principal().getName().contains("CN=LSF QUIC Server"));
        List<?> entries = material.certificate().getSubjectAlternativeNames().stream()
                .map(entry -> List.of(entry.get(0), entry.get(1)))
                .toList();
        assertTrue(entries.contains(List.of(2, "localhost")));
        // Kwik/agent15's DefaultHostnameVerifier only reads dNSName; the self-signed generator
        // therefore also emits the literal as a DNS SAN. The proper IP SAN (type 7) is present too.
        assertTrue(entries.contains(List.of(2, "127.0.0.1")));
        assertTrue(entries.contains(List.of(7, "127.0.0.1")));
        assertTrue(material.pin().matches(material.certificate()));
        material.certificate().checkValidity();
    }
}
