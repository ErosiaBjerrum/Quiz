package bybjerrum.config;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

final class DatabaseMigrations {
    private DatabaseMigrations() {}

    static void migrate(Properties properties) {
        configuration(properties).load().migrate();
    }

    static int checkBaseline(Properties properties) throws SQLException {
        try (var connection = DriverManager.getConnection(
                properties.getProperty("hibernate.connection.url"),
                properties.getProperty("hibernate.connection.username"),
                properties.getProperty("hibernate.connection.password"))) {
            connection.setReadOnly(true);
            return ExistingDatabaseBaseline.detectVersion(connection);
        }
    }

    static void baseline(Properties properties, int version) throws SQLException {
        int detected = checkBaseline(properties);
        if (version != detected) {
            throw new IllegalStateException("Requested baseline V" + version + ", but the existing schema matches V" + detected + ".");
        }
        configuration(properties)
                .baselineVersion(Integer.toString(version))
                .baselineDescription("Verified existing BornQuiz schema")
                .load().baseline();
    }

    private static FluentConfiguration configuration(Properties properties) {
        return Flyway.configure()
                .dataSource(properties.getProperty("hibernate.connection.url"),
                        properties.getProperty("hibernate.connection.username"),
                        properties.getProperty("hibernate.connection.password"))
                .locations("classpath:db/migration")
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .validateOnMigrate(true)
                .validateMigrationNaming(true);
    }
}
