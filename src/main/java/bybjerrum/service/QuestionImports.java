package bybjerrum.service;

import bybjerrum.entity.QuestionImage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.http.ConflictResponse;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** One import at a time bounds image decoding memory on the single backend instance. */
@Slf4j
public final class QuestionImports {
    private static final Duration LIFETIME = Duration.ofMinutes(30);
    private static final int MAX_PREVIEWS = 8;
    private static final long MAX_STAGED_BYTES = 128L * 1024 * 1024;
    private final Path directory;
    private final Clock clock;
    private final QuestionAdminService bank;
    private final Map<Key, Batch> previews = new HashMap<>();
    private final ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("import-cleanup").factory());
    private volatile Batch current;

    public record Key(long adminId, UUID importId) {}

    public static UUID reference(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Ugyldig import- eller billedreference. Vælg filen igen.");
        }
    }

    record Row(JsonNode draft, StoredImage image, String imageError) {}
    record StoredImage(UUID ref, Path path, String mediaType, String hash, int size, String thumbnail) {
        QuestionImage load() {
            try {
                var image = new QuestionImage(mediaType, Files.readAllBytes(path));
                if (!hash.equals(image.contentHash())) throw expired();
                return image;
            } catch (IOException e) {
                throw expired();
            }
        }
    }

    public QuestionImports(QuestionAdminService bank, Clock clock) {
        this(bank, clock, Path.of(System.getProperty("java.io.tmpdir"), "bornquiz-imports"));
    }

    QuestionImports(QuestionAdminService bank, Clock clock, Path directory) {
        this.bank = bank;
        this.clock = clock;
        this.directory = directory;
    }

    public void start() {
        try {
            Files.createDirectories(directory);
            // References live only in this JVM. Files from a previous run can never be reused.
            try (var files = Files.newDirectoryStream(directory, "image-*.tmp")) {
                for (Path path : files) delete(path);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        cleaner.scheduleWithFixedDelay(this::expire, 1, 1, TimeUnit.MINUTES);
    }

    public synchronized void stop() {
        cleaner.shutdownNow();
        previews.values().forEach(batch -> removeImages(batch.images));
        previews.clear();
    }

    public int progress(Key key) {
        Batch batch = current;
        return batch != null && batch.key.equals(key) ? batch.processed : 0;
    }

    public synchronized QuestionImage image(Key key, UUID ref) {
        return existing(key).find(ref).load();
    }

    public synchronized void discard(Key key) {
        Batch batch = previews.remove(key);
        if (batch != null) removeImages(batch.images);
    }

    synchronized void expire() {
        var now = clock.instant();
        previews.values().removeIf(batch -> {
            if (batch.expiresAt.isAfter(now)) return false;
            removeImages(batch.images);
            return true;
        });
    }

    private Batch existing(Key key) {
        expire();
        Batch batch = previews.get(key);
        if (batch == null) throw expired();
        batch.expiresAt = clock.instant().plus(LIFETIME);
        return batch;
    }

    private static IllegalArgumentException expired() {
        return new IllegalArgumentException("Forhåndsvisningen er udløbet eller mangler et billede. Vælg filen igen.");
    }

    public synchronized List<QuestionAdminService.PreviewRow> preview(Key key, boolean recheck,
                                                                      InputStream input, long length) {
        expire();
        if (!recheck && (previews.containsKey(key) || previews.size() >= MAX_PREVIEWS)) {
            throw new ConflictResponse("Der er allerede åbne importer. Luk en forhåndsvisning, og prøv igen.");
        }
        Batch batch = recheck ? existing(key) : new Batch(key);
        current = batch;
        try {
            var rows = batch.read(input, length, recheck, true);
            var result = bank.preview(rows, key.importId());
            batch.replaceImages(rows);
            batch.expiresAt = clock.instant().plus(LIFETIME);
            previews.put(key, batch);
            return result;
        } finally {
            removeImages(batch.pending);
            current = null;
        }
    }

    public synchronized int commit(Key key, boolean fromPreview, InputStream input, long length) {
        Batch batch = fromPreview ? existing(key) : new Batch(key);
        current = batch;
        try {
            var rows = batch.read(input, length, fromPreview, false);
            int imported = bank.importBatch(rows, () -> batch.processed++);
            // Keep only unselected images for further editing. Never discard a failed transaction's preview.
            for (Row row : rows) {
                if (row.image() != null && batch.images.remove(row.image().ref()) != null) {
                    delete(row.image().path());
                }
            }
            batch.rowCount -= imported;
            if (batch.rowCount <= 0) discard(key);
            return imported;
        } finally {
            removeImages(batch.pending);
            current = null;
        }
    }

    private final class Batch {
        final Key key;
        final Map<UUID, StoredImage> images = new HashMap<>();
        final Map<UUID, StoredImage> pending = new HashMap<>();
        Instant expiresAt;
        int rowCount;
        long stagedBytes;
        volatile int processed;

        Batch(Key key) {
            this.key = key;
        }

        StoredImage find(UUID ref) {
            var image = images.get(ref);
            if (image == null) throw expired();
            return image;
        }

        List<Row> read(InputStream input, long length, boolean allowReferences, boolean preview) {
            processed = 0;
            stagedBytes = images.values().stream().mapToLong(StoredImage::size).sum();
            var rows = new ArrayList<Row>();
            QuestionImportReader.read(input, length, draft -> {
                rows.add(prepare(draft, allowReferences, preview));
                if (preview) processed++;
            });
            return rows;
        }

        private Row prepare(JsonNode draft, boolean allowReferences, boolean preview) {
            if (!draft.hasNonNull("image")) return new Row(draft, null, null);
            var object = (ObjectNode) draft;
            JsonNode field = object.remove("image");
            if (allowReferences && field.isObject() && field.isEmpty()) {
                object.set("image", field);
                return new Row(draft, null, "Billedet er ugyldigt. Vælg et nyt billede, eller fjern det i rækkeeditoren.");
            }
            if (allowReferences && field.has("ref")) {
                if (field.size() != 1) throw expired();
                var stored = find(reference(field.path("ref").asText()));
                object.set("image", field);
                return new Row(draft, stored, null);
            }

            var thumbnail = new StringBuilder();
            QuestionImage image;
            try {
                image = QuestionImageUpload.read(field, preview ? thumbnail::append : null);
            } catch (IllegalArgumentException error) {
                // Preserve an invalid image marker across edits. Never silently turn it into a text question.
                object.putObject("image");
                return new Row(draft, null, error.getMessage());
            }
            stagedBytes += image.getContent().length;
            if (stagedBytes > MAX_STAGED_BYTES) {
                throw new IllegalArgumentException("Billederne fylder over 128 MiB efter behandling. Opdel filen.");
            }
            UUID ref = UUID.randomUUID();
            try {
                Path path = Files.createTempFile(directory, "image-", ".tmp");
                var stored = new StoredImage(ref, path, image.getMediaType(), image.contentHash(),
                        image.getContent().length, thumbnail.toString());
                pending.put(ref, stored);
                Files.write(path, image.getContent());
                object.putObject("image").put("ref", ref.toString());
                return new Row(draft, stored, null);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        void replaceImages(List<Row> rows) {
            var retained = new HashMap<UUID, StoredImage>();
            for (Row row : rows) {
                if (row.image() != null) retained.put(row.image().ref(), row.image());
            }
            images.keySet().removeAll(retained.keySet());
            removeImages(images);
            images.putAll(retained);
            pending.clear();
            rowCount = rows.size();
        }
    }

    private static void removeImages(Map<UUID, StoredImage> files) {
        files.values().forEach(image -> delete(image.path()));
        files.clear();
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Could not remove temporary import image {}", file, e);
        }
    }
}
