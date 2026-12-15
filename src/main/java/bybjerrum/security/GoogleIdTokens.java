package bybjerrum.security;

import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdTokenVerifier;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import io.javalin.http.ServiceUnavailableResponse;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.util.List;

public class GoogleIdTokens implements GoogleLogin.Verifier {
    private static final long GOOGLE_CLOCK_SKEW_SECONDS = 30;
    private final GoogleIdTokenVerifier verifier;
    private final Clock clock;

    public static GoogleIdTokens configured(String clientId, Clock clock) {
        return clientId == null || clientId.isBlank() ? null
                : new GoogleIdTokens(clientId.strip(), clock, new NetHttpTransport());
    }

    GoogleIdTokens(String clientId, Clock clock, HttpTransport transport) {
        this.clock = clock;
        verifier = new GoogleIdTokenVerifier.Builder(transport, GsonFactory.getDefaultInstance())
                .setAudience(List.of(clientId))
                .setClock(clock::millis)
                .setAcceptableTimeSkewSeconds(GOOGLE_CLOCK_SKEW_SECONDS)
                .build();
    }

    @Override
    public GoogleLogin.Identity verify(String credential) {
        GoogleIdToken token;
        try {
            token = GoogleIdToken.parse(verifier.getJsonFactory(), credential);
        } catch (IOException | RuntimeException e) {
            throw GoogleLogin.invalidLogin();
        }

        var payload = token.getPayload();
        Long expiry = payload.getExpirationTimeSeconds();
        // Keep expiration strict even though the library applies the clock skew to both timestamps.
        if (expiry == null || expiry <= clock.instant().getEpochSecond() || payload.getIssuedAtTimeSeconds() == null) {
            throw GoogleLogin.invalidLogin();
        }
        try {
            if (!verifier.verify(token)) throw GoogleLogin.invalidLogin();
        } catch (IOException e) {
            throw new ServiceUnavailableResponse("Google-login er ikke tilgængeligt lige nu. Prøv igen senere.");
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw GoogleLogin.invalidLogin();
        }

        String subject = payload.getSubject();
        String email = payload.getEmail();
        Object nonce = payload.get("nonce");
        if (!Boolean.TRUE.equals(payload.getEmailVerified()) || subject == null || subject.isBlank()
                || subject.length() > 255 || email == null || email.isBlank()
                || !(nonce instanceof String nonceValue) || nonceValue.isBlank()) {
            throw GoogleLogin.invalidLogin();
        }
        return new GoogleLogin.Identity(subject, email, nonceValue);
    }
}
