package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.QuestionHistoryDAO;
import bybjerrum.dao.QuestionHistoryDAO.Presentation;
import bybjerrum.dao.QuizSessionDAO;
import bybjerrum.dao.UserDAO;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.entity.User;
import bybjerrum.entity.UserQuestionHistory;
import bybjerrum.security.AuthSessions;
import bybjerrum.security.TokenService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.restassured.http.ContentType;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

class QuestionPresentationTest {
    private static final Instant NOW = Instant.parse("2026-03-04T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final TokenService TOKENS = new TokenService("presentation-test-secret");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static SessionFactory database;
    private static AuthSessions auth;
    private static Javalin app;

    @BeforeAll
    static void startServer() {
        var emf = HibernateConfig.getEntityManagerFactoryForTest();
        database = emf.unwrap(SessionFactory.class);
        auth = new AuthSessions(emf, TOKENS, CLOCK);
        app = new ApplicationConfig().createApp(emf, TOKENS, CLOCK, false).start(0);
    }

    @AfterAll
    static void stopServer() {
        try {
            if (app != null) app.stop();
        } finally {
            HibernateConfig.shutdownTestEmf();
        }
    }

    @Test
    void explicitAndImplicitReceiptsCountOnceAndDeliveryDoesNotCount() throws Exception {
        var scenario = fixture("singleplayer", 7);
        var quiz = startQuiz(scenario, scenario.user());
        var first = quiz.path("round");
        long firstId = questionId(first);
        assertTrue(history(scenario).isEmpty());
        acknowledge(quiz, 0, token(quiz), 400);
        acknowledge(quiz, 2, token(quiz), 400);
        acknowledge(quiz, 1, "wrong-token", 403);
        assertTrue(history(scenario).isEmpty());

        acknowledge(quiz, 1, token(quiz), 202);
        awaitHistory(scenario, 1);
        acknowledge(quiz, 1, token(quiz), 202);
        var correct = answer(quiz, answerId(first, "Rigtigt"), 200);
        assertTrue(correct.path("correct").asBoolean());
        assertEquals(1_000, correct.path("totalScore").asInt());
        var second = getQuestion(quiz);
        long secondId = questionId(second);
        assertEquals(Set.of(firstId), history(scenario).keySet());
        answer(quiz, Long.MAX_VALUE, 400);
        assertEquals(Set.of(firstId), history(scenario).keySet());

        var wrong = answer(quiz, answerId(second, "Forkert"), 200);
        assertFalse(wrong.path("correct").asBoolean());
        assertEquals(1_000, wrong.path("totalScore").asInt());
        long delivered = questionId(getQuestion(quiz));
        acknowledge(quiz, 1, token(quiz), 202);
        acknowledge(quiz, 2, token(quiz), 202);
        awaitHistory(scenario, 2);
        assertEquals(Map.of(firstId, new Seen(NOW, 1), secondId, new Seen(NOW, 1)), history(scenario));

        var laterQuiz = startQuiz(scenario, scenario.user());
        var selected = new QuizSessionDAO(database).getById(laterQuiz.path("sessionId").asInt()).getQuestions();
        var selectedIds = Set.copyOf(selected.stream().map(Question::getId).toList());
        assertFalse(selectedIds.contains(firstId));
        assertFalse(selectedIds.contains(secondId));
        assertTrue(selectedIds.contains(delivered));
        assertFalse(history(scenario).containsKey(delivered));
    }

    @Test
    void acceptedAnswerPreservesRoundThreeWhenItsExplicitReceiptArrivesAfterRoundFour() throws Exception {
        var scenario = fixture("late-receipt", 5);
        var quiz = startQuiz(scenario, scenario.user());
        var first = quiz.path("round");
        answer(quiz, answerId(first, "Rigtigt"), 200);
        var second = getQuestion(quiz);
        answer(quiz, answerId(second, "Rigtigt"), 200);
        var third = getQuestion(quiz);

        // The browser's separate request for round three is delayed past display of round four.
        answer(quiz, answerId(third, "Forkert"), 200);
        var fourth = getQuestion(quiz);
        acknowledge(quiz, 4, token(quiz), 202);
        awaitHistory(scenario, 4);
        acknowledge(quiz, 3, token(quiz), 202);
        answer(quiz, answerId(fourth, "Rigtigt"), 200);
        var fifth = getQuestion(quiz);
        acknowledge(quiz, 5, token(quiz), 202);
        // Leave the displayed fifth question without answering or sending another request.
        awaitHistory(scenario, 5);

        assertEquals(Map.of(questionId(first), new Seen(NOW, 1), questionId(second), new Seen(NOW, 1),
                questionId(third), new Seen(NOW, 1), questionId(fourth), new Seen(NOW, 1),
                questionId(fifth), new Seen(NOW, 1)), history(scenario));
    }

    @Test
    void recordsALateRoundAfterItsExplicitAndImplicitWritesFailed() throws Exception {
        var scenario = fixture("late-after-write-failure", 5);
        var quiz = startQuiz(scenario, scenario.user());
        var first = quiz.path("round");
        answer(quiz, answerId(first, "Rigtigt"), 200);
        var second = getQuestion(quiz);
        answer(quiz, answerId(second, "Rigtigt"), 200);
        var third = getQuestion(quiz);
        long thirdId = questionId(third);

        database.inTransaction(em -> em.createNativeMutationQuery("""
                ALTER TABLE user_question_history ADD CONSTRAINT test_reject_round_three
                CHECK (question_id <> %d)
                """.formatted(thirdId)).executeUpdate());
        JsonNode fourth;
        try {
            acknowledge(quiz, 3, token(quiz), 202);
            var feedback = answer(quiz, answerId(third, "Rigtigt"), 200);
            assertEquals(3_000, feedback.path("totalScore").asInt());
            fourth = getQuestion(quiz);
            acknowledge(quiz, 4, token(quiz), 202);
            awaitHistory(scenario, 3);
            assertEquals(Set.of(questionId(first), questionId(second), questionId(fourth)), history(scenario).keySet());
            assertEquals(0b01011, receiptMask(quiz, scenario));
        } finally {
            database.inTransaction(em -> em.createNativeMutationQuery("""
                    ALTER TABLE user_question_history DROP CONSTRAINT test_reject_round_three
                    """).executeUpdate());
        }

        acknowledge(quiz, 3, token(quiz), 202);
        answer(quiz, answerId(fourth, "Rigtigt"), 200);
        var fifth = getQuestion(quiz);
        acknowledge(quiz, 5, token(quiz), 202);
        awaitHistory(scenario, 5);

        // Round five has passed the retried receipt in the same writer queue.
        assertEquals(Map.of(questionId(first), new Seen(NOW, 1), questionId(second), new Seen(NOW, 1),
                thirdId, new Seen(NOW, 1), questionId(fourth), new Seen(NOW, 1),
                questionId(fifth), new Seen(NOW, 1)), history(scenario));
        assertEquals(0b11111, receiptMask(quiz, scenario));
    }

    @Test
    void guestsAndDeletedAccountsKeepPlayingWithoutHistory() throws Exception {
        var scenario = fixture("removed", 5);
        var guest = startQuiz(scenario, null);
        acknowledge(guest, 1, token(guest), 202);
        assertTrue(answer(guest, answerId(guest.path("round"), "Rigtigt"), 200).path("correct").asBoolean());

        var registered = startQuiz(scenario, scenario.user());
        var round = registered.path("round");
        long firstId = questionId(round);
        acknowledge(registered, 1, token(registered), 202);
        awaitHistory(scenario, 1);
        assertEquals(1, receiptMask(registered, scenario));
        var pending = presentation(registered, scenario, 1, firstId);
        new UserDAO(database).deleteAccount(scenario.user().getId());
        new QuestionHistoryDAO(database).recordPresentation(pending, NOW);
        for (int current = 1; current <= 5; current++) {
            acknowledge(registered, current, token(registered), 202);
            var feedback = answer(registered, answerId(round, "Rigtigt"), 200);
            assertTrue(feedback.path("correct").asBoolean());
            assertEquals(current == 5, feedback.path("finished").asBoolean());
            if (current < 5) round = getQuestion(registered);
        }
        assertTrue(history(scenario).isEmpty());
        assertEquals(0, receiptMask(registered, scenario));
    }

    @Test
    void concurrentDeletionAndHistoryWritesLeaveNoHistoryOrReceipts() throws Exception {
        var scenario = fixture("concurrent-removal", 5);
        var quiz = startQuiz(scenario, scenario.user());
        var pending = presentation(quiz, scenario, 1, questionId(quiz.path("round")));
        var dao = new QuestionHistoryDAO(database);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var write = executor.submit(() -> {
                start.await();
                dao.recordPresentation(pending, NOW);
                return null;
            });
            var delete = executor.submit(() -> {
                start.await();
                new UserDAO(database).deleteAccount(scenario.user().getId());
                return null;
            });
            start.countDown();
            write.get(10, TimeUnit.SECONDS);
            delete.get(10, TimeUnit.SECONDS);
        }
        assertTrue(history(scenario).isEmpty());
        assertEquals(0, receiptMask(quiz, scenario));
    }

