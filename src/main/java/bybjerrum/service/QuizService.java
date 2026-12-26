package bybjerrum.service;

import bybjerrum.dto.QuizAnswerResponseDTO;
import bybjerrum.dto.QuizRoundDTO;
import bybjerrum.dto.StartQuizRequestDTO;
import bybjerrum.dto.TeamSetupDTO;
import bybjerrum.entity.*;
import bybjerrum.mapper.AnswerOptions;
import bybjerrum.mapper.QuestionMapper;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import jakarta.persistence.EntityManager;

import bybjerrum.dao.ContestantQuizSessionDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.dao.QuestionHistoryDAO.Presentation;
import bybjerrum.dao.QuizSessionDAO;
import bybjerrum.dto.QuizStatusDTO;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.HttpResponseException;
import io.javalin.http.NotFoundResponse;
import lombok.RequiredArgsConstructor;

import static bybjerrum.entity.QuizQuestionReceipt.MAX_ROUNDS;

@RequiredArgsConstructor
public class QuizService {

    public static final long QUESTION_DURATION_MS = 30_000;
    public static final String ACCOUNT_ALREADY_IN_ROOM = "ACCOUNT_ALREADY_IN_ROOM";

    private final QuizSessionDAO quizSessionDAO;
    private final ContestantQuizSessionDAO contestantQuizSessionDAO;
    private final QuestionDAO questionDAO;
    private final PersonalizedQuestionSelection questionSelection;
    private final QuestionPresentationService presentations;
    private final InstantSource clock;
    private static final int MAX_PLAYERS = 16;
    private static final int MIN_PLAYERS = 2;

    public ContestantQuizSession startQuizWithFilters(String username, int numberOfQuestions,
                                           List<Difficulty> difficulties, List<Category> categories) {
        return startQuizWithFilters(username, numberOfQuestions, difficulties, categories, null);
    }

    public ContestantQuizSession startQuizWithFilters(String username, int numberOfQuestions,
                                           List<Difficulty> difficulties, List<Category> categories, Long userId) {
        return startQuizWithFilters(username, numberOfQuestions, difficulties, categories, userId, null);
    }

    public ContestantQuizSession startQuizWithFilters(String username, int numberOfQuestions,
                                           List<Difficulty> difficulties, List<Category> categories, Long userId,
                                           QuestionOrder questionOrder) {
        return startQuizWithFilters(username, numberOfQuestions, difficulties, categories, userId, questionOrder, null);
    }

    public ContestantQuizSession startQuizWithFilters(String username, int numberOfQuestions,
                                           List<Difficulty> difficulties, List<Category> categories, Long userId,
                                           QuestionOrder questionOrder, String avatarId) {
        QuizSession session = sessionWithSettings(username, numberOfQuestions, difficulties, categories);
        session.setQuestionOrder(questionOrder == null ? QuestionOrder.ASCENDING : questionOrder);
        List<Question> candidates = questionDAO.getQuestionsForFilters(difficulties, categories);
        List<Question> questions = questionSelection.select(candidates, numberOfQuestions,
                userId == null ? List.of() : List.of(userId));
        requireQuestionCount(questions.size(), numberOfQuestions, "Not enough questions available");
        orderQuestions(questions, session.getQuestionOrder());
        session.setQuestions(questions);
        return quizSessionDAO.createSingleplayer(session, new Contestant(username, avatarId), userId);
    }

    private void orderQuestions(List<Question> questions, QuestionOrder order) {
        // Selection already shuffles the questions. Stable sorting preserves random order within each difficulty.
        if (order == QuestionOrder.ASCENDING) {
            questions.sort(Comparator.comparingInt(question -> question.getDifficulty().getBasePoints()));
        }
    }

    private QuizSession sessionWithSettings(String username, int numberOfQuestions,
                                            List<Difficulty> difficulties, List<Category> categories) {
        validateSettings(username, numberOfQuestions);
        if (categories.stream().anyMatch(category -> !category.isActive())) {
            throw new BadRequestResponse("En valgt kategori er ikke længere aktiv.");
        }
        Difficulty difficulty = difficulties.size() == 1 ? difficulties.getFirst() : null;
        Category category = categories.size() == 1 ? categories.getFirst() : null;
        return new QuizSession(numberOfQuestions, difficulty, category);
    }

    private void requireQuestionCount(long available, int requested, String message) {
        if (available < requested) {
            throw new BadRequestResponse(message, Map.of("code", "NOT_ENOUGH_QUESTIONS"));
        }
    }

    private void validateSettings(String username, int numberOfQuestions) {
        if (username == null || username.isBlank()) {
            throw new BadRequestResponse("Username is required");
        }

        if (numberOfQuestions != 5 &&
                numberOfQuestions != 10 &&
                numberOfQuestions != 15 &&
                numberOfQuestions != 20 &&
                numberOfQuestions != 30 &&
                numberOfQuestions != 50) {

            throw new BadRequestResponse(
                    "Number of questions must be 5, 10, 15, 20, 30 or 50");
        }

    }


