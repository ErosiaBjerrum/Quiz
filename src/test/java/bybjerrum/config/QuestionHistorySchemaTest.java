package bybjerrum.config;

import bybjerrum.dao.ContestantQuizSessionDAO;
import bybjerrum.dao.QuestionHistoryDAO;
import bybjerrum.dao.QuestionHistoryDAO.Presentation;
import bybjerrum.dao.UserDAO;
import bybjerrum.entity.Category;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizSession;
import bybjerrum.entity.User;
import bybjerrum.entity.UserQuestionHistory;
import jakarta.persistence.PersistenceException;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class QuestionHistorySchemaTest {
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:15.3-alpine3.18");
    private static final Instant SEEN_AT = Instant.parse("2026-01-03T10:00:00Z");
    private static final List<String> EXISTING_TABLES = List.of("app_users", "refresh_sessions", "category",
            "question", "answer", "contestant", "quizsession", "quizsession_question", "contestantquizsession");
    private static final List<String> HISTORY_TABLES = List.of("user_question_history",
            "quiz_session_category_filter", "quiz_session_difficulty_filter");

    @BeforeAll
    static void startPostgres() {
        POSTGRES.start();
    }

    @AfterAll
    static void stopPostgres() {
        POSTGRES.stop();
    }

    @Test
    void hibernateCreatesFreshSchemaWithHistoryConstraints() throws Exception {
        String url = createIsolatedSchema("fresh_6d");
        try (SessionFactory database = createMapping(url, "create-drop");
             Connection connection = connect(url)) {
            execute(connection, readResource("/schema/6c-data.sql")
                    .replace(", scoringMode)", ")")
                    .replace("'LOBBY', NULL)", "'LOBBY')")
                    .replace("'FINISHED', 'SPEED_BONUS')", "'FINISHED')"));
            verifyMapping(database);
            verifyConstraints(connection);
        }
    }

    @Test
    void migratesThe6cSchemaAndPreservesLegacyRows() throws Exception {
        String url = createIsolatedSchema("migrated_6c");
        try (Connection connection = connect(url)) {
            execute(connection, readResource("/schema/6c.sql"));
            execute(connection, readResource("/schema/6c-data.sql"));
            var before = snapshot(connection, EXISTING_TABLES, false);

            execute(connection, Files.readString(Path.of("docs/add-question-history.sql")));
            execute(connection, Files.readString(Path.of("docs/add-question-presentation-receipts.sql")));
            assertEquals(before, snapshot(connection, EXISTING_TABLES, false));
            assertEquals(List.of("3"), query(connection, """
                    SELECT count(*) FROM contestantquizsession WHERE user_id IS NULL
                    """));
            for (String table : HISTORY_TABLES) {
                assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM " + table));
            }
            assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM quiz_question_receipt"));

            execute(connection, Files.readString(Path.of("docs/add-question-administration.sql")));
            execute(connection, Files.readString(Path.of("docs/add-question-order.sql")));
            execute(connection, Files.readString(Path.of("docs/add-multiplayer-replay.sql")));
            execute(connection, readResource("/db/migration/V9__add_avatars.sql"));
            execute(connection, readResource("/db/migration/V10__add_category_administration.sql"));
            execute(connection, readResource("/db/migration/V11__add_singleplayer_answer_start.sql"));
            execute(connection, readResource("/db/migration/V12__add_team_mode.sql"));
            assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM quizsession WHERE questionorder IS NOT NULL"));
            assertEquals(List.of("2"), query(connection, """
                    SELECT count(*) FROM question WHERE active AND NOT replaced AND original_id IS NULL AND image_id IS NULL
                    """));
            try (SessionFactory database = createMapping(url, "validate")) {
                verifyMapping(database);
                verifyConstraints(connection);
                var legacyNames = query(connection, """
                        SELECT c.username FROM contestantquizsession p JOIN contestant c ON c.id = p.contestant_id
                        WHERE p.id NOT IN (1, 2) ORDER BY p.id
                        """);
                var participants = new ContestantQuizSessionDAO(database);
                var stalePlayer = participants.getByToken("fixture-host");
                var users = new UserDAO(database);
                var beforeDeletion = snapshot(connection, List.of("app_users", "refresh_sessions", "contestant",
                        "contestantquizsession", "user_question_history", "quiz_question_receipt"), true);
                execute(connection, "ALTER TABLE contestant ADD CONSTRAINT test_reject_anonymization CHECK (username <> 'Anonym 1')");
                try {
                    assertThrows(PersistenceException.class, () -> users.deleteAccount(1L));
                    assertEquals(beforeDeletion, snapshot(connection, List.copyOf(beforeDeletion.keySet()), true));
                } finally {
                    execute(connection, "ALTER TABLE contestant DROP CONSTRAINT test_reject_anonymization");
                }
                users.deleteAccount(1L);
                stalePlayer.setScore(3202);
                participants.update(stalePlayer);
                var player = participants.getByToken("fixture-host");
                assertNull(player.getUser());
                assertEquals("Anonym 1", player.getContestant().getUsername());
                assertEquals(3202, player.getScore());
                assertNull(participants.getByToken("fixture-single").getUser());
                for (String table : List.of("user_question_history", "quiz_question_receipt", "refresh_sessions")) {
                    assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM " + table + " WHERE user_id = 1"));
                }
                assertEquals(legacyNames, query(connection, """
                        SELECT c.username FROM contestantquizsession p JOIN contestant c ON c.id = p.contestant_id
                        WHERE p.id NOT IN (1, 2) ORDER BY p.id
                        """));
            }
        }
    }

    @Test
    void upgradesTheRoundMarkerWithoutChangingExistingHistoryOrGameData() throws Exception {
        String url = createIsolatedSchema("old_6d_history");
        try (Connection connection = connect(url)) {
            execute(connection, readResource("/schema/6c.sql"));
            execute(connection, readResource("/schema/6c-data.sql"));
            execute(connection, Files.readString(Path.of("docs/add-question-history.sql")));
            execute(connection, """
                    UPDATE contestantquizsession SET user_id = 1, last_presented_round = 2 WHERE id = 2;
                    INSERT INTO user_question_history VALUES (1, 2, TIMESTAMPTZ '2026-01-03T10:00:00Z', 7);
                    INSERT INTO quiz_session_category_filter VALUES (2, 1);
                    INSERT INTO quiz_session_difficulty_filter VALUES (2, 'HARD');
                    """);
            var tables = new ArrayList<>(EXISTING_TABLES);
            tables.addAll(HISTORY_TABLES);
            var before = snapshot(connection, tables, true);

            execute(connection, Files.readString(Path.of("docs/add-question-presentation-receipts.sql")));
            assertEquals(before, snapshot(connection, tables, true));
            assertEquals(List.of("3"), query(connection, """
                    SELECT presented_rounds FROM quiz_question_receipt WHERE quiz_session_id = 2 AND user_id = 1
                    """));
            execute(connection, Files.readString(Path.of("docs/add-question-administration.sql")));
            execute(connection, Files.readString(Path.of("docs/add-question-order.sql")));
            execute(connection, Files.readString(Path.of("docs/add-multiplayer-replay.sql")));
            execute(connection, readResource("/db/migration/V9__add_avatars.sql"));
            execute(connection, readResource("/db/migration/V10__add_category_administration.sql"));
            execute(connection, readResource("/db/migration/V11__add_singleplayer_answer_start.sql"));
            execute(connection, readResource("/db/migration/V12__add_team_mode.sql"));
            assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM quizsession WHERE questionorder IS NOT NULL"));
            try (SessionFactory database = createMapping(url, "validate")) {
                new QuestionHistoryDAO(database).recordPresentation(new Presentation(2, 1, 1, 2), SEEN_AT);
            }
            assertEquals(before, snapshot(connection, tables, true));
            assertLegacyMarkerRemoved(connection);

            execute(connection, """
                    INSERT INTO quiz_question_receipt (quiz_session_id, user_id, presented_rounds)
                    VALUES (1, 1, 1), (99, 1, 1)
                    """);
            execute(connection, Files.readString(Path.of("docs/prune-question-presentation-receipts.sql")));
            assertEquals(List.of("1"), query(connection, "SELECT quiz_session_id FROM quiz_question_receipt"));
            assertEquals(before, snapshot(connection, tables, true));
        }
    }

    private static void verifyMapping(SessionFactory database) {
        database.inTransaction(session -> {
            var player = session.find(ContestantQuizSession.class, 2);
            var account = session.find(User.class, 1L);
            var question = session.find(Question.class, 2L);
            var quiz = session.find(QuizSession.class, 2);
            assertEquals(3200, player.getScore());
            assertEquals(List.of(2L, 1L), quiz.getQuestions().stream().map(Question::getId).toList());
            player.setUser(account);
            quiz.getCategoryFilters().add(session.find(Category.class, 1L));
            quiz.getCategoryFilters().add(session.find(Category.class, 2L));
            quiz.getDifficultyFilters().addAll(Set.of(Difficulty.EASY, Difficulty.HARD));
            session.persist(new UserQuestionHistory(account, question, SEEN_AT, 2));
        });
        var participants = new ContestantQuizSessionDAO(database);
        var stalePlayer = participants.getByToken("fixture-host");
        new QuestionHistoryDAO(database).recordPresentation(new Presentation(2, 1, 1, 2), SEEN_AT);
        // A gameplay write using an older snapshot cannot reset the independently written receipt.
        stalePlayer.setScore(3201);
        participants.update(stalePlayer);
        database.inSession(session -> {
            var history = session.find(UserQuestionHistory.class, new UserQuestionHistory.Id(1L, 2L));
            assertEquals(SEEN_AT, history.getLastSeenAt());
            assertEquals(3L, history.getViewCount());
            var player = session.find(ContestantQuizSession.class, 2);
            assertEquals(3201, player.getScore());
            assertEquals(1L, player.getUser().getId());
            assertEquals(1, session.createNativeQuery("""
                    SELECT presented_rounds FROM quiz_question_receipt WHERE quiz_session_id = 2 AND user_id = 1
                    """, Integer.class).getSingleResult());
            var quiz = session.find(QuizSession.class, 2);
            assertEquals(Set.of("Geography", "History"),
                    Set.copyOf(quiz.getCategoryFilters().stream().map(Category::getName).toList()));
            assertEquals(Set.of(Difficulty.EASY, Difficulty.HARD), quiz.getDifficultyFilters());
        });
    }

    private static void verifyConstraints(Connection connection) throws SQLException {
        assertIndexColumns(connection, "user_question_history_pkey", "question_id, user_id");
        assertIndexColumns(connection, "ix_user_question_history_user", "user_id");
        assertIndexColumns(connection, "quiz_question_receipt_pkey", "quiz_session_id, user_id");
        assertIndexColumns(connection, "ix_quiz_question_receipt_user", "user_id");
        assertLegacyMarkerRemoved(connection);
        assertSqlState(connection, "23505", "UPDATE contestantquizsession SET user_id = 1 WHERE id = 3");
        execute(connection, "UPDATE contestantquizsession SET user_id = 1 WHERE id = 1");
        assertSqlState(connection, "23503", "UPDATE contestantquizsession SET user_id = 99 WHERE id = 3");
        assertSqlState(connection, "23505", """
                INSERT INTO quiz_question_receipt (quiz_session_id, user_id, presented_rounds) VALUES (2, 1, 2)
                """);
        assertSqlState(connection, "23514", """
                INSERT INTO quiz_question_receipt (quiz_session_id, user_id, presented_rounds) VALUES (2, 2, 1048576)
                """);
        assertSqlState(connection, "23503", """
                INSERT INTO quiz_question_receipt (quiz_session_id, user_id, presented_rounds) VALUES (2, 99, 1)
                """);
        execute(connection, """
                INSERT INTO app_users (id, createdAt, email, displayName, role)
                VALUES (99, CURRENT_TIMESTAMP, 'receipt-cleanup@example.test', 'Receipt cleanup', 'USER');
                INSERT INTO quiz_question_receipt (quiz_session_id, user_id, presented_rounds) VALUES (2, 99, 1);
                DELETE FROM app_users WHERE id = 99
                """);
        assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM quiz_question_receipt WHERE user_id = 99"));
        assertSqlState(connection, "23505", """
                INSERT INTO user_question_history (user_id, question_id, last_seen_at, view_count)
                VALUES (1, 2, CURRENT_TIMESTAMP, 1)
                """);
        assertSqlState(connection, "23514", """
                INSERT INTO user_question_history (user_id, question_id, last_seen_at, view_count)
                VALUES (2, 1, CURRENT_TIMESTAMP, 0)
                """);
        assertSqlState(connection, "23503", """
                INSERT INTO user_question_history (user_id, question_id, last_seen_at, view_count)
                VALUES (2, 99, CURRENT_TIMESTAMP, 1)
                """);
        assertSqlState(connection, "23503", """
                INSERT INTO user_question_history (user_id, question_id, last_seen_at, view_count)
                VALUES (99, 1, CURRENT_TIMESTAMP, 1)
                """);
        assertSqlState(connection, "23505", """
                INSERT INTO quiz_session_category_filter (quiz_session_id, category_id) VALUES (2, 1)
                """);
        assertSqlState(connection, "23505", """
                INSERT INTO quiz_session_difficulty_filter (quiz_session_id, difficulty) VALUES (2, 'EASY')
                """);
        assertSqlState(connection, "23514", """
                INSERT INTO quiz_session_difficulty_filter (quiz_session_id, difficulty) VALUES (2, 'UNKNOWN')
                """);
        execute(connection, """
                INSERT INTO contestantquizsession (contestant_id, quizsession_id, participantToken, score, answeredCurrentQuestion)
                VALUES (3, 2, 'another-null-account', 0, false)
                """);
        execute(connection, """
                UPDATE contestantquizsession SET user_id = 2 WHERE id = 3;
                DELETE FROM contestantquizsession WHERE id = 3;
                INSERT INTO contestantquizsession (contestant_id, quizsession_id, participantToken, score,
                                                   answeredCurrentQuestion, user_id)
                VALUES (3, 2, 'returning-account', 0, false, 2)
                """);
    }

    private static void assertLegacyMarkerRemoved(Connection connection) throws SQLException {
        assertEquals(List.of("0"), query(connection, """
                SELECT count(*) FROM information_schema.columns WHERE table_schema = current_schema()
                AND table_name = 'contestantquizsession' AND column_name = 'last_presented_round'
                """));
    }

    private static void assertIndexColumns(Connection connection, String indexName, String columns) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT indexdef FROM pg_indexes WHERE schemaname = current_schema() AND indexname = ?
                """)) {
            statement.setString(1, indexName);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next(), indexName);
                assertTrue(rows.getString(1).endsWith("(" + columns + ")"), indexName);
            }
        }
    }

    private static String createIsolatedSchema(String schema) throws SQLException {
        String url = POSTGRES.getJdbcUrl();
        try (Connection connection = connect(url)) {
            execute(connection, "CREATE SCHEMA " + schema);
        }
        return url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
    }

    private static SessionFactory createMapping(String url, String schemaAction) {
        var configuration = new Configuration()
                .setProperty("hibernate.connection.url", url)
                .setProperty("hibernate.connection.username", POSTGRES.getUsername())
                .setProperty("hibernate.connection.password", POSTGRES.getPassword())
                .setProperty("hibernate.hbm2ddl.auto", schemaAction);
        HibernateConfig.getAnnotationConfiguration(configuration);
        return configuration.buildSessionFactory();
    }

    private static Connection connect(String url) throws SQLException {
        return DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Map<String, List<String>> snapshot(Connection connection, List<String> tables,
                                                       boolean includeAccountLink) throws SQLException {
        var snapshot = new HashMap<String, List<String>>();
        for (String table : tables) {
            String row = table.equals("contestantquizsession")
                    ? "to_jsonb(t) - 'last_presented_round' - 'teamnumber' - 'leftgame'" : "to_jsonb(t)";
            if (table.equals("contestantquizsession") && !includeAccountLink) row += " - 'user_id'";
            if (table.equals("category")) row += " - 'active' - 'icon_key'";
            if (table.equals("question")) row += " - 'active' - 'replaced' - 'image_id' - 'original_id'";
            if (table.equals("quizsession")) row += " - 'questionorder' - 'roomseriesid' - 'replayavailable' - 'answerstartmillis' - 'teamcount'";
            if (table.equals("app_users") || table.equals("contestant")) row += " - 'avatarid'";
            snapshot.put(table, query(connection, "SELECT (" + row + ")::text FROM " + table + " t ORDER BY 1"));
        }
        return snapshot;
    }

    private static void assertSqlState(Connection connection, String expected, String sql) {
        var error = assertThrows(SQLException.class, () -> execute(connection, sql));
        assertEquals(expected, error.getSQLState());
    }

    private static List<String> query(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            var values = new ArrayList<String>();
            while (rows.next()) values.add(rows.getString(1));
            return values;
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String readResource(String path) throws IOException {
        try (var resource = QuestionHistorySchemaTest.class.getResourceAsStream(path)) {
            assertNotNull(resource, path);
            return new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
