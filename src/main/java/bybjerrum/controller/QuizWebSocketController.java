package bybjerrum.controller;

import bybjerrum.entity.Answer;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizPhase;
import bybjerrum.entity.QuizSession;
import bybjerrum.mapper.QuestionMapper;
import bybjerrum.service.QuizService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.http.HttpResponseException;
import io.javalin.http.BadRequestResponse;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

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
import java.util.stream.Collectors;

import static bybjerrum.service.QuizService.MULTIPLAYER_QUESTION_DURATION_MS;

@RequiredArgsConstructor
@Slf4j
public class QuizWebSocketController {

    private static final String ROOM_CONNECTION = "quizRoomConnection";
    private static final int START_COUNTDOWN_SECONDS = 5;
    private static final int JOIN_TIMEOUT_SECONDS = 30;
    private static final Duration ROOM_IDLE_TIMEOUT = Duration.ofMinutes(30);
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
    private record PendingJoin(int sessionId, String username) {}
    public record RoomJoin(int sessionId, String roomCode, String participantToken, int totalQuestions) {}
    private record QuestionTimer(long startedAtNanos, ScheduledFuture<?> task) {}

    private static class StartCountdown {
        private int secondsLeft = START_COUNTDOWN_SECONDS;
        private ScheduledFuture<?> timer;
    }