    @Test
    void recordsEachOfTwentyRoundsExactlyOnce() throws Exception {
        var scenario = fixture("twenty-rounds", 20);
        var quiz = startQuiz(scenario, scenario.user(), 20);
        var round = quiz.path("round");
        var expected = new HashMap<Long, Seen>();
        for (int current = 1; current <= 20; current++) {
            long question = questionId(round);
            assertNull(expected.put(question, new Seen(NOW, 1)));
            acknowledge(quiz, current, token(quiz), 202);
            acknowledge(quiz, current, token(quiz), 202);
            answer(quiz, answerId(round, "Rigtigt"), 200);
            if (current < 20) round = getQuestion(quiz);
        }
        acknowledge(quiz, 21, token(quiz), 400);
        acknowledge(quiz, -1, token(quiz), 400);
        awaitHistory(scenario, 20);
        assertEquals(expected, history(scenario));
        assertEquals((1 << 20) - 1, receiptMask(quiz, scenario));
    }

    @Test
    void concurrentSessionsAddTwoViewsAndKeepTheNewerServerTimestamp() throws Exception {
        var scenario = fixture("parallel", 5);
        var older = startQuiz(scenario, scenario.user());
        var newer = startQuiz(scenario, scenario.user());
        long questionId = questionId(older.path("round"));
        var otherQuestions = new QuizSessionDAO(database).getById(newer.path("sessionId").asInt()).getQuestions();
        int newerRound = 1;
        while (otherQuestions.get(newerRound - 1).getId() != questionId) newerRound++;

        var dao = new QuestionHistoryDAO(database);
        Instant laterTime = NOW.plusSeconds(60);
        int round = newerRound;
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(3)) {
            var first = executor.submit(() -> {
                start.await();
                dao.recordPresentation(presentation(older, scenario, 1, questionId), NOW);
                return null;
            });
            var second = executor.submit(() -> {
                start.await();
                dao.recordPresentation(presentation(newer, scenario, round, questionId), laterTime);
                return null;
            });
            var duplicate = executor.submit(() -> {
                start.await();
                dao.recordPresentation(presentation(newer, scenario, round, questionId), laterTime);
                return null;
            });
            start.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            duplicate.get(5, TimeUnit.SECONDS);
        }
        assertEquals(Map.of(questionId, new Seen(laterTime, 2)), history(scenario));
        assertEquals(1, receiptMask(older, scenario));
        assertEquals(1 << (round - 1), receiptMask(newer, scenario));
    }

    private static Presentation presentation(JsonNode quiz, Fixture fixture, int round, long questionId) {
        return new Presentation(quiz.path("sessionId").asInt(), fixture.user().getId(), round, questionId);
    }

    private static int receiptMask(JsonNode quiz, Fixture fixture) {
        return database.fromSession(em -> em.createNativeQuery("""
                SELECT presented_rounds FROM quiz_question_receipt WHERE user_id = :user AND quiz_session_id = :quiz
                """, Integer.class)
                .setParameter("user", fixture.user().getId())
                .setParameter("quiz", quiz.path("sessionId").asInt())
                .uniqueResultOptional().orElse(0));
    }

    private record Fixture(User user, long categoryId) {}
    private record Seen(Instant time, long views) {}

    private static Fixture fixture(String name, int count) {
        return database.fromTransaction(em -> {
            var category = new Category(name);
            var user = User.fromGoogle(name + "@example.test", "Testspiller", name);
            em.persist(category);
            em.persist(user);
            for (int i = 1; i <= count; i++) {
                var question = new Question(name + " " + i, Difficulty.EASY, category, new ArrayList<>());
                question.getAnswers().add(new Answer("Rigtigt", true, question));
                question.getAnswers().add(new Answer("Forkert", false, question));
                em.persist(question);
            }
            return new Fixture(user, category.getId());
        });
    }

    private static JsonNode startQuiz(Fixture fixture, User user) throws Exception {
        return startQuiz(fixture, user, 5);
    }

    private static JsonNode startQuiz(Fixture fixture, User user, int numberOfQuestions) throws Exception {
        var request = given().port(app.port()).contentType(ContentType.JSON)
                .body(Map.of("username", "Gæst", "numberOfQuestions", numberOfQuestions,
                        "categoryIds", List.of(fixture.categoryId())));
        if (user != null) request.header("Authorization", "Bearer " + auth.start(user).accessToken());
        return JSON.readTree(request.post("/quizzes").then().statusCode(201).extract().asString());
    }

    private static void acknowledge(JsonNode quiz, int round, String token, int status) {
        given().port(app.port()).header("X-Quiz-Token", token)
                .post("/quizzes/" + quiz.path("sessionId").asInt() + "/presented/" + round).then().statusCode(status);
    }

    private static JsonNode answer(JsonNode quiz, long answerId, int status) throws Exception {
        return JSON.readTree(given().port(app.port()).header("X-Quiz-Token", token(quiz)).contentType(ContentType.JSON)
                .body(Map.of("answerId", answerId)).post("/quizzes/" + quiz.path("sessionId").asInt() + "/answer")
                .then().statusCode(status).extract().asString());
    }

    private static JsonNode getQuestion(JsonNode quiz) throws Exception {
        return JSON.readTree(given().port(app.port()).header("X-Quiz-Token", token(quiz))
                .get("/quizzes/" + quiz.path("sessionId").asInt() + "/question")
                .then().statusCode(200).extract().asString());
    }

    private static String token(JsonNode quiz) {
        return quiz.path("participantToken").asText();
    }

    private static long questionId(JsonNode round) {
        return round.path("question").path("id").asLong();
    }

    private static long answerId(JsonNode round, String answerText) {
        for (JsonNode answer : round.path("question").path("answers")) {
            if (answer.path("text").asText().equals(answerText)) return answer.path("id").asLong();
        }
        return fail("Missing answer choice");
    }

    private static Map<Long, Seen> history(Fixture fixture) {
        return database.fromSession(em -> {
            var rows = em.createQuery("FROM UserQuestionHistory h WHERE h.id.userId = :id", UserQuestionHistory.class)
                    .setParameter("id", fixture.user().getId()).getResultList();
            var result = new HashMap<Long, Seen>();
            for (var row : rows) result.put(row.getQuestion().getId(), new Seen(row.getLastSeenAt(), row.getViewCount()));
            return result;
        });
    }

    private static void awaitHistory(Fixture fixture, int expectedCount) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (history(fixture).size() < expectedCount && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(expectedCount, history(fixture).size());
    }
}
