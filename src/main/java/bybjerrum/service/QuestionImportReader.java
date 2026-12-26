package bybjerrum.service;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.HttpResponseException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.function.Consumer;

public final class QuestionImportReader {
    public static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxStringLength(21 * 1024 * 1024).maxNestingDepth(20).maxTokenCount(50_000).build())
            .build());

    private QuestionImportReader() {}

    public static void read(InputStream input, long contentLength, Consumer<JsonNode> accept) {
        if (contentLength > MAX_BYTES) throw tooLarge();
        try (var parser = JSON.createParser(new LimitedInput(input))) {
            if (parser.nextToken() != JsonToken.START_ARRAY) throw invalidList();
            int count = 0;
            long imageBytes = 0;
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                if (++count > QuestionAdminService.MAX_IMPORT_ROWS) throw invalidList();
                JsonNode row = JSON.readTree(parser);
                JsonNode image = row.path("image");
                String data = image.isTextual() ? image.textValue() : image.path("data").textValue();
                if (data != null) imageBytes += data.length();
                if (parser.currentLocation().getByteOffset() - imageBytes > 8 * 1024 * 1024) {
                    throw new IllegalArgumentException("Teksten i importfilen må højst fylde 8 MiB.");
                }
                accept.accept(row);
            }
            if (count == 0 || parser.nextToken() != null) throw invalidList();
        } catch (StreamConstraintsException error) {
            throw new IllegalArgumentException("JSON-filen har for lange felter eller er for kompleks.");
        } catch (IOException error) {
            throw new IllegalArgumentException("Filen indeholder ikke gyldig JSON.");
        }
    }

    private static IllegalArgumentException invalidList() {
        return new IllegalArgumentException("Angiv en JSON-liste med 1–500 spørgsmål.");
    }

    private static HttpResponseException tooLarge() {
        return new HttpResponseException(413, "JSON-filen må højst fylde 64 MiB.", Map.of());
    }

    // Content-Length is optional, for example when a proxy forwards a chunked request.
    private static final class LimitedInput extends FilterInputStream {
        private int remaining = MAX_BYTES;

        LimitedInput(InputStream input) {
            super(input);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, Math.min(remaining + 1, length));
            if (count > 0 && (remaining -= count) < 0) throw tooLarge();
            return count;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0 && --remaining < 0) throw tooLarge();
            return value;
        }
    }
}
