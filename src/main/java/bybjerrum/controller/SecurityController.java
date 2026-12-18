package bybjerrum.controller;

import bybjerrum.dao.UserDAO;
import bybjerrum.dto.LoginRequestDTO;
import bybjerrum.dto.RegisterRequestDTO;
import bybjerrum.entity.User;
import bybjerrum.security.AuthSessions;
import bybjerrum.security.GoogleLogin;
import bybjerrum.security.LoginAttempts;
import bybjerrum.utils.AvatarIds;
import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.HttpResponseException;
import io.javalin.http.UnauthorizedResponse;
import org.hibernate.exception.ConstraintViolationException;
import org.mindrot.jbcrypt.BCrypt;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

public class SecurityController {
    private static final String COOKIE = "bornquiz_refresh";
    private static final String GOOGLE_COOKIE = "bornquiz_google";
    private static final String LOCAL_ORIGIN = "http://localhost:5173";
    private static final String PRODUCTION_ORIGIN = "https://quiz.bybjerrum.dk";
    private static final Pattern EMAIL = Pattern.compile(
            "[a-z0-9!#$%&'*+/=?^_\u0060{|}~-]+(?:\\.[a-z0-9!#$%&'*+/=?^_\u0060{|}~-]+)*"
                    + "@[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+");
    private static final String DUMMY_HASH = BCrypt.hashpw("dummy-password", BCrypt.gensalt(10));

    private final UserDAO users;
    private final AuthSessions sessions;
    private final GoogleLogin google;
    private final LoginAttempts attempts;
    private final Clock clock;
    private final boolean deployed;

    public SecurityController(UserDAO users, AuthSessions sessions, GoogleLogin google, Clock clock, boolean deployed) {
        this.users = users;
        this.sessions = sessions;
        this.google = google;
        this.attempts = new LoginAttempts(clock);
        this.clock = clock;
        this.deployed = deployed;
    }

    public List<String> allowedOrigins() {
        return List.of(deployed ? PRODUCTION_ORIGIN : LOCAL_ORIGIN);
    }

