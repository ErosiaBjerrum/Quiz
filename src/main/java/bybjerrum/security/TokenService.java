package bybjerrum.security;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.interfaces.DecodedJWT;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

public class TokenService {
    private final Algorithm algorithm;
    private final Clock clock;
    private final JWTVerifier verifier;

    public record Access(Long userId, UUID sessionId) {}

    public TokenService() {
        this(requiredSecret());
    }

    private static String requiredSecret() {
        String secret = System.getenv("JWT_SECRET");
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("JWT_SECRET environment variable is missing");
        }
        return secret;
    }

    public TokenService(String secret) {
        this(secret, Clock.systemUTC());
    }

    public TokenService(String secret, Clock clock) {
        algorithm = Algorithm.HMAC256(secret);
        this.clock = clock;
        verifier = ((JWTVerifier.BaseVerification) JWT.require(algorithm)
                .withIssuer("BornQuiz")
                .withClaimPresence("sub")
                .withClaimPresence("sid")
                .withClaimPresence("exp")).build(clock);
    }

    public String generateToken(Long userId, UUID sessionId) {
        Instant now = clock.instant();
        return JWT.create()
                .withIssuer("BornQuiz")
                .withSubject(userId.toString())
                .withClaim("sid", sessionId.toString())
                .withIssuedAt(now)
                .withExpiresAt(now.plus(15, ChronoUnit.MINUTES))
                .sign(algorithm);
    }

    public Access verifyToken(String token) {
        DecodedJWT decoded = verifier.verify(token);
        return new Access(Long.valueOf(decoded.getSubject()), UUID.fromString(decoded.getClaim("sid").asString()));
    }
}
