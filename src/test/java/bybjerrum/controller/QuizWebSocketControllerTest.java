package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.ContestantQuizSessionDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.dao.QuestionHistoryDAO;
import bybjerrum.dao.QuizSessionDAO;
import bybjerrum.dao.UserDAO;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Contestant;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizPhase;
import bybjerrum.entity.QuizSession;
import bybjerrum.entity.User;
import bybjerrum.entity.UserQuestionHistory;
import bybjerrum.security.AuthSessions;
import bybjerrum.security.TokenService;
import bybjerrum.service.QuizService;
import bybjerrum.service.PersonalizedQuestionSelection;
import bybjerrum.service.QuestionPresentationService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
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
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class QuizWebSocketControllerTest {

    private Javalin app;
    private Javalin cleanupApp;
    private EntityManagerFactory emf;
    private QuizWebSocketController cleanupController;
    private final AtomicLong ticketClock = new AtomicLong();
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


        app = new ApplicationConfig()
                .createApp(emf, new TokenService("test-secret"));
        QuizService service = new QuizService(new QuizSessionDAO(emf),
                new ContestantQuizSessionDAO(emf), new QuestionDAO(emf),
                new PersonalizedQuestionSelection(new QuestionHistoryDAO(emf), Clock.systemUTC()),
                new QuestionPresentationService(new QuestionHistoryDAO(emf), Clock.systemUTC()), Clock.systemUTC());
        cleanupController = new QuizWebSocketController(service, ticketClock::get);
        app.start(0);
    }

    @AfterEach
    void tearDown() {
        try {
            if (cleanupApp != null) {
                cleanupApp.stop();
            }
            if (app != null) {
                app.stop();
            }
        } finally {
            HibernateConfig.shutdownTestEmf();
        }
    }

    @Test
    void quizParticipationUsesTheAuthenticatedAccountAndAllowsSeparateSessions() throws Exception {
        var users = new UserDAO(emf);
        User email = users.createUser("email@example.test", "Samme navn", "test-password");
        User google = users.createGoogleUser("google@example.test", "Samme navn", "test-subject");
        try (HttpClient http = HttpClient.newHttpClient()) {
            String emailToken = accountToken(email);
            String googleToken = accountToken(google);
            var solo = post(http, "/quizzes", settings(), 201, emailToken);
            var googleSolo = post(http, "/quizzes", settings(), 201, googleToken);
            var guestSolo = post(http, "/quizzes", settings(), 201);
            var room = post(http, "/quizzes/rooms", settings(), 201, emailToken);
            var otherRoom = post(http, "/quizzes/rooms", settings(), 201, emailToken);
            assertEquals(email.getId(), participantUserId(ticket(solo)));
            assertEquals(google.getId(), participantUserId(ticket(googleSolo)));
            assertNull(participantUserId(ticket(guestSolo)));
            assertEquals(email.getId(), participantUserId(ticket(room)));
            assertEquals(email.getId(), participantUserId(ticket(otherRoom)));
            var rejectedRequest = new HashMap<>(settings());
            rejectedRequest.put("userId", google.getId());
            post(http, "/quizzes", rejectedRequest, 400);

            var googleJoin = post(http, "/quizzes/rooms/join", joinSettings(room), 200, googleToken);
            var guestJoin = post(http, "/quizzes/rooms/join", joinSettings(room), 200);
            try (QuizSocket host = new QuizSocket(http, room.path("sessionId").asInt());
                 QuizSocket second = new QuizSocket(http, room.path("sessionId").asInt());
                 QuizSocket guest = new QuizSocket(http, room.path("sessionId").asInt())) {
                host.authenticate(ticket(room));
                assertEquals(roster(List.of("Samme navn", "Samme navn (2)"), true), second.authenticate(ticket(googleJoin)));
                guest.authenticate(ticket(guestJoin));
                assertEquals(google.getId(), participantUserId(ticket(googleJoin)));
                assertNull(participantUserId(ticket(guestJoin)));
            }
        }
    }

    @Test
    void rejectsDuplicateAccountForTheHostAndForConcurrentJoins() throws Exception {
        var users = new UserDAO(emf);
        User owner = users.createUser("host@example.test", "Vært", "test-password");
        User player = users.createUser("other@example.test", "Spiller", "test-password");
        try (HttpClient http = HttpClient.newHttpClient()) {
            String ownerToken = accountToken(owner);
            var room = post(http, "/quizzes/rooms", settings(), 201, ownerToken);
            var hostAgain = post(http, "/quizzes/rooms/join", joinSettings(room), 409, ownerToken);
            assertEquals(QuizService.ACCOUNT_ALREADY_IN_ROOM, hostAgain.path("code").asText());
            assertEquals("Din konto deltager allerede i dette quizrum.", hostAgain.path("msg").asText());

            String playerToken = accountToken(player);
            var firstRequest = postRequest("/quizzes/rooms/join", joinSettings(room), playerToken);
            var secondRequest = postRequest("/quizzes/rooms/join", joinSettings(room), accountToken(player));
            var go = new CompletableFuture<Void>();
            var producerOne = go.thenComposeAsync(ignored -> http.sendAsync(firstRequest, HttpResponse.BodyHandlers.ofString()));
            var producerTwo = go.thenComposeAsync(ignored -> http.sendAsync(secondRequest, HttpResponse.BodyHandlers.ofString()));
            go.complete(null);
            var firstTicket = producerOne.get(5, TimeUnit.SECONDS);
            var secondTicket = producerTwo.get(5, TimeUnit.SECONDS);
            assertEquals(200, firstTicket.statusCode());
            assertEquals(200, secondTicket.statusCode());
            String firstToken = ticket(json.readTree(firstTicket.body()));
            String secondToken = ticket(json.readTree(secondTicket.body()));
            int sessionId = room.path("sessionId").asInt();
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket first = new QuizSocket(http, sessionId);
                 QuizSocket second = new QuizSocket(http, sessionId);
                 QuizSocket duplicateHostSocket = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                duplicateHostSocket.send("AUTH:" + ticket(room));
                assertTrue(duplicateHostSocket.await("STATE").path("room").path("isHost").asBoolean());
                assertEquals(4001, host.closeCode.get(5, TimeUnit.SECONDS));
                sendTogether(new SocketCommand(first, "AUTH:" + firstToken), new SocketCommand(second, "AUTH:" + secondToken));
                boolean firstAdmitted = first.wasAdmitted();
                assertNotEquals(firstAdmitted, second.wasAdmitted());
                assertEquals(QuizService.ACCOUNT_ALREADY_IN_ROOM, (firstAdmitted ? second : first).rejectionReason());
                assertEquals(player.getId(), participantUserId(firstAdmitted ? firstToken : secondToken));
                assertEquals(2, new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).size());
                assertEquals(QuizService.ACCOUNT_ALREADY_IN_ROOM,
                        post(http, "/quizzes/rooms/join", joinSettings(room), 409, playerToken).path("code").asText());
            }
        }
    }

    @Test
    void accountCanReturnBeforeStartAndResumeTheSameParticipationAfterStart() throws Exception {
        User player = new UserDAO(emf).createUser("returning@example.test", "Spiller", "test-password");
        try (HttpClient http = HttpClient.newHttpClient()) {
            String token = accountToken(player);
            var room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket initial = new QuizSocket(http, sessionId);
                 QuizSocket returning = new QuizSocket(http, sessionId);
                 QuizSocket late = new QuizSocket(http, sessionId);
                 QuizSocket reconnecting = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                String original = ticket(post(http, "/quizzes/rooms/join", joinSettings(room), 200, token));
                initial.authenticate(original);
                int contestantId = new ContestantQuizSessionDAO(emf).getByToken(original).getContestant().getId();
                host.await("PARTICIPANTS_UPDATED", data -> data.path("canStart").asBoolean());
                initial.closeGracefully();
                host.await("PARTICIPANTS_UPDATED", data -> !data.path("canStart").asBoolean());
                assertNull(new ContestantQuizSessionDAO(emf).getByToken(original));
                assertNull(emf.unwrap(SessionFactory.class).fromSession(em -> em.find(Contestant.class, contestantId)));
                String next = ticket(post(http, "/quizzes/rooms/join", joinSettings(room), 200, token));
                returning.authenticate(next);
                String unused = join(http, room.path("roomCode").asText(), "Sen gæst");
                host.send("START");
                host.await("COUNTDOWN");
                late.send("AUTH:" + unused);
                late.assertRoomAccessDenied();
                reconnecting.send("AUTH:" + next);
                assertEquals("COUNTDOWN", reconnecting.await("STATE").path("type").asText());
                assertEquals(4001, returning.closeCode.get(5, TimeUnit.SECONDS));
                assertEquals("ROOM_ALREADY_STARTED",
                        post(http, "/quizzes/rooms/join", joinSettings(room), 400, token).path("code").asText());
            }
        }
    }

    @Test
    void guestCannotEnterWithoutAHostAndOnlyTheUnopenedRoomExpires() throws Exception {
        var sessions = new QuizSessionDAO(emf);
        var participants = new ContestantQuizSessionDAO(emf);
        try (HttpClient http = HttpClient.newHttpClient()) {
            var unopened = createRoom(http);
            var active = createRoom(http);
            int unopenedId = unopened.path("sessionId").asInt();
            int activeId = active.path("sessionId").asInt();
            cleanupController.awaitHost(unopenedId);
            cleanupController.awaitHost(activeId);
            try (QuizSocket earlyGuest = roomCleanupSocket(http, unopenedId);
                 QuizSocket host = roomCleanupSocket(http, activeId)) {
                String guestToken = cleanupController.prepareRoomJoin(unopened.path("roomCode").asText(), "Gæst").participantToken();
                earlyGuest.send("AUTH:" + guestToken);
                earlyGuest.assertRoomAccessDenied();
                assertNull(participants.getByToken(guestToken));
                host.authenticate(ticket(active));
                ticketClock.set(TimeUnit.SECONDS.toNanos(29));
                cleanupController.closeExpiredRooms();
                assertFalse(sessions.getById(unopenedId).isFinished());
                ticketClock.set(TimeUnit.SECONDS.toNanos(30));
                try (QuizSocket lateHost = roomCleanupSocket(http, unopenedId)) {
                    lateHost.send("AUTH:" + ticket(unopened));
                    lateHost.assertRoomAccessDenied();
                }
                cleanupController.closeExpiredRooms();
                assertTrue(sessions.getById(unopenedId).isFinished());
                assertNull(sessions.getByRoomCode(unopened.path("roomCode").asText()));
                assertEquals(QuizPhase.LOBBY, sessions.getById(activeId).getPhase());
                host.send("CLOCK");
                host.await("CLOCK");
            }
        }
    }

    @Test
    void applicationRestartClosesActiveRoomsAndPreservesResultsAndHistory() throws Exception {
        var database = emf.unwrap(SessionFactory.class);
        var account = new UserDAO(emf).createUser("restart@example.test", "Spiller", "test-password");
        try (HttpClient http = HttpClient.newHttpClient()) {
            var lobby = createRoom(http);
            var playing = createRoom(http);
            var result = post(http, "/quizzes/rooms", settings(), 201, accountToken(account));
            int lobbyId = lobby.path("sessionId").asInt();
            int playingId = playing.path("sessionId").asInt();
            int resultId = result.path("sessionId").asInt();
            long questionId = database.fromTransaction(em -> {
                em.find(QuizSession.class, playingId).setPhase(QuizPhase.QUESTION);
                var completed = em.find(QuizSession.class, resultId);
                completed.setFinished(true);
                completed.setPhase(QuizPhase.FINISHED);
                completed.setReplayAvailable(true);
                em.createMutationQuery("UPDATE ContestantQuizSession p SET p.score = 12 WHERE p.quizSession.id = :id")
                        .setParameter("id", resultId).executeUpdate();
                var question = em.createQuery("FROM Question", Question.class).setMaxResults(1).getSingleResult();
                em.persist(new UserQuestionHistory(em.find(User.class, account.getId()), question, Instant.now(), 1L));
                return question.getId();
            });
            app.stop();
            app = new ApplicationConfig().createApp(emf, new TokenService("test-secret")).start(0);

            var sessions = new QuizSessionDAO(emf);
            for (int id : List.of(lobbyId, playingId)) {
                var saved = sessions.getById(id);
                assertTrue(saved.isFinished());
                assertEquals(QuizPhase.FINISHED, saved.getPhase());
                assertNull(saved.getRoomCode());
            }
            assertEquals(12, new ContestantQuizSessionDAO(emf).getByToken(ticket(result)).getScore());
            assertEquals(result.path("roomCode").asText(), sessions.getById(resultId).getRoomCode());
            assertFalse(Boolean.TRUE.equals(sessions.getById(resultId).getReplayAvailable()));
            assertEquals(Map.of(questionId, 1L), viewCounts(account));
            post(http, "/quizzes/rooms/join", joinSettings(lobby), 404);
        }
    }

    @Test
    void roomAbortedDuringADatabaseWriteFailureClosesWhenTheDatabaseRecovers() throws Exception {
        var sessions = new QuizSessionDAO(emf);
        var database = emf.unwrap(SessionFactory.class);
        try (HttpClient http = HttpClient.newHttpClient()) {
            var room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId);
                 QuizSocket reconnectingHost = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                guest.authenticate(join(http, room.path("roomCode").asText(), "Gæst"));
                int hostId = sessions.getById(sessionId).getHostContestantId();
                database.inTransaction(em -> em.createNativeMutationQuery(
                        "ALTER TABLE quizsession ADD CONSTRAINT test_room_closure CHECK (id <> %d OR (NOT finished AND hostcontestantid = %d))"
                                .formatted(sessionId, hostId)).executeUpdate());
                host.send("LEAVE");
                assertEquals(1011, guest.closeCode.get(3, TimeUnit.SECONDS));
                assertEquals(QuizPhase.LOBBY, sessions.getById(sessionId).getPhase());
                reconnectingHost.send("AUTH:" + ticket(room));
                reconnectingHost.assertRoomAccessDenied();

                database.inTransaction(em -> em.createNativeMutationQuery(
                        "ALTER TABLE quizsession DROP CONSTRAINT test_room_closure").executeUpdate());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!sessions.getById(sessionId).isFinished() && System.nanoTime() < deadline) Thread.sleep(100);
                assertTrue(sessions.getById(sessionId).isFinished());
                assertNull(sessions.getByRoomCode(room.path("roomCode").asText()));
            }
        }
    }

    @Test
    void rejectsAnExpiredJoinTicketEvenBeforeScheduledCleanup() throws Exception {
        User player = new UserDAO(emf).createUser("expired@example.test", "Spiller", "test-password");
        try (HttpClient http = HttpClient.newHttpClient()) {
            var room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            String roomCode = room.path("roomCode").asText();
            cleanupController.awaitHost(sessionId);
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket expired = roomCleanupSocket(http, sessionId);
                 QuizSocket fresh = roomCleanupSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                String oldToken = cleanupController.prepareRoomJoin(roomCode, "Spiller", player.getId()).participantToken();
                ticketClock.set(TimeUnit.SECONDS.toNanos(30));
                expired.send("AUTH:" + oldToken);
                expired.assertRoomAccessDenied();
                assertNull(new ContestantQuizSessionDAO(emf).getByToken(oldToken));
                fresh.authenticate(cleanupController.prepareRoomJoin(roomCode, "Spiller", player.getId()).participantToken());
            }
            cleanupApp.stop();
            cleanupApp = null;
            var timer = QuizWebSocketController.class.getDeclaredField("timer");
            timer.setAccessible(true);
            assertTrue(((java.util.concurrent.ScheduledExecutorService) timer.get(cleanupController)).isTerminated());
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
                assertEquals(30_000, question.get("deadline").asLong() - question.get("answerStart").asLong());
                assertEquals(question.path("presentation").path("duration").asLong(),
                        question.path("answerStart").asLong() - question.path("serverTime").asLong());
                assertTrue(question.has("presentation"));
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
                JsonNode acknowledgement = host.await("ANSWER_RECEIVED");
                assertEquals(correctAnswerId, acknowledgement.path("answerId").asLong());
                assertFalse(acknowledgement.has("correct"));
                guest.assertNoRoomEvents();
                guest.send("ANSWER:" + wrongAnswerId);
                JsonNode feedback = host.await("FEEDBACK");
                JsonNode guestFeedback = guest.await("FEEDBACK");
                assertTrue(feedback.path("correct").booleanValue());
                assertTrue(guestFeedback.path("correct").isBoolean());
                assertFalse(guestFeedback.path("correct").booleanValue());
                assertEquals(correctAnswerId, feedback.path("correctAnswerId").asLong());
                assertEquals(correctAnswerId, guestFeedback.path("correctAnswerId").asLong());
                assertEquals(wrongAnswerId, feedback.path("opponentAnswers").get(0).path("answerId").asLong());
                assertEquals(correctAnswerId, guestFeedback.path("opponentAnswers").get(0).path("answerId").asLong());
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
                assertEquals("Der skal være mindst 2 spillere for at starte.", host.nextMessage("ERROR").path("message").asText());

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
    void simultaneousAdmissionsCannotExceedSixteenPlayers() throws Exception {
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
                for (int i = 1; i <= 14; i++) {
                    QuizSocket guest = new QuizSocket(http, sessionId);
                    existingGuests.add(guest);
                    guest.authenticate(join(http, roomCode, "Gæst " + i));
                }

                String firstToken = join(http, roomCode, "Første ansøger");
                String secondToken = join(http, roomCode, "Anden ansøger");
                sendTogether(new SocketCommand(first, "AUTH:" + firstToken),
                        new SocketCommand(second, "AUTH:" + secondToken));

                assertExactlyOneAdmitted(first, second);
                assertEquals(16, get(http, "/quizzes/rooms/" + sessionId + "/participants", hostToken).size());
                assertEquals(16, new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).size());
                assertEquals("ROOM_FULL", post(http, "/quizzes/rooms/join",
                        Map.of("roomCode", roomCode, "username", "Ny spiller"), 400).path("code").asText());
                try (QuizSocket replacement = new QuizSocket(http, sessionId)) {
                    replacement.send("AUTH:" + hostToken);
                    assertEquals(16, replacement.await("STATE").path("data").path("participants").size());
                    assertEquals(4001, host.closeCode.get(5, TimeUnit.SECONDS));
                    assertEquals(16, new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).size());
                }
            } finally {
                existingGuests.forEach(QuizSocket::close);
            }
        }
    }

    private JsonNode createTeamRoom(HttpClient http, int teamCount, int questions) throws Exception {
        return post(http, "/quizzes/rooms", Map.of("username", "Vært", "teamCount", teamCount,
                "numberOfQuestions", questions, "difficulties", List.of("EASY")), 201);
    }

    private static Map<String, Object> team(int number, String name, int... participantIds) {
        return Map.of("number", number, "name", name, "participantIds", participantIds);
    }

    private static int participantId(JsonNode lobby, String name) {
        return lobby.required("participantIds").required(name).asInt();
    }

    @Test
    void eightTeamsCanStartWithSixteenPlayersIncludingTheHost() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createTeamRoom(http, 8, 5);
            int sessionId = room.path("sessionId").asInt();
            String code = room.path("roomCode").asText();
            var guests = new ArrayList<QuizSocket>();
            try (QuizSocket host = new QuizSocket(http, sessionId)) {
                JsonNode lobby = host.authenticate(ticket(room));
                assertEquals(8, lobby.path("teamCount").asInt());
                assertEquals("Hold 8", lobby.path("teamNames").path(7).asText());
                for (int i = 1; i < 16; i++) {
                    var guest = new QuizSocket(http, sessionId);
                    guests.add(guest);
                    lobby = guest.authenticate(join(http, code, "Gæst " + i));
                    assertEquals(i + 1 >= 8, lobby.path("canStart").asBoolean());
                }
                assertEquals(16, lobby.path("participantIds").size());
                assertEquals("ROOM_FULL", post(http, "/quizzes/rooms/join", Map.of(
                        "roomCode", code, "username", "Gæst 16"), 400).path("code").asText());

                var teams = new ArrayList<Map<String, Object>>();
                for (int i = 1; i <= 8; i++) {
                    teams.add(team(i, "Hold " + i,
                            participantId(lobby, i == 1 ? "Vært" : "Gæst " + (2 * i - 2)),
                            participantId(lobby, "Gæst " + (2 * i - 1))));
                }
                host.send("START:" + json.writeValueAsString(Map.of("teams", teams)));
                host.awaitCountdown(5);
                guests.getLast().awaitCountdown(5);
                var players = new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId);
                assertEquals(16, players.size());
                assertEquals(8, players.stream().map(ContestantQuizSession::getTeamNumber).distinct().count());
            } finally {
                guests.forEach(QuizSocket::close);
            }
        }
    }

    @Test
    void teamLobbyWaitsForReservedPlayersAndAllowsTheNewHostToAssignTeamsAfterExpiry() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createTeamRoom(http, 2, 5);
            int sessionId = room.path("sessionId").asInt();
            String code = room.path("roomCode").asText();
            cleanupController.awaitHost(sessionId);
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket first = roomCleanupSocket(http, sessionId);
                 QuizSocket second = roomCleanupSocket(http, sessionId);
                 QuizSocket last = roomCleanupSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                first.authenticate(cleanupController.prepareRoomJoin(code, "Anna").participantToken());
                second.authenticate(cleanupController.prepareRoomJoin(code, "Bo").participantToken());
                last.authenticate(cleanupController.prepareRoomJoin(code, "Carl").participantToken());
                host.close();
                first.await("PRESENCE", data -> data.has("hostDeadline"));
                ticketClock.set(TimeUnit.SECONDS.toNanos(60));
                cleanupController.expireDisconnectedPlayers();
                JsonNode promoted = first.await("STATE");
                assertTrue(promoted.path("room").path("isHost").asBoolean());
                var lobby = promoted.path("data");
                assertEquals(2, lobby.path("teamCount").asInt());
                assertEquals(3, lobby.path("participantIds").size());
                String start = "START:" + json.writeValueAsString(Map.of("teams", List.of(
                        team(1, "Vest", participantId(lobby, "Anna")), team(2, "Øst", participantId(lobby, "Bo")))));
                last.close();
                first.await("PRESENCE", data -> data.path("disconnectedNames").size() == 1);
                first.send("SYNC");
                assertFalse(first.await("STATE").path("data").required("canStart").asBoolean());
                first.send(start);
                first.await("ERROR");
                ticketClock.set(TimeUnit.SECONDS.toNanos(120));
                cleanupController.expireDisconnectedPlayers();
                first.await("PARTICIPANTS_UPDATED", data -> data.path("canStart").asBoolean());
                first.send(start);
                first.awaitCountdown(5);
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
                    var started = new QuizSessionDAO(emf).getById(sessionId);
                    assertEquals(QuizPhase.QUESTION, started.getPhase());
                    assertEquals(5, started.getQuestions().size());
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
                    assertTrue(guest.await("STATE").path("room").path("isHost").asBoolean());
                }
            }
        }
    }

    @Test
    void hostCanStartWhileTheirAccountIsBeingDeleted() throws Exception {
        var hostUser = new UserDAO(emf).createUser("starting-host@example.test", "Vært", "test-password");
        String access = accountToken(hostUser);
        try (HttpClient http = HttpClient.newHttpClient()) {
            var room = post(http, "/quizzes/rooms", settings(), 201, access);
            int sessionId = room.path("sessionId").asInt();
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                guest.authenticate(guestToken);
                var deletion = http.sendAsync(deleteAccountRequest(access), HttpResponse.BodyHandlers.discarding());
                host.send("START");
                assertEquals(204, deletion.get(10, TimeUnit.SECONDS).statusCode());
                host.awaitCountdown(1);
                var question = host.await("QUESTION").path("question");
                guest.await("QUESTION");
                assertNull(participantUserId(ticket(room)));
                assertEquals(List.of("Anonym 1", "Gæst"), json.convertValue(get(http,
                        "/quizzes/rooms/" + sessionId + "/participants", ticket(room)), List.class));
                host.send("ANSWER:" + answerId(question, "Rigtigt"));
                host.await("ANSWER_RECEIVED");
            }
        }
    }

    @Test
    void startUsesHistoryFromBothConnectedAccountsAndExcludesThePlayerWhoLeft() throws Exception {
        var users = new UserDAO(emf);
        var hostUser = users.createUser("history-host@example.test", "Vært", "test-password");
        var playerUser = users.createGoogleUser("history-player@example.test", "Registreret", "stage4-player");
        var leavingUser = users.createUser("history-leaving@example.test", "Forlader", "test-password");
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", settings(), 201, accountToken(hostUser));
            int sessionId = room.path("sessionId").asInt();
            assertTrue(new QuizSessionDAO(emf).getById(sessionId).getQuestions().isEmpty());
            String playerToken = ticket(post(http, "/quizzes/rooms/join", joinSettings(room), 200, accountToken(playerUser)));
            String leavingToken = ticket(post(http, "/quizzes/rooms/join", joinSettings(room), 200, accountToken(leavingUser)));
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");

            var unseen = emf.unwrap(SessionFactory.class).fromTransaction(em -> {
                var questions = em.createQuery("FROM Question ORDER BY id", Question.class).getResultList();
                Instant seenAt = Instant.now();
                for (int i = 0; i < questions.size(); i++) {
                    User account = i < 3 ? hostUser : (i < 5 ? playerUser : leavingUser);
                    em.persist(new UserQuestionHistory(em.getReference(User.class, account.getId()), questions.get(i),
                            seenAt, i < 5 ? 1 : 10));
                }
                return Set.copyOf(questions.subList(5, 10).stream().map(Question::getId).toList());
            });

            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket player = new QuizSocket(http, sessionId);
                 QuizSocket leaving = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                player.authenticate(playerToken);
                host.nextMessage("PARTICIPANTS_UPDATED");
                leaving.authenticate(leavingToken);
                host.nextMessage("PARTICIPANTS_UPDATED");
                guest.authenticate(guestToken);
                host.nextMessage("PARTICIPANTS_UPDATED");
                leaving.closeGracefully();
                assertEquals(roster(List.of("Vært", "Registreret", "Gæst"), true),
                        host.nextMessage("PARTICIPANTS_UPDATED"));

                host.send("START");
                host.awaitCountdown(5);
                var selected = new QuizSessionDAO(emf).getById(sessionId).getQuestions();
                assertEquals(unseen, Set.copyOf(selected.stream().map(Question::getId).toList()));
                assertEquals(5, selected.size());
            }
        }
    }

    @Test
    void failedStartKeepsLobbyOpenAndAllowsRetryAfterShortageAndDatabaseRollback() throws Exception {
        var database = emf.unwrap(SessionFactory.class);
        var rooms = new QuizSessionDAO(emf);
        var participation = new ContestantQuizSessionDAO(emf);
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId); QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                guest.authenticate(guestToken);
                host.nextMessage("PARTICIPANTS_UPDATED");
                database.inTransaction(em -> {
                    var absent = new Contestant("Inaktiv");
                    em.persist(absent);
                    em.persist(new ContestantQuizSession(absent, em.getReference(QuizSession.class, sessionId)));
                    em.createMutationQuery("UPDATE Question q SET q.difficulty = :difficulty WHERE q.id > 4")
                            .setParameter("difficulty", Difficulty.MEDIUM).executeUpdate();
                });

                host.send("START");
                assertEquals("Der er ikke længere nok spørgsmål til de valgte filtre.",
                        host.nextMessage("ERROR").path("message").asText());
                host.assertNoRoomEvents();
                guest.assertNoRoomEvents();
                assertEquals(QuizPhase.LOBBY, rooms.getById(sessionId).getPhase());
                assertTrue(rooms.getById(sessionId).getQuestions().isEmpty());
                assertEquals(3, participation.getAllBySessionId(sessionId).size());

                database.inTransaction(em -> {
                    em.createMutationQuery("UPDATE Question q SET q.difficulty = :difficulty")
                            .setParameter("difficulty", Difficulty.EASY).executeUpdate();
                    em.createNativeMutationQuery("""
                            ALTER TABLE quizsession_question
                            ADD CONSTRAINT test_reject_fifth_question CHECK (questions_order < 4)
                            """).executeUpdate();
                });
                host.send("START");
                assertEquals("Quizzen kunne ikke startes. Prøv igen.", host.nextMessage("ERROR").path("message").asText());
                host.assertNoRoomEvents();
                guest.assertNoRoomEvents();
                assertEquals(QuizPhase.LOBBY, rooms.getById(sessionId).getPhase());
                assertTrue(rooms.getById(sessionId).getQuestions().isEmpty());
                assertEquals(3, participation.getAllBySessionId(sessionId).size());

                database.inTransaction(em -> em.createNativeMutationQuery("""
                        ALTER TABLE quizsession_question DROP CONSTRAINT test_reject_fifth_question
                        """).executeUpdate());
                host.send("START");
                assertEquals(5, host.nextMessage("COUNTDOWN").path("seconds").asInt());
                assertEquals(5, guest.nextMessage("COUNTDOWN").path("seconds").asInt());
                assertEquals(QuizPhase.QUESTION, rooms.getById(sessionId).getPhase());
                assertEquals(5, rooms.getById(sessionId).getQuestions().size());
                assertEquals(2, participation.getAllBySessionId(sessionId).size());
            }
        }
    }

    @Test
    void failingTheSecondScoreRollsBackBothScoresAndClosesTheRoom() throws Exception {
        assertRoundWriteFailure(false);
    }

    @Test
    void failingTheSecondResetRollsBackTheRoundAndClosesTheRoom() throws Exception {
        assertRoundWriteFailure(true);
    }

    private void assertRoundWriteFailure(boolean nextRound) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");
            var players = new ContestantQuizSessionDAO(emf);
            var sessions = new QuizSessionDAO(emf);
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                guest.authenticate(guestToken);
                host.send("START");
                long answer = answerId(host.await("QUESTION").path("question"), "Rigtigt");
                guest.await("QUESTION");
                int guestId = players.getByToken(guestToken).getId();
                if (!nextRound) rejectParticipantWrite(guestId, "score = 0");
                sendTogether(new SocketCommand(host, "ANSWER:" + answer),
                        new SocketCommand(guest, "ANSWER:" + answer));
                host.await("ANSWER_RECEIVED");
                guest.await("ANSWER_RECEIVED");
                if (nextRound) {
                    host.await("FEEDBACK");
                    guest.await("FEEDBACK");
                    rejectParticipantWrite(guestId, "answeredcurrentquestion");
                    host.send("NEXT");
                }

                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!sessions.getById(sessionId).isFinished() && System.nanoTime() < deadline) Thread.sleep(25);
                for (var player : players.getAllBySessionId(sessionId)) {
                    assertScoreForCorrectAnswers(nextRound ? 1 : 0, player.getScore());
                    assertTrue(player.isAnsweredCurrentQuestion());
                    assertNotNull(player.getSelectedAnswerId());
                    assertNotNull(player.getAnswerElapsedMillis());
                }
                var saved = sessions.getById(sessionId);
                assertEquals(0, saved.getCurrentQuestionIndex());
                assertEquals(QuizPhase.FINISHED, saved.getPhase());
                assertTrue(saved.isFinished());
                for (QuizSocket socket : List.of(host, guest)) {
                    assertEquals(1011, socket.closeCode.get(3, TimeUnit.SECONDS));
                    socket.assertNoRoomEvents();
                }
            }
        }
    }

    private void rejectParticipantWrite(int participantId, String allowedCondition) {
        emf.unwrap(SessionFactory.class).inTransaction(em -> em.createNativeMutationQuery(
                "ALTER TABLE contestantquizsession ADD CONSTRAINT test_round_write CHECK (id <> %d OR %s)"
                        .formatted(participantId, allowedCondition)).executeUpdate());
    }

    @Test
    void simultaneousRoomsBothCompleteCountdownAndExpireTheirQuestions() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            var first = createRoom(http);
            var second = createRoom(http);
            int firstId = first.path("sessionId").asInt();
            int secondId = second.path("sessionId").asInt();
            try (QuizSocket firstHost = new QuizSocket(http, firstId);
                 QuizSocket firstGuest = new QuizSocket(http, firstId);
                 QuizSocket secondHost = new QuizSocket(http, secondId);
                 QuizSocket secondGuest = new QuizSocket(http, secondId)) {
                firstHost.authenticate(ticket(first));
                secondHost.authenticate(ticket(second));
                firstGuest.authenticate(join(http, first.path("roomCode").asText(), "Gæst"));
                secondGuest.authenticate(join(http, second.path("roomCode").asText(), "Gæst"));
                sendTogether(new SocketCommand(firstHost, "START"), new SocketCommand(secondHost, "START"));

                firstHost.awaitCountdown(5);
                secondHost.awaitCountdown(5);
                long firstDeadline = firstHost.await("QUESTION").path("deadline").asLong();
                long secondDeadline = secondHost.await("QUESTION").path("deadline").asLong();
                Thread.sleep(Math.max(0, Math.min(firstDeadline, secondDeadline) - System.currentTimeMillis() - 1_000));
                for (QuizSocket player : List.of(firstHost, secondHost, firstGuest, secondGuest)) {
                    assertFalse(player.await("FEEDBACK").path("correct").asBoolean());
                }
                assertTrue(System.currentTimeMillis() - Math.max(firstDeadline, secondDeadline) < 5_000,
                        "Both rooms must receive timeout feedback promptly");
                var sessions = new QuizSessionDAO(emf);
                assertEquals(QuizPhase.RESULT, sessions.getById(firstId).getPhase());
                assertEquals(QuizPhase.RESULT, sessions.getById(secondId).getPhase());
            }
        }
    }

    @Test
    void answerRejectionsSendStableCodesAndKeepLegacyMessages() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            var session = new QuizSession(5, Difficulty.EASY, null);
            session.getDifficultyFilters().add(Difficulty.EASY);
            var room = new QuizSessionDAO(emf).createMultiplayerRoom(session, new Contestant("Vært"), null);
            int sessionId = session.getId();
            cleanupController.awaitHost(sessionId);
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket guest = roomCleanupSocket(http, sessionId)) {
                host.authenticate(room.getParticipantToken());
                guest.authenticate(cleanupController.prepareRoomJoin(session.getRoomCode(), "Gæst")
                        .participantToken());
                host.send("ANSWER:1");
                assertAnswerError(host, "QUESTION_NOT_ACTIVE", "Question is not active");
                host.send("START");
                JsonNode question = host.await("QUESTION");
                guest.await("QUESTION");
                String answer = "ANSWER:" + answerId(question.path("question"), "Rigtigt");
                host.send(answer + ":0");
                assertAnswerError(host, "INVALID_ANSWER_ID", "Invalid answer ID");
                host.send("ANSWER:0");
                assertAnswerError(host, "INVALID_ANSWER_ID", "Invalid answer ID");
                host.send(answer);
                host.await("ANSWER_RECEIVED");
                host.send(answer);
                assertAnswerError(host, "ALREADY_ANSWERED", "Already answered");

                // Hold the timeout task so a late answer reaches the deadline check before the round closes.
                var timer = QuizWebSocketController.class.getDeclaredField("timer");
                timer.setAccessible(true);
                var held = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                ((ScheduledExecutorService) timer.get(cleanupController)).submit(() -> {
                    held.countDown();
                    return release.await(40, TimeUnit.SECONDS);
                });
                try {
                    assertTrue(held.await(2, TimeUnit.SECONDS));
                    Thread.sleep(Math.max(0, question.path("deadline").asLong() - System.currentTimeMillis() + 100));
                    guest.send(answer);
                    assertAnswerError(guest, "QUESTION_DEADLINE_PASSED", "Question deadline has passed");
                    guest.send("UNKNOWN");
                    assertEquals(json.valueToTree(Map.of("message", "Unknown command")), guest.await("ERROR"));
                } finally {
                    release.countDown();
                }
                assertFalse(guest.await("FEEDBACK").path("correct").asBoolean());
                assertTrue(host.await("FEEDBACK").path("correct").asBoolean());
            }
        }
    }

    private void assertAnswerError(QuizSocket player, String code, String message) throws InterruptedException {
        assertEquals(json.valueToTree(Map.of("code", code, "message", message)), player.await("ERROR"));
    }

    @Test
    void answersAtTheDeadlineFinalizeTheRoundOnlyOnce() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                guest.authenticate(guestToken);
                host.send("START");
                JsonNode first = host.await("QUESTION");
                guest.await("QUESTION");
                String correctAnswer = "ANSWER:" + answerId(first.path("question"), "Rigtigt");
                host.send(correctAnswer);
                assertEquals(answerId(first.path("question"), "Rigtigt"),
                        host.await("ANSWER_RECEIVED").path("answerId").asLong());
                Thread.sleep(Math.max(0, first.path("deadline").asLong() - System.currentTimeMillis() - 2));
                guest.send(correctAnswer);
                assertTrue(host.await("FEEDBACK").path("correct").asBoolean());
                boolean guestScored = guest.await("FEEDBACK").path("correct").asBoolean();
                var sessions = new QuizSessionDAO(emf);
                var players = new ContestantQuizSessionDAO(emf);
                assertEquals(QuizPhase.RESULT, sessions.getById(sessionId).getPhase());
                assertScoreForCorrectAnswers(1, players.getByToken(ticket(room)).getScore());
                assertScoreForCorrectAnswers(guestScored ? 1 : 0, players.getByToken(guestToken).getScore());

                host.send("NEXT");
                host.send("NEXT");
                assertEquals(2, host.nextMessage("QUESTION").path("progress").path("current").asInt());
                host.nextMessage("ERROR");
                assertEquals(2, guest.await("QUESTION").path("progress").path("current").asInt());
                assertEquals(1, sessions.getById(sessionId).getCurrentQuestionIndex());
                host.assertNoRoomEvents();
                guest.assertNoRoomEvents();
            }
        }
    }

    @Test
    void participantCanLeaveWithoutBlockingTheRoundAndHostLeavingPromotesRemainingPlayer() throws Exception {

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
                assertEquals("Kun værten kan starte quizzen.", leaving.await("ERROR").path("message").asText());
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
                assertEquals(30_000, nextQuestion.get("deadline").asLong() - nextQuestion.get("answerStart").asLong());
                assertTrue(nextQuestion.get("deadline").asLong() >= firstQuestion.get("deadline").asLong());

                host.closeGracefully();
                var state = staying.await("STATE");
                assertTrue(state.path("room").path("isHost").asBoolean());
                assertTrue(state.path("presence").path("soloChoice").asBoolean());
                assertFalse(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny spiller"), 400);
            }
        }
    }

    @Test
    void guestLeavingDuringCountdownKeepsTheQuizAndOffersSoloPlay() throws Exception {
        var hostUser = new UserDAO(emf).createUser("countdown@example.test", "Vært", "test-password");
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", settings(), 201, accountToken(hostUser));
            int sessionId = room.get("sessionId").asInt();
            String roomCode = room.get("roomCode").asText();
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(room.get("participantToken").asText());
                guest.authenticate(join(http, roomCode, "Gæst"));
                host.await("PARTICIPANTS_UPDATED");
                host.send("START");
                host.awaitCountdown(5);
                host.send("PRESENTED:1");
                assertEquals("Ugyldig runde.", host.nextMessage("ERROR").path("message").asText());

                guest.closeGracefully();
                assertTrue(host.await("PRESENCE").path("soloChoice").asBoolean());
                assertFalse(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                host.send("SOLO_CONTINUE");
                host.await("QUESTION");
                assertTrue(viewCounts(hostUser).isEmpty());
                post(http, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", "Ny spiller"), 400);
            }
        }
    }

    @Test
    void explicitAndImplicitPresentationsCountForPlayersThroughFeedbackAndLeaving() throws Exception {
        var users = new UserDAO(emf);
        var hostUser = users.createUser("presentation-host@example.test", "Vært", "test-password");
        var playerUser = users.createGoogleUser("presentation-player@example.test", "Forlader", "presentation-player");
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", settings(), 201, accountToken(hostUser));
            int sessionId = room.path("sessionId").asInt();
            String playerToken = ticket(post(http, "/quizzes/rooms/join", joinSettings(room), 200, accountToken(playerUser)));
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket player = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                player.authenticate(playerToken);
                guest.authenticate(guestToken);
                host.send("START");
                JsonNode first = host.await("QUESTION").path("question");
                player.await("QUESTION");
                guest.await("QUESTION");
                long firstId = first.path("id").asLong();
                assertTrue(viewCounts(hostUser).isEmpty());
                assertTrue(viewCounts(playerUser).isEmpty());
                player.send("PRESENTED:2");
                assertEquals("Ugyldig runde.", player.nextMessage("ERROR").path("message").asText());
                player.send("PRESENTED:1");
                player.send("PRESENTED:1");
                guest.send("PRESENTED:1");
                awaitViewCount(playerUser, firstId);

                host.send("ANSWER:" + answerId(first, "Rigtigt"));
                host.await("ANSWER_RECEIVED");
                guest.send("ANSWER:" + answerId(first, "Forkert"));
                guest.await("ANSWER_RECEIVED");
                awaitViewCount(hostUser, firstId);
                player.closeGracefully();
                host.await("FEEDBACK");
                guest.await("FEEDBACK");
                host.send("PRESENTED:1");
                host.send("NEXT");
                long secondId = host.await("QUESTION").path("question").path("id").asLong();
                host.send("PRESENTED:2");
                awaitViewCount(hostUser, secondId);

                assertEquals(Map.of(firstId, 1L), viewCounts(playerUser));
                assertEquals(Map.of(firstId, 1L, secondId, 1L), viewCounts(hostUser));
                var participants = new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId);
                assertEquals(2, participants.size());
                long receipts = emf.unwrap(SessionFactory.class).fromSession(em -> em.createNativeQuery("""
                        SELECT count(*) FROM quiz_question_receipt WHERE quiz_session_id = :sessionId
                        """, Long.class).setParameter("sessionId", sessionId).getSingleResult());
                assertEquals(2, receipts);
            }
        }
    }

    @Test
    void deletingAnActivePlayerDropsQueuedReceiptsAndRejectsAnUnusedTicket() throws Exception {
        var users = new UserDAO(emf);
        var hostUser = users.createUser("active-host@example.test", "Vært", "test-password");
        var playerUser = users.createGoogleUser("active-player@example.test", "Registreret", "active-player");
        String playerAccess = accountToken(playerUser);
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", settings(), 201, accountToken(hostUser));
            int sessionId = room.path("sessionId").asInt();
            String playerToken = ticket(post(http, "/quizzes/rooms/join", joinSettings(room), 200, playerAccess));
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket player = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                player.authenticate(playerToken);
                host.send("START");
                var first = host.await("QUESTION").path("question");
                player.await("QUESTION");
                long firstId = first.path("id").asLong();
                player.send("PRESENTED:1");
                awaitViewCount(playerUser, firstId);
                host.send("PRESENTED:1");
                awaitViewCount(hostUser, firstId);
                String firstAnswer = "ANSWER:" + answerId(first, "Rigtigt");
                host.send(firstAnswer);
                player.send(firstAnswer);
                host.await("FEEDBACK");
                player.await("FEEDBACK");
                host.send("NEXT");
                var second = host.await("QUESTION").path("question");
                player.await("QUESTION");
                long secondId = second.path("id").asLong();
                JsonNode waitingRoom = createRoom(http);
                String unused = ticket(post(http, "/quizzes/rooms/join", joinSettings(waitingRoom), 200, playerAccess));
                var database = emf.unwrap(SessionFactory.class);
                database.inTransaction(em -> em.persist(new UserQuestionHistory(em.find(User.class, hostUser.getId()),
                        em.getReference(Question.class, secondId), Instant.now(), 1)));

                try (var em = emf.createEntityManager()) {
                    em.getTransaction().begin();
                    // Stall the writer on the host's history row while the other player's job queues behind it.
                    em.createNativeQuery("""
                            SELECT view_count FROM user_question_history
                            WHERE user_id = :user AND question_id = :question FOR UPDATE
                            """, Long.class).setParameter("user", hostUser.getId())
                            .setParameter("question", secondId).getSingleResult();
                    host.send("PRESENTED:2");
                    awaitBlockedHistoryInsert();
                    player.send("PRESENTED:2");
                    player.send("CLOCK");
                    player.await("CLOCK");
                    assertEquals(204, http.send(deleteAccountRequest(playerAccess), HttpResponse.BodyHandlers.discarding()).statusCode());
                    try (QuizSocket waiting = new QuizSocket(http, waitingRoom.path("sessionId").asInt())) {
                        waiting.send("AUTH:" + unused);
                        waiting.assertRoomAccessDenied();
                    }
                    assertNull(new ContestantQuizSessionDAO(emf).getByToken(unused));
                    em.getTransaction().commit();
                }

                String secondAnswer = "ANSWER:" + answerId(second, "Rigtigt");
                player.send(secondAnswer);
                host.send(secondAnswer);
                assertTrue(player.await("FEEDBACK").path("correct").asBoolean());
                host.await("FEEDBACK");
                host.send("NEXT");
                var third = host.await("QUESTION").path("question");
                player.await("QUESTION");
                player.send("PRESENTED:3");
                player.send("CLOCK");
                player.await("CLOCK");
                host.send("PRESENTED:3");
                awaitViewCount(hostUser, third.path("id").asLong());
                assertEquals(2L, viewCounts(hostUser).get(secondId));
                assertTrue(viewCounts(playerUser).isEmpty());
                long remainingReceipts = database.fromSession(em -> em.createNativeQuery("""
                        SELECT count(*) FROM quiz_question_receipt WHERE user_id = :user
                        """, Long.class).setParameter("user", playerUser.getId()).getSingleResult());
                assertEquals(0L, remainingReceipts);
                var playerParticipation = new ContestantQuizSessionDAO(emf).getByToken(playerToken);
                assertNull(playerParticipation.getUser());
                assertEquals("Anonym 1", playerParticipation.getContestant().getUsername());
                assertScoreForCorrectAnswers(2, playerParticipation.getScore());
            }
        }
    }

    @Test
    void blockedAndFailedHistoryDoesNotBlockAnswersOrTheNextQuestion() throws Exception {
        var hostUser = new UserDAO(emf).createGoogleUser("failed-history@example.test", "Vært", "failed-history");
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", settings(), 201, accountToken(hostUser));
            int sessionId = room.path("sessionId").asInt();
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                guest.authenticate(join(http, room.path("roomCode").asText(), "Gæst"));
                host.send("START");
                JsonNode first = host.await("QUESTION").path("question");
                guest.await("QUESTION");
                long firstId = first.path("id").asLong();
                long secondId;
                try (var em = emf.createEntityManager()) {
                    em.getTransaction().begin();
                    em.createNativeQuery("LOCK TABLE user_question_history IN ACCESS EXCLUSIVE MODE").executeUpdate();
                    em.createNativeQuery("""
                            ALTER TABLE user_question_history ADD CONSTRAINT test_fail_first_history
                            CHECK (question_id <> %d)
                            """.formatted(firstId)).executeUpdate();
                    host.send("PRESENTED:1");
                    awaitBlockedHistoryInsert();

                    host.send("ANSWER:" + answerId(first, "Rigtigt"));
                    host.await("ANSWER_RECEIVED");
                    guest.send("ANSWER:" + answerId(first, "Rigtigt"));
                    guest.await("ANSWER_RECEIVED");
                    assertTrue(host.await("FEEDBACK").path("correct").asBoolean());
                    host.send("NEXT");
                    secondId = host.await("QUESTION").path("question").path("id").asLong();
                    em.getTransaction().commit();
                }
                host.send("PRESENTED:2");
                awaitViewCount(hostUser, secondId);
                assertEquals(Map.of(secondId, 1L), viewCounts(hostUser));
                var hostParticipation = new ContestantQuizSessionDAO(emf).getByToken(ticket(room));
                assertScoreForCorrectAnswers(1, hostParticipation.getScore());

                emf.unwrap(SessionFactory.class).inTransaction(em -> em.createNativeMutationQuery("""
                        ALTER TABLE user_question_history DROP CONSTRAINT test_fail_first_history
                        """).executeUpdate());
                host.send("PRESENTED:1");
                awaitViewCount(hostUser, firstId);
                assertEquals(Map.of(firstId, 1L, secondId, 1L), viewCounts(hostUser));
            }
        }
    }

    @Test
    void recordsPendingPresentationsAfterPlayersLeaveNormally() throws Exception {
        var users = new UserDAO(emf);
        var hostUser = users.createGoogleUser("history-stays@example.test", "Vært", "history-stays");
        var writingUser = users.createGoogleUser("history-writing@example.test", "I gang", "history-writing");
        var queuedUser = users.createGoogleUser("history-queued@example.test", "I kø", "history-queued");
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", settings(), 201, accountToken(hostUser));
            int sessionId = room.path("sessionId").asInt();
            String writingToken = ticket(post(http, "/quizzes/rooms/join", joinSettings(room), 200, accountToken(writingUser)));
            String queuedToken = ticket(post(http, "/quizzes/rooms/join", joinSettings(room), 200, accountToken(queuedUser)));
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket writing = new QuizSocket(http, sessionId);
                 QuizSocket queued = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                writing.authenticate(writingToken);
                queued.authenticate(queuedToken);
                guest.authenticate(guestToken);
                host.send("START");
                JsonNode first = host.await("QUESTION").path("question");
                writing.await("QUESTION");
                queued.await("QUESTION");
                guest.await("QUESTION");
                long firstId = first.path("id").asLong();
                long correct = answerId(first, "Rigtigt");

                try (var em = emf.createEntityManager()) {
                    em.getTransaction().begin();
                    // Delay the write without rejecting it or dropping any WebSocket frames.
                    em.createNativeQuery("LOCK TABLE user_question_history IN SHARE MODE").executeUpdate();
                    writing.send("PRESENTED:1");
                    awaitBlockedHistoryInsert();

                    queued.send("PRESENTED:1");
                    queued.send("ANSWER:" + correct);
                    queued.await("ANSWER_RECEIVED");
                    writing.closeGracefully();
                    queued.closeGracefully();
                    host.await("PARTICIPANTS_UPDATED", lobby -> lobby.path("participants").size() == 2);
                    var participants = new ContestantQuizSessionDAO(emf);
                    assertNull(participants.getByToken(writingToken));
                    assertNull(participants.getByToken(queuedToken));

                    host.send("ANSWER:" + correct);
                    host.await("ANSWER_RECEIVED");
                    guest.send("ANSWER:" + correct);
                    guest.await("ANSWER_RECEIVED");
                    assertTrue(host.await("FEEDBACK").path("correct").asBoolean());
                    assertScoreForCorrectAnswers(1, participants.getByToken(ticket(room)).getScore());
                    em.getTransaction().commit();
                }

                // The host's successful write confirms that all earlier jobs have run.
                awaitViewCount(hostUser, firstId);
                assertEquals(Map.of(firstId, 1L), viewCounts(hostUser));
                assertEquals(Map.of(firstId, 1L), viewCounts(writingUser));
                assertEquals(Map.of(firstId, 1L), viewCounts(queuedUser));
            }
        }
    }

    private long answerId(JsonNode question, String text) {
        for (JsonNode answer : question.path("answers")) {
            if (answer.path("text").asText().equals(text)) return answer.path("id").asLong();
        }
        return fail("Missing answer choice: " + text);
    }

    private Map<Long, Long> viewCounts(User user) {
        return emf.unwrap(SessionFactory.class).fromSession(em -> {
            var history = em.createQuery("FROM UserQuestionHistory h WHERE h.id.userId = :id", UserQuestionHistory.class)
                    .setParameter("id", user.getId()).getResultList();
            var counts = new HashMap<Long, Long>();
            for (var entry : history) counts.put(entry.getQuestion().getId(), entry.getViewCount());
            return counts;
        });
    }

    private void awaitViewCount(User user, long questionId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            if (viewCounts(user).containsKey(questionId)) return;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("No view for question " + questionId);
    }

    private void awaitBlockedHistoryInsert() throws InterruptedException {
        var database = emf.unwrap(SessionFactory.class);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            long waiting = database.fromSession(em -> em.createNativeQuery("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock'
                      AND query ILIKE '%INSERT INTO user_question_history%'
                    """, Long.class).getSingleResult());
            if (waiting > 0) return;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("The history insert did not wait for the test lock");
    }

    @Test
    void disconnectedGuestsKeepTheirPlaceUntilExpiryAndCanLeaveTheHostPlayingAlone() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            cleanupController.awaitHost(sessionId);
            String hostToken = ticket(room);
            String firstToken = cleanupController.prepareRoomJoin(room.path("roomCode").asText(), "Første gæst").participantToken();
            String secondToken = cleanupController.prepareRoomJoin(room.path("roomCode").asText(), "Anden gæst").participantToken();
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket first = roomCleanupSocket(http, sessionId);
                 QuizSocket second = roomCleanupSocket(http, sessionId)) {
                host.authenticate(hostToken);
                first.authenticate(firstToken);
                second.authenticate(secondToken);
                host.send("START");
                JsonNode question = host.await("QUESTION");
                second.await("QUESTION");
                String answer = "ANSWER:" + answerId(question.path("question"), "Rigtigt");
                host.send(answer);
                second.send(answer);
                first.close();
                host.await("PRESENCE", data -> data.path("disconnectedNames").size() == 1);
                var players = new ContestantQuizSessionDAO(emf);
                assertNotNull(players.getByToken(firstToken));
                ticketClock.set(TimeUnit.SECONDS.toNanos(60));
                cleanupController.expireDisconnectedPlayers();
                host.await("FEEDBACK");
                assertNull(players.getByToken(firstToken));
                try (QuizSocket expired = roomCleanupSocket(http, sessionId)) {
                    expired.send("AUTH:" + firstToken);
                    expired.assertRoomAccessDenied();
                }
                assertScoreForCorrectAnswers(1, players.getByToken(hostToken).getScore());

                host.send("NEXT");
                host.await("QUESTION");
                second.close();
                host.await("PRESENCE", data -> data.path("disconnectedNames").size() == 1);
                assertFalse(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                ticketClock.set(TimeUnit.SECONDS.toNanos(120));
                cleanupController.expireDisconnectedPlayers();
                host.await("PRESENCE", data -> data.path("soloChoice").asBoolean());
                assertNull(players.getByToken(secondToken));
                host.send("SOLO_CONTINUE");
                host.await("PRESENCE", data -> !data.path("soloChoice").asBoolean());
                assertFalse(new QuizSessionDAO(emf).getById(sessionId).isFinished());
            }
        }
    }

    @Test
    void expiredHostReturnsAsPlayerAndIsEligibleForLaterAutomaticTransfers() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            cleanupController.awaitHost(sessionId);
            String hostToken = ticket(room);
            String firstToken = cleanupController.prepareRoomJoin(room.path("roomCode").asText(), "Første gæst").participantToken();
            String secondToken = cleanupController.prepareRoomJoin(room.path("roomCode").asText(), "Anden gæst").participantToken();
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket first = roomCleanupSocket(http, sessionId);
                 QuizSocket second = roomCleanupSocket(http, sessionId);
                 QuizSocket returning = roomCleanupSocket(http, sessionId)) {
                host.authenticate(hostToken);
                first.authenticate(firstToken);
                second.authenticate(secondToken);
                host.close();
                first.await("PRESENCE", data -> data.has("hostDeadline"));
                second.await("PRESENCE", data -> data.has("hostDeadline"));
                ticketClock.set(TimeUnit.SECONDS.toNanos(60));
                cleanupController.expireDisconnectedPlayers();
                assertTrue(first.await("STATE").path("room").path("isHost").asBoolean());
                assertFalse(second.await("STATE").path("room").path("isHost").asBoolean());
                returning.send("AUTH:" + hostToken);
                assertFalse(returning.await("STATE").path("room").path("isHost").asBoolean());
                returning.send("START");
                assertEquals("Kun værten kan starte quizzen.", returning.await("ERROR").path("message").asText());
                first.closeGracefully();
                assertTrue(returning.await("STATE").path("room").path("isHost").asBoolean());
                assertFalse(second.await("STATE").path("room").path("isHost").asBoolean());

                returning.close();
                second.await("PRESENCE", data -> data.has("hostDeadline"));
                ticketClock.set(TimeUnit.SECONDS.toNanos(120));
                cleanupController.expireDisconnectedPlayers();
                assertTrue(second.await("STATE").path("room").path("isHost").asBoolean());
                try (QuizSocket returningAgain = roomCleanupSocket(http, sessionId)) {
                    returningAgain.send("AUTH:" + hostToken);
                    assertFalse(returningAgain.await("STATE").path("room").path("isHost").asBoolean());
                    second.closeGracefully();
                    var state = returningAgain.await("STATE");
                    assertTrue(state.path("room").path("isHost").asBoolean());
                    assertTrue(state.path("presence").has("newHost"));
                    assertFalse(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                }
            }
        }
    }

    @Test
    void resumeRestoresCountdownQuestionRegisteredAnswerAndFeedbackWithoutScoringTwice() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            String hostToken = ticket(room);
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(hostToken);
                guest.authenticate(guestToken);
                host.send("START");
                host.await("COUNTDOWN");
                host.close();
                guest.await("PRESENCE", data -> data.has("hostDeadline"));
                try (QuizSocket hostResume = new QuizSocket(http, sessionId)) {
                    hostResume.send("AUTH:" + hostToken);
                    assertEquals("COUNTDOWN", hostResume.await("STATE").path("type").asText());
                    JsonNode question = hostResume.await("QUESTION");
                    guest.await("QUESTION");
                    long option = answerId(question.path("question"), "Forkert");
                    guest.send("ANSWER:" + option);
                    var players = new ContestantQuizSessionDAO(emf);
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (!players.getByToken(guestToken).isAnsweredCurrentQuestion() && System.nanoTime() < deadline) Thread.sleep(10);
                    assertTrue(players.getByToken(guestToken).isAnsweredCurrentQuestion());
                    guest.close(); // Discard the client's acknowledgement, even though the answer committed.
                    hostResume.await("PRESENCE", data -> data.path("disconnectedNames").size() == 1);
                    try (QuizSocket guestResume = new QuizSocket(http, sessionId)) {
                        guestResume.send("AUTH:" + guestToken);
                        var restored = guestResume.await("STATE").path("data");
                        assertTrue(restored.path("answerRegistered").asBoolean());
                        assertEquals(option, restored.path("selectedAnswerId").asLong());
                        assertEquals(question.path("deadline"), restored.path("deadline"));
                        assertFalse(restored.has("feedback"));
                        assertFalse(restored.has("correctAnswerId"));
                        guestResume.send("ANSWER:" + option);
                        assertAnswerError(guestResume, "ALREADY_ANSWERED", "Already answered");
                        long hostOption = answerId(question.path("question"), "Rigtigt");
                        hostResume.send("ANSWER:" + hostOption);
                        assertEquals(hostOption, hostResume.await("ANSWER_RECEIVED").path("answerId").asLong());
                        hostResume.await("FEEDBACK");
                        guestResume.await("FEEDBACK");
                        guestResume.close();
                    }
                    hostResume.await("PRESENCE", data -> data.path("disconnectedNames").size() == 1);
                    try (QuizSocket feedbackResume = new QuizSocket(http, sessionId)) {
                        feedbackResume.send("AUTH:" + guestToken);
                        var feedback = feedbackResume.await("STATE").path("data");
                        assertTrue(feedback.path("answerRegistered").asBoolean());
                        assertFalse(feedback.path("feedback").path("correct").asBoolean());
                        assertScoreForCorrectAnswers(1, players.getByToken(hostToken).getScore());
                        assertEquals(0, players.getByToken(guestToken).getScore());
                        hostResume.send("NEXT");
                        assertEquals(2, feedbackResume.await("QUESTION").path("progress").path("current").asInt());
                    }
                }
            }
        }
    }

    @Test
    void replayHandoffCanResumeWithThePreviousTokenUntilNewCredentialsAreAcknowledged() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            String hostToken = ticket(room);
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(hostToken);
                guest.authenticate(guestToken);
                host.send("START");
                completeReplayRound(host, guest);
                host.send("REPLAY");
                int nextId = host.await("REPLAY_CONFIGURATION").path("room").path("sessionId").asInt();
                guest.close();
                host.await("PRESENCE", data -> data.path("disconnectedNames").size() == 1);
                try (QuizSocket returning = new QuizSocket(http, sessionId)) {
                    returning.send("AUTH:" + guestToken);
                    var restored = returning.await("STATE");
                    assertEquals(nextId, restored.path("room").path("sessionId").asInt());
                    assertTrue(restored.path("data").path("invited").asBoolean());
                    assertNotEquals(guestToken, restored.path("room").path("participantToken").asText());
                    returning.send("SESSION_ACK");
                    returning.send("SYNC");
                    returning.await("STATE");
                    try (QuizSocket old = new QuizSocket(http, sessionId)) {
                        old.send("AUTH:" + guestToken);
                        old.assertRoomAccessDenied();
                    }
                    returning.send("REPLAY_ACCEPT");
                    assertTrue(returning.await("REPLAY_LOBBY").path("pendingNames").isEmpty());
                }
            }
        }
    }

    @Test
    void silentHostOnTheLeaderboardIsDetectedAndCanReconnect() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", Map.of(
                    "username", "Vært", "numberOfQuestions", 10, "difficulties", List.of("EASY")), 201);
            int sessionId = room.get("sessionId").asInt();
            try (SilentConnection link = new SilentConnection(app.port());
                 QuizSocket host = new QuizSocket(http, sessionId, link.port());
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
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
                JsonNode board = host.await("LEADERBOARD");
                assertEquals(board, guest.await("LEADERBOARD"));

                link.dropTraffic();
                JsonNode interruption = guest.messages.poll(20, TimeUnit.SECONDS);
                assertNotNull(interruption, "Silent host was not detected promptly");
                assertEquals("PRESENCE", interruption.path("type").asText());
                assertTrue(interruption.path("data").has("hostDeadline"));
                assertFalse(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                try (QuizSocket returning = new QuizSocket(http, sessionId)) {
                    returning.send("AUTH:" + ticket(room));
                    JsonNode state = returning.await("STATE");
                    assertEquals("LEADERBOARD", state.path("type").asText());
                    assertEquals(board, state.path("data"));
                    assertTrue(state.path("room").path("isHost").asBoolean());
                    guest.await("PRESENCE", data -> !data.has("hostDeadline"));
                    returning.send("CONTINUE");
                    assertEquals(6, guest.await("QUESTION").path("progress").path("current").asInt());
                }
            }
        }
    }

    @Test
    void closingAnEmptyTeamRoomStillScoresTheFormerHostsAcceptedAnswer() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createTeamRoom(http, 2, 5);
            int sessionId = room.path("sessionId").asInt();
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                guest.authenticate(join(http, room.path("roomCode").asText(), "Anna"));
                JsonNode lobby = host.await("PARTICIPANTS_UPDATED");
                host.send("START:" + json.writeValueAsString(Map.of("teams", List.of(
                        team(1, "Nord", participantId(lobby, "Vært")), team(2, "Syd", participantId(lobby, "Anna"))))));
                var question = host.await("QUESTION").path("question");
                guest.await("QUESTION");
                host.send("ANSWER:" + answerId(question, "Rigtigt"));
                host.await("ANSWER_RECEIVED");
                host.closeGracefully();
                var promoted = guest.await("STATE");
                assertTrue(promoted.path("room").path("isHost").asBoolean());
                assertEquals("Syd", promoted.path("data").path("teamName").asText());
                guest.closeGracefully();

                var players = new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId);
                assertEquals(2, players.size());
                assertTrue(players.stream().allMatch(ContestantQuizSession::isLeftGame));
                for (var player : players) {
                    assertScoreForCorrectAnswers(player.getTeamNumber() == 1 ? 1 : 0, player.getScore());
                }
            }
        }
    }

    @Test
    void teamScoresIncludeTheLastAnswerOfADepartedPlayerExactlyOnceThroughReconnectAndReplay() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createTeamRoom(http, 2, 10);
            int sessionId = room.path("sessionId").asInt();
            String code = room.path("roomCode").asText();
            String guestToken = join(http, code, "Anna");
            String leavingToken = join(http, code, "Bo");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId);
                 QuizSocket leaving = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                guest.authenticate(guestToken);
                JsonNode lobby = host.await("PARTICIPANTS_UPDATED");
                int hostId = participantId(lobby, "Vært");
                int guestId = participantId(lobby, "Anna");
                String stale = json.writeValueAsString(Map.of("teams", List.of(
                        team(1, "Nord", hostId), team(2, "Syd", guestId))));
                leaving.authenticate(leavingToken);
                JsonNode updated = host.await("PARTICIPANTS_UPDATED");
                assertEquals(guestId, participantId(updated, "Anna"));
                int leavingId = participantId(updated, "Bo");
                String start = "START:" + json.writeValueAsString(Map.of("teams", List.of(
                        team(1, "Nord", hostId, guestId), team(2, " Syd ", leavingId))));
                guest.send(start);
                guest.await("ERROR");
                for (String invalid : List.of("START", "START:{", "START:" + stale,
                        start.replace("\"number\":1", "\"number\":1.5"), start.replace("\"Nord\"", "123"))) {
                    host.send(invalid);
                    host.await("ERROR");
                }
                var players = new ContestantQuizSessionDAO(emf);
                assertEquals(QuizPhase.LOBBY, new QuizSessionDAO(emf).getById(sessionId).getPhase());
                assertTrue(players.getAllBySessionId(sessionId).stream().allMatch(p -> p.getTeamNumber() == null));

                host.send(start);
                var first = host.await("QUESTION");
                guest.await("QUESTION");
                var other = leaving.await("QUESTION");
                assertEquals(1, first.path("teamNumber").asInt());
                assertEquals("Nord", first.path("teamName").asText());
                assertEquals(2, other.path("teamNumber").asInt());
                assertEquals("Syd", other.path("teamName").asText());
                assertEquals(first.path("deadline"), other.path("deadline"));
                String right = "ANSWER:" + answerId(first.path("question"), "Rigtigt");
                host.send(right);
                guest.send(right);
                leaving.send("ANSWER:" + answerId(first.path("question"), "Forkert"));
                JsonNode feedback = host.await("FEEDBACK");
                assertEquals(Set.of("Anna", "Bo"), opponentNames(feedback));
                for (JsonNode answer : feedback.path("opponentAnswers")) {
                    assertEquals("Anna".equals(answer.path("name").asText()) ? 1 : 2, answer.path("teamNumber").asInt());
                }
                guest.await("FEEDBACK");
                leaving.await("FEEDBACK");
                host.send("NEXT");

                var second = host.await("QUESTION");
                guest.await("QUESTION");
                leaving.await("QUESTION");
                String answer = "ANSWER:" + answerId(second.path("question"), "Rigtigt");
                leaving.send(answer);
                leaving.await("ANSWER_RECEIVED");
                var accepted = players.getByToken(leavingToken);
                assertEquals(0, accepted.getScore());
                int expectedScore = (int) Math.round(Difficulty.EASY.getMaxPoints()
                        * (1 - accepted.getAnswerElapsedMillis() / (2.0 * QuizService.QUESTION_DURATION_MS)));
                leaving.closeGracefully();
                try (QuizSocket denied = new QuizSocket(http, sessionId)) {
                    denied.send("AUTH:" + leavingToken);
                    denied.assertRoomAccessDenied();
                }

                guest.send(answer);
                guest.await("ANSWER_RECEIVED");
                guest.close();
                host.await("PRESENCE", data -> data.path("disconnectedNames").size() == 1);
                try (QuizSocket resumed = new QuizSocket(http, sessionId)) {
                    resumed.send("AUTH:" + guestToken);
                    JsonNode restored = resumed.await("STATE").path("data");
                    assertEquals("Nord", restored.path("teamName").asText());
                    assertEquals(1, restored.path("teamNumber").asInt());
                    assertEquals(second.path("deadline"), restored.path("deadline"));
                    assertTrue(restored.path("answerRegistered").asBoolean());
                    host.send(answer);
                    host.await("FEEDBACK");
                    resumed.await("FEEDBACK");
                    var left = players.getAllBySessionId(sessionId).stream()
                            .filter(p -> p.getId() == leavingId).findFirst().orElseThrow();
                    assertTrue(left.isLeftGame());
                    assertEquals(expectedScore, left.getScore());

                    for (int round = 3; round <= 10; round++) {
                        host.send(round == 6 ? "CONTINUE" : "NEXT");
                        var question = host.await("QUESTION");
                        resumed.await("QUESTION");
                        String correct = "ANSWER:" + answerId(question.path("question"), "Rigtigt");
                        host.send(correct);
                        resumed.send(correct);
                        assertEquals(Set.of("Anna"), opponentNames(host.await("FEEDBACK")));
                        resumed.await("FEEDBACK");
                        if (round == 5 || round == 10) {
                            host.send("NEXT");
                            String type = round == 5 ? "LEADERBOARD" : "QUIZ_FINISHED";
                            JsonNode board = host.await(type);
                            assertEquals(board, resumed.await(type));
                            assertTeamScores(board.path("rows"), round, expectedScore);
                            resumed.send("SYNC");
                            assertEquals(board.path("rows"), resumed.await("STATE").path("data").path("rows"));
                        }
                    }
                    assertTeamReplay(http, host, resumed, sessionId);
                }
            }
        }
    }

    private void assertTeamScores(JsonNode rows, int round, int departedScore) {
        assertEquals(2, rows.size());
        JsonNode north = rows.get(0);
        assertEquals("Nord", north.path("name").asText());
        assertEquals(1, north.path("rank").asInt());
        assertEquals(1, north.path("teamNumber").asInt());
        JsonNode active = north.path("members");
        assertEquals(2, active.size());
        assertEquals(Set.of("Vært", "Anna"), Set.of(active.get(0).path("name").asText(), active.get(1).path("name").asText()));
        int first = active.get(0).path("score").asInt();
        int second = active.get(1).path("score").asInt();
        assertScoreForCorrectAnswers(round, first);
        assertScoreForCorrectAnswers(round, second);
        assertTrue(first >= second);
        assertEquals(Math.round((first + second) / 2.0), north.path("score").asInt());
        JsonNode south = rows.get(1);
        assertEquals("Syd", south.path("name").asText());
        assertEquals(2, south.path("rank").asInt());
        assertEquals(2, south.path("teamNumber").asInt());
        assertEquals(1, south.path("members").size());
        JsonNode departed = south.path("members").get(0);
        assertEquals("Bo", departed.path("name").asText());
        assertTrue(departed.path("leftGame").asBoolean());
        assertEquals(departedScore, departed.path("score").asInt());
        assertEquals(departedScore, south.path("score").asInt());
    }

    private void assertTeamReplay(HttpClient http, QuizSocket host, QuizSocket guest, int previousId) throws Exception {
        host.send("REPLAY");
        var room = host.await("REPLAY_CONFIGURATION").path("room");
        int nextId = room.path("sessionId").asInt();
        assertNotEquals(previousId, nextId);
        assertFalse(guest.await("REPLAY_INVITATION").path("room").has("previousTeams"));
        long categoryId = emf.unwrap(SessionFactory.class).fromSession(em ->
                em.createQuery("SELECT c.id FROM Category c WHERE c.name = 'Geografi'", Long.class).getSingleResult());
        var settings = new HashMap<String, Object>(Map.of("numberOfQuestions", 5,
                "difficulties", List.of("EASY"), "categoryIds", List.of(categoryId)));
        settings.put("teamCount", 3);
        host.send("REPLAY_CONFIGURE:" + json.writeValueAsString(settings));
        host.await("ERROR");
        settings.remove("teamCount");
        host.send("REPLAY_CONFIGURE:" + json.writeValueAsString(settings));
        var lobby = host.await("REPLAY_LOBBY");
        assertEquals(2, lobby.path("teamCount").asInt());
        assertEquals(json.valueToTree(List.of("Nord", "Syd")), lobby.path("teamNames"));
        assertFalse(lobby.required("canStart").asBoolean());
        assertFalse(lobby.path("participantIds").has("Bo"));
        assertEquals(json.valueToTree(Map.of(
                String.valueOf(participantId(lobby, "Vært")), 1,
                String.valueOf(participantId(lobby, "Anna")), 1)), room.required("previousTeams"));
        try (QuizSocket newcomer = new QuizSocket(http, nextId)) {
            newcomer.authenticate(join(http, room.path("roomCode").asText(), "Carl"));
            var ready = host.await("REPLAY_LOBBY", data -> data.path("canStart").asBoolean());
            String setup = json.writeValueAsString(Map.of("teams", List.of(
                    team(1, "Nord", participantId(ready, "Vært")), team(2, "Syd", participantId(ready, "Carl")))));
            host.send("START:" + setup);
            assertEquals(json.valueToTree(List.of("Anna")), host.await("REPLAY_START_CONFIRM").path("names"));
            host.send("START_WITHOUT_PENDING:" + setup);
            guest.await("REPLAY_EXCLUDED");
            host.awaitCountdown(5);
            var players = new ContestantQuizSessionDAO(emf).getAllBySessionId(nextId);
            assertEquals(2, players.size());
            assertTrue(players.stream().allMatch(p -> p.getScore() == 0 && !p.isLeftGame()));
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
                    JsonNode guestFeedback = guest.await("FEEDBACK");
                    assertEquals(feedback.path("correct"), guestFeedback.path("correct"));
                    assertEquals(feedback.path("correctAnswerId"), guestFeedback.path("correctAnswerId"));
                    assertEquals(feedback.path("nextAction"), guestFeedback.path("nextAction"));
                    assertEquals(Set.of("Gæst", "Afgående"), opponentNames(feedback));
                    assertEquals(Set.of("Vært", "Afgående"), opponentNames(guestFeedback));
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
                        assertLeaderboardScores(board.path("rows"), Set.of("Afgående", "Gæst", "Vært"), 5);

                        host.send("NEXT");
                        assertEquals("Use the current quiz screen to continue", host.nextMessage("ERROR").path("message").asText());
                        guest.send("CONTINUE");
                        assertEquals("Only the host can continue", guest.nextMessage("ERROR").path("message").asText());
                        host.send("CONTINUE");
                    } else if (number == 10) {
                        JsonNode result = host.nextMessage("QUIZ_FINISHED");
                        assertEquals(result, guest.nextMessage("QUIZ_FINISHED"));
                        assertLeaderboardScores(result.path("rows"), Set.of("Gæst", "Vært"), 10);
                    }
                }
            }
        }
    }

    @Test
    void completedRoomIsRemovedAfterTheLastSocketClosesAndKeepsItsScores() throws Exception {
        Map<?, ?> registry = roomRegistry(cleanupController);
        var users = new UserDAO(emf);
        var hostUser = users.createUser("completed-host@example.test", "Vært", "test-password");
        var playerUser = users.createGoogleUser("completed-player@example.test", "Spiller", "completed-player");
        String hostAccess = accountToken(hostUser);
        String playerAccess = accountToken(playerUser);
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", settings(), 201, hostAccess);
            int sessionId = room.get("sessionId").asInt();
            String code = room.path("roomCode").asText();
            cleanupController.awaitHost(sessionId);
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket player = roomCleanupSocket(http, sessionId);
                 QuizSocket guest = roomCleanupSocket(http, sessionId)) {
                host.authenticate(room.get("participantToken").asText());
                player.authenticate(cleanupController.prepareRoomJoin(code, "Spiller", playerUser.getId()).participantToken());
                guest.authenticate(cleanupController.prepareRoomJoin(code, "aNoNyM 1").participantToken());
                assertTrue(registry.containsKey(sessionId));
                host.send("START");
                host.awaitCountdown(1);
                for (int number = 1; number <= 5; number++) {
                    JsonNode question = host.await("QUESTION");
                    player.await("QUESTION");
                    guest.await("QUESTION");
                    for (JsonNode option : question.path("question").get("answers")) {
                        if ("Rigtigt".equals(option.get("text").asText())) {
                            host.send("ANSWER:" + option.get("id").asLong());
                            player.send("ANSWER:" + option.get("id").asLong());
                            guest.send("ANSWER:" + option.get("id").asLong());
                        }
                    }
                    host.await("FEEDBACK");
                    player.await("FEEDBACK");
                    guest.await("FEEDBACK");
                    host.send("NEXT");
                }
                assertEquals(host.await("QUIZ_FINISHED"), guest.await("QUIZ_FINISHED"));
                player.await("QUIZ_FINISHED");
                host.closeGracefully();
                guest.send("CLOCK");
                guest.await("CLOCK");
                assertTrue(registry.containsKey(sessionId));
                player.closeGracefully();
                guest.closeGracefully();
            }
            assertRoomRemoved(registry, sessionId);
            assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
            var deleteHost = http.sendAsync(deleteAccountRequest(hostAccess), HttpResponse.BodyHandlers.discarding());
            var deletePlayer = http.sendAsync(deleteAccountRequest(playerAccess), HttpResponse.BodyHandlers.discarding());
            assertEquals(204, deleteHost.get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(204, deletePlayer.get(10, TimeUnit.SECONDS).statusCode());
            var participants = new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId);
            assertEquals(Set.of("aNoNyM 1", "Anonym 2", "Anonym 3"), Set.copyOf(participants.stream()
                    .map(p -> p.getContestant().getUsername()).toList()));
            participants.forEach(player -> assertScoreForCorrectAnswers(5, player.getScore()));
            assertTrue(participants.stream().allMatch(p -> p.getUser() == null));
        }
    }

    @Test
    void roomWithNoConnectionsRemainsUntilAllGracePeriodsExpire() throws Exception {
        Map<?, ?> registry = roomRegistry(cleanupController);
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            cleanupController.awaitHost(sessionId);
            String hostToken = ticket(room);
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket guest = roomCleanupSocket(http, sessionId)) {
                host.authenticate(hostToken);
                guest.authenticate(cleanupController.prepareRoomJoin(room.path("roomCode").asText(), "Gæst").participantToken());
                host.close();
                guest.await("PRESENCE", data -> data.has("hostDeadline"));
                ticketClock.set(TimeUnit.SECONDS.toNanos(10));
                guest.close();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!((Set<?>) registry.get(sessionId)).isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
                assertTrue(((Set<?>) registry.get(sessionId)).isEmpty());
                assertTrue(registry.containsKey(sessionId));
                ticketClock.set(TimeUnit.SECONDS.toNanos(59));
                cleanupController.expireDisconnectedPlayers();
                assertTrue(registry.containsKey(sessionId));
                ticketClock.set(TimeUnit.SECONDS.toNanos(60));
                cleanupController.expireDisconnectedPlayers();
                assertTrue(registry.containsKey(sessionId), "The other player still has a reservation");
                ticketClock.set(TimeUnit.SECONDS.toNanos(70));
                cleanupController.expireDisconnectedPlayers();
                assertRoomRemoved(registry, sessionId);
            }
            try (QuizSocket rejected = roomCleanupSocket(http, sessionId)) {
                rejected.send("AUTH:" + hostToken);
                rejected.assertRoomAccessDenied();
            }
            assertRoomRemoved(registry, sessionId);
            assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
        }
    }

    @Test
    void simultaneousReplacementConnectionsCannotCreateDuplicateParticipation() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            String token = ticket(room);
            try (QuizSocket original = new QuizSocket(http, sessionId);
                 QuizSocket first = new QuizSocket(http, sessionId);
                 QuizSocket second = new QuizSocket(http, sessionId)) {
                original.authenticate(token);
                sendTogether(new SocketCommand(first, "AUTH:" + token), new SocketCommand(second, "AUTH:" + token));
                assertEquals(4001, original.closeCode.get(5, TimeUnit.SECONDS));
                assertEquals(4001, CompletableFuture.anyOf(first.closeCode, second.closeCode).get(5, TimeUnit.SECONDS));
                QuizSocket active = first.closeCode.isDone() ? second : first;
                active.await("STATE");
                active.send("SYNC");
                assertTrue(active.await("STATE").path("room").path("isHost").asBoolean());
                assertEquals(1, new ContestantQuizSessionDAO(emf).getAllBySessionId(sessionId).size());
                assertEquals(1, get(http, "/quizzes/rooms/" + sessionId + "/participants", token).size());
            }
        }
    }

    @Test
    void websocketRejectsAnUntrustedBrowserOrigin() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            URI url = URI.create("ws://localhost:" + app.port() + "/ws/quiz/" + sessionId);
            try (QuizSocket denied = new QuizSocket(http, url, "https://untrusted.example")) {
                denied.assertRoomAccessDenied();
            }
            try (QuizSocket host = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
            }
        }
    }

    @Test
    void resumeDuringSpeedPresentationPreservesTheOriginalAnswerWindow() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", Map.of("username", "Vært", "numberOfQuestions", 5,
                    "difficulties", List.of("EASY")), 201);
            int sessionId = room.path("sessionId").asInt();
            String guestToken = join(http, room.path("roomCode").asText(), "Gæst");
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket guest = new QuizSocket(http, sessionId)) {
                host.authenticate(ticket(room));
                guest.authenticate(guestToken);
                host.send("START");
                JsonNode original = guest.await("QUESTION");
                host.await("QUESTION");
                guest.sendImmediately("ANSWER:" + answerId(original.path("question"), "Rigtigt"));
                assertAnswerError(guest, "QUESTION_NOT_STARTED", "Question is not open for answers yet");
                guest.close();
                host.await("PRESENCE", data -> data.path("disconnectedNames").size() == 1);
                try (QuizSocket resumed = new QuizSocket(http, sessionId)) {
                    resumed.send("AUTH:" + guestToken);
                    JsonNode restored = resumed.await("STATE").path("data");
                    assertEquals(original.path("presentation"), restored.path("presentation"));
                    assertEquals(original.path("answerStart"), restored.path("answerStart"));
                    assertEquals(original.path("deadline"), restored.path("deadline"));
                    assertFalse(restored.path("answerRegistered").asBoolean());
                    assertFalse(restored.has("feedback"));
                    Thread.sleep(Math.max(0, original.path("answerStart").asLong() - System.currentTimeMillis() + 100));
                    String answer = "ANSWER:" + answerId(original.path("question"), "Rigtigt");
                    host.send(answer);
                    resumed.send(answer);
                    assertTrue(resumed.await("FEEDBACK").path("correct").asBoolean());
                    assertTrue(new ContestantQuizSessionDAO(emf).getByToken(guestToken).getScore() > 0);
                }
            }
        }
    }

    @Test
    void quizCanAdvanceWhileAGuestIsReservedAndAFormerHostKeepsTheirScoreWhenReturning() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int sessionId = room.path("sessionId").asInt();
            cleanupController.awaitHost(sessionId);
            String hostToken = ticket(room);
            String firstToken = cleanupController.prepareRoomJoin(room.path("roomCode").asText(), "Første").participantToken();
            String secondToken = cleanupController.prepareRoomJoin(room.path("roomCode").asText(), "Anden").participantToken();
            var players = new ContestantQuizSessionDAO(emf);
            try (QuizSocket host = roomCleanupSocket(http, sessionId);
                 QuizSocket first = roomCleanupSocket(http, sessionId);
                 QuizSocket second = roomCleanupSocket(http, sessionId)) {
                host.authenticate(hostToken);
                first.authenticate(firstToken);
                second.authenticate(secondToken);
                host.send("START");
                JsonNode question = host.await("QUESTION");
                first.await("QUESTION");
                second.await("QUESTION");
                String answer = "ANSWER:" + answerId(question.path("question"), "Rigtigt");
                first.send(answer);
                first.await("ANSWER_RECEIVED");
                first.close();
                host.await("PRESENCE", data -> data.path("disconnectedNames").size() == 1);
                host.send(answer);
                second.send(answer);
                host.await("FEEDBACK");
                second.await("FEEDBACK");
                assertScoreForCorrectAnswers(1, players.getByToken(firstToken).getScore());
                host.send("NEXT");
                JsonNode next = host.await("QUESTION");
                second.await("QUESTION");
                try (QuizSocket firstResume = roomCleanupSocket(http, sessionId)) {
                    firstResume.send("AUTH:" + firstToken);
                    JsonNode guestState = firstResume.await("STATE");
                    assertEquals(2, guestState.path("data").path("progress").path("current").asInt());
                    assertFalse(guestState.path("data").path("answerRegistered").asBoolean());
                    host.close();
                    firstResume.await("PRESENCE", data -> data.has("hostDeadline"));
                    ticketClock.set(TimeUnit.SECONDS.toNanos(60));
                    cleanupController.expireDisconnectedPlayers();
                    assertTrue(firstResume.await("STATE").path("room").path("isHost").asBoolean());
                    try (QuizSocket formerHost = roomCleanupSocket(http, sessionId)) {
                        formerHost.send("AUTH:" + hostToken);
                        JsonNode restored = formerHost.await("STATE");
                        assertFalse(restored.path("room").path("isHost").asBoolean());
                        assertEquals(next.path("deadline"), restored.path("data").path("deadline"));
                        assertScoreForCorrectAnswers(1, players.getByToken(hostToken).getScore());
                        String secondAnswer = "ANSWER:" + answerId(next.path("question"), "Rigtigt");
                        firstResume.send(secondAnswer);
                        second.send(secondAnswer);
                        formerHost.send(secondAnswer);
                        formerHost.await("FEEDBACK");
                        firstResume.await("FEEDBACK");
                        assertScoreForCorrectAnswers(2, players.getByToken(hostToken).getScore());
                        formerHost.send("NEXT");
                        assertEquals("Only the host can continue", formerHost.await("ERROR").path("message").asText());
                        firstResume.send("NEXT");
                        assertEquals(3, formerHost.await("QUESTION").path("progress").path("current").asInt());

                        firstResume.closeGracefully();
                        var newHost = formerHost.await("STATE");
                        assertTrue(newHost.path("room").path("isHost").asBoolean());
                        assertFalse(newHost.path("presence").path("soloChoice").asBoolean());
                        assertFalse(second.await("STATE").path("room").path("isHost").asBoolean());
                        second.closeGracefully();
                        formerHost.await("PRESENCE", data -> data.path("soloChoice").asBoolean());
                        formerHost.send("SOLO_END");
                        JsonNode result = formerHost.await("QUIZ_FINISHED");
                        assertScoreForCorrectAnswers(2, result.path("rows").get(0).path("score").asInt());
                        assertTrue(new QuizSessionDAO(emf).getById(sessionId).isFinished());
                    }
                }
            }
        }
    }

    private QuizSocket roomCleanupSocket(HttpClient http, int sessionId) throws Exception {
        if (cleanupApp == null) {
            cleanupApp = Javalin.create(config -> {
                config.routes.ws("/cleanup-test/{sessionId}", cleanupController::register);
                config.events.serverStopped(cleanupController::stop);
            }).start(0);
        }
        return new QuizSocket(http, URI.create("ws://localhost:" + cleanupApp.port() + "/cleanup-test/" + sessionId));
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

    private Set<String> opponentNames(JsonNode feedback) {
        Set<String> names = new HashSet<>();
        feedback.path("opponentAnswers").forEach(answer -> names.add(answer.path("name").asText()));
        return names;
    }

    private void sendTogether(SocketCommand... commands) throws Exception {
        for (var command : commands) {
            command.socket().awaitAnswerWindow(command.message());
        }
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

    @Test
    void guestAndRegisteredPlayerCanShareAvatarAndAccountKeepsAvatarWhenRejoining() throws Exception {
        var account = new UserDAO(emf).createUser("avatar-player@example.test", "Registreret", "test-password", "avatar-07");
        try (HttpClient http = HttpClient.newHttpClient()) {
            var hostSettings = new HashMap<>(Map.of("username", "Vært", "numberOfQuestions", 5, "difficulties", List.of("EASY")));
            hostSettings.put("avatarId", "avatar-37");
            post(http, "/quizzes/rooms", hostSettings, 400);
            hostSettings.put("avatarId", "avatar-07");
            JsonNode room = post(http, "/quizzes/rooms", hostSettings, 201);
            int sessionId = room.path("sessionId").asInt();
            String code = room.path("roomCode").asText();
            try (QuizSocket host = new QuizSocket(http, sessionId);
                 QuizSocket player = new QuizSocket(http, sessionId);
                 QuizSocket noAvatar = new QuizSocket(http, sessionId)) {
                assertEquals("avatar-07", host.authenticate(ticket(room)).path("avatarIds").path("Vært").asText());
                post(http, "/quizzes/rooms/join", Map.of("roomCode", code, "username", "Ugyldig", "avatarId", "avatar-00"), 400);
                String playerToken = ticket(post(http, "/quizzes/rooms/join", Map.of("roomCode", code,
                        "username", "Klientnavn", "avatarId", "avatar-08"), 200, accountToken(account)));
                var lobby = player.authenticate(playerToken);
                assertEquals("avatar-07", lobby.path("avatarIds").path("Registreret").asText());
                assertEquals("avatar-07", lobby.path("avatarIds").path("Vært").asText());
                var without = noAvatar.authenticate(join(http, code, "Uden avatar"));
                assertFalse(without.path("avatarIds").has("Uden avatar"));
                player.closeGracefully();
                host.await("PARTICIPANTS_UPDATED", data -> !data.path("participants").toString().contains("Registreret"));
                try (QuizSocket rejoined = new QuizSocket(http, sessionId)) {
                    String newToken = ticket(post(http, "/quizzes/rooms/join", Map.of("roomCode", code), 200, accountToken(account)));
                    assertEquals("avatar-07", rejoined.authenticate(newToken).path("avatarIds").path("Registreret").asText());
                    assertEquals("avatar-07", new ContestantQuizSessionDAO(emf).getByToken(newToken).getContestant().getAvatarId());
                }
            }
        }
    }

    @Test
    void replayKeepsRoomAndIdentitiesAndExcludesPendingPlayersOnlyAfterConfirmation() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = post(http, "/quizzes/rooms", Map.of("username", "Vært", "numberOfQuestions", 5,
                    "difficulties", List.of("EASY"), "avatarId", "avatar-12"), 201);
            int previousId = room.path("sessionId").asInt();
            String code = room.path("roomCode").asText();
            String hostToken = ticket(room);
            String acceptedToken = ticket(post(http, "/quizzes/rooms/join", Map.of("roomCode", code,
                    "username", "Peter", "avatarId", "avatar-12"), 200));
            String declinedToken = join(http, code, "Freja");
            String pendingToken = join(http, code, "Lea");
            var sessions = new QuizSessionDAO(emf);
            var participants = new ContestantQuizSessionDAO(emf);
            int hostId = participants.getByToken(hostToken).getContestant().getId();
            try (QuizSocket host = new QuizSocket(http, previousId);
                 QuizSocket accepted = new QuizSocket(http, previousId);
                 QuizSocket declined = new QuizSocket(http, previousId);
                 QuizSocket pending = new QuizSocket(http, previousId)) {
                host.authenticate(hostToken);
                accepted.authenticate(acceptedToken);
                declined.authenticate(declinedToken);
                pending.authenticate(pendingToken);
                int acceptedId = participants.getByToken(acceptedToken).getContestant().getId();
                host.send("START");
                var firstRound = completeReplayRound(host, accepted, declined, pending);
                Set<Long> firstQuestions = firstRound.ids();
                assertEquals(5, firstQuestions.size());
                for (JsonNode row : firstRound.standings()) {
                    if (Set.of("Vært", "Peter").contains(row.path("name").asText())) {
                        assertEquals("avatar-12", row.path("avatarId").asText());
                    } else assertTrue(row.path("avatarId").isNull());
                }

                host.send("REPLAY");
                host.await("REPLAY_CONFIGURATION");
                accepted.await("REPLAY_INVITATION");
                declined.await("REPLAY_INVITATION");
                pending.await("REPLAY_INVITATION");
                var next = sessions.getByRoomCode(code);
                assertNotEquals(previousId, next.getId());
                assertEquals(hostId, next.getHostContestantId());
                assertNull(sessions.getById(previousId).getRoomCode());
                assertScoreForCorrectAnswers(5, participants.getByToken(hostToken).getScore());
                assertTrue(participants.getAllBySessionId(next.getId()).stream().allMatch(player -> player.getScore() == 0));
                assertTrue(participants.getAllBySessionId(next.getId()).stream()
                        .anyMatch(player -> player.getContestant().getId() == acceptedId));

                accepted.send("REPLAY_ACCEPT");
                var waiting = accepted.await("REPLAY_LOBBY");
                assertTrue(waiting.path("configuring").asBoolean());
                assertFalse(waiting.path("canStart").asBoolean());
                assertEquals("avatar-12", waiting.path("avatarIds").path("Vært").asText());
                assertEquals("avatar-12", waiting.path("avatarIds").path("Peter").asText());
                declined.send("REPLAY_DECLINE");
                declined.await("REPLAY_DECLINED");
                accepted.await("REPLAY_LOBBY", lobby -> !lobby.path("participants").toString().contains("Freja"));

                long categoryId = emf.unwrap(SessionFactory.class).fromSession(em ->
                        em.createQuery("SELECT c.id FROM Category c WHERE c.name = 'Geografi'", Long.class).getSingleResult());
                var settings = Map.of("numberOfQuestions", 5, "difficulties", List.of("EASY"), "categoryIds", List.of(categoryId),
                        "questionOrder", "ASCENDING");
                var tenQuestions = new HashMap<>(settings);
                tenQuestions.put("numberOfQuestions", 10);
                host.send("REPLAY_PREVIEW:" + json.writeValueAsString(Map.of("key", "ten", "settings", tenQuestions)));
                var partialPreview = host.await("REPLAY_PREVIEW").path("preview");
                assertEquals(5, partialPreview.path("newQuestions").asInt());
                assertEquals(10, partialPreview.path("totalQuestions").asInt());
                assertTrue(partialPreview.path("enoughQuestions").asBoolean());
                host.send("REPLAY_PREVIEW:" + json.writeValueAsString(Map.of("key", "second", "settings", settings)));
                assertEquals(5, host.await("REPLAY_PREVIEW").path("preview").path("newQuestions").asInt());
                host.send("REPLAY_CONFIGURE:" + json.writeValueAsString(settings));
                var lobby = host.await("REPLAY_LOBBY");
                assertTrue(lobby.path("canStart").asBoolean());
                assertEquals(json.valueToTree(List.of("Lea")), lobby.path("pendingNames"));

                try (QuizSocket newcomer = new QuizSocket(http, next.getId())) {
                    newcomer.authenticate(join(http, code, "Ny spiller"));
                    host.await("REPLAY_LOBBY", roster -> roster.path("participants").toString().contains("Ny spiller"));
                    host.send("START");
                    assertEquals(json.valueToTree(List.of("Lea")), host.await("REPLAY_START_CONFIRM").path("names"));
                    assertEquals(4, participants.getAllBySessionId(next.getId()).size());
                    host.send("START_WITHOUT_PENDING");
                    pending.await("REPLAY_EXCLUDED");
                    Set<Long> secondQuestions = completeReplayRound(host, accepted, newcomer).ids();
                    assertEquals(5, secondQuestions.size());
                    assertTrue(java.util.Collections.disjoint(firstQuestions, secondQuestions));
                    assertEquals(3, participants.getAllBySessionId(next.getId()).size());
                    assertEquals(4, participants.getAllBySessionId(previousId).size());

                    host.send("REPLAY");
                    host.await("REPLAY_CONFIGURATION");
                    accepted.await("REPLAY_INVITATION");
                    newcomer.await("REPLAY_INVITATION");
                    host.send("REPLAY_PREVIEW:" + json.writeValueAsString(Map.of("key", "third", "settings", settings)));
                    var preview = host.await("REPLAY_PREVIEW").path("preview");
                    assertEquals(0, preview.path("newQuestions").asInt());
                    assertTrue(preview.path("enoughQuestions").asBoolean());
                    accepted.send("REPLAY_ACCEPT");
                    accepted.await("REPLAY_LOBBY");
                    host.send("REPLAY_CONFIGURE:" + json.writeValueAsString(settings));
                    host.await("REPLAY_LOBBY");
                    host.send("START");
                    host.await("REPLAY_START_CONFIRM");
                    host.send("START_WITHOUT_PENDING");
                    newcomer.await("REPLAY_EXCLUDED");
                    assertEquals(firstQuestions, completeReplayRound(host, accepted).ids());

                    host.send("REPLAY");
                    host.await("REPLAY_CONFIGURATION");
                    accepted.await("REPLAY_INVITATION");
                    accepted.send("REPLAY_ACCEPT");
                    accepted.await("REPLAY_LOBBY");
                    host.send("REPLAY_CONFIGURE:" + json.writeValueAsString(settings));
                    assertFalse(host.await("REPLAY_LOBBY").has("scoringMode"));
                    host.send("START");
                    assertTrue(host.await("QUESTION").has("presentation"));
                    var fourth = sessions.getById(sessions.getByRoomCode(code).getId());
                    assertEquals(secondQuestions, Set.copyOf(fourth.getQuestions().stream().map(Question::getId).toList()));
                }
            }
        }
    }

    @Test
    void replayRemovesDeclinedTeamSuggestionsAndClearsTheDraftOnHostChange() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createTeamRoom(http, 2, 5);
            int id = room.path("sessionId").asInt();
            String code = room.path("roomCode").asText();
            try (QuizSocket host = new QuizSocket(http, id);
                 QuizSocket ready = new QuizSocket(http, id);
                 QuizSocket declining = new QuizSocket(http, id)) {
                host.authenticate(ticket(room));
                ready.authenticate(join(http, code, "Anna"));
                JsonNode lobby = declining.authenticate(join(http, code, "Bo"));
                host.send("START:" + json.writeValueAsString(Map.of("teams", List.of(
                        team(1, "Nord", participantId(lobby, "Vært"), participantId(lobby, "Bo")),
                        team(2, "Syd", participantId(lobby, "Anna"))))));
                completeReplayRound(host, ready, declining);
                host.send("REPLAY");
                var previous = host.await("REPLAY_CONFIGURATION").path("room").required("previousTeams");
                assertEquals(3, previous.size());
                ready.await("REPLAY_INVITATION");
                declining.await("REPLAY_INVITATION");
                ready.send("REPLAY_ACCEPT");
                int decliningId = participantId(ready.await("REPLAY_LOBBY"), "Bo");
                declining.send("REPLAY_DECLINE");
                declining.await("REPLAY_DECLINED");
                host.send("SYNC");
                var remaining = host.await("STATE").path("room").required("previousTeams");
                assertEquals(2, remaining.size());
                assertFalse(remaining.has(String.valueOf(decliningId)));

                host.closeGracefully();
                var promoted = ready.await("STATE").path("room");
                assertTrue(promoted.path("isHost").asBoolean());
                assertTrue(promoted.required("previousTeams").isEmpty());
                assertEquals(json.valueToTree(List.of("Nord", "Syd")), promoted.path("teamNames"));
            }
        }
    }

    @Test
    void leavingDuringReplayConfigurationInformsWaitingAndInvitedParticipants() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            JsonNode room = createRoom(http);
            int id = room.path("sessionId").asInt();
            String code = room.path("roomCode").asText();
            try (QuizSocket host = new QuizSocket(http, id);
                 QuizSocket ready = new QuizSocket(http, id);
                 QuizSocket pending = new QuizSocket(http, id)) {
                host.authenticate(ticket(room));
                ready.authenticate(join(http, code, "Peter"));
                pending.authenticate(join(http, code, "Freja"));
                host.send("START");
                completeReplayRound(host, ready, pending);
                host.send("REPLAY");
                host.await("REPLAY_CONFIGURATION");
                ready.await("REPLAY_INVITATION");
                pending.await("REPLAY_INVITATION");
                ready.send("REPLAY_ACCEPT");
                ready.await("REPLAY_LOBBY");
                host.closeGracefully();
                var readyState = ready.await("STATE");
                assertEquals("CONFIGURING", readyState.path("type").asText());
                assertTrue(readyState.path("room").path("isHost").asBoolean());
                var pendingState = pending.await("STATE");
                assertEquals("QUIZ_FINISHED", pendingState.path("type").asText());
                assertTrue(pendingState.path("data").path("invited").asBoolean());
                assertFalse(new QuizSessionDAO(emf).getByRoomCode(code).isFinished());
            }
        }
    }

    private record ReplayRound(Set<Long> ids, JsonNode standings) {}

    private ReplayRound completeReplayRound(QuizSocket host, QuizSocket... guests) throws Exception {
        Set<Long> ids = new HashSet<>();
        for (int round = 0; round < 5; round++) {
            JsonNode question = host.await("QUESTION").path("question");
            assertTrue(ids.add(question.path("id").asLong()));
            for (QuizSocket guest : guests) guest.await("QUESTION");
            long correct = answerId(question, "Rigtigt");
            host.send("ANSWER:" + correct);
            for (QuizSocket guest : guests) guest.send("ANSWER:" + correct);
            host.await("FEEDBACK");
            for (QuizSocket guest : guests) guest.await("FEEDBACK");
            host.send("NEXT");
        }
        JsonNode standings = host.await("QUIZ_FINISHED").path("rows");
        for (QuizSocket guest : guests) guest.await("QUIZ_FINISHED");
        return new ReplayRound(ids, standings);
    }

    private String join(HttpClient client, String roomCode, String name) throws Exception {
        return post(client, "/quizzes/rooms/join", Map.of("roomCode", roomCode, "username", name), 200)
                .get("participantToken").asText();
    }

    private JsonNode post(HttpClient client, String path, Map<String, ?> body, int expectedStatus) throws Exception {
        return post(client, path, body, expectedStatus, null);
    }

    private JsonNode post(HttpClient client, String path, Map<String, ?> body, int expectedStatus, String accessToken) throws Exception {
        HttpResponse<String> reply = client.send(postRequest(path, body, accessToken), HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, reply.statusCode());
        return json.readTree(reply.body());
    }

    private HttpRequest postRequest(String path, Map<String, ?> body, String accessToken) throws IOException {
        var request = HttpRequest.newBuilder(api(path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (accessToken != null) request.header("Authorization", "Bearer " + accessToken);
        return request.build();
    }

    private HttpRequest deleteAccountRequest(String accessToken) {
        return HttpRequest.newBuilder(api("/auth/me"))
                .header("X-BornQuiz-Auth", "1")
                .header("Authorization", "Bearer " + accessToken)
                .DELETE().build();
    }

    private String accountToken(User user) {
        return new AuthSessions(emf, new TokenService("test-secret"), Clock.systemUTC()).start(user).accessToken();
    }

    private Long participantUserId(String token) {
        var user = new ContestantQuizSessionDAO(emf).getByToken(token).getUser();
        return user == null ? null : user.getId();
    }

    private static String ticket(JsonNode response) {
        return response.path("participantToken").asText();
    }

    private static Map<String, Object> settings() {
        return Map.of("username", "Klientnavn", "numberOfQuestions", 5, "difficulties", List.of("EASY"));
    }

    private static Map<String, String> joinSettings(JsonNode room) {
        return Map.of("roomCode", room.path("roomCode").asText(), "username", "Klientnavn");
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
        return json.valueToTree(Map.of("participants", participants, "canStart", canStart, "avatarIds", Map.of()));
    }

    private static void assertScoreForCorrectAnswers(int correct, int score) {
        assertTrue(score >= correct * 500 && score <= correct * 1_000, "Unexpected score " + score);
    }

    private static void assertLeaderboardScores(JsonNode rows, Set<String> names, int correct) {
        var observed = new HashSet<String>();
        int previousScore = Integer.MAX_VALUE;
        int rank = 0;
        for (JsonNode row : rows) {
            assertTrue(observed.add(row.path("name").asText()));
            int score = row.path("score").asInt();
            assertScoreForCorrectAnswers(correct, score);
            assertTrue(score <= previousScore);
            if (score < previousScore) rank++;
            assertEquals(rank, row.path("rank").asInt());
            previousScore = score;
        }
        assertEquals(names, observed);
    }

    private class QuizSocket implements WebSocket.Listener, AutoCloseable {
        private final LinkedBlockingQueue<JsonNode> messages = new LinkedBlockingQueue<>();
        private final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        private final CompletableFuture<String> closeReason = new CompletableFuture<>();
        private final CompletableFuture<Boolean> admission = new CompletableFuture<>();
        private final StringBuilder pendingText = new StringBuilder();
        private final WebSocket socket;
        private volatile long answerStart;

        QuizSocket(HttpClient client, int sessionId) throws Exception {
            this(client, sessionId, app.port());
        }

        QuizSocket(HttpClient client, int sessionId, int port) throws Exception {
            this(client, URI.create("ws://localhost:" + port + "/ws/quiz/" + sessionId));
        }

        QuizSocket(HttpClient client, URI uri) throws Exception {
            this(client, uri, null);
        }

        QuizSocket(HttpClient client, URI uri, String origin) throws Exception {
            var builder = client.newWebSocketBuilder();
            if (origin != null) builder.header("Origin", origin);
            socket = builder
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

        String rejectionReason() throws Exception {
            assertRoomAccessDenied();
            return closeReason.get(5, TimeUnit.SECONDS);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket connection, int statusCode, String reason) {
            closeReason.complete(reason);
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
                var type = message.path("type").asText();
                var dataBody = message.path("data");
                if ("QUESTION".equals(type)) answerStart = dataBody.path("answerStart").asLong();
                if ("STATE".equals(type) && "QUESTION".equals(dataBody.path("type").asText())) {
                    answerStart = dataBody.path("data").path("answerStart").asLong();
                }
                messages.add(message);
                if ("READY".equals(message.path("type").asText())) admission.complete(true);
                pendingText.setLength(0);
            }
            connection.request(1);
            return null;
        }

        void send(String message) throws Exception {
            awaitAnswerWindow(message);
            sendImmediately(message);
        }

        void awaitAnswerWindow(String message) throws InterruptedException {
            if (message.startsWith("ANSWER:")) {
                Thread.sleep(Math.max(0, answerStart - System.currentTimeMillis() + 10));
            }
        }

        void sendImmediately(String message) throws Exception {
            socket.sendText(message, true).get(5, TimeUnit.SECONDS);
        }

        void closeGracefully() throws Exception {
            send("LEAVE");
            await("LEFT");
        }

        JsonNode nextMessage(String type) throws InterruptedException {
            JsonNode message = messages.poll(5, TimeUnit.SECONDS);
            while (message != null && !type.equals("PRESENCE") && message.path("type").asText().equals("PRESENCE")) {
                message = messages.poll(5, TimeUnit.SECONDS);
            }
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
