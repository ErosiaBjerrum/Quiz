package bybjerrum.service;

import bybjerrum.dto.QuizAnswerResponseDTO;
import bybjerrum.dto.QuizRoundDTO;
import bybjerrum.entity.*;
import bybjerrum.mapper.AnswerOptions;
import bybjerrum.mapper.QuestionMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    public static final long MULTIPLAYER_QUESTION_DURATION_MS = 30_000;
    public static final String ACCOUNT_ALREADY_IN_ROOM = "ACCOUNT_ALREADY_IN_ROOM";

    private final QuizSessionDAO quizSessionDAO;
    private final ContestantQuizSessionDAO contestantQuizSessionDAO;
    private final QuestionDAO questionDAO;
    private final PersonalizedQuestionSelection questionSelection;
    private final QuestionPresentationService presentations;
    private static final int MAX_PLAYERS = 10;
    private static final int MIN_PLAYERS = 2;

    public ContestantQuizSession startQuizWithFilters(String username, int numberOfQuestions,
                                           List<Difficulty> difficulties, List<Category> categories) {
        return startQuizWithFilters(username, numberOfQuestions, difficulties, categories, null);
    }

    public ContestantQuizSession startQuizWithFilters(String username, int numberOfQuestions,
                                           List<Difficulty> difficulties, List<Category> categories, Long userId) {
        QuizSession session = sessionWithSettings(username, numberOfQuestions, difficulties, categories);
        List<Question> candidates = questionDAO.getQuestionsForFilters(difficulties, categories);
        List<Question> questions = questionSelection.select(candidates, numberOfQuestions,
                userId == null ? List.of() : List.of(userId));
        requireQuestionCount(questions.size(), numberOfQuestions, "Not enough questions available");
        session.setQuestions(questions);
        return quizSessionDAO.createSingleplayer(session, new Contestant(username), userId);
    }

    private QuizSession sessionWithSettings(String username, int numberOfQuestions,
                                            List<Difficulty> difficulties, List<Category> categories) {
        validateSettings(username, numberOfQuestions);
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
                numberOfQuestions != 20) {

            throw new BadRequestResponse(
                    "Number of questions must be 5, 10, 15 or 20");
        }

    }

    public QuizRoundDTO getCurrentQuestion(int sessionId, String participantToken) {
        requireSingleplayerSession(getParticipant(sessionId, participantToken).getQuizSession());
        return currentRound(getQuizSession(sessionId));
    }

    private QuizRoundDTO currentRound(QuizSession session) {
        if (session.isFinished()) {
            throw new IllegalArgumentException("Quiz already finished");
        }

        int index = session.getCurrentQuestionIndex();

        return new QuizRoundDTO(QuestionMapper.toCurrentQuestionDTO(session.getQuestions().get(index), session.getId(), index),
                new QuizRoundDTO.Progress(index + 1, session.getNumberOfQuestions()));
    }

    private boolean isCorrectAnswer(Question question, Long answerId) {

        for (Answer answer : question.getAnswers()) {

            if (answer.getId().equals(answerId)) {

                return answer.isCorrect();
            }
        }

        throw new IllegalArgumentException("Invalid answer ID");
    }

    static int calculateMultiplayerPoints(Difficulty difficulty, ScoringMode scoringMode, Long elapsedMillis) {
        int difficultyPoints = difficulty.getBasePoints();
        if (scoringMode != ScoringMode.SPEED_BONUS) {
            return difficultyPoints;
        }
        if (elapsedMillis == null || elapsedMillis < 0 || elapsedMillis > MULTIPLAYER_QUESTION_DURATION_MS) {
            return 0;
        }
        int maxPoints = difficultyPoints * 500;
        return (int) Math.round(maxPoints * (1 - elapsedMillis / (2.0 * MULTIPLAYER_QUESTION_DURATION_MS)));
    }

    public void acknowledgeSingleplayerPresentation(int sessionId, String participantToken, int round) {
        var participation = getParticipant(sessionId, participantToken);
        QuizSession session = participation.getQuizSession();
        requireSingleplayerSession(session);
        int lastDeliveredRound = session.getCurrentQuestionIndex() + (session.isFinished() ? 0 : 1);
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

    public QuizAnswerResponseDTO submitAnswer(int sessionId, String participantToken, Long answerId) {
        requireSingleplayerSession(getParticipant(sessionId, participantToken).getQuizSession());
        var accepted = contestantQuizSessionDAO.withLockedQuizParticipation(sessionId, (session, participation) -> {
            if (participation == null || participantToken == null
                    || !participantToken.equals(participation.getParticipantToken())) {
                throw new ForbiddenResponse("Invalid participant token");
            }
            requireSingleplayerSession(session);
            return applySingleplayerAnswer(session, participation, answerId);
        });
        presentations.enqueue(accepted.presentation());
        return accepted.feedback();
    }

    private void requireSingleplayerSession(QuizSession session) {
        if (session.getHostContestantId() != null) {
            throw new NotFoundResponse("Singleplayer session not found");
        }
    }

    private AcceptedAnswer applySingleplayerAnswer(
            QuizSession session, ContestantQuizSession participation, Long answerId) {
        if (session.isFinished()) {
            throw new IllegalArgumentException("Quiz already finished");
        }

        int index = session.getCurrentQuestionIndex();
        Question question = session.getQuestions().get(index);

        var options = AnswerOptions.forRound(session.getId(), index, question);
        Answer selected = options.get(answerId);
        if (selected == null) {
            throw new IllegalArgumentException("Invalid answer ID");
        }
        boolean correct = selected.isCorrect();

        Answer correctAnswer = findCorrectAnswer(question);

        int pointsEarned = 0;

        if (correct) {
            pointsEarned = question.getDifficulty().getBasePoints();

            participation.setScore(
                    participation.getScore() + pointsEarned
            );

        }

        session.setCurrentQuestionIndex(index + 1);

        if (session.getCurrentQuestionIndex() >= session.getQuestions().size()) {
            session.setFinished(true);
        }

        var feedback = new QuizAnswerResponseDTO(
                correct,
                correctAnswer.getText(),
                AnswerOptions.idFor(options, correctAnswer),
                pointsEarned,
                participation.getScore(),
                session.isFinished(),
                session.isFinished() ? maxScore(session) : null,
                session.isFinished() ? null : currentRound(session)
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
        return session.getQuestions().stream()
                .mapToInt(question -> question.getDifficulty().getBasePoints())
                .sum();
    }

    public ContestantQuizSession createMultiplayerRoomWithFilters(String username, int numberOfQuestions,
                                                        List<Difficulty> difficulties, List<Category> categories,
                                                        ScoringMode scoringMode) {
        return createMultiplayerRoomWithFilters(username, numberOfQuestions, difficulties, categories, scoringMode, null);
    }

    public ContestantQuizSession createMultiplayerRoomWithFilters(String username, int numberOfQuestions,
                                                        List<Difficulty> difficulties, List<Category> categories,
                                                        ScoringMode scoringMode, Long userId) {
        String name = validateMultiplayerName(username);
        QuizSession session = sessionWithSettings(name, numberOfQuestions, difficulties, categories);
        requireQuestionCount(questionDAO.countQuestionsForFilters(difficulties, categories), numberOfQuestions,
                "Not enough questions available");
        session.getDifficultyFilters().addAll(difficulties);
        session.getCategoryFilters().addAll(categories);
        session.setQuestions(new ArrayList<>());
        session.setScoringMode(scoringMode == null ? ScoringMode.CLASSIC : scoringMode);
        return quizSessionDAO.createMultiplayerRoom(session, new Contestant(name), userId);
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
        String name = validateMultiplayerName(username);
        return contestantQuizSessionDAO.admitToRoom(sessionId, participantToken, userId,
                (session, participants) -> availableRoomName(session, name, userId, participants));
    }

    public List<String> getRoomParticipants(int sessionId, String participantToken, Set<String> connectedTokens) {
        QuizSession session = requireRoomParticipant(sessionId, participantToken).getQuizSession();
        return connectedPlayers(session, connectedTokens).stream()
                .map(player -> player.getContestant().getUsername()).toList();
    }

    public record LobbyStatus(List<String> participants, boolean canStart) {}

    public LobbyStatus getLobbyStatus(int sessionId, Set<String> connectedTokens) {
        QuizSession session = getMultiplayerRoom(sessionId);
        var players = connectedPlayers(session, connectedTokens);
        boolean hostConnected = players.stream()
                .anyMatch(player -> player.getContestant().getId() == session.getHostContestantId());
        return new LobbyStatus(players.stream().map(player -> player.getContestant().getUsername()).toList(),
                hostConnected && canStartMultiplayerQuiz(session, connectedTokens));
    }

    private List<ContestantQuizSession> connectedPlayers(QuizSession session, Set<String> connectedTokens) {
        int hostId = session.getHostContestantId();
        return contestantQuizSessionDAO.getAllBySessionId(session.getId())
                .stream()
                .filter(participation -> connectedTokens.contains(participation.getParticipantToken()))
                .sorted(Comparator.comparing(participation -> participation.getContestant().getId() != hostId))
                .toList();
    }

    private boolean canStartMultiplayerQuiz(QuizSession session, Set<String> connectedTokens) {
        return session.getPhase() == QuizPhase.LOBBY && connectedTokens.size() >= MIN_PLAYERS;
    }

    public ContestantQuizSession requireRoomParticipant(int sessionId, String participantToken) {
        ContestantQuizSession participant = getParticipant(sessionId, participantToken);
        if (participant.getQuizSession().getHostContestantId() == null) {
            throw new NotFoundResponse("Multiplayer room not found");
        }
        return participant;
    }

    public QuizSession startMultiplayerQuiz(int sessionId, String participantToken, Set<String> connectedTokens) {
        return quizSessionDAO.startMultiplayerRoom(sessionId, connectedTokens, (em, session, players) -> {
            if (session == null || session.getHostContestantId() == null) {
                throw new NotFoundResponse("Quizrummet findes ikke.");
            }
            boolean isHost = players.stream().anyMatch(player -> player.getParticipantToken().equals(participantToken)
                    && player.getContestant().getId() == session.getHostContestantId());
            if (!isHost) throw new ForbiddenResponse("Kun værten kan starte quizzen.");
            if (session.getPhase() != QuizPhase.LOBBY) throw new BadRequestResponse("Quizzen er allerede startet.");
            if (players.size() < MIN_PLAYERS) throw new BadRequestResponse("Der skal være mindst 2 spillere for at starte.");

            var userIds = players.stream()
                    .filter(player -> player.getUser() != null)
                    .map(player -> player.getUser().getId()).toList();
            // Older lobbies only stored their selected questions. Those are their known candidate pool.
            List<Question> candidates = session.getQuestions().isEmpty()
                    ? questionDAO.getQuestionsForFilters(em, session.getDifficultyFilters(), session.getCategoryFilters())
                    : session.getQuestions();
            int amount = session.getNumberOfQuestions();
            requireQuestionCount(candidates.size(), amount, "Der er ikke længere nok spørgsmål til de valgte filtre.");
            return questionSelection.select(candidates, amount, userIds, em);
        });
    }

    private ContestantQuizSession getParticipant(
            int sessionId, String participantToken) {

        if (participantToken == null || participantToken.isBlank()) {
            throw new ForbiddenResponse("Invalid participant token");
        }
        ContestantQuizSession participation =
                contestantQuizSessionDAO.getByToken(participantToken);

        if (participation == null ||
                participation.getQuizSession().getId() != sessionId) {
            throw new ForbiddenResponse("Invalid participant token");
        }

        return participation;
    }

    public enum LeaveOutcome {
        PARTICIPANT_LEFT, NOT_ENOUGH_PLAYERS, HOST_LEFT, ALREADY_FINISHED
    }

    public LeaveOutcome leaveMultiplayerQuiz(int sessionId, String participantToken) {
        ContestantQuizSession participant = getParticipant(sessionId, participantToken);
        QuizSession session = getMultiplayerRoom(sessionId);

        if (session.getPhase() == QuizPhase.FINISHED) {
            return LeaveOutcome.ALREADY_FINISHED;
        }
        if (participant.getContestant().getId() == session.getHostContestantId()) {
            finishMultiplayerQuiz(session);
            return LeaveOutcome.HOST_LEFT;
        }

        contestantQuizSessionDAO.delete(participant);
        if (session.getPhase() != QuizPhase.LOBBY && contestantQuizSessionDAO.getAllBySessionId(sessionId).size() < MIN_PLAYERS) {
            finishMultiplayerQuiz(session);
            return LeaveOutcome.NOT_ENOUGH_PLAYERS;
        }
        return LeaveOutcome.PARTICIPANT_LEFT;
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
        if (elapsedMillis < 0 || elapsedMillis > MULTIPLAYER_QUESTION_DURATION_MS) {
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
        List<ContestantQuizSession> participants =
                contestantQuizSessionDAO.getAllBySessionId(sessionId);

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

    // Calculates scores when a question ends instead of
    // when a player submits their answer.
    public record RoundFeedback(long correctAnswerId, int current, int total, Set<String> correctTokens) {}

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
        for (ContestantQuizSession participant : participants) {

            Long answerId = participant.getSelectedAnswerId();

            if (answerId != null && isCorrectAnswer(question, answerId)) {
                correctTokens.add(participant.getParticipantToken());
                int points = calculateMultiplayerPoints(question.getDifficulty(), session.getScoringMode(),
                        participant.getAnswerElapsedMillis());

                participant.setScore(participant.getScore() + points);
            }
        }

        session.setPhase(QuizPhase.RESULT);
        var options = AnswerOptions.forRound(session.getId(), session.getCurrentQuestionIndex(), question);
        return new RoundFeedback(AnswerOptions.idFor(options, findCorrectAnswer(question)),
                session.getCurrentQuestionIndex() + 1, session.getNumberOfQuestions(), correctTokens);
    }

    public record Standing(String name, int score, int rank) {}

    public List<Standing> getMultiplayerStandings(int sessionId) {
        var players = contestantQuizSessionDAO.getAllBySessionId(sessionId).stream()
                .sorted(Comparator.comparingInt(ContestantQuizSession::getScore).reversed()
                        .thenComparing(player -> player.getContestant().getUsername()))
                .toList();
        var standings = new ArrayList<Standing>();
        int rank = 0;
        int previousScore = -1;
        for (var player : players) {
            int score = player.getScore();
            if (score != previousScore) rank++;
            standings.add(new Standing(player.getContestant().getUsername(), score, rank));
            previousScore = score;
        }
        return standings;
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

    private void finishMultiplayerQuiz(QuizSession session) {
        markFinished(session);
        quizSessionDAO.update(session);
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
        return players.stream().filter(player -> player.getParticipantToken().equals(token)).findFirst()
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
