package bybjerrum.routes;

import bybjerrum.controller.CategoryController;
import io.javalin.Javalin;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class CategoryRoutes {

    private final CategoryController categoryController;

    public void register(Javalin app) {
        app.get("/categories", categoryController::getAll);
    }
}