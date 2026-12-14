package bybjerrum.controller;

import bybjerrum.entity.Question;
import bybjerrum.entity.QuizPhase;
import bybjerrum.entity.QuizSession;
import bybjerrum.mapper.QuestionMapper;
import bybjerrum.service.QuizService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.HttpResponseException;
import io.javalin.http.BadRequestResponse;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jetty.websocket.common.WebSocketSession;
import org.eclipse.jetty.websocket.core.internal.WebSocketCoreSession;

import java.time.Duration;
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
import java.util.stream.Collectors;

import static bybjerrum.service.QuizService.MULTIPLAYER_QUESTION_DURATION_MS;

@RequiredArgsConstructor
@Slf4j
public class QuizWebSocketController {

    private static final String ROOM_CONNECTION = "quizRoomConnection";
    private static final String CONNECTION_CHECK = "quizConnectionCheck";
    private static final int START_COUNTDOWN_SECONDS = 5;
    private static final int JOIN_TIMEOUT_SECONDS = 30;
    private static final int PING_INTERVAL_SECONDS = 10;
    private static final int CONNECTION_CHECK_SECONDS = 25;
    private final Map<Integer, Set<WsContext>> rooms = new ConcurrentHashMap<>();
    private final Map<String, PendingJoin> pendingJoins = new ConcurrentHashMap<>();
    private final QuizService quizService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor();
    private final Map<Integer, QuestionTimer> questionTimers = new ConcurrentHashMap<>();
    private final Map<Integer, StartCountdown> startCountdowns = new ConcurrentHashMap<>();
    private final Set<Integer> leaderboardRooms = ConcurrentHashMap.newKeySet();

    private record RoomConnection(int sessionId, String participantToken) {}
    private record PendingJoin(int sessionId, String username, boolean registered) {}
    public record RoomJoin(int sessionId, String roomCode, String participantToken) {}
    private record QuestionTimer(long startedAtNanos, ScheduledFuture<?> task) {}
    private record Progress(int current, int total) {}
    private enum NextAction { NEXT_QUESTION, SHOW_LEADERBOARD, SHOW_RESULT }

    private static class StartCountdown {
        private int secondsLeft = START_COUNTDOWN_SECONDS;
        private ScheduledFuture<?> timer;
    }

    public RoomJoin prepareRoomJoin(String roomCode, String username) {
        return prepareRoomJoin(roomCode, username, false);
    }

