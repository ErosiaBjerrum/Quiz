package bybjerrum.controller;

import bybjerrum.dao.CategoryDAO;
import bybjerrum.service.CategoryAdminService;
import io.javalin.http.Context;
import io.javalin.http.NotFoundResponse;
import lombok.RequiredArgsConstructor;

import java.util.UUID;

@RequiredArgsConstructor
public class CategoryController {

    private final CategoryDAO categoryDAO;
    private final CategoryAdminService administration;

    public void getAll(Context ctx) {
        ctx.json(categoryDAO.getAllActive());
    }

    public void getIcon(Context ctx) {
        var icon = administration.icon(UUID.fromString(ctx.pathParam("id")));
        if (icon == null) throw new NotFoundResponse("Ikonet findes ikke.");
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Cache-Control", "public, max-age=86400, immutable");
        ctx.contentType("image/png").result(icon.getContent());
    }
}
