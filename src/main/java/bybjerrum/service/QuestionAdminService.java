package bybjerrum.service;

import bybjerrum.dao.QuestionAdminDAO;
import bybjerrum.dto.AdminOverviewResponse;
import bybjerrum.dto.AdminOverviewResponse.CategoryStatistics;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuestionImage;
import bybjerrum.mapper.QuestionMapper;
import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.ConflictResponse;
import io.javalin.http.NotFoundResponse;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

public class QuestionAdminService {
    public static final int MAX_IMPORT_ROWS = 500;
    private static final int MAX_ACTIVE_BATCH_ROWS = 100;
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
    private final SessionFactory database;
    private final QuestionAdminDAO questions = new QuestionAdminDAO();

    public QuestionAdminService(EntityManagerFactory database) {
        this.database = database.unwrap(SessionFactory.class);
    }

    public record Row(long id, long questionId, Long categoryId, String category, String question,
                      String correctAnswer, List<String> incorrectAnswers, Difficulty difficulty,
                      String imagePath, boolean active) {}
    public record Page(List<Row> rows, long matches, long total) {}
    public record PreviewRow(int index, JsonNode draft, Long categoryId, String status, String message,
                             String unknownCategory) {}
    private record Draft(Category category, Difficulty difficulty, String question, String correctAnswer,
                         List<String> incorrectAnswers, QuestionImage image, boolean retainImage) {}

    public Page list(QuestionAdminDAO.Filter filter) {
        return database.fromSession(em -> {
            var page = questions.findPage(em, filter);
            return new Page(page.questions().stream().map(QuestionAdminService::row).toList(),
                    page.matches(), page.total());
        });
    }

    public AdminOverviewResponse overview() {
        return database.fromSession(em -> {
            var totals = questions.activeDifficultyCounts(em);
            var byCategory = new HashMap<Long, Map<Difficulty, Long>>();
            for (var total : totals) {
                if (total.categoryId() != null && total.difficulty() != null) {
                    byCategory.computeIfAbsent(total.categoryId(), id -> new EnumMap<>(Difficulty.class))
                            .put(total.difficulty(), total.count());
                }
            }
            var categories = em.createQuery("SELECT c FROM Category c ORDER BY c.name", Category.class)
                    .getResultList().stream().map(category -> {
                        Map<Difficulty, Long> counts = new EnumMap<>(Difficulty.class);
                        for (var difficulty : Difficulty.values()) counts.put(difficulty, 0L);
                        counts.putAll(byCategory.getOrDefault(category.getId(), Map.of()));
                        return new CategoryStatistics(category.getId(), category.getName(), counts, category.getIconKey());
                    }).toList();
            return new AdminOverviewResponse(
                    totals.stream().mapToLong(QuestionAdminDAO.DifficultyCount::count).sum(),
                    totals.stream().mapToLong(QuestionAdminDAO.DifficultyCount::withImage).sum(),
                    categories, questions.recentQuestions(em));
        });
    }

    public Row save(Long id, JsonNode body) {
        return write(em -> {
            Question old = id == null ? null : current(em, id);
            Draft draft = validate(body, categories(em));
            if (existingTexts(em, id).contains(key(draft.question()))) {
                throw new ConflictResponse("Spørgsmålet findes allerede i spørgsmålsbanken.",
                        Map.of("code", "DUPLICATE_QUESTION"));
            }
            var question = create(em, draft);
            if (old != null) {
                replace(old, question);
                if (draft.retainImage()) question.setImageId(old.getImageId());
            }
            return row(question);
        });
    }

    public Row step(long id, boolean up) {
        return write(em -> {
            Question old = current(em, id);
            var levels = Difficulty.values();
            int current = old.getDifficulty().ordinal();
            int next = Math.clamp(current + (up ? 1 : -1), 0, levels.length - 1);
            if (next == current) return row(old);

            var question = new Question(old.getText(), levels[next], old.getCategory(), new ArrayList<>());
            old.getAnswers().forEach(answer ->
                    question.getAnswers().add(new Answer(answer.getText(), answer.isCorrect(), question)));
            replace(old, question);
            question.setImageId(old.getImageId());
            em.persist(question);
            return row(question);
        });
    }

    public Row setActive(long id, boolean active) {
        return write(em -> row(setActive(em, id, active)));
    }

