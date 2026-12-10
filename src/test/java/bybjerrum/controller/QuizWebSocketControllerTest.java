package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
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
    void testWebSocketConnection() throws Exception {

        CompletableFuture<String> receivedMessage = new CompletableFuture<>();

        try (HttpClient client = HttpClient.newHttpClient()) {

            WebSocket socket = client.newWebSocketBuilder()
                    .buildAsync(
                            URI.create("ws://localhost:" + app.port() + "/ws/quiz/1"),
                            new WebSocket.Listener() {
                                @Override
                                public java.util.concurrent.CompletionStage<?> onText(
                                        WebSocket webSocket,
                                        CharSequence data,
                                        boolean last) {

                                    receivedMessage.complete(data.toString());
                                    webSocket.request(1);
                                    return null;
                                }
                            }
                    ).get(5, TimeUnit.SECONDS);

            assertEquals("Connected to quiz 1",
                    receivedMessage.get(5, TimeUnit.SECONDS));

            socket.sendClose(WebSocket.NORMAL_CLOSURE, "Done")
                    .get(5, TimeUnit.SECONDS);
        }
    }

    private WebSocket connectClient(
            HttpClient client,
            CompletableFuture<String> message) throws Exception {

        return client.newWebSocketBuilder()
                .buildAsync(
                        URI.create("ws://localhost:" + app.port() + "/ws/quiz/1"),
                        new WebSocket.Listener() {
                            @Override
                            public java.util.concurrent.CompletionStage<?> onText(
                                    WebSocket socket,
                                    CharSequence data,
                                    boolean last) {

                                message.complete(data.toString());
                                socket.request(1);
                                return null;
                            }
                        }
                ).get(5, TimeUnit.SECONDS);
    }

    @Test
    void testTwoWebSocketConnections() throws Exception {

        CompletableFuture<String> message1 = new CompletableFuture<>();
        CompletableFuture<String> message2 = new CompletableFuture<>();

        try (HttpClient client = HttpClient.newHttpClient()) {

            WebSocket socket1 = connectClient(client, message1);
            WebSocket socket2 = connectClient(client, message2);

            assertEquals("Connected to quiz 1",
                    message1.get(5, TimeUnit.SECONDS));

            assertEquals("Connected to quiz 1",
                    message2.get(5, TimeUnit.SECONDS));

            socket1.sendClose(WebSocket.NORMAL_CLOSURE, "Done")
                    .get(5, TimeUnit.SECONDS);

            socket2.sendClose(WebSocket.NORMAL_CLOSURE, "Done")
                    .get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void participantCanLeaveWithoutBlockingTheRoundAndHostCanEndTheQuiz() throws Exception {
        Category category = new CategoryDAO(emf).create(new Category("Geografi"));
        QuestionDAO questions = new QuestionDAO(emf);
        for (int i = 1; i <= 5; i++) {
            Question question = new Question("Spørgsmål " + i, Difficulty.EASY, category, new ArrayList<>());
            question.getAnswers().add(new Answer("Rigtigt", true, question));
            question.getAnswers().add(new Answer("Forkert", false, question));
            questions.create(question);
        }

        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode hostRoom = post(http, "/quizzes/rooms", Map.of(
                    "username", "Vært", "numberOfQuestions", 5, "difficulty", "EASY"), 201);
            int sessionId = hostRoom.get("sessionId").asInt();
            String roomCode = hostRoom.get("roomCode").asText();
            String hostToken = hostRoom.get("participantToken").asText();
            String leavingToken = join(http, roomCode, "Forlader");
            String stayingToken = join(http, roomCode, "Bliver");
            String otherRoomToken = post(http, "/quizzes/rooms", Map.of(
                    "username", "Anden vært", "numberOfQuestions", 5, "difficulty", "EASY"), 201)
                    .get("participantToken").asText();

            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket leaving = new QuizSocket(http, sessionId);
                 QuizSocket staying = new QuizSocket(http, sessionId)) {
                host.send("START:" + hostToken);
                JsonNode firstQuestion = json.readTree(host.await("{"));
                long answerId = firstQuestion.get("answers").get(0).get("id").asLong();
                leaving.await("{");
                staying.await("{");

                leaving.send("LEAVE:" + otherRoomToken);
                assertEquals("LEAVE_FAILED", leaving.await("LEAVE_"));
                String participantsPath = "/quizzes/rooms/" + sessionId + "/participants";
                assertEquals(3, get(http, participantsPath).size());

                host.send("ANSWER:" + hostToken + ":" + answerId);
                staying.send("ANSWER:" + stayingToken + ":" + answerId);
                host.await("ANSWER_RECEIVED");
                staying.await("ANSWER_RECEIVED");

                leaving.send("LEAVE:" + leavingToken);
                assertEquals("QUIZ_LEFT", leaving.await("QUIZ_"));
                assertEquals("PARTICIPANTS_UPDATED", host.await("PARTICIPANTS_UPDATED"));
                assertEquals("PARTICIPANTS_UPDATED", staying.await("PARTICIPANTS_UPDATED"));
                host.await("CORRECT_ANSWER:");
                staying.await("CORRECT_ANSWER:");
                JsonNode totals = json.readTree(host.await("{"));
                assertEquals(2, totals.size());
                assertFalse(totals.has("Forlader"));
                assertEquals(2, get(http, participantsPath).size());

                leaving.send("ANSWER:" + leavingToken + ":" + answerId);
                assertEquals("ERROR: Invalid participant token", leaving.await("ERROR:"));
                host.send("NEXT:" + hostToken);
                JsonNode nextQuestion = json.readTree(staying.await("{"));
                assertNotEquals(firstQuestion.get("id"), nextQuestion.get("id"));

                host.send("LEAVE:" + hostToken);
                assertEquals("QUIZ_LEFT", host.await("QUIZ_"));
                assertEquals("HOST_LEFT", staying.await("HOST_LEFT"));
                assertTrue(get(http, "/quizzes/" + sessionId + "/status").get("finished").asBoolean());
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny spiller"), 400);
                host.send("NEXT:" + hostToken);
                assertEquals("ERROR: Quiz is not showing results", host.await("ERROR:"));
            }
        }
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

    private JsonNode get(HttpClient client, String path) throws Exception {
        HttpResponse<String> reply = client.send(HttpRequest.newBuilder(api(path)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode());
        return json.readTree(reply.body());
    }

    private URI api(String path) {
        return URI.create("http://localhost:" + app.port() + path);
    }

    private class QuizSocket implements WebSocket.Listener, AutoCloseable {
        private final LinkedBlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder pendingText = new StringBuilder();
        private final WebSocket socket;

        QuizSocket(HttpClient client, int sessionId) throws Exception {
            socket = client.newWebSocketBuilder()
                    .buildAsync(URI.create("ws://localhost:" + app.port() + "/ws/quiz/" + sessionId), this)
                    .get(5, TimeUnit.SECONDS);
            await("Connected to quiz ");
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
