package bybjerrum.routes;

import bybjerrum.controller.QuestionController;
import io.javalin.apibuilder.EndpointGroup;
import lombok.RequiredArgsConstructor;

import static io.javalin.apibuilder.ApiBuilder.get;

@RequiredArgsConstructor
public class QuestionRoutes {

    private final QuestionController questionController;

    public EndpointGroup getRoutes() {
        return () -> {
            get("/questions", questionController::getAllQuestions);
            get("/questions/images/{id}", questionController::getImage);
        };
    }

}
