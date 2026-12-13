package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.ContestantDAO;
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
import bybjerrum.service.QuizService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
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
    private QuizWebSocketController cleanupController;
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
                .createApp(emf, testProvider, new TokenService("test-secret"));
        QuizService service = new QuizService(new ContestantDAO(emf), new QuizSessionDAO(emf),
                new ContestantQuizSessionDAO(emf), new QuestionDAO(emf));
        cleanupController = new QuizWebSocketController(service);
        app.ws("/cleanup-test/{sessionId}", cleanupController::register);
        app.start(0);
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
                assertTrue(host.await("CLOCK").path("serverTime").asLong() > 0);
                long startedAt = System.nanoTime();
                host.send("START");
                for (int seconds = 5; seconds >= 1; seconds--) {
                    assertEquals(seconds, host.nextMessage("COUNTDOWN").path("seconds").asInt());
                    assertEquals(seconds, guest.nextMessage("COUNTDOWN").path("seconds").asInt());
                }
                JsonNode question = host.nextMessage("QUESTION");
                assertEquals(question, guest.nextMessage("QUESTION"));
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

                long correctAnswerId = 0;
                long wrongAnswerId = 0;
                for (JsonNode answer : question.path("question").get("answers")) {
                    if ("Rigtigt".equals(answer.get("text").asText())) correctAnswerId = answer.get("id").asLong();
                    else wrongAnswerId = answer.get("id").asLong();
                }
                assertTrue(correctAnswerId > 0);
                assertTrue(wrongAnswerId > 0);
                assertFalse(question.has("correctAnswerId"));
                host.send("ANSWER:" + correctAnswerId);
                assertFalse(host.await("ANSWER_RECEIVED").has("correct"));
                guest.assertNoRoomEvents();
                guest.send("ANSWER:" + wrongAnswerId);
                JsonNode feedback = host.await("FEEDBACK");
                JsonNode guestFeedback = guest.await("FEEDBACK");
                assertTrue(feedback.path("correct").booleanValue());
                assertTrue(guestFeedback.path("correct").isBoolean());
                assertFalse(guestFeedback.path("correct").booleanValue());
                assertEquals(correctAnswerId, feedback.path("correctAnswerId").asLong());
                assertEquals(correctAnswerId, guestFeedback.path("correctAnswerId").asLong());
                assertEquals("NEXT_QUESTION", feedback.path("nextAction").asText());
                assertFalse(feedback.has("rows"));
                assertFalse(question.has("rows"));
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
                assertEquals(roster(List.of("Vært"), false), host.authenticate(hostToken));
                String firstToken = join(http, roomCode, "Gæst");
                try (QuizSocket unconfirmed = new QuizSocket(http, sessionId)) {
                    unconfirmed.close();
                }
                assertEquals(json.valueToTree(List.of("Vært")), get(http, participantsPath, hostToken));
                assertEquals(1, new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).size());
                host.assertNoRoomEvents();
                host.send("START");
                assertEquals("Not enough players to start the quiz", host.nextMessage("ERROR").path("message").asText());

                String retryToken = join(http, roomCode, "Gæst");
                String lateToken = join(http, roomCode, "Sen gæst");
                assertNotEquals(firstToken, retryToken);
                try (QuizSocket guest = new QuizSocket(http, sessionId);
                     QuizSocket late = new QuizSocket(http, sessionId)) {
                    JsonNode fullLobby = roster(List.of("Vært", "Gæst"), true);
                    assertEquals(fullLobby, guest.authenticate(retryToken));
                    assertEquals(fullLobby, host.nextMessage("PARTICIPANTS_UPDATED"));
                    assertEquals(json.valueToTree(List.of("Vært", "Gæst")), get(http, participantsPath, hostToken));
                    post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Gæst"), 400);
                    host.send("START");
                    assertEquals(5, host.nextMessage("COUNTDOWN").path("seconds").asInt());
                    assertEquals(5, guest.nextMessage("COUNTDOWN").path("seconds").asInt());
                    late.send("AUTH:" + lateToken);
                    late.assertRoomAccessDenied();
                    assertEquals(host.await("QUESTION"), guest.await("QUESTION"));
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
                assertEquals("ROOM_FULL", post(http, "/quizzes/rooms/join",
                        Map.of("roomCode", roomCode, "username", "Ny spiller"), 400).path("code").asText());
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

            assertEquals("ROOM_NOT_FOUND", post(http, "/quizzes/rooms/join",
                    Map.of("roomCode", "00000", "username", guestName), 404).path("code").asText());
            for (String invalid : List.of(" \u00a0 ", " " + "Æ".repeat(16) + " ")) {
                assertEquals("INVALID_PLAYER_NAME", post(http, "/quizzes/rooms", Map.of(
                        "username", invalid, "numberOfQuestions", 5, "difficulties", List.of("EASY")), 400)
                        .path("code").asText());
                assertEquals("INVALID_PLAYER_NAME", post(http, "/quizzes/rooms/join",
                        Map.of("roomCode", roomCode, "username", invalid), 400).path("code").asText());
            }
            assertEquals("PLAYER_NAME_TAKEN", post(http, "/quizzes/rooms/join",
                    Map.of("roomCode", roomCode, "username", " søREN åsE "), 400).path("code").asText());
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

                    host.awaitCountdown(5);
                    boolean admitted = waiting.wasAdmitted();
                    if (admitted) {
                        assertEquals(5, waiting.await("COUNTDOWN").path("seconds").asInt());
                    } else {
                        waiting.assertRoomAccessDenied();
                    }
                    var members = new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId);
                    assertEquals(admitted ? 3 : 2, members.size());
                    assertEquals(admitted, members.stream()
                            .anyMatch(member -> waitingToken.equals(member.getParticipantToken())));
                    assertEquals("ROOM_ALREADY_STARTED", post(http, "/quizzes/rooms/join",
                            Map.of("roomCode", roomCode, "username", "Ny gæst"), 400).path("code").asText());
                    host.closeGracefully();
                    guest.await("HOST_LEFT");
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
                assertEquals("Only the host can start the quiz", leaving.await("ERROR").path("message").asText());
                host.send("START");
                assertEquals(5, host.nextMessage("COUNTDOWN").path("seconds").asInt());
                host.send("START");
                assertEquals("Quiz countdown is active", host.await("ERROR").path("message").asText());
                staying.send("ANSWER:1");
                assertEquals("Quiz countdown is active", staying.await("ERROR").path("message").asText());
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny spiller"), 400);
                host.awaitCountdown(1);
                JsonNode firstQuestion = host.await("QUESTION");
                long answerId = firstQuestion.path("question").get("answers").get(0).get("id").asLong();
                leaving.await("QUESTION");
                staying.await("QUESTION");

                String participantsPath = "/quizzes/rooms/" + sessionId + "/participants";
                assertEquals(3, get(http, participantsPath, leavingToken).size());

                host.send("ANSWER:" + answerId);
                staying.send("ANSWER:" + answerId);
                host.await("ANSWER_RECEIVED");
                staying.await("ANSWER_RECEIVED");

                leaving.closeGracefully();
                JsonNode remaining = roster(List.of("Vært", "Bliver"), false);
                assertEquals(remaining, host.await("PARTICIPANTS_UPDATED"));
                assertEquals(remaining, staying.await("PARTICIPANTS_UPDATED"));
                host.await("FEEDBACK");
                staying.await("FEEDBACK");
                assertEquals(2, get(http, participantsPath, stayingToken).size());

                staying.send("NEXT");
                assertEquals("Only the host can continue", staying.await("ERROR").path("message").asText());
                host.send("NEXT");
                JsonNode nextQuestion = staying.await("QUESTION");
                assertNotEquals(firstQuestion.path("question").get("id"), nextQuestion.path("question").get("id"));
                assertEquals(30_000, nextQuestion.get("deadline").asLong() - nextQuestion.get("serverTime").asLong());
                assertTrue(nextQuestion.get("deadline").asLong() >= firstQuestion.get("deadline").asLong());

                host.closeGracefully();
                staying.await("HOST_LEFT");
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
                host.awaitCountdown(5);

                guest.closeGracefully();
                host.nextMessage("NOT_ENOUGH_PLAYERS");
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
                host.awaitCountdown(1);
                JsonNode question = host.await("QUESTION");
                second.await("QUESTION");
                String answer = "ANSWER:" + question.path("question").get("answers").get(0).get("id").asLong();
                host.send(answer);
                second.send(answer);
                first.close();
                host.await("PARTICIPANTS_UPDATED");
                host.await("FEEDBACK");
                assertEquals(2, get(http, "/quizzes/rooms/" + sessionId + "/participants", hostToken).size());

                host.send("NEXT");
                host.await("QUESTION");
                second.close();
                host.await("NOT_ENOUGH_PLAYERS");
                assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                assertEquals(1, get(http, "/quizzes/rooms/" + sessionId + "/participants", hostToken).size());
                host.send("NEXT");
                assertEquals("Quiz is not showing results", host.await("ERROR").path("message").asText());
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
                first.nextMessage("HOST_LEFT");
                second.nextMessage("HOST_LEFT");
                assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny spiller"), 400);
            }
        }
    }

    @Test
    void silentHostOnTheLeaderboardAbortsForTheGuest() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", Map.of(
                    "username", "Vært", "numberOfQuestions", 10, "difficulties", List.of("EASY")), 201);
            int sessionId = room.get("sessionId").asInt();
            try (SilentConnection link = new SilentConnection(app.port());
                 QuizSocket host = new QuizSocket(http, sessionId, link.port());
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(room.get("participantToken").asText());
                guest.authenticate(join(http, room.get("roomCode").asText(), "Gæst"));
                host.send("START");
                host.awaitCountdown(1);
                for (int number = 1; number <= 5; number++) {
                    JsonNode question = host.await("QUESTION");
                    guest.await("QUESTION");
                    String answer = "ANSWER:" + question.path("question").get("answers").get(0).get("id").asLong();
                    host.send(answer);
                    guest.send(answer);
                    host.await("FEEDBACK");
                    guest.await("FEEDBACK");
                    host.send("NEXT");
                }
                assertEquals(host.await("LEADERBOARD"), guest.await("LEADERBOARD"));

                link.dropTraffic();
                JsonNode interruption = guest.messages.poll(55, TimeUnit.SECONDS);
                assertNotNull(interruption, "A silent host left the guest waiting on the leaderboard");
                assertEquals("HOST_LEFT", interruption.path("type").asText());
                assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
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
                host.awaitCountdown(1);
                for (int number = 1; number <= 10; number++) {
                    JsonNode question = host.await("QUESTION");
                    assertEquals(question, guest.await("QUESTION"));
                    assertEquals(json.valueToTree(Map.of("current", number, "total", 10)), question.path("progress"));
                    assertFalse(question.has("rows"));
                    String answer = null;
                    for (JsonNode option : question.path("question").get("answers")) {
                        if ("Rigtigt".equals(option.get("text").asText())) {
                            answer = "ANSWER:" + option.get("id").asLong();
                        }
                    }
                    assertNotNull(answer);
                    if (number == 1) {
                        host.send(answer + ":0");
                        assertEquals("Invalid answer ID", host.await("ERROR").path("message").asText());
                    }
                    host.send(answer);
                    if (number == 1) {
                        host.await("ANSWER_RECEIVED");
                        host.send(answer);
                        assertEquals("Already answered", host.await("ERROR").path("message").asText());
                    }
                    guest.send(answer);
                    departing.send(answer);
                    JsonNode feedback = host.await("FEEDBACK");
                    assertEquals(feedback, guest.await("FEEDBACK"));
                    String nextAction = switch (number) {
                        case 5 -> "SHOW_LEADERBOARD";
                        case 10 -> "SHOW_RESULT";
                        default -> "NEXT_QUESTION";
                    };
                    assertEquals(nextAction, feedback.path("nextAction").asText());
                    assertFalse(feedback.has("rows"));
                    if (number == 5) {
                        assertNull(host.messages.poll(30, TimeUnit.SECONDS),
                                "Healthy players were disconnected during feedback");
                    }
                    if (number == 10) {
                        departing.closeGracefully();
                        host.await("PARTICIPANTS_UPDATED");
                        guest.await("PARTICIPANTS_UPDATED");
                    }
                    host.send("NEXT");

                    if (number == 5) {
                        JsonNode board = host.nextMessage("LEADERBOARD");
                        assertEquals(board, guest.nextMessage("LEADERBOARD"));
                        assertEquals(json.valueToTree(Map.of("current", 5, "total", 10)), board.path("progress"));
                        assertFalse(board.has("nextAction"));
                        assertEquals(json.valueToTree(List.of(new QuizService.Standing("Afgående", 10, 1),
                                new QuizService.Standing("Gæst", 10, 1), new QuizService.Standing("Vært", 10, 1))),
                                board.path("rows"));

                        host.send("NEXT");
                        assertEquals("Use the current quiz screen to continue", host.nextMessage("ERROR").path("message").asText());
                        guest.send("CONTINUE");
                        assertEquals("Only the host can continue", guest.nextMessage("ERROR").path("message").asText());
                        host.send("CONTINUE");
                    } else if (number == 10) {
                        JsonNode result = host.nextMessage("QUIZ_FINISHED");
                        assertEquals(result, guest.nextMessage("QUIZ_FINISHED"));
                        assertEquals(json.valueToTree(List.of(new QuizService.Standing("Gæst", 20, 1),
                                new QuizService.Standing("Vært", 20, 1))), result.path("rows"));
                    }
                }
            }
        }
    }

    @Test
    void completedRoomIsRemovedAfterTheLastSocketClosesAndKeepsItsScores() throws Exception {
        Map<?, ?> registry = roomRegistry(cleanupController);
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.get("sessionId").asInt();
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket guest = roomCleanupSocket(http, sessionId)) {
                host.authenticate(room.get("participantToken").asText());
                guest.authenticate(cleanupController.prepareRoomJoin(room.get("roomCode").asText(), "Gæst").participantToken());
                assertTrue(registry.containsKey(sessionId));
                host.send("START");
                host.awaitCountdown(1);
                for (int number = 1; number <= 5; number++) {
                    JsonNode question = host.await("QUESTION");
                    guest.await("QUESTION");
                    for (JsonNode option : question.path("question").get("answers")) {
                        if ("Rigtigt".equals(option.get("text").asText())) {
                            host.send("ANSWER:" + option.get("id").asLong());
                            guest.send("ANSWER:" + option.get("id").asLong());
                        }
                    }
                    host.await("FEEDBACK");
                    guest.await("FEEDBACK");
                    host.send("NEXT");
                }
                assertEquals(host.await("QUIZ_FINISHED"), guest.await("QUIZ_FINISHED"));
                host.close();
                guest.send("CLOCK");
                guest.await("CLOCK");
                assertTrue(registry.containsKey(sessionId));
            }
            assertRoomRemoved(registry, sessionId);
            assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
            assertEquals(List.of(10, 10), new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId)
                    .stream().map(participant -> participant.getScore()).toList());
        }
    }

    @Test
    void interruptedRoomIsRemovedAndARejectedConnectionDoesNotLeaveAnEntry() throws Exception {
        Map<?, ?> registry = roomRegistry(cleanupController);
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.get("sessionId").asInt();
            String hostToken = room.get("participantToken").asText();
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket guest = roomCleanupSocket(http, sessionId)) {
                host.authenticate(hostToken);
                guest.authenticate(cleanupController.prepareRoomJoin(room.get("roomCode").asText(), "Gæst").participantToken());
                host.close();
                guest.await("HOST_LEFT");
                assertTrue(registry.containsKey(sessionId));
            }
            assertRoomRemoved(registry, sessionId);
            try (QuizSocket rejected = roomCleanupSocket(http, sessionId)) {
                rejected.send("AUTH:" + hostToken);
                rejected.assertRoomAccessDenied();
            }
            assertRoomRemoved(registry, sessionId);
            assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
            assertEquals(2, new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).size());
        }
    }

    private QuizSocket roomCleanupSocket(HttpClient http, int sessionId) throws Exception {
        return new QuizSocket(http, URI.create("ws://localhost:" + app.port() + "/cleanup-test/" + sessionId));
    }

    private Map<?, ?> roomRegistry(QuizWebSocketController controller) throws Exception {
        var field = QuizWebSocketController.class.getDeclaredField("rooms");
        field.setAccessible(true);
        return (Map<?, ?>) field.get(controller);
    }

    private void assertRoomRemoved(Map<?, ?> registry, int sessionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (registry.containsKey(sessionId) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertFalse(registry.containsKey(sessionId), "An empty finished room remains in the registry");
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
        return json.readTree(reply.body());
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

    private static class SilentConnection implements AutoCloseable {
        private final ServerSocket listener;
        private final Socket server;
        private volatile boolean droppingTraffic;

        SilentConnection(int serverPort) throws IOException {
            InetAddress loopback = InetAddress.getLoopbackAddress();
            listener = new ServerSocket(0, 1, loopback);
            server = new Socket(loopback, serverPort);
            Thread.startVirtualThread(() -> {
                try (Socket client = listener.accept()) {
                    Thread.startVirtualThread(() -> forward(client, server));
                    forward(server, client);
                } catch (IOException ignored) {
                    // Closing the fixture ends the forwarding in both directions.
                }
            });
        }

        int port() {
            return listener.getLocalPort();
        }

        void dropTraffic() {
            droppingTraffic = true;
        }

        private void forward(Socket source, Socket target) {
            try {
                var input = source.getInputStream();
                var output = target.getOutputStream();
                byte[] buffer = new byte[4096];
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (!droppingTraffic) output.write(buffer, 0, count);
                }
            } catch (IOException ignored) {
                // The socket may close while either side is reading.
            }
        }

        @Override
        public void close() throws IOException {
            listener.close();
            server.close();
        }
    }

    private JsonNode roster(List<String> participants, boolean canStart) {
        return json.valueToTree(Map.of("participants", participants, "canStart", canStart));
    }

    private class QuizSocket implements WebSocket.Listener, AutoCloseable {
        private final LinkedBlockingQueue<JsonNode> messages = new LinkedBlockingQueue<>();
        private final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        private final CompletableFuture<Boolean> admission = new CompletableFuture<>();
        private final StringBuilder pendingText = new StringBuilder();
        private final WebSocket socket;

        QuizSocket(HttpClient client, int sessionId) throws Exception {
            this(client, sessionId, app.port());
        }

        QuizSocket(HttpClient client, int sessionId, int port) throws Exception {
            this(client, URI.create("ws://localhost:" + port + "/ws/quiz/" + sessionId));
        }

        QuizSocket(HttpClient client, URI uri) throws Exception {
            socket = client.newWebSocketBuilder()
                    .buildAsync(uri, this)
                    .get(5, TimeUnit.SECONDS);
        }

        JsonNode authenticate(String participantToken) throws Exception {
            send("AUTH:" + participantToken);
            return nextMessage("READY");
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
                JsonNode message;
                try {
                    message = json.readTree(pendingText.toString());
                } catch (IOException exception) {
                    throw new AssertionError("Invalid WebSocket JSON", exception);
                }
                messages.add(message);
                if ("READY".equals(message.path("type").asText())) admission.complete(true);
                pendingText.setLength(0);
            }
            connection.request(1);
            return null;
        }

        void send(String message) throws Exception {
            socket.sendText(message, true).get(5, TimeUnit.SECONDS);
        }

        void closeGracefully() throws Exception {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
        }

        JsonNode nextMessage(String type) throws InterruptedException {
            JsonNode message = messages.poll(5, TimeUnit.SECONDS);
            assertNotNull(message, "Missing WebSocket message: " + type);
            assertEquals(type, message.path("type").asText());
            return message.path("data");
        }

        JsonNode await(String type) throws InterruptedException {
            return await(type, data -> true);
        }

        void awaitCountdown(int seconds) throws InterruptedException {
            await("COUNTDOWN", data -> data.path("seconds").asInt() == seconds);
        }

        private JsonNode await(String type, java.util.function.Predicate<JsonNode> matches) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(7);
            while (System.nanoTime() < deadline) {
                JsonNode message = messages.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (message != null && type.equals(message.path("type").asText()) && matches.test(message.path("data"))) {
                    return message.path("data");
                }
            }
            return fail("Missing WebSocket message: " + type);
        }

        @Override
        public void close() {
            socket.abort();
        }
    }

}
