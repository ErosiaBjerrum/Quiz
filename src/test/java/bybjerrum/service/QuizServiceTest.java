package bybjerrum.service;

import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.*;
import bybjerrum.dto.QuizAnswerResponseDTO;
import bybjerrum.entity.*;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class QuizServiceTest {

    private QuizService quizService;
    private ContestantQuizSessionDAO participationDAO;
    private QuizSessionDAO quizSessionDAO;

    @BeforeEach
    void setUp() {

        EntityManagerFactory emf =
                HibernateConfig.getEntityManagerFactoryForTest();

        CategoryDAO categoryDAO = new CategoryDAO(emf);
        QuestionDAO questionDAO = new QuestionDAO(emf);

        ContestantDAO contestantDAO = new ContestantDAO(emf);
        quizSessionDAO = new QuizSessionDAO(emf);
        participationDAO = new ContestantQuizSessionDAO(emf);

        quizService = new QuizService(
                contestantDAO,
                quizSessionDAO,
                participationDAO,
                questionDAO
        );

        Category category =
                categoryDAO.create(new Category("Geografi"));

        for (int i = 1; i <= 5; i++) {

            Question question = new Question(
                    "Testspørgsmål " + i,
                    Difficulty.EASY,
                    category,
                    new ArrayList<>()
            );

            question.getAnswers().add(
                    new Answer("Korrekt svar", true, question));

            question.getAnswers().add(
                    new Answer("Forkert svar 1", false, question));

            question.getAnswers().add(
                    new Answer("Forkert svar 2", false, question));

            question.getAnswers().add(
                    new Answer("Forkert svar 3", false, question));

            questionDAO.create(question);
        }
    }

    @AfterEach
    void tearDown() {

        HibernateConfig.shutdownTestEmf();
    }

    @Test
    void testStartQuiz() {

        ContestantQuizSession participation = quizService.startQuizWithFilters(
                "Testspiller", 5, List.of(Difficulty.EASY), List.of());
        QuizSession session = participation.getQuizSession();

        assertEquals(5, session.getQuestions().size());

        assertNotNull(participation.getParticipantToken());

        assertEquals("Testspiller",
                participation.getContestant().getUsername());

        assertEquals(0, participation.getScore());

        assertEquals(0, session.getCurrentQuestionIndex());
    }

    @Test
    void testSubmitCorrectAnswer() {

        ContestantQuizSession player = quizService.startQuizWithFilters(
                "Testspiller", 5, List.of(Difficulty.EASY), List.of());

        QuizSession session = player.getQuizSession();
        String participantToken = player.getParticipantToken();
        Question question = quizService.getCurrentQuestion(session.getId(), participantToken);

        Long correctAnswerId = question.getAnswers().stream()
                .filter(Answer::isCorrect)
                .findFirst()
                .orElseThrow()
                .getId();

        QuizAnswerResponseDTO response = quizService.submitAnswer(
                session.getId(), participantToken, correctAnswerId);

        assertTrue(response.isCorrect());
        assertEquals(correctAnswerId, response.getCorrectAnswerId());

        assertEquals(2, response.getPointsEarned());
        assertEquals(2, response.getTotalScore());

        ContestantQuizSession participation =
                participationDAO.getBySessionId(session.getId());

        assertEquals(2, participation.getScore());

        QuizSession updatedSession = quizSessionDAO.getById(session.getId());

        assertEquals(1, updatedSession.getCurrentQuestionIndex());
    }

    @Test
    void acceptsOnlyOneOfTwoConcurrentIdenticalSingleplayerAnswers() throws Exception {
        assertSingleplayerAnswerRace(true);
    }

    @Test
    void acceptsOnlyOneOfTwoConcurrentDifferentSingleplayerAnswers() throws Exception {
        assertSingleplayerAnswerRace(false);
    }

    private void assertSingleplayerAnswerRace(boolean sameAnswer) throws Exception {
        ContestantQuizSession player = quizService.startQuizWithFilters("Testspiller", 5, List.of(Difficulty.EASY), List.of());
        QuizSession session = player.getQuizSession();
        int sessionId = session.getId();
        String participantToken = player.getParticipantToken();
        Question first = quizService.getCurrentQuestion(sessionId, participantToken);
        Answer correct = first.getAnswers().stream().filter(Answer::isCorrect).findFirst().orElseThrow();
        Answer second = sameAnswer ? correct
                : first.getAnswers().stream().filter(answer -> !answer.isCorrect()).findFirst().orElseThrow();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);

        QuizAnswerResponseDTO accepted;
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            var requests = List.of(correct, second).stream().map(answer -> executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                try {
                    QuizAnswerResponseDTO response = quizService.submitAnswer(sessionId, participantToken, answer.getId());
                    assertEquals(answer.isCorrect(), response.isCorrect());
                    return response;
                } catch (IllegalArgumentException duplicate) {
                    assertEquals("Invalid answer ID", duplicate.getMessage());
                    return null;
                }
            })).toList();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            var responses = new ArrayList<QuizAnswerResponseDTO>();
            for (var request : requests) {
                responses.add(request.get(5, TimeUnit.SECONDS));
            }
            var acceptedResponses = responses.stream().filter(Objects::nonNull).toList();
            assertEquals(1, acceptedResponses.size());
            accepted = acceptedResponses.getFirst();
        }

        int expectedScore = accepted.isCorrect() ? 2 : 0;
        assertEquals(expectedScore, accepted.getPointsEarned());
        assertEquals(expectedScore, accepted.getTotalScore());
        assertEquals(1, quizService.getQuizStatus(sessionId, participantToken).getAnsweredQuestions());
        assertEquals(expectedScore, quizService.getQuizStatus(sessionId, participantToken).getScore());

        for (int i = 1; i < session.getNumberOfQuestions(); i++) {
            Question next = quizService.getCurrentQuestion(sessionId, participantToken);
            Long wrongAnswerId = next.getAnswers().stream()
                    .filter(answer -> !answer.isCorrect()).findFirst().orElseThrow().getId();
            quizService.submitAnswer(sessionId, participantToken, wrongAnswerId);
        }

        assertThrows(IllegalArgumentException.class,
                () -> quizService.submitAnswer(sessionId, participantToken, correct.getId()));
        var result = quizService.getQuizStatus(sessionId, participantToken);
        assertTrue(result.isFinished());
        assertEquals(5, result.getAnsweredQuestions());
        assertEquals(expectedScore, result.getScore());
    }

    @Test
    void testQuizFinishesAfterLastQuestion() {

        ContestantQuizSession player = quizService.startQuizWithFilters(
                "Testspiller", 5, List.of(Difficulty.EASY), List.of());
        QuizSession session = player.getQuizSession();
        String participantToken = player.getParticipantToken();

        for (int i = 0; i < 5; i++) {

            Question question =
                    quizService.getCurrentQuestion(session.getId(), participantToken);

            Long correctAnswerId = question.getAnswers().stream()
                    .filter(Answer::isCorrect)
                    .findFirst()
                    .orElseThrow()
                    .getId();

            quizService.submitAnswer(session.getId(), participantToken, correctAnswerId);
        }

        QuizSession updatedSession =
                quizSessionDAO.getById(session.getId());

        assertTrue(updatedSession.isFinished());
        assertEquals(5, updatedSession.getCurrentQuestionIndex());

        ContestantQuizSession participation =
                participationDAO.getBySessionId(session.getId());

        assertEquals(10, participation.getScore());
    }

    @Test
    void testCreateAndJoinMultiplayerRoom() {

        ContestantQuizSession host = quizService.createMultiplayerRoomWithFilters("Host", 5, List.of(Difficulty.EASY), List.of(), null);
        QuizSession session = host.getQuizSession();

        assertNotNull(session.getRoomCode());
        assertEquals(4, session.getRoomCode().length());
        assertEquals(QuizPhase.LOBBY, session.getPhase());
        assertEquals(ScoringMode.CLASSIC, session.getScoringMode());

        ContestantQuizSession player = joinPlayer(session);

        assertNotNull(player.getParticipantToken());
        assertEquals(List.of("Host", "Player2"),
                quizService.getRoomParticipants(session.getId(), player.getParticipantToken(),
                        Set.of(host.getParticipantToken(), player.getParticipantToken())));
    }

    @Test
    void testMultiplayerScoring() {

        ContestantQuizSession host = quizService.createMultiplayerRoomWithFilters(
                "Host", 5, List.of(Difficulty.EASY), List.of(), ScoringMode.CLASSIC);
        QuizSession session = host.getQuizSession();

        ContestantQuizSession player = joinPlayer(session);

        Question question = quizService.startMultiplayerQuiz(
                session.getId(), host.getParticipantToken(), Set.of(host.getParticipantToken(), player.getParticipantToken()));

        Long correctId = question.getAnswers().stream()
                .filter(Answer::isCorrect)
                .findFirst().orElseThrow().getId();

        Long wrongId = question.getAnswers().stream()
                .filter(a -> !a.isCorrect())
                .findFirst().orElseThrow().getId();

        quizService.submitMultiplayerAnswer(
                session.getId(), host.getParticipantToken(), correctId, 29_999);

        quizService.submitMultiplayerAnswer(
                session.getId(), player.getParticipantToken(), wrongId, 0);

        quizService.finishMultiplayerQuestion(session.getId());

        assertEquals(List.of(new QuizService.Standing("Host", 2, 1),
                new QuizService.Standing("Player2", 0, 2)), quizService.getMultiplayerStandings(session.getId()));
    }


    @Test
    void standingsUseDenseRanksAfterTiedScores() {
        var host = quizService.createMultiplayerRoomWithFilters(
                "Vært", 5, List.of(Difficulty.EASY), List.of(), ScoringMode.CLASSIC);
        int sessionId = host.getQuizSession().getId();
        var ada = quizService.joinMultiplayerRoom(sessionId, "Ada", UUID.randomUUID().toString());
        var bo = quizService.joinMultiplayerRoom(sessionId, "Bo", UUID.randomUUID().toString());
        var dia = quizService.joinMultiplayerRoom(sessionId, "Dia", UUID.randomUUID().toString());
        var first = quizService.startMultiplayerQuiz(sessionId, host.getParticipantToken(),
                Set.of(host.getParticipantToken(), ada.getParticipantToken(), bo.getParticipantToken(), dia.getParticipantToken()));
        long firstAnswer = first.getAnswers().stream().filter(Answer::isCorrect).findFirst().orElseThrow().getId();
        for (var player : List.of(host, ada, bo)) {
            quizService.submitMultiplayerAnswer(sessionId, player.getParticipantToken(), firstAnswer, 100);
        }
        quizService.finishMultiplayerQuestion(sessionId);
        var second = quizService.nextMultiplayerQuestion(sessionId, host.getParticipantToken());
        long secondAnswer = second.getAnswers().stream().filter(Answer::isCorrect).findFirst().orElseThrow().getId();
        quizService.submitMultiplayerAnswer(sessionId, host.getParticipantToken(), secondAnswer, 100);
        quizService.finishMultiplayerQuestion(sessionId);

        assertEquals(List.of(new QuizService.Standing("Vært", 4, 1),
                new QuizService.Standing("Ada", 2, 2), new QuizService.Standing("Bo", 2, 2),
                new QuizService.Standing("Dia", 0, 3)), quizService.getMultiplayerStandings(sessionId));
    }

    @Test
    void testConcurrentMultiplayerAnswers() throws Exception {

        ContestantQuizSession host = quizService.createMultiplayerRoomWithFilters(
                "Host", 5, List.of(Difficulty.EASY), List.of(), ScoringMode.SPEED_BONUS);
        QuizSession session = host.getQuizSession();

        ContestantQuizSession player = joinPlayer(session);

        Question question = quizService.startMultiplayerQuiz(
                session.getId(), host.getParticipantToken(), Set.of(host.getParticipantToken(), player.getParticipantToken()));

        Long correctId = question.getAnswers().stream()
                .filter(Answer::isCorrect)
                .findFirst().orElseThrow().getId();

        CompletableFuture<Void> hostAnswer = CompletableFuture.runAsync(() ->
                quizService.submitMultiplayerAnswer(
                        session.getId(), host.getParticipantToken(), correctId, 0));

        CompletableFuture<Void> playerAnswer = CompletableFuture.runAsync(() ->
                quizService.submitMultiplayerAnswer(
                        session.getId(), player.getParticipantToken(), correctId, 30_000));

        CompletableFuture.allOf(hostAnswer, playerAnswer)
                .get(5, TimeUnit.SECONDS);

        assertTrue(quizService.haveAllParticipantsAnswered(session.getId()));
        quizService.finishMultiplayerQuestion(session.getId());
        assertEquals(List.of(new QuizService.Standing("Host", 1_000, 1),
                new QuizService.Standing("Player2", 500, 2)), quizService.getMultiplayerStandings(session.getId()));
    }


    private ContestantQuizSession joinPlayer(QuizSession session) {
        return quizService.joinMultiplayerRoom(session.getId(), "Player2", UUID.randomUUID().toString());
    }
}