    public QuizRoundDTO getCurrentQuestion(int sessionId, String participantToken) {
        return withLockedSingleplayer(sessionId, participantToken, (session, participation) -> {
            int index = session.getCurrentQuestionIndex();
            var question = QuestionMapper.toCurrentQuestionDTO(session.getQuestions().get(index), sessionId, index);
            long now = clock.millis();
            if (session.getAnswerStartMillis() == null) {
                session.setAnswerStartMillis(now);
            }
            long start = session.getAnswerStartMillis();
            return new QuizRoundDTO(question, new QuizRoundDTO.Progress(index + 1, session.getNumberOfQuestions()),
                    now, start, start + QUESTION_DURATION_MS);
        });
    }

    private boolean isCorrectAnswer(Question question, Long answerId) {

        for (Answer answer : question.getAnswers()) {

            if (answer.getId().equals(answerId)) {

                return answer.isCorrect();
            }
        }

        throw new IllegalArgumentException("Invalid answer ID");
    }


    static int calculatePoints(Difficulty difficulty, Long elapsedMillis) {
        if (elapsedMillis == null || elapsedMillis < 0 || elapsedMillis > QUESTION_DURATION_MS) {
            return 0;
        }
        return (int) Math.round(difficulty.getMaxPoints() * (1 - elapsedMillis / (2.0 * QUESTION_DURATION_MS)));
    }

    public void acknowledgeSingleplayerPresentation(int sessionId, String participantToken, int round) {
        var participation = getParticipant(sessionId, participantToken);
        QuizSession session = participation.getQuizSession();
        requireSingleplayerSession(session);
        boolean roundStarted = !session.isFinished() && session.getAnswerStartMillis() != null;
        int lastDeliveredRound = session.getCurrentQuestionIndex() + (roundStarted ? 1 : 0);
        if (round < 1 || round > MAX_ROUNDS || round > lastDeliveredRound) {
            throw new BadRequestResponse("Ugyldig runde.");
        }
        if (participation.getUser() == null) return;
        Long questionId = quizSessionDAO.getQuestionIdForRound(sessionId, round);
        if (questionId == null) throw new BadRequestResponse("Ugyldig runde.");
        presentations.enqueue(presentationFor(participation, round, questionId));
    }

    public void acknowledgeMultiplayerPresentation(Presentation presentation) {
        presentations.enqueue(presentation);
    }

    private static Presentation presentationFor(ContestantQuizSession participation, int round, long questionId) {
        User user = participation.getUser();
        return user == null ? null : new Presentation(participation.getQuizSession().getId(), user.getId(), round, questionId);
    }

    private record AcceptedAnswer(QuizAnswerResponseDTO feedback, Presentation presentation) {}


    public QuizAnswerResponseDTO submitAnswer(int sessionId, String participantToken, Long answerId, Integer round) {
        long receivedAt = clock.millis();
        var accepted = withLockedSingleplayer(sessionId, participantToken, (session, participation) ->
                applySingleplayerAnswer(session, participation, answerId, round, receivedAt));
        presentations.enqueue(accepted.presentation());
        return accepted.feedback();
    }

    private <T> T withLockedSingleplayer(int sessionId, String participantToken,
                                       BiFunction<QuizSession, ContestantQuizSession, T> action) {
        requireSingleplayerSession(getParticipant(sessionId, participantToken).getQuizSession());
        return contestantQuizSessionDAO.withLockedQuizParticipation(sessionId, (session, participation) -> {
            if (participation == null || !participantToken.equals(participation.getParticipantToken())) {
                throw new ForbiddenResponse("Invalid participant token");
            }
            requireSingleplayerSession(session);
            if (session.isFinished()) {
                throw new IllegalArgumentException("Quiz already finished");
            }
            return action.apply(session, participation);
        });
    }

    private void requireSingleplayerSession(QuizSession session) {
        if (session.getHostContestantId() != null) {
            throw new NotFoundResponse("Singleplayer session not found");
        }
    }


    private AcceptedAnswer applySingleplayerAnswer(
            QuizSession session, ContestantQuizSession participation, Long answerId, Integer round, long receivedAt) {
        int index = session.getCurrentQuestionIndex();
        if (session.getAnswerStartMillis() == null || (round != null && round != index + 1)) {
            throw AnswerRejection.QUESTION_NOT_ACTIVE.response();
        }
        Question question = session.getQuestions().get(index);
        var options = AnswerOptions.forRound(session.getId(), index, question);
        Answer selected = answerId == null ? null : options.get(answerId);
        if (answerId != null && selected == null) {
            throw new IllegalArgumentException("Invalid answer ID");
        }
        long elapsedMillis = receivedAt - session.getAnswerStartMillis();
        boolean timedOut = elapsedMillis > QUESTION_DURATION_MS;
        if (answerId == null && !timedOut) {
            throw new BadRequestResponse("Question deadline has not passed");
        }
        boolean correct = selected != null && !timedOut && selected.isCorrect();
        Answer correctAnswer = findCorrectAnswer(question);
        int pointsEarned = correct ? calculatePoints(question.getDifficulty(), elapsedMillis) : 0;
        participation.setScore(participation.getScore() + pointsEarned);

        session.setCurrentQuestionIndex(index + 1);
        if (session.getCurrentQuestionIndex() >= session.getQuestions().size()) {
            session.setFinished(true);
        } else {
            session.setAnswerStartMillis(null);
        }

        var feedback = new QuizAnswerResponseDTO(
                correct,
                timedOut,
                correctAnswer.getText(),
                AnswerOptions.idFor(options, correctAnswer),
                pointsEarned,
                participation.getScore(),
                session.isFinished(),
                session.isFinished() ? maxScore(session) : null
        );
        return new AcceptedAnswer(feedback, presentationFor(participation, index + 1, question.getId()));
    }

