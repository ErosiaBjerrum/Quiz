package bybjerrum.controller;

import bybjerrum.dto.*;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.service.QuizService;
import io.javalin.http.Context;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.QuizSession;
import bybjerrum.entity.Question;
import bybjerrum.mapper.QuestionMapper;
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

    public void startQuiz(Context ctx) {
        ContestantQuizSession participant = createSession(ctx, false);

        ctx.header("Cache-Control", "no-store").status(201).json(Map.of(
                "sessionId", participant.getQuizSession().getId(),
                "participantToken", participant.getParticipantToken()
        ));
    }

    public void createMultiplayerRoom(Context ctx) {
        ContestantQuizSession host = createSession(ctx, true);
        QuizSession session = host.getQuizSession();

        ctx.header("Cache-Control", "no-store").status(201).json(Map.of(
                "sessionId", session.getId(),
                "roomCode", session.getRoomCode(),
                "participantToken", host.getParticipantToken()
        ));
    }

    public void joinMultiplayerRoom(Context ctx) {

        Map<String, String> request = ctx.bodyAsClass(Map.class);

        String roomCode = request.get("roomCode");
        String username = request.get("username");

        ContestantQuizSession participation =
                quizService.joinMultiplayerRoom(roomCode, username);
        webSocketController.notifyParticipantsUpdated(participation.getQuizSession().getId());

        ctx.header("Cache-Control", "no-store").status(200).json(Map.of(
                "sessionId", participation.getQuizSession().getId(),
                "roomCode", participation.getQuizSession().getRoomCode(),
                "participantToken", participation.getParticipantToken(),
                "totalQuestions", participation.getQuizSession().getNumberOfQuestions()
        ));
    }

    public void getCurrentQuestion(Context ctx) {

        int sessionId = Integer.parseInt(ctx.pathParam("sessionId"));

        Question question = quizService.getCurrentQuestion(sessionId, ctx.header(PARTICIPANT_TOKEN_HEADER));

        CurrentQuestionDTO response =
                QuestionMapper.toCurrentQuestionDTO(question);

        ctx.header("Cache-Control", "no-store").json(response);
    }

    public void submitAnswer(Context ctx) {

        int sessionId = Integer.parseInt(ctx.pathParam("sessionId"));

        AnswerRequestDTO request =
                ctx.bodyAsClass(AnswerRequestDTO.class);

        if (request.getAnswerId() == null) {
            throw new BadRequestResponse("answerId is required");
        }

        QuizAnswerResponseDTO response = quizService.submitAnswer(
                sessionId,
                ctx.header(PARTICIPANT_TOKEN_HEADER),
                request.getAnswerId()
        );

        ctx.header("Cache-Control", "no-store").status(200).json(response);
    }

    public void getQuizStatus(Context ctx) {

        int sessionId = Integer.parseInt(ctx.pathParam("sessionId"));

        QuizStatusDTO status = quizService.getQuizStatus(sessionId, ctx.header(PARTICIPANT_TOKEN_HEADER));

        ctx.header("Cache-Control", "no-store").json(status);
    }

    public void getRoomParticipants(Context ctx) {

        int sessionId = Integer.parseInt(ctx.pathParam("sessionId"));

        List<String> participants =
                quizService.getRoomParticipants(sessionId, ctx.header(PARTICIPANT_TOKEN_HEADER));

        ctx.header("Cache-Control", "no-store").json(participants);
    }

    private ContestantQuizSession createSession(Context ctx, boolean multiplayer) {
        StartQuizRequestDTO request = ctx.bodyAsClass(StartQuizRequestDTO.class);
        String username = request.getUsername();
        int count = request.getNumberOfQuestions();
        List<Difficulty> difficulties = readFilter(request.getDifficulties(), request.getDifficulty(), "difficulties");
        List<Long> categoryIds = readFilter(request.getCategoryIds(), request.getCategoryId(), "categoryIds");
        List<Category> categories = categoryIds.isEmpty() ? List.of() : categoryDAO.getByIds(categoryIds);
        if (categories.size() != categoryIds.size()) {
            throw new BadRequestResponse("Invalid category ID");
        }

        if (request.getDifficulties() == null && request.getCategoryIds() == null) {
            Category category = categories.isEmpty() ? null : categories.getFirst();
            return multiplayer
                    ? quizService.createMultiplayerRoom(username, count, request.getDifficulty(), category)
                    : quizService.startQuiz(username, count, request.getDifficulty(), category);
        }
        return multiplayer
                ? quizService.createMultiplayerRoomWithFilters(username, count, difficulties, categories)
                : quizService.startQuizWithFilters(username, count, difficulties, categories);
    }

    private <T> List<T> readFilter(List<T> values, T legacyValue, String field) {
        if (values == null) return legacyValue == null ? List.of() : List.of(legacyValue);
        if (legacyValue != null || values.isEmpty() || values.stream().anyMatch(Objects::isNull)) {
            throw new BadRequestResponse("Invalid " + field);
        }
        return values.stream().distinct().toList();
    }

}
