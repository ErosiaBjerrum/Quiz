package bybjerrum.routes;

import bybjerrum.controller.CategoryController;
import io.javalin.apibuilder.EndpointGroup;
import lombok.RequiredArgsConstructor;

import static io.javalin.apibuilder.ApiBuilder.get;

@RequiredArgsConstructor
public class CategoryRoutes {

    private final CategoryController categoryController;

    public EndpointGroup getRoutes() {
        return () -> {
            get("/categories", categoryController::getAll);
            get("/categories/icons/{id}", categoryController::getIcon);
        };
    }
}
