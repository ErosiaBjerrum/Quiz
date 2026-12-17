
package bybjerrum.controller;

import bybjerrum.dao.QuestionDAO;
import bybjerrum.mapper.QuestionMapper;
import io.javalin.http.Context;
import io.javalin.http.NotFoundResponse;
import lombok.RequiredArgsConstructor;

import java.util.UUID;

@RequiredArgsConstructor
public class QuestionController {
    private final QuestionDAO questionDAO;

    public void getAllQuestions(Context ctx) {
        ctx.json(questionDAO.get().stream().map(QuestionMapper::toDTO).toList());
    }

    public void getImage(Context ctx) {
        var image = questionDAO.getImage(UUID.fromString(ctx.pathParam("id")));
        if (image == null) throw new NotFoundResponse("Billedet findes ikke.");
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Cache-Control", "public, max-age=86400, immutable");
        ctx.contentType(image.getMediaType()).result(image.getContent());
    }
}
