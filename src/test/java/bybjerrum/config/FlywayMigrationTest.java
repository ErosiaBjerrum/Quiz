package bybjerrum.config;

import bybjerrum.dao.ContestantQuizSessionDAO;
import bybjerrum.dao.QuizSessionDAO;
import bybjerrum.entity.Contestant;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizPhase;
import bybjerrum.entity.QuizSession;
import bybjerrum.entity.User;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class FlywayMigrationTest {
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:15.3-alpine3.18");
    private static final List<String> DATA_TABLES = List.of("app_users", "refresh_sessions", "category",
            "question", "answer", "contestant", "quizsession", "quizsession_question", "contestantquizsession",
            "user_question_history", "quiz_question_receipt", "quiz_session_category_filter",
            "quiz_session_difficulty_filter", "question_image");

    @BeforeAll
    static void startPostgres() {
        POSTGRES.start();
    }

    @AfterAll
    static void stopPostgres() {
        POSTGRES.stop();
    }

    @Test
    void emptyDatabaseRunsAllMigrationsBeforeHibernateValidation() throws Exception {
        var properties = isolatedSchema("flyway_empty");
        try (var database = HibernateConfig.createMigratedSessionFactory(properties);
             var connection = connect(properties)) {
            assertEquals("validate", database.getProperties().get("hibernate.hbm2ddl.auto"));
            assertEquals(List.of("1:SQL", "2:SQL", "3:SQL", "4:SQL", "5:SQL", "6:SQL", "7:SQL", "8:SQL", "9:SQL", "10:SQL", "11:SQL", "12:SQL"), migrationHistory(connection));
            assertEquals(List.of("1"), query(connection, "SELECT count(*) FROM pg_constraint WHERE conrelid = 'app_users'::regclass AND contype = 'c' AND pg_get_constraintdef(oid) LIKE '%role%'"));
            execute(connection, readResource("/schema/6c-data.sql"));
            database.inSession(session -> {
                assertEquals("First fixture question", session.find(Question.class, 1L).getText());
                assertEquals("Email player", session.find(User.class, 1L).getDisplayName());
                assertEquals(5, session.find(QuizSession.class, 2).getNumberOfQuestions());
            });
        }
        DatabaseMigrations.migrate(properties);
        try (var connection = connect(properties)) {
            assertEquals(12, migrationHistory(connection).size());
        }
    }

    @Test
    void productionSchemaRequiresVerifiedV5BaselineAndRunsOnlyPendingMigrations() throws Exception {
        var properties = isolatedSchema("flyway_production");
        try (var connection = connect(properties)) {
            createProductionFixture(connection);
            var before = snapshot(connection, true);

            assertEquals(5, DatabaseMigrations.checkBaseline(properties));
            assertThrows(FlywayException.class, () -> DatabaseMigrations.migrate(properties));
            assertThrows(IllegalStateException.class, () -> DatabaseMigrations.baseline(properties, 7));
            assertFalse(hasHistory(connection));
            assertEquals(before, snapshot(connection, true));

            DatabaseMigrations.baseline(properties, 5);
            assertEquals(List.of("5:BASELINE"), migrationHistory(connection));
            assertEquals(before, snapshot(connection, true));
            try (var database = HibernateConfig.createMigratedSessionFactory(properties)) {
                assertEquals("validate", database.getProperties().get("hibernate.hbm2ddl.auto"));
                assertEquals(List.of("5:BASELINE", "6:SQL", "7:SQL", "8:SQL", "9:SQL", "10:SQL", "11:SQL", "12:SQL"), migrationHistory(connection));
                assertEquals(before, snapshot(connection, true));
                assertEquals(List.of("0"), query(connection, """
                        SELECT count(*) FROM quizsession
                        WHERE questionorder IS NOT NULL OR roomseriesid IS NOT NULL
                              OR replayavailable IS NOT NULL OR answerstartmillis IS NOT NULL
                        """));
                database.inSession(session -> {
                    assertEquals("First fixture question", session.find(Question.class, 1L).getText());
                    assertEquals("Google player", session.find(User.class, 2L).getDisplayName());
                });
            }
            DatabaseMigrations.migrate(properties);
            assertEquals(List.of("5:BASELINE", "6:SQL", "7:SQL", "8:SQL", "9:SQL", "10:SQL", "11:SQL", "12:SQL"), migrationHistory(connection));
            assertEquals(before, snapshot(connection, true));
            assertEquals(List.of("3"), query(connection, "INSERT INTO category(name) VALUES ('New category') RETURNING id"));
        }
    }

    @Test
    void localDatabaseWithQuestionOrderBaselinesV6AndRunsPendingMigrations() throws Exception {
        var properties = isolatedSchema("flyway_local_v6");
        try (var connection = connect(properties)) {
            createProductionFixture(connection);
            execute(connection, historical("add-question-order.sql"));
            execute(connection, "UPDATE quizsession SET questionorder = 'RANDOM' WHERE id = 2");
            var before = snapshot(connection, true);
            assertEquals(6, DatabaseMigrations.checkBaseline(properties));
            DatabaseMigrations.baseline(properties, 6);
            try (var database = HibernateConfig.createMigratedSessionFactory(properties)) {
                assertEquals(List.of("6:BASELINE", "7:SQL", "8:SQL", "9:SQL", "10:SQL", "11:SQL", "12:SQL"), migrationHistory(connection));
                assertEquals(before, snapshot(connection, true));
                assertEquals(List.of("RANDOM"), query(connection, "SELECT questionorder FROM quizsession WHERE id = 2"));
            }
        }
    }

    @Test
    void localHibernateGeneratedSchemaBaselinesV7WithoutRepeatingMigrations() throws Exception {
        var properties = isolatedSchema("flyway_local_v7");
        var legacyMapping = new Configuration().addProperties(properties)
                .setProperty("hibernate.hbm2ddl.auto", "create");
        HibernateConfig.getAnnotationConfiguration(legacyMapping);
        try (var database = legacyMapping.buildSessionFactory();
             var connection = connect(properties)) {
            // Recreate the Hibernate schema used by installations at V7.
            execute(connection, """
                    DROP TABLE quiz_team;
                    ALTER TABLE contestantquizsession DROP COLUMN teamnumber, DROP COLUMN leftgame;
                    ALTER TABLE app_users DROP COLUMN avatarid;
                    ALTER TABLE contestant DROP COLUMN avatarid;
                    ALTER TABLE quizsession DROP COLUMN teamcount, DROP COLUMN answerstartmillis,
                        ADD COLUMN scoringmode varchar(255) CHECK (scoringmode IN ('CLASSIC', 'SPEED_BONUS'));
                    ALTER TABLE category DROP COLUMN active, DROP COLUMN icon_key;
                    DROP TABLE category_icon;
                    """);
            execute(connection, readResource("/schema/6c-data.sql"));
            execute(connection, "UPDATE quizsession SET questionorder = 'ASCENDING', roomseriesid = 1, replayavailable = true WHERE id = 2");
        }
        try (var connection = connect(properties)) {
            var before = snapshot(connection, false);
            assertEquals(7, DatabaseMigrations.checkBaseline(properties));
            assertThrows(IllegalStateException.class, () -> DatabaseMigrations.baseline(properties, 5));
            assertFalse(hasHistory(connection));
            DatabaseMigrations.baseline(properties, 7);
            try (var database = HibernateConfig.createMigratedSessionFactory(properties)) {
                assertEquals(List.of("7:BASELINE", "8:SQL", "9:SQL", "10:SQL", "11:SQL", "12:SQL"), migrationHistory(connection));
                assertEquals(before, snapshot(connection, false));
            }
            assertThrows(IllegalStateException.class, () -> DatabaseMigrations.baseline(properties, 7));
        }
    }

    @Test
    void upgradesV8WithExistingUsersAndContestantsWithoutAssigningAvatars() throws Exception {
        var properties = isolatedSchema("flyway_avatar_v8");
        Flyway.configure().dataSource(properties.getProperty("hibernate.connection.url"),
                        properties.getProperty("hibernate.connection.username"), properties.getProperty("hibernate.connection.password"))
                .locations("classpath:db/migration").target("8").load().migrate();
        try (var connection = connect(properties)) {
            execute(connection, readResource("/schema/6c-data.sql"));
            var before = snapshot(connection, false);
            try (var database = HibernateConfig.createMigratedSessionFactory(properties)) {
                assertEquals(12, migrationHistory(connection).size());
                assertEquals(before, snapshot(connection, false));
                assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM app_users WHERE avatarid IS NOT NULL"));
                assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM contestant WHERE avatarid IS NOT NULL"));
                execute(connection, "UPDATE app_users SET avatarid = 'avatar-01'; UPDATE contestant SET avatarid = 'avatar-01'");
                assertThrows(SQLException.class, () -> execute(connection, "UPDATE app_users SET avatarid = 'avatar-37'"));
                assertThrows(SQLException.class, () -> execute(connection, "UPDATE contestant SET avatarid = 'avatar-00'"));
                database.inSession(session -> assertEquals("avatar-01", session.find(User.class, 1L).getAvatarId()));
            }
        }
    }

    @Test
    void upgradesV9AndPreservesExistingCategoryIconsAndQuestions() throws Exception {
        var properties = isolatedSchema("flyway_category_v9");
        Flyway.configure().dataSource(properties.getProperty("hibernate.connection.url"),
                        properties.getProperty("hibernate.connection.username"), properties.getProperty("hibernate.connection.password"))
                .locations("classpath:db/migration").target("9").load().migrate();
        try (var connection = connect(properties)) {
            execute(connection, readResource("/schema/6c-data.sql"));
            execute(connection, "UPDATE category SET name = 'Geografi' WHERE id = 1");
            execute(connection, "INSERT INTO category(name) VALUES ('90''erne'), ('Film og tv'), ('Ny kategori')");
            var before = snapshot(connection, false);
            try (var database = HibernateConfig.createMigratedSessionFactory(properties)) {
                assertEquals(12, migrationHistory(connection).size());
                assertEquals(before, snapshot(connection, false));
                assertEquals(List.of("geography", "default", "90s", "film-tv", "default"),
                        query(connection, "SELECT icon_key FROM category ORDER BY id"));
                assertEquals(List.of("5"), query(connection, "SELECT count(*) FROM category WHERE active"));
                assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM category_icon"));
            }
        }
    }

    @Test
    void upgradesV11WithoutAssigningTeamsOrChangingExistingScores() throws Exception {
        var properties = isolatedSchema("flyway_teams_v11");
        Flyway.configure().dataSource(properties.getProperty("hibernate.connection.url"),
                        properties.getProperty("hibernate.connection.username"), properties.getProperty("hibernate.connection.password"))
                .locations("classpath:db/migration").target("11").load().migrate();
        try (var connection = connect(properties)) {
            execute(connection, readResource("/schema/6c-data.sql"));
            var before = snapshot(connection, false);
            DatabaseMigrations.migrate(properties);
            assertEquals(before, snapshot(connection, false));
            assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM quiz_team"));
            assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM quizsession WHERE teamcount IS NOT NULL"));
            assertEquals(List.of("0"), query(connection, "SELECT count(*) FROM contestantquizsession WHERE teamnumber IS NOT NULL OR leftgame"));
            assertThrows(SQLException.class, () -> execute(connection, "UPDATE quizsession SET teamcount = 9 WHERE id = 2"));
            assertThrows(SQLException.class, () -> execute(connection, "UPDATE contestantquizsession SET teamnumber = 1 WHERE id = 2"));
        }
    }

    @Test
    void migratedSchemaKeepsTeamNumbersAndNamesAcrossStartAndReplay() throws Exception {
        var properties = isolatedSchema("flyway_team_replay");
        try (var database = HibernateConfig.createMigratedSessionFactory(properties);
             var connection = connect(properties)) {
            execute(connection, readResource("/schema/6c-data.sql"));
            var rooms = new QuizSessionDAO(database);
            var participants = new ContestantQuizSessionDAO(database);
            var room = new QuizSession(1, null, null);
            room.setTeamCount(2);
            room.getTeamNames().addAll(List.of("Hold 1", "Hold 2"));
            var host = rooms.createMultiplayerRoom(room, new Contestant("Alice"), null);
            var guest = participants.admitToRoom(room.getId(), "guest-token", null, null, (session, players) -> "Bob");
            var tokens = Set.of(host.getParticipantToken(), guest.getParticipantToken());
            rooms.startMultiplayerRoom(room.getId(), tokens, (em, session, players) -> {
                session.getTeamNames().clear();
                session.getTeamNames().addAll(List.of("Rød", "Blå"));
                players.forEach(player -> player.setTeamNumber(player.getId() == host.getId() ? 2 : 1));
                return List.of(em.find(Question.class, 1L));
            });
            assertEquals(2, participants.getByToken(host.getParticipantToken()).getTeamNumber());
            assertEquals(List.of("1:Rød", "2:Blå"), query(connection, "SELECT team_number || ':' || name FROM quiz_team ORDER BY team_number"));
            rooms.withLockedRoomParticipants(room.getId(), (session, players) -> {
                session.setPhase(QuizPhase.FINISHED);
                session.setFinished(true);
                session.setReplayAvailable(true);
                players.forEach(player -> player.setLeftGame(player.getId() == guest.getId()));
                return null;
            });
            var replay = rooms.replayRoom(room.getId(), host.getParticipantToken(), tokens);
            var next = rooms.getById(replay.sessionId());
            assertEquals(2, next.getTeamCount());
            assertEquals(List.of("Rød", "Blå"), next.getTeamNames());
            assertEquals(Set.of(host.getParticipantToken()), replay.players().keySet());
            assertNull(participants.getAllBySessionId(next.getId()).getFirst().getTeamNumber());
            var departed = participants.getByToken(guest.getParticipantToken());
            assertTrue(departed.isLeftGame());
            assertEquals(1, departed.getTeamNumber());
        }
    }

    @Test
    void localSchemaWithMissingRoleCheckIsReconciledWithoutChangingUsers() throws Exception {
        var properties = isolatedSchema("flyway_local_missing_role_check");
        try (var connection = connect(properties)) {
            createProductionFixture(connection);
            execute(connection, historical("add-question-order.sql"));
            execute(connection, historical("add-multiplayer-replay.sql"));
            execute(connection, "ALTER TABLE app_users DROP CONSTRAINT app_users_role_check, ALTER COLUMN role SET DEFAULT 'USER'");
            execute(connection, "UPDATE app_users SET role = 'INVALID' WHERE id = 1");
            assertThrows(IllegalStateException.class, () -> DatabaseMigrations.baseline(properties, 7));
            assertFalse(hasHistory(connection));
            execute(connection, "UPDATE app_users SET role = 'USER' WHERE id = 1");
            var before = snapshot(connection, false);
            assertEquals(7, DatabaseMigrations.checkBaseline(properties));
            DatabaseMigrations.baseline(properties, 7);
            try (var database = HibernateConfig.createMigratedSessionFactory(properties)) {
                assertEquals(List.of("7:BASELINE", "8:SQL", "9:SQL", "10:SQL", "11:SQL", "12:SQL"), migrationHistory(connection));
                assertEquals(before, snapshot(connection, false));
                assertThrows(SQLException.class, () -> execute(connection, "UPDATE app_users SET role = 'INVALID' WHERE id = 1"));
            }
        }
    }

    @Test
    void refusesIncompleteOrUnverifiedLegacySchemas() throws Exception {
        var empty = isolatedSchema("flyway_no_baseline");
        assertThrows(IllegalStateException.class, () -> DatabaseMigrations.baseline(empty, 5));
        var partial = isolatedSchema("flyway_partial");
        try (var connection = connect(partial)) {
            createProductionFixture(connection);
            execute(connection, "ALTER TABLE quizsession ADD COLUMN roomseriesid integer");
            assertThrows(IllegalStateException.class, () -> DatabaseMigrations.baseline(partial, 7));
            assertFalse(hasHistory(connection));
            execute(connection, "ALTER TABLE quizsession DROP COLUMN roomseriesid");
            execute(connection, "ALTER TABLE question DROP CONSTRAINT fk_question_image");
            assertThrows(IllegalStateException.class, () -> DatabaseMigrations.baseline(partial, 5));
            assertFalse(hasHistory(connection));
        }
    }

    @Test
    void doesNotSilentlyRecordAMigrationManuallyAppliedAfterBaseline() throws Exception {
        var properties = isolatedSchema("flyway_manual_drift");
        try (var connection = connect(properties)) {
            createProductionFixture(connection);
            DatabaseMigrations.baseline(properties, 5);
            execute(connection, historical("add-question-order.sql"));
            var before = snapshot(connection, false);
            assertThrows(FlywayException.class, () -> DatabaseMigrations.migrate(properties));
            assertEquals(List.of("5:BASELINE"), migrationHistory(connection));
            assertEquals(before, snapshot(connection, false));
        }
    }

    private static void createProductionFixture(Connection connection) throws Exception {
        execute(connection, readResource("/schema/6c.sql"));
        execute(connection, readResource("/schema/6c-data.sql"));
        execute(connection, historical("expand-difficulty-constraints.sql"));
        execute(connection, historical("add-question-history.sql"));
        execute(connection, """
                UPDATE contestantquizsession SET user_id = 1, last_presented_round = 2 WHERE id = 2;
                INSERT INTO user_question_history VALUES (1, 2, TIMESTAMPTZ '2026-01-03T10:00:00Z', 7);
                INSERT INTO quiz_session_category_filter VALUES (2, 1);
                INSERT INTO quiz_session_difficulty_filter VALUES (2, 'HARD');
                """);
        execute(connection, historical("add-question-presentation-receipts.sql"));
        execute(connection, historical("add-question-administration.sql"));
        execute(connection, """
                INSERT INTO question_image (id, mediatype, content)
                VALUES ('00000000-0000-0000-0000-000000000002', 'image/png', decode('89504e47', 'hex'));
                UPDATE question SET image_id = '00000000-0000-0000-0000-000000000002' WHERE id = 1;
                UPDATE question SET active = false WHERE id = 2;
                """);
    }

    private static Properties isolatedSchema(String schema) throws SQLException {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
            execute(connection, "CREATE SCHEMA " + schema);
        }
        String url = POSTGRES.getJdbcUrl();
        var properties = new Properties();
        properties.setProperty("hibernate.connection.url", url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        properties.setProperty("hibernate.connection.username", POSTGRES.getUsername());
        properties.setProperty("hibernate.connection.password", POSTGRES.getPassword());
        return properties;
    }

    private static Connection connect(Properties properties) throws SQLException {
        return DriverManager.getConnection(properties.getProperty("hibernate.connection.url"),
                properties.getProperty("hibernate.connection.username"), properties.getProperty("hibernate.connection.password"));
    }

    private static List<String> migrationHistory(Connection connection) throws SQLException {
        return query(connection, """
                SELECT version || ':' || type FROM flyway_schema_history
                WHERE version IS NOT NULL AND success ORDER BY installed_rank
                """);
    }

    private static boolean hasHistory(Connection connection) throws SQLException {
        return query(connection, "SELECT count(*) FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = 'flyway_schema_history'")
                .equals(List.of("1"));
    }

    private static Map<String, List<String>> snapshot(Connection connection, boolean ignoreNewColumns) throws SQLException {
        var result = new HashMap<String, List<String>>();
        for (String table : DATA_TABLES) {
            String row = "to_jsonb(t)";
            if (table.equals("app_users") || table.equals("contestant")) row += " - 'avatarid'";
            if (table.equals("category")) row += " - 'active' - 'icon_key'";
            if (table.equals("quizsession")) row += " - 'answerstartmillis' - 'teamcount'";
            if (table.equals("contestantquizsession")) row += " - 'teamnumber' - 'leftgame'";
            if (ignoreNewColumns && table.equals("quizsession")) row += " - 'questionorder' - 'roomseriesid' - 'replayavailable'";
            result.put(table, query(connection, "SELECT (" + row + ")::text FROM " + table + " t ORDER BY 1"));
        }
        return result;
    }

    private static List<String> query(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            var result = new ArrayList<String>();
            while (rows.next()) result.add(rows.getString(1));
            return result;
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String historical(String file) throws IOException {
        return Files.readString(Path.of("docs", file));
    }

    private static String readResource(String path) throws IOException {
        try (var stream = FlywayMigrationTest.class.getResourceAsStream(path)) {
            return new String(java.util.Objects.requireNonNull(stream).readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