    public RoomJoin prepareRoomJoin(String roomCode, String username) {
        QuizSession session = quizService.requireJoinableRoom(roomCode, username);
        String participantToken = UUID.randomUUID().toString();
        pendingJoins.put(participantToken, new PendingJoin(session.getId(), username));
        timer.schedule(() -> pendingJoins.remove(participantToken), JOIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        return new RoomJoin(session.getId(), session.getRoomCode(), participantToken, session.getNumberOfQuestions());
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
            Set<WsContext> connections = rooms.get(sessionId);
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

            Set<WsContext> connections = rooms.get(member.sessionId());
            synchronized (connections) {
                if (connections.remove(ctx) && connections.stream()
                        .noneMatch(connection -> member.equals(connection.attribute(ROOM_CONNECTION)))) {
                    leaveQuiz(ctx, member, connections, false);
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

        Set<WsContext> connections = rooms.computeIfAbsent(sessionId, id -> ConcurrentHashMap.newKeySet());
        synchronized (connections) {
            ctx.attribute(ROOM_CONNECTION, new RoomConnection(sessionId, participantToken));
            if (!ctx.session.isOpen()) return;
            // Check again under the room lock in case the participant left while waiting.
            try {
                if (pending != null) {
                    if (!pendingJoins.remove(participantToken, pending)) {
                        ctx.closeSession(1008, "Room access denied");
                        return;
                    }
                    quizService.joinMultiplayerRoom(sessionId, pending.username(), participantToken);
                } else if (quizService.requireRoomParticipant(sessionId, participantToken).getQuizSession().isFinished()) {
                    ctx.closeSession(1008, "Quiz has ended");
                    return;
                }
            } catch (HttpResponseException e) {
                ctx.closeSession(1008, "Room access denied");
                return;
            }
            boolean showingLeaderboard = leaderboardRooms.contains(sessionId);
            ctx.session.setIdleTimeout(showingLeaderboard ? Duration.ZERO : ROOM_IDLE_TIMEOUT);
            connections.add(ctx);
            ctx.send("READY");
            broadcast(sessionId, "PARTICIPANTS_UPDATED", ctx);
            StartCountdown countdown = startCountdowns.get(sessionId);
            if (countdown != null) {
                ctx.send("COUNTDOWN:" + countdown.secondsLeft);
            } else if (showingLeaderboard) {
                ctx.send(leaderboardMessage(quizService.getQuizSession(sessionId)));
            }
        }
    }

    private void handleCommand(WsContext ctx, RoomConnection member, Set<WsContext> connections,
                               String message, long receivedAtNanos) {
        int sessionId = member.sessionId();
        String participantToken = member.participantToken();
        try {
            if (message.equals("LEAVE")) {
                leaveQuiz(ctx, member, connections, true);
            } else if (message.equals("CLOCK")) {
                ctx.send("CLOCK:" + System.currentTimeMillis());
            } else if (startCountdowns.containsKey(sessionId)) {
                ctx.send("ERROR: Quiz countdown is active");
            } else if (message.equals("START")) {
                Question question = quizService.startMultiplayerQuiz(sessionId, participantToken, connectedTokens(connections));
                startCountdown(sessionId, connections, questionMessage(question));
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
                ctx.send("ANSWER_RECEIVED");
                if (quizService.haveAllParticipantsAnswered(sessionId)) {
                    finishAndBroadcastQuestion(sessionId);
                }
            } else {
                ctx.send("ERROR: Unknown command");
            }
        } catch (HttpResponseException e) {
            ctx.send("ERROR: " + e.getMessage());
        } catch (NumberFormatException e) {
            ctx.send("ERROR: Invalid answer ID");
        }
    }

    private void advanceMultiplayerQuiz(RoomConnection member, Set<WsContext> connections, boolean continueFromLeaderboard) {
        int sessionId = member.sessionId();
        QuizSession session = quizService.requireMultiplayerResult(sessionId, member.participantToken());
        int completed = session.getCurrentQuestionIndex() + 1;
        boolean showingLeaderboard = leaderboardRooms.contains(sessionId);
        if (showingLeaderboard != continueFromLeaderboard) {
            throw new BadRequestResponse("Use the current quiz screen to continue");
        }

        if (!showingLeaderboard && completed % 5 == 0 && completed < session.getNumberOfQuestions()) {
            leaderboardRooms.add(sessionId);
            connections.forEach(connection -> connection.session.setIdleTimeout(Duration.ZERO));
            broadcast(sessionId, leaderboardMessage(session));
            return;
        }

        Question question = quizService.nextMultiplayerQuestion(sessionId, member.participantToken());
        if (leaderboardRooms.remove(sessionId)) {
            connections.forEach(connection -> connection.session.setIdleTimeout(ROOM_IDLE_TIMEOUT));
        }
        if (question == null) {
            broadcast(sessionId, "QUIZ_FINISHED:" + objectMapper.valueToTree(quizService.getMultiplayerScores(sessionId)));
        } else {
            sendQuestion(sessionId, questionMessage(question), completed);
        }
    }

    private String leaderboardMessage(QuizSession session) {
        return "LEADERBOARD:" + objectMapper.valueToTree(Map.of(
                "questions", session.getCurrentQuestionIndex() + 1,
                "scores", quizService.getMultiplayerScores(session.getId())
        )).toString();
    }

    private void leaveQuiz(WsContext sender, RoomConnection member, Set<WsContext> connections, boolean acknowledge) {
        int sessionId = member.sessionId();
        QuizService.LeaveOutcome outcome;
        try {
            outcome = quizService.leaveMultiplayerQuiz(sessionId, member.participantToken());
        } catch (HttpResponseException e) {
            if (acknowledge) {
                sender.send("LEAVE_FAILED");
                return;
            }
            throw e;
        }

        connections.removeIf(connection -> member.equals(connection.attribute(ROOM_CONNECTION)));
        if (outcome == QuizService.LeaveOutcome.HOST_LEFT || outcome == QuizService.LeaveOutcome.NOT_ENOUGH_PLAYERS) {
            stopCountdown(sessionId);
            if (leaderboardRooms.remove(sessionId)) {
                connections.forEach(connection -> connection.session.setIdleTimeout(ROOM_IDLE_TIMEOUT));
            }
            cancelQuestionTimer(sessionId);
            broadcast(sessionId, outcome.name());
        } else if (outcome == QuizService.LeaveOutcome.PARTICIPANT_LEFT) {
            broadcast(sessionId, "PARTICIPANTS_UPDATED");
            if (leaderboardRooms.contains(sessionId)) {
                broadcast(sessionId, leaderboardMessage(quizService.getQuizSession(sessionId)));
            } else if (!startCountdowns.containsKey(sessionId)
                    && quizService.getQuizSession(sessionId).getPhase() == QuizPhase.QUESTION
                    && quizService.haveAllParticipantsAnswered(sessionId)) {
                finishAndBroadcastQuestion(sessionId);
            }
        }
        if (acknowledge) sender.send("QUIZ_LEFT");
    }

    private void startCountdown(int sessionId, Set<WsContext> connections, ObjectNode firstQuestion) {
        StartCountdown countdown = new StartCountdown();
        startCountdowns.put(sessionId, countdown);
        broadcast(sessionId, "COUNTDOWN:" + countdown.secondsLeft);
        countdown.timer = timer.scheduleAtFixedRate(() -> {
            synchronized (connections) {
                if (!startCountdowns.containsKey(sessionId)) return;
                if (--countdown.secondsLeft > 0) {
                    broadcast(sessionId, "COUNTDOWN:" + countdown.secondsLeft);
                } else {
                    stopCountdown(sessionId);
                    sendQuestion(sessionId, firstQuestion, 0);
                }
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private void stopCountdown(int sessionId) {
        StartCountdown countdown = startCountdowns.remove(sessionId);
        if (countdown != null) countdown.timer.cancel(false);
    }

    private void broadcast(int sessionId, String message) {
        broadcast(sessionId, message, null);
    }

    private void broadcast(int sessionId, String message, WsContext excluded) {
        Set<WsContext> connections = rooms.get(sessionId);

        if (connections != null) {
            synchronized (connections) {
                for (WsContext connection : connections) {
                    if (connection == excluded || !connection.session.isOpen()) continue;
                    try {
                        connection.send(message);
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
        long remainingNanos = TimeUnit.MILLISECONDS.toNanos(MULTIPLAYER_QUESTION_DURATION_MS)
                - (System.nanoTime() - startedAtNanos);
        ScheduledFuture<?> task = timer.schedule(() -> {
            synchronized (rooms.get(sessionId)) {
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

        quizService.finishMultiplayerQuestion(sessionId);
        cancelQuestionTimer(sessionId);

        Answer correctAnswer = quizService.getCorrectAnswer(sessionId);
        broadcast(sessionId, "CORRECT_ANSWER_ID:" + correctAnswer.getId());
        broadcast(sessionId, "CORRECT_ANSWER:" + correctAnswer.getText());

    }

    private ObjectNode questionMessage(Question question) {
        return objectMapper.valueToTree(QuestionMapper.toCurrentQuestionDTO(question));
    }

    private void sendQuestion(int sessionId, ObjectNode question, int questionIndex) {
        long serverTime = System.currentTimeMillis();
        long startedAtNanos = System.nanoTime();
        long deadline = serverTime + MULTIPLAYER_QUESTION_DURATION_MS;
        question.put("serverTime", serverTime);
        question.put("deadline", deadline);
        startQuestionTimer(sessionId, questionIndex, startedAtNanos);
        broadcast(sessionId, question.toString());
    }

}
