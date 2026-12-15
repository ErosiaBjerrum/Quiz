package bybjerrum.routes;

import bybjerrum.controller.QuestionController;
import io.javalin.apibuilder.EndpointGroup;
import lombok.RequiredArgsConstructor;

import static io.javalin.apibuilder.ApiBuilder.get;
import static io.javalin.apibuilder.ApiBuilder.post;

@RequiredArgsConstructor
public class QuestionRoutes {

    private final QuestionController questionController;

    public EndpointGroup getRoutes() {
        return () -> {
            get("/questions", questionController::getAllQuestions);
            post("/questions/import", questionController::importQuestions);
        };
    }

}
