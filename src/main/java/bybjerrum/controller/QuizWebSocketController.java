package bybjerrum.controller;

import bybjerrum.dto.CurrentQuestionDTO;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizPhase;
import bybjerrum.entity.QuizSession;
import bybjerrum.mapper.QuestionMapper;
import bybjerrum.service.QuizService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.HttpResponseException;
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
    private final Map<Integer, Set<WsContext>> rooms = new ConcurrentHashMap<>();
    private final QuizService quizService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor();
    private final Map<Integer, ScheduledFuture<?>> questionTimers = new ConcurrentHashMap<>();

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
            ctx.session.setIdleTimeout(Duration.ofMinutes(30));
            ctx.send("READY");
            connections.add(ctx);
        }
    }

    private void handleCommand(WsContext ctx, RoomConnection member, Set<WsContext> connections, String message)
            throws JsonProcessingException {
        int sessionId = member.sessionId();
        String participantToken = member.participantToken();
        try {
            if (message.equals("LEAVE")) {
                leaveQuiz(ctx, member, connections);
            } else if (message.equals("START")) {
                Question question = quizService.startMultiplayerQuiz(sessionId, participantToken);
                sendQuestion(sessionId, question, 0);
            } else if (message.equals("NEXT")) {
                Question question = quizService.nextMultiplayerQuestion(sessionId, participantToken);
                if (question == null) {
                    broadcast(sessionId, "QUIZ_FINISHED");
                } else {
                    sendQuestion(sessionId, question, quizService.getQuizSession(sessionId).getCurrentQuestionIndex());
                }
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
            cancelQuestionTimer(sessionId);
            broadcast(sessionId, "HOST_LEFT");
        } else if (outcome == QuizService.LeaveOutcome.PARTICIPANT_LEFT) {
            notifyParticipantsUpdated(sessionId);
            if (quizService.getQuizSession(sessionId).getPhase() == QuizPhase.QUESTION
                    && quizService.haveAllParticipantsAnswered(sessionId)) {
                finishAndBroadcastQuestion(sessionId);
            }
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
    private void startQuestionTimer(int sessionId, int questionIndex) {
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
        }, 30, TimeUnit.SECONDS));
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

        broadcast(sessionId,
                "CORRECT_ANSWER:" + quizService.getCorrectAnswer(sessionId));

        broadcast(sessionId, objectMapper.writeValueAsString(
                quizService.getMultiplayerScores(sessionId)));
    }

    private void sendQuestion(int sessionId, Question question, int questionIndex)
            throws JsonProcessingException {

        CurrentQuestionDTO dto =
                QuestionMapper.toCurrentQuestionDTO(question);

        broadcast(sessionId, objectMapper.writeValueAsString(dto));
        startQuestionTimer(sessionId, questionIndex);
    }

}
