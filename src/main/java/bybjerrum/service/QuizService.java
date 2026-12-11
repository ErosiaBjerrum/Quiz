package bybjerrum.service;

import bybjerrum.dto.QuizAnswerResponseDTO;
import bybjerrum.entity.*;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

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

    private final ContestantDAO contestantDAO;
    private final QuizSessionDAO quizSessionDAO;
    private final ContestantQuizSessionDAO contestantQuizSessionDAO;
    private final QuestionDAO questionDAO;
    private static final int MAX_PLAYERS = 10;
    private static final int MIN_PLAYERS = 2;

    public ContestantQuizSession startQuiz(
            String username,
            int numberOfQuestions,
            Difficulty difficulty,
            Category category) {

        validateSettings(username, numberOfQuestions);
        List<Question> questions = questionDAO.getRandomQuestions(numberOfQuestions, difficulty, category);
        return saveSession(username, numberOfQuestions, difficulty, category, questions);
    }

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

    private int calculatePoints(Difficulty difficulty) {

        return switch (difficulty) {

            case VERY_EASY -> 1;
            case EASY -> 2;
            case MEDIUM -> 3;
            case HARD -> 4;
            case VERY_HARD -> 5;
        };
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

    public ContestantQuizSession createMultiplayerRoom(
            String username,
            int numberOfQuestions,
            Difficulty difficulty,
            Category category) {

        return openRoom(startQuiz(username, numberOfQuestions, difficulty, category));
    }

    public ContestantQuizSession createMultiplayerRoomWithFilters(String username, int numberOfQuestions,
                                                        List<Difficulty> difficulties, List<Category> categories) {
        return openRoom(startQuizWithFilters(username, numberOfQuestions, difficulties, categories));
    }

    private ContestantQuizSession openRoom(ContestantQuizSession hostParticipation) {
        QuizSession session = hostParticipation.getQuizSession();

        session.setHostContestantId(
                hostParticipation.getContestant().getId()
        );

        session.setRoomCode(generateRoomCode());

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

    public ContestantQuizSession joinMultiplayerRoom(String roomCode, String username) {

        if (username == null || username.isBlank()) {
            throw new BadRequestResponse("Username is required");
        }

        QuizSession session = quizSessionDAO.getByRoomCode(roomCode);

        if (session == null) {
            throw new NotFoundResponse("Room not found");
        }

        if (session.getPhase() != QuizPhase.LOBBY) {
            throw new BadRequestResponse("Quiz has already started");
        }

        List<ContestantQuizSession> participants =
                contestantQuizSessionDAO.getAllBySessionId(session.getId());
        boolean usernameTaken = participants.stream()
                .anyMatch(p -> p.getContestant().getUsername()
                        .equalsIgnoreCase(username.trim()));

        if (usernameTaken) {
            throw new BadRequestResponse("Username already taken in this room");
        }

        if (participants.size() >= MAX_PLAYERS) {
            throw new BadRequestResponse("Room is full");
        }

        Contestant contestant = new Contestant(username);
        contestantDAO.create(contestant);

        ContestantQuizSession participation =
                new ContestantQuizSession(contestant, session);

        contestantQuizSessionDAO.create(participation);

        return participation;
    }

    public List<String> getRoomParticipants(int sessionId, String participantToken) {
        int hostId = requireRoomParticipant(sessionId, participantToken).getQuizSession().getHostContestantId();

        return contestantQuizSessionDAO.getAllBySessionId(sessionId)
                .stream()
                .sorted(Comparator.comparing(participation -> participation.getContestant().getId() != hostId))
                .map(participation -> participation.getContestant().getUsername())
                .toList();
    }

    public ContestantQuizSession requireRoomParticipant(int sessionId, String participantToken) {
        ContestantQuizSession participant = getParticipant(sessionId, participantToken);
        if (participant.getQuizSession().getRoomCode() == null) {
            throw new NotFoundResponse("Multiplayer room not found");
        }
        return participant;
    }

    public Question startMultiplayerQuiz(int sessionId, String participantToken) {

        QuizSession session = getMultiplayerRoom(sessionId);

        ContestantQuizSession participation =
                getParticipant(sessionId, participantToken);

        if (participation.getContestant().getId() != session.getHostContestantId()) {
            throw new ForbiddenResponse("Only the host can start the quiz");
        }

        if (session.getPhase() != QuizPhase.LOBBY) {
            throw new BadRequestResponse("Quiz has already started");
        }

        List<ContestantQuizSession> participants =
                contestantQuizSessionDAO.getAllBySessionId(sessionId);

        if (participants.size() < MIN_PLAYERS) {
            throw new BadRequestResponse("Not enough players to start the quiz");
        }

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
        PARTICIPANT_LEFT, HOST_LEFT, ALREADY_FINISHED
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
        return LeaveOutcome.PARTICIPANT_LEFT;
    }

    public void submitMultiplayerAnswer(
            int sessionId, String participantToken, Long answerId) {

        ContestantQuizSession participation =
                getParticipant(sessionId, participantToken);

        QuizSession session = getMultiplayerRoom(sessionId);

        if (session.getPhase() != QuizPhase.QUESTION) {
            throw new BadRequestResponse("Question is not active");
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
    public void finishMultiplayerQuestion(int sessionId) {

        QuizSession session = quizSessionDAO.getById(sessionId);

        if (session == null || session.getPhase() != QuizPhase.QUESTION) {
            throw new BadRequestResponse("Question is not active");
        }

        Question question = session.getQuestions()
                .get(session.getCurrentQuestionIndex());

        List<ContestantQuizSession> participants =
                contestantQuizSessionDAO.getAllBySessionId(sessionId);

        for (ContestantQuizSession participant : participants) {

            Long answerId = participant.getSelectedAnswerId();

            if (answerId != null && isCorrectAnswer(question, answerId)) {
                int points = calculatePoints(question.getDifficulty());

                participant.setScore(participant.getScore() + points);
                contestantQuizSessionDAO.update(participant);
            }
        }

        session.setPhase(QuizPhase.RESULT);
        quizSessionDAO.update(session);
    }

    public Map<String, Integer> getMultiplayerScores(int sessionId) {
        Map<String, Integer> scores = new LinkedHashMap<>();

        for (ContestantQuizSession participant :
                contestantQuizSessionDAO.getAllBySessionId(sessionId)) {

            scores.put(
                    participant.getContestant().getUsername(),
                    participant.getScore()
            );
        }

        return scores;
    }

    public Answer getCorrectAnswer(int sessionId) {
        Question question = currentQuestion(getMultiplayerRoom(sessionId));
        return findCorrectAnswer(question);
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
