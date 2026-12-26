package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuestionOrder;
import bybjerrum.entity.QuizPhase;
import bybjerrum.entity.QuizSession;
import bybjerrum.security.TokenService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.hibernate.SessionFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.*;

class QuizFiltersTest {
    private static Javalin app;
    private static long firstCategory;
    private static long secondCategory;
    private static final ObjectMapper JSON = new ObjectMapper();

    @BeforeAll
    static void startServer() {
        var emf = HibernateConfig.getEntityManagerFactoryForTest();
        var categories = new CategoryDAO(emf);
        var questions = new QuestionDAO(emf);
        Category first = categories.create(new Category("Natur"));
        Category second = categories.create(new Category("Historie"));
        Category excluded = categories.create(new Category("Musik"));
        firstCategory = first.getId();
        secondCategory = second.getId();

        for (Category category : List.of(first, second, excluded)) {
            for (Difficulty difficulty : List.of(Difficulty.VERY_EASY, Difficulty.MEDIUM, Difficulty.VERY_HARD)) {
                for (int number = 1; number <= 3; number++) {
                    Question question = new Question(category.getName() + " " + difficulty + " " + number,
                            difficulty, category, new ArrayList<>());
                    question.getAnswers().add(new Answer("Korrekt", true, question));
                    question.getAnswers().add(new Answer("Forkert", false, question));
                    questions.create(question);
                }
            }
        }
        app = new ApplicationConfig().createApp(emf, new TokenService("test-secret"), Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), false).start(0);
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
    void singleplayerRespectsBothFiltersAndScoresAllSelectedQuestions() throws Exception {
        JsonNode quiz = post("/quizzes", settings("Tester", 10), 201);
        int sessionId = quiz.get("sessionId").asInt();
        String participantToken = quiz.get("participantToken").asText();
        var ids = new HashSet<Long>();
        int easy = 0;
        int nature = 0;
        int previousPoints = 0;
        JsonNode round = quiz.path("round");
        for (int i = 0; i < 10; i++) {
            assertEquals(i + 1, round.path("progress").path("current").asInt());
            assertEquals(10, round.path("progress").path("total").asInt());
            JsonNode question = round.path("question");
            Set<String> fields = new HashSet<>();
            question.fieldNames().forEachRemaining(fields::add);
            assertEquals(Set.of("id", "text", "difficulty", "category", "categoryIconKey", "basePoints", "answers"), fields);
            assertTrue(ids.add(question.get("id").asLong()));
            String text = question.get("text").asText();
            assertTrue(text.startsWith("Natur") || text.startsWith("Historie"), text);
            assertEquals(text.startsWith("Natur") ? "Natur" : "Historie", question.path("category").asText());
            assertEquals(text.startsWith("Natur") ? "nature" : "history", question.path("categoryIconKey").asText());
            if (text.startsWith("Natur")) nature++;
            int points = pointsFor(question);
            assertTrue(points >= previousPoints);
            previousPoints = points;
            assertEquals(points * 500, question.path("basePoints").intValue());
            if (points == 1) easy++;
            String feedback = given().port(app.port()).header("X-Quiz-Token", participantToken)
                    .contentType(ContentType.JSON).body(Map.of("answerId", correctAnswerId(question)))
                    .post("/quizzes/" + sessionId + "/answer").then().statusCode(200).extract().asString();
            JsonNode result = JSON.readTree(feedback);
            assertEquals(points * 500, result.get("pointsEarned").asInt());
            assertEquals(i == 9, result.path("finished").asBoolean());
            if (i == 9) {
                assertEquals(15_000, result.path("maxScore").asInt());
                assertEquals(15_000, result.path("totalScore").asInt());
            } else {
                round = getQuestion(sessionId, participantToken);
                assertEquals(2, round.path("question").path("answers").size());
                for (JsonNode answer : round.path("question").path("answers")) {
                    assertEquals(2, answer.size());
                    assertTrue(answer.has("id") && answer.has("text"));
                }
            }
        }
        assertEquals(5, easy);
        assertEquals(5, nature);
        given().port(app.port()).header("X-Quiz-Token", participantToken)
                .get("/quizzes/" + sessionId + "/status").then().statusCode(200)
                .body("finished", equalTo(true)).body("score", equalTo(15_000));
    }

