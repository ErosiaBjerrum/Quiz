package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.security.TokenService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
        app = new ApplicationConfig().createApp(emf, List::of, new TokenService("test-secret")).start(0);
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
        for (int i = 0; i < 10; i++) {
            String body = given().port(app.port()).header("X-Quiz-Token", participantToken)
                    .get("/quizzes/" + sessionId + "/question")
                    .then().statusCode(200).extract().asString();
            JsonNode question = JSON.readTree(body);
            assertTrue(ids.add(question.get("id").asLong()));
            String text = question.get("text").asText();
            assertTrue(text.startsWith("Natur") || text.startsWith("Historie"), text);
            if (text.startsWith("Natur")) nature++;
            int points = pointsFor(question);
            if (points == 1) easy++;
            String feedback = given().port(app.port()).header("X-Quiz-Token", participantToken)
                    .contentType(ContentType.JSON).body(Map.of("answerId", correctAnswerId(question)))
                    .post("/quizzes/" + sessionId + "/answer").then().statusCode(200).extract().asString();
            JsonNode result = JSON.readTree(feedback);
            assertEquals(points, result.get("pointsEarned").asInt());
        }
        assertEquals(5, easy);
        assertEquals(5, nature);
        given().port(app.port()).header("X-Quiz-Token", participantToken)
                .get("/quizzes/" + sessionId + "/status").then().statusCode(200)
                .body("finished", equalTo(true)).body("score", equalTo(30));
    }

    @Test
    void speedBonusUsesFilteredQuestionsAndIgnoresMissingAndLateAnswers() throws Exception {
        var settings = new java.util.HashMap<>(settings("Vært", 5));
        settings.put("scoringMode", "SPEED_BONUS");
        JsonNode room = post("/quizzes/rooms", settings, 201);
        int sessionId = room.get("sessionId").asInt();
        String hostToken = room.get("participantToken").asText();
        JsonNode guest = post("/quizzes/rooms/join",
                Map.of("username", "Gæst", "roomCode", room.get("roomCode").asText()), 200);
        assertEquals(5, guest.get("totalQuestions").asInt());

        BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        BlockingQueue<String> guestMessages = new LinkedBlockingQueue<>();
        URI uri = URI.create("ws://localhost:" + app.port() + "/ws/quiz/" + sessionId);
        try (HttpClient client = HttpClient.newHttpClient()) {
            WebSocket hostSocket = connect(client, uri, messages, hostToken);
            WebSocket guestSocket = connect(client, uri, guestMessages, guest.get("participantToken").asText());
            try {
                assertEquals("PARTICIPANTS_UPDATED", messages.poll(5, TimeUnit.SECONDS));
                hostSocket.sendText("START", true).get(5, TimeUnit.SECONDS);
                var questions = new HashSet<Long>();
                int hostMax = 0;
                int guestMax = 0;
                for (int round = 0; round < 5; round++) {
                    JsonNode question = nextJson(messages);
                    assertTrue(questions.add(question.get("id").asLong()));
                    String text = question.get("text").asText();
                    assertTrue(text.startsWith("Natur") || text.startsWith("Historie"), text);
                    assertEquals(30_000, question.get("deadline").asLong() - question.get("serverTime").asLong());
                    hostMax += pointsFor(question) * 500;
                    long answerId = correctAnswerId(question);
                    hostSocket.sendText("ANSWER:" + answerId, true).get(5, TimeUnit.SECONDS);
                    assertEquals("ANSWER_RECEIVED", messages.poll(5, TimeUnit.SECONDS));
                    if (round < 4) {
                        guestMax += pointsFor(question) * 500;
                        guestSocket.sendText("ANSWER:" + answerId, true).get(5, TimeUnit.SECONDS);
                    }
                    assertEquals("CORRECT_ANSWER_ID:" + answerId, messages.poll(35, TimeUnit.SECONDS));
                    assertEquals("CORRECT_ANSWER:Korrekt", messages.poll(5, TimeUnit.SECONDS));
                    if (round == 4) {
                        guestSocket.sendText("ANSWER:" + answerId, true).get(5, TimeUnit.SECONDS);
                        String reply;
                        do {
                            reply = guestMessages.poll(5, TimeUnit.SECONDS);
                            assertNotNull(reply);
                        } while (!reply.startsWith("ERROR:"));
                        assertEquals("ERROR: Question is not active", reply);
                    }
                    hostSocket.sendText("NEXT", true).get(5, TimeUnit.SECONDS);
                }
                String finalMessage = messages.poll(5, TimeUnit.SECONDS);
                assertNotNull(finalMessage);
                assertTrue(finalMessage.startsWith("QUIZ_FINISHED:"));
                JsonNode finalScores = JSON.readTree(finalMessage.substring("QUIZ_FINISHED:".length()));
                assertTrue(finalScores.get("Vært").asInt() >= hostMax / 2 && finalScores.get("Vært").asInt() <= hostMax);
                assertTrue(finalScores.get("Gæst").asInt() >= guestMax / 2 && finalScores.get("Gæst").asInt() <= guestMax);
                String guestFinal;
                do {
                    guestFinal = guestMessages.poll(5, TimeUnit.SECONDS);
                    assertNotNull(guestFinal);
                } while (!guestFinal.startsWith("QUIZ_FINISHED:"));
                assertEquals(finalMessage, guestFinal);
            } finally {
                hostSocket.abort();
                guestSocket.abort();
            }
        }
    }

    private WebSocket connect(HttpClient client, URI uri, BlockingQueue<String> messages, String participantToken)
            throws Exception {
        WebSocket socket = client.newWebSocketBuilder().buildAsync(uri, new WebSocket.Listener() {
            private final StringBuilder frame = new StringBuilder();

            @Override
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                frame.append(data);
                if (last) {
                    messages.add(frame.toString());
                    frame.setLength(0);
                }
                ws.request(1);
                return null;
            }
        }).get(5, TimeUnit.SECONDS);
        socket.sendText("AUTH:" + participantToken, true).get(5, TimeUnit.SECONDS);
        assertEquals("READY", messages.poll(5, TimeUnit.SECONDS));
        return socket;
    }

    @Test
    void rejectsEmptyUnknownAndUnfulfillableFilters() throws Exception {
        given().port(app.port()).contentType(ContentType.JSON)
                .body(Map.of("username", "Tester", "numberOfQuestions", 5, "difficulties", List.of()))
                .post("/quizzes").then().statusCode(400);
        given().port(app.port()).contentType(ContentType.JSON)
                .body(Map.of("username", "Tester", "numberOfQuestions", 5, "categoryIds", List.of(Long.MAX_VALUE)))
                .post("/quizzes/rooms").then().statusCode(400);
        assertEquals("Not enough questions available", post("/quizzes", settings("Tester", 15), 400)
                .get("msg").asText());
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

    private JsonNode nextJson(BlockingQueue<String> messages) throws Exception {
        for (int i = 0; i < 6; i++) {
            String message = messages.poll(5, TimeUnit.SECONDS);
            assertNotNull(message, "No WebSocket response");
            assertFalse(message.startsWith("ERROR:"), message);
            if (message.startsWith("{")) return JSON.readTree(message);
        }
        return fail("No JSON WebSocket response");
    }

    private long correctAnswerId(JsonNode question) {
        for (JsonNode answer : question.get("answers")) {
            if ("Korrekt".equals(answer.get("text").asText())) return answer.get("id").asLong();
        }
        return fail("Question has no correct answer");
    }

    private int pointsFor(JsonNode question) {
        return switch (question.get("difficulty").asText()) {
            case "VERY_EASY" -> 1;
            case "VERY_HARD" -> 5;
            default -> fail("Question outside selected difficulties");
        };
    }
}
