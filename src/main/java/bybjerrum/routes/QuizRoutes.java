package bybjerrum.routes;

import bybjerrum.controller.QuizController;
import io.javalin.apibuilder.EndpointGroup;
import io.javalin.http.Handler;
import io.javalin.http.HttpResponseException;

import java.util.Map;

import static io.javalin.apibuilder.ApiBuilder.*;

public class QuizRoutes {

    public static EndpointGroup getRoutes(QuizController quizController) {

        return () -> {
            path("quizzes", () -> {

                post(quizSetup(quizController::startQuiz));
                get("{sessionId}/question", quizController::getCurrentQuestion);
                post("{sessionId}/answer", quizController::submitAnswer);
                post("{sessionId}/presented/{round}", quizController::acknowledgePresentation);
                get("{sessionId}/status", quizController::getQuizStatus);
                post("rooms", quizSetup(quizController::createMultiplayerRoom));
                post("rooms/join", quizSetup(quizController::joinMultiplayerRoom));
                get("rooms/{sessionId}/participants", quizController::getRoomParticipants);
            });
        };
    }

    private static Handler quizSetup(Handler handler) {
        return ctx -> {
            try {
                handler.handle(ctx);
            } catch (HttpResponseException e) {
                ctx.status(e.getStatus()).json(Map.of(
                        "status", e.getStatus(),
                        "code", e.getDetails().getOrDefault("code", "INVALID_REQUEST"),
                        "msg", e.getMessage()
                ));
            }
        };
    }
}
