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

import bybjerrum.dao.ContestantDAO;
import bybjerrum.dao.ContestantQuizSessionDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.dao.QuizSessionDAO;
import bybjerrum.dto.QuizStatusDTO;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.NotFoundResponse;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class QuizService {

    public static final long MULTIPLAYER_QUESTION_DURATION_MS = 30_000;

    private final ContestantDAO contestantDAO;
    private final QuizSessionDAO quizSessionDAO;
    private final ContestantQuizSessionDAO contestantQuizSessionDAO;
    private final QuestionDAO questionDAO;
    private static final int MAX_PLAYERS = 10;
    private static final int MIN_PLAYERS = 2;

    public ContestantQuizSession startQuizWithFilters(String username, int numberOfQuestions,
                                           List<Difficulty> difficulties, List<Category> categories) {
        QuizSession session = prepareSession(username, numberOfQuestions, difficulties, categories);
        Contestant contestant = new Contestant(username);
        contestantDAO.create(contestant);
        quizSessionDAO.create(session);
        return contestantQuizSessionDAO.create(new ContestantQuizSession(contestant, session));
    }

    private QuizSession prepareSession(String username, int numberOfQuestions,
                                       List<Difficulty> difficulties, List<Category> categories) {
        validateSettings(username, numberOfQuestions);
        List<Question> candidates = questionDAO.getQuestionsForFilters(difficulties, categories);
        List<Question> questions = QuestionSelection.balanced(candidates, numberOfQuestions);
        if (questions.size() < numberOfQuestions) {
            throw new BadRequestResponse("Not enough questions available", Map.of("code", "NOT_ENOUGH_QUESTIONS"));
        }
        Difficulty difficulty = difficulties.size() == 1 ? difficulties.getFirst() : null;
        Category category = categories.size() == 1 ? categories.getFirst() : null;
        QuizSession session = new QuizSession(numberOfQuestions, difficulty, category);
        session.setQuestions(questions);
        return session;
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

    public QuizAnswerResponseDTO submitAnswer(int sessionId, String participantToken, Long answerId) {
        requireSingleplayerSession(getParticipant(sessionId, participantToken).getQuizSession());
        return contestantQuizSessionDAO.withLockedQuizParticipation(sessionId, (session, participation) -> {
            if (participation == null || participantToken == null
                    || !participantToken.equals(participation.getParticipantToken())) {
                throw new ForbiddenResponse("Invalid participant token");
            }
            requireSingleplayerSession(session);
            return applySingleplayerAnswer(session, participation, answerId);
        });
    }

    private void requireSingleplayerSession(QuizSession session) {
        if (session.getHostContestantId() != null) {
            throw new NotFoundResponse("Singleplayer session not found");
        }
    }

    private QuizAnswerResponseDTO applySingleplayerAnswer(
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

        return new QuizAnswerResponseDTO(
                correct,
                correctAnswer.getText(),
                AnswerOptions.idFor(options, correctAnswer),
                pointsEarned,
                participation.getScore(),
                session.isFinished(),
                session.isFinished() ? maxScore(session) : null,
                session.isFinished() ? null : currentRound(session)
        );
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
        String name = validateMultiplayerName(username);
        QuizSession session = prepareSession(name, numberOfQuestions, difficulties, categories);
        session.setScoringMode(scoringMode == null ? ScoringMode.CLASSIC : scoringMode);
        return quizSessionDAO.createMultiplayerRoom(session, new Contestant(name));
    }

    public QuizSession requireJoinableRoom(String roomCode, String username) {
        return requireJoinableRoom(roomCode, username, false);
    }

    public QuizSession requireJoinableRoom(String roomCode, String username, boolean registered) {
        QuizSession session = quizSessionDAO.getByRoomCode(roomCode);
        if (session == null) {
            throw new NotFoundResponse("Room not found", Map.of("code", "ROOM_NOT_FOUND"));
        }
        requireJoinableRoom(session, validateMultiplayerName(username), registered);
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

    private String requireJoinableRoom(QuizSession session, String username, boolean registered) {
        if (session.getPhase() != QuizPhase.LOBBY) {
            throw new BadRequestResponse("Quiz has already started", Map.of("code", "ROOM_ALREADY_STARTED"));
        }

        List<ContestantQuizSession> participants =
                contestantQuizSessionDAO.getAllBySessionId(session.getId());
        List<String> names = participants.stream().map(p -> trimMultiplayerName(p.getContestant().getUsername())).toList();

        if (!registered && nameTaken(names, username)) {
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
        return joinMultiplayerRoom(sessionId, username, participantToken, false);
    }

    public ContestantQuizSession joinMultiplayerRoom(int sessionId, String username, String participantToken, boolean registered) {
        QuizSession session = getMultiplayerRoom(sessionId);
        String name = requireJoinableRoom(session, validateMultiplayerName(username), registered);
        Contestant contestant = new Contestant(name);
        contestantDAO.create(contestant);

        ContestantQuizSession participation =
                new ContestantQuizSession(contestant, session);
        participation.setParticipantToken(participantToken);

        return contestantQuizSessionDAO.create(participation);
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

    public Question startMultiplayerQuiz(int sessionId, String participantToken, Set<String> connectedTokens) {

        QuizSession session = getMultiplayerRoom(sessionId);

        ContestantQuizSession participation =
                getParticipant(sessionId, participantToken);

        if (participation.getContestant().getId() != session.getHostContestantId()) {
            throw new ForbiddenResponse("Only the host can start the quiz");
        }

        if (session.getPhase() != QuizPhase.LOBBY) {
            throw new BadRequestResponse("Quiz has already started");
        }

        if (!canStartMultiplayerQuiz(session, connectedTokens) || !connectedTokens.contains(participantToken)) {
            throw new BadRequestResponse("Not enough players to start the quiz");
        }
        contestantQuizSessionDAO.getAllBySessionId(sessionId).stream()
                .filter(inactive -> !connectedTokens.contains(inactive.getParticipantToken()))
                .forEach(contestantQuizSessionDAO::delete);

        session.setPhase(QuizPhase.QUESTION);
        quizSessionDAO.update(session);

        return session.getQuestions()
                .get(session.getCurrentQuestionIndex());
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
        if (contestantQuizSessionDAO.getAllBySessionId(sessionId).size() < MIN_PLAYERS) {
            finishMultiplayerQuiz(session);
            return LeaveOutcome.NOT_ENOUGH_PLAYERS;
        }
        return LeaveOutcome.PARTICIPANT_LEFT;
    }

    public void submitMultiplayerAnswer(
            int sessionId, String participantToken, Long answerId, long elapsedMillis) {

        ContestantQuizSession participation =
                getParticipant(sessionId, participantToken);

        QuizSession session = getMultiplayerRoom(sessionId);

        if (session.getPhase() != QuizPhase.QUESTION) {
            throw new BadRequestResponse("Question is not active");
        }
        if (elapsedMillis < 0 || elapsedMillis > MULTIPLAYER_QUESTION_DURATION_MS) {
            throw new BadRequestResponse("Question deadline has passed");
        }

        if (participation.isAnsweredCurrentQuestion()) {
            throw new BadRequestResponse("Already answered");
        }

        Question question = session.getQuestions()
                .get(session.getCurrentQuestionIndex());

        Answer selected = AnswerOptions.forRound(sessionId, session.getCurrentQuestionIndex(), question).get(answerId);
        if (selected == null) {
            throw new BadRequestResponse("Invalid answer ID");
        }

        participation.setSelectedAnswerId(selected.getId());
        participation.setAnswerElapsedMillis(elapsedMillis);
        participation.setAnsweredCurrentQuestion(true);

        contestantQuizSessionDAO.update(participation);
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

        QuizSession session = quizSessionDAO.getById(sessionId);

        if (session == null || session.getPhase() != QuizPhase.QUESTION) {
            throw new BadRequestResponse("Question is not active");
        }

        Question question = session.getQuestions()
                .get(session.getCurrentQuestionIndex());

        List<ContestantQuizSession> participants =
                contestantQuizSessionDAO.getAllBySessionId(sessionId);

        Set<String> correctTokens = new HashSet<>();
        for (ContestantQuizSession participant : participants) {

            Long answerId = participant.getSelectedAnswerId();

            if (answerId != null && isCorrectAnswer(question, answerId)) {
                correctTokens.add(participant.getParticipantToken());
                int points = calculateMultiplayerPoints(question.getDifficulty(), session.getScoringMode(),
                        participant.getAnswerElapsedMillis());

                participant.setScore(participant.getScore() + points);
                contestantQuizSessionDAO.update(participant);
            }
        }

        session.setPhase(QuizPhase.RESULT);
        quizSessionDAO.update(session);
        var options = AnswerOptions.forRound(sessionId, session.getCurrentQuestionIndex(), question);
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

        ContestantQuizSession participant =
                getParticipant(sessionId, participantToken);

        if (participant.getContestant().getId() != session.getHostContestantId()) {
            throw new ForbiddenResponse("Only the host can continue");
        }

        if (session.getPhase() != QuizPhase.RESULT) {
            throw new BadRequestResponse("Quiz is not showing results");
        }
        return session;
    }

    public Question nextMultiplayerQuestion(int sessionId, String participantToken) {
        QuizSession session = requireMultiplayerResult(sessionId, participantToken);

        session.setCurrentQuestionIndex(session.getCurrentQuestionIndex() + 1);

        if (session.getCurrentQuestionIndex() >= session.getQuestions().size()) {
            finishMultiplayerQuiz(session);
            return null;
        }

        session.setPhase(QuizPhase.QUESTION);
        quizSessionDAO.update(session);

        // Resets each player's answer status so they can answer the next question.
        for (ContestantQuizSession p :
                contestantQuizSessionDAO.getAllBySessionId(sessionId)) {
            p.setAnsweredCurrentQuestion(false);
            p.setSelectedAnswerId(null);
            p.setAnswerElapsedMillis(null);
            contestantQuizSessionDAO.update(p);
        }

        return session.getQuestions()
                .get(session.getCurrentQuestionIndex());
    }

    private void finishMultiplayerQuiz(QuizSession session) {
        session.setPhase(QuizPhase.FINISHED);
        session.setFinished(true);
        quizSessionDAO.update(session);
    }

    public QuizSession getQuizSession(int sessionId) {
        QuizSession session = quizSessionDAO.getById(sessionId);

        if (session == null) {
            throw new NotFoundResponse("Quiz not found");
        }

        return session;
    }

    private QuizSession getMultiplayerRoom(int sessionId) {
        QuizSession session = quizSessionDAO.getById(sessionId);

        if (session == null || session.getHostContestantId() == null) {
            throw new NotFoundResponse("Multiplayer room not found");
        }

        return session;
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
