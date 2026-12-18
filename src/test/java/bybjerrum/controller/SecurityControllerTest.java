package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.ContestantQuizSessionDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.security.GoogleLogin;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;

class SecurityControllerTest {
    private static final String COOKIE = "bornquiz_refresh";
    private static final String GOOGLE_COOKIE = "bornquiz_google";
    private static final String EMAIL = "peter@example.test";
    private static final String PASSWORD = "  kodeord  ";
    private Javalin app;
    private TestClock clock;
    private final Map<String, GoogleLogin.Identity> googleCredentials = new ConcurrentHashMap<>();

    @BeforeEach
    void start() {
        clock = new TestClock();
        app = new ApplicationConfig().createApp(
                HibernateConfig.getEntityManagerFactoryForTest(),
                new TokenService("test-secret", clock), clock, false, credential -> {
                    GoogleLogin.Identity identity = googleCredentials.get(credential);
                    if (identity == null) throw GoogleLogin.invalidLogin();
                    return identity;
                }).start(0);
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
    void avatarIsOptionalAndFollowsAccountProfileAndSessionRestoration() {
        var existing = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        existing.then().statusCode(201);
        assertNull(existing.path("user.avatarId"));
        String token = existing.path("token");
        authenticated(token).body(Map.of("displayName", "Peter", "avatarId", "avatar-36"))
                .patch("/auth/me").then().statusCode(200).body("avatarId", equalTo("avatar-36"));
        authenticated(token).body(Map.of("displayName", "Nyt navn"))
                .patch("/auth/me").then().statusCode(200).body("avatarId", equalTo("avatar-36"));
        authenticated(token).body(Map.of("displayName", "Nyt navn", "avatarId", "avatar-37"))
                .patch("/auth/me").then().statusCode(400);
        account(token).then().statusCode(200).body("avatarId", equalTo("avatar-36"));
        var restored = refresh(existing.cookie(COOKIE));
        restored.then().statusCode(200).body("user.avatarId", equalTo("avatar-36"));
        var removed = authenticated(restored.path("token")).body("{\"displayName\":\"Nyt navn\",\"avatarId\":null}")
                .patch("/auth/me");
        removed.then().statusCode(200);
        assertNull(removed.path("avatarId"));

        var credentials = new java.util.HashMap<>(Map.of("email", "avatar@example.test", "displayName", "Avatar",
                "password", PASSWORD, "passwordConfirmation", PASSWORD));
        credentials.put("avatarId", "avatar-00");
        auth().body(credentials).post("/auth/register").then().statusCode(400);
        credentials.put("avatarId", "avatar-01");
        auth().body(credentials).post("/auth/register").then().statusCode(201).body("user.avatarId", equalTo("avatar-01"));
        login("avatar@example.test", PASSWORD).then().statusCode(200).body("user.avatarId", equalTo("avatar-01"));
    }

    @Test
    void simultaneousProfilePatchesPreserveBothFields() {
        var registered = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        String token = registered.path("token");
        var avatar = java.util.concurrent.CompletableFuture.runAsync(() ->
                authenticated(token).body(Map.of("avatarId", "avatar-14")).patch("/auth/me").then().statusCode(200));
        var name = java.util.concurrent.CompletableFuture.runAsync(() ->
                authenticated(token).body(Map.of("displayName", "Nyt navn")).patch("/auth/me").then().statusCode(200));
        java.util.concurrent.CompletableFuture.allOf(avatar, name).join();
        account(token).then().statusCode(200).body("displayName", equalTo("Nyt navn")).body("avatarId", equalTo("avatar-14"));
        authenticated(token).body("{\"avatarId\":null}").patch("/auth/me").then().statusCode(200)
                .body("displayName", equalTo("Nyt navn"));
        assertNull(account(token).path("avatarId"));
        authenticated(token).body("{\"displayName\":null}").patch("/auth/me").then().statusCode(400);
        authenticated(token).body("{}").patch("/auth/me").then().statusCode(400);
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

    @Test
    void profileRequiresAnAccessTokenAndReturnsAccountDetails() {
        request().get("/auth/me").then().statusCode(401);
        auth().body(Map.of("displayName", "Nyt navn")).patch("/auth/me").then().statusCode(401);
        auth().delete("/auth/me").then().statusCode(401);

        var registered = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        String token = registered.path("token");
        account(token).then().statusCode(200)
                .header("Cache-Control", "no-store")
                .body("email", equalTo(EMAIL)).body("displayName", equalTo("Peter"))
                .body("createdAt", equalTo(registered.jsonPath().getString("user.createdAt")))
                .body("loginMethod", equalTo("email"));
        assertDoesNotThrow(() -> Instant.parse(registered.jsonPath().getString("user.createdAt")));
        request().header("Authorization", "Bearer " + token).delete("/auth/me").then().statusCode(403);
        authenticated(token).header("Origin", "https://other.example.test").delete("/auth/me").then().statusCode(403);
        account(token).then().statusCode(200);
    }

    @Test
    void renamingUsesRegistrationRulesAndUpdatesTheNextQuizWithoutEndingTheSession() {
        seedQuizQuestions();
        var registered = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        String token = registered.path("token");
        register("other@example.test", "Æble Ø", PASSWORD, PASSWORD).then().statusCode(201);
        for (String invalid : List.of("  ", "a".repeat(16))) {
            authenticated(token).body(Map.of("displayName", invalid)).patch("/auth/me").then().statusCode(400);
        }
        account(token).then().statusCode(200).body("displayName", equalTo("Peter"));
        authenticated(token).body(Map.of("displayName", "  Æble Ø   ")).patch("/auth/me").then().statusCode(200)
                .body("displayName", equalTo("Æble Ø"));
        account(token).then().statusCode(200).body("displayName", equalTo("Æble Ø"));
        refresh(registered.cookie(COOKIE)).then().statusCode(200).body("user.displayName", equalTo("Æble Ø"));
        Response quiz = startQuiz(token);
        quizRequest(quiz, "status").get().then().statusCode(200).body("username", equalTo("Æble Ø"));
    }

    @Test
    void deletingAnAccountRevokesAllItsSessionsAndPreservesOtherAccountsAndQuizData() {
        seedQuizQuestions();
        var first = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        var second = login(EMAIL, PASSWORD);
        var other = register("other@example.test", "Peter", PASSWORD, PASSWORD);
        Response quiz = startQuiz(first.path("token"));
        var participants = new ContestantQuizSessionDAO(HibernateConfig.getEntityManagerFactoryForTest());
        String participantToken = quiz.path("participantToken");
        assertNotNull(participants.getByToken(participantToken).getUser());
        long answer = quiz.jsonPath().getLong("round.question.answers[0].id");
        quizRequest(quiz, "answer").contentType("application/json").body(Map.of("answerId", answer))
                .post().then().statusCode(200);
        int score = quizRequest(quiz, "status").get().jsonPath().getInt("score");

        var deleted = authenticated(first.path("token")).cookie(COOKIE, first.cookie(COOKIE)).delete("/auth/me");
        deleted.then().statusCode(204);
        assertNull(participants.getByToken(participantToken).getUser());
        assertTrue(deleted.header("Set-Cookie").contains("Max-Age=0"));
        for (Response oldSession : List.of(first, second)) {
            account(oldSession.path("token")).then().statusCode(401);
            refresh(oldSession.cookie(COOKIE)).then().statusCode(401);
        }
        login(EMAIL, PASSWORD).then().statusCode(401);
        account(other.path("token")).then().statusCode(200);
        refresh(other.cookie(COOKIE)).then().statusCode(200);
        request().get("/categories").then().statusCode(200).body("[0].name", equalTo("Geografi"));
        quizRequest(quiz, "status").get().then().statusCode(200)
                .body("answeredQuestions", equalTo(1)).body("score", equalTo(score));
        startQuiz(other.path("token")).then().statusCode(201);
        register(EMAIL, "Ny bruger", PASSWORD, PASSWORD).then().statusCode(201);
    }

    @Test
    void deletingOneAccountDoesNotClearAnotherAccountsCookie() {
        var first = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        var other = register("other@example.test", "Anden", PASSWORD, PASSWORD);
        var deleted = authenticated(first.path("token")).cookie(COOKIE, other.cookie(COOKIE)).delete("/auth/me");
        deleted.then().statusCode(204);
        assertNull(deleted.header("Set-Cookie"));
        refresh(other.cookie(COOKIE)).then().statusCode(200);
    }

    @Test
    void googleUsesVerifiedIdentityAndTheSameProfileAndSessionLifecycle() {
        var first = googleAttempt("subject-one", "  PETER@example.test ");
        Response pending = googleLogin(first);
        pending.then().statusCode(202);
        assertNull(pending.cookie(COOKIE));
        String registrationId = pending.path("registrationId");
        googleRegister(first, registrationId, "  ").then().statusCode(400);
        googleRegister(first, registrationId, "a".repeat(16)).then().statusCode(400);
        auth().cookie(GOOGLE_COOKIE, first.browser())
                .body(Map.of("registrationId", registrationId, "displayName", "  Æble Ø ",
                        "email", "intruder@example.test", "subject", "wrong", "role", "ADMIN"))
                .post("/auth/google/register").then().statusCode(400);
        auth().cookie(GOOGLE_COOKIE, first.browser())
                .body(Map.of("registrationId", registrationId, "displayName", "Æble Ø", "avatarId", "avatar-99"))
                .post("/auth/google/register").then().statusCode(400);
        var registered = auth().cookie(GOOGLE_COOKIE, first.browser())
                .body(Map.of("registrationId", registrationId, "displayName", "  Æble Ø ", "avatarId", "avatar-02"))
                .post("/auth/google/register");
        registered.then().statusCode(201).body("user.email", equalTo(EMAIL))
                .body("user.displayName", equalTo("Æble Ø")).body("user.loginMethod", equalTo("google"))
                .body("user.avatarId", equalTo("avatar-02"));
        String token = registered.path("token");
        authenticated(token).post("/admin/questions/import").then().statusCode(403);
        login(EMAIL, PASSWORD).then().statusCode(401);
        googleRegister(first, registrationId, "Gentaget").then().statusCode(401);
        account(token).then().statusCode(200).body("loginMethod", equalTo("google"));
        authenticated(token).body(Map.of("displayName", "Ny Æble")).patch("/auth/me")
                .then().statusCode(200).body("displayName", equalTo("Ny Æble"));
        var renewed = refresh(registered.cookie(COOKIE));
        renewed.then().statusCode(200).body("user.displayName", equalTo("Ny Æble")).body("user.avatarId", equalTo("avatar-02"));
        auth().cookie(COOKIE, renewed.cookie(COOKIE)).post("/auth/logout").then().statusCode(204);
        account(renewed.path("token")).then().statusCode(401);

        var returning = googleLogin(googleAttempt("subject-one", "changed@example.test"));
        returning.then().statusCode(200).body("user.id", equalTo(registered.jsonPath().getInt("user.id")))
                .body("user.displayName", equalTo("Ny Æble")).body("user.email", equalTo(EMAIL));
        var another = googleLogin(googleAttempt("subject-one", EMAIL));
        another.then().statusCode(200);
        authenticated(returning.path("token")).cookie(COOKIE, returning.cookie(COOKIE))
                .delete("/auth/me").then().statusCode(204);
        account(returning.path("token")).then().statusCode(401);
        account(another.path("token")).then().statusCode(401);
        refresh(another.cookie(COOKIE)).then().statusCode(401);
        googleLogin(googleAttempt("subject-one", EMAIL)).then().statusCode(202);
    }

    @Test
    void googleChallengesAndRegistrationsAreBrowserBoundSingleUseAndShortLived() {
        request().post("/auth/google/challenge").then().statusCode(403);
        auth().header("Origin", "https://other.example.test").post("/auth/google/challenge").then().statusCode(403);
        var first = googleAttempt("subject-one", EMAIL);
        var other = googleAttempt("subject-two", "other@example.test");
        auth().cookie(GOOGLE_COOKIE, first.browser()).body(Map.of("credential", "invalid"))
                .post("/auth/google").then().statusCode(401);
        auth().body(Map.of("credential", first.credential())).post("/auth/google").then().statusCode(401);
        googleLogin(new GoogleAttempt(other.browser(), first.credential())).then().statusCode(401);
        var pending = googleLogin(first);
        pending.then().statusCode(202);
        String registrationId = pending.path("registrationId");
        googleLogin(first).then().statusCode(401);
        googleRegister(other, registrationId, "Anden fane").then().statusCode(401);
        auth().cookie(GOOGLE_COOKIE, first.browser()).header("Origin", "https://other.example.test")
                .body(Map.of("registrationId", registrationId, "displayName", "Peter"))
                .post("/auth/google/register").then().statusCode(403);
        clock.advance(GoogleLogin.LIFETIME);
        googleRegister(first, registrationId, "Peter").then().statusCode(401);
        googleLogin(other).then().statusCode(401);
    }

    @Test
    void googleCannotLinkOrDuplicateAnExistingEmailAccount() {
        var pendingAttempt = googleAttempt("subject-one", EMAIL);
        Response pending = googleLogin(pendingAttempt);
        pending.then().statusCode(202);
        var existing = register(EMAIL, "Peter", PASSWORD, PASSWORD);
        existing.then().statusCode(201);
        var lateConflict = googleRegister(pendingAttempt, pending.path("registrationId"), "Google");
        lateConflict.then().statusCode(409);
        assertNull(lateConflict.cookie(COOKIE));
        var conflict = googleLogin(googleAttempt("subject-one", " PETER@example.test "));
        conflict.then().statusCode(409);
        assertTrue(conflict.asString().contains("oprindelige loginmetode"));
        assertNull(conflict.cookie(COOKIE));
        login(EMAIL, PASSWORD).then().statusCode(200).body("user.loginMethod", equalTo("email"));

        var differentEmail = googleAttempt("subject-one", "other@example.test");
        var otherPending = googleLogin(differentEmail);
        otherPending.then().statusCode(202);
        googleRegister(differentEmail, otherPending.path("registrationId"), "Google").then().statusCode(201);
        register("OTHER@example.test", "E-mail", PASSWORD, PASSWORD).then().statusCode(409);
        googleLogin(googleAttempt("subject-two", "other@example.test")).then().statusCode(409);
    }

    private record GoogleAttempt(String browser, String credential) {}

    private GoogleAttempt googleAttempt(String subject, String email) {
        var challenge = auth().post("/auth/google/challenge");
        challenge.then().statusCode(200).header("Cache-Control", "no-store");
        String credential = UUID.randomUUID().toString();
        googleCredentials.put(credential, new GoogleLogin.Identity(subject, email, challenge.path("nonce")));
        return new GoogleAttempt(challenge.cookie(GOOGLE_COOKIE), credential);
    }

    private Response googleLogin(GoogleAttempt attempt) {
        return auth().cookie(GOOGLE_COOKIE, attempt.browser()).body(Map.of("credential", attempt.credential()))
                .post("/auth/google");
    }

    private Response googleRegister(GoogleAttempt attempt, String registrationId, String displayName) {
        return auth().cookie(GOOGLE_COOKIE, attempt.browser())
                .body(Map.of("registrationId", registrationId, "displayName", displayName)).post("/auth/google/register");
    }

    private void seedQuizQuestions() {
        var emf = HibernateConfig.getEntityManagerFactoryForTest();
        var category = new CategoryDAO(emf).create(new Category("Geografi"));
        var questions = new QuestionDAO(emf);
        for (int i = 1; i <= 5; i++) {
            var question = new Question("Spørgsmål " + i, Difficulty.EASY, category, new ArrayList<>());
            question.getAnswers().add(new Answer("Korrekt", true, question));
            question.getAnswers().add(new Answer("Forkert", false, question));
            questions.create(question);
        }
    }

    private Response startQuiz(String token) {
        var quiz = authenticated(token)
                .body(Map.of("numberOfQuestions", 5, "difficulties", List.of("EASY")))
                .post("/quizzes");
        quiz.then().statusCode(201);
        return quiz;
    }

    private RequestSpecification quizRequest(Response quiz, String operation) {
        return request().header("X-Quiz-Token", quiz.jsonPath().getString("participantToken"))
                .basePath("/quizzes/" + quiz.jsonPath().getInt("sessionId") + "/" + operation);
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

    private RequestSpecification authenticated(String token) {
        return auth().header("Authorization", "Bearer " + token);
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T12:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
