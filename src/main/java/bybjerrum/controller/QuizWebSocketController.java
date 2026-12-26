package bybjerrum.controller;

import bybjerrum.dao.QuestionHistoryDAO.Presentation;
import bybjerrum.dto.QuestionPresentationTiming;
import bybjerrum.dto.StartQuizRequestDTO;
import bybjerrum.dto.TeamSetupDTO;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizPhase;
import bybjerrum.entity.QuizSession;
import bybjerrum.mapper.QuestionMapper;
import bybjerrum.service.QuizService;
import bybjerrum.service.QuizService.AnswerRejection;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.javalin.http.HttpResponseException;
import io.javalin.http.BadRequestResponse;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;
import jakarta.persistence.PersistenceException;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import static bybjerrum.service.QuizService.QUESTION_DURATION_MS;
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
    private static final int PING_INTERVAL_SECONDS = 5;
    private static final int CONNECTION_CHECK_SECONDS = 2;
    private static final int CONNECTION_TIMEOUT_SECONDS = 15;
    private static final int RECONNECT_SECONDS = 60;
    private final Map<Integer, Set<WsContext>> rooms = new ConcurrentHashMap<>();
    private final Map<String, PendingJoin> pendingJoins = new ConcurrentHashMap<>();
    private final Map<Integer, Long> roomDeadlines = new ConcurrentHashMap<>();
    private final QuizService quizService;
    private final LongSupplier nanoClock;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final ObjectMapper TEAM_SETUP_MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("quiz-timer").factory());
    private final Map<Integer, QuestionTimer> questionTimers = new ConcurrentHashMap<>();
    private final Map<Integer, StartCountdown> startCountdowns = new ConcurrentHashMap<>();
    private final Set<Integer> leaderboardRooms = ConcurrentHashMap.newKeySet();
    private final Map<Integer, ReplayLobby> replayLobbies = new ConcurrentHashMap<>();
    private final Map<Integer, RoomPresence> roomPresence = new ConcurrentHashMap<>();
    private final Map<String, ResumeAlias> resumeAliases = new ConcurrentHashMap<>();
    private final List<String> allowedOrigins;

    private record RoomConnection(int sessionId, String participantToken, boolean host) {}
    private record PendingJoin(int sessionId, String username, Long userId, String avatarId, long issuedAtNanos) {}
    public record RoomJoin(int sessionId, String roomCode, String participantToken,
                           int numberOfQuestions, @JsonInclude(JsonInclude.Include.NON_NULL) Integer teamCount) {
        public RoomJoin(QuizSession session, String participantToken) {
            this(session.getId(), session.getRoomCode(), participantToken, session.getNumberOfQuestions(), session.getTeamCount());
        }
    }
    private record QuestionTimer(long startedAtNanos, ScheduledFuture<?> task) {}
    private record Progress(int current, int total) {}
    private record ReplayPreviewRequest(String key, StartQuizRequestDTO settings) {}
    private record ResumeAlias(int previousId, int sessionId, String token) {}
    private record ResumeAttempts(long startedAt, int count) {}
    private record PresenceInfo(long serverTime, Long hostDeadline, List<String> disconnectedNames,
                                boolean soloChoice) {}
    private enum NextAction { NEXT_QUESTION, SHOW_LEADERBOARD, SHOW_RESULT }

    private static class StartCountdown {
        private int secondsLeft = START_COUNTDOWN_SECONDS;
        private ScheduledFuture<?> timer;
    }

    private static class ReplayLobby {
        private boolean configuring = true;
        private final Set<String> pendingTokens = new HashSet<>();
        private final Map<Integer, Integer> previousTeams = new HashMap<>();
        private List<QuizService.Standing> previousRows;
    }

    // Accessed only under the existing room connection lock, even while all sockets are absent.
    private static class RoomPresence {
        private Map<String, QuizService.Team> teams = Map.of();
        private final Map<String, Long> disconnected = new HashMap<>();
        private final Set<String> formerHosts = new HashSet<>();
        private final Map<String, ResumeAttempts> attempts = new HashMap<>();
        private Map<String, Object> question;
        private QuizService.RoundFeedback feedback;
        private List<QuizService.Standing> finalRows;
        private boolean soloAccepted;
    }

    public QuizWebSocketController(QuizService quizService) {
        this(quizService, System::nanoTime, List.of());
    }

    public QuizWebSocketController(QuizService quizService, List<String> allowedOrigins) {
        this(quizService, System::nanoTime, allowedOrigins);
    }

    QuizWebSocketController(QuizService quizService, LongSupplier nanoClock) {
        this(quizService, nanoClock, List.of());
    }

    QuizWebSocketController(QuizService quizService, LongSupplier nanoClock, List<String> allowedOrigins) {
        this.quizService = quizService;
        this.nanoClock = nanoClock;
        this.allowedOrigins = List.copyOf(allowedOrigins);
    }

    public void startMaintenance() {
        timer.scheduleWithFixedDelay(this::closeExpiredRooms, ROOM_CLEANUP_INTERVAL_SECONDS,
                ROOM_CLEANUP_INTERVAL_SECONDS, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(this::expireDisconnectedPlayers, 1, 1, TimeUnit.SECONDS);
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
        ws.onConnect(ctx -> {
            String origin = ctx.header("Origin");
            if (origin != null && !allowedOrigins.contains(origin)) {
                ctx.closeSession(1008, "Room access denied");
                return;
            }
            ctx.session.setIdleTimeout(Duration.ofSeconds(5));
        });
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
                        disconnectPlayer(currentMember, connections);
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

        String suppliedToken = message.substring("AUTH:".length());
        try {
            if (!UUID.fromString(suppliedToken).toString().equals(suppliedToken)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            ctx.closeSession(1008, "Room access denied");
            return;
        }
        int requestedId;
        try {
            requestedId = Integer.parseInt(ctx.pathParam("sessionId"));
        } catch (NumberFormatException e) {
            ctx.closeSession(1008, "Room access denied");
            return;
        }

        while (true) {
            ResumeAlias alias = resumeAliases.get(suppliedToken);
            boolean redirected = alias != null && alias.previousId() == requestedId;
            int sessionId = redirected ? alias.sessionId() : requestedId;
            String participantToken = redirected ? alias.token() : suppliedToken;
            PendingJoin pending = pendingJoins.get(participantToken);
            try {
                if (pending == null) quizService.requireRoomParticipant(sessionId, participantToken);
                else if (pending.sessionId() != sessionId) throw new BadRequestResponse("Room access denied");
            } catch (HttpResponseException e) {
                ctx.closeSession(1008, "Room access denied");
                return;
            }
            Set<WsContext> connections = rooms.computeIfAbsent(sessionId, id -> ConcurrentHashMap.newKeySet());
            synchronized (connections) {
                if (rooms.get(sessionId) != connections) continue;
                if (!java.util.Objects.equals(resumeAliases.get(suppliedToken), alias)) {
                    if (connections.isEmpty() && !roomPresence.containsKey(sessionId)) rooms.remove(sessionId, connections);
                    continue;
                }
                try {
                    registerConnection(ctx, sessionId, participantToken, pending, connections);
                } catch (PersistenceException e) {
                    if (!connections.contains(ctx)) ctx.closeSession(1011, "Quiz interrupted");
                    abortRoom(sessionId, connections, e);
                } finally {
                    if (connections.isEmpty() && !roomPresence.containsKey(sessionId)) rooms.remove(sessionId, connections);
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
        boolean resuming = false;
        RoomPresence presence = roomPresence.get(sessionId);
        if (presence != null) {
            expirePlayers(sessionId, connections, presence);
            if (rooms.get(sessionId) != connections) {
                ctx.closeSession(1008, "Room access denied");
                return;
            }
        }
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
                host = player.getContestant().getId() == player.getQuizSession().getHostContestantId();
                WsContext previous = connectionFor(connections, participantToken);
                boolean reserved = presence != null && presence.disconnected.containsKey(participantToken);
                boolean formerHost = presence != null && presence.formerHosts.contains(participantToken) && !host
                        && player.getQuizSession().getPhase() != QuizPhase.FINISHED;
                resuming = previous != null || reserved || formerHost;
                boolean firstHost = host && player.getQuizSession().getPhase() == QuizPhase.LOBBY
                        && roomDeadlines.containsKey(sessionId) && presence == null;
                if (!resuming && !firstHost) {
                    ctx.closeSession(1008, "Room access denied");
                    return;
                }
                if (resuming && !allowResume(presence, participantToken)) {
                    ctx.closeSession(1013, "Try again later");
                    return;
                }
                if (previous != null) {
                    connections.remove(previous);
                    stopWatching(previous);
                    previous.closeSession(4001, "CONNECTION_REPLACED");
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
        presence = roomPresence.computeIfAbsent(sessionId, id -> new RoomPresence());
        presence.disconnected.remove(participantToken);
        presence.formerHosts.remove(participantToken);
        connections.add(ctx);
        if (!ctx.session.isOpen()) {
            connections.remove(ctx);
            disconnectPlayer(ctx.attribute(ROOM_CONNECTION), connections);
            return;
        }
        if (host) roomDeadlines.remove(sessionId);
        watchConnection(ctx);
        String newHost = ensureHost(sessionId, connections, presence);
        if (activeTokens(connections, presence).size() > 1) presence.soloAccepted = false;
        if (resuming) {
            sendState(ctx);
            updateLobby(sessionId, connections);
            if (leaderboardRooms.contains(sessionId)) broadcast(sessionId, leaderboardMessage(quizService.getQuizSession(sessionId)));
            broadcastPresence(sessionId, newHost);
            return;
        }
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
        AtomicLong activity = ctx.attribute(CONNECTION_ACTIVITY);
        if (activity != null) activity.set(System.nanoTime());
    }

    private void watchConnection(WsContext ctx) {
        // Jetty's idle timeout also counts writes. Only incoming messages count here.
        var activity = new AtomicLong(System.nanoTime());
        ctx.attribute(CONNECTION_ACTIVITY, activity);
        ctx.session.setIdleTimeout(Duration.ZERO);
        ctx.enableAutomaticPings(PING_INTERVAL_SECONDS, TimeUnit.SECONDS);
        ctx.attribute(CONNECTION_CHECK, timer.scheduleWithFixedDelay(() -> {
            if (System.nanoTime() - activity.get() >= TimeUnit.SECONDS.toNanos(CONNECTION_TIMEOUT_SECONDS)) {
                ctx.session.disconnect();
            }
        }, CONNECTION_CHECK_SECONDS, CONNECTION_CHECK_SECONDS, TimeUnit.SECONDS));
    }

    private void stopWatching(WsContext ctx) {
        ScheduledFuture<?> check = ctx.attribute(CONNECTION_CHECK);
        if (check != null) check.cancel(false);
        ctx.disableAutomaticPings();
    }

    private WsContext connectionFor(Set<WsContext> connections, String token) {
        return connections.stream().filter(connection -> token.equals(
                ((RoomConnection) connection.attribute(ROOM_CONNECTION)).participantToken())).findFirst().orElse(null);
    }

    private boolean allowResume(RoomPresence presence, String token) {
        long now = nanoClock.getAsLong();
        ResumeAttempts attempts = presence.attempts.get(token);
        if (attempts == null || now - attempts.startedAt() >= TimeUnit.SECONDS.toNanos(10)) {
            presence.attempts.put(token, new ResumeAttempts(now, 1));
            return true;
        }
        if (attempts.count() >= 8) return false;
        presence.attempts.put(token, new ResumeAttempts(attempts.startedAt(), attempts.count() + 1));
        return true;
    }

    private void handleCommand(WsContext ctx, RoomConnection member, Set<WsContext> connections,
                               String message, long receivedAtNanos) {
        int sessionId = member.sessionId();
        String participantToken = member.participantToken();
        try {
            RoomPresence presence = roomPresence.get(sessionId);
            if (presence == null) {
                sendError(ctx, "Quizzen er afsluttet.");
                return;
            }
            expirePlayers(sessionId, connections, presence);
            if (!connections.contains(ctx)) return;
            member = ctx.attribute(ROOM_CONNECTION);
            if (message.equals("LEAVE")) {
                connections.remove(ctx);
                stopWatching(ctx);
                permanentLeave(member, connections, false);
                ctx.send(message("LEFT"));
                ctx.closeSession(1000, "Left room");
            } else if (message.equals("SYNC")) {
                sendState(ctx);
            } else if (message.equals("SESSION_ACK")) {
                resumeAliases.entrySet().removeIf(entry -> entry.getValue().sessionId() == sessionId
                        && entry.getValue().token().equals(participantToken));
            } else if (message.equals("SOLO_CONTINUE") || message.equals("SOLO_END")) {
                if (!member.host() || !soloChoice(sessionId, connections, presence)) {
                    throw new BadRequestResponse("Valget er ikke længere tilgængeligt.");
                }
                if (message.equals("SOLO_CONTINUE")) {
                    presence.soloAccepted = true;
                    broadcastPresence(sessionId, null);
                } else {
                    stopCountdown(sessionId);
                    if (questionTimers.containsKey(sessionId)) finishAndBroadcastQuestion(sessionId);
                    cancelQuestionTimer(sessionId);
                    leaderboardRooms.remove(sessionId);
                    quizService.finishRoomEarly(sessionId, participantToken);
                    broadcastFinal(sessionId);
                    broadcastPresence(sessionId, null);
                }
            } else if (message.equals("CLOCK")) {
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
            } else if (message.equals("START") || message.startsWith("START:")
                    || message.equals("START_WITHOUT_PENDING") || message.startsWith("START_WITHOUT_PENDING:")) {
                if (!member.host()) throw new BadRequestResponse("Kun værten kan starte quizzen.");
                int separator = message.indexOf(':');
                TeamSetupDTO setup = separator < 0 ? null
                        : readSetup(message.substring(separator + 1), TeamSetupDTO.class);
                startQuiz(ctx, member, connections, message.startsWith("START_WITHOUT_PENDING"), setup);
            } else if (message.equals("NEXT") || message.equals("CONTINUE")) {
                if (!member.host()) throw new BadRequestResponse("Only the host can continue");
                if (soloChoice(sessionId, connections, presence)) {
                    throw new BadRequestResponse("Vælg først, om du vil fortsætte alene.");
                }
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
                if (elapsedNanos > TimeUnit.MILLISECONDS.toNanos(QUESTION_DURATION_MS)) {
                    throw AnswerRejection.QUESTION_DEADLINE_PASSED.response();
                }
                quizService.submitMultiplayerAnswer(sessionId, participantToken, answerId,
                        TimeUnit.NANOSECONDS.toMillis(elapsedNanos));
                ctx.send(message("ANSWER_RECEIVED", Map.of("answerId", answerId)));
                if (quizService.haveAllParticipantsAnswered(sessionId, activeTokens(connections, presence))) {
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
            if (!connections.contains(ctx) && ctx.session.isOpen()) ctx.closeSession(1011, "Quiz interrupted");
            abortRoom(sessionId, connections, e);
        }
    }

    private void abortRoom(int sessionId, Set<WsContext> connections, PersistenceException failure) {
        log.warn("Aborting quiz {} after a database error ({})", sessionId, failure.getClass().getSimpleName());
        stopCountdown(sessionId);
        cancelQuestionTimer(sessionId);
        leaderboardRooms.remove(sessionId);
        replayLobbies.remove(sessionId);
        roomPresence.remove(sessionId);
        pendingJoins.entrySet().removeIf(entry -> entry.getValue().sessionId() == sessionId);
        resumeAliases.entrySet().removeIf(entry -> entry.getValue().sessionId() == sessionId);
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
        RoomPresence previousPresence = roomPresence.get(previousId);
        var previousRows = previousPresence.finalRows;
        var next = quizService.replayRoom(previousId, member.participantToken(), activeTokens(connections, previousPresence));
        int sessionId = next.sessionId();
        var replay = new ReplayLobby();
        replay.previousRows = previousRows;
        var presence = new RoomPresence();
        pendingJoins.entrySet().removeIf(entry -> entry.getValue().sessionId() == previousId);
        resumeAliases.entrySet().removeIf(entry -> entry.getValue().sessionId() == previousId);
        next.players().forEach((oldToken, player) -> {
            if (player.previousTeam() != null) replay.previousTeams.put(player.participantId(), player.previousTeam());
            resumeAliases.put(oldToken, new ResumeAlias(previousId, sessionId, player.participantToken()));
            Long deadline = previousPresence.disconnected.get(oldToken);
            if (deadline != null) presence.disconnected.put(player.participantToken(), deadline);
            if (!oldToken.equals(member.participantToken())) replay.pendingTokens.add(player.participantToken());
        });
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
        }
        replayLobbies.put(sessionId, replay);
        roomPresence.put(sessionId, presence);
        roomPresence.remove(previousId, previousPresence);
        rooms.put(sessionId, connections);
        rooms.remove(previousId, connections);
        QuizSession session = quizService.getQuizSession(sessionId);
        broadcast(sessionId, null, connection -> {
            RoomConnection current = connection.attribute(ROOM_CONNECTION);
            return message(current.host() ? "REPLAY_CONFIGURATION" : "REPLAY_INVITATION",
                    Map.of("room", roomDetails(session, current)));
        });
        broadcastPresence(sessionId, null);
    }

    private QuizService.LobbyStatus replayStatus(int sessionId, Set<WsContext> connections, ReplayLobby replay) {
        return quizService.getLobbyStatus(sessionId, connectedTokens(connections), replay.pendingTokens, replay.configuring);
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
            stopWatching(ctx);
            permanentLeave(member, connections, false);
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

    private <T> T readSetup(String body, Class<T> type) {
        try {
            var mapper = type == TeamSetupDTO.class ? TEAM_SETUP_MAPPER : objectMapper;
            return java.util.Objects.requireNonNull(mapper.readValue(body, type));
        } catch (Exception e) {
            throw new BadRequestResponse("Ugyldig quizopsætning.");
        }
    }

    private void previewReplay(WsContext ctx, RoomConnection member, String body) {
        requireConfiguringReplay(member);
        var request = readSetup(body, ReplayPreviewRequest.class);
        if (request.key() == null || request.settings() == null) throw new BadRequestResponse("Ugyldig quizopsætning.");
        var preview = quizService.previewReplay(member.sessionId(), member.participantToken(), request.settings());
        ctx.send(message("REPLAY_PREVIEW", Map.of("key", request.key(), "preview", preview)));
    }

    private void configureReplay(RoomConnection member, Set<WsContext> connections, String body) {
        ReplayLobby replay = requireConfiguringReplay(member);
        quizService.configureReplay(member.sessionId(), member.participantToken(), readSetup(body, StartQuizRequestDTO.class));
        replay.configuring = false;
        broadcastReplayLobby(member.sessionId(), connections, replay);
    }

    private void startQuiz(WsContext ctx, RoomConnection member, Set<WsContext> connections, boolean skipPending,
                           TeamSetupDTO setup) {
        int sessionId = member.sessionId();
        ReplayLobby replay = replayLobbies.get(sessionId);
        Set<String> ready = connectedTokens(connections);
        RoomPresence presence = roomPresence.get(sessionId);
        if (replay != null) {
            var status = replayStatus(sessionId, connections, replay);
            if (!status.canStart()) throw new BadRequestResponse(status.teamCount() == null
                    ? "Der skal være mindst 2 spillere klar." : "Vent på de fraværende spillere og mindst én spiller pr. hold.");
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
            Set<String> retained = activeTokens(connections, presence);
            retained.addAll(presence.formerHosts);
            if (replay != null) retained.removeAll(replay.pendingTokens);
            var started = quizService.startMultiplayerQuiz(sessionId, member.participantToken(), ready, retained, setup);
            quiz = started.session();
            presence.teams = started.teamsByToken();
            presence.disconnected.keySet().retainAll(retained);
            resumeAliases.entrySet().removeIf(entry -> entry.getValue().sessionId() == sessionId
                    && !retained.contains(entry.getValue().token()));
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
                if (replay.pendingTokens.contains(player.participantToken())) {
                    connections.remove(connection);
                    if (connection.session.isOpen()) {
                        connection.send(message("REPLAY_EXCLUDED"));
                        connection.closeSession(1000, "Invitation expired at start");
                    }
                }
            }
            replayLobbies.remove(sessionId);
        }
        startCountdown(sessionId, connections, quiz.getQuestions().getFirst(), quiz.getNumberOfQuestions());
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
            broadcastFinal(sessionId);
        } else {
            sendQuestion(sessionId, question, new Progress(completed + 1, session.getNumberOfQuestions()));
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
                "rows", quizService.getMultiplayerStandings(session.getId(), roomPresence.get(session.getId()).formerHosts)));
    }

    private void broadcastFinal(int sessionId) {
        RoomPresence presence = roomPresence.get(sessionId);
        presence.finalRows = quizService.getMultiplayerStandings(sessionId, presence.formerHosts);
        broadcast(sessionId, message("QUIZ_FINISHED", Map.of("rows", presence.finalRows)));
    }

    private Set<String> activeTokens(Set<WsContext> connections, RoomPresence presence) {
        Set<String> tokens = new HashSet<>(presence.disconnected.keySet());
        connections.forEach(connection -> tokens.add(((RoomConnection) connection.attribute(ROOM_CONNECTION)).participantToken()));
        return tokens;
    }

    private void disconnectPlayer(RoomConnection member, Set<WsContext> connections) {
        RoomPresence presence = roomPresence.get(member.sessionId());
        if (presence == null) return;
        presence.disconnected.put(member.participantToken(), nanoClock.getAsLong() + TimeUnit.SECONDS.toNanos(RECONNECT_SECONDS));
        broadcastPresence(member.sessionId(), null);
        updateLobby(member.sessionId(), connections);
    }

    void expireDisconnectedPlayers() {
        for (var entry : roomPresence.entrySet()) {
            int sessionId = entry.getKey();
            Set<WsContext> connections = rooms.get(sessionId);
            if (connections == null) continue;
            synchronized (connections) {
                if (roomPresence.get(sessionId) != entry.getValue()) continue;
                try {
                    expirePlayers(sessionId, connections, entry.getValue());
                } catch (PersistenceException e) {
                    abortRoom(sessionId, connections, e);
                }
            }
        }
    }

    private void expirePlayers(int sessionId, Set<WsContext> connections, RoomPresence presence) {
        long now = nanoClock.getAsLong();
        var expired = presence.disconnected.entrySet().stream()
                .filter(entry -> now - entry.getValue() >= 0).map(Map.Entry::getKey).toList();
        for (String token : expired) {
            if (roomPresence.get(sessionId) != presence) return;
            permanentLeave(new RoomConnection(sessionId, token, false), connections, true);
        }
    }

    private void permanentLeave(RoomConnection member, Set<WsContext> connections, boolean expired) {
        int sessionId = member.sessionId();
        RoomPresence presence = roomPresence.get(sessionId);
        if (presence == null) return;
        String token = member.participantToken();
        presence.disconnected.remove(token);
        QuizSession session = quizService.getQuizSession(sessionId);
        var player = quizService.requireRoomParticipant(sessionId, token);
        boolean wasHost = player.getContestant().getId() == session.getHostContestantId();
        ReplayLobby replay = replayLobbies.get(sessionId);
        if (replay != null) {
            replay.pendingTokens.remove(token);
            replay.previousTeams.remove(player.getId());
        }
        boolean teamLobby = session.getTeamCount() != null && session.getPhase() == QuizPhase.LOBBY;
        if (expired && wasHost && !teamLobby) {
            // Retain the former host's identity and score for a possible return as a player.
            presence.formerHosts.add(token);
        } else {
            presence.formerHosts.remove(token);
            presence.attempts.remove(token);
            quizService.removeRoomPlayer(sessionId, token);
            resumeAliases.entrySet().removeIf(entry -> entry.getValue().sessionId() == sessionId
                    && entry.getValue().token().equals(token));
        }
        if (activeTokens(connections, presence).isEmpty()) {
            if (session.getTeamCount() != null && questionTimers.containsKey(sessionId)) {
                finishAndBroadcastQuestion(sessionId);
            }
            closeRoom(sessionId, connections);
            return;
        }
        String newHost = ensureHost(sessionId, connections, presence);
        updateLobby(sessionId, connections);
        if (leaderboardRooms.contains(sessionId)) {
            broadcast(sessionId, leaderboardMessage(quizService.getQuizSession(sessionId)));
        } else if (questionTimers.containsKey(sessionId)
                && quizService.haveAllParticipantsAnswered(sessionId, activeTokens(connections, presence))) {
            finishAndBroadcastQuestion(sessionId);
        }
        broadcastPresence(sessionId, newHost);
    }

    private void closeRoom(int sessionId, Set<WsContext> connections) {
        stopCountdown(sessionId);
        cancelQuestionTimer(sessionId);
        leaderboardRooms.remove(sessionId);
        replayLobbies.remove(sessionId);
        roomPresence.remove(sessionId);
        pendingJoins.entrySet().removeIf(entry -> entry.getValue().sessionId() == sessionId);
        resumeAliases.entrySet().removeIf(entry -> entry.getValue().sessionId() == sessionId);
        roomDeadlines.put(sessionId, nanoClock.getAsLong());
        persistRoomClosure(sessionId);
        rooms.remove(sessionId, connections);
    }

    private String ensureHost(int sessionId, Set<WsContext> connections, RoomPresence presence) {
        var players = quizService.getRoomPlayers(sessionId);
        int hostId = quizService.getQuizSession(sessionId).getHostContestantId();
        Set<String> active = activeTokens(connections, presence);
        if (players.stream().anyMatch(player -> player.contestantId() == hostId && active.contains(player.token()))) return null;
        Set<String> connected = connectedTokens(connections);
        var successor = players.stream().filter(player -> connected.contains(player.token())).findFirst().orElse(null);
        if (successor == null) return null;
        quizService.transferHost(sessionId, successor.token());
        for (WsContext connection : connections) {
            RoomConnection current = connection.attribute(ROOM_CONNECTION);
            connection.attribute(ROOM_CONNECTION, new RoomConnection(sessionId, current.participantToken(),
                    successor.token().equals(current.participantToken())));
        }
        ReplayLobby replay = replayLobbies.get(sessionId);
        if (replay != null) {
            replay.pendingTokens.remove(successor.token());
            replay.previousTeams.clear();
        }
        return successor.name();
    }

    private boolean soloChoice(int sessionId, Set<WsContext> connections, RoomPresence presence) {
        QuizPhase phase = quizService.getQuizSession(sessionId).getPhase();
        return !presence.soloAccepted && activeTokens(connections, presence).size() == 1
                && phase != QuizPhase.LOBBY && phase != QuizPhase.FINISHED;
    }

    private void updateLobby(int sessionId, Set<WsContext> connections) {
        ReplayLobby replay = replayLobbies.get(sessionId);
        if (replay != null) broadcastReplayLobby(sessionId, connections, replay);
        else {
            broadcast(sessionId, message("PARTICIPANTS_UPDATED", quizService.getLobbyStatus(sessionId, connectedTokens(connections))));
        }
    }

    private Map<String, Object> roomDetails(QuizSession session, RoomConnection member) {
        Map<String, Object> details = new HashMap<>(Map.of("sessionId", session.getId(), "participantToken", member.participantToken(),
                "roomCode", session.getRoomCode(), "numberOfQuestions", session.getNumberOfQuestions(),
                "isHost", member.host()));
        if (session.getTeamCount() != null) {
            details.put("teamCount", session.getTeamCount());
            details.put("teamNames", session.getTeamNames());
            var replay = replayLobbies.get(session.getId());
            if (member.host() && replay != null) details.put("previousTeams", replay.previousTeams);
        }
        return details;
    }

    private PresenceInfo readPresence(int sessionId) {
        RoomPresence presence = roomPresence.get(sessionId);
        Set<WsContext> connections = rooms.get(sessionId);
        var players = quizService.getRoomPlayers(sessionId);
        var session = quizService.getQuizSession(sessionId);
        int hostId = session.getHostContestantId();
        var host = players.stream().filter(player -> player.contestantId() == hostId).findFirst().orElse(null);
        long serverTime = System.currentTimeMillis();
        Long hostDeadline = null;
        if (host != null && presence.disconnected.containsKey(host.token())) {
            long remaining = presence.disconnected.get(host.token()) - nanoClock.getAsLong();
            hostDeadline = serverTime + Math.max(0, TimeUnit.NANOSECONDS.toMillis(remaining));
        }
        Set<String> active = activeTokens(connections, presence);
        boolean solo = !presence.soloAccepted && active.size() == 1
                && session.getPhase() != QuizPhase.LOBBY && session.getPhase() != QuizPhase.FINISHED;
        return new PresenceInfo(serverTime, hostDeadline, players.stream()
                .filter(player -> presence.disconnected.containsKey(player.token())).map(QuizService.RoomPlayer::name).toList(),
                solo);
    }

    private Map<String, Object> presenceData(PresenceInfo info, RoomConnection member, String newHost) {
        Map<String, Object> data = new HashMap<>();
        data.put("isHost", member.host());
        data.put("serverTime", info.serverTime());
        if (info.hostDeadline() != null) data.put("hostDeadline", info.hostDeadline());
        if (member.host()) {
            data.put("disconnectedNames", info.disconnectedNames());
            data.put("soloChoice", info.soloChoice());
        }
        if (newHost != null) data.put("newHost", newHost);
        return data;
    }

    private void broadcastPresence(int sessionId, String newHost) {
        if (newHost != null) {
            for (WsContext connection : List.copyOf(rooms.get(sessionId))) {
                if (connection.session.isOpen()) sendState(connection, newHost);
            }
        } else {
            PresenceInfo info = readPresence(sessionId);
            broadcast(sessionId, null, connection -> message("PRESENCE",
                    presenceData(info, connection.attribute(ROOM_CONNECTION), null)));
        }
    }

    private void sendState(WsContext ctx) {
        sendState(ctx, null);
    }

    private void sendState(WsContext ctx, String newHost) {
        RoomConnection member = ctx.attribute(ROOM_CONNECTION);
        int sessionId = member.sessionId();
        QuizSession session = quizService.getQuizSession(sessionId);
        RoomPresence presence = roomPresence.get(sessionId);
        Set<WsContext> connections = rooms.get(sessionId);
        ReplayLobby replay = replayLobbies.get(sessionId);
        String type;
        Object data;
        if (replay != null && member.host() && replay.configuring) {
            type = "CONFIGURING";
            data = Map.of();
        } else if (replay != null && replay.pendingTokens.contains(member.participantToken())) {
            type = "QUIZ_FINISHED";
            data = Map.of("rows", replay.previousRows, "invited", true);
        } else if (session.getPhase() == QuizPhase.LOBBY) {
            type = "LOBBY";
            data = replay == null ? quizService.getLobbyStatus(sessionId, connectedTokens(connections))
                    : replayStatus(sessionId, connections, replay);
        } else if (startCountdowns.containsKey(sessionId)) {
            type = "COUNTDOWN";
            data = Map.of("seconds", startCountdowns.get(sessionId).secondsLeft);
        } else if (session.getPhase() == QuizPhase.FINISHED) {
            type = "QUIZ_FINISHED";
            data = Map.of("rows", presence.finalRows);
        } else if (leaderboardRooms.contains(sessionId)) {
            type = "LEADERBOARD";
            data = Map.of("progress", new Progress(session.getCurrentQuestionIndex() + 1, session.getNumberOfQuestions()),
                    "rows", quizService.getMultiplayerStandings(sessionId, presence.formerHosts));
        } else {
            type = "QUESTION";
            Map<String, Object> question = questionFor(presence, member);
            question.put("serverTime", System.currentTimeMillis());
            Long selected = quizService.getRegisteredOption(sessionId, member.participantToken());
            question.put("answerRegistered", selected != null);
            if (selected != null) question.put("selectedAnswerId", selected);
            if (session.getPhase() == QuizPhase.RESULT && presence.feedback != null) {
                question.put("feedback", feedbackData(presence.feedback, member));
            }
            long[] delivered = ctx.attribute(DELIVERED_QUESTION_IDS);
            delivered[session.getCurrentQuestionIndex()] = session.getQuestions().get(session.getCurrentQuestionIndex()).getId();
            data = question;
        }
        String payload = message("STATE", Map.of("room", roomDetails(session, member), "type", type, "data", data,
                "presence", presenceData(readPresence(sessionId), member, newHost)));
        try {
            ctx.send(payload);
        } catch (Exception e) {
            log.debug("Could not send quiz state to WebSocket {} ({})", ctx.sessionId(), e.getClass().getSimpleName());
        }
    }

    private void startCountdown(int sessionId, Set<WsContext> connections, Question firstQuestion, int totalQuestions) {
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
                    sendQuestion(sessionId, firstQuestion, new Progress(1, totalQuestions));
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
                    String payload = message.apply(connection);
                    try {
                        connection.send(payload);
                    } catch (Exception e) {
                        log.debug("Could not send quiz message to WebSocket {} ({})", connection.sessionId(), e.getClass().getSimpleName());
                    }
                }
            }
        }
    }

    // Ends a question after 30 seconds, but only if the quiz
    // is still on the same question.
    private void startQuestionTimer(int sessionId, int questionIndex, long startedAtNanos) {
        Set<WsContext> connections = rooms.get(sessionId);
        long remainingNanos = TimeUnit.MILLISECONDS.toNanos(QUESTION_DURATION_MS)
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
        RoomPresence presence = roomPresence.get(sessionId);
        var answers = new LinkedHashMap<>(feedback.playerAnswers());
        presence.formerHosts.forEach(answers::remove);
        var visibleFeedback = new QuizService.RoundFeedback(feedback.correctAnswerId(), feedback.current(), feedback.total(),
                feedback.correctTokens(), answers);
        presence.feedback = visibleFeedback;
        broadcast(sessionId, null, connection -> message("FEEDBACK", feedbackData(visibleFeedback, connection.attribute(ROOM_CONNECTION))));
    }

    private Map<String, Object> feedbackData(QuizService.RoundFeedback feedback, RoomConnection member) {
        return Map.of("correct", feedback.correctTokens().contains(member.participantToken()),
                "correctAnswerId", feedback.correctAnswerId(),
                "opponentAnswers", feedback.playerAnswers().entrySet().stream()
                        .filter(entry -> !entry.getKey().equals(member.participantToken()))
                        .map(Map.Entry::getValue).toList(),
                "nextAction", nextAction(feedback.current(), feedback.total()));
    }

    private Map<String, Object> questionFor(RoomPresence presence, RoomConnection member) {
        Map<String, Object> data = new HashMap<>(presence.question);
        var team = presence.teams.get(member.participantToken());
        if (team != null) {
            data.put("teamNumber", team.number());
            data.put("teamName", team.name());
        }
        return data;
    }

    private void sendQuestion(int sessionId, Question question, Progress progress) {
        var questionView = QuestionMapper.toCurrentQuestionDTO(question, sessionId, progress.current() - 1);
        var presentation = QuestionPresentationTiming.forQuestion(questionView);
        long presentationDuration = presentation.duration();
        long serverTime = System.currentTimeMillis();
        long startedAtNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(presentationDuration);
        long answerStart = serverTime + presentationDuration;
        long deadline = answerStart + QUESTION_DURATION_MS;
        startQuestionTimer(sessionId, progress.current() - 1, startedAtNanos);
        Map<String, Object> data = Map.of(
                "question", questionView, "progress", progress, "serverTime", serverTime,
                "answerStart", answerStart, "deadline", deadline, "presentation", presentation);
        RoomPresence presence = roomPresence.get(sessionId);
        presence.question = data;
        presence.feedback = null;
        String questionMessage = presence.teams.isEmpty() ? message("QUESTION", data) : null;
        broadcast(sessionId, null, connection -> {
            long[] delivered = connection.attribute(DELIVERED_QUESTION_IDS);
            delivered[progress.current() - 1] = question.getId();
            return questionMessage != null ? questionMessage
                    : message("QUESTION", questionFor(presence, connection.attribute(ROOM_CONNECTION)));
        });
    }

}
