package bybjerrum.controller;

import bybjerrum.dao.QuestionHistoryDAO.Presentation;
import bybjerrum.dto.QuestionPresentationTiming;
import bybjerrum.dto.StartQuizRequestDTO;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizPhase;
import bybjerrum.entity.QuizSession;
import bybjerrum.entity.ScoringMode;
import bybjerrum.mapper.QuestionMapper;
import bybjerrum.service.QuizService;
import bybjerrum.service.QuizService.AnswerRejection;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.HttpResponseException;
import io.javalin.http.BadRequestResponse;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;
import jakarta.persistence.PersistenceException;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import static bybjerrum.service.QuizService.MULTIPLAYER_QUESTION_DURATION_MS;
import static bybjerrum.entity.QuizQuestionReceipt.MAX_ROUNDS;

@Slf4j
public class QuizWebSocketController {

    private static final String ROOM_CONNECTION = "quizRoomConnection";
    private static final String ROOM_CONNECTIONS = "quizRoomConnections";
    private static final String DELIVERED_QUESTION_IDS = "deliveredQuestionIds";
    private static final String PARTICIPANT_USER_ID = "participantUserId";
    private static final String CONNECTION_CHECK = "quizConnectionCheck";
    private static final String CONNECTION_ACTIVITY = "quizConnectionActivity";
    private static final int START_COUNTDOWN_SECONDS = 5;
    private static final int JOIN_TIMEOUT_SECONDS = 30;
    private static final int HOST_TIMEOUT_SECONDS = 30;
    private static final int ROOM_CLEANUP_INTERVAL_SECONDS = 5;
    private static final int SHUTDOWN_TIMEOUT_SECONDS = 2;
    private static final int PING_INTERVAL_SECONDS = 10;
    private static final int CONNECTION_CHECK_SECONDS = 25;
    private final Map<Integer, Set<WsContext>> rooms = new ConcurrentHashMap<>();
    private final Map<String, PendingJoin> pendingJoins = new ConcurrentHashMap<>();
    private final Map<Integer, Long> roomDeadlines = new ConcurrentHashMap<>();
    private final QuizService quizService;
    private final LongSupplier nanoClock;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("quiz-timer").factory());
    private final Map<Integer, QuestionTimer> questionTimers = new ConcurrentHashMap<>();
    private final Map<Integer, StartCountdown> startCountdowns = new ConcurrentHashMap<>();
    private final Set<Integer> leaderboardRooms = ConcurrentHashMap.newKeySet();
    private final Map<Integer, ReplayLobby> replayLobbies = new ConcurrentHashMap<>();

    private record RoomConnection(int sessionId, String participantToken, boolean host) {}
    private record PendingJoin(int sessionId, String username, Long userId, String avatarId, long issuedAtNanos) {}
    public record RoomJoin(int sessionId, String roomCode, String participantToken,
                           int numberOfQuestions, ScoringMode scoringMode) {
        public RoomJoin(QuizSession session, String participantToken) {
            this(session.getId(), session.getRoomCode(), participantToken, session.getNumberOfQuestions(),
                    session.getScoringMode() == null ? ScoringMode.CLASSIC : session.getScoringMode());
        }
    }
    private record QuestionTimer(long startedAtNanos, ScheduledFuture<?> task) {}
    private record Progress(int current, int total) {}
    private record ReplayPreviewRequest(String key, StartQuizRequestDTO settings) {}
    private enum NextAction { NEXT_QUESTION, SHOW_LEADERBOARD, SHOW_RESULT }

    private static class StartCountdown {
        private int secondsLeft = START_COUNTDOWN_SECONDS;
        private ScheduledFuture<?> timer;
    }

    private static class ReplayLobby {
        private boolean configuring = true;
        private final Set<String> pendingTokens = new HashSet<>();
    }

    public QuizWebSocketController(QuizService quizService) {
        this(quizService, System::nanoTime);
    }

    QuizWebSocketController(QuizService quizService, LongSupplier nanoClock) {
        this.quizService = quizService;
        this.nanoClock = nanoClock;
    }

    public void startMaintenance() {
        timer.scheduleWithFixedDelay(this::closeExpiredRooms, ROOM_CLEANUP_INTERVAL_SECONDS,
                ROOM_CLEANUP_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    public void stop() {
        timer.shutdownNow();
        try {
            if (!timer.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                log.warn("Quiz scheduler did not stop within the shutdown timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void awaitHost(int sessionId) {
        roomDeadlines.put(sessionId, nanoClock.getAsLong() + TimeUnit.SECONDS.toNanos(HOST_TIMEOUT_SECONDS));
    }

    private boolean roomClosing(int sessionId) {
        Long deadline = roomDeadlines.get(sessionId);
        return deadline != null && nanoClock.getAsLong() - deadline >= 0;
    }

    void closeExpiredRooms() {
        for (int sessionId : roomDeadlines.keySet()) {
            if (!roomClosing(sessionId)) continue;
            Set<WsContext> connections = rooms.computeIfAbsent(sessionId, id -> ConcurrentHashMap.newKeySet());
            synchronized (connections) {
                // Host authentication and expiration must check the same deadline under the room lock.
                if (rooms.get(sessionId) == connections && roomClosing(sessionId)) {
                    persistRoomClosure(sessionId);
                    if (connections.isEmpty()) rooms.remove(sessionId, connections);
                }
            }
        }
    }

    public RoomJoin prepareRoomJoin(String roomCode, String username) {
        return prepareRoomJoin(roomCode, username, null);
    }

    public RoomJoin prepareRoomJoin(String roomCode, String username, Long userId) {
        return prepareRoomJoin(roomCode, username, userId, null);
    }

    public RoomJoin prepareRoomJoin(String roomCode, String username, Long userId, String avatarId) {
        QuizSession session = quizService.requireJoinableRoom(roomCode, username, userId);
        String participantToken = UUID.randomUUID().toString();
        pendingJoins.put(participantToken, new PendingJoin(session.getId(), username, userId, avatarId, nanoClock.getAsLong()));
        timer.schedule(() -> pendingJoins.remove(participantToken), JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        return new RoomJoin(session, participantToken);
    }

    public List<String> getRoomParticipants(int sessionId, String participantToken) {
        Set<WsContext> connections = rooms.getOrDefault(sessionId, Set.of());
        synchronized (connections) {
            return quizService.getRoomParticipants(sessionId, participantToken, connectedTokens(connections));
        }
    }

    private Set<String> connectedTokens(Set<WsContext> connections) {
        return connections.stream()
                .filter(connection -> connection.session.isOpen())
                .map(connection -> ((RoomConnection) connection.attribute(ROOM_CONNECTION)).participantToken())
                .collect(Collectors.toSet());
    }

    public void register(WsConfig ws) {
        ws.onConnect(ctx -> ctx.session.setIdleTimeout(Duration.ofSeconds(5)));
        ws.onPing(this::recordConnectionActivity);
        ws.onPong(this::recordConnectionActivity);
        ws.onBinaryMessage(this::recordConnectionActivity);

        ws.onMessage(ctx -> {
            long receivedAtNanos = System.nanoTime();
            recordConnectionActivity(ctx);
            RoomConnection member = ctx.attribute(ROOM_CONNECTION);
            if (member == null) {
                authenticate(ctx, ctx.message());
                return;
            }

            Set<WsContext> connections = ctx.attribute(ROOM_CONNECTIONS);
            // The final answer, timer and host commands share the same room state.
            synchronized (connections) {
                if (!connections.contains(ctx)) {
                    ctx.closeSession(1008, "Room access denied");
                    return;
                }
                handleCommand(ctx, ctx.attribute(ROOM_CONNECTION), connections, ctx.message(), receivedAtNanos);
            }
        });

        ws.onClose(ctx -> {
            RoomConnection member = ctx.attribute(ROOM_CONNECTION);
            if (member == null) return;

            Set<WsContext> connections = ctx.attribute(ROOM_CONNECTIONS);
            synchronized (connections) {
                RoomConnection currentMember = ctx.attribute(ROOM_CONNECTION);
                ScheduledFuture<?> check = ctx.attribute(CONNECTION_CHECK);
                if (check != null) check.cancel(false);
                if (connections.contains(ctx) && connections.remove(ctx) && connections.stream()
                        .noneMatch(connection -> currentMember.equals(connection.attribute(ROOM_CONNECTION)))) {
                    try {
                        leaveQuiz(currentMember, connections);
                    } catch (PersistenceException e) {
                        abortRoom(currentMember.sessionId(), connections, e);
                    }
                }
            }
        });
    }

    private void authenticate(WsContext ctx, String message) {
        if (!message.startsWith("AUTH:")) {
            ctx.closeSession(1008, "Room access denied");
            return;
        }

        String participantToken = message.substring("AUTH:".length());
        PendingJoin pending = pendingJoins.get(participantToken);
        int sessionId;
        try {
            sessionId = Integer.parseInt(ctx.pathParam("sessionId"));
            // Check membership before creating room state for the connection.
            if (pending == null) {
                quizService.requireRoomParticipant(sessionId, participantToken);
            } else if (pending.sessionId() != sessionId) {
                ctx.closeSession(1008, "Room access denied");
                return;
            }
        } catch (HttpResponseException | NumberFormatException e) {
            ctx.closeSession(1008, "Room access denied");
            return;
        }

        while (true) {
            Set<WsContext> connections = rooms.computeIfAbsent(sessionId, id -> ConcurrentHashMap.newKeySet());
            synchronized (connections) {
                if (rooms.get(sessionId) != connections) continue;
                try {
                    registerConnection(ctx, sessionId, participantToken, pending, connections);
                } catch (PersistenceException e) {
                    if (!connections.contains(ctx)) ctx.closeSession(1011, "Quiz interrupted");
                    abortRoom(sessionId, connections, e);
                } finally {
                    if (connections.isEmpty()) rooms.remove(sessionId, connections);
                }
                return;
            }
        }
    }

    private void registerConnection(WsContext ctx, int sessionId, String participantToken, PendingJoin pending,
                                    Set<WsContext> connections) {
        if (roomClosing(sessionId) || !ctx.session.isOpen()) {
            ctx.closeSession(1008, "Room access denied");
            return;
        }
        // Check again under the room lock in case the participant left while waiting.
        boolean host = false;
        try {
            ContestantQuizSession player;
            if (pending != null) {
                if (!hasOpenHost(connections) || !pendingJoins.remove(participantToken, pending)
                        || nanoClock.getAsLong() - pending.issuedAtNanos() >= TimeUnit.SECONDS.toNanos(JOIN_TIMEOUT_SECONDS)) {
                    ctx.closeSession(1008, "Room access denied");
                    return;
                }
                player = quizService.joinMultiplayerRoom(sessionId, pending.username(), participantToken, pending.userId(), pending.avatarId());
            } else {
                player = quizService.requireRoomParticipant(sessionId, participantToken);
                if (player.getQuizSession().getPhase() != QuizPhase.LOBBY) {
                    ctx.closeSession(1008, "Room access denied");
                    return;
                }
                host = player.getContestant().getId() == player.getQuizSession().getHostContestantId();
                if (!host && !hasOpenHost(connections)) {
                    ctx.closeSession(1008, "Room access denied");
                    return;
                }
                var member = new RoomConnection(sessionId, participantToken, host);
                if (connections.stream().anyMatch(connection -> member.equals(connection.attribute(ROOM_CONNECTION)))) {
                    ctx.closeSession(1008, player.getUser() == null ? "Room access denied" : QuizService.ACCOUNT_ALREADY_IN_ROOM);
                    return;
                }
            }
            ctx.attribute(ROOM_CONNECTIONS, connections);
            ctx.attribute(ROOM_CONNECTION, new RoomConnection(sessionId, participantToken, host));
            if (player.getUser() != null) ctx.attribute(PARTICIPANT_USER_ID, player.getUser().getId());
            ctx.attribute(DELIVERED_QUESTION_IDS, new long[MAX_ROUNDS]);
        } catch (HttpResponseException e) {
            ctx.closeSession(1008, QuizService.ACCOUNT_ALREADY_IN_ROOM.equals(e.getDetails().get("code"))
                    ? QuizService.ACCOUNT_ALREADY_IN_ROOM : "Room access denied");
            return;
        }
        connections.add(ctx);
        if (!ctx.session.isOpen()) {
            connections.remove(ctx);
            leaveQuiz(ctx.attribute(ROOM_CONNECTION), connections);
            return;
        }
        if (host) roomDeadlines.remove(sessionId);
        watchConnection(ctx);
        ReplayLobby replay = replayLobbies.get(sessionId);
        if (replay != null) {
            ctx.send(message("READY", replayStatus(sessionId, connections, replay)));
            broadcastReplayLobby(sessionId, connections, replay);
        } else {
            var lobby = quizService.getLobbyStatus(sessionId, connectedTokens(connections));
            ctx.send(message("READY", lobby));
            broadcast(sessionId, message("PARTICIPANTS_UPDATED", lobby), ctx);
        }
    }

    private boolean hasOpenHost(Set<WsContext> connections) {
        return connections.stream().anyMatch(connection -> connection.session.isOpen()
                && ((RoomConnection) connection.attribute(ROOM_CONNECTION)).host());
    }

    private void recordConnectionActivity(WsContext ctx) {
        AtomicBoolean activity = ctx.attribute(CONNECTION_ACTIVITY);
        if (activity != null) activity.set(true);
    }

    private void watchConnection(WsContext ctx) {
        // Jetty's idle timeout also counts writes. Only incoming messages count here.
        var activity = new AtomicBoolean();
        ctx.attribute(CONNECTION_ACTIVITY, activity);
        ctx.session.setIdleTimeout(Duration.ZERO);
        ctx.enableAutomaticPings(PING_INTERVAL_SECONDS, TimeUnit.SECONDS);
        ctx.attribute(CONNECTION_CHECK, timer.scheduleWithFixedDelay(() -> {
            if (!activity.getAndSet(false)) {
                ctx.session.disconnect();
            }
        }, CONNECTION_CHECK_SECONDS, CONNECTION_CHECK_SECONDS, TimeUnit.SECONDS));
    }

    private void handleCommand(WsContext ctx, RoomConnection member, Set<WsContext> connections,
                               String message, long receivedAtNanos) {
        int sessionId = member.sessionId();
        String participantToken = member.participantToken();
        try {
            if (message.equals("CLOCK")) {
                ctx.send(message("CLOCK", Map.of("serverTime", System.currentTimeMillis())));
            } else if (message.startsWith("PRESENTED:")) {
                acknowledgePresentation(ctx, member, message.substring("PRESENTED:".length()));
            } else if (startCountdowns.containsKey(sessionId)) {
                sendError(ctx, "Quiz countdown is active");
            } else if (message.equals("REPLAY")) {
                replayQuiz(member, connections);
            } else if (message.equals("REPLAY_ACCEPT") || message.equals("REPLAY_DECLINE")) {
                answerReplayInvitation(ctx, member, connections, message.equals("REPLAY_ACCEPT"));
            } else if (message.startsWith("REPLAY_PREVIEW:")) {
                previewReplay(ctx, member, message.substring("REPLAY_PREVIEW:".length()));
            } else if (message.startsWith("REPLAY_CONFIGURE:")) {
                configureReplay(member, connections, message.substring("REPLAY_CONFIGURE:".length()));
            } else if (message.equals("START")) {
                startQuiz(ctx, member, connections, false);
            } else if (message.equals("START_WITHOUT_PENDING")) {
                startQuiz(ctx, member, connections, true);
            } else if (message.equals("NEXT") || message.equals("CONTINUE")) {
                advanceMultiplayerQuiz(member, connections, message.equals("CONTINUE"));
            } else if (message.startsWith("ANSWER:")) {
                long answerId;
                try {
                    answerId = Long.parseLong(message.substring("ANSWER:".length()));
                } catch (NumberFormatException e) {
                    throw AnswerRejection.INVALID_ANSWER_ID.response();
                }
                QuestionTimer questionTimer = questionTimers.get(sessionId);
                if (questionTimer == null) {
                    throw AnswerRejection.QUESTION_NOT_ACTIVE.response();
                }
                long elapsedNanos = receivedAtNanos - questionTimer.startedAtNanos();
                if (elapsedNanos < 0) {
                    throw AnswerRejection.QUESTION_NOT_STARTED.response();
                }
                if (elapsedNanos > TimeUnit.MILLISECONDS.toNanos(MULTIPLAYER_QUESTION_DURATION_MS)) {
                    throw AnswerRejection.QUESTION_DEADLINE_PASSED.response();
                }
                quizService.submitMultiplayerAnswer(sessionId, participantToken, answerId,
                        TimeUnit.NANOSECONDS.toMillis(elapsedNanos));
                ctx.send(message("ANSWER_RECEIVED"));
                if (quizService.haveAllParticipantsAnswered(sessionId)) {
                    finishAndBroadcastQuestion(sessionId);
                }
            } else {
                sendError(ctx, "Unknown command");
            }
        } catch (HttpResponseException e) {
            if (message.startsWith("ANSWER:") && e.getDetails().get("code") instanceof String code) {
                ctx.send(message("ERROR", Map.of("message", e.getMessage(), "code", code)));
            } else {
                sendError(ctx, e.getMessage());
            }
        } catch (PersistenceException e) {
            abortRoom(sessionId, connections, e);
        }
    }

    private void abortRoom(int sessionId, Set<WsContext> connections, PersistenceException failure) {
        log.warn("Aborting quiz {} after a database error ({})", sessionId, failure.getClass().getSimpleName());
        stopCountdown(sessionId);
        cancelQuestionTimer(sessionId);
        leaderboardRooms.remove(sessionId);
        replayLobbies.remove(sessionId);
        roomDeadlines.put(sessionId, nanoClock.getAsLong());
        var players = List.copyOf(connections);
        connections.clear();
        for (WsContext connection : players) {
            if (connection.session.isOpen()) connection.closeSession(1011, "Quiz interrupted");
        }
        persistRoomClosure(sessionId);
        rooms.remove(sessionId, connections);
    }

    private void persistRoomClosure(int sessionId) {
        try {
            quizService.abortMultiplayerQuiz(sessionId);
            roomDeadlines.remove(sessionId);
        } catch (PersistenceException e) {
            log.warn("Could not persist the interruption of quiz {} ({})", sessionId, e.getClass().getSimpleName());
        }
    }

    private void sendError(WsContext ctx, String reason) {
        ctx.send(message("ERROR", Map.of("message", reason)));
    }

    private void acknowledgePresentation(WsContext ctx, RoomConnection member, String roundText) {
        int round;
        try {
            round = Integer.parseInt(roundText);
        } catch (NumberFormatException e) {
            throw new BadRequestResponse("Ugyldig runde.");
        }
        long[] delivered = ctx.attribute(DELIVERED_QUESTION_IDS);
        if (round < 1 || round > delivered.length || delivered[round - 1] == 0) {
            throw new BadRequestResponse("Ugyldig runde.");
        }
        Long userId = ctx.attribute(PARTICIPANT_USER_ID);
        if (userId != null) {
            quizService.acknowledgeMultiplayerPresentation(new Presentation(
                    member.sessionId(), userId, round, delivered[round - 1]));
        }
    }

    private void replayQuiz(RoomConnection member, Set<WsContext> connections) {
        if (!member.host()) throw new BadRequestResponse("Kun værten kan starte en ny quiz.");
        int previousId = member.sessionId();
        var next = quizService.replayRoom(previousId, member.participantToken(), connectedTokens(connections));
        int sessionId = next.sessionId();
        var replay = new ReplayLobby();
        for (WsContext connection : List.copyOf(connections)) {
            RoomConnection previous = connection.attribute(ROOM_CONNECTION);
            var player = next.players().get(previous.participantToken());
            if (player == null) {
                connections.remove(connection);
                continue;
            }
            connection.attribute(ROOM_CONNECTION, new RoomConnection(sessionId, player.participantToken(), previous.host()));
            connection.attribute(DELIVERED_QUESTION_IDS, new long[MAX_ROUNDS]);
            if (player.userId() == null) connection.attributeMap().remove(PARTICIPANT_USER_ID);
            else connection.attribute(PARTICIPANT_USER_ID, player.userId());
            if (!previous.host()) replay.pendingTokens.add(player.participantToken());
        }
        replayLobbies.put(sessionId, replay);
        rooms.put(sessionId, connections);
        rooms.remove(previousId, connections);
        broadcast(sessionId, null, connection -> {
            RoomConnection current = connection.attribute(ROOM_CONNECTION);
            return message(current.host() ? "REPLAY_CONFIGURATION" : "REPLAY_INVITATION");
        });
    }

    private QuizService.ReplayLobbyStatus replayStatus(int sessionId, Set<WsContext> connections, ReplayLobby replay) {
        return quizService.getReplayLobbyStatus(sessionId, connectedTokens(connections), replay.pendingTokens, replay.configuring);
    }

    private void broadcastReplayLobby(int sessionId, Set<WsContext> connections, ReplayLobby replay) {
        String lobbyMessage = message("REPLAY_LOBBY", replayStatus(sessionId, connections, replay));
        for (WsContext connection : connections) {
            RoomConnection player = connection.attribute(ROOM_CONNECTION);
            if (connection.session.isOpen() && !replay.pendingTokens.contains(player.participantToken())
                    && !(player.host() && replay.configuring)) {
                try {
                    connection.send(lobbyMessage);
                } catch (Exception e) {
                    log.debug("Could not send quiz message to WebSocket {}", connection.sessionId(), e);
                }
            }
        }
    }

    private void answerReplayInvitation(WsContext ctx, RoomConnection member, Set<WsContext> connections, boolean accepted) {
        int sessionId = member.sessionId();
        ReplayLobby replay = replayLobbies.get(sessionId);
        if (replay == null || !replay.pendingTokens.remove(member.participantToken())) {
            throw new BadRequestResponse("Invitationen er ikke længere aktiv.");
        }
        if (accepted) {
            broadcastReplayLobby(sessionId, connections, replay);
        } else {
            connections.remove(ctx);
            leaveQuiz(member, connections);
            ctx.send(message("REPLAY_DECLINED"));
            ctx.closeSession(1000, "Invitation declined");
        }
    }

    private ReplayLobby requireConfiguringReplay(RoomConnection member) {
        ReplayLobby replay = replayLobbies.get(member.sessionId());
        if (!member.host() || replay == null || !replay.configuring) {
            throw new BadRequestResponse("Quizzen kan ikke konfigureres.");
        }
        return replay;
    }

    private <T> T readReplayRequest(String body, Class<T> type) {
        try {
            return java.util.Objects.requireNonNull(objectMapper.readValue(body, type));
        } catch (Exception e) {
            throw new BadRequestResponse("Ugyldig quizopsætning.");
        }
    }

    private void previewReplay(WsContext ctx, RoomConnection member, String body) {
        requireConfiguringReplay(member);
        var request = readReplayRequest(body, ReplayPreviewRequest.class);
        if (request.key() == null || request.settings() == null) throw new BadRequestResponse("Ugyldig quizopsætning.");
        var preview = quizService.previewReplay(member.sessionId(), member.participantToken(), request.settings());
        ctx.send(message("REPLAY_PREVIEW", Map.of("key", request.key(), "preview", preview)));
    }

    private void configureReplay(RoomConnection member, Set<WsContext> connections, String body) {
        ReplayLobby replay = requireConfiguringReplay(member);
        quizService.configureReplay(member.sessionId(), member.participantToken(), readReplayRequest(body, StartQuizRequestDTO.class));
        replay.configuring = false;
        broadcastReplayLobby(member.sessionId(), connections, replay);
    }

    private void startQuiz(WsContext ctx, RoomConnection member, Set<WsContext> connections, boolean skipPending) {
        int sessionId = member.sessionId();
        ReplayLobby replay = replayLobbies.get(sessionId);
        Set<String> ready = connectedTokens(connections);
        if (replay != null) {
            if (!member.host()) throw new BadRequestResponse("Kun værten kan starte quizzen.");
            var status = replayStatus(sessionId, connections, replay);
            if (!status.canStart()) throw new BadRequestResponse("Der skal være mindst 2 spillere klar.");
            if (!skipPending && !status.pendingNames().isEmpty()) {
                ctx.send(message("REPLAY_START_CONFIRM", Map.of("names", status.pendingNames())));
                return;
            }
            ready.removeAll(replay.pendingTokens);
        } else if (skipPending) {
            throw new BadRequestResponse("Der er ingen invitationer at afvente.");
        }
        QuizSession quiz;
        try {
            quiz = quizService.startMultiplayerQuiz(sessionId, member.participantToken(), ready);
        } catch (HttpResponseException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("Could not start quiz {}", member.sessionId(), e);
            sendError(ctx, "Quizzen kunne ikke startes. Prøv igen.");
            return;
        }
        if (replay != null) {
            for (WsContext connection : List.copyOf(connections)) {
                RoomConnection player = connection.attribute(ROOM_CONNECTION);
                if (!ready.contains(player.participantToken())) {
                    connections.remove(connection);
                    if (connection.session.isOpen()) {
                        connection.send(message("REPLAY_EXCLUDED"));
                        connection.closeSession(1000, "Invitation expired at start");
                    }
                }
            }
            replayLobbies.remove(sessionId);
        }
        startCountdown(sessionId, connections, quiz.getQuestions().getFirst(), quiz.getNumberOfQuestions(), quiz.getScoringMode());
    }

    private void advanceMultiplayerQuiz(RoomConnection member, Set<WsContext> connections, boolean continueFromLeaderboard) {
        int sessionId = member.sessionId();
        QuizSession session = quizService.requireMultiplayerResult(sessionId, member.participantToken());
        int completed = session.getCurrentQuestionIndex() + 1;
        boolean showingLeaderboard = leaderboardRooms.contains(sessionId);
        if (showingLeaderboard != continueFromLeaderboard) {
            throw new BadRequestResponse("Use the current quiz screen to continue");
        }

        if (!showingLeaderboard && nextAction(completed, session.getNumberOfQuestions()) == NextAction.SHOW_LEADERBOARD) {
            leaderboardRooms.add(sessionId);
            broadcast(sessionId, leaderboardMessage(session));
            return;
        }

        Question question = quizService.nextMultiplayerQuestion(sessionId, member.participantToken());
        leaderboardRooms.remove(sessionId);
        if (question == null) {
            broadcast(sessionId, message("QUIZ_FINISHED", Map.of("rows", quizService.getMultiplayerStandings(sessionId))));
        } else {
            sendQuestion(sessionId, question, new Progress(completed + 1, session.getNumberOfQuestions()), session.getScoringMode());
        }
    }

    private NextAction nextAction(int completed, int total) {
        if (completed == total) return NextAction.SHOW_RESULT;
        if (completed % 5 == 0) return NextAction.SHOW_LEADERBOARD;
        return NextAction.NEXT_QUESTION;
    }

    private String leaderboardMessage(QuizSession session) {
        return message("LEADERBOARD", Map.of(
                "progress", new Progress(session.getCurrentQuestionIndex() + 1, session.getNumberOfQuestions()),
                "rows", quizService.getMultiplayerStandings(session.getId())));
    }

    private void leaveQuiz(RoomConnection member, Set<WsContext> connections) {
        int sessionId = member.sessionId();
        ReplayLobby replay = replayLobbies.get(sessionId);
        if (replay != null) replay.pendingTokens.remove(member.participantToken());
        var outcome = quizService.leaveMultiplayerQuiz(sessionId, member.participantToken());

        if (outcome == QuizService.LeaveOutcome.HOST_LEFT || outcome == QuizService.LeaveOutcome.NOT_ENOUGH_PLAYERS) {
            roomDeadlines.remove(sessionId);
            stopCountdown(sessionId);
            leaderboardRooms.remove(sessionId);
            cancelQuestionTimer(sessionId);
            replayLobbies.remove(sessionId);
            broadcast(sessionId, message(outcome.name()));
        } else if (outcome == QuizService.LeaveOutcome.PARTICIPANT_LEFT) {
            if (replay != null) {
                broadcastReplayLobby(sessionId, connections, replay);
                return;
            }
            broadcast(sessionId, message("PARTICIPANTS_UPDATED",
                    quizService.getLobbyStatus(sessionId, connectedTokens(connections))));
            if (leaderboardRooms.contains(sessionId)) {
                broadcast(sessionId, leaderboardMessage(quizService.getQuizSession(sessionId)));
            } else if (!startCountdowns.containsKey(sessionId)
                    && quizService.getQuizSession(sessionId).getPhase() == QuizPhase.QUESTION
                    && quizService.haveAllParticipantsAnswered(sessionId)) {
                finishAndBroadcastQuestion(sessionId);
            }
        }
        if (outcome != QuizService.LeaveOutcome.PARTICIPANT_LEFT && connections.isEmpty()) {
            rooms.remove(sessionId);
        }
    }

    private void startCountdown(int sessionId, Set<WsContext> connections, Question firstQuestion, int totalQuestions,
                                ScoringMode scoringMode) {
        StartCountdown countdown = new StartCountdown();
        startCountdowns.put(sessionId, countdown);
        broadcast(sessionId, countdownMessage(countdown.secondsLeft));
        countdown.timer = timer.scheduleAtFixedRate(() -> {
            synchronized (connections) {
                if (!startCountdowns.containsKey(sessionId)) return;
                if (--countdown.secondsLeft > 0) {
                    broadcast(sessionId, countdownMessage(countdown.secondsLeft));
                } else {
                    stopCountdown(sessionId);
                    sendQuestion(sessionId, firstQuestion, new Progress(1, totalQuestions), scoringMode);
                }
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private String countdownMessage(int seconds) {
        return message("COUNTDOWN", Map.of("seconds", seconds));
    }

    private String message(String type) {
        return message(type, Map.of());
    }

    private String message(String type, Object data) {
        return objectMapper.valueToTree(Map.of("type", type, "data", data)).toString();
    }

    private void stopCountdown(int sessionId) {
        StartCountdown countdown = startCountdowns.remove(sessionId);
        if (countdown != null) countdown.timer.cancel(false);
    }

    private void broadcast(int sessionId, String message) {
        broadcast(sessionId, message, null);
    }

    private void broadcast(int sessionId, String message, WsContext excluded) {
        broadcast(sessionId, excluded, connection -> message);
    }

    private void broadcast(int sessionId, WsContext excluded, Function<WsContext, String> message) {
        Set<WsContext> connections = rooms.get(sessionId);

        if (connections != null) {
            synchronized (connections) {
                for (WsContext connection : connections) {
                    if (connection == excluded || !connection.session.isOpen()) continue;
                    try {
                        connection.send(message.apply(connection));
                    } catch (Exception e) {
                        log.debug("Could not send quiz message to WebSocket {}", connection.sessionId(), e);
                    }
                }
            }
        }
    }

    // Ends a question after 30 seconds, but only if the quiz
    // is still on the same question.
    private void startQuestionTimer(int sessionId, int questionIndex, long startedAtNanos) {
        Set<WsContext> connections = rooms.get(sessionId);
        long remainingNanos = TimeUnit.MILLISECONDS.toNanos(MULTIPLAYER_QUESTION_DURATION_MS)
                - (System.nanoTime() - startedAtNanos);
        ScheduledFuture<?> task = timer.schedule(() -> {
            synchronized (connections) {
                QuestionTimer current = questionTimers.get(sessionId);
                if (current == null || current.startedAtNanos() != startedAtNanos) return;
                try {
                    var feedback = quizService.finishMultiplayerQuestionOnTimeout(sessionId, questionIndex);
                    cancelQuestionTimer(sessionId);
                    if (feedback != null) broadcastQuestionFeedback(sessionId, feedback);
                } catch (PersistenceException e) {
                    abortRoom(sessionId, connections, e);
                }
            }
        }, Math.max(0, remainingNanos), TimeUnit.NANOSECONDS);
        questionTimers.put(sessionId, new QuestionTimer(startedAtNanos, task));
    }

    private void cancelQuestionTimer(int sessionId) {
        QuestionTimer scheduled = questionTimers.remove(sessionId);
        if (scheduled != null) {
            scheduled.task().cancel(false);
        }
    }

    private void finishAndBroadcastQuestion(int sessionId) {

        var feedback = quizService.finishMultiplayerQuestion(sessionId);
        cancelQuestionTimer(sessionId);
        broadcastQuestionFeedback(sessionId, feedback);
    }

    private void broadcastQuestionFeedback(int sessionId, QuizService.RoundFeedback feedback) {
        NextAction action = nextAction(feedback.current(), feedback.total());
        broadcast(sessionId, null, connection -> {
            RoomConnection member = connection.attribute(ROOM_CONNECTION);
            return message("FEEDBACK", Map.of(
                    "correct", feedback.correctTokens().contains(member.participantToken()),
                    "correctAnswerId", feedback.correctAnswerId(),
                    "opponentAnswers", feedback.playerAnswers().entrySet().stream()
                            .filter(entry -> !entry.getKey().equals(member.participantToken()))
                            .map(Map.Entry::getValue).toList(),
                    "nextAction", action));
        });
    }

    private void sendQuestion(int sessionId, Question question, Progress progress, ScoringMode scoringMode) {
        var questionView = QuestionMapper.toCurrentQuestionDTO(question, sessionId, progress.current() - 1);
        var presentation = scoringMode == ScoringMode.SPEED_BONUS
                ? QuestionPresentationTiming.forQuestion(questionView) : null;
        long presentationDuration = presentation == null ? 0 : presentation.duration();
        long serverTime = System.currentTimeMillis();
        long startedAtNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(presentationDuration);
        long answerStart = serverTime + presentationDuration;
        long deadline = answerStart + MULTIPLAYER_QUESTION_DURATION_MS;
        startQuestionTimer(sessionId, progress.current() - 1, startedAtNanos);
        Map<String, Object> data = new HashMap<>(Map.of(
                "question", questionView, "progress", progress, "serverTime", serverTime,
                "answerStart", answerStart, "deadline", deadline));
        if (presentation != null) data.put("presentation", presentation);
        String questionMessage = message("QUESTION", data);
        broadcast(sessionId, null, connection -> {
            long[] delivered = connection.attribute(DELIVERED_QUESTION_IDS);
            delivered[progress.current() - 1] = question.getId();
            return questionMessage;
        });
    }

}
