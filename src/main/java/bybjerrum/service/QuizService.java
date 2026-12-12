package bybjerrum.service;

import bybjerrum.dto.QuizAnswerResponseDTO;
import bybjerrum.entity.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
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
        validateSettings(username, numberOfQuestions);
        List<Question> candidates = questionDAO.getQuestionsForFilters(difficulties, categories);
        List<Question> questions = QuestionSelection.balanced(candidates, numberOfQuestions);
        Difficulty difficulty = difficulties.size() == 1 ? difficulties.getFirst() : null;
        Category category = categories.size() == 1 ? categories.getFirst() : null;
        return saveSession(username, numberOfQuestions, difficulty, category, questions);
    }

    private void validateSettings(String username, int numberOfQuestions) {
        if (username == null || username.isBlank()) {
            throw new IllegalArgumentException("Username is required");
        }

        if (numberOfQuestions != 5 &&
                numberOfQuestions != 10 &&
                numberOfQuestions != 15 &&
                numberOfQuestions != 20) {

            throw new IllegalArgumentException(
                    "Number of questions must be 5, 10, 15 or 20");
        }

    }

    private ContestantQuizSession saveSession(String username, int numberOfQuestions,
                                    Difficulty difficulty, Category category, List<Question> questions) {
        if (questions.size() < numberOfQuestions) {
            throw new IllegalArgumentException(
                    "Not enough questions available");
        }

        Contestant contestant = new Contestant(username);
        contestantDAO.create(contestant);

        QuizSession session = new QuizSession(
                numberOfQuestions, difficulty, category);

        session.setQuestions(questions);
        quizSessionDAO.create(session);

        ContestantQuizSession participation =
                new ContestantQuizSession(contestant, session);

        return contestantQuizSessionDAO.create(participation);
    }

    public Question getCurrentQuestion(int sessionId, String participantToken) {
        requireSingleplayerSession(getParticipant(sessionId, participantToken).getQuizSession());
        return currentQuestion(getQuizSession(sessionId));
    }

    private Question currentQuestion(QuizSession session) {
        if (session.isFinished()) {
            throw new IllegalArgumentException("Quiz already finished");
        }

        int index = session.getCurrentQuestionIndex();

        return session.getQuestions().get(index);
    }

    private boolean isCorrectAnswer(Question question, Long answerId) {

        for (Answer answer : question.getAnswers()) {

            if (answer.getId().equals(answerId)) {

                return answer.isCorrect();
            }
        }

        throw new IllegalArgumentException("Invalid answer ID");
    }

    private static int calculatePoints(Difficulty difficulty) {

        return switch (difficulty) {

            case VERY_EASY -> 1;
            case EASY -> 2;
            case MEDIUM -> 3;
            case HARD -> 4;
            case VERY_HARD -> 5;
        };
    }

    static int calculateMultiplayerPoints(Difficulty difficulty, ScoringMode scoringMode, Long elapsedMillis) {
        int difficultyPoints = calculatePoints(difficulty);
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
        if (session.getRoomCode() != null) {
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

        boolean correct = isCorrectAnswer(question, answerId);

        Answer correctAnswer = findCorrectAnswer(question);

        int pointsEarned = 0;

        if (correct) {
            pointsEarned = calculatePoints(question.getDifficulty());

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
                correctAnswer.getId(),
                pointsEarned,
                participation.getScore()
        );
    }

    public QuizStatusDTO getQuizStatus(int sessionId, String participantToken) {
        ContestantQuizSession participation = getParticipant(sessionId, participantToken);
        QuizSession session = participation.getQuizSession();
        requireSingleplayerSession(session);

        int maxScore = 0;

        for (Question question : getQuizSession(sessionId).getQuestions()) {
            maxScore += calculatePoints(question.getDifficulty());
        }

        return new QuizStatusDTO(
                session.getId(),
                participation.getContestant().getUsername(),
                participation.getScore(),
                session.getCurrentQuestionIndex(),
                session.getNumberOfQuestions(),
                session.isFinished(),
                maxScore
        );
    }

    public ContestantQuizSession createMultiplayerRoomWithFilters(String username, int numberOfQuestions,
                                                        List<Difficulty> difficulties, List<Category> categories,
                                                        ScoringMode scoringMode) {
        return openRoom(startQuizWithFilters(validateMultiplayerName(username), numberOfQuestions, difficulties, categories),
                scoringMode);
    }

    private ContestantQuizSession openRoom(ContestantQuizSession hostParticipation, ScoringMode scoringMode) {
        QuizSession session = hostParticipation.getQuizSession();

        session.setHostContestantId(
                hostParticipation.getContestant().getId()
        );

        session.setRoomCode(generateRoomCode());
        session.setScoringMode(scoringMode == null ? ScoringMode.CLASSIC : scoringMode);

        quizSessionDAO.update(session);

        return hostParticipation;
    }

    private String generateRoomCode() {
        Random random = new Random();

        String code = String.format("%04d", random.nextInt(10000));

        while (quizSessionDAO.roomCodeExists(code)) {
            code = String.format("%04d", random.nextInt(10000));
        }

        return code;
    }

    public QuizSession requireJoinableRoom(String roomCode, String username) {
        QuizSession session = quizSessionDAO.getByRoomCode(roomCode);
        if (session == null) {
            throw new NotFoundResponse("Room not found");
        }
        requireJoinableRoom(session, validateMultiplayerName(username));
        return session;
    }

    private static String trimMultiplayerName(String username) {
        return username.replaceAll("(?U)^\\s+|\\s+$", "");
    }

    private static String validateMultiplayerName(String username) {
        String name = username == null ? "" : trimMultiplayerName(username);
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 15) {
            throw new BadRequestResponse("Spillernavnet skal være mellem 1 og 15 tegn.");
        }
        return name;
    }

    private void requireJoinableRoom(QuizSession session, String username) {
        if (session.getPhase() != QuizPhase.LOBBY) {
            throw new BadRequestResponse("Quiz has already started");
        }

        List<ContestantQuizSession> participants =
                contestantQuizSessionDAO.getAllBySessionId(session.getId());
        boolean usernameTaken = participants.stream()
                .anyMatch(p -> trimMultiplayerName(p.getContestant().getUsername()).equalsIgnoreCase(username));

        if (usernameTaken) {
            throw new BadRequestResponse("Spillernavnet er allerede i brug i rummet.");
        }

        if (participants.size() >= MAX_PLAYERS) {
            throw new BadRequestResponse("Room is full");
        }
    }

    public ContestantQuizSession joinMultiplayerRoom(int sessionId, String username, String participantToken) {
        String name = validateMultiplayerName(username);
        QuizSession session = getMultiplayerRoom(sessionId);
        requireJoinableRoom(session, name);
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
        if (participant.getQuizSession().getRoomCode() == null) {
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

        boolean validAnswer = question.getAnswers().stream()
                .anyMatch(answer -> answer.getId().equals(answerId));

        if (!validAnswer) {
            throw new BadRequestResponse("Invalid answer ID");
        }

        participation.setSelectedAnswerId(answerId);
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
        return new RoundFeedback(findCorrectAnswer(question).getId(),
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

        if (session == null || session.getRoomCode() == null) {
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
