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
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.RequiredArgsConstructor;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@RequiredArgsConstructor
public class QuizWebSocketController {

    private static final String ROOM_CONNECTION = "quizRoomConnection";
    private static final int START_COUNTDOWN_SECONDS = 5;
    private static final long QUESTION_DURATION_MS = TimeUnit.SECONDS.toMillis(30);
    private static final Duration ROOM_IDLE_TIMEOUT = Duration.ofMinutes(30);
    private final Map<Integer, Set<WsContext>> rooms = new ConcurrentHashMap<>();
    private final QuizService quizService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor();
    private final Map<Integer, ScheduledFuture<?>> questionTimers = new ConcurrentHashMap<>();
    private final Map<Integer, Integer> startCountdowns = new ConcurrentHashMap<>();
    private final Set<Integer> leaderboardRooms = ConcurrentHashMap.newKeySet();

    private record RoomConnection(int sessionId, String participantToken) {}

    public void register(WsConfig ws) {
        ws.onConnect(ctx -> ctx.session.setIdleTimeout(Duration.ofSeconds(5)));

        ws.onMessage(ctx -> {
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
                handleCommand(ctx, member, connections, ctx.message());
            }
        });

        ws.onClose(ctx -> {
            RoomConnection member = ctx.attribute(ROOM_CONNECTION);
            if (member != null) {
                rooms.get(member.sessionId()).remove(ctx);
            }
        });
    }

    private void authenticate(WsContext ctx, String message) {
        if (!message.startsWith("AUTH:")) {
            ctx.closeSession(1008, "Room access denied");
            return;
        }

        String participantToken = message.substring("AUTH:".length());
        int sessionId;
        try {
            sessionId = Integer.parseInt(ctx.pathParam("sessionId"));
            // Check membership before creating room state for the connection.
            quizService.requireRoomParticipant(sessionId, participantToken);
        } catch (HttpResponseException | NumberFormatException e) {
            ctx.closeSession(1008, "Room access denied");
            return;
        }

        Set<WsContext> connections = rooms.computeIfAbsent(sessionId, id -> ConcurrentHashMap.newKeySet());
        synchronized (connections) {
            // Check again under the room lock in case the participant left while waiting.
            try {
                quizService.requireRoomParticipant(sessionId, participantToken);
            } catch (HttpResponseException e) {
                ctx.closeSession(1008, "Room access denied");
                return;
            }
            ctx.attribute(ROOM_CONNECTION, new RoomConnection(sessionId, participantToken));
            boolean showingLeaderboard = leaderboardRooms.contains(sessionId);
            ctx.session.setIdleTimeout(showingLeaderboard ? Duration.ZERO : ROOM_IDLE_TIMEOUT);
            ctx.send("READY");
            connections.add(ctx);
            Integer seconds = startCountdowns.get(sessionId);
            if (seconds != null) {
                ctx.send("COUNTDOWN:" + seconds);
            } else if (showingLeaderboard) {
                ctx.send(leaderboardMessage(quizService.getQuizSession(sessionId)));
            }
        }
    }

    private void handleCommand(WsContext ctx, RoomConnection member, Set<WsContext> connections, String message)
            throws JsonProcessingException {
        int sessionId = member.sessionId();
        String participantToken = member.participantToken();
        try {
            if (message.equals("LEAVE")) {
                leaveQuiz(ctx, member, connections);
            } else if (message.equals("CLOCK")) {
                ctx.send("CLOCK:" + System.currentTimeMillis());
            } else if (startCountdowns.containsKey(sessionId)) {
                ctx.send("ERROR: Quiz countdown is active");
            } else if (message.equals("START")) {
                Question question = quizService.startMultiplayerQuiz(sessionId, participantToken);
                startCountdown(sessionId, connections, questionMessage(question));
            } else if (message.equals("NEXT") || message.equals("CONTINUE")) {
                advanceMultiplayerQuiz(member, connections, message.equals("CONTINUE"));
            } else if (message.startsWith("ANSWER:")) {
                long answerId = Long.parseLong(message.substring("ANSWER:".length()));
                quizService.submitMultiplayerAnswer(sessionId, participantToken, answerId);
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

    public void notifyParticipantsUpdated(int sessionId) {
        broadcast(sessionId, "PARTICIPANTS_UPDATED");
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
            broadcast(sessionId, "QUIZ_FINISHED");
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

    private void leaveQuiz(WsContext sender, RoomConnection member, Set<WsContext> connections)
            throws JsonProcessingException {
        int sessionId = member.sessionId();
        QuizService.LeaveOutcome outcome;
        try {
            outcome = quizService.leaveMultiplayerQuiz(sessionId, member.participantToken());
        } catch (HttpResponseException e) {
            sender.send("LEAVE_FAILED");
            return;
        }

        connections.removeIf(connection -> member.equals(connection.attribute(ROOM_CONNECTION)));
        sender.send("QUIZ_LEFT");
        if (outcome == QuizService.LeaveOutcome.HOST_LEFT) {
            startCountdowns.remove(sessionId);
            if (leaderboardRooms.remove(sessionId)) {
                connections.forEach(connection -> connection.session.setIdleTimeout(ROOM_IDLE_TIMEOUT));
            }
            cancelQuestionTimer(sessionId);
            broadcast(sessionId, "HOST_LEFT");
        } else if (outcome == QuizService.LeaveOutcome.PARTICIPANT_LEFT) {
            notifyParticipantsUpdated(sessionId);
            if (leaderboardRooms.contains(sessionId)) {
                broadcast(sessionId, leaderboardMessage(quizService.getQuizSession(sessionId)));
            } else if (!startCountdowns.containsKey(sessionId)
                    && quizService.getQuizSession(sessionId).getPhase() == QuizPhase.QUESTION
                    && quizService.haveAllParticipantsAnswered(sessionId)) {
                finishAndBroadcastQuestion(sessionId);
            }
        }
    }

    private void startCountdown(int sessionId, Set<WsContext> connections, ObjectNode firstQuestion) {
        startCountdowns.put(sessionId, START_COUNTDOWN_SECONDS);
        broadcast(sessionId, "COUNTDOWN:" + START_COUNTDOWN_SECONDS);

        for (int elapsed = 1; elapsed <= START_COUNTDOWN_SECONDS; elapsed++) {
            int secondsLeft = START_COUNTDOWN_SECONDS - elapsed;
            timer.schedule(() -> {
                synchronized (connections) {
                    if (!startCountdowns.containsKey(sessionId)) return;
                    if (secondsLeft > 0) {
                        startCountdowns.put(sessionId, secondsLeft);
                        broadcast(sessionId, "COUNTDOWN:" + secondsLeft);
                    } else {
                        startCountdowns.remove(sessionId);
                        sendQuestion(sessionId, firstQuestion, 0);
                    }
                }
            }, elapsed, TimeUnit.SECONDS);
        }
    }

    private void broadcast(int sessionId, String message) {
        Set<WsContext> connections = rooms.get(sessionId);

        if (connections != null) {
            synchronized (connections) {
                for (WsContext connection : connections) {
                    connection.send(message);
                }
            }
        }
    }

    // Ends a question after 30 seconds, but only if the quiz
    // is still on the same question.
    private void startQuestionTimer(int sessionId, int questionIndex, long deadline) {
        questionTimers.put(sessionId, timer.schedule(() -> {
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
        }, Math.max(0, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS));
    }

    private void cancelQuestionTimer(int sessionId) {
        ScheduledFuture<?> scheduled = questionTimers.remove(sessionId);
        if (scheduled != null) {
            scheduled.cancel(false);
        }
    }

    private void finishAndBroadcastQuestion(int sessionId)
            throws JsonProcessingException {

        quizService.finishMultiplayerQuestion(sessionId);
        cancelQuestionTimer(sessionId);

        Answer correctAnswer = quizService.getCorrectAnswer(sessionId);
        broadcast(sessionId, "CORRECT_ANSWER_ID:" + correctAnswer.getId());
        broadcast(sessionId, "CORRECT_ANSWER:" + correctAnswer.getText());

        broadcast(sessionId, objectMapper.writeValueAsString(
                quizService.getMultiplayerScores(sessionId)));
    }

    private ObjectNode questionMessage(Question question) {
        return objectMapper.valueToTree(QuestionMapper.toCurrentQuestionDTO(question));
    }

    private void sendQuestion(int sessionId, ObjectNode question, int questionIndex) {
        long serverTime = System.currentTimeMillis();
        long deadline = serverTime + QUESTION_DURATION_MS;
        question.put("serverTime", serverTime);
        question.put("deadline", deadline);
        startQuestionTimer(sessionId, questionIndex, deadline);
        broadcast(sessionId, question.toString());
    }

}
