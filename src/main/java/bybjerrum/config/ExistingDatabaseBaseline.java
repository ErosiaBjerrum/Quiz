package bybjerrum.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Read-only preflight for the known legacy schemas at V5, V6 and V7.
 * Column signatures end in ! when NOT NULL is required.
 */
final class ExistingDatabaseBaseline {
    private static final Map<String, String> V5_COLUMNS = Map.ofEntries(
            Map.entry("answer", "id:bigint! iscorrect:boolean question_id:bigint text:varchar(255)"),
            Map.entry("app_users", "id:bigint! createdat:timestamptz! email:varchar(254)! displayname:varchar(255)! "
                    + "googlesubject:varchar(255) passwordhash:varchar(255) role:varchar(255)!"),
            Map.entry("category", "id:bigint! name:varchar(255)"),
            Map.entry("contestant", "id:integer! username:varchar(255)"),
            Map.entry("contestantquizsession", "id:integer! answeredcurrentquestion:boolean! contestant_id:integer "
                    + "quizsession_id:integer score:integer! answerelapsedmillis:bigint selectedanswerid:bigint "
                    + "participanttoken:varchar(255) user_id:bigint"),
            Map.entry("question", "id:bigint! category_id:bigint difficulty:varchar(255) text:varchar(255) "
                    + "active:boolean! replaced:boolean! original_id:bigint image_id:uuid"),
            Map.entry("quizsession", "id:integer! currentquestionindex:integer! finished:boolean! hostcontestantid:integer "
                    + "numberofquestions:integer! roomcode:varchar(4) category_id:bigint difficulty:varchar(255) "
                    + "phase:varchar(255) scoringmode:varchar(255)"),
            Map.entry("quizsession_question", "quizsession_id:integer! questions_order:integer! questions_id:bigint!"),
            Map.entry("refresh_sessions", "id:uuid! createdat:timestamptz! expiresat:timestamptz! user_id:bigint! tokenhash:varchar(64)!"),
            Map.entry("user_question_history", "user_id:bigint! question_id:bigint! last_seen_at:timestamptz! view_count:bigint!"),
            Map.entry("quiz_session_category_filter", "quiz_session_id:integer! category_id:bigint!"),
            Map.entry("quiz_session_difficulty_filter", "quiz_session_id:integer! difficulty:varchar(255)!"),
            Map.entry("quiz_question_receipt", "user_id:bigint! quiz_session_id:integer! presented_rounds:integer!"),
            Map.entry("question_image", "id:uuid! mediatype:varchar(10)! content:bytea!"));

    // Compare key definitions rather than Hibernate-generated constraint names.
    private static final Map<String, List<String>> REQUIRED_KEYS = Map.ofEntries(
            Map.entry("answer", List.of("PRIMARY KEY (id)", "FOREIGN KEY (question_id) REFERENCES question(id)")),
            Map.entry("app_users", List.of("PRIMARY KEY (id)", "UNIQUE (email)", "UNIQUE (googlesubject)")),
            Map.entry("category", List.of("PRIMARY KEY (id)")),
            Map.entry("contestant", List.of("PRIMARY KEY (id)")),
            Map.entry("contestantquizsession", List.of("PRIMARY KEY (id)", "UNIQUE (participanttoken)", "UNIQUE (quizsession_id, user_id)",
                    "FOREIGN KEY (contestant_id) REFERENCES contestant(id)", "FOREIGN KEY (quizsession_id) REFERENCES quizsession(id)",
                    "FOREIGN KEY (user_id) REFERENCES app_users(id)")),
            Map.entry("question", List.of("PRIMARY KEY (id)", "FOREIGN KEY (category_id) REFERENCES category(id)",
                    "FOREIGN KEY (original_id) REFERENCES question(id)", "FOREIGN KEY (image_id) REFERENCES question_image(id)")),
            Map.entry("quizsession", List.of("PRIMARY KEY (id)", "UNIQUE (roomcode)", "FOREIGN KEY (category_id) REFERENCES category(id)")),
            Map.entry("quizsession_question", List.of("PRIMARY KEY (quizsession_id, questions_order)",
                    "FOREIGN KEY (quizsession_id) REFERENCES quizsession(id)", "FOREIGN KEY (questions_id) REFERENCES question(id)")),
            Map.entry("refresh_sessions", List.of("PRIMARY KEY (id)", "FOREIGN KEY (user_id) REFERENCES app_users(id)")),
            Map.entry("user_question_history", List.of("PRIMARY KEY (question_id, user_id)",
                    "FOREIGN KEY (user_id) REFERENCES app_users(id)", "FOREIGN KEY (question_id) REFERENCES question(id)")),
            Map.entry("quiz_session_category_filter", List.of("PRIMARY KEY (quiz_session_id, category_id)",
                    "FOREIGN KEY (quiz_session_id) REFERENCES quizsession(id)", "FOREIGN KEY (category_id) REFERENCES category(id)")),
            Map.entry("quiz_session_difficulty_filter", List.of("PRIMARY KEY (quiz_session_id, difficulty)",
                    "FOREIGN KEY (quiz_session_id) REFERENCES quizsession(id)")),
            Map.entry("quiz_question_receipt", List.of("PRIMARY KEY (quiz_session_id, user_id)",
                    "FOREIGN KEY (user_id) REFERENCES app_users(id) ON DELETE CASCADE")),
            Map.entry("question_image", List.of("PRIMARY KEY (id)")));