    public int setActiveBatch(JsonNode body) {
        JsonNode ids = body.path("ids");
        JsonNode active = body.path("active");
        if (!active.isBoolean()) throw new IllegalArgumentException("Vælg aktiv eller inaktiv.");
        if (!ids.isArray() || ids.isEmpty() || ids.size() > MAX_ACTIVE_BATCH_ROWS) {
            throw new IllegalArgumentException("Vælg 1–100 spørgsmål.");
        }
        Set<Long> selected = new LinkedHashSet<>();
        for (JsonNode id : ids) {
            if (!id.isIntegralNumber() || !id.canConvertToLong() || id.longValue() <= 0 || !selected.add(id.longValue())) {
                throw new IllegalArgumentException("Angiv gyldige, unikke spørgsmåls-id'er.");
            }
        }
        return write(em -> {
            selected.forEach(id -> setActive(em, id, active.booleanValue()));
            return selected.size();
        });
    }

    public int setActiveForFilter(QuestionAdminDAO.Filter filter, JsonNode body) {
        JsonNode active = body.path("active");
        JsonNode expectedCount = body.path("expectedCount");
        if (!active.isBoolean()) throw new IllegalArgumentException("Vælg aktiv eller inaktiv.");
        if (!expectedCount.isIntegralNumber() || !expectedCount.canConvertToInt() || expectedCount.intValue() <= 0) {
            throw new IllegalArgumentException("Angiv antallet af markerede spørgsmål.");
        }
        return write(em -> {
            int updated = questions.setActiveForFilter(em, filter, active.booleanValue());
            if (updated != expectedCount.intValue()) {
                throw new ConflictResponse("Antallet af spørgsmål er ændret. Vælg spørgsmålene igen.");
            }
            return updated;
        });
    }

    private static Question setActive(EntityManager em, long id, boolean active) {
        Question question = current(em, id);
        question.setActive(active);
        return question;
    }

    public List<PreviewRow> preview(JsonNode batch) {
        requireBatch(batch);
        return database.fromSession(em -> {
            var categories = categories(em);
            var duplicateKeys = existingTexts(em, null);
            var seen = new HashSet<String>();
            var result = new ArrayList<PreviewRow>();
            for (int i = 0; i < batch.size(); i++) {
                JsonNode input = batch.get(i);
                var category = findCategory(input, categories);
                Long categoryId = category == null ? null : category.getId();
                try {
                    Draft draft = validate(input, categories);
                    String normalized = key(draft.question());
                    String message = duplicateKeys.contains(normalized) ? "Spørgsmålet findes allerede i banken."
                            : !seen.add(normalized) ? "Samme spørgsmål findes tidligere i filen." : "";
                    result.add(new PreviewRow(i, input, categoryId, message.isEmpty() ? "valid" : "duplicate", message, null));
                } catch (IllegalArgumentException error) {
                    String name = clean(input.path("category").asText(""));
                    String unknown = category == null && !input.has("categoryId") && input.path("category").isTextual()
                            && !name.isEmpty() && name.length() <= 100 ? name : null;
                    result.add(new PreviewRow(i, input, categoryId, "invalid", error.getMessage(), unknown));
                }
            }
            return result;
        });
    }

    public int importBatch(JsonNode batch) {
        requireBatch(batch);
        return write(em -> {
            var categories = categories(em);
            var keys = existingTexts(em, null);
            var drafts = new ArrayList<Draft>();
            for (int i = 0; i < batch.size(); i++) {
                Draft draft;
                try {
                    draft = validate(batch.get(i), categories);
                } catch (IllegalArgumentException error) {
                    throw new IllegalArgumentException("Valgt række " + (i + 1) + ": " + error.getMessage());
                }
                if (!keys.add(key(draft.question()))) {
                    throw new ConflictResponse("Række " + (i + 1) + " er en dublet. Kontrollér filen igen.");
                }
                drafts.add(draft);
            }
            drafts.forEach(draft -> create(em, draft));
            return drafts.size();
        });
    }

    private <T> T write(Function<EntityManager, T> operation) {
        return CatalogueWrite.execute(database, operation);
    }

    private static Question current(EntityManager em, long id) {
        Question question = em.find(Question.class, id);
        if (question == null) throw new NotFoundResponse("Spørgsmålet findes ikke.");
        if (question.isReplaced()) throw new ConflictResponse("Spørgsmålet er ændret. Hent listen igen.");
        return question;
    }

