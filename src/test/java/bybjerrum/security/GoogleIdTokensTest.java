package bybjerrum.security;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTCreator;
import com.auth0.jwt.algorithms.Algorithm;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import io.javalin.http.UnauthorizedResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.interfaces.RSAPrivateKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class GoogleIdTokensTest {
    private static final String CLIENT = "bornquiz-test-client";
    private static final Instant NOW = Instant.parse("2026-01-01T12:00:00Z");
    private static Algorithm signingKey;
    private static GoogleIdTokens tokens;

    @BeforeAll
    static void createLocalGoogleKey(@TempDir Path directory) throws Exception {
        var executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
        var keytool = Path.of(System.getProperty("java.home"), "bin", executable);
        var storePath = directory.resolve("test-key.p12");
        var process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "test",
                "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=BornQuiz Google test",
                "-validity", "1", "-storetype", "PKCS12", "-keystore", storePath.toString(),
                "-storepass", "test-only", "-noprompt")
                .redirectErrorStream(true).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Timed out generating the temporary signing key");
        }
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes()));

        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(storePath)) {
            store.load(input, "test-only".toCharArray());
        }
        signingKey = Algorithm.RSA256(null, (RSAPrivateKey) store.getKey("test", "test-only".toCharArray()));
        byte[] certificate = store.getCertificate("test").getEncoded();
        String pem = "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(certificate)
                + "\n-----END CERTIFICATE-----";
        String certificates = new ObjectMapper().writeValueAsString(Map.of("test-key", pem));
        var transport = new MockHttpTransport.Builder().setLowLevelHttpResponse(new MockLowLevelHttpResponse()
                .setContentType("application/json").setContent(certificates).addHeader("Cache-Control", "public, max-age=3600"))
                .build();
        tokens = new GoogleIdTokens(CLIENT, Clock.fixed(NOW, ZoneOffset.UTC), transport);
    }

    @Test
    void acceptsSignedGoogleIdentityWithOurAudienceAndVerifiedEmail() {
        assertEquals(new GoogleLogin.Identity("google-subject", "peter@example.test", "login-challenge"),
                tokens.verify(credential().sign(signingKey)));
        assertEquals("google-subject", tokens.verify(credential().withIssuer("accounts.google.com")
                .sign(signingKey)).subject());
    }

    @Test
    void acceptsIssuanceUpToThirtySecondsInTheFuture() {
        assertEquals("google-subject", tokens.verify(credential().withIssuedAt(NOW.plusSeconds(29))
                .sign(signingKey)).subject());
        assertEquals("google-subject", tokens.verify(credential().withIssuedAt(NOW.plusSeconds(30))
                .sign(signingKey)).subject());
        assertRejected(credential().withIssuedAt(NOW.plusSeconds(31)));
    }

    @Test
    void rejectsExpiredTokensEvenWithinClockSkew() {
        assertRejected(credential().withIssuedAt(NOW.minusSeconds(30)).withExpiresAt(NOW));
        assertRejected(credential().withIssuedAt(NOW.minusSeconds(30)).withExpiresAt(NOW.minusSeconds(1)));
    }

    @Test
    void rejectsDifferentAudiencesAndIssuers() {
        assertRejected(credential().withAudience("another-client"));
        assertRejected(credential().withIssuer("https://other.example.test"));
    }

    @Test
    void rejectsUnverifiedEmailMissingSubjectAndCredentialWithoutNonce() {
        assertRejected(credential().withClaim("email_verified", false));
        assertRejected(credential().withSubject(" "));
        assertRejected(credential().withNullClaim("nonce"));
    }

    @Test
    void rejectsMalformedCredentialsAndUntrustedSignatures() throws Exception {
        assertThrows(UnauthorizedResponse.class, () -> tokens.verify("not.a.credential"));
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var fakeKey = Algorithm.RSA256(null, (RSAPrivateKey) generator.generateKeyPair().getPrivate());
        assertThrows(UnauthorizedResponse.class, () -> tokens.verify(credential().sign(fakeKey)));
    }

    private static void assertRejected(JWTCreator.Builder credential) {
        assertThrows(UnauthorizedResponse.class, () -> tokens.verify(credential.sign(signingKey)));
    }

    private static JWTCreator.Builder credential() {
        return JWT.create().withKeyId("test-key").withIssuer("https://accounts.google.com")
                .withAudience(CLIENT).withIssuedAt(NOW.minusSeconds(1)).withExpiresAt(NOW.plusSeconds(60))
                .withSubject("google-subject").withClaim("email", "peter@example.test")
                .withClaim("email_verified", true).withClaim("nonce", "login-challenge");
    }
}
