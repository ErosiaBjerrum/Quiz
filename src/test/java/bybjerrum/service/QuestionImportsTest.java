package bybjerrum.service;

import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.entity.Category;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class QuestionImportsTest {
    private static final String ROW = """
            {"category":"Geografi","difficulty":"EASY","question":"Hvilket land?","correctAnswer":"Danmark",
             "incorrectAnswers":["Sverige","Norge","Finland"],"image":{"mimeType":"image/webp",
             "data":"UklGRkAAAABXRUJQVlA4TDQAAAAvlcAYAA9wiPffIN8lev5DC2wjSYozREb+GeG1i/dITkT/R6KqZVRVVX8HAADmsW31/DkE"}}
            """;

    @Test
    void partialSelectionReleasesOnlyCommittedFilesAndChecksTheRemainingContent(@TempDir Path directory)
            throws IOException {
        var db = HibernateConfig.getEntityManagerFactoryForTest();
        var imports = new QuestionImports(new QuestionAdminService(db), Clock.systemUTC(), directory);
        var key = new QuestionImports.Key(1L, UUID.randomUUID());
        try {
            new CategoryDAO(db).create(new Category("Geografi"));
            imports.start();
            var file = "[" + ROW + "," + ROW.replace("Hvilket land?", "Hvilket flag?") + "]";
            var preview = imports.preview(key, false, input(file), -1);
            assertEquals(2, count(directory));
            var first = preview.getFirst().draft();
            var second = preview.getLast().draft();
            assertEquals(1, imports.commit(key, true, input("[" + first + "]"), -1));
            assertEquals(1, count(directory));
            assertThrows(IllegalArgumentException.class, () -> imports.image(key,
                    UUID.fromString(first.path("image").path("ref").asText())));
            var ref = UUID.fromString(second.path("image").path("ref").asText());
            assertEquals("image/webp", imports.image(key, ref).getMediaType());
            try (var files = Files.list(directory)) {
                Files.writeString(files.findFirst().orElseThrow(), "broken");
            }
            assertThrows(IllegalArgumentException.class, () -> imports.commit(key, true, input("[" + second + "]"), -1));
            imports.discard(key);
            assertEquals(0, count(directory));
        } finally {
            imports.stop();
            HibernateConfig.shutdownTestEmf();
        }
    }

    @Test
    void restartInterruptionReplacementExpirationAndShutdownCleanTemporaryFiles(@TempDir Path directory)
            throws IOException {
        var db = HibernateConfig.getEntityManagerFactoryForTest();
        var clock = new TestClock();
        var service = new QuestionImports(new QuestionAdminService(db), clock, directory);
        var key = new QuestionImports.Key(1L, UUID.randomUUID());
        try {
            new CategoryDAO(db).create(new Category("Geografi"));
            Files.createFile(directory.resolve("image-orphan.tmp"));
            Files.createFile(directory.resolve("unrelated.txt"));
            service.start();
            assertEquals(1, count(directory));
            assertThrows(IllegalArgumentException.class, () -> service.preview(key, false, input("[" + ROW + ","), -1));
            assertEquals(1, count(directory));
            var preview = service.preview(key, false, input("[" + ROW + "]"), -1);
            var ref = UUID.fromString(preview.getFirst().draft().path("image").path("ref").asText());
            assertEquals(2, count(directory));
            assertThrows(IllegalArgumentException.class, () -> service.preview(key, true, input("[" + ROW + ","), -1));
            assertEquals(2, count(directory));
            assertEquals("image/webp", service.image(key, ref).getMediaType());

            var replacement = service.preview(key, true, input("[" + ROW + "]"), -1);
            assertEquals(2, count(directory));
            assertThrows(IllegalArgumentException.class, () -> service.image(key, ref));
            clock.now = clock.now.plusSeconds(1801);
            service.expire();
            assertEquals(1, count(directory));
            var nextRef = UUID.fromString(replacement.getFirst().draft().path("image").path("ref").asText());
            assertThrows(IllegalArgumentException.class, () -> service.image(key, nextRef));
            assertThrows(IllegalArgumentException.class, () -> service.commit(key, true, input("[" + ROW + "]"), -1));
            service.preview(key, false, input("[" + ROW + "]"), -1);
        } finally {
            service.stop();
            HibernateConfig.shutdownTestEmf();
        }
        assertEquals(1, count(directory));
        assertTrue(Files.exists(directory.resolve("unrelated.txt")));
    }

    private static long count(Path directory) throws IOException {
        try (var files = Files.list(directory)) {
            return files.count();
        }
    }

    private static ByteArrayInputStream input(String data) {
        return new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8));
    }

    private static class TestClock extends Clock {
        private Instant now = Instant.EPOCH;
        public Instant instant() { return now; }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
