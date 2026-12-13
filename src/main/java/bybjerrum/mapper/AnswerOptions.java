package bybjerrum.mapper;

import bybjerrum.entity.Answer;
import bybjerrum.entity.Question;
import com.auth0.jwt.algorithms.Algorithm;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

public final class AnswerOptions {
    private static final Algorithm ORDER_KEY = Algorithm.HMAC256(System.getenv("JWT_SECRET"));
    private static final long OPTION_ID_START = 1L << 52;
    private static final int ROUND_SLOTS = 32; // Catalog slot plus up to 20 quiz rounds.

    private AnswerOptions() {}

    public static Map<Long, Answer> forRound(int sessionId, int roundIndex, Question question) {
        var answers = new ArrayList<>(question.getAnswers());
        answers.sort(Comparator.comparing(Answer::getId));
        String scope = "bornquiz/answer-options/v1/" + sessionId + "/" + roundIndex + "/" + question.getId();
        long seed = ByteBuffer.wrap(ORDER_KEY.sign(scope.getBytes(StandardCharsets.UTF_8))).getLong();
        Collections.shuffle(answers, new Random(seed));

        var options = new LinkedHashMap<Long, Answer>();
        for (int i = 0; i < answers.size(); i++) {
            long optionId = OPTION_ID_START + (long) i * ROUND_SLOTS + roundIndex + 1;
            options.put(optionId, answers.get(i));
        }
        return options;
    }

    public static long idFor(Map<Long, Answer> options, Answer answer) {
        return options.entrySet().stream()
                .filter(option -> option.getValue().getId().equals(answer.getId()))
                .findFirst().orElseThrow().getKey();
    }
}
