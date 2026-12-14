package bybjerrum.security;

import bybjerrum.entity.User;
import io.javalin.http.HttpResponseException;
import io.javalin.http.UnauthorizedResponse;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

public class LoginAttempts {
    private static final Duration WINDOW = Duration.ofMinutes(15);
    private final Map<Key, ArrayDeque<Instant>> failures = new ConcurrentHashMap<>();
    private final AtomicReference<Instant> nextCleanup = new AtomicReference<>(Instant.MIN);
    private final Clock clock;

    public LoginAttempts(Clock clock) {
        this.clock = clock;
    }

    private record Key(String address, String email) {}

    public User authenticate(String address, String email, Supplier<User> checkCredentials) {
        cleanOldFailures();
        AtomicReference<User> authenticated = new AtomicReference<>();
        failures.compute(new Key(address, email), (key, previous) -> {
            ArrayDeque<Instant> attempts = previous == null ? new ArrayDeque<>() : previous;
            discardOld(attempts);
            if (attempts.size() >= 5) {
                throw new HttpResponseException(429, "For mange loginforsøg. Prøv igen senere.", Map.of());
            }
            User user = checkCredentials.get();
            if (user != null) {
                authenticated.set(user);
                return null;
            }
            attempts.addLast(clock.instant());
            return attempts;
        });
        if (authenticated.get() == null) throw new UnauthorizedResponse("E-mail eller adgangskode er forkert.");
        return authenticated.get();
    }

    private void cleanOldFailures() {
        Instant now = clock.instant();
        Instant scheduled = nextCleanup.get();
        if (now.isBefore(scheduled) || !nextCleanup.compareAndSet(scheduled, now.plusSeconds(60))) return;
        failures.keySet().forEach(key -> failures.computeIfPresent(key, (existing, attempts) -> {
            discardOld(attempts);
            return attempts.isEmpty() ? null : attempts;
        }));
    }

    private void discardOld(ArrayDeque<Instant> attempts) {
        Instant cutoff = clock.instant().minus(WINDOW);
        while (!attempts.isEmpty() && !attempts.getFirst().isAfter(cutoff)) {
            attempts.removeFirst();
        }
    }
}
