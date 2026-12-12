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
import java.util.Arrays;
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
                    "username", "Solospiller", "numberOfQuestions", 5, "difficulties", List.of("EASY")), 201)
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
                host.assertNoRoomEvents();
                guest.assertNoRoomEvents();
            }
        }
    }

    @Test
    void guestCountsOnlyAfterWebSocketAuthenticationAndMayRetryAfterFailedConnection() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.get("sessionId").asInt();
            String roomCode = room.get("roomCode").asText();
            String hostToken = room.get("participantToken").asText();
            String participantsPath = "/quizzes/rooms/" + sessionId + "/participants";
            assertEquals(0, get(http, participantsPath, hostToken).size());

            try (QuizSocket host = new QuizSocket(http, sessionId)) {
                host.authenticate(hostToken);
                String firstToken = join(http, roomCode, "Gæst");
                try (QuizSocket unconfirmed = new QuizSocket(http, sessionId)) {
                    unconfirmed.close();
                }
                assertEquals(json.valueToTree(List.of("Vært")), get(http, participantsPath, hostToken));
                assertEquals(1, new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).size());
                host.assertNoRoomEvents();
                host.send("START");
                assertEquals("ERROR: Not enough players to start the quiz", host.nextMessage());

                String retryToken = join(http, roomCode, "Gæst");
                String lateToken = join(http, roomCode, "Sen gæst");
                assertNotEquals(firstToken, retryToken);
                try (QuizSocket guest = new QuizSocket(http, sessionId);
                     QuizSocket late = new QuizSocket(http, sessionId)) {
                    guest.authenticate(retryToken);
                    assertEquals("PARTICIPANTS_UPDATED", host.nextMessage());
                    assertEquals(json.valueToTree(List.of("Vært", "Gæst")), get(http, participantsPath, hostToken));
                    post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Gæst"), 400);
                    host.send("START");
                    assertEquals("COUNTDOWN:5", host.nextMessage());
                    assertEquals("COUNTDOWN:5", guest.nextMessage());
                    late.send("AUTH:" + lateToken);
                    late.assertRoomAccessDenied();
                    assertEquals(json.readTree(host.await("{")), json.readTree(guest.await("{")));
                }
            }
        }
    }

    @Test
    void simultaneousAdmissionsCannotExceedTenPlayers() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.get("sessionId").asInt();
            String roomCode = room.get("roomCode").asText();
            String hostToken = room.get("participantToken").asText();
            List<QuizSocket> existingGuests = new ArrayList<>();

            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket first = new QuizSocket(http, sessionId);
                 QuizSocket second = new QuizSocket(http, sessionId)) {
                host.authenticate(hostToken);
                for (int i = 1; i <= 8; i++) {
                    QuizSocket guest = new QuizSocket(http, sessionId);
                    existingGuests.add(guest);
                    guest.authenticate(join(http, roomCode, "Gæst " + i));
                }

                String firstToken = join(http, roomCode, "Første ansøger");
                String secondToken = join(http, roomCode, "Anden ansøger");
                sendTogether(new SocketCommand(first, "AUTH:" + firstToken),
                        new SocketCommand(second, "AUTH:" + secondToken));

                assertExactlyOneAdmitted(first, second);
                assertEquals(10, get(http, "/quizzes/rooms/" + sessionId + "/participants", hostToken).size());
                assertEquals(10, new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).size());
            } finally {
                existingGuests.forEach(QuizSocket::close);
            }
        }
    }

    @Test
    void multiplayerNamesAreTrimmedValidatedAndUniqueAcrossCreationAndJoining() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", Map.of(
                    "username", "  Søren Åse  ", "numberOfQuestions", 5, "difficulties", List.of("EASY")), 201);
            int sessionId = room.get("sessionId").asInt();
            String roomCode = room.get("roomCode").asText();
            String hostToken = room.get("participantToken").asText();
            String guestName = "Ø".repeat(15);

            for (String invalid : List.of(" \u00a0 ", " " + "Æ".repeat(16) + " ")) {
                post(http, "/quizzes/rooms", Map.of(
                        "username", invalid, "numberOfQuestions", 5, "difficulties", List.of("EASY")), 400);
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", invalid), 400);
            }
            post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", " søREN åsE "), 400);
            String guestToken = join(http, roomCode, "  " + guestName + "  ");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(hostToken);
                guest.authenticate(guestToken);
                assertEquals(json.valueToTree(List.of("Søren Åse", guestName)),
                        get(http, "/quizzes/rooms/" + sessionId + "/participants", hostToken));
            }
        }
    }

    @Test
    void simultaneousAdmissionsWithTheSameNameOnlyRegisterOnePlayer() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.get("sessionId").asInt();
            String roomCode = room.get("roomCode").asText();
            String hostToken = room.get("participantToken").asText();
            String firstToken = join(http, roomCode, "Freja");
            String secondToken = join(http, roomCode, "FREJA");

            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket first = new QuizSocket(http, sessionId);
                 QuizSocket second = new QuizSocket(http, sessionId)) {
                host.authenticate(hostToken);
                sendTogether(new SocketCommand(first, "AUTH:" + firstToken),
                        new SocketCommand(second, "AUTH:" + secondToken));

                assertExactlyOneAdmitted(first, second);
                JsonNode participants = get(http, "/quizzes/rooms/" + sessionId + "/participants", hostToken);
                assertEquals(2, participants.size());
                assertTrue(participants.get(1).asText().equalsIgnoreCase("Freja"));
                assertEquals(2, new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).size());
            }
        }
    }

    @Test
    void simultaneousAdmissionAndStartEitherIncludeTheGuestFromCountdownOrRejectThem() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            for (int attempt = 0; attempt < 5; attempt++) {
                JsonNode room = createRoom(http);
                int sessionId = room.get("sessionId").asInt();
                String roomCode = room.get("roomCode").asText();
                String hostToken = room.get("participantToken").asText();
                String guestToken = join(http, roomCode, "Gæst");
                String waitingToken = join(http, roomCode, "Ventende gæst");

                try (QuizSocket host = new QuizSocket(http, sessionId);
                     QuizSocket guest = new QuizSocket(http, sessionId);
                     QuizSocket waiting = new QuizSocket(http, sessionId)) {
                    host.authenticate(hostToken);
                    guest.authenticate(guestToken);
                    sendTogether(new SocketCommand(host, "START"),
                            new SocketCommand(waiting, "AUTH:" + waitingToken));

                    host.await("COUNTDOWN:5");
                    boolean admitted = waiting.wasAdmitted();
                    if (admitted) {
                        assertEquals("COUNTDOWN:5", waiting.await("COUNTDOWN:"));
                    } else {
                        waiting.assertRoomAccessDenied();
                    }
                    var members = new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId);
                    assertEquals(admitted ? 3 : 2, members.size());
                    assertEquals(admitted, members.stream()
                            .anyMatch(member -> waitingToken.equals(member.getParticipantToken())));
                    post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny gæst"), 400);
                    host.send("LEAVE");
                    host.await("QUIZ_LEFT");
                }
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
                host.await("PARTICIPANTS_UPDATED");
                host.await("PARTICIPANTS_UPDATED");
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
    void guestLeavingDuringCountdownAbortsTheQuizWhenOnlyTheHostRemains() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.get("sessionId").asInt();
            String roomCode = room.get("roomCode").asText();
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(room.get("participantToken").asText());
                guest.authenticate(join(http, roomCode, "Gæst"));
                host.await("PARTICIPANTS_UPDATED");
                host.send("START");
                host.await("COUNTDOWN:5");

                guest.send("LEAVE");
                assertEquals("QUIZ_LEFT", guest.await("QUIZ_LEFT"));
                assertEquals("NOT_ENOUGH_PLAYERS", host.nextMessage());
                assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                assertNull(host.messages.poll(5_100, TimeUnit.MILLISECONDS), "The cancelled countdown sent another event");
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny spiller"), 400);
            }
        }
    }

    @Test
    void disconnectedGuestsCanLeaveTwoPlayersPlayingButNotOne() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.get("sessionId").asInt();
            String roomCode = room.get("roomCode").asText();
            String hostToken = room.get("participantToken").asText();
            String firstToken = join(http, roomCode, "Første gæst");
            String secondToken = join(http, roomCode, "Anden gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket first = new QuizSocket(http, sessionId);
                 QuizSocket second = new QuizSocket(http, sessionId)) {
                host.authenticate(hostToken);
                first.authenticate(firstToken);
                second.authenticate(secondToken);
                host.send("START");
                host.await("COUNTDOWN:1");
                JsonNode question = json.readTree(host.await("{"));
                second.await("{");
                String answer = "ANSWER:" + question.get("answers").get(0).get("id").asLong();
                host.send(answer);
                second.send(answer);
                first.close();
                host.await("PARTICIPANTS_UPDATED");
                host.await("CORRECT_ANSWER:");
                assertEquals(2, get(http, "/quizzes/rooms/" + sessionId + "/participants", hostToken).size());

                host.send("NEXT");
                host.await("{");
                second.close();
                assertEquals("NOT_ENOUGH_PLAYERS", host.await("NOT_ENOUGH_PLAYERS"));
                assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                assertEquals(1, get(http, "/quizzes/rooms/" + sessionId + "/participants", hostToken).size());
                host.send("NEXT");
                assertEquals("ERROR: Quiz is not showing results", host.await("ERROR:"));
            }
        }
    }

    @Test
    void hostDisconnectingInTheLobbyAbortsForBothGuests() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.get("sessionId").asInt();
            String roomCode = room.get("roomCode").asText();
            String firstToken = join(http, roomCode, "Første gæst");
            String secondToken = join(http, roomCode, "Anden gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket first = new QuizSocket(http, sessionId);
                 QuizSocket second = new QuizSocket(http, sessionId)) {
                host.authenticate(room.get("participantToken").asText());
                first.authenticate(firstToken);
                second.authenticate(secondToken);

                first.await("PARTICIPANTS_UPDATED");
                host.close();
                assertEquals("HOST_LEFT", first.nextMessage());
                assertEquals("HOST_LEFT", second.nextMessage());
                assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny spiller"), 400);
            }
        }
    }

    @Test
    void hostOpensTheSharedLeaderboardAndAllRemainingPlayersReceiveTheFinalScores() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", Map.of(
                    "username", "Vært", "numberOfQuestions", 10, "difficulties", List.of("EASY")), 201);
            int sessionId = room.get("sessionId").asInt();
            String roomCode = room.get("roomCode").asText();
            String guestToken = join(http, roomCode, "Gæst");
            String departingToken = join(http, roomCode, "Afgående");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId);
                 QuizSocket departing = new QuizSocket(http, sessionId)) {
                host.authenticate(room.get("participantToken").asText());
                guest.authenticate(guestToken);
                departing.authenticate(departingToken);
                host.send("START");
                host.await("COUNTDOWN:1");
                for (int number = 1; number <= 10; number++) {
                    JsonNode question = json.readTree(host.await("{"));
                    assertEquals(question, json.readTree(guest.await("{")));
                    String answer = null;
                    for (JsonNode option : question.get("answers")) {
                        if ("Rigtigt".equals(option.get("text").asText())) {
                            answer = "ANSWER:" + option.get("id").asLong();
                        }
                    }
                    assertNotNull(answer);
                    if (number == 1) {
                        host.send(answer + ":0");
                        assertEquals("ERROR: Invalid answer ID", host.await("ERROR:"));
                    }
                    host.send(answer);
                    if (number == 1) {
                        host.await("ANSWER_RECEIVED");
                        host.send(answer);
                        assertEquals("ERROR: Already answered", host.await("ERROR:"));
                    }
                    guest.send(answer);
                    departing.send(answer);
                    host.await("CORRECT_ANSWER:");
                    guest.await("CORRECT_ANSWER:");
                    if (number == 10) {
                        departing.send("LEAVE");
                        assertEquals("QUIZ_LEFT", departing.await("QUIZ_LEFT"));
                        host.await("PARTICIPANTS_UPDATED");
                        guest.await("PARTICIPANTS_UPDATED");
                    }
                    host.send("NEXT");

                    if (number == 5) {
                        String board = host.nextMessage();
                        assertTrue(board.startsWith("LEADERBOARD:"));
                        assertEquals(board, guest.nextMessage());
                        JsonNode data = json.readTree(board.substring("LEADERBOARD:".length()));
                        assertEquals(5, data.get("questions").asInt());
                        assertEquals(json.valueToTree(Map.of("Vært", 10, "Gæst", 10, "Afgående", 10)), data.get("scores"));

                        host.send("NEXT");
                        assertEquals("ERROR: Use the current quiz screen to continue", host.nextMessage());
                        guest.send("CONTINUE");
                        assertEquals("ERROR: Only the host can continue", guest.nextMessage());
                        host.send("CONTINUE");
                    } else if (number == 10) {
                        String finalMessage = host.nextMessage();
                        assertTrue(finalMessage.startsWith("QUIZ_FINISHED:"));
                        assertEquals(finalMessage, guest.nextMessage());
                        JsonNode finalScores = json.readTree(finalMessage.substring("QUIZ_FINISHED:".length()));
                        assertEquals(2, finalScores.size());
                        assertEquals(20, finalScores.get("Vært").asInt());
                        assertEquals(20, finalScores.get("Gæst").asInt());
                        assertFalse(finalScores.has("Afgående"));
                    }
                }
            }
        }
    }

    private record SocketCommand(QuizSocket socket, String message) {}

    private void sendTogether(SocketCommand... commands) throws Exception {
        CompletableFuture<Void> start = new CompletableFuture<>();
        var sends = Arrays.stream(commands)
                .map(command -> start.thenComposeAsync(ignored -> command.socket().socket.sendText(command.message(), true)))
                .toArray(CompletableFuture[]::new);
        start.complete(null);
        CompletableFuture.allOf(sends).get(5, TimeUnit.SECONDS);
    }

    private void assertExactlyOneAdmitted(QuizSocket first, QuizSocket second) throws Exception {
        boolean firstAdmitted = first.wasAdmitted();
        assertNotEquals(firstAdmitted, second.wasAdmitted());
        (firstAdmitted ? second : first).assertRoomAccessDenied();
    }

    private JsonNode createRoom(HttpClient client) throws Exception {
        return post(client, "/quizzes/rooms", Map.of(
                "username", "Vært", "numberOfQuestions", 5, "difficulties", List.of("EASY")), 201);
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
        private final CompletableFuture<Boolean> admission = new CompletableFuture<>();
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

        boolean wasAdmitted() throws Exception {
            return admission.get(5, TimeUnit.SECONDS);
        }

        void assertRoomAccessDenied() throws Exception {
            assertEquals(1008, closeCode.get(5, TimeUnit.SECONDS));
            assertTrue(messages.isEmpty(), "A denied socket received room events");
        }

        @Override
        public CompletionStage<?> onClose(WebSocket connection, int statusCode, String reason) {
            closeCode.complete(statusCode);
            admission.complete(false);
            return null;
        }

        @Override
        public CompletionStage<?> onText(WebSocket connection, CharSequence data, boolean last) {
            pendingText.append(data);
            if (last) {
                String message = pendingText.toString();
                messages.add(message);
                if (message.equals("READY")) admission.complete(true);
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