    public QuizStatusDTO getQuizStatus(int sessionId, String participantToken) {
        ContestantQuizSession participation = getParticipant(sessionId, participantToken);
        QuizSession session = participation.getQuizSession();
        requireSingleplayerSession(session);

        return new QuizStatusDTO(
                session.getId(),
                participation.getContestant().getUsername(),
                participation.getScore(),
                session.getCurrentQuestionIndex(),
                session.getNumberOfQuestions(),
                session.isFinished(),
                maxScore(getQuizSession(sessionId))
        );
    }


    private int maxScore(QuizSession session) {
        boolean historicalResult = session.isFinished() && session.getAnswerStartMillis() == null;
        return session.getQuestions().stream()
                .mapToInt(question -> historicalResult ? question.getDifficulty().getBasePoints()
                        : question.getDifficulty().getMaxPoints())
                .sum();
    }

    public ContestantQuizSession createMultiplayerRoomWithFilters(String username, int numberOfQuestions,
                                                        List<Difficulty> difficulties, List<Category> categories) {
        return createMultiplayerRoomWithFilters(username, numberOfQuestions, difficulties, categories, null);
    }

    public ContestantQuizSession createMultiplayerRoomWithFilters(String username, int numberOfQuestions,
                                                        List<Difficulty> difficulties, List<Category> categories,
                                                        Long userId) {
        return createMultiplayerRoomWithFilters(username, numberOfQuestions, difficulties, categories, userId, null, null);
    }

    public ContestantQuizSession createMultiplayerRoomWithFilters(String username, int numberOfQuestions,
                                                        List<Difficulty> difficulties, List<Category> categories,
                                                        Long userId, QuestionOrder questionOrder, String avatarId) {
        return createMultiplayerRoomWithFilters(username, numberOfQuestions, difficulties, categories,
                userId, questionOrder, avatarId, null);
    }

    public ContestantQuizSession createMultiplayerRoomWithFilters(String username, int numberOfQuestions,
                                                        List<Difficulty> difficulties, List<Category> categories,
                                                        Long userId, QuestionOrder questionOrder, String avatarId,
                                                        Integer teamCount) {
        String name = validateMultiplayerName(username);
        QuizSession session = sessionWithSettings(name, numberOfQuestions, difficulties, categories);
        TeamService.initialize(session, teamCount);
        requireQuestionCount(questionDAO.countQuestionsForFilters(difficulties, categories), numberOfQuestions,
                "Not enough questions available");
        session.getDifficultyFilters().addAll(difficulties);
        session.getCategoryFilters().addAll(categories);
        session.setQuestions(new ArrayList<>());
        session.setQuestionOrder(questionOrder == null ? QuestionOrder.ASCENDING : questionOrder);
        return quizSessionDAO.createMultiplayerRoom(session, new Contestant(name, avatarId), userId);
    }

    public QuizSession requireJoinableRoom(String roomCode, String username) {
        return requireJoinableRoom(roomCode, username, null);
    }

    public QuizSession requireJoinableRoom(String roomCode, String username, Long userId) {
        QuizSession session = quizSessionDAO.getByRoomCode(roomCode);
        if (session == null) {
            throw new NotFoundResponse("Room not found", Map.of("code", "ROOM_NOT_FOUND"));
        }
        availableRoomName(session, validateMultiplayerName(username), userId,
                contestantQuizSessionDAO.getAllBySessionId(session.getId()));
        return session;
    }

    private static String trimMultiplayerName(String username) {
        return username.replaceAll("(?U)^\\s+|\\s+$", "");
    }