    private ExistingDatabaseBaseline() {}

    static int detectVersion(Connection connection) throws SQLException {
        Map<String, Set<String>> columns = readColumns(connection);
        if (columns.containsKey("flyway_schema_history")) {
            throw new IllegalStateException("Flyway history already exists. Start the backend normally.");
        }
        if (columns.isEmpty()) {
            throw new IllegalStateException("The schema is empty. Start the backend normally to run all migrations.");
        }

        Set<String> quizColumns = columns.getOrDefault("quizsession", Set.of());
        boolean hasOrder = quizColumns.contains("questionorder:varchar(255)");
        boolean hasSeries = quizColumns.contains("roomseriesid:integer");
        boolean hasReplay = quizColumns.contains("replayavailable:boolean");
        if (hasSeries != hasReplay || (hasSeries && !hasOrder)) {
            throw new IllegalStateException("The replay migration is incomplete or out of order. Inspect the existing schema before baselining.");
        }
        int version = hasSeries ? 7 : hasOrder ? 6 : 5;
        var expected = new HashMap<>(V5_COLUMNS);
        if (hasOrder) expected.compute("quizsession", (table, value) -> value + " questionorder:varchar(255)");
        if (hasSeries) expected.compute("quizsession", (table, value) -> value + " roomseriesid:integer replayavailable:boolean");
        for (var table : expected.entrySet()) {
            Set<String> required = Set.of(table.getValue().split(" "));
            Set<String> actual = columns.getOrDefault(table.getKey(), Set.of());
            if (!required.equals(actual)) {
                var missing = new HashSet<>(required);
                missing.removeAll(actual);
                var unexpected = new HashSet<>(actual);
                unexpected.removeAll(required);
                throw new IllegalStateException("Cannot baseline " + table.getKey() + ": missing or different " + missing
                        + ", unexpected " + unexpected + ".");
            }
        }
        verifyConstraints(connection, hasOrder);
        verifyDefaults(connection);
        return version;
    }