    @Test
    void randomQuestionOrderIsStoredForBothGameModes() throws Exception {
        for (String route : List.of("/quizzes", "/quizzes/rooms")) {
            var settings = new HashMap<>(settings("Tester", 5));
            settings.put("questionOrder", "RANDOM");
            int sessionId = post(route, settings, 201).path("sessionId").asInt();
            HibernateConfig.getEntityManagerFactoryForTest().unwrap(SessionFactory.class).inSession(em ->
                    assertEquals(QuestionOrder.RANDOM, em.find(QuizSession.class, sessionId).getQuestionOrder()));
        }
    }

    @Test
    void hostAndJoiningParticipantReceiveTheSameLobbySettings() throws Exception {
        int count = 10;
        JsonNode host = post("/quizzes/rooms", settings("Vært", count), 201);
        JsonNode guest = post("/quizzes/rooms/join",
                Map.of("username", "Gæst", "roomCode", host.path("roomCode").asText()), 200);
        for (JsonNode room : List.of(host, guest)) {
            assertEquals(count, room.path("numberOfQuestions").asInt());
            assertFalse(room.has("scoringMode"));
            assertFalse(room.hasNonNull("teamCount"));
        }
        assertEquals(host.path("sessionId"), guest.path("sessionId"));
        assertEquals(host.path("roomCode"), guest.path("roomCode"));
        assertNotEquals(host.path("participantToken"), guest.path("participantToken"));
    }

    @Test
    void nullTeamCountIsOrdinaryMultiplayer() throws Exception {
        var request = new HashMap<>(settings("Vært", 5));
        request.put("teamCount", null);
        JsonNode host = post("/quizzes/rooms", request, 201);
        assertFalse(host.hasNonNull("teamCount"));
        HibernateConfig.getEntityManagerFactoryForTest().unwrap(SessionFactory.class).inSession(em -> {
            var room = em.find(QuizSession.class, host.get("sessionId").asInt());
            assertNull(room.getTeamCount());
            assertTrue(room.getTeamNames().isEmpty());
        });
    }

    @Test
    void roomCodeDeterminesTeamModeForJoiningPlayers() throws Exception {
        var request = new HashMap<>(settings("Vært", 5));
        request.put("teamCount", 2);
        JsonNode host = post("/quizzes/rooms", request, 201);
        JsonNode guest = post("/quizzes/rooms/join",
                Map.of("username", "Gæst", "roomCode", host.get("roomCode").asText()), 200);
        assertEquals(2, host.path("teamCount").asInt());
        assertEquals(2, guest.path("teamCount").asInt());
        assertEquals(host.get("sessionId"), guest.get("sessionId"));
        HibernateConfig.getEntityManagerFactoryForTest().unwrap(SessionFactory.class).inSession(em -> {
            var room = em.find(QuizSession.class, host.get("sessionId").asInt());
            assertEquals(2, room.getTeamCount());
            assertEquals(List.of("Hold 1", "Hold 2"), room.getTeamNames());
        });
    }

    @Test
    void onlyMultiplayerAcceptsAnIntegerTeamCountFromTwoThroughEight() throws Exception {
        var request = new HashMap<>(settings("Vært", 5));
        for (Object invalid : List.of(1, 9, 2.5, "2", true, 4_294_967_298L)) {
            request.put("teamCount", invalid);
            post("/quizzes/rooms", request, 400);
        }
        request.put("teamCount", 2);
        post("/quizzes", request, 400);
    }