    private static String validateMultiplayerName(String username) {
        String name = username == null ? "" : trimMultiplayerName(username);
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 15) {
            throw new BadRequestResponse("Spillernavnet skal være mellem 1 og 15 tegn.",
                    Map.of("code", "INVALID_PLAYER_NAME"));
        }
        return name;
    }

    private String availableRoomName(QuizSession session, String username, Long userId,
                                     List<ContestantQuizSession> participants) {
        if (session == null || session.getHostContestantId() == null) {
            throw new NotFoundResponse("Multiplayer room not found");
        }
        if (session.getPhase() != QuizPhase.LOBBY) {
            throw new BadRequestResponse("Quiz has already started", Map.of("code", "ROOM_ALREADY_STARTED"));
        }

        if (userId != null && participants.stream()
                .anyMatch(player -> player.getUser() != null && userId.equals(player.getUser().getId()))) {
            throw new HttpResponseException(409, "Din konto deltager allerede i dette quizrum.",
                    Map.of("code", ACCOUNT_ALREADY_IN_ROOM));
        }
        List<String> names = participants.stream().map(p -> trimMultiplayerName(p.getContestant().getUsername())).toList();

        if (userId == null && nameTaken(names, username)) {
            throw new BadRequestResponse("Spillernavnet er allerede i brug i rummet.", Map.of("code", "PLAYER_NAME_TAKEN"));
        }

        if (participants.size() >= MAX_PLAYERS) {
            throw new BadRequestResponse("Room is full", Map.of("code", "ROOM_FULL"));
        }
        String availableName = username;
        for (int number = 2; nameTaken(names, availableName); number++) {
            String suffix = " (" + number + ")";
            int length = Math.min(username.codePointCount(0, username.length()), 15 - suffix.length());
            availableName = username.substring(0, username.offsetByCodePoints(0, length)).stripTrailing() + suffix;
        }
        return availableName;
    }

    private boolean nameTaken(List<String> names, String candidate) {
        return names.stream().anyMatch(candidate::equalsIgnoreCase);
    }

    public ContestantQuizSession joinMultiplayerRoom(int sessionId, String username, String participantToken) {
        return joinMultiplayerRoom(sessionId, username, participantToken, null);
    }

    public ContestantQuizSession joinMultiplayerRoom(int sessionId, String username, String participantToken, Long userId) {
        return joinMultiplayerRoom(sessionId, username, participantToken, userId, null);
    }

    public ContestantQuizSession joinMultiplayerRoom(int sessionId, String username, String participantToken, Long userId, String avatarId) {
        String name = validateMultiplayerName(username);
        return contestantQuizSessionDAO.admitToRoom(sessionId, participantToken, userId, avatarId,
                (session, participants) -> availableRoomName(session, name, userId, participants));
    }

    public List<String> getRoomParticipants(int sessionId, String participantToken, Set<String> connectedTokens) {
        QuizSession session = requireRoomParticipant(sessionId, participantToken).getQuizSession();
        return connectedPlayers(session, connectedTokens, contestantQuizSessionDAO.getAllBySessionId(sessionId)).stream()
                .map(player -> player.getContestant().getUsername()).toList();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LobbyStatus(List<String> participants, boolean canStart, Map<String, String> avatarIds,
                              Integer teamCount, List<String> teamNames, Map<String, Integer> participantIds,
                              List<String> pendingNames, Boolean configuring, Integer numberOfQuestions) {}

    public LobbyStatus getLobbyStatus(int sessionId, Set<String> connectedTokens) {
        return getLobbyStatus(sessionId, connectedTokens, Set.of(), null);
    }

    public LobbyStatus getLobbyStatus(int sessionId, Set<String> connectedTokens,
                                      Set<String> pendingTokens, Boolean configuring) {
        QuizSession session = getMultiplayerRoom(sessionId);
        var all = contestantQuizSessionDAO.getAllBySessionId(sessionId);
        var players = connectedPlayers(session, connectedTokens, all);
        var pendingNames = all.stream().filter(player -> pendingTokens.contains(player.getParticipantToken()))
                .sorted(Comparator.comparingInt(player -> player.getContestant().getId()))
                .map(player -> player.getContestant().getUsername()).toList();
        boolean hostConnected = players.stream()
                .anyMatch(player -> player.getContestant().getId() == session.getHostContestantId());
        long ready = players.stream().filter(player -> !pendingTokens.contains(player.getParticipantToken())).count();
        Integer count = session.getTeamCount();
        boolean canStart = session.getPhase() == QuizPhase.LOBBY && hostConnected && !Boolean.TRUE.equals(configuring)
                && (count == null ? ready >= MIN_PLAYERS : ready >= count && players.size() == all.size());
        Map<String, Integer> ids = null;
        if (count != null) {
            ids = new LinkedHashMap<>();
            for (var player : players) ids.put(player.getContestant().getUsername(), player.getId());
        }
        return new LobbyStatus(players.stream().map(player -> player.getContestant().getUsername()).toList(),
                canStart, playerAvatars(players), count, count == null ? null : session.getTeamNames(), ids,
                configuring == null ? null : pendingNames, configuring, configuring == null ? null : session.getNumberOfQuestions());
    }

    public QuizSessionDAO.ReplayRoom replayRoom(int sessionId, String hostToken, Set<String> connectedTokens) {
        return quizSessionDAO.replayRoom(sessionId, hostToken, connectedTokens);
    }

    public record ReplayPreview(int newQuestions, int totalQuestions, boolean enoughQuestions) {}

    private record ReplayFilters(List<Difficulty> difficulties, List<Category> categories) {}

    private ReplayFilters replayFilters(EntityManager em, QuizSession room, StartQuizRequestDTO request) {
        if (request.getTeamCount() != null && !request.getTeamCount().equals(room.getTeamCount())) {
            throw new BadRequestResponse("Antallet af hold er låst i dette rum.");
        }
        validateSettings("Vært", request.getNumberOfQuestions());
        if (request.getDifficulties() == null || request.getDifficulties().isEmpty()
                || request.getDifficulties().stream().anyMatch(Objects::isNull) || request.getCategoryIds() == null
                || request.getCategoryIds().isEmpty() || request.getCategoryIds().stream().anyMatch(Objects::isNull)) {
            throw new BadRequestResponse("Vælg mindst én sværhedsgrad og kategori.");
        }
        var difficulties = request.getDifficulties().stream().distinct().toList();
        var categories = request.getCategoryIds().stream().distinct().map(id -> em.find(Category.class, id)).toList();
        if (categories.stream().anyMatch(category -> category == null || !category.isActive())) {
            throw new BadRequestResponse("Ugyldig eller inaktiv kategori.");
        }
        return new ReplayFilters(difficulties, categories);
    }

    public ReplayPreview previewReplay(int sessionId, String token, StartQuizRequestDTO request) {
        return quizSessionDAO.withLockedRoomParticipants(sessionId, (em, room, players) -> {
            requireReplayConfiguration(room, findParticipant(players, token));
            var filters = replayFilters(em, room, request);
            var candidates = questionDAO.getQuestionsForFilters(em, filters.difficulties(), filters.categories());
            var history = new RoomQuestionHistory(quizSessionDAO.previouslyPresentedQuestionIds(em, room));
            int amount = request.getNumberOfQuestions();
            return new ReplayPreview(Math.min(amount, history.unseen(candidates).size()), amount, candidates.size() >= amount);
        });
    }

    public void configureReplay(int sessionId, String token, StartQuizRequestDTO request) {
        quizSessionDAO.withLockedRoomParticipants(sessionId, (em, room, players) -> {
            requireReplayConfiguration(room, findParticipant(players, token));
            var filters = replayFilters(em, room, request);
            int amount = request.getNumberOfQuestions();
            requireQuestionCount(questionDAO.getQuestionsForFilters(em, filters.difficulties(), filters.categories()).size(),
                    amount, "Der er ikke nok spørgsmål til dine valg. Prøv færre spørgsmål eller et bredere filter.");
            room.setNumberOfQuestions(amount);
            room.getDifficultyFilters().clear();
            room.getDifficultyFilters().addAll(filters.difficulties());
            room.getCategoryFilters().clear();
            room.getCategoryFilters().addAll(filters.categories());
            room.setDifficulty(filters.difficulties().size() == 1 ? filters.difficulties().getFirst() : null);
            room.setCategory(filters.categories().size() == 1 ? filters.categories().getFirst() : null);
            room.setQuestionOrder(request.getQuestionOrder() == null ? QuestionOrder.ASCENDING : request.getQuestionOrder());
            return null;
        });
    }

    private void requireReplayConfiguration(QuizSession room, ContestantQuizSession participant) {
        requireMultiplayerRoom(room);
        if (participant.getContestant().getId() != room.getHostContestantId()) {
            throw new ForbiddenResponse("Kun værten kan konfigurere quizzen.");
        }
        if (room.getRoomSeriesId() == null || room.getPhase() != QuizPhase.LOBBY || room.getNumberOfQuestions() != 0) {
            throw new BadRequestResponse("Quizzen kan ikke konfigureres.");
        }
    }

    private Map<String, String> playerAvatars(List<ContestantQuizSession> players) {
        Map<String, String> avatars = new LinkedHashMap<>();
        for (var player : players) {
            var contestant = player.getContestant();
            if (contestant.getAvatarId() != null) avatars.put(contestant.getUsername(), contestant.getAvatarId());
        }
        return avatars;
    }

    private List<ContestantQuizSession> connectedPlayers(QuizSession session, Set<String> connectedTokens,
                                                        List<ContestantQuizSession> players) {
        int hostId = session.getHostContestantId();
        return players.stream()
                .filter(p -> !p.isLeftGame() && connectedTokens.contains(p.getParticipantToken()))
                .sorted(Comparator.comparing(participation -> participation.getContestant().getId() != hostId))
                .toList();
    }

    public ContestantQuizSession requireRoomParticipant(int sessionId, String participantToken) {
        ContestantQuizSession participant = getParticipant(sessionId, participantToken);
        if (participant.getQuizSession().getHostContestantId() == null) {
            throw new NotFoundResponse("Multiplayer room not found");
        }
        return participant;
    }

    public record RoomPlayer(String token, int contestantId, String name) {}

    public List<RoomPlayer> getRoomPlayers(int sessionId) {
        return contestantQuizSessionDAO.getAllBySessionId(sessionId).stream()
                .filter(player -> !player.isLeftGame())
                .map(player -> new RoomPlayer(player.getParticipantToken(), player.getContestant().getId(),
                        player.getContestant().getUsername()))
                .sorted(Comparator.comparingInt(RoomPlayer::contestantId)).toList();
    }

    public void transferHost(int sessionId, String token) {
        quizSessionDAO.withLockedRoomParticipants(sessionId, (room, players) -> {
            requireMultiplayerRoom(room).setHostContestantId(findParticipant(players, token).getContestant().getId());
            return null;
        });
    }

    public void removeRoomPlayer(int sessionId, String token) {
        var player = requireRoomParticipant(sessionId, token);
        if (player.getQuizSession().getPhase() == QuizPhase.FINISHED) return;
        if (player.getTeamNumber() == null) {
            contestantQuizSessionDAO.delete(player);
            return;
        }
        // Keep the accepted answer until the round is scored, and the score for all later standings.
        quizSessionDAO.withLockedRoomParticipants(sessionId, (room, players) -> {
            findParticipant(players, token).setLeftGame(true);
            return null;
        });
    }

    public Long getRegisteredOption(int sessionId, String token) {
        var player = requireRoomParticipant(sessionId, token);
        if (!player.isAnsweredCurrentQuestion() || player.getSelectedAnswerId() == null) return null;
        var session = getMultiplayerRoom(sessionId);
        var question = session.getQuestions().get(session.getCurrentQuestionIndex());
        return AnswerOptions.forRound(sessionId, session.getCurrentQuestionIndex(), question).entrySet().stream()
                .filter(option -> option.getValue().getId().equals(player.getSelectedAnswerId()))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
    }

    public void finishRoomEarly(int sessionId, String token) {
        quizSessionDAO.withLockedRoomParticipants(sessionId, (room, players) -> {
            if (findParticipant(players, token).getContestant().getId() != room.getHostContestantId()) {
                throw new ForbiddenResponse("Kun værten kan afslutte quizzen.");
            }
            markFinished(room);
            room.setReplayAvailable(true);
            return null;
        });
    }

    public QuizSession startMultiplayerQuiz(int sessionId, String participantToken, Set<String> connectedTokens) {
        return startMultiplayerQuiz(sessionId, participantToken, connectedTokens, connectedTokens);
    }

    public QuizSession startMultiplayerQuiz(int sessionId, String participantToken, Set<String> connectedTokens,
                                             Set<String> retainedTokens) {
        return startMultiplayerQuiz(sessionId, participantToken, connectedTokens, retainedTokens, null).session();
    }

    public record Team(int number, String name) {}
    public record StartedQuiz(QuizSession session, Map<String, Team> teamsByToken) {}

    public StartedQuiz startMultiplayerQuiz(int sessionId, String participantToken, Set<String> connectedTokens,
                                            Set<String> retainedTokens, TeamSetupDTO setup) {
        Map<String, Team> teams = new LinkedHashMap<>();
        var quiz = quizSessionDAO.startMultiplayerRoom(sessionId, connectedTokens, retainedTokens, (em, session, players) -> {
            if (session == null || session.getHostContestantId() == null) {
                throw new NotFoundResponse("Quizrummet findes ikke.");
            }
            boolean isHost = players.stream().anyMatch(player -> player.getParticipantToken().equals(participantToken)
                    && player.getContestant().getId() == session.getHostContestantId());
            if (!isHost) throw new ForbiddenResponse("Kun værten kan starte quizzen.");
            if (session.getPhase() != QuizPhase.LOBBY) throw new BadRequestResponse("Quizzen er allerede startet.");
            if (session.getNumberOfQuestions() == 0) throw new BadRequestResponse("Værten gør en ny quiz klar.");
            if (players.size() < MIN_PLAYERS) throw new BadRequestResponse("Der skal være mindst 2 spillere for at starte.");
            if (session.getTeamCount() != null && !connectedTokens.equals(retainedTokens)) {
                throw new BadRequestResponse("Afvent gentilslutning eller udløb af de reserverede pladser.");
            }
            TeamService.assign(session, players, setup);
            if (session.getTeamCount() != null) {
                for (var player : players) {
                    int number = player.getTeamNumber();
                    teams.put(player.getParticipantToken(), new Team(number, session.getTeamNames().get(number - 1)));
                }
            }

            var userIds = players.stream()
                    .filter(player -> player.getUser() != null)
                    .map(player -> player.getUser().getId()).toList();
            // Older lobbies only stored their selected questions. Those are their known candidate pool.
            List<Question> candidates = session.getQuestions().isEmpty()
                    ? questionDAO.getQuestionsForFilters(em, session.getDifficultyFilters(), session.getCategoryFilters())
                    : session.getQuestions().stream()
                            .filter(question -> question.getCategory() == null || question.getCategory().isActive()).toList();
            int amount = session.getNumberOfQuestions();
            requireQuestionCount(candidates.size(), amount, "Der er ikke længere nok spørgsmål til de valgte filtre.");
            var history = new RoomQuestionHistory(quizSessionDAO.previouslyPresentedQuestionIds(em, session));
            List<Question> fresh = history.unseen(candidates);
            List<Question> questions;
            if (fresh.size() >= amount) {
                questions = questionSelection.select(fresh, amount, userIds, em);
            } else {
                questions = new ArrayList<>(fresh);
                questions.addAll(history.repetitions(candidates, amount - fresh.size()));
                Collections.shuffle(questions);
            }
            orderQuestions(questions, session.getQuestionOrder());
            return questions;
        });
        return new StartedQuiz(quiz, teams);
    }

    private ContestantQuizSession getParticipant(
            int sessionId, String participantToken) {

        if (participantToken == null || participantToken.isBlank()) {
            throw new ForbiddenResponse("Invalid participant token");
        }
        ContestantQuizSession participation =
                contestantQuizSessionDAO.getByToken(participantToken);

        if (participation == null || participation.isLeftGame() ||
                participation.getQuizSession().getId() != sessionId) {
            throw new ForbiddenResponse("Invalid participant token");
        }

        return participation;
    }

    public void submitMultiplayerAnswer(
            int sessionId, String participantToken, Long answerId, long elapsedMillis) {
        Presentation presentation = quizSessionDAO.withLockedRoomParticipants(sessionId, (room, players) ->
                registerMultiplayerAnswer(requireMultiplayerRoom(room), findParticipant(players, participantToken),
                        answerId, elapsedMillis));
        presentations.enqueue(presentation);
    }

    public enum AnswerRejection {
        INVALID_ANSWER_ID("Invalid answer ID"),
        QUESTION_NOT_STARTED("Question is not open for answers yet"),
        QUESTION_DEADLINE_PASSED("Question deadline has passed"),
        QUESTION_NOT_ACTIVE("Question is not active"),
        ALREADY_ANSWERED("Already answered");

        private final String message;

        AnswerRejection(String message) {
            this.message = message;
        }

        public BadRequestResponse response() {
            return new BadRequestResponse(message, Map.of("code", name()));
        }
    }

    private Presentation registerMultiplayerAnswer(QuizSession session, ContestantQuizSession participation,
                                                      Long answerId, long elapsedMillis) {
        if (session.getPhase() != QuizPhase.QUESTION) {
            throw AnswerRejection.QUESTION_NOT_ACTIVE.response();
        }
        if (elapsedMillis < 0 || elapsedMillis > QUESTION_DURATION_MS) {
            throw AnswerRejection.QUESTION_DEADLINE_PASSED.response();
        }

        if (participation.isAnsweredCurrentQuestion()) {
            throw AnswerRejection.ALREADY_ANSWERED.response();
        }

        Question question = session.getQuestions()
                .get(session.getCurrentQuestionIndex());

        Answer selected = AnswerOptions.forRound(session.getId(), session.getCurrentQuestionIndex(), question).get(answerId);
        if (selected == null) {
            throw AnswerRejection.INVALID_ANSWER_ID.response();
        }

        participation.setSelectedAnswerId(selected.getId());
        participation.setAnswerElapsedMillis(elapsedMillis);
        participation.setAnsweredCurrentQuestion(true);

        return presentationFor(participation, session.getCurrentQuestionIndex() + 1, question.getId());
    }

    public boolean haveAllParticipantsAnswered(int sessionId) {
        return haveAllParticipantsAnswered(sessionId, null);
    }

    public boolean haveAllParticipantsAnswered(int sessionId, Set<String> activeTokens) {
        List<ContestantQuizSession> participants =
                contestantQuizSessionDAO.getAllBySessionId(sessionId);

        participants = participants.stream().filter(p -> !p.isLeftGame())
                .filter(p -> activeTokens == null || activeTokens.contains(p.getParticipantToken())).toList();

        if (participants.isEmpty()) {
            return false;
        }

        for (ContestantQuizSession participant : participants) {
            if (!participant.isAnsweredCurrentQuestion()) {
                return false;
            }
        }

        return true;
    }

    public record PlayerAnswer(String name, Long answerId,
                               @JsonInclude(JsonInclude.Include.NON_NULL) Integer teamNumber) {}
    public record RoundFeedback(long correctAnswerId, int current, int total, Set<String> correctTokens,
                                Map<String, PlayerAnswer> playerAnswers) {}

    public RoundFeedback finishMultiplayerQuestion(int sessionId) {
        return quizSessionDAO.withLockedRoomParticipants(sessionId, this::scoreMultiplayerQuestion);
    }

    public RoundFeedback finishMultiplayerQuestionOnTimeout(int sessionId, int questionIndex) {
        return quizSessionDAO.withLockedRoomParticipants(sessionId, (session, participants) -> {
            if (session == null || session.getPhase() != QuizPhase.QUESTION
                    || session.getCurrentQuestionIndex() != questionIndex) return null;
            return scoreMultiplayerQuestion(session, participants);
        });
    }

    private RoundFeedback scoreMultiplayerQuestion(QuizSession session, List<ContestantQuizSession> participants) {
        if (session == null || session.getPhase() != QuizPhase.QUESTION) {
            throw new BadRequestResponse("Question is not active");
        }

        Question question = session.getQuestions()
                .get(session.getCurrentQuestionIndex());

        Set<String> correctTokens = new HashSet<>();
        Map<String, PlayerAnswer> playerAnswers = new LinkedHashMap<>();
        var options = AnswerOptions.forRound(session.getId(), session.getCurrentQuestionIndex(), question);
        for (ContestantQuizSession participant : participants) {
            if (participant.isLeftGame() && !participant.isAnsweredCurrentQuestion()) continue;
            Long answerId = participant.getSelectedAnswerId();
            Long optionId = answerId == null ? null : options.entrySet().stream()
                    .filter(option -> option.getValue().getId().equals(answerId))
                    .map(Map.Entry::getKey).findFirst().orElseThrow();
            playerAnswers.put(participant.getParticipantToken(),
                    new PlayerAnswer(participant.getContestant().getUsername(), optionId, participant.getTeamNumber()));

            if (answerId != null && isCorrectAnswer(question, answerId)) {
                correctTokens.add(participant.getParticipantToken());
                int points = calculatePoints(question.getDifficulty(), participant.getAnswerElapsedMillis());

                participant.setScore(participant.getScore() + points);
            }
        }

        session.setPhase(QuizPhase.RESULT);
        return new RoundFeedback(AnswerOptions.idFor(options, findCorrectAnswer(question)),
                session.getCurrentQuestionIndex() + 1, session.getNumberOfQuestions(), correctTokens, playerAnswers);
    }

    public record Standing(String name, int score, int rank, String avatarId,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Integer teamNumber,
                           @JsonInclude(JsonInclude.Include.NON_NULL) List<TeamService.Member> members) {
        public Standing(String name, int score, int rank) {
            this(name, score, rank, null, null, null);
        }
    }

    public List<Standing> getMultiplayerStandings(int sessionId) {
        return getMultiplayerStandings(sessionId, Set.of());
    }

    public List<Standing> getMultiplayerStandings(int sessionId, Set<String> formerHosts) {
        var players = contestantQuizSessionDAO.getAllBySessionId(sessionId);
        if (players.isEmpty()) return List.of();
        QuizSession session = players.getFirst().getQuizSession();
        if (session.getTeamCount() != null) return TeamService.standings(session, players, formerHosts);
        return TeamService.rank(players.stream()
                .filter(player -> !formerHosts.contains(player.getParticipantToken()))
                .map(p -> new Standing(p.getContestant().getUsername(), p.getScore(), 0,
                        p.getContestant().getAvatarId(), null, null))
                .toList());
    }

    public QuizSession requireMultiplayerResult(int sessionId, String participantToken) {
        QuizSession session = getMultiplayerRoom(sessionId);
        validateMultiplayerResult(session, getParticipant(sessionId, participantToken));
        return session;
    }

    private void validateMultiplayerResult(QuizSession session, ContestantQuizSession participant) {
        if (participant.getContestant().getId() != session.getHostContestantId()) {
            throw new ForbiddenResponse("Only the host can continue");
        }

        if (session.getPhase() != QuizPhase.RESULT) {
            throw new BadRequestResponse("Quiz is not showing results");
        }
    }

    public Question nextMultiplayerQuestion(int sessionId, String participantToken) {
        return quizSessionDAO.withLockedRoomParticipants(sessionId, (room, players) -> {
            QuizSession session = requireMultiplayerRoom(room);
            validateMultiplayerResult(session, findParticipant(players, participantToken));
            return advanceMultiplayerRound(session, players);
        });
    }

    private Question advanceMultiplayerRound(QuizSession session, List<ContestantQuizSession> players) {
        session.setCurrentQuestionIndex(session.getCurrentQuestionIndex() + 1);

        if (session.getCurrentQuestionIndex() >= session.getQuestions().size()) {
            markFinished(session);
            session.setReplayAvailable(true);
            return null;
        }

        session.setPhase(QuizPhase.QUESTION);

        for (ContestantQuizSession player : players) {
            player.setAnsweredCurrentQuestion(false);
            player.setSelectedAnswerId(null);
            player.setAnswerElapsedMillis(null);
        }

        Question question = session.getQuestions().get(session.getCurrentQuestionIndex());
        question.getAnswers().size();
        return question;
    }

    private void markFinished(QuizSession session) {
        session.setPhase(QuizPhase.FINISHED);
        session.setFinished(true);
    }

    public void abortMultiplayerQuiz(int sessionId) {
        quizSessionDAO.abortMultiplayerRoom(sessionId);
    }

    public QuizSession getQuizSession(int sessionId) {
        QuizSession session = quizSessionDAO.getById(sessionId);

        if (session == null) {
            throw new NotFoundResponse("Quiz not found");
        }

        return session;
    }

    private QuizSession getMultiplayerRoom(int sessionId) {
        return requireMultiplayerRoom(quizSessionDAO.getById(sessionId));
    }

    private QuizSession requireMultiplayerRoom(QuizSession session) {
        if (session == null || session.getHostContestantId() == null) {
            throw new NotFoundResponse("Multiplayer room not found");
        }

        return session;
    }

    private ContestantQuizSession findParticipant(List<ContestantQuizSession> players, String token) {
        return players.stream().filter(player -> !player.isLeftGame() && player.getParticipantToken().equals(token)).findFirst()
                .orElseThrow(() -> new ForbiddenResponse("Invalid participant token"));
    }

    private Answer findCorrectAnswer(Question question) {
        for (Answer answer : question.getAnswers()) {
            if (answer.isCorrect()) {
                return answer;
            }
        }

        throw new IllegalArgumentException("No correct answer found");
    }

}