    private Set<String> existingTexts(EntityManager em, Long excludedId) {
        Set<String> texts = new HashSet<>();
        questions.questionTexts(em).stream().filter(entry -> !entry.id().equals(excludedId))
                .forEach(entry -> texts.add(key(entry.text())));
        return texts;
    }

    private static List<Category> categories(EntityManager em) {
        return em.createQuery("SELECT c FROM Category c ORDER BY c.id", Category.class).getResultList();
    }

    private static Draft validate(JsonNode input, List<Category> categories) {
        if (!input.isObject()) throw new IllegalArgumentException("Rækken skal være et JSON-objekt.");
        Category category = findCategory(input, categories);
        if (category == null) throw new IllegalArgumentException("Ukendt kategori. Vælg eller opret en kategori.");
        Difficulty difficulty;
        try {
            difficulty = Difficulty.valueOf(input.path("difficulty").asText());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Vælg en af de fem gyldige sværhedsgrader.");
        }
        var correct = requiredText(input.path("correctAnswer"), "Korrekt svar", 255);
        var alternatives = input.path("incorrectAnswers");
        if (!alternatives.isArray() || alternatives.size() != 3) {
            throw new IllegalArgumentException("Angiv præcis tre forkerte svar.");
        }
        var wrong = new ArrayList<String>();
        var answers = new HashSet<>(List.of(key(correct)));
        for (JsonNode option : alternatives) {
            String answer = requiredText(option, "Forkert svar", 255);
            if (!answers.add(key(answer))) throw new IllegalArgumentException("Alle fire svar skal være forskellige.");
            wrong.add(answer);
        }
        String question = requiredText(input.path("question"), "Spørgsmål", 255);
        JsonNode image = input.path("image");
        return new Draft(category, difficulty, question, correct, wrong, QuestionImageUpload.read(image),
                image.isMissingNode());
    }

    private static Category findCategory(JsonNode input, List<Category> categories) {
        JsonNode id = input.path("categoryId");
        if (!id.isMissingNode()) {
            if (!id.isIntegralNumber() || !id.canConvertToLong()) return null;
            return categories.stream().filter(category -> category.getId().equals(id.longValue())).findFirst().orElse(null);
        }
        String name = key(input.path("category").asText(""));
        if (name.isEmpty()) return null;
        return categories.stream().filter(category -> key(category.getName()).equals(name)).findFirst().orElse(null);
    }

    static String requiredText(JsonNode value, String field, int maxLength) {
        String text = value.isTextual() ? clean(value.textValue()) : "";
        if (text.isEmpty()) throw new IllegalArgumentException(field + " skal udfyldes.");
        if (text.length() > maxLength || text.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(field + " må højst være " + maxLength + " tegn uden kontroltegn.");
        }
        return text;
    }

    public static String key(String value) {
        return clean(value).toLowerCase(Locale.ROOT);
    }

    private static String clean(String value) {
        return value == null ? "" : WHITESPACE.matcher(value).replaceAll(" ").strip();
    }

    private static void requireBatch(JsonNode batch) {
        if (!batch.isArray() || batch.isEmpty() || batch.size() > MAX_IMPORT_ROWS) {
            throw new IllegalArgumentException("Angiv en JSON-liste med 1–500 spørgsmål.");
        }
    }

    private static Question create(EntityManager em, Draft draft) {
        var question = new Question(draft.question(), draft.difficulty(), draft.category(), new ArrayList<>());
        question.getAnswers().add(new Answer(draft.correctAnswer(), true, question));
        draft.incorrectAnswers().forEach(text -> question.getAnswers().add(new Answer(text, false, question)));
        if (draft.image() != null) {
            em.persist(draft.image());
            question.setImageId(draft.image().getId());
        }
        em.persist(question);
        return question;
    }

    private static void replace(Question old, Question question) {
        question.setOriginalId(old.historyId());
        question.setActive(old.isActive());
        old.setReplaced(true);
    }

    private static Row row(Question question) {
        var answers = question.getAnswers().stream()
                .sorted(Comparator.comparing(Answer::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        return new Row(question.getId(), question.historyId(),
                question.getCategory() == null ? null : question.getCategory().getId(),
                question.getCategory() == null ? "" : question.getCategory().getName(), question.getText(),
                answers.stream().filter(Answer::isCorrect).map(Answer::getText).findFirst().orElse(""),
                answers.stream().filter(answer -> !answer.isCorrect()).map(Answer::getText).toList(),
                question.getDifficulty(), QuestionMapper.imagePath(question), question.isActive());
    }
}
