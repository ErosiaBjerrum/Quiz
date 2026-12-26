package bybjerrum.service;

import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.*;
import bybjerrum.dto.QuizAnswerResponseDTO;
import bybjerrum.dto.StartQuizRequestDTO;
import bybjerrum.dto.TeamSetupDTO;
import bybjerrum.entity.*;
import bybjerrum.mapper.AnswerOptions;
import io.javalin.http.HttpResponseException;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.hibernate.SessionFactory;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class QuizServiceTest {

    @Test
    void startPrunesDisconnectedPlayersButKeepsReferencedContestants() {
        var host = quizService.createMultiplayerRoomWithFilters("Host", 5, List.of(Difficulty.EASY), List.of(), null);
        var otherHost = quizService.createMultiplayerRoomWithFilters("Other", 5, List.of(Difficulty.EASY), List.of(), null);
        var room = host.getQuizSession();
        var connected = joinPlayer(room);
        var orphan = quizService.joinMultiplayerRoom(room.getId(), "Orphan", UUID.randomUUID().toString());
        var shared = quizService.joinMultiplayerRoom(room.getId(), "Shared", UUID.randomUUID().toString());
        var hostReference = quizService.joinMultiplayerRoom(room.getId(), "Referenced", UUID.randomUUID().toString());
        var database = HibernateConfig.getEntityManagerFactoryForTest().unwrap(SessionFactory.class);
        database.inTransaction(em -> {
            var otherRoom = em.find(QuizSession.class, otherHost.getQuizSession().getId());
            em.persist(new ContestantQuizSession(em.find(Contestant.class, shared.getContestant().getId()), otherRoom));
            otherRoom.setHostContestantId(hostReference.getContestant().getId());
        });

        quizService.startMultiplayerQuiz(room.getId(), host.getParticipantToken(),
                Set.of(host.getParticipantToken(), connected.getParticipantToken()));

        assertEquals(2, participationDAO.getAllBySessionId(room.getId()).size());
        database.inSession(em -> {
            assertNull(em.find(Contestant.class, orphan.getContestant().getId()));
            assertNotNull(em.find(Contestant.class, shared.getContestant().getId()));
            assertNotNull(em.find(Contestant.class, hostReference.getContestant().getId()));
        });
    }

    @Test
    void replayPreservesAccountLinkAndAnonymizesSharedContestantAcrossAllResults() {
        var users = new UserDAO(HibernateConfig.getEntityManagerFactoryForTest());
        var user = users.createUser("replay@example.test", "Vært", "test-password");
        var host = quizService.createMultiplayerRoomWithFilters("Vært", 5, List.of(Difficulty.EASY),
                List.of(), user.getId());
        int id = host.getQuizSession().getId();
        var guest = quizService.joinMultiplayerRoom(id, "Anonym 1", UUID.randomUUID().toString());
        host.setScore(8);
        participationDAO.update(host);
        HibernateConfig.getEntityManagerFactoryForTest().unwrap(SessionFactory.class).inTransaction(em -> {
            var completed = em.find(QuizSession.class, id);
            completed.setPhase(QuizPhase.FINISHED);
            completed.setFinished(true);
            completed.setReplayAvailable(true);
        });

        var replay = quizService.replayRoom(id, host.getParticipantToken(),
                Set.of(host.getParticipantToken(), guest.getParticipantToken()));
        String newToken = replay.players().get(host.getParticipantToken()).participantToken();
        assertEquals(user.getId(), replay.players().get(host.getParticipantToken()).userId());
        assertEquals(host.getContestant().getId(), participationDAO.getByToken(newToken).getContestant().getId());
        quizService.joinMultiplayerRoom(replay.sessionId(), "Anonym 2", UUID.randomUUID().toString());
        users.deleteAccount(user.getId());
        var old = participationDAO.getByToken(host.getParticipantToken());
        var current = participationDAO.getByToken(newToken);
        assertEquals("Anonym 3", old.getContestant().getUsername());
        assertEquals("Anonym 3", current.getContestant().getUsername());
        assertNull(old.getUser());
        assertNull(current.getUser());
        assertEquals(8, old.getScore());
        assertEquals(0, current.getScore());
    }

    @Test
    void inactiveCategoryBlocksUnstartedRoomAndReplayConfiguration() {
        var emf = HibernateConfig.getEntityManagerFactoryForTest();
        var category = new CategoryDAO(emf).getByName("Geografi");
        var database = emf.unwrap(SessionFactory.class);
        var host = quizService.createMultiplayerRoomWithFilters("Vært", 5, List.of(Difficulty.EASY),
                List.of(category));
        int id = host.getQuizSession().getId();
        var guest = quizService.joinMultiplayerRoom(id, "Gæst", UUID.randomUUID().toString());
        var connected = Set.of(host.getParticipantToken(), guest.getParticipantToken());

        database.inTransaction(em -> em.find(Category.class, category.getId()).setActive(false));
        var startError = assertThrows(HttpResponseException.class,
                () -> quizService.startMultiplayerQuiz(id, host.getParticipantToken(), connected));
        assertEquals(400, startError.getStatus());
        assertEquals(QuizPhase.LOBBY, quizSessionDAO.getById(id).getPhase());

        database.inTransaction(em -> em.find(Category.class, category.getId()).setActive(true));
        assertEquals(QuizPhase.QUESTION,
                quizService.startMultiplayerQuiz(id, host.getParticipantToken(), connected).getPhase());
        database.inTransaction(em -> {
            var completed = em.find(QuizSession.class, id);
            completed.setPhase(QuizPhase.FINISHED);
            completed.setFinished(true);
            completed.setReplayAvailable(true);
            em.find(Category.class, category.getId()).setActive(false);
        });
        var replay = quizService.replayRoom(id, host.getParticipantToken(), connected);
        String newToken = replay.players().get(host.getParticipantToken()).participantToken();
        var request = new StartQuizRequestDTO();
        request.setNumberOfQuestions(5);
        request.setDifficulties(List.of(Difficulty.EASY));
        request.setCategoryIds(List.of(category.getId()));
        var previewError = assertThrows(HttpResponseException.class,
                () -> quizService.previewReplay(replay.sessionId(), newToken, request));
        assertEquals(400, previewError.getStatus());
        var configurationError = assertThrows(HttpResponseException.class,
                () -> quizService.configureReplay(replay.sessionId(), newToken, request));
        assertEquals(400, configurationError.getStatus());

        database.inTransaction(em -> em.find(Category.class, category.getId()).setActive(true));
        assertTrue(quizService.previewReplay(replay.sessionId(), newToken, request).enoughQuestions());
        quizService.configureReplay(replay.sessionId(), newToken, request);
        assertEquals(5, quizSessionDAO.getById(replay.sessionId()).getNumberOfQuestions());
    }

    @Test
    void registeredNamesAreNumberedWithinFifteenCharacters() {
        String displayName = "PeterLangtNavnX";
        var host = quizService.createMultiplayerRoomWithFilters(
                displayName, 5, List.of(Difficulty.EASY), List.of(), null);
        int id = host.getQuizSession().getId();
        var users = new UserDAO(HibernateConfig.getEntityManagerFactoryForTest());
        var secondAccount = users.createUser("second@example.test", "peterlangtnavnx", "test-password");
        var thirdAccount = users.createGoogleUser("third@example.test", displayName, "test-subject");
        var second = quizService.joinMultiplayerRoom(id, "peterlangtnavnx", UUID.randomUUID().toString(), secondAccount.getId());
        var third = quizService.joinMultiplayerRoom(id, displayName, UUID.randomUUID().toString(), thirdAccount.getId());

        assertEquals(displayName, host.getContestant().getUsername());
        assertEquals("peterlangtn (2)", second.getContestant().getUsername());
        assertEquals("PeterLangtN (3)", third.getContestant().getUsername());
        assertThrows(HttpResponseException.class,
                () -> quizService.joinMultiplayerRoom(id, displayName, UUID.randomUUID().toString()));
    }

    private final AtomicLong elapsedMillis = new AtomicLong();
    private QuizService quizService;
    private ContestantQuizSessionDAO participationDAO;
    private QuizSessionDAO quizSessionDAO;

    @BeforeEach
    void setUp() {

        EntityManagerFactory emf =
                HibernateConfig.getEntityManagerFactoryForTest();

        CategoryDAO categoryDAO = new CategoryDAO(emf);
        QuestionDAO questionDAO = new QuestionDAO(emf);

        quizSessionDAO = new QuizSessionDAO(emf);
        participationDAO = new ContestantQuizSessionDAO(emf);

        quizService = new QuizService(
                quizSessionDAO,
                participationDAO,
                questionDAO,
                new PersonalizedQuestionSelection(new QuestionHistoryDAO(emf), Clock.systemUTC()),
                new QuestionPresentationService(new QuestionHistoryDAO(emf), Clock.systemUTC()),
                () -> Instant.EPOCH.plusMillis(elapsedMillis.get())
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
        quizService.getCurrentQuestion(session.getId(), participantToken);
        Question question = currentQuestion(session.getId());

        Answer correctAnswer = question.getAnswers().stream()
                .filter(Answer::isCorrect)
                .findFirst()
                .orElseThrow();
        long correctAnswerId = optionId(session.getId(), question, correctAnswer);
        assertNotEquals(correctAnswer.getId(), correctAnswerId);

        QuizAnswerResponseDTO response = quizService.submitAnswer(
                session.getId(), participantToken, correctAnswerId, 1);

        assertTrue(response.isCorrect());
        assertEquals(correctAnswerId, response.getCorrectAnswerId());

        assertEquals(1_000, response.getPointsEarned());
        assertEquals(1_000, response.getTotalScore());

        ContestantQuizSession participation =
                participationDAO.getBySessionId(session.getId());

        assertEquals(1_000, participation.getScore());

        QuizSession updatedSession = quizSessionDAO.getById(session.getId());

        assertEquals(1, updatedSession.getCurrentQuestionIndex());
    }

    @Test
    void allThreeGameModesScoreTheSameAnswerTimes() {
        var solo = quizService.startQuizWithFilters("Solo", 5, List.of(Difficulty.EASY), List.of());
        int soloId = solo.getQuizSession().getId();
        String soloToken = solo.getParticipantToken();
        var firstSoloRound = quizService.getCurrentQuestion(soloId, soloToken);
        assertEquals(30_000, firstSoloRound.deadline() - firstSoloRound.answerStart());
        elapsedMillis.addAndGet(31);
        assertEquals(firstSoloRound.deadline(), quizService.getCurrentQuestion(soloId, soloToken).deadline());
        var fast = quizService.submitAnswer(soloId, soloToken, optionId(soloId, currentQuestion(soloId), true), 1);
        elapsedMillis.addAndGet(60_000);
        var secondSoloRound = quizService.getCurrentQuestion(soloId, soloToken);
        assertEquals(30_000, secondSoloRound.deadline() - secondSoloRound.serverTime());
        elapsedMillis.addAndGet(15_000);
        var slow = quizService.submitAnswer(soloId, soloToken, optionId(soloId, currentQuestion(soloId), true), 2);

        var host = quizService.createMultiplayerRoomWithFilters("Host", 5, List.of(Difficulty.EASY), List.of());
        int roomId = host.getQuizSession().getId();
        var guest = joinPlayer(host.getQuizSession());
        var question = quizService.startMultiplayerQuiz(roomId, host.getParticipantToken(),
                Set.of(host.getParticipantToken(), guest.getParticipantToken())).getQuestions().getFirst();
        long correct = optionId(roomId, question, true);
        quizService.submitMultiplayerAnswer(roomId, host.getParticipantToken(), correct, 31);
        quizService.submitMultiplayerAnswer(roomId, guest.getParticipantToken(), correct, 15_000);
        quizService.finishMultiplayerQuestion(roomId);

        assertEquals(999, fast.getPointsEarned());
        assertEquals(750, slow.getPointsEarned());
        assertEquals(List.of(new QuizService.Standing("Host", fast.getPointsEarned(), 1),
                new QuizService.Standing("Player2", slow.getPointsEarned(), 2)), quizService.getMultiplayerStandings(roomId));
        assertEquals(1_749, slow.getTotalScore());

        var captain = quizService.createMultiplayerRoomWithFilters("Host", 5, List.of(Difficulty.EASY),
                List.of(), null, null, null, 2);
        var player = joinPlayer(captain.getQuizSession());
        int teamRoom = captain.getQuizSession().getId();
        var connected = Set.of(captain.getParticipantToken(), player.getParticipantToken());
        var setup = new TeamSetupDTO(List.of(
                new TeamSetupDTO.Team(1, "Nord", List.of(captain.getId())),
                new TeamSetupDTO.Team(2, "Syd", List.of(player.getId()))));
        var teamQuiz = quizService.startMultiplayerQuiz(teamRoom, captain.getParticipantToken(), connected, connected, setup);
        long teamCorrect = optionId(teamRoom, teamQuiz.session().getQuestions().getFirst(), true);
        quizService.submitMultiplayerAnswer(teamRoom, captain.getParticipantToken(), teamCorrect, 31);
        quizService.submitMultiplayerAnswer(teamRoom, player.getParticipantToken(), teamCorrect, 15_000);
        quizService.removeRoomPlayer(teamRoom, player.getParticipantToken());
        assertThrows(HttpResponseException.class,
                () -> quizService.requireRoomParticipant(teamRoom, player.getParticipantToken()));
        assertTrue(quizService.haveAllParticipantsAnswered(teamRoom));
        assertNotNull(quizService.finishMultiplayerQuestionOnTimeout(teamRoom, 0));
        assertNull(quizService.finishMultiplayerQuestionOnTimeout(teamRoom, 0));
        var standings = quizService.getMultiplayerStandings(teamRoom);
        assertEquals(List.of(fast.getPointsEarned(), slow.getPointsEarned()),
                standings.stream().map(QuizService.Standing::score).toList());
        assertTrue(standings.getLast().members().getFirst().leftGame());

        quizService.nextMultiplayerQuestion(teamRoom, captain.getParticipantToken());
        var timeout = quizService.finishMultiplayerQuestionOnTimeout(teamRoom, 1);
        assertEquals(Set.of(captain.getParticipantToken()), timeout.playerAnswers().keySet());
        assertNull(timeout.playerAnswers().get(captain.getParticipantToken()).answerId());
        assertEquals(standings, quizService.getMultiplayerStandings(teamRoom));
    }

    @Test
    void teamScoreAccumulatesTheAverageOfEachQuestion() {
        var host = quizService.createMultiplayerRoomWithFilters("Host", 5, List.of(Difficulty.EASY),
                List.of(), null, null, null, 2);
        int id = host.getQuizSession().getId();
        var partner = joinPlayer(host.getQuizSession());
        var opponent = quizService.joinMultiplayerRoom(id, "Bo", UUID.randomUUID().toString());
        var connected = Set.of(host.getParticipantToken(), partner.getParticipantToken(), opponent.getParticipantToken());
        var setup = new TeamSetupDTO(List.of(
                new TeamSetupDTO.Team(1, "Nord", List.of(host.getId(), partner.getId())),
                new TeamSetupDTO.Team(2, "Syd", List.of(opponent.getId()))));
        var quiz = quizService.startMultiplayerQuiz(id, host.getParticipantToken(), connected, connected, setup);

        long first = optionId(id, quiz.session().getQuestions().getFirst(), true);
        quizService.submitMultiplayerAnswer(id, host.getParticipantToken(), first, 12_000);
        quizService.submitMultiplayerAnswer(id, partner.getParticipantToken(), first, 24_000);
        quizService.finishMultiplayerQuestionOnTimeout(id, 0);
        assertEquals((800 + 600) / 2, quizService.getMultiplayerStandings(id).getFirst().score());

        var second = quizService.nextMultiplayerQuestion(id, host.getParticipantToken());
        quizService.submitMultiplayerAnswer(id, host.getParticipantToken(), optionId(id, second, true), 18_000);
        quizService.submitMultiplayerAnswer(id, partner.getParticipantToken(), optionId(id, second, false), 1_000);
        quizService.finishMultiplayerQuestionOnTimeout(id, 1);
        var north = quizService.getMultiplayerStandings(id).getFirst();
        assertEquals(700 + (700 + 0) / 2, north.score());
        assertEquals(List.of(1500, 600), north.members().stream().map(TeamService.Member::score).toList());
    }

    @Test
    void singleplayerDistinguishesWrongAnswersAndTimeouts() {
        var solo = quizService.startQuizWithFilters("Solo", 5, List.of(Difficulty.EASY), List.of());
        int id = solo.getQuizSession().getId();
        String token = solo.getParticipantToken();
        quizService.getCurrentQuestion(id, token);
        var wrong = quizService.submitAnswer(id, token, optionId(id, currentQuestion(id), false), 1);
        assertFalse(wrong.isCorrect());
        assertFalse(wrong.isTimedOut());
        assertEquals(0, wrong.getPointsEarned());

        quizService.getCurrentQuestion(id, token);
        elapsedMillis.addAndGet(30_000);
        assertThrows(HttpResponseException.class, () -> quizService.submitAnswer(id, token, null, 2));
        elapsedMillis.incrementAndGet();
        var timeout = quizService.submitAnswer(id, token, null, 2);
        assertFalse(timeout.isCorrect());
        assertTrue(timeout.isTimedOut());
        assertEquals(0, timeout.getPointsEarned());

        quizService.getCurrentQuestion(id, token);
        assertThrows(HttpResponseException.class, () -> quizService.submitAnswer(id, token, null, 2));
        elapsedMillis.addAndGet(30_001);
        var late = quizService.submitAnswer(id, token, optionId(id, currentQuestion(id), true), 3);
        assertFalse(late.isCorrect());
        assertTrue(late.isTimedOut());
        assertEquals(0, late.getTotalScore());
        assertEquals(3, quizService.getQuizStatus(id, token).getAnsweredQuestions());
    }

    @Test
    void acceptsOnlyOneOfTwoConcurrentIdenticalSingleplayerAnswers() throws Exception {
        assertSingleplayerAnswerRace(true);
    }

    @Test
    void acceptsOnlyOneOfTwoConcurrentDifferentSingleplayerAnswers() throws Exception {
        assertSingleplayerAnswerRace(false);
    }

    private Question currentQuestion(int sessionId) {
        QuizSession session = quizSessionDAO.getById(sessionId);
        return session.getQuestions().get(session.getCurrentQuestionIndex());
    }

    private long optionId(int sessionId, Question question, Answer answer) {
        int index = quizSessionDAO.getById(sessionId).getCurrentQuestionIndex();
        return AnswerOptions.idFor(AnswerOptions.forRound(sessionId, index, question), answer);
    }

    private long optionId(int sessionId, Question question, boolean correct) {
        return optionId(sessionId, question, question.getAnswers().stream()
                .filter(answer -> answer.isCorrect() == correct).findFirst().orElseThrow());
    }

    private void assertSingleplayerAnswerRace(boolean sameAnswer) throws Exception {
        ContestantQuizSession player = quizService.startQuizWithFilters("Testspiller", 5, List.of(Difficulty.EASY), List.of());
        QuizSession session = player.getQuizSession();
        int sessionId = session.getId();
        String participantToken = player.getParticipantToken();
        quizService.getCurrentQuestion(sessionId, participantToken);
        Question first = currentQuestion(sessionId);
        Answer correct = first.getAnswers().stream().filter(Answer::isCorrect).findFirst().orElseThrow();
        Answer second = sameAnswer ? correct
                : first.getAnswers().stream().filter(answer -> !answer.isCorrect()).findFirst().orElseThrow();
        var options = AnswerOptions.forRound(sessionId, 0, first);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);

        QuizAnswerResponseDTO accepted;
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            var requests = List.of(correct, second).stream().map(answer -> executor.submit(() -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                try {
                    QuizAnswerResponseDTO response = quizService.submitAnswer(sessionId, participantToken,
                            AnswerOptions.idFor(options, answer), 1);
                    assertEquals(answer.isCorrect(), response.isCorrect());
                    return response;
                } catch (HttpResponseException duplicate) {
                    assertEquals("QUESTION_NOT_ACTIVE", duplicate.getDetails().get("code"));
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

        int expectedScore = accepted.isCorrect() ? 1_000 : 0;
        assertEquals(expectedScore, accepted.getPointsEarned());
        assertEquals(expectedScore, accepted.getTotalScore());
        assertEquals(1, quizService.getQuizStatus(sessionId, participantToken).getAnsweredQuestions());
        assertEquals(expectedScore, quizService.getQuizStatus(sessionId, participantToken).getScore());

        for (int i = 1; i < session.getNumberOfQuestions(); i++) {
            quizService.getCurrentQuestion(sessionId, participantToken);
            Question next = currentQuestion(sessionId);
            long wrongAnswerId = optionId(sessionId, next, false);
            quizService.submitAnswer(sessionId, participantToken, wrongAnswerId, i + 1);
        }

        assertThrows(IllegalArgumentException.class,
                () -> quizService.submitAnswer(sessionId, participantToken, AnswerOptions.idFor(options, correct), 1));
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

            quizService.getCurrentQuestion(session.getId(), participantToken);
            Question question = currentQuestion(session.getId());

            long correctAnswerId = optionId(session.getId(), question, true);

            quizService.submitAnswer(session.getId(), participantToken, correctAnswerId, i + 1);
        }

        QuizSession updatedSession =
                quizSessionDAO.getById(session.getId());

        assertTrue(updatedSession.isFinished());
        assertEquals(5, updatedSession.getCurrentQuestionIndex());

        ContestantQuizSession participation =
                participationDAO.getBySessionId(session.getId());

        assertEquals(5_000, participation.getScore());
    }

    @Test
    void testCreateAndJoinMultiplayerRoom() {

        ContestantQuizSession host = quizService.createMultiplayerRoomWithFilters("Host", 5, List.of(Difficulty.EASY), List.of(), null);
        QuizSession session = host.getQuizSession();

        assertNotNull(session.getRoomCode());
        assertEquals(4, session.getRoomCode().length());
        assertEquals(QuizPhase.LOBBY, session.getPhase());
        assertTrue(quizSessionDAO.getById(session.getId()).getQuestions().isEmpty());

        ContestantQuizSession player = joinPlayer(session);

        assertNotNull(player.getParticipantToken());
        assertEquals(List.of("Host", "Player2"),
                quizService.getRoomParticipants(session.getId(), player.getParticipantToken(),
                        Set.of(host.getParticipantToken(), player.getParticipantToken())));
    }

    @Test
    void reusesFinishedCodesAndRejectsAllocationWhenAllCodesAreActive() throws Exception {
        var host = quizService.createMultiplayerRoomWithFilters(
                "Tidligere vært", 5, List.of(Difficulty.EASY), List.of(), null);
        int finishedId = host.getQuizSession().getId();
        String oldCode = host.getQuizSession().getRoomCode();
        String freeCode = oldCode.equals("0000") ? "0001" : "0000";
        host.setScore(7);
        participationDAO.update(host);
        quizService.abortMultiplayerQuiz(finishedId);

        try (var em = HibernateConfig.getEntityManagerFactoryForTest().createEntityManager()) {
            em.getTransaction().begin();
            em.createNativeQuery("""
                    INSERT INTO quizsession (roomcode, phase, finished, numberofquestions, currentquestionindex)
                    SELECT code, 'LOBBY', false, 5, 0
                    FROM (SELECT lpad(cast(n AS text), 4, '0') AS code FROM generate_series(0, 9999) AS n) AS pool
                    WHERE code <> :oldCode AND code <> :freeCode
                    """).setParameter("oldCode", oldCode).setParameter("freeCode", freeCode).executeUpdate();
            em.createNativeQuery("""
                    UPDATE quizsession SET phase = 'FINISHED', finished = true, replayavailable = true
                    WHERE roomcode = (SELECT min(roomcode) FROM quizsession WHERE phase = 'LOBBY')
                    """).executeUpdate();
            em.getTransaction().commit();
        }

        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var first = executor.submit(() -> {
                start.await();
                return quizService.createMultiplayerRoomWithFilters("Vært A", 5, List.of(Difficulty.EASY), List.of(), null);
            });
            var second = executor.submit(() -> {
                start.await();
                return quizService.createMultiplayerRoomWithFilters("Vært B", 5, List.of(Difficulty.EASY), List.of(), null);
            });
            start.countDown();
            var a = first.get(10, TimeUnit.SECONDS).getQuizSession();
            var b = second.get(10, TimeUnit.SECONDS).getQuizSession();
            assertEquals(Set.of(oldCode, freeCode), Set.of(a.getRoomCode(), b.getRoomCode()));
            assertEquals(a.getId(), quizService.requireJoinableRoom(a.getRoomCode(), "Ny spiller").getId());
        }

        assertTrue(quizSessionDAO.getById(finishedId).isFinished());
        assertNull(quizSessionDAO.getById(finishedId).getRoomCode());
        assertEquals(7, participationDAO.getBySessionId(finishedId).getScore());
        assertNotNull(quizService.requireRoomParticipant(finishedId, host.getParticipantToken()));
        assertEquals(404, assertThrows(HttpResponseException.class,
                () -> quizService.getCurrentQuestion(finishedId, host.getParticipantToken())).getStatus());
        var error = assertThrows(HttpResponseException.class, () -> quizService.createMultiplayerRoomWithFilters(
                "Vært C", 5, List.of(Difficulty.EASY), List.of(), null));
        assertEquals(503, error.getStatus());
        assertEquals("NO_ROOM_CODE_AVAILABLE", error.getDetails().get("code"));
    }

    @Test
    void testMultiplayerScoring() {

        ContestantQuizSession host = quizService.createMultiplayerRoomWithFilters(
                "Host", 5, List.of(Difficulty.EASY), List.of());
        QuizSession session = host.getQuizSession();

        ContestantQuizSession player = joinPlayer(session);

        Question question = quizService.startMultiplayerQuiz(
                session.getId(), host.getParticipantToken(), Set.of(host.getParticipantToken(), player.getParticipantToken()))
                .getQuestions().getFirst();

        long correctId = optionId(session.getId(), question, true);
        long wrongId = optionId(session.getId(), question, false);

        quizService.submitMultiplayerAnswer(
                session.getId(), host.getParticipantToken(), correctId, 29_999);

        quizService.submitMultiplayerAnswer(
                session.getId(), player.getParticipantToken(), wrongId, 0);

        assertNull(quizService.finishMultiplayerQuestionOnTimeout(session.getId(), 1));
        assertEquals(QuizPhase.QUESTION, quizService.getQuizSession(session.getId()).getPhase());
        assertNotNull(quizService.finishMultiplayerQuestionOnTimeout(session.getId(), 0));
        assertNull(quizService.finishMultiplayerQuestionOnTimeout(session.getId(), 0));

        assertEquals(List.of(new QuizService.Standing("Host", 500, 1),
                new QuizService.Standing("Player2", 0, 2)), quizService.getMultiplayerStandings(session.getId()));
    }


    @Test
    void standingsUseDenseRanksAfterTiedScores() {
        var host = quizService.createMultiplayerRoomWithFilters(
                "Vært", 5, List.of(Difficulty.EASY), List.of());
        int sessionId = host.getQuizSession().getId();
        var ada = quizService.joinMultiplayerRoom(sessionId, "Ada", UUID.randomUUID().toString());
        var bo = quizService.joinMultiplayerRoom(sessionId, "Bo", UUID.randomUUID().toString());
        var dia = quizService.joinMultiplayerRoom(sessionId, "Dia", UUID.randomUUID().toString());
        var first = quizService.startMultiplayerQuiz(sessionId, host.getParticipantToken(),
                Set.of(host.getParticipantToken(), ada.getParticipantToken(), bo.getParticipantToken(), dia.getParticipantToken()))
                .getQuestions().getFirst();
        long firstAnswer = optionId(sessionId, first, true);
        for (var player : List.of(host, ada, bo)) {
            quizService.submitMultiplayerAnswer(sessionId, player.getParticipantToken(), firstAnswer, 100);
        }
        quizService.finishMultiplayerQuestion(sessionId);
        var second = quizService.nextMultiplayerQuestion(sessionId, host.getParticipantToken());
        long secondAnswer = optionId(sessionId, second, true);
        quizService.submitMultiplayerAnswer(sessionId, host.getParticipantToken(), secondAnswer, 100);
        quizService.finishMultiplayerQuestion(sessionId);

        assertEquals(List.of(new QuizService.Standing("Vært", 1_996, 1),
                new QuizService.Standing("Ada", 998, 2), new QuizService.Standing("Bo", 998, 2),
                new QuizService.Standing("Dia", 0, 3)), quizService.getMultiplayerStandings(sessionId));
    }

    @Test
    void testConcurrentMultiplayerAnswers() throws Exception {

        ContestantQuizSession host = quizService.createMultiplayerRoomWithFilters(
                "Host", 5, List.of(Difficulty.EASY), List.of());
        QuizSession session = host.getQuizSession();

        ContestantQuizSession player = joinPlayer(session);

        Question question = quizService.startMultiplayerQuiz(
                session.getId(), host.getParticipantToken(), Set.of(host.getParticipantToken(), player.getParticipantToken()))
                .getQuestions().getFirst();

        long correctId = optionId(session.getId(), question, true);

        CompletableFuture<Void> hostAnswer = CompletableFuture.runAsync(() ->
                quizService.submitMultiplayerAnswer(
                        session.getId(), host.getParticipantToken(), correctId, 0));

        CompletableFuture<Void> playerAnswer = CompletableFuture.runAsync(() ->
                quizService.submitMultiplayerAnswer(
                        session.getId(), player.getParticipantToken(), correctId, 30_000));

        CompletableFuture.allOf(hostAnswer, playerAnswer)
                .get(5, TimeUnit.SECONDS);

        assertTrue(quizService.haveAllParticipantsAnswered(session.getId()));
        var startScoring = new CompletableFuture<Integer>();
        var firstFinish = startScoring.thenApplyAsync(this::finishRoundStatus);
        var secondFinish = startScoring.thenApplyAsync(this::finishRoundStatus);
        startScoring.complete(session.getId());
        assertEquals(List.of(200, 400), List.of(firstFinish.get(5, TimeUnit.SECONDS),
                secondFinish.get(5, TimeUnit.SECONDS)).stream().sorted().toList());
        assertEquals(List.of(new QuizService.Standing("Host", 1_000, 1),
                new QuizService.Standing("Player2", 500, 2)), quizService.getMultiplayerStandings(session.getId()));
    }

    private int finishRoundStatus(int sessionId) {
        try {
            quizService.finishMultiplayerQuestion(sessionId);
            return 200;
        } catch (HttpResponseException e) {
            return e.getStatus();
        }
    }

    @Test
    void waitingAdmissionAndSecondStartSeeTheCommittedPhase() throws Exception {
        var host = quizService.createMultiplayerRoomWithFilters("Host", 5, List.of(Difficulty.EASY), List.of(), null);
        var room = host.getQuizSession();
        int sessionId = room.getId();
        var player = joinPlayer(room);
        var tokens = Set.of(host.getParticipantToken(), player.getParticipantToken());
        var selecting = new CountDownLatch(1);
        var finishSelection = new CompletableFuture<Void>();
        var emf = HibernateConfig.getEntityManagerFactoryForTest();
        try (var executor = Executors.newFixedThreadPool(3)) {
            var first = executor.submit(() -> quizSessionDAO.startMultiplayerRoom(sessionId, tokens, (em, session, players) -> {
                selecting.countDown();
                finishSelection.orTimeout(10, TimeUnit.SECONDS).join();
                return new QuestionDAO(emf).getQuestionsForFilters(em, session.getDifficultyFilters(), session.getCategoryFilters());
            }));
            assertTrue(selecting.await(5, TimeUnit.SECONDS));
            var second = executor.submit(() -> quizService.startMultiplayerQuiz(sessionId, host.getParticipantToken(), tokens));
            var joining = executor.submit(() -> quizService.joinMultiplayerRoom(sessionId, "Late player", UUID.randomUUID().toString()));
            try {
                awaitWaitingRoomTransactions(emf.unwrap(SessionFactory.class));
            } finally {
                finishSelection.complete(null);
            }

            var started = first.get(5, TimeUnit.SECONDS);
            var startFailure = assertThrows(ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS));
            assertEquals("Quizzen er allerede startet.", startFailure.getCause().getMessage());
            var joinFailure = assertThrows(ExecutionException.class, () -> joining.get(5, TimeUnit.SECONDS));
            assertEquals("ROOM_ALREADY_STARTED",
                    assertInstanceOf(HttpResponseException.class, joinFailure.getCause()).getDetails().get("code"));
            assertEquals(2, participationDAO.getAllBySessionId(sessionId).size());
            var saved = quizSessionDAO.getById(sessionId);
            assertEquals(QuizPhase.QUESTION, saved.getPhase());
            assertEquals(5, saved.getQuestions().size());
            assertEquals(started.getQuestions().stream().map(Question::getId).toList(),
                    saved.getQuestions().stream().map(Question::getId).toList());
        }
    }

    private void awaitWaitingRoomTransactions(SessionFactory database) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            long waiting = database.fromSession(em -> em.createNativeQuery("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock' AND query ILIKE '%quizsession%'
                    """, Long.class).getSingleResult());
            if (waiting >= 2) return;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("The second start and the admission did not both wait for the room lock");
    }


    private ContestantQuizSession joinPlayer(QuizSession session) {
        return quizService.joinMultiplayerRoom(session.getId(), "Player2", UUID.randomUUID().toString());
    }
}
