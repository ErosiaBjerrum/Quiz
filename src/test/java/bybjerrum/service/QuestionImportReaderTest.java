package bybjerrum.service;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.HttpResponseException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class QuestionImportReaderTest {
    @Test
    void acceptsUtf8AndPreservesInvalidRowsForEditing() {
        var rows = new ArrayList<JsonNode>();
        QuestionImportReader.read(input("\uFEFF[{\"question\":\"Ærø?\"}, null, 2]"), -1, rows::add);
        assertEquals(3, rows.size());
        assertEquals("Ærø?", rows.getFirst().get("question").asText());
        assertTrue(rows.get(1).isNull());
    }

    @Test
    void rejectsMalformedOrOversizedArraysAndRepeatedImageFields() {
        for (String invalid : List.of("", "[]", "{}", "[", "[{}", "[{}] 1", "[{\"image\":{},\"image\":null}]",
                "[" + "{},".repeat(500) + "{}]")) {
            assertThrows(IllegalArgumentException.class, () -> QuestionImportReader.read(input(invalid), -1, row -> {}));
        }
    }

    @Test
    void enforcesByteLimitWithAndWithoutContentLength() {
        assertThrows(HttpResponseException.class,
                () -> QuestionImportReader.read(input("[{}]"), QuestionImportReader.MAX_BYTES + 1L, row -> {}));
        var padding = new InputStream() {
            @Override public int read() { return ' '; }
            @Override public int read(byte[] b, int off, int len) {
                Arrays.fill(b, off, off + len, (byte) ' ');
                return len;
            }
        };
        assertThrows(HttpResponseException.class, () -> QuestionImportReader.read(padding, -1, row -> {}));
    }

    private static InputStream input(String data) {
        return new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8));
    }
}
