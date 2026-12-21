package top.lsfstudio.quic.transport;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Phase 4E pure unit tests for the bounded two-pin rotation policy: entry grammar,
 * current/previous evaluation at the expiry boundary, resolver warnings/backward
 * compatibility, and the trust manager's security rejections with a fixed clock.
 */
class PinRotationPolicyTest {

    private static final String HEX_A = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";
    private static final String HEX_B = "b1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";
    private static final String HEX_C = "c1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";
    private static final String ENDPOINT = "play.example.com:25565";
    private static final Instant FIXED_UNTIL = Instant.parse("2027-01-15T00:00:00Z");

    private static QuicTls.KeyMaterial oldIdentity;
    private static QuicTls.KeyMaterial newIdentity;
    private static QuicTls.KeyMaterial rogueIdentity;

    @BeforeAll
    static void generateIdentities() throws Exception {
        oldIdentity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(30));
        newIdentity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(30));
        rogueIdentity = QuicTls.generateSelfSigned("localhost", Duration.ofDays(30));
    }

    @Test
    void entryParserKeepsLegacyPlainSyntaxAndParsesPreviousWithExpiry() {
        CertificatePin legacyPin = CertificatePin.parse(ENDPOINT + "=" + HEX_A);
        TrustedPinEntry legacy = TrustedPinEntry.parse("  " + ENDPOINT + "=" + HEX_A + "  ");
        assertEquals(TrustedPinEntry.Role.CURRENT, legacy.role());
        assertFalse(legacy.isPrevious());
        assertNull(legacy.previousValidUntil());
        assertEquals(legacyPin, legacy.pin());
        assertFalse(legacy.isPreviousActiveAt(FIXED_UNTIL));

        TrustedPinEntry previous = TrustedPinEntry.parse(ENDPOINT + "=" + HEX_B + ";previous_until=2027-01-15T00:00:00Z");
        assertEquals(TrustedPinEntry.Role.PREVIOUS, previous.role());
        assertTrue(previous.isPrevious());
        assertEquals(FIXED_UNTIL, previous.previousValidUntil());
        assertEquals(HEX_B, previous.pin().hex());
        assertEquals(ENDPOINT, previous.pin().boundHost() + ":" + previous.pin().boundPort());
        assertTrue(previous.isPreviousActiveAt(FIXED_UNTIL.minusNanos(1)));
        assertFalse(previous.isPreviousActiveAt(FIXED_UNTIL));
        assertFalse(previous.isPreviousActiveAt(FIXED_UNTIL.plusSeconds(1)));

        // Whitespace around the attribute and an explicit numeric offset are accepted.
        TrustedPinEntry offset = TrustedPinEntry.parse(ENDPOINT + "=" + HEX_B + " ; previous_until = 2027-01-15T08:00:00+08:00 ");
        assertEquals(previous, offset);
        assertEquals(FIXED_UNTIL, offset.previousValidUntil());

        // Bare hex still parses at the entry level; the resolver rejects it as not endpoint-bound.
        TrustedPinEntry bare = TrustedPinEntry.parse(HEX_A);
        assertEquals(TrustedPinEntry.Role.CURRENT, bare.role());
        assertFalse(bare.pin().isEndpointBound());
    }

    @Test
    void entryParserRejectsMissingUnknownOrMalformedRotationAttributes() {
        String pin = ENDPOINT + "=" + HEX_A;
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(""));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse("   "));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(pin + ";"));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(pin + ";previous_until="));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(pin + ";previous_until"));
        // A misspelled/unsupported attribute must never collapse into a permanently trusted current pin.
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(pin + ";expires=2027-01-15T00:00:00Z"));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(pin + ";previous_until=2027-01-15T00:00:00Z;foo=bar"));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(pin + ";previous_until=2027-01-15T00:00:00Z;previous_until=2028-01-15T00:00:00Z"));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(pin + ";previous_until=2027-01-15T00:00:00"));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(pin + ";previous_until=2027-01-15"));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(pin + ";previous_until=not-a-date"));
        assertThrows(IllegalArgumentException.class, () -> TrustedPinEntry.parse(ENDPOINT + "=" + "zz".repeat(32) + ";previous_until=2027-01-15T00:00:00Z"));
        assertThrows(NullPointerException.class, () -> TrustedPinEntry.previous(CertificatePin.ofHex(HEX_A), null));
        assertThrows(NullPointerException.class, () -> TrustedPinEntry.parse(null));
    }

    @Test
    void policyAcceptsPreviousStrictlyBeforeExpiryAndCurrentRegardlessOfWindow() {
        CertificatePin current = CertificatePin.ofHex(HEX_A);
        CertificatePin previous = CertificatePin.ofHex(HEX_B);
        byte[] currentDigest = current.sha256();
        byte[] previousDigest = previous.sha256();
        byte[] unknownDigest = CertificatePin.ofHex(HEX_C).sha256();
        PinRotationPolicy policy = PinRotationPolicy.of(current, previous, FIXED_UNTIL);

        PinRotationPolicy.Match active = policy.match(previousDigest, FIXED_UNTIL.minusNanos(1));
        assertEquals(PinRotationPolicy.MatchKind.PREVIOUS, active.kind());
        assertEquals(previous, active.pin());
        assertTrue(active.accepted());

        PinRotationPolicy.Match boundary = policy.match(previousDigest, FIXED_UNTIL);
        assertEquals(PinRotationPolicy.MatchKind.PREVIOUS_EXPIRED, boundary.kind());
        assertEquals(previous, boundary.pin());
        assertFalse(boundary.accepted());

        PinRotationPolicy.Match after = policy.match(previousDigest, FIXED_UNTIL.plusSeconds(1));
        assertEquals(PinRotationPolicy.MatchKind.PREVIOUS_EXPIRED, after.kind());
        assertFalse(after.accepted());

        PinRotationPolicy.Match currentAfterWindow = policy.match(currentDigest, FIXED_UNTIL.plus(Duration.ofDays(3650)));
        assertEquals(PinRotationPolicy.MatchKind.CURRENT, currentAfterWindow.kind());
        assertEquals(current, currentAfterWindow.pin());
        assertTrue(currentAfterWindow.accepted());

        PinRotationPolicy.Match unknown = policy.match(unknownDigest, FIXED_UNTIL.minusSeconds(10));
        assertEquals(PinRotationPolicy.MatchKind.NONE, unknown.kind());
        assertNull(unknown.pin());
        assertFalse(unknown.accepted());
        PinRotationPolicy.Match nullDigest = policy.match(null, FIXED_UNTIL.minusSeconds(10));
        assertEquals(PinRotationPolicy.MatchKind.NONE, nullDigest.kind());

        assertTrue(policy.isPreviousActiveAt(FIXED_UNTIL.minusNanos(1)));
        assertFalse(policy.isPreviousActiveAt(FIXED_UNTIL));
        assertEquals(FIXED_UNTIL, policy.previousValidUntil().orElseThrow());

        PinRotationPolicy only = PinRotationPolicy.currentOnly(current);
        assertEquals(PinRotationPolicy.MatchKind.CURRENT, only.match(currentDigest, FIXED_UNTIL).kind());
        assertEquals(PinRotationPolicy.MatchKind.NONE, only.match(previousDigest, FIXED_UNTIL).kind());
        assertTrue(only.previousPin().isEmpty());
        assertTrue(only.previousValidUntil().isEmpty());
        assertFalse(only.isPreviousActiveAt(FIXED_UNTIL.minusSeconds(1)));

        assertThrows(NullPointerException.class, () -> PinRotationPolicy.of(current, previous, null));
        assertThrows(NullPointerException.class, () -> PinRotationPolicy.of(current, null, FIXED_UNTIL));
        assertThrows(IllegalArgumentException.class, () -> PinRotationPolicy.of(current, CertificatePin.ofHex(HEX_A), FIXED_UNTIL),
                "a repeated fingerprint could never expire because the current match always wins");
        assertThrows(IllegalArgumentException.class, () -> PinRotationPolicy.of(
                CertificatePin.forEndpoint("play.example.com", 25565, HEX_A),
                CertificatePin.forEndpoint("play.example.com", 25565, HEX_A), FIXED_UNTIL));
    }

    @Test
    void policyScopeRequiresAllPinsAndUnbindingPreservesPreviousAndExpiry() {
        PinRotationPolicy bound = PinRotationPolicy.of(
                CertificatePin.forEndpoint("play.example.com", 25565, HEX_A),
                CertificatePin.forEndpoint("PLAY.example.com", 25565, HEX_B),
                FIXED_UNTIL);
        assertTrue(bound.appliesTo("play.example.com", 25565));
        assertTrue(bound.appliesTo("PLAY.EXAMPLE.COM", 25565));
        assertFalse(bound.appliesTo("play.example.com", 25566));
        assertFalse(bound.appliesTo("other.example.com", 25565));

        // If either pin is bound to a different endpoint, the whole policy is rejected.
        PinRotationPolicy otherPrevious = PinRotationPolicy.of(
                CertificatePin.forEndpoint("play.example.com", 25565, HEX_A),
                CertificatePin.forEndpoint("other.example.com", 25565, HEX_B), FIXED_UNTIL);
        assertFalse(otherPrevious.appliesTo("play.example.com", 25565));
        PinRotationPolicy otherCurrent = PinRotationPolicy.of(
                CertificatePin.forEndpoint("other.example.com", 25565, HEX_A),
                CertificatePin.forEndpoint("play.example.com", 25565, HEX_B), FIXED_UNTIL);
        assertFalse(otherCurrent.appliesTo("play.example.com", 25565));

        PinRotationPolicy dialPolicy = bound.withoutEndpointBinding();
        assertNotEquals(bound, dialPolicy);
        assertTrue(dialPolicy.appliesTo("127.0.0.1", 12345));
        assertFalse(dialPolicy.currentPin().isEndpointBound());
        assertFalse(dialPolicy.previousPin().orElseThrow().isEndpointBound());
        assertEquals(HEX_A, dialPolicy.currentPin().hex());
        assertEquals(HEX_B, dialPolicy.previousPin().orElseThrow().hex());
        assertEquals(FIXED_UNTIL, dialPolicy.previousValidUntil().orElseThrow());
        assertTrue(dialPolicy == dialPolicy.withoutEndpointBinding());
        assertEquals(PinRotationPolicy.MatchKind.PREVIOUS_EXPIRED, dialPolicy.match(CertificatePin.ofHex(HEX_B).sha256(), FIXED_UNTIL).kind());

        PinRotationPolicy unbound = PinRotationPolicy.of(CertificatePin.ofHex(HEX_A), CertificatePin.ofHex(HEX_B), FIXED_UNTIL);
        assertTrue(unbound == unbound.withoutEndpointBinding());
    }

    @Test
    void resolverKeepsLegacyCurrentOnlyAndCombinesCurrentWithBoundedPreviousInAnyOrder() {
        String currentSpec = ENDPOINT + "=" + HEX_A;
        String previousSpec = ENDPOINT + "=" + HEX_B + ";previous_until=2027-01-15T00:00:00Z";

        ServerPinResolver.Resolution legacy = ServerPinResolver.resolveForEndpoint(List.of(currentSpec), "play.example.com", 25565);
        assertTrue(legacy.hasPolicy());
        assertEquals(ServerPinResolver.Status.CONFIGURED, legacy.status());
        assertNull(legacy.problem());
        assertTrue(legacy.warnings().isEmpty(), legacy.warnings().toString());
        assertEquals(CertificatePin.parse(currentSpec), legacy.policy().currentPin());
        assertTrue(legacy.policy().previousPin().isEmpty());
        assertTrue(legacy.policy().previousValidUntil().isEmpty());

        ServerPinResolver.Resolution both = ServerPinResolver.resolveForEndpoint(
                List.of(currentSpec, previousSpec), "PLAY.EXAMPLE.COM", 25565);
        assertTrue(both.hasPolicy());
        assertEquals(ServerPinResolver.Status.CONFIGURED, both.status());
        assertTrue(both.warnings().isEmpty(), both.warnings().toString());
        assertEquals(HEX_A, both.policy().currentPin().hex());
        assertEquals(HEX_B, both.policy().previousPin().orElseThrow().hex());
        assertEquals(FIXED_UNTIL, both.policy().previousValidUntil().orElseThrow());

        ServerPinResolver.Resolution reversed = ServerPinResolver.resolveForEndpoint(
                List.of(previousSpec, currentSpec), "play.example.com", 25565);
        assertTrue(reversed.hasPolicy());
        assertEquals(ServerPinResolver.Status.CONFIGURED, reversed.status());
        assertTrue(reversed.warnings().isEmpty(), reversed.warnings().toString());
        assertEquals(both.policy(), reversed.policy());

        ServerPinResolver.Resolution none = ServerPinResolver.resolveForEndpoint(List.of(), "play.example.com", 25565);
        assertFalse(none.hasPolicy());
        assertEquals(ServerPinResolver.Status.UNCONFIGURED, none.status());
        assertNull(none.problem());
        assertTrue(none.warnings().isEmpty());
        ServerPinResolver.Resolution nullEntries = ServerPinResolver.resolveForEndpoint(null, "play.example.com", 25565);
        assertFalse(nullEntries.hasPolicy());
        assertEquals(ServerPinResolver.Status.UNCONFIGURED, nullEntries.status());
    }

    @Test
    void resolverWarnsAndNeverTrustsInvalidUnboundOrPreviousOnlyEntries() {
        // A misspelled rotation attribute must not become a current pin.
        ServerPinResolver.Resolution badAttribute = ServerPinResolver.resolveForEndpoint(
                List.of(ENDPOINT + "=" + HEX_A + ";expires=2027-01-15T00:00:00Z"), "play.example.com", 25565);
        assertFalse(badAttribute.hasPolicy());
        assertEquals(ServerPinResolver.Status.MISCONFIGURED, badAttribute.status());
        assertTrue(badAttribute.isMisconfigured());
        assertNotNull(badAttribute.problem());
        assertTrue(badAttribute.problem().contains("no usable current pin"), badAttribute.problem());
        assertTrue(badAttribute.problem().contains("malformed pin entry"), badAttribute.problem());
        assertEquals(1, badAttribute.warnings().size());
        assertTrue(badAttribute.warnings().get(0).contains("ignoring invalid client pin entry"));

        ServerPinResolver.Resolution badInstant = ServerPinResolver.resolveForEndpoint(
                List.of(ENDPOINT + "=" + HEX_B + ";previous_until=2027-01-15T00:00:00"), "play.example.com", 25565);
        assertFalse(badInstant.hasPolicy());
        assertEquals(ServerPinResolver.Status.MISCONFIGURED, badInstant.status());
        assertTrue(badInstant.warnings().get(0).contains("ignoring invalid client pin entry"));

        // A previous pin is never accepted on its own: it needs a current pin in the same endpoint config.
        ServerPinResolver.Resolution previousOnly = ServerPinResolver.resolveForEndpoint(
                List.of(ENDPOINT + "=" + HEX_B + ";previous_until=2027-01-15T00:00:00Z"), "play.example.com", 25565);
        assertFalse(previousOnly.hasPolicy());
        assertEquals(ServerPinResolver.Status.MISCONFIGURED, previousOnly.status());
        assertTrue(previousOnly.isMisconfigured());
        assertNotNull(previousOnly.problem());
        assertTrue(previousOnly.problem().contains("only a previous pin"), previousOnly.problem());
        assertEquals(1, previousOnly.warnings().size());
        assertTrue(previousOnly.warnings().get(0).contains("without a current pin"));

        List<String> mixedEntries = Arrays.asList(
                "",
                "   ",
                null,
                HEX_C,
                "other.example.com:25565=" + HEX_C,
                "play.example.com:25566=" + HEX_C,
                "not a pin spec",
                ENDPOINT + "=" + HEX_A);
        ServerPinResolver.Resolution mixed = ServerPinResolver.resolveForEndpoint(mixedEntries, "play.example.com", 25565);
        assertTrue(mixed.hasPolicy());
        assertEquals(ServerPinResolver.Status.CONFIGURED, mixed.status());
        assertNull(mixed.problem());
        assertEquals(HEX_A, mixed.policy().currentPin().hex());
        assertTrue(mixed.policy().previousPin().isEmpty());
        assertEquals(3, mixed.warnings().size(), mixed.warnings().toString());
        assertTrue(mixed.warnings().stream().anyMatch(w -> w.contains("endpoint-independent")));
        assertTrue(mixed.warnings().stream().anyMatch(w -> w.contains("ignoring invalid client pin entry 'null'")));
        assertTrue(mixed.warnings().stream().anyMatch(w -> w.contains("ignoring invalid client pin entry 'not a pin spec'")));
    }

    @Test
    void resolverFailsClosedOnlyWhenPinIntentTargetsTheEndpoint() {
        // Malformed entries for another endpoint must not poison this endpoint.
        ServerPinResolver.Resolution otherEndpoint = ServerPinResolver.resolveForEndpoint(
                List.of("other.example.com:25565=" + "zz".repeat(32)), "play.example.com", 25565);
        assertEquals(ServerPinResolver.Status.UNCONFIGURED, otherEndpoint.status());
        assertNull(otherEndpoint.policy());
        assertNull(otherEndpoint.problem());

        // Unattributable garbage / bare hex do not target an endpoint: warning only, legacy unconfigured path.
        ServerPinResolver.Resolution unattributable = ServerPinResolver.resolveForEndpoint(
                List.of("not a pin spec", "zz".repeat(32), HEX_C), "play.example.com", 25565);
        assertEquals(ServerPinResolver.Status.UNCONFIGURED, unattributable.status());
        assertNull(unattributable.policy());
        assertNull(unattributable.problem());
        assertEquals(3, unattributable.warnings().size(), unattributable.warnings().toString());

        ServerPinResolver.Resolution otherPort = ServerPinResolver.resolveForEndpoint(
                List.of("play.example.com:25566=" + "zz".repeat(32)), "play.example.com", 25565);
        assertEquals(ServerPinResolver.Status.UNCONFIGURED, otherPort.status());

        // Malformed current entries targeting this endpoint must fail closed, never be treated as unconfigured.
        ServerPinResolver.Resolution badFingerprint = ServerPinResolver.resolveForEndpoint(
                List.of(ENDPOINT + "=" + "zz".repeat(32)), "play.example.com", 25565);
        assertEquals(ServerPinResolver.Status.MISCONFIGURED, badFingerprint.status());
        assertTrue(badFingerprint.problem().contains("malformed pin entry"), badFingerprint.problem());
        assertTrue(badFingerprint.problem().contains(ENDPOINT), badFingerprint.problem());

        ServerPinResolver.Resolution noEquals = ServerPinResolver.resolveForEndpoint(
                List.of(ENDPOINT), "play.example.com", 25565);
        assertEquals(ServerPinResolver.Status.MISCONFIGURED, noEquals.status());
        assertTrue(noEquals.problem().contains("malformed pin entry"), noEquals.problem());

        ServerPinResolver.Resolution badPreviousInstant = ServerPinResolver.resolveForEndpoint(
                List.of(ENDPOINT + "=" + HEX_B + ";previous_until=not-a-date"), "play.example.com", 25565);
        assertEquals(ServerPinResolver.Status.MISCONFIGURED, badPreviousInstant.status());

        ServerPinResolver.Resolution ipv6 = ServerPinResolver.resolveForEndpoint(
                List.of("[::1]:25565=" + "zz".repeat(32)), "::1", 25565);
        assertEquals(ServerPinResolver.Status.MISCONFIGURED, ipv6.status());

        // With a valid current pin, an extra malformed entry is warning-only: TLS still authenticates via current.
        ServerPinResolver.Resolution validCurrentPlusMalformed = ServerPinResolver.resolveForEndpoint(
                List.of(ENDPOINT + "=" + HEX_A, ENDPOINT + "=" + "zz".repeat(32)), "play.example.com", 25565);
        assertEquals(ServerPinResolver.Status.CONFIGURED, validCurrentPlusMalformed.status());
        assertEquals(HEX_A, validCurrentPlusMalformed.policy().currentPin().hex());
        assertNull(validCurrentPlusMalformed.problem());
        assertTrue(validCurrentPlusMalformed.warnings().stream()
                .anyMatch(w -> w.contains("ignoring invalid client pin entry")));
    }

    @Test
    void resolverUsesFirstCurrentAndFirstPreviousAndDropsRedundantPrevious() {
        ServerPinResolver.Resolution duplicates = ServerPinResolver.resolveForEndpoint(List.of(
                ENDPOINT + "=" + HEX_A,
                ENDPOINT + "=" + HEX_C,
                ENDPOINT + "=" + HEX_B + ";previous_until=2027-01-15T00:00:00Z",
                ENDPOINT + "=" + HEX_C + ";previous_until=2028-01-15T00:00:00Z"),
                "play.example.com", 25565);
        assertTrue(duplicates.hasPolicy());
        assertEquals(ServerPinResolver.Status.CONFIGURED, duplicates.status());
        assertEquals(HEX_A, duplicates.policy().currentPin().hex());
        assertEquals(HEX_B, duplicates.policy().previousPin().orElseThrow().hex());
        assertEquals(FIXED_UNTIL, duplicates.policy().previousValidUntil().orElseThrow());
        assertEquals(2, duplicates.warnings().size(), duplicates.warnings().toString());
        assertTrue(duplicates.warnings().stream().anyMatch(w -> w.contains("multiple current pins")));
        assertTrue(duplicates.warnings().stream().anyMatch(w -> w.contains("multiple previous pins")));

        // Repeating the current fingerprint as a previous entry cannot fake an expiry:
        // the current match always wins, so the redundant previous entry is ignored with a warning.
        ServerPinResolver.Resolution repeated = ServerPinResolver.resolveForEndpoint(List.of(
                ENDPOINT + "=" + HEX_A,
                ENDPOINT + "=" + HEX_A + ";previous_until=2027-01-15T00:00:00Z"),
                "play.example.com", 25565);
        assertTrue(repeated.hasPolicy());
        assertEquals(ServerPinResolver.Status.CONFIGURED, repeated.status());
        assertEquals(HEX_A, repeated.policy().currentPin().hex());
        assertTrue(repeated.policy().previousPin().isEmpty());
        assertEquals(1, repeated.warnings().size());
        assertTrue(repeated.warnings().get(0).contains("repeats the current fingerprint"));
    }

    @Test
    void trustManagerAcceptsActivePreviousRejectsExpiredPreviousAndNeverLearnsUnknownFingerprint() throws Exception {
        Instant until = Instant.now().plus(Duration.ofHours(2));
        PinRotationPolicy policy = PinRotationPolicy.of(newIdentity.pin(), oldIdentity.pin(), until);

        PinnedTrustManager active = new PinnedTrustManager(policy, Clock.fixed(until.minusNanos(1), ZoneOffset.UTC));
        active.checkServerTrusted(new X509Certificate[]{oldIdentity.certificate()}, "RSA");
        assertNull(active.lastRejection());
        assertFalse(active.rejected());
        assertEquals(newIdentity.pin(), active.pin(), "pin() keeps returning the current pin");
        assertEquals(policy, active.policy());
        active.checkServerTrusted(new X509Certificate[]{newIdentity.certificate()}, "RSA");
        assertNull(active.lastRejection());

        CertificateException rogue = assertThrows(CertificateException.class,
                () -> active.checkServerTrusted(new X509Certificate[]{rogueIdentity.certificate()}, "RSA"));
        assertEquals(SecurityFailureReason.PIN_MISMATCH, active.lastRejection().reason());
        assertTrue(rogue.getMessage().contains("fingerprint mismatch"), rogue.getMessage());
        assertTrue(rogue.getMessage().contains(newIdentity.pin().hex()));
        assertTrue(rogue.getMessage().contains(oldIdentity.pin().hex()));
        assertTrue(rogue.getMessage().contains("out-of-band"), rogue.getMessage());
        // A successful check clears the rejection marker.
        active.checkServerTrusted(new X509Certificate[]{oldIdentity.certificate()}, "RSA");
        assertNull(active.lastRejection());

        PinnedTrustManager atBoundary = new PinnedTrustManager(policy, Clock.fixed(until, ZoneOffset.UTC));
        CertificateException expired = assertThrows(CertificateException.class,
                () -> atBoundary.checkServerTrusted(new X509Certificate[]{oldIdentity.certificate()}, "RSA"));
        assertEquals(SecurityFailureReason.PREVIOUS_PIN_EXPIRED, atBoundary.lastRejection().reason());
        assertTrue(atBoundary.rejected());
        assertTrue(expired.getMessage().contains("expired at " + until), expired.getMessage());
        // The current pin still works after the previous window closed and clears the marker.
        atBoundary.checkServerTrusted(new X509Certificate[]{newIdentity.certificate()}, "RSA");
        assertNull(atBoundary.lastRejection());

        PinnedTrustManager after = new PinnedTrustManager(policy, Clock.fixed(until.plusSeconds(1), ZoneOffset.UTC));
        assertThrows(CertificateException.class,
                () -> after.checkServerTrusted(new X509Certificate[]{oldIdentity.certificate()}, "RSA"));
        assertEquals(SecurityFailureReason.PREVIOUS_PIN_EXPIRED, after.lastRejection().reason());

        // The legacy single-pin constructor is current-only: the old certificate is simply mismatched.
        PinnedTrustManager legacy = new PinnedTrustManager(newIdentity.pin());
        assertThrows(CertificateException.class,
                () -> legacy.checkServerTrusted(new X509Certificate[]{oldIdentity.certificate()}, "RSA"));
        assertEquals(SecurityFailureReason.PIN_MISMATCH, legacy.lastRejection().reason());
        assertEquals(newIdentity.pin(), legacy.pin());
        assertTrue(legacy.policy().previousPin().isEmpty());
    }

    @Test
    void trustManagerStillRejectsExpiredOrNotYetValidLeafEvenWhenTheFingerprintMatches() throws Exception {
        QuicTls.KeyMaterial expiredLeaf = generateIdentity("expired",
                Instant.now().minus(Duration.ofDays(30)), Instant.now().minus(Duration.ofDays(1)));
        QuicTls.KeyMaterial futureLeaf = generateIdentity("future",
                Instant.now().plus(Duration.ofDays(10)), Instant.now().plus(Duration.ofDays(30)));
        Instant until = Instant.now().plus(Duration.ofHours(1));

        PinnedTrustManager previousExpiredLeaf = new PinnedTrustManager(
                PinRotationPolicy.of(newIdentity.pin(), expiredLeaf.pin(), until));
        CertificateException expired = assertThrows(CertificateException.class,
                () -> previousExpiredLeaf.checkServerTrusted(new X509Certificate[]{expiredLeaf.certificate()}, "RSA"));
        assertEquals(SecurityFailureReason.CERTIFICATE_EXPIRED, previousExpiredLeaf.lastRejection().reason());
        assertTrue(expired.getMessage().contains("expired"), expired.getMessage());

        PinnedTrustManager currentExpiredLeaf = new PinnedTrustManager(expiredLeaf.pin());
        assertThrows(CertificateException.class,
                () -> currentExpiredLeaf.checkServerTrusted(new X509Certificate[]{expiredLeaf.certificate()}, "RSA"));
        assertEquals(SecurityFailureReason.CERTIFICATE_EXPIRED, currentExpiredLeaf.lastRejection().reason());

        PinnedTrustManager previousFutureLeaf = new PinnedTrustManager(
                PinRotationPolicy.of(newIdentity.pin(), futureLeaf.pin(), until));
        assertThrows(CertificateException.class,
                () -> previousFutureLeaf.checkServerTrusted(new X509Certificate[]{futureLeaf.certificate()}, "RSA"));
        assertEquals(SecurityFailureReason.CERTIFICATE_NOT_YET_VALID, previousFutureLeaf.lastRejection().reason());

        // The same match through the current pin is also subject to certificate validity.
        PinnedTrustManager currentFutureLeaf = new PinnedTrustManager(futureLeaf.pin());
        assertThrows(CertificateException.class,
                () -> currentFutureLeaf.checkServerTrusted(new X509Certificate[]{futureLeaf.certificate()}, "RSA"));
        assertEquals(SecurityFailureReason.CERTIFICATE_NOT_YET_VALID, currentFutureLeaf.lastRejection().reason());
    }

    private static QuicTls.KeyMaterial generateIdentity(String commonName, Instant notBefore, Instant notAfter) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        X500Name subject = new X500Name("CN=" + commonName);
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject, BigInteger.valueOf(System.nanoTime()), Date.from(notBefore), Date.from(notAfter),
                subject, keyPair.getPublic());
        BouncyCastleProvider provider = new BouncyCastleProvider();
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").setProvider(provider).build(keyPair.getPrivate());
        X509Certificate certificate = new JcaX509CertificateConverter().setProvider(provider)
                .getCertificate(builder.build(signer));
        return new QuicTls.KeyMaterial(certificate, keyPair.getPrivate());
    }
}
