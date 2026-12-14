package bybjerrum.security;

import io.javalin.http.ServiceUnavailableResponse;
import io.javalin.http.UnauthorizedResponse;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.UUID;

public class GoogleLogin {
    public static final Duration LIFETIME = Duration.ofMinutes(10);
    private static final int MAX_PENDING = 2_048;
    private final LinkedHashMap<String, Attempt> pending = new LinkedHashMap<>();
    private final Clock clock;
    private final Verifier verifier;

    @FunctionalInterface
    public interface Verifier {
        Identity verify(String credential);
    }

    public record Identity(String subject, String email, String nonce) {}
    private record Attempt(String browser, Instant expiresAt, Identity identity) {}

    public GoogleLogin(Clock clock, Verifier verifier) {
        this.clock = clock;
        this.verifier = verifier;
    }

    public String challenge(String browser) {
        if (verifier == null) throw new ServiceUnavailableResponse("Google-login er ikke tilgængeligt lige nu.");
        return issue(browser, null);
    }

    public Identity verify(String browser, String credential) {
        if (browser == null || credential == null || credential.isBlank() || credential.length() > 8_192) {
            throw invalidLogin();
        }
        if (verifier == null) throw new ServiceUnavailableResponse("Google-login er ikke tilgængeligt lige nu.");
        Identity identity = verifier.verify(credential);
        take(browser, identity.nonce(), false);
        return identity;
    }

    public String prepareRegistration(String browser, Identity identity) {
        return issue(browser, identity);
    }

    public Identity finishRegistration(String browser, String registrationId) {
        return take(browser, registrationId, true).identity();
    }

    private synchronized String issue(String browser, Identity identity) {
        Instant now = clock.instant();
        pending.values().removeIf(attempt -> !now.isBefore(attempt.expiresAt()));
        if (pending.size() >= MAX_PENDING) {
            throw new ServiceUnavailableResponse("Google-login er optaget. Prøv igen om lidt.");
        }
        String id = UUID.randomUUID().toString();
        pending.put(id, new Attempt(browser, now.plus(LIFETIME), identity));
        return id;
    }

    private synchronized Attempt take(String browser, String id, boolean registration) {
        Attempt attempt = pending.get(id);
        if (browser == null || attempt == null || !attempt.browser().equals(browser)
                || !clock.instant().isBefore(attempt.expiresAt()) || (attempt.identity() != null) != registration) {
            throw invalidLogin();
        }
        pending.remove(id);
        return attempt;
    }

    public static UnauthorizedResponse invalidLogin() {
        return new UnauthorizedResponse("Google-login kunne ikke bekræftes. Prøv at logge ind med Google igen.");
    }
}
