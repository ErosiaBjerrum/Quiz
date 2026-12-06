package bybjerrum.controller;

import bybjerrum.dao.CategoryDAO;
import io.javalin.http.Context;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public class CategoryController {

    private final CategoryDAO categoryDAO;

    public void getAll(Context ctx) {
        ctx.json(categoryDAO.getAll());
    }
}