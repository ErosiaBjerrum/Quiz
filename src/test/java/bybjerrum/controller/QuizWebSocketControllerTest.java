package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.ContestantQuizSessionDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.dao.QuizSessionDAO;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizPhase;
import bybjerrum.provider.QuestionProvider;
import bybjerrum.security.TokenService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class QuizWebSocketControllerTest {

    private Javalin app;
    private EntityManagerFactory emf;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() {
        emf = HibernateConfig.getEntityManagerFactoryForTest();
        Category category = new CategoryDAO(emf).create(new Category("Geografi"));
        QuestionDAO questions = new QuestionDAO(emf);
        for (int i = 1; i <= 10; i++) {
            Question question = new Question("Spørgsmål " + i, Difficulty.EASY, category, new ArrayList<>());
            question.getAnswers().add(new Answer("Rigtigt", true, question));
            question.getAnswers().add(new Answer("Forkert", false, question));
            questions.create(question);
        }

        QuestionProvider testProvider = List::of;

        app = new ApplicationConfig()
                .createApp(emf, testProvider, new TokenService("test-secret"))
                .start(0);
    }

    @AfterEach
    void tearDown() {
        try {
            if (app != null) {
                app.stop();
            }
        } finally {
            HibernateConfig.shutdownTestEmf();
        }
    }

    @Test
    void socketsWithoutRoomMembershipReceiveNoRoomEvents() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.get("sessionId").asInt();
            String hostToken = room.get("participantToken").asText();
            String guestToken = join(http, room.get("roomCode").asText(), "Gæst");
            String otherRoomToken = createRoom(http).get("participantToken").asText();
            String singleplayerToken = post(http, "/quizzes", Map.of(
                    "username", "Solospiller", "numberOfQuestions", 5, "difficulty", "EASY"), 201)
                    .get("participantToken").asText();

            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(hostToken);
                guest.authenticate(guestToken);
                host.send("CLOCK");
                assertDoesNotThrow(() -> Long.parseLong(host.await("CLOCK:").substring("CLOCK:".length())));
                long startedAt = System.nanoTime();
                host.send("START");
                for (int seconds = 5; seconds >= 1; seconds--) {
                    assertEquals("COUNTDOWN:" + seconds, host.nextMessage());
                    assertEquals("COUNTDOWN:" + seconds, guest.nextMessage());
                }
                JsonNode question = json.readTree(host.nextMessage());
                assertEquals(question, json.readTree(guest.nextMessage()));
                assertEquals(30_000, question.get("deadline").asLong() - question.get("serverTime").asLong());
                assertTrue(System.nanoTime() - startedAt >= TimeUnit.SECONDS.toNanos(5));

                for (String token : List.of("", "invalid-participant", otherRoomToken, singleplayerToken)) {
                    try (QuizSocket denied = new QuizSocket(http, sessionId)) {
                        denied.send("AUTH:" + token);
                        denied.assertRoomAccessDenied();
                    }
                }
                try (QuizSocket pending = new QuizSocket(http, sessionId)) {
                    pending.assertNoRoomEvents();
                    pending.send("START");
                    pending.assertRoomAccessDenied();
                }

                var game = new QuizSessionDAO(emf).getById(sessionId);
                assertEquals(QuizPhase.QUESTION, game.getPhase());
                assertEquals(0, game.getCurrentQuestionIndex());
                assertFalse(game.isFinished());
                assertTrue(new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).stream()
                        .allMatch(p -> p.getScore() == 0 && !p.isAnsweredCurrentQuestion()));

                long answerId = question.get("answers").get(0).get("id").asLong();
                host.send("ANSWER:" + answerId);
                host.await("ANSWER_RECEIVED");
                guest.assertNoRoomEvents();
                guest.send("ANSWER:" + answerId);
                long correctAnswerId = 0;
                for (JsonNode answer : question.get("answers")) {
                    if ("Rigtigt".equals(answer.get("text").asText())) correctAnswerId = answer.get("id").asLong();
                }
                assertTrue(correctAnswerId > 0);
                assertEquals("CORRECT_ANSWER_ID:" + correctAnswerId, host.await("CORRECT_ANSWER_ID:"));
                assertEquals("CORRECT_ANSWER_ID:" + correctAnswerId, guest.await("CORRECT_ANSWER_ID:"));
                host.await("CORRECT_ANSWER:");
                guest.await("CORRECT_ANSWER:");
            }
        }
    }

    @Test
    void participantCanLeaveWithoutBlockingTheRoundAndHostCanEndTheQuiz() throws Exception {

        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode hostRoom = createRoom(http);
            int sessionId = hostRoom.get("sessionId").asInt();
            String roomCode = hostRoom.get("roomCode").asText();
            String hostToken = hostRoom.get("participantToken").asText();
            String leavingToken = join(http, roomCode, "Forlader");
            String stayingToken = join(http, roomCode, "Bliver");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket leaving = new QuizSocket(http, sessionId);
                 QuizSocket staying = new QuizSocket(http, sessionId)) {
                host.authenticate(hostToken);
                leaving.authenticate(leavingToken);
                staying.authenticate(stayingToken);
                leaving.send("START");
                assertEquals("ERROR: Only the host can start the quiz", leaving.await("ERROR:"));
                host.send("START");
                assertEquals("COUNTDOWN:5", host.nextMessage());
                host.send("START");
                assertEquals("ERROR: Quiz countdown is active", host.await("ERROR:"));
                staying.send("ANSWER:1");
                assertEquals("ERROR: Quiz countdown is active", staying.await("ERROR:"));
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny spiller"), 400);
                host.await("COUNTDOWN:1");
                JsonNode firstQuestion = json.readTree(host.await("{"));
                long answerId = firstQuestion.get("answers").get(0).get("id").asLong();
                leaving.await("{");
                staying.await("{");

                String participantsPath = "/quizzes/rooms/" + sessionId + "/participants";
                assertEquals(3, get(http, participantsPath, leavingToken).size());

                host.send("ANSWER:" + answerId);
                staying.send("ANSWER:" + answerId);
                host.await("ANSWER_RECEIVED");
                staying.await("ANSWER_RECEIVED");

                leaving.send("LEAVE");
                assertEquals("QUIZ_LEFT", leaving.await("QUIZ_"));
                assertEquals("PARTICIPANTS_UPDATED", host.await("PARTICIPANTS_UPDATED"));
                assertEquals("PARTICIPANTS_UPDATED", staying.await("PARTICIPANTS_UPDATED"));
                host.await("CORRECT_ANSWER:");
                staying.await("CORRECT_ANSWER:");
                JsonNode totals = json.readTree(host.await("{"));
                assertEquals(2, totals.size());
                assertFalse(totals.has("Forlader"));
                assertEquals(2, get(http, participantsPath, stayingToken).size());

                leaving.send("ANSWER:" + answerId);
                leaving.assertRoomAccessDenied();
                staying.send("NEXT");
                assertEquals("ERROR: Only the host can continue", staying.await("ERROR:"));
                host.send("NEXT");
                JsonNode nextQuestion = json.readTree(staying.await("{"));
                assertNotEquals(firstQuestion.get("id"), nextQuestion.get("id"));
                assertEquals(30_000, nextQuestion.get("deadline").asLong() - nextQuestion.get("serverTime").asLong());
                assertTrue(nextQuestion.get("deadline").asLong() >= firstQuestion.get("deadline").asLong());

                host.send("LEAVE");
                assertEquals("QUIZ_LEFT", host.await("QUIZ_"));
                assertEquals("HOST_LEFT", staying.await("HOST_LEFT"));
                assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny spiller"), 400);
            }
        }
    }

    @Test
    void hostOpensAndContinuesTheSharedLeaderboardOnlyBetweenRounds() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", Map.of(
                    "username", "Vært", "numberOfQuestions", 10, "difficulty", "EASY"), 201);
            int sessionId = room.get("sessionId").asInt();
            String guestToken = join(http, room.get("roomCode").asText(), "Gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(room.get("participantToken").asText());
                guest.authenticate(guestToken);
                host.send("START");
                host.await("COUNTDOWN:1");
                for (int number = 1; number <= 10; number++) {
                    JsonNode question = json.readTree(host.await("{"));
                    assertEquals(question, json.readTree(guest.await("{")));
                    String answer = "ANSWER:" + question.get("answers").get(0).get("id").asLong();
                    host.send(answer);
                    guest.send(answer);
                    host.await("CORRECT_ANSWER:");
                    guest.await("CORRECT_ANSWER:");
                    JsonNode scores = json.readTree(host.nextMessage());
                    assertEquals(scores, json.readTree(guest.nextMessage()));
                    host.send("NEXT");

                    if (number == 5) {
                        String board = host.nextMessage();
                        assertTrue(board.startsWith("LEADERBOARD:"));
                        assertEquals(board, guest.nextMessage());
                        JsonNode data = json.readTree(board.substring("LEADERBOARD:".length()));
                        assertEquals(5, data.get("questions").asInt());
                        assertEquals(scores, data.get("scores"));

                        host.send("NEXT");
                        assertEquals("ERROR: Use the current quiz screen to continue", host.nextMessage());
                        guest.send("CONTINUE");
                        assertEquals("ERROR: Only the host can continue", guest.nextMessage());
                        host.send("CONTINUE");
                    } else if (number == 10) {
                        assertEquals("QUIZ_FINISHED", host.nextMessage());
                        assertEquals("QUIZ_FINISHED", guest.nextMessage());
                    }
                }
            }
        }
    }

    private JsonNode createRoom(HttpClient client) throws Exception {
        return post(client, "/quizzes/rooms", Map.of(
                "username", "Vært", "numberOfQuestions", 5, "difficulty", "EASY"), 201);
    }

    private String join(HttpClient client, String roomCode, String name) throws Exception {
        return post(client, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", name), 200)
                .get("participantToken").asText();
    }

    private JsonNode post(HttpClient client, String path, Map<String, ?> body, int expectedStatus) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(api(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        HttpResponse<String> reply = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, reply.statusCode());
        return expectedStatus < 400 ? json.readTree(reply.body()) : null;
    }

    private JsonNode get(HttpClient client, String path, String participantToken) throws Exception {
        HttpResponse<String> reply = client.send(HttpRequest.newBuilder(api(path))
                        .header("X-Quiz-Token", participantToken).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode());
        return json.readTree(reply.body());
    }

    private URI api(String path) {
        return URI.create("http://localhost:" + app.port() + path);
    }

    private class QuizSocket implements WebSocket.Listener, AutoCloseable {
        private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        private final StringBuilder pendingText = new StringBuilder();
        private final WebSocket socket;

        QuizSocket(HttpClient client, int sessionId) throws Exception {
            socket = client.newWebSocketBuilder()
                    .buildAsync(URI.create("ws://localhost:" + app.port() + "/ws/quiz/" + sessionId), this)
                    .get(5, TimeUnit.SECONDS);
        }

        void authenticate(String participantToken) throws Exception {
            send("AUTH:" + participantToken);
            assertEquals("READY", messages.poll(5, TimeUnit.SECONDS));
        }

        void assertNoRoomEvents() throws InterruptedException {
            assertNull(messages.poll(300, TimeUnit.MILLISECONDS));
        }

        void assertRoomAccessDenied() throws Exception {
            assertEquals(1008, closeCode.get(5, TimeUnit.SECONDS));
            assertTrue(messages.isEmpty(), "A denied socket received room events");
        }

        @Override
        public CompletionStage<?> onClose(WebSocket connection, int statusCode, String reason) {
            closeCode.complete(statusCode);
            return null;
        }

        @Override
        public CompletionStage<?> onText(WebSocket connection, CharSequence data, boolean last) {
            pendingText.append(data);
            if (last) {
                messages.add(pendingText.toString());
                pendingText.setLength(0);
            }
            connection.request(1);
            return null;
        }

        void send(String message) throws Exception {
            socket.sendText(message, true).get(5, TimeUnit.SECONDS);
        }

        String nextMessage() throws InterruptedException {
            String message = messages.poll(5, TimeUnit.SECONDS);
            assertNotNull(message, "Missing WebSocket message");
            return message;
        }

        String await(String prefix) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                String message = messages.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (message != null && message.startsWith(prefix)) return message;
            }
            return fail("Missing WebSocket message starting with " + prefix);
        }

        @Override
        public void close() {
            socket.abort();
        }
    }

}