    private static Map<String, Set<String>> readColumns(Connection connection) throws SQLException {
        var columns = new HashMap<String, Set<String>>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT table_name, column_name, data_type, character_maximum_length, is_nullable
                     FROM information_schema.columns WHERE table_schema = current_schema()
                     """)) {
            while (rows.next()) {
                String type = rows.getString("data_type")
                        .replace("character varying", "varchar").replace("timestamp with time zone", "timestamptz");
                Object length = rows.getObject("character_maximum_length");
                String signature = rows.getString("column_name") + ":" + type
                        + (length == null ? "" : "(" + length + ")")
                        + ("NO".equals(rows.getString("is_nullable")) ? "!" : "");
                columns.computeIfAbsent(rows.getString("table_name"), ignored -> new HashSet<>()).add(signature);
            }
        }
        return columns;
    }

    private static void verifyConstraints(Connection connection, boolean hasOrder) throws SQLException {
        Map<String, Set<String>> constraints = new HashMap<>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT t.relname, pg_get_constraintdef(c.oid)
                     FROM pg_constraint c
                     JOIN pg_class t ON t.oid = c.conrelid
                     JOIN pg_namespace n ON n.oid = t.relnamespace
                     WHERE n.nspname = current_schema() AND c.convalidated
                     """)) {
            while (rows.next()) constraints.computeIfAbsent(rows.getString(1), ignored -> new HashSet<>())
                    .add(normalize(rows.getString(2)));
        }
        for (var table : REQUIRED_KEYS.entrySet()) {
            for (String required : table.getValue()) {
                if (!constraints.getOrDefault(table.getKey(), Set.of()).contains(normalize(required))) {
                    throw new IllegalStateException("Cannot baseline " + table.getKey() + ": missing " + required);
                }
            }
        }
        List<String> difficulties = List.of("'very_easy'", "'easy'", "'medium'", "'hard'", "'very_hard'");
        requireCheck(constraints, "question", "difficulty", difficulties);
        requireCheck(constraints, "quizsession", "difficulty", difficulties);
        requireCheck(constraints, "quiz_session_difficulty_filter", "difficulty", difficulties);
        // Some Hibernate-updated databases are missing the role check; V8 installs it.
        verifyUserRoles(connection, constraints);
        requireCheck(constraints, "quizsession", "phase", List.of("'lobby'", "'question'", "'result'", "'finished'"));
        requireCheck(constraints, "quizsession", "scoringmode", List.of("'classic'", "'speed_bonus'"));
        requireCheck(constraints, "user_question_history", "view_count", List.of("view_count>0"));
        requireCheck(constraints, "quiz_question_receipt", "presented_rounds", List.of("presented_rounds>=1", "presented_rounds<=1048575"));
        if (hasOrder) requireCheck(constraints, "quizsession", "questionorder", List.of("'ascending'", "'random'"));
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT indexname, indexdef FROM pg_indexes WHERE schemaname = current_schema()
                     AND indexname IN ('ix_user_question_history_user', 'ix_quiz_question_receipt_user')
                     """)) {
            Set<String> indexes = new HashSet<>();
            while (rows.next()) {
                if (normalize(rows.getString(2)).endsWith("(user_id)")) indexes.add(rows.getString(1));
            }
            if (indexes.size() != 2) throw new IllegalStateException("Cannot baseline: missing question history or receipt index.");
        }
    }

    private static void requireCheck(Map<String, Set<String>> constraints, String table, String column, List<String> parts) {
        boolean exists = constraints.getOrDefault(table, Set.of()).stream()
                .anyMatch(check -> check.startsWith("check(") && check.contains(column) && parts.stream().allMatch(check::contains));
        if (!exists) throw new IllegalStateException("Cannot baseline " + table + ": missing check for " + column + ".");
    }

    private static void verifyUserRoles(Connection connection, Map<String, Set<String>> constraints) throws SQLException {
        boolean hasRoleCheck = constraints.getOrDefault("app_users", Set.of()).stream()
                .anyMatch(check -> check.startsWith("check(") && check.contains("role"));
        if (hasRoleCheck) requireCheck(constraints, "app_users", "role", List.of("'user'", "'admin'"));
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT EXISTS (SELECT 1 FROM app_users WHERE role NOT IN ('USER', 'ADMIN'))")) {
            rows.next();
            if (rows.getBoolean(1)) throw new IllegalStateException("Cannot baseline app_users: unexpected role values.");
        }
    }

    private static void verifyDefaults(Connection connection) throws SQLException {
        Set<String> generatedIds = Set.of("answer", "app_users", "category", "contestant",
                "contestantquizsession", "question", "quizsession");
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT table_name, column_name, column_default, is_identity
                     FROM information_schema.columns WHERE table_schema = current_schema()
                     """)) {
            while (rows.next()) {
                String table = rows.getString("table_name");
                String column = rows.getString("column_name");
                String defaultValue = rows.getString("column_default");
                if (generatedIds.contains(table) && column.equals("id") && !"YES".equals(rows.getString("is_identity"))
                        && (defaultValue == null || !defaultValue.startsWith("nextval("))) {
                    throw new IllegalStateException("Cannot baseline " + table + ": missing automatic ID generation.");
                }
                if (table.equals("question") && ((column.equals("active") && !"true".equals(defaultValue))
                        || (column.equals("replaced") && !"false".equals(defaultValue)))) {
                    throw new IllegalStateException("Cannot baseline question: unexpected default for " + column + ".");
                }
            }
        }
    }

    private static String normalize(String definition) {
        return definition.toLowerCase(Locale.ROOT).replaceAll("\\s+", "").replace("\"", "");
    }
}
