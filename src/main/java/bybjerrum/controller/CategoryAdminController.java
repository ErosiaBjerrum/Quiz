package bybjerrum.controller;

import bybjerrum.dao.CategoryDAO;
import bybjerrum.service.CategoryAdminService;
import io.javalin.apibuilder.EndpointGroup;
import io.javalin.http.Context;
import lombok.RequiredArgsConstructor;

import static io.javalin.apibuilder.ApiBuilder.*;

@RequiredArgsConstructor
public class CategoryAdminController {
    private final CategoryDAO categories;
    private final CategoryAdminService administration;

    public EndpointGroup routes() {
        return () -> path("admin", () -> {
            get("categories", ctx -> ctx.json(categories.getAll()));
            get("categories/overview", ctx -> ctx.json(administration.overview()));
            post("categories", ctx -> ctx.status(201).json(administration.save(null, QuestionAdminController.read(ctx))));
            put("categories/{id}", ctx -> ctx.json(administration.save(categoryId(ctx), QuestionAdminController.read(ctx))));
            delete("categories/{id}", ctx -> {
                administration.delete(categoryId(ctx));
                ctx.status(204);
            });
            get("category-icons", ctx -> ctx.json(administration.icons()));
            post("category-icons", ctx -> ctx.status(201).json(administration.uploadIcon(ctx.queryParam("name"),
                    QuestionAdminController.readBytes(ctx, CategoryAdminService.MAX_ICON_BYTES), ctx.contentType())));
        });
    }

    private static long categoryId(Context ctx) {
        return ctx.pathParamAsClass("id", Long.class).check(id -> id > 0, "Ugyldigt kategori-id.").get();
    }
}
