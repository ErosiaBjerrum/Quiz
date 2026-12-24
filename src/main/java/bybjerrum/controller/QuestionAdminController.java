
package bybjerrum.controller;

import bybjerrum.dao.QuestionAdminDAO.Filter;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Role;
import bybjerrum.security.AuthSessions;
import bybjerrum.service.QuestionAdminService;
import bybjerrum.service.QuestionImageUpload;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.apibuilder.EndpointGroup;
import io.javalin.http.Context;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.HttpResponseException;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.util.Base64;
import java.util.Map;

import static io.javalin.apibuilder.ApiBuilder.*;

@RequiredArgsConstructor
public class QuestionAdminController {
    private static final int MAX_REQUEST_BYTES = 8 * 1024 * 1024;
    private static final int MAX_QUESTION_BYTES = 21 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static {
        JSON.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxStringLength(MAX_QUESTION_BYTES).build());
    }
    private final AuthSessions sessions;
    private final QuestionAdminService bank;

    public void requireAdmin(Context ctx) {
        ctx.header("Cache-Control", "no-store");
        if (sessions.requireUser(ctx).getRole() != Role.ADMIN) {
            throw new ForbiddenResponse("Administration kræver en administratorkonto.");
        }
    }

    public EndpointGroup routes() {
        return () -> path("admin", () -> {
            get("questions", this::list);
            get("questions/overview", ctx -> ctx.json(bank.overview()));
            post("questions", ctx -> ctx.status(201).json(bank.save(null, read(ctx, MAX_QUESTION_BYTES))));
            put("questions/{id}", ctx -> ctx.json(bank.save(questionId(ctx), read(ctx, MAX_QUESTION_BYTES))));
            post("images/optimize", ctx -> {
                var image = QuestionImageUpload.optimize(readBytes(ctx, QuestionImageUpload.MAX_BYTES), ctx.contentType());
                ctx.json(Map.of("image", "data:" + image.getMediaType() + ";base64,"
                        + Base64.getEncoder().encodeToString(image.getContent())));
            });
            patch("questions/{id}/difficulty", ctx -> {
                String direction = read(ctx).path("direction").asText();
                if (!direction.equals("up") && !direction.equals("down")) {
                    throw new IllegalArgumentException("Vælg op eller ned.");
                }
                ctx.json(bank.step(questionId(ctx), direction.equals("up")));
            });
            patch("questions/{id}/active", ctx -> {
                JsonNode active = read(ctx).path("active");
                if (!active.isBoolean()) throw new IllegalArgumentException("Vælg aktiv eller inaktiv.");
                ctx.json(bank.setActive(questionId(ctx), active.booleanValue()));
            });
            patch("questions/active", ctx -> ctx.json(Map.of("updated", bank.setActiveBatch(read(ctx)))));
            patch("questions/active/filtered", ctx -> ctx.json(Map.of("updated", bank.setActiveForFilter(filter(ctx), read(ctx)))));
            post("questions/import/preview", ctx -> ctx.json(bank.preview(read(ctx))));
            post("questions/import", ctx -> ctx.status(201).json(Map.of("imported", bank.importBatch(read(ctx)))));
        });
    }

    private void list(Context ctx) {
        ctx.json(bank.list(filter(ctx)));
    }

    private static Filter filter(Context ctx) {
        String text = ctx.queryParamAsClass("q", String.class).getOrDefault("");
        if (text.length() > 255) throw new IllegalArgumentException("Søgningen må højst være 255 tegn.");
        int size = ctx.queryParamAsClass("pageSize", Integer.class).getOrDefault(25);
        if (size != 25 && size != 50 && size != 100) {
            throw new IllegalArgumentException("Vælg 25, 50 eller 100 spørgsmål pr. side.");
        }
        int page = ctx.queryParamAsClass("page", Integer.class)
                .check(value -> value > 0 && value <= Integer.MAX_VALUE / size, "Ugyldigt sidenummer.")
                .getOrDefault(1);
        String order = ctx.queryParamAsClass("order", String.class).getOrDefault("newest");
        if (!order.equals("oldest") && !order.equals("newest")) {
            throw new IllegalArgumentException("Ugyldig sortering.");
        }
        return new Filter(QuestionAdminService.key(text),
                ctx.queryParam("categoryId") == null ? null : ctx.queryParamAsClass("categoryId", Long.class).get(),
                ctx.queryParam("difficulty") == null ? null : ctx.queryParamAsClass("difficulty", Difficulty.class).get(),
                toggle(ctx.queryParam("hasImage")), toggle(ctx.queryParam("active")), order.equals("oldest"),
                page, size);
    }

    private static Boolean toggle(String value) {
        if (value == null) return null;
        if (value.equals("true")) return true;
        if (value.equals("false")) return false;
        throw new IllegalArgumentException("Ugyldigt filter.");
    }

    private static long questionId(Context ctx) {
        return ctx.pathParamAsClass("id", Long.class).check(id -> id > 0, "Ugyldigt spørgsmåls-id.").get();
    }

    static JsonNode read(Context ctx) {
        return read(ctx, MAX_REQUEST_BYTES);
    }

    private static JsonNode read(Context ctx, int limit) {
        try {
            JsonNode result = JSON.readTree(readBytes(ctx, limit));
            if (result != null && !result.isMissingNode()) return result;
        } catch (IOException error) {
            throw new IllegalArgumentException("Filen indeholder ikke gyldig JSON.");
        }
        throw new IllegalArgumentException("Angiv en JSON-fil eller et JSON-objekt.");
    }

    static byte[] readBytes(Context ctx, int limit) throws IOException {
        byte[] body = ctx.bodyInputStream().readNBytes(limit + 1);
        if (body.length > limit) {
            throw new HttpResponseException(413, "Forespørgslen må højst fylde " + (limit / 1024 / 1024)
                    + " MiB.", Map.of());
        }
        return body;
    }
}
