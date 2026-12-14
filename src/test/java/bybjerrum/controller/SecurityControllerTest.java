package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.security.TokenService;
import io.javalin.Javalin;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;

class SecurityControllerTest {
    private static final String COOKIE = "bornquiz_refresh";
    private static final String EMAIL = "peter@example.test";
    private static final String PASSWORD = "  kodeord  ";
    private Javalin app;
    private TestClock clock;

    @BeforeEach
    void start() {
        clock = new TestClock();
        app = new ApplicationConfig().createApp(
                HibernateConfig.getEntityManagerFactoryForTest(), List::of,
                new TokenService("test-secret", clock), clock, false).start(0);
    }

    @AfterEach
    void stop() {
        try {
            if (app != null) app.stop();
        } finally {
            HibernateConfig.shutdownTestEmf();
        }
    }

    @Test
    void registrationNormalizesCredentialsAndStartsSession() {
        var registered = register("  PETER@example.test  ", "  Peter Æble  ", PASSWORD, PASSWORD);
        registered.then().statusCode(201)
                .body("user.email", equalTo(EMAIL)).body("user.displayName", equalTo("Peter Æble"));
        String setCookie = registered.header("Set-Cookie");
        assertTrue(setCookie.contains("HttpOnly") && setCookie.contains("SameSite=Strict")
                && setCookie.contains("Path=/auth") && setCookie.contains("Max-Age=2592000"));
        account(registered.path("token")).then().statusCode(200).body("email", equalTo(EMAIL));
        register(EMAIL, "Et andet navn", PASSWORD, PASSWORD).then().statusCode(409);
        register("peter2@example.test", "Peter Æble", PASSWORD, PASSWORD).then().statusCode(201);
        login(" PETER@EXAMPLE.TEST ", PASSWORD).then().statusCode(200);
        login(EMAIL, PASSWORD.strip()).then().statusCode(401);
    }

    @Test
    void registrationRejectsInvalidInputAndBcryptOverflow() {
        register("a..b@example.test", "Peter", PASSWORD, PASSWORD).then().statusCode(400);
        register(EMAIL, "  ", PASSWORD, PASSWORD).then().statusCode(400);
        register(EMAIL, "a".repeat(16), PASSWORD, PASSWORD).then().statusCode(400);
        register(EMAIL, "Peter", "1234567", "1234567").then().statusCode(400);
        register(EMAIL, "Peter", PASSWORD, "different").then().statusCode(400);
        register(EMAIL, "Peter", "æ".repeat(37), "æ".repeat(37)).then().statusCode(400);
        register(EMAIL, "Peter", "æ".repeat(36), "æ".repeat(36)).then().statusCode(201);
    }

    @Test
    void fiveFailuresLimitNormalizedEmailThenExpire() {
        register(EMAIL, "Peter", PASSWORD, PASSWORD).then().statusCode(201);
        for (int attempt = 0; attempt < 5; attempt++) {
            login(" PETER@EXAMPLE.TEST ", "Forkert kode").then().statusCode(401);
        }
        login(EMAIL, PASSWORD).then().statusCode(429);
        login("unknown@example.test", PASSWORD).then().statusCode(401);
        clock.advance(Duration.ofMinutes(15));
        login(EMAIL, PASSWORD).then().statusCode(200);
    }

    @Test
    void expiredAccessCanRefreshAndRotatedCookieCannotBeReused() {
        Response first = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        String token = first.path("token");
        String originalCookie = first.cookie(COOKIE);
        account(token.substring(0, token.lastIndexOf('.') + 1) + "invalid").then().statusCode(401);
        account(token).then().statusCode(200);
        clock.advance(Duration.ofMinutes(15));
        account(token).then().statusCode(401);
        Response renewed = refresh(originalCookie);
        renewed.then().statusCode(200);
        assertNotEquals(originalCookie, renewed.cookie(COOKIE));
        refresh(originalCookie).then().statusCode(401);
        account(renewed.path("token")).then().statusCode(200);
    }

    @Test
    void logoutRevokesOnlyTheCurrentSessionAndItsAccessTokens() {
        Response first = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        Response second = login(EMAIL, PASSWORD);
        var current = refresh(first.cookie(COOKIE));
        auth().cookie(COOKIE, current.cookie(COOKIE)).post("/auth/logout").then().statusCode(204);
        account(first.path("token")).then().statusCode(401);
        account(current.path("token")).then().statusCode(401);
        refresh(current.cookie(COOKIE)).then().statusCode(401);
        account(second.path("token")).then().statusCode(200);
        refresh(second.cookie(COOKIE)).then().statusCode(200);
    }

    @Test
    void sessionsExpireAfterInactivityAndAtTheAbsoluteLimit() {
        Response inactive = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        Response active = login(EMAIL, PASSWORD);
        clock.advance(Duration.ofDays(29));
        active = refresh(active.cookie(COOKIE));
        active.then().statusCode(200);
        clock.advance(Duration.ofDays(1));
        refresh(inactive.cookie(COOKIE)).then().statusCode(401);
        for (long days : new long[]{28, 29}) {
            clock.advance(Duration.ofDays(days));
            active = refresh(active.cookie(COOKIE));
            active.then().statusCode(200);
        }
        clock.advance(Duration.ofDays(3));
        refresh(active.cookie(COOKIE)).then().statusCode(401);
    }

    @Test
    void cookieEndpointsRequireExpectedOriginAndCustomHeader() {
        request().header("Origin", "http://localhost:5173").post("/auth/refresh").then().statusCode(403);
        auth().header("Origin", "https://other.example.test").post("/auth/refresh").then().statusCode(403);
        auth().header("Origin", "http://localhost:5173").post("/auth/refresh").then().statusCode(401);
    }

    private RequestSpecification request() {
        return given().baseUri("http://localhost").port(app.port()).accept("application/json");
    }

    private RequestSpecification auth() {
        return request().header("X-BornQuiz-Auth", "1").contentType("application/json");
    }

    private Response register(String email, String name, String password, String confirmation) {
        return auth().body(Map.of("email", email, "displayName", name, "password", password,
                "passwordConfirmation", confirmation)).post("/auth/register");
    }

    private Response login(String email, String password) {
        return auth().body(Map.of("email", email, "password", password)).post("/auth/login");
    }

    private Response refresh(String cookie) {
        return auth().cookie(COOKIE, cookie).post("/auth/refresh");
    }

    private Response account(String token) {
        return request().header("Authorization", "Bearer " + token).get("/auth/me");
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T12:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