    public RoomJoin prepareRoomJoin(String roomCode, String username, boolean registered) {
        QuizSession session = quizService.requireJoinableRoom(roomCode, username, registered);
        String participantToken = UUID.randomUUID().toString();
        pendingJoins.put(participantToken, new PendingJoin(session.getId(), username, registered));
        timer.schedule(() -> pendingJoins.remove(participantToken), JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        return new RoomJoin(session.getId(), session.getRoomCode(), participantToken);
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

        ws.onMessage(ctx -> {
            long receivedAtNanos = System.nanoTime();
            RoomConnection member = ctx.attribute(ROOM_CONNECTION);
            if (member == null) {
                authenticate(ctx, ctx.message());
                return;
            }

            int sessionId = member.sessionId();
            Set<WsContext> connections = rooms.getOrDefault(sessionId, Set.of());
            // The final answer, timer and host commands share the same room state.
            synchronized (connections) {
                if (!connections.contains(ctx)) {
                    ctx.closeSession(1008, "Room access denied");
                    return;
                }
                handleCommand(ctx, member, connections, ctx.message(), receivedAtNanos);
            }
        });

        ws.onClose(ctx -> {
            RoomConnection member = ctx.attribute(ROOM_CONNECTION);
            if (member == null) return;

            Set<WsContext> connections = rooms.getOrDefault(member.sessionId(), Set.of());
            synchronized (connections) {
                ScheduledFuture<?> check = ctx.attribute(CONNECTION_CHECK);
                if (check != null) check.cancel(false);
                if (connections.contains(ctx) && connections.remove(ctx) && connections.stream()
                        .noneMatch(connection -> member.equals(connection.attribute(ROOM_CONNECTION)))) {
                    leaveQuiz(member, connections);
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
                } finally {
                    if (connections.isEmpty() && quizService.getQuizSession(sessionId).isFinished()) {
                        rooms.remove(sessionId);
                    }
                }
                return;
            }
        }
    }

    private void registerConnection(WsContext ctx, int sessionId, String participantToken, PendingJoin pending,
                                    Set<WsContext> connections) {
        ctx.attribute(ROOM_CONNECTION, new RoomConnection(sessionId, participantToken));
        if (!ctx.session.isOpen()) return;
        // Check again under the room lock in case the participant left while waiting.
        try {
            if (pending != null) {
                if (!pendingJoins.remove(participantToken, pending)) {
                    ctx.closeSession(1008, "Room access denied");
                    return;
                }
                quizService.joinMultiplayerRoom(sessionId, pending.username(), participantToken, pending.registered());
            } else if (quizService.requireRoomParticipant(sessionId, participantToken).getQuizSession().isFinished()) {
                ctx.closeSession(1008, "Quiz has ended");
                return;
            }
        } catch (HttpResponseException e) {
            ctx.closeSession(1008, "Room access denied");
            return;
        }
        watchConnection(ctx);
        connections.add(ctx);
        var lobby = quizService.getLobbyStatus(sessionId, connectedTokens(connections));
        ctx.send(message("READY", lobby));
        broadcast(sessionId, message("PARTICIPANTS_UPDATED", lobby), ctx);
        StartCountdown countdown = startCountdowns.get(sessionId);
        if (countdown != null) {
            ctx.send(countdownMessage(countdown.secondsLeft));
        } else if (leaderboardRooms.contains(sessionId)) {
            ctx.send(leaderboardMessage(quizService.getQuizSession(sessionId)));
        }
    }

    private void watchConnection(WsContext ctx) {
        // Jetty's idle timeout also counts writes. Check incoming frames, including native pongs.
        var coreSession = (WebSocketCoreSession) ((WebSocketSession) ctx.session).getCoreSession();
        var connection = coreSession.getConnection();
        var lastFramesIn = new AtomicLong(connection.getMessagesIn());
        ctx.session.setIdleTimeout(Duration.ZERO);
        ctx.enableAutomaticPings(PING_INTERVAL_SECONDS, TimeUnit.SECONDS);
        ctx.attribute(CONNECTION_CHECK, timer.scheduleWithFixedDelay(() -> {
            long framesIn = connection.getMessagesIn();
            if (framesIn == lastFramesIn.getAndSet(framesIn)) {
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
            } else if (startCountdowns.containsKey(sessionId)) {
                sendError(ctx, "Quiz countdown is active");
            } else if (message.equals("START")) {
                Question question = quizService.startMultiplayerQuiz(sessionId, participantToken, connectedTokens(connections));
                startCountdown(sessionId, connections, question, quizService.getQuizSession(sessionId).getNumberOfQuestions());
            } else if (message.equals("NEXT") || message.equals("CONTINUE")) {
                advanceMultiplayerQuiz(member, connections, message.equals("CONTINUE"));
            } else if (message.startsWith("ANSWER:")) {
                long answerId = Long.parseLong(message.substring("ANSWER:".length()));
                QuestionTimer questionTimer = questionTimers.get(sessionId);
                if (questionTimer == null) {
                    throw new BadRequestResponse("Question is not active");
                }
                long elapsedNanos = receivedAtNanos - questionTimer.startedAtNanos();
                if (elapsedNanos < 0 || elapsedNanos > TimeUnit.MILLISECONDS.toNanos(MULTIPLAYER_QUESTION_DURATION_MS)) {
                    throw new BadRequestResponse("Question deadline has passed");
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
            sendError(ctx, e.getMessage());
        } catch (NumberFormatException e) {
            sendError(ctx, "Invalid answer ID");
        }
    }

    private void sendError(WsContext ctx, String reason) {
        ctx.send(message("ERROR", Map.of("message", reason)));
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
                "rows", quizService.getMultiplayerStandings(session.getId())));
    }

    private void leaveQuiz(RoomConnection member, Set<WsContext> connections) {
        int sessionId = member.sessionId();
        var outcome = quizService.leaveMultiplayerQuiz(sessionId, member.participantToken());

        if (outcome == QuizService.LeaveOutcome.HOST_LEFT || outcome == QuizService.LeaveOutcome.NOT_ENOUGH_PLAYERS) {
            stopCountdown(sessionId);
            leaderboardRooms.remove(sessionId);
            cancelQuestionTimer(sessionId);
            broadcast(sessionId, message(outcome.name()));
        } else if (outcome == QuizService.LeaveOutcome.PARTICIPANT_LEFT) {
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
                try {
                    QuizSession session = quizService.getQuizSession(sessionId);

                    if (session.getPhase() == QuizPhase.QUESTION
                            && session.getCurrentQuestionIndex() == questionIndex) {
                        finishAndBroadcastQuestion(sessionId);
                    }

                } catch (Exception e) {
                    System.out.println("Timer: " + e.getMessage());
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
        NextAction action = nextAction(feedback.current(), feedback.total());
        broadcast(sessionId, null, connection -> {
            RoomConnection member = connection.attribute(ROOM_CONNECTION);
            return message("FEEDBACK", Map.of(
                    "correct", feedback.correctTokens().contains(member.participantToken()),
                    "correctAnswerId", feedback.correctAnswerId(),
                    "nextAction", action));
        });
    }

    private void sendQuestion(int sessionId, Question question, Progress progress) {
        var questionView = QuestionMapper.toCurrentQuestionDTO(question, sessionId, progress.current() - 1);
        long serverTime = System.currentTimeMillis();
        long startedAtNanos = System.nanoTime();
        long deadline = serverTime + MULTIPLAYER_QUESTION_DURATION_MS;
        startQuestionTimer(sessionId, progress.current() - 1, startedAtNanos);
        broadcast(sessionId, message("QUESTION", Map.of(
                "question", questionView, "progress", progress, "serverTime", serverTime, "deadline", deadline)));
    }

}