    @Test
    void speedBonusUsesFilteredQuestionsAndIgnoresMissingAndLateAnswers() throws Exception {
        JsonNode room = post("/quizzes/rooms", settings("Vært", 5), 201);
        int sessionId = room.get("sessionId").asInt();
        String hostToken = room.get("participantToken").asText();
        HibernateConfig.getEntityManagerFactoryForTest().unwrap(SessionFactory.class).inSession(em -> {
            var lobby = em.find(QuizSession.class, sessionId);
            assertEquals(QuizPhase.LOBBY, lobby.getPhase());
            assertTrue(lobby.getQuestions().isEmpty());
            assertEquals(5, lobby.getNumberOfQuestions());
            assertEquals(QuestionOrder.ASCENDING, lobby.getQuestionOrder());
            assertEquals(Set.of(Difficulty.VERY_EASY, Difficulty.VERY_HARD), lobby.getDifficultyFilters());
            assertEquals(Set.of(firstCategory, secondCategory),
                    Set.copyOf(lobby.getCategoryFilters().stream().map(Category::getId).toList()));
        });
        JsonNode guest = post("/quizzes/rooms/join",
                Map.of("username", "Gæst", "roomCode", room.get("roomCode").asText()), 200);
        assertEquals(5, guest.path("numberOfQuestions").asInt());
        assertFalse(guest.has("scoringMode"));

        BlockingQueue<JsonNode> messages = new LinkedBlockingQueue<>();
        BlockingQueue<JsonNode> guestMessages = new LinkedBlockingQueue<>();
        URI uri = URI.create("ws://localhost:" + app.port() + "/ws/quiz/" + sessionId);
        try (HttpClient client = HttpClient.newHttpClient()) {
            WebSocket hostSocket = connect(client, uri, messages, hostToken);
            WebSocket guestSocket = connect(client, uri, guestMessages, guest.get("participantToken").asText());
            try {
                nextEvent(messages, "PARTICIPANTS_UPDATED", 5);
                hostSocket.sendText("START", true).get(5, TimeUnit.SECONDS);
                var questions = new HashSet<Long>();
                int hostMax = 0;
                int guestMax = 0;
                int previousPoints = 0;
                for (int round = 0; round < 5; round++) {
                    JsonNode data = awaitEvent(messages, "QUESTION");
                    assertEquals(data, awaitEvent(guestMessages, "QUESTION"));
                    JsonNode question = data.path("question");
                    assertTrue(questions.add(question.get("id").asLong()));
                    String text = question.get("text").asText();
                    assertTrue(text.startsWith("Natur") || text.startsWith("Historie"), text);
                    long answerStart = data.path("answerStart").asLong();
                    var presentation = data.path("presentation");
                    assertEquals(150, presentation.path("metadataCharacterMillis").asInt());
                    assertEquals(55, presentation.path("questionCharacterMillis").asInt());
                    long questionOffset = presentation.path("difficultyLabel").asText().length() * 150L + 210;
                    long presentationDuration = questionOffset + text.length() * 55L + 1200;
                    assertEquals(0, presentation.path("difficultyOffset").asLong());
                    assertEquals(questionOffset, presentation.path("questionOffset").asLong());
                    assertEquals(presentationDuration, presentation.path("duration").asLong());
                    assertEquals(presentationDuration, answerStart - data.path("serverTime").asLong());
                    assertEquals(30_000, data.path("deadline").asLong() - answerStart);
                    assertEquals(pointsFor(question) * 500, question.path("basePoints").intValue());
                    assertTrue(pointsFor(question) >= previousPoints);
                    previousPoints = pointsFor(question);
                    hostMax += pointsFor(question) * 500;
                    long answerId = correctAnswerId(question);
                    if (round == 0) {
                        hostSocket.sendText("ANSWER:" + answerId, true).get(5, TimeUnit.SECONDS);
                        assertEquals("QUESTION_NOT_STARTED", nextEvent(messages, "ERROR", 5).path("code").asText());
                    }
                    Thread.sleep(Math.max(0, answerStart - System.currentTimeMillis() + 50));
                    hostSocket.sendText("ANSWER:" + answerId, true).get(5, TimeUnit.SECONDS);
                    nextEvent(messages, "ANSWER_RECEIVED", 5);
                    if (round < 4) {
                        guestMax += pointsFor(question) * 500;
                        guestSocket.sendText("ANSWER:" + answerId, true).get(5, TimeUnit.SECONDS);
                    }
                    JsonNode feedback = nextEvent(messages, "FEEDBACK", 35);
                    assertEquals(answerId, feedback.path("correctAnswerId").asLong());
                    assertTrue(feedback.path("correct").booleanValue());
                    assertEquals(1, feedback.path("opponentAnswers").size());
                    assertEquals("Gæst", feedback.path("opponentAnswers").get(0).path("name").asText());
                    if (round < 4) {
                        assertEquals(answerId, feedback.path("opponentAnswers").get(0).path("answerId").asLong());
                    } else {
                        assertTrue(feedback.path("opponentAnswers").get(0).path("answerId").isNull());
                    }
                    JsonNode guestFeedback = awaitEvent(guestMessages, "FEEDBACK");
                    assertEquals(answerId, guestFeedback.path("correctAnswerId").asLong());
                    assertEquals(JSON.getNodeFactory().booleanNode(round < 4), guestFeedback.path("correct"));
                    assertEquals(JSON.valueToTree(List.of(Map.of("name", "Vært", "answerId", answerId))),
                            guestFeedback.path("opponentAnswers"));
                    if (round == 4) {
                        guestSocket.sendText("ANSWER:" + answerId, true).get(5, TimeUnit.SECONDS);
                        assertEquals("Question is not active", awaitEvent(guestMessages, "ERROR").path("message").asText());
                    }
                    hostSocket.sendText("NEXT", true).get(5, TimeUnit.SECONDS);
                }
                JsonNode result = nextEvent(messages, "QUIZ_FINISHED", 5);
                var scores = new HashMap<String, Integer>();
                result.path("rows").forEach(row -> scores.put(row.path("name").asText(), row.path("score").asInt()));
                assertTrue(scores.get("Vært") >= hostMax / 2 && scores.get("Vært") <= hostMax);
                assertTrue(scores.get("Gæst") >= guestMax / 2 && scores.get("Gæst") <= guestMax);
                assertEquals(result, awaitEvent(guestMessages, "QUIZ_FINISHED"));
            } finally {
                hostSocket.abort();
                guestSocket.abort();
            }
        }
    }

