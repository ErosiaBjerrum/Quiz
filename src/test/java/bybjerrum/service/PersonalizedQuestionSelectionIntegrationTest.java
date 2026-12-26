package bybjerrum.service;

import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.ContestantQuizSessionDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.dao.QuestionHistoryDAO;
import bybjerrum.dao.QuizSessionDAO;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.entity.User;
import bybjerrum.entity.UserQuestionHistory;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static java.util.stream.Collectors.counting;
import static java.util.stream.Collectors.groupingBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersonalizedQuestionSelectionIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static EntityManagerFactory emf;
    private static SessionFactory database;
    private static PersonalizedQuestionSelection selection;

    @BeforeAll
    static void setUp() {
        emf = HibernateConfig.getEntityManagerFactoryForTest();
        database = emf.unwrap(SessionFactory.class);
        selection = new PersonalizedQuestionSelection(new QuestionHistoryDAO(emf), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterAll
    static void tearDown() {
        HibernateConfig.shutdownTestEmf();
    }

    @Test
    void startsPersonalizedSingleplayerUsingOnlyThePlayersHistory() {
        var fixture = database.fromTransaction(session -> {
            var category = new Category("Singleplayer history");
            var otherCategory = new Category("Outside filters");
            var user = new User("history@example.test", "History player", "test-password");
            var otherUser = User.fromGoogle("other@example.test", "Other player", "test-other");
            session.persist(category);
            session.persist(otherCategory);
            session.persist(user);
            session.persist(otherUser);
            for (int i = 1; i <= 6; i++) {
                var question = new Question("Small pool " + i, Difficulty.EASY, category, List.of());
                session.persist(question);
                if (i == 6) session.persist(new UserQuestionHistory(user, question, NOW, 3));
                if (i == 1) session.persist(new UserQuestionHistory(otherUser, question, NOW, 8));
            }
            var filtered = new Question("Filtered out", Difficulty.EASY, otherCategory, List.of());
            session.persist(filtered);
            session.persist(new UserQuestionHistory(user, filtered, NOW, 3));
            return new Fixture(category, user, otherUser);
        });

        var questionDAO = new QuestionDAO(emf);
        var candidates = questionDAO.getQuestionsForFilters(List.of(), List.of(fixture.category()));
        assertEquals(1, new QuestionHistoryDAO(emf).findForSelection(Set.of(fixture.user().getId()),
                Set.copyOf(candidates.stream().map(Question::getId).toList())).size());

        var quizService = new QuizService(new QuizSessionDAO(emf),
                new ContestantQuizSessionDAO(emf), questionDAO, selection,
                new QuestionPresentationService(new QuestionHistoryDAO(emf), Clock.fixed(NOW, ZoneOffset.UTC)), Clock.fixed(NOW, ZoneOffset.UTC));
        var player = quizService.startQuizWithFilters("History player", 5, List.of(),
                List.of(fixture.category()), fixture.user().getId());
        var chosen = player.getQuizSession().getQuestions();
        assertEquals(fixture.user().getId(), player.getUser().getId());
        assertEquals(5, chosen.size());
        assertTrue(chosen.stream().anyMatch(q -> q.getText().equals("Small pool 1")));
        assertFalse(chosen.stream().anyMatch(q -> q.getText().equals("Small pool 6")));

        var stats = database.getStatistics();
        stats.setStatisticsEnabled(true);
        try {
            stats.clear();
            var withGuests = selection.select(candidates, 5, Arrays.asList(null, fixture.user().getId(), null));
            assertEquals(Set.copyOf(chosen.stream().map(Question::getId).toList()),
                    Set.copyOf(withGuests.stream().map(Question::getId).toList()));
            assertEquals(1, stats.getPrepareStatementCount());
            stats.clear();
            var group = selection.select(candidates, 5,
                    Arrays.asList(fixture.otherUser().getId(), null, fixture.user().getId(), fixture.otherUser().getId()));
            assertTrue(group.stream().anyMatch(q -> q.getText().equals("Small pool 6")));
            assertFalse(group.stream().anyMatch(q -> q.getText().equals("Small pool 1")));
            assertEquals(1, stats.getPrepareStatementCount());
            stats.clear();
            assertEquals(5, selection.select(candidates, 5, Arrays.asList(null, null)).size());
            assertEquals(0, stats.getPrepareStatementCount());
        } finally {
            stats.setStatisticsEnabled(false);
        }
    }

    @Test
    void measuresSelectionWithTenThousandQuestionsAndSixteenAccounts() {
        seedBenchmark();
        var categories = database.fromSession(session -> session.createQuery(
                "FROM Category WHERE name LIKE 'Perf %'", Category.class).getResultList());
        var accounts = database.fromSession(session -> session.createQuery(
                "SELECT id FROM User WHERE email LIKE 'benchmark-%@example.test'", Long.class).getResultList());
        var questionDAO = new QuestionDAO(emf);
        var candidates = questionDAO.getQuestionsForFilters(List.of(), categories);
        long historyCount = database.fromSession(session -> session.createQuery("""
                SELECT count(*) FROM UserQuestionHistory WHERE id.userId IN :accounts
                """, Long.class).setParameter("accounts", accounts).getSingleResult());
        assertEquals(10_000, candidates.size());
        assertEquals(16, accounts.size());
        assertEquals(115_200, historyCount);

        var stats = database.getStatistics();
        stats.setStatisticsEnabled(true);
        try {
            for (int warmup = 0; warmup < 3; warmup++) {
                selection.select(questionDAO.getQuestionsForFilters(List.of(), categories), 20, accounts);
            }

            var candidateTimes = new ArrayList<Double>();
            var selectionTimes = new ArrayList<Double>();
            var totalTimes = new ArrayList<Double>();
            for (int run = 0; run < 5; run++) {
                stats.clear();
                long start = System.nanoTime();
                candidates = questionDAO.getQuestionsForFilters(List.of(), categories);
                long candidatesLoaded = System.nanoTime();
                var chosen = selection.select(candidates, 20, accounts);
                long selectionFinished = System.nanoTime();

                candidateTimes.add((candidatesLoaded - start) / 1e6);
                selectionTimes.add((selectionFinished - candidatesLoaded) / 1e6);
                totalTimes.add((selectionFinished - start) / 1e6);
                assertEquals(2, stats.getPrepareStatementCount(), "One candidate query and one history query");
                assertEquals(20, Set.copyOf(chosen).size());
                assertEquals(20, chosen.stream().map(q -> q.getCategory().getId()).distinct().count());
                var byDifficulty = chosen.stream().collect(groupingBy(Question::getDifficulty, counting()));
                assertEquals(5, byDifficulty.size());
                assertTrue(byDifficulty.values().stream().allMatch(count -> count == 4));
                assertTrue(chosen.stream().allMatch(q -> q.getText().startsWith("Benchmark unseen ")));
            }
            System.out.printf(Locale.ROOT, "6D benchmark milliseconds -- candidates: %s; history and selection: %s; total: %s%n",
                    candidateTimes, selectionTimes, totalTimes);
        } finally {
            stats.setStatisticsEnabled(false);
        }
    }

    private static void seedBenchmark() {
        database.inTransaction(session -> session.doWork(connection -> {
            try (var sql = connection.createStatement()) {
                sql.executeUpdate("""
                        INSERT INTO app_users (createdAt, email, displayName, role)
                        SELECT now(), 'benchmark-' || number || '@example.test', 'Benchmark ' || number, 'USER'
                        FROM generate_series(1, 16) AS number
                        """);
                sql.executeUpdate("""
                        INSERT INTO category (name)
                        SELECT 'Perf ' || number FROM generate_series(1, 20) AS number
                        """);
                sql.executeUpdate("""
                        INSERT INTO question (category_id, difficulty, text)
                        SELECT c.id, (ARRAY['VERY_EASY', 'EASY', 'MEDIUM', 'HARD', 'VERY_HARD'])
                            [((number - 1) / 20) % 5 + 1],
                            CASE WHEN ((number - 1) / 100) % 10 = 0 THEN 'Benchmark unseen ' ELSE 'Benchmark seen ' END
                            || number
                        FROM generate_series(1, 10000) AS number
                        JOIN category c ON c.name = 'Perf ' || ((number - 1) % 20 + 1)
                        """);
                sql.executeUpdate("""
                        INSERT INTO user_question_history (question_id, user_id, last_seen_at, view_count)
                        SELECT question.id, account.id,
                            TIMESTAMPTZ '2026-03-01 10:00:00+00' - INTERVAL '12 hours' * ((question.number + account.number) % 180),
                            1 + (question.number * account.number) % 12
                        FROM (SELECT id, row_number() OVER (ORDER BY id) AS number
                              FROM question WHERE text LIKE 'Benchmark seen %') question
                        CROSS JOIN (SELECT id, row_number() OVER (ORDER BY id) AS number
                                    FROM app_users WHERE email LIKE 'benchmark-%@example.test') account
                        WHERE (question.number + account.number) % 10 < 8
                        """);
            }
        }));
    }

    private record Fixture(Category category, User user, User otherUser) {}
}