    public void register(Context ctx) {
        requireAuthRequest(ctx);
        RegisterRequestDTO request = readBody(ctx, RegisterRequestDTO.class);
        String email = normalizeEmail(request.getEmail());
        if (!validEmail(email)) throw new BadRequestResponse("Indtast en gyldig e-mailadresse.");

        String name = validateDisplayName(request.getDisplayName());
        String avatarId = AvatarIds.validate(request.getAvatarId());
        String password = request.getPassword();
        if (password == null || password.codePointCount(0, password.length()) < 8) {
            throw new BadRequestResponse("Adgangskoden skal have mindst 8 tegn.");
        }
        if (!fitsBcrypt(password)) throw new BadRequestResponse("Adgangskoden må fylde højst 72 byte.");
        if (!password.equals(request.getPasswordConfirmation())) {
            throw new BadRequestResponse("Adgangskoderne skal være ens.");
        }

        User user;
        try {
            user = users.createUser(email, name, password, avatarId);
        } catch (RuntimeException e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof ConstraintViolationException violation
                        && "uq_app_users_email".equalsIgnoreCase(violation.getConstraintName())) {
                    throw emailConflict();
                }
            }
            throw e;
        }
        startSession(ctx, user, 201);
    }

    public void login(Context ctx) {
        requireAuthRequest(ctx);
        LoginRequestDTO request = readBody(ctx, LoginRequestDTO.class);
        String email = normalizeEmail(request.getEmail());
        String password = request.getPassword();
        if (!validEmail(email) || password == null || password.isEmpty() || !fitsBcrypt(password)) {
            throw new BadRequestResponse("Indtast en gyldig e-mailadresse og adgangskode.");
        }

        User user = attempts.authenticate(clientAddress(ctx), email, () -> {
            User account = users.findByEmail(email);
            String hash = account == null ? null : account.getPasswordHash();
            boolean matches = BCrypt.checkpw(password, hash == null ? DUMMY_HASH : hash);
            return hash != null && matches ? account : null;
        });
        startSession(ctx, user, 200);
    }

    public void beginGoogleLogin(Context ctx) {
        requireAuthRequest(ctx);
        String browser = ctx.cookie(GOOGLE_COOKIE);
        if (browser == null || !browser.matches("[0-9a-f-]{36}")) browser = UUID.randomUUID().toString();
        String nonce = google.challenge(browser);
        setCookie(ctx, GOOGLE_COOKIE, "/auth/google", browser, GoogleLogin.LIFETIME.toSeconds() * 2);
        ctx.json(Map.of("nonce", nonce));
    }

    public void googleLogin(Context ctx) {
        requireAuthRequest(ctx);
        String browser = ctx.cookie(GOOGLE_COOKIE);
        GoogleCredential request = readBody(ctx, GoogleCredential.class);
        GoogleLogin.Identity identity = google.verify(browser, request.credential());
        User user = users.findByGoogleSubject(identity.subject());
        if (user != null) {
            startSession(ctx, user, 200);
            return;
        }

        String email = normalizeEmail(identity.email());
        if (!validEmail(email)) throw GoogleLogin.invalidLogin();
        if (users.findByEmail(email) != null) throw emailConflict();
        var normalized = new GoogleLogin.Identity(identity.subject(), email, identity.nonce());
        String registrationId = google.prepareRegistration(browser, normalized);
        ctx.status(202).json(Map.of("registrationId", registrationId));
    }

    public void registerGoogleUser(Context ctx) {
        requireAuthRequest(ctx);
        GoogleRegistration request = readBody(ctx, GoogleRegistration.class);
        String name = validateDisplayName(request.displayName());
        String avatarId = AvatarIds.validate(request.avatarId());
        var identity = google.finishRegistration(ctx.cookie(GOOGLE_COOKIE), request.registrationId());
        User user;
        try {
            user = users.createGoogleUser(identity.email(), name, identity.subject(), avatarId);
        } catch (ConstraintViolationException e) {
            if (users.findByGoogleSubject(identity.subject()) != null) {
                throw new HttpResponseException(409, "Google-kontoen er allerede oprettet. Log ind med Google igen.", Map.of());
            }
            if (users.findByEmail(identity.email()) != null) throw emailConflict();
            throw e;
        }
        startSession(ctx, user, 201);
    }

    private record GoogleCredential(String credential) {}
    private record GoogleRegistration(String registrationId, String displayName, String avatarId) {}

    private static HttpResponseException emailConflict() {
        return new HttpResponseException(409, "E-mailadressen bruges allerede. Log ind med din oprindelige loginmetode.", Map.of());
    }

    public void refresh(Context ctx) {
        requireAuthRequest(ctx);
        respondWithLogin(ctx, sessions.refresh(ctx.cookie(COOKIE)), 200);
    }

    public void logout(Context ctx) {
        requireAuthRequest(ctx);
        sessions.logout(ctx.cookie(COOKIE));
        setCookie(ctx, "", 0);
        ctx.status(204);
    }

    public void getCurrentUser(Context ctx) {
        ctx.header("Cache-Control", "no-store").json(account(sessions.requireUser(ctx)));
    }

    public void updateDisplayName(Context ctx) {
        requireAuthRequest(ctx);
        User user = sessions.requireUser(ctx);
        JsonNode request = readBody(ctx, JsonNode.class);
        JsonNode avatar = request.get("avatarId");
        JsonNode name = request.get("displayName");
        if (name == null && avatar == null) throw new BadRequestResponse("Ingen profilændringer angivet.");
        if (avatar != null && !avatar.isNull() && !avatar.isTextual()) {
            throw new BadRequestResponse("Vælg en gyldig avatar.");
        }
        String avatarId = AvatarIds.validate(avatar == null || avatar.isNull() ? null : avatar.asText());
        User updated = users.updateProfile(user.getId(), name == null ? null : validateDisplayName(name.textValue()),
                avatarId, avatar != null);
        if (updated == null) throw new UnauthorizedResponse("Din loginsession er udløbet. Log ind igen.");
        ctx.json(account(updated));
    }

    public void deleteAccount(Context ctx) {
        requireAuthRequest(ctx);
        User user = sessions.requireUser(ctx);
        boolean clearCookie = sessions.isSessionCookieForUser(ctx.cookie(COOKIE), user.getId());
        users.deleteAccount(user.getId());
        if (clearCookie) setCookie(ctx, "", 0);
        ctx.status(204);
    }

    private void startSession(Context ctx, User user, int status) {
        AuthSessions.Login login = sessions.start(user);
        sessions.logout(ctx.cookie(COOKIE));
        respondWithLogin(ctx, login, status);
    }

    private void respondWithLogin(Context ctx, AuthSessions.Login login, int status) {
        long seconds = Math.max(0, Duration.between(clock.instant(), login.expiresAt()).toSeconds());
        setCookie(ctx, login.refreshToken(), seconds);
        ctx.status(status).json(Map.of("user", account(login.user()), "token", login.accessToken()));
    }

    private static Map<String, Object> account(User user) {
        Map<String, Object> account = new LinkedHashMap<>(Map.of("id", user.getId(), "email", user.getEmail(), "displayName", user.getDisplayName(),
                "createdAt", user.getCreatedAt().toString(),
                "loginMethod", user.getGoogleSubject() == null ? "email" : "google",
                "role", user.getRole()));
        account.put("avatarId", user.getAvatarId());
        return account;
    }

    private void setCookie(Context ctx, String token, long maxAge) {
        setCookie(ctx, COOKIE, "/auth", token, maxAge);
    }

    private void setCookie(Context ctx, String name, String path, String value, long maxAge) {
        ctx.header("Set-Cookie", name + "=" + value + "; Path=" + path + "; HttpOnly; SameSite=Strict; Max-Age="
                + maxAge + (deployed ? "; Secure" : ""));
    }

    private void requireAuthRequest(Context ctx) {
        ctx.header("Cache-Control", "no-store");
        String origin = ctx.header("Origin");
        if (!"1".equals(ctx.header("X-BornQuiz-Auth")) || (origin != null && !allowedOrigins().contains(origin))) {
            throw new ForbiddenResponse("Anmodningen kommer fra en ukendt afsender.");
        }
    }

    private String clientAddress(Context ctx) {
        // The deployed backend is reachable only through Caddy, which supplies the forwarding header.
        String forwarded = deployed ? ctx.header("X-Forwarded-For") : null;
        if (forwarded == null) return ctx.ip();
        String address = forwarded.substring(forwarded.lastIndexOf(',') + 1).strip();
        return address.matches("[0-9a-fA-F:.]{3,45}") ? address : ctx.ip();
    }

    private static <T> T readBody(Context ctx, Class<T> type) {
        try {
            T request = ctx.bodyAsClass(type);
            if (request != null) return request;
        } catch (Exception e) {
            throw new BadRequestResponse("Ugyldige formularoplysninger.");
        }
        throw new BadRequestResponse("Ugyldige formularoplysninger.");
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
    }

    private static String validateDisplayName(String displayName) {
        String name = displayName == null ? "" : displayName.replaceAll("(?U)^\\s+|\\s+$", "");
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 15) {
            throw new BadRequestResponse("Visningsnavnet skal være mellem 1 og 15 tegn.");
        }
        return name;
    }

    private static boolean validEmail(String email) {
        return email.length() <= 254 && email.indexOf('@') <= 64 && EMAIL.matcher(email).matches();
    }

    private static boolean fitsBcrypt(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length <= 72;
    }
}