    private WebSocket connect(HttpClient client, URI uri, BlockingQueue<JsonNode> messages, String participantToken)
            throws Exception {
        WebSocket socket = client.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {
            private final StringBuilder frame = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                frame.append(data);
                if (last) {
                    try {
                        messages.add(JSON.readTree(frame.toString()));
                    } catch (IOException exception) {
                        throw new AssertionError("Invalid WebSocket JSON", exception);
                    }
                    frame.setLength(0);
                }
                ws.request(1);
                return null;
            }
        }).get(5, TimeUnit.SECONDS);
        socket.sendText("AUTH:" + participantToken, true).get(5, TimeUnit.SECONDS);
        nextEvent(messages, "READY", 5);
        return socket;
    }

    @Test
    void supportsThirtyAndFiftyQuestionsInBothGameModes() throws Exception {
        var emf = HibernateConfig.getEntityManagerFactoryForTest();
        Category category = new CategoryDAO(emf).create(new Category("Lang quiz"));
        var questions = new QuestionDAO(emf);
        for (int i = 1; i <= 50; i++) {
            Question question = new Question("Lang quiz " + i, Difficulty.VERY_EASY, category, new ArrayList<>());
            question.getAnswers().add(new Answer("Korrekt", true, question));
            question.getAnswers().add(new Answer("Forkert", false, question));
            questions.create(question);
        }
        for (int count : List.of(30, 50)) {
            var settings = Map.<String, Object>of("username", "Tester", "numberOfQuestions", count,
                    "difficulties", List.of("VERY_EASY"), "categoryIds", List.of(category.getId()));
            JsonNode room = post("/quizzes/rooms", settings, 201);
            assertEquals(count, room.path("numberOfQuestions").asInt());
            JsonNode quiz = post("/quizzes", settings, 201);
            int sessionId = quiz.path("sessionId").asInt();
            String token = quiz.path("participantToken").asText();
            JsonNode round = quiz.path("round");
            var ids = new HashSet<Long>();
            for (int i = 1; i <= count; i++) {
                assertEquals(i, round.path("progress").path("current").asInt());
                assertEquals(count, round.path("progress").path("total").asInt());
                JsonNode question = round.path("question");
                assertTrue(ids.add(question.path("id").asLong()));
                String feedback = given().port(app.port()).header("X-Quiz-Token", token)
                        .contentType(ContentType.JSON).body(Map.of("answerId", correctAnswerId(question)))
                        .post("/quizzes/" + sessionId + "/answer").then().statusCode(200).extract().asString();
                JsonNode result = JSON.readTree(feedback);
                assertEquals(i == count, result.path("finished").asBoolean());
                if (i == count) {
                    assertEquals(count * 500, result.path("totalScore").asInt());
                    assertEquals(count * 500, result.path("maxScore").asInt());
                }
                if (i < count) round = getQuestion(sessionId, token);
            }
        }
    }

    @Test
    void rejectsEmptyUnknownAndUnfulfillableFilters() throws Exception {
        given().port(app.port()).contentType(ContentType.JSON)
                .body(Map.of("username", "Tester", "numberOfQuestions", 5, "difficulties", List.of()))
                .post("/quizzes").then().statusCode(400).body("code", equalTo("INVALID_REQUEST"));
        given().port(app.port()).contentType(ContentType.JSON)
                .body(Map.of("username", "Tester", "numberOfQuestions", 5, "categoryIds", List.of(Long.MAX_VALUE)))
                .post("/quizzes/rooms").then().statusCode(400).body("code", equalTo("INVALID_REQUEST"));
        for (String route : List.of("/quizzes", "/quizzes/rooms")) {
            var invalidOrder = new HashMap<>(settings("Tester", 5));
            invalidOrder.put("questionOrder", "UNKNOWN");
            post(route, invalidOrder, 400);
            JsonNode error = post(route, settings("Tester", 15), 400);
            assertEquals("Not enough questions available", error.path("msg").asText());
            assertEquals("NOT_ENOUGH_QUESTIONS", error.path("code").asText());
        }
    }

    @Test
    void rejectsLegacyFieldsAndRequiresAtLeastOneFilterList() {
        for (String route : List.of("/quizzes", "/quizzes/rooms")) {
            for (Map<String, Object> filters : List.<Map<String, Object>>of(
                    Map.of("difficulty", "VERY_EASY", "categoryId", firstCategory),
                    Map.of("difficulties", List.of("VERY_EASY", "VERY_HARD"), "difficulty", "VERY_EASY"),
                    Map.of("categoryIds", List.of(firstCategory, secondCategory), "categoryId", firstCategory),
                    Map.of())) {
                var request = new HashMap<>(filters);
                request.put("username", "Tester");
                request.put("numberOfQuestions", 5);
                given().port(app.port()).contentType(ContentType.JSON)
                        .body(request).post(route).then().statusCode(400);
            }
        }
    }

    private Map<String, Object> settings(String username, int count) {
        return Map.of("username", username, "numberOfQuestions", count,
                "difficulties", List.of("VERY_EASY", "VERY_HARD"),
                "categoryIds", List.of(firstCategory, secondCategory));
    }

    private JsonNode post(String route, Map<String, Object> settings, int status) throws Exception {
        String body = given().port(app.port()).contentType(ContentType.JSON).body(settings).post(route)
                .then().statusCode(status).extract().asString();
        return JSON.readTree(body);
    }

    private JsonNode nextEvent(BlockingQueue<JsonNode> messages, String type, int timeout) throws InterruptedException {
        JsonNode message = messages.poll(timeout, TimeUnit.SECONDS);
        assertNotNull(message, "Missing WebSocket message: " + type);
        assertEquals(type, message.path("type").asText());
        return message.path("data");
    }

    private JsonNode awaitEvent(BlockingQueue<JsonNode> messages, String type) throws InterruptedException {
        for (JsonNode message; (message = messages.poll(7, TimeUnit.SECONDS)) != null;) {
            String actualType = message.path("type").asText();
            if (type.equals(actualType)) return message.path("data");
            assertNotEquals("ERROR", actualType, message.toString());
        }
        return fail("Missing WebSocket message: " + type);
    }

    private long correctAnswerId(JsonNode question) {
        for (JsonNode answer : question.get("answers")) {
            if ("Korrekt".equals(answer.get("text").asText())) return answer.get("id").asLong();
        }
        return fail("Question has no correct answer");
    }

    private JsonNode getQuestion(int sessionId, String token) throws Exception {
        return JSON.readTree(given().port(app.port()).header("X-Quiz-Token", token)
                .get("/quizzes/" + sessionId + "/question").then().statusCode(200).extract().asString());
    }

    private int pointsFor(JsonNode question) {
        return switch (question.get("difficulty").asText()) {
            case "VERY_EASY" -> 1;
            case "VERY_HARD" -> 5;
            default -> fail("Question outside selected difficulties");
        };
    }
}
