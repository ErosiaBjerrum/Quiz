package bybjerrum.controller;

import bybjerrum.dto.*;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.service.QuizService;
import io.javalin.http.Context;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.QuizSession;
import bybjerrum.security.AuthSessions;
import bybjerrum.utils.AvatarIds;
import io.javalin.http.BadRequestResponse;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.Setter;

@RequiredArgsConstructor
public class QuizController {

    private static final String PARTICIPANT_TOKEN_HEADER = "X-Quiz-Token";

    private final QuizService quizService;
    @Setter
    private QuizWebSocketController webSocketController;
    private final CategoryDAO categoryDAO;
    private final AuthSessions sessions;

    private record JoinRequest(String roomCode, String username, String avatarId) {}

    public void startQuiz(Context ctx) {
        ContestantQuizSession participant = createSession(ctx, false);
        QuizSession session = participant.getQuizSession();
        var firstRound = quizService.getCurrentQuestion(session.getId(), participant.getParticipantToken());

        ctx.header("Cache-Control", "no-store").status(201).json(Map.of(
                "sessionId", session.getId(),
                "participantToken", participant.getParticipantToken(),
                "round", firstRound
        ));
    }

    public void createMultiplayerRoom(Context ctx) {
        ContestantQuizSession host = createSession(ctx, true);
        QuizSession session = host.getQuizSession();
        webSocketController.awaitHost(session.getId());

        ctx.header("Cache-Control", "no-store").status(201)
                .json(new QuizWebSocketController.RoomJoin(session, host.getParticipantToken()));
    }

    public void joinMultiplayerRoom(Context ctx) {
        JoinRequest request = readSetupRequest(ctx, JoinRequest.class);
        var user = ctx.header("Authorization") == null ? null : sessions.requireUser(ctx);
        String name = user == null ? request.username() : user.getDisplayName();
        String avatarId = user == null ? AvatarIds.validate(request.avatarId()) : user.getAvatarId();
        QuizWebSocketController.RoomJoin join = webSocketController.prepareRoomJoin(request.roomCode(), name,
                user == null ? null : user.getId(), avatarId);
        ctx.header("Cache-Control", "no-store").status(200).json(join);
    }

    public void getCurrentQuestion(Context ctx) {

        int sessionId = Integer.parseInt(ctx.pathParam("sessionId"));

        var round = quizService.getCurrentQuestion(sessionId, ctx.header(PARTICIPANT_TOKEN_HEADER));

        ctx.header("Cache-Control", "no-store").json(round);
    }

    public void submitAnswer(Context ctx) {

        int sessionId = Integer.parseInt(ctx.pathParam("sessionId"));

        AnswerRequestDTO request =
                ctx.bodyAsClass(AnswerRequestDTO.class);

        if (request.getAnswerId() == null && (request.getRound() == null || request.getRound() < 1)) {
            throw new BadRequestResponse("round is required for a timeout");
        }

        QuizAnswerResponseDTO response = quizService.submitAnswer(
                sessionId,
                ctx.header(PARTICIPANT_TOKEN_HEADER),
                request.getAnswerId(), request.getRound()
        );

        ctx.header("Cache-Control", "no-store").status(200).json(response);
    }

    public void acknowledgePresentation(Context ctx) {
        int sessionId = Integer.parseInt(ctx.pathParam("sessionId"));
        int round = Integer.parseInt(ctx.pathParam("round"));
        quizService.acknowledgeSingleplayerPresentation(sessionId, ctx.header(PARTICIPANT_TOKEN_HEADER), round);
        ctx.status(202);
    }

    public void getQuizStatus(Context ctx) {

        int sessionId = Integer.parseInt(ctx.pathParam("sessionId"));

        QuizStatusDTO status = quizService.getQuizStatus(sessionId, ctx.header(PARTICIPANT_TOKEN_HEADER));

        ctx.header("Cache-Control", "no-store").json(status);
    }

    public void getRoomParticipants(Context ctx) {

        int sessionId = Integer.parseInt(ctx.pathParam("sessionId"));

        List<String> participants =
                webSocketController.getRoomParticipants(sessionId, ctx.header(PARTICIPANT_TOKEN_HEADER));

        ctx.header("Cache-Control", "no-store").json(participants);
    }

    private ContestantQuizSession createSession(Context ctx, boolean multiplayer) {
        StartQuizRequestDTO request = readSetupRequest(ctx, StartQuizRequestDTO.class);
        if (!multiplayer && request.getTeamCount() != null) {
            throw new BadRequestResponse("Holdspil kræver et multiplayerrum.");
        }
        var user = ctx.header("Authorization") == null ? null : sessions.requireUser(ctx);
        String username = user == null ? request.getUsername() : user.getDisplayName();
        String avatarId = user == null ? AvatarIds.validate(request.getAvatarId()) : user.getAvatarId();
        Long userId = user == null ? null : user.getId();
        int count = request.getNumberOfQuestions();
        if (request.getDifficulties() == null && request.getCategoryIds() == null) {
            throw new BadRequestResponse("At least one filter list is required");
        }
        List<Difficulty> difficulties = readFilter(request.getDifficulties(), "difficulties");
        List<Long> categoryIds = readFilter(request.getCategoryIds(), "categoryIds");
        List<Category> categories = categoryIds.isEmpty() ? List.of() : categoryDAO.getByIds(categoryIds);
        if (categories.size() != categoryIds.size()) {
            throw new BadRequestResponse("Invalid category ID");
        }

        return multiplayer
                ? quizService.createMultiplayerRoomWithFilters(username, count, difficulties, categories, userId,
                        request.getQuestionOrder(), avatarId, request.getTeamCount())
                : quizService.startQuizWithFilters(username, count, difficulties, categories, userId, request.getQuestionOrder(), avatarId);
    }

    private <T> T readSetupRequest(Context ctx, Class<T> type) {
        try {
            return Objects.requireNonNull(ctx.bodyAsClass(type));
        } catch (Exception e) {
            throw new BadRequestResponse("Invalid quiz request");
        }
    }

    private <T> List<T> readFilter(List<T> values, String field) {
        if (values == null) return List.of();
        if (values.isEmpty() || values.stream().anyMatch(Objects::isNull)) {
            throw new BadRequestResponse("Invalid " + field);
        }
        return values.stream().distinct().toList();
    }

}
