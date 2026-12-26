
package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.dao.QuestionHistoryDAO;
import bybjerrum.dao.UserDAO;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.security.AuthSessions;
import bybjerrum.security.TokenService;
import io.javalin.Javalin;
import io.restassured.specification.RequestSpecification;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.*;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

class QuestionControllerTest {
    private static final String BANK = "/admin/questions";
    private static final String IMPORT = BANK + "/import";
    private static final TokenService TOKENS = new TokenService("test-secret");

    private Javalin app;
    private SessionFactory database;
    private long categoryId;
    private long adminId;
    private String adminToken;
    private String userToken;

    @BeforeEach
    void setUp() {
        var emf = HibernateConfig.getEntityManagerFactoryForTest();
        database = emf.unwrap(SessionFactory.class);
        UserDAO users = new UserDAO(emf);
        var admin = users.createUser("admin@example.test", "Admin", "testpassword");
        var user = users.createUser("regular@example.test", "Spiller", "testpassword");
        adminId = admin.getId();
        database.inTransaction(em -> em.createNativeMutationQuery("UPDATE app_users SET role = 'ADMIN' WHERE id = :id")
                .setParameter("id", adminId).executeUpdate());
        var sessions = new AuthSessions(emf, TOKENS, Clock.systemUTC());
        adminToken = sessions.start(admin).accessToken();
        userToken = sessions.start(user).accessToken();

        Category geography = new CategoryDAO(emf).create(new Category("Geografi"));
        categoryId = geography.getId();
        Question question = new Question("Hvad er Danmarks hovedstad?", Difficulty.EASY, geography, new ArrayList<>());
        question.getAnswers().add(new Answer("København", true, question));
        question.getAnswers().add(new Answer("Aarhus", false, question));
        question.getAnswers().add(new Answer("Odense", false, question));
        question.getAnswers().add(new Answer("Aalborg", false, question));
        new QuestionDAO(emf).create(question);
        app = new ApplicationConfig().createApp(emf, TOKENS).start(0);
    }

    @AfterEach
    void tearDown() {
        try {
            if (app != null) app.stop();
        } finally {
            HibernateConfig.shutdownTestEmf();
        }
    }

    @Test
    void publicCatalogueReturnsAnswersWithoutFacit() {
        client().get("/questions").then().statusCode(200).body("size()", equalTo(1))
                .body("[0].text", equalTo("Hvad er Danmarks hovedstad?"))
                .body("[0].difficulty", equalTo("EASY")).body("[0].category", equalTo("Geografi"))
                .body("[0].answers.text", containsInAnyOrder("København", "Aarhus", "Odense", "Aalborg"))
                .body("[0].answers", everyItem(not(hasKey("correct"))))
                .body("[0].answers", everyItem(not(hasKey("isCorrect"))))
                .body("[0].answers.id", everyItem(greaterThanOrEqualTo(1L << 52)));
        client().post("/questions/import").then().statusCode(404);
    }

    @Test
    void administrativeReadsAndWritesCheckCurrentRoleAndSession() {
        var actions = Map.of(
                BANK, "GET", "/admin/categories", "GET", IMPORT, "POST", IMPORT + "/preview", "POST",
                BANK + "/1", "PUT", BANK + "/1/difficulty", "PATCH", BANK + "/1/active", "PATCH",
                BANK + "/active", "PATCH", BANK + "/active/filtered", "PATCH", BANK + "/overview", "GET");
        actions.forEach((url, method) -> {
            client().request(method, url).then().statusCode(401);
            client(userToken).request(method, url).then().statusCode(403);
        });
        client(userToken).post(BANK).then().statusCode(403);
        client(userToken).post("/admin/categories").then().statusCode(403);
        client("invalid-token").post(IMPORT).then().statusCode(401);
        client(TOKENS.generateToken(Long.MAX_VALUE, UUID.randomUUID())).post(IMPORT).then().statusCode(401);
        admin().get("/auth/me").then().statusCode(200).body("role", equalTo("ADMIN"));
        admin().get(BANK).then().statusCode(200).header("Cache-Control", "no-store")
                .body("rows[0].correctAnswer", equalTo("København"));
        database.inTransaction(em -> em.createNativeMutationQuery("UPDATE app_users SET role = 'USER' WHERE id = :id")
                .setParameter("id", adminId).executeUpdate());
        admin().get(BANK).then().statusCode(403);
    }

    @Test
    void overviewCountsOnlyActiveCurrentQuestionsAndIncludesEmptyCategoriesAndRecentQuestions() throws Exception {
        int originalId = admin().get(BANK).then().statusCode(200).extract().path("rows[0].id");
        int natureId = admin().body(Map.of("name", "Natur")).post("/admin/categories")
                .then().statusCode(201).extract().path("id");
        admin().body(Map.of("name", "Tom kategori")).post("/admin/categories").then().statusCode(201);

        var pictured = draft("Spørgsmål med billede", "MEDIUM");
        pictured.put("categoryId", natureId);
        pictured.put("image", image("png"));
        admin().body(pictured).post(BANK).then().statusCode(201);
        var inactive = draft("Inaktivt spørgsmål", "HARD");
        inactive.put("image", image("png"));
        int inactiveId = admin().body(inactive).post(BANK).then().statusCode(201).extract().path("id");
        admin().body(Map.of("active", false)).patch(BANK + "/" + inactiveId + "/active").then().statusCode(200);
        admin().body(draft("Nyt let spørgsmål", "VERY_EASY")).post(BANK).then().statusCode(201);
        admin().body(draft("Nyeste spørgsmål", "VERY_HARD")).post(BANK).then().statusCode(201);
        admin().body(Map.of("direction", "up")).patch(BANK + "/" + originalId + "/difficulty").then().statusCode(200);

        admin().get(BANK + "/overview").then().statusCode(200).header("Cache-Control", "no-store")
                .body("activeQuestions", equalTo(4)).body("questionsWithImage", equalTo(1))
                .body("categories.name", contains("Geografi", "Natur", "Tom kategori"))
                .body("categories.iconKey", contains("geography", "nature", "default"))
                .body("categories[0].counts", equalTo(Map.of("VERY_EASY", 1, "EASY", 0, "MEDIUM", 1, "HARD", 0, "VERY_HARD", 1)))
                .body("categories[1].counts.MEDIUM", equalTo(1))
                .body("categories[2].counts", equalTo(Map.of("VERY_EASY", 0, "EASY", 0, "MEDIUM", 0, "HARD", 0, "VERY_HARD", 0)))
                .body("recentQuestions.question", contains("Nyeste spørgsmål", "Nyt let spørgsmål", "Inaktivt spørgsmål", "Spørgsmål med billede", "Hvad er Danmarks hovedstad?"))
                .body("recentQuestions[2].questionId", equalTo(inactiveId))
                .body("recentQuestions[3].categoryId", equalTo(natureId))
                .body("recentQuestions[3].difficulty", equalTo("MEDIUM"));

        admin().body(draft("Endnu et spørgsmål", "EASY")).post(BANK).then().statusCode(201);
        admin().body(draft("Allerseneste spørgsmål", "EASY")).post(BANK).then().statusCode(201);
        admin().get(BANK + "/overview").then().statusCode(200)
                .body("recentQuestions.question", contains("Allerseneste spørgsmål", "Endnu et spørgsmål", "Nyeste spørgsmål",
                        "Nyt let spørgsmål", "Inaktivt spørgsmål", "Spørgsmål med billede"));
    }

    @Test
    void registerCannotGrantAdminRole() {
        var registration = new HashMap<>(Map.of("email", "newuser@example.test", "displayName", "Ny spiller",
                "password", "testpassword", "passwordConfirmation", "testpassword"));
        registration.put("role", "ADMIN");
        client().header("X-BornQuiz-Auth", "1").body(registration).post("/auth/register").then().statusCode(400);
        registration.remove("role");
        String token = client().header("X-BornQuiz-Auth", "1").body(registration)
                .post("/auth/register").then().statusCode(201).body("user.role", equalTo("USER")).extract().path("token");
        client(token).get(BANK).then().statusCode(403);
    }

    @Test
    void createsNormalizedCategoriesAndSupportsImagesFiltersAndReactivation() throws Exception {
        admin().body(Map.of("name", "  Nordisk   natur ")).post("/admin/categories").then().statusCode(201)
                .body("name", equalTo("Nordisk natur"));
        admin().accept("application/json").body(Map.of("name", "nordisk natur")).post("/admin/categories")
                .then().statusCode(409).body("title", equalTo("Kategorien »nordisk natur« findes allerede."))
                .body("details.code", equalTo("DUPLICATE_CATEGORY"));

        var question = draft("Vælg en nordisk by", "HARD");
        question.put("image", "https://example.test/image.png");
        admin().body(question).post(BANK).then().statusCode(400);
        question.put("image", "data:image/png;base64,%%INVALID%%");
        admin().body(question).post(BANK).then().statusCode(400);
        question.put("image", image("png"));
        var result = admin().body(question).post(BANK).then().statusCode(201).extract();
        int id = result.path("id");
        admin().accept("application/json").body(question).post(BANK).then().statusCode(409)
                .body("title", equalTo("Spørgsmålet findes allerede i spørgsmålsbanken."));
        String imagePath = result.path("imagePath");
        client().get(imagePath).then().statusCode(200).header("Content-Type", startsWith("image/png"))
                .header("X-Content-Type-Options", "nosniff");
        String replacement = image("jpeg");
        question.put("image", replacement);
        var updated = admin().body(question).put(BANK + "/" + id).then().statusCode(200).extract();
        String newPath = updated.path("imagePath");
        assertNotEquals(imagePath, newPath);
        client().get(newPath).then().statusCode(200).header("Content-Type", startsWith("image/jpeg"));
        client().get(imagePath).then().statusCode(200);

        int newId = updated.path("id");
        admin().queryParam("q", "NORDISK").queryParam("categoryId", categoryId)
                .queryParam("difficulty", "HARD").queryParam("hasImage", true).queryParam("active", true)
                .get(BANK).then().statusCode(200).body("matches", equalTo(1)).body("total", equalTo(2))
                .body("rows[0].questionId", equalTo(id));
        admin().body(Map.of("active", false)).patch(BANK + "/" + newId + "/active").then().statusCode(200);
        admin().queryParam("active", false).get(BANK).then().statusCode(200).body("matches", equalTo(1));
        client().get("/questions").then().statusCode(200).body("size()", equalTo(1));
        admin().body(Map.of("active", true)).patch(BANK + "/" + newId + "/active").then().statusCode(200);
        question.put("image", null);
        admin().body(question).put(BANK + "/" + newId).then().statusCode(200).body("imagePath", nullValue());
        admin().queryParam("hasImage", false).get(BANK).then().statusCode(200).body("matches", equalTo(2));
    }

    @Test
    void batchActivationChangesOnlySelectedQuestionsAndPreservesCurrentQuizAndHistory() {
        var questions = IntStream.rangeClosed(1, 5).mapToObj(i -> draft("Masseprøve " + i, "EASY")).toList();
        admin().body(questions).post(IMPORT).then().statusCode(201);
        var settings = Map.of("username", "Gæst", "numberOfQuestions", 5,
                "categoryIds", List.of(categoryId), "difficulties", List.of("EASY"));
        var started = client().body(settings).post("/quizzes").then().statusCode(201).extract();
        int quiz = started.path("sessionId");
        String participant = started.path("participantToken");
        var round = client().header("X-Quiz-Token", participant).get("/quizzes/" + quiz + "/question")
                .then().statusCode(200).extract();
        int currentId = round.path("question.id");
        String correctAnswer = ((String) round.path("question.text")).startsWith("Masseprøve") ? "Oslo" : "København";
        Number answerId = round.path("question.answers.find { it.text == '" + correctAnswer + "' }.id");
        var history = new QuestionHistoryDAO(database);
        history.recordPresentation(new QuestionHistoryDAO.Presentation(quiz, adminId, 1, currentId), Instant.now());

        List<Integer> ids = admin().get(BANK).then().statusCode(200).extract().jsonPath().getList("rows.id", Integer.class);
        int untouched = ids.stream().filter(id -> id != currentId).findFirst().orElseThrow();
        var selected = ids.stream().filter(id -> id != untouched).toList();
        admin().body(Map.of("ids", selected, "active", false)).patch(BANK + "/active").then()
                .statusCode(200).body("updated", equalTo(5));
        admin().queryParam("active", false).get(BANK).then().statusCode(200)
                .body("total", equalTo(6)).body("matches", equalTo(5))
                .body("rows.id", containsInAnyOrder(selected.toArray()));
        admin().queryParam("active", true).get(BANK).then().statusCode(200)
                .body("rows.id", contains(untouched));
        client().get("/questions").then().statusCode(200).body("size()", equalTo(1));
        client().body(settings).post("/quizzes").then().statusCode(400).body("code", equalTo("NOT_ENOUGH_QUESTIONS"));
        client().header("X-Quiz-Token", participant).body(Map.of("answerId", answerId.longValue()))
                .post("/quizzes/" + quiz + "/answer").then().statusCode(200)
                .body("correct", equalTo(true)).body("pointsEarned", allOf(greaterThanOrEqualTo(500), lessThanOrEqualTo(1_000)));
        var entries = history.findForSelection(Set.of(adminId), Set.of((long) currentId));
        assertEquals(1, entries.size());
        assertEquals(1L, entries.getFirst().viewCount());

        admin().body(Map.of("ids", selected, "active", true)).patch(BANK + "/active").then()
                .statusCode(200).body("updated", equalTo(5));
        admin().queryParam("active", false).get(BANK).then().statusCode(200).body("matches", equalTo(0));
        client().body(settings).post("/quizzes").then().statusCode(201);
    }

    @Test
    void batchActivationRejectsInvalidIdsAndRollsBackOnMissingOrReplacedQuestions() {
        int first = admin().get(BANK).then().statusCode(200).extract().path("rows[0].id");
        int second = admin().body(draft("Andet masseprøvespørgsmål", "EASY")).post(BANK)
                .then().statusCode(201).extract().path("id");
        int updated = admin().body(Map.of("direction", "up")).patch(BANK + "/" + second + "/difficulty")
                .then().statusCode(200).extract().path("id");

        for (var invalid : List.of(List.of(), List.of(first, first), List.of(-1), List.of("1"), List.of(1.5),
                IntStream.rangeClosed(1, 101).boxed().toList())) {
            admin().body(Map.of("ids", invalid, "active", false)).patch(BANK + "/active").then().statusCode(400);
        }
        admin().body(Map.of("ids", List.of(first), "active", "false")).patch(BANK + "/active").then().statusCode(400);
        admin().body(Map.of("ids", List.of(first, Long.MAX_VALUE), "active", false)).patch(BANK + "/active")
                .then().statusCode(404);
        admin().body(Map.of("ids", List.of(first, second), "active", false)).patch(BANK + "/active")
                .then().statusCode(409);
        admin().queryParam("active", true).get(BANK).then().statusCode(200)
                .body("rows.id", containsInAnyOrder(first, updated));
        admin().queryParam("active", false).get(BANK).then().statusCode(200).body("matches", equalTo(0));
    }

    @Test
    void filteredActivationUpdatesAllMatchingPagesAndRollsBackWhenTheCountChanges() {
        var questions = IntStream.rangeClosed(1, 125).mapToObj(i -> draft("Filtreret spørgsmål " + i, "HARD")).toList();
        admin().body(questions).post(IMPORT).then().statusCode(201);
        admin().body(draft("Filtreret spørgsmål uden match", "EASY")).post(BANK).then().statusCode(201);
        int originalId = admin().queryParam("difficulty", "HARD").get(BANK).then().statusCode(200)
                .body("matches", equalTo(125)).body("rows.size()", equalTo(25)).extract().path("rows[0].id");
        admin().body(Map.of("direction", "down")).patch(BANK + "/" + originalId + "/difficulty")
                .then().statusCode(200);

        String endpoint = BANK + "/active/filtered";
        admin().queryParam("q", "FILTRERET").queryParam("categoryId", categoryId)
                .queryParam("difficulty", "HARD").queryParam("hasImage", false).queryParam("active", true)
                .body(Map.of("active", false, "expectedCount", 125)).patch(endpoint).then().statusCode(409);
        admin().queryParam("active", false).get(BANK).then().statusCode(200).body("matches", equalTo(0));

        admin().queryParam("q", "FILTRERET").queryParam("categoryId", categoryId)
                .queryParam("difficulty", "HARD").queryParam("hasImage", false).queryParam("active", true)
                .queryParam("page", 2).queryParam("pageSize", 50)
                .body(Map.of("active", false, "expectedCount", 124)).patch(endpoint).then().statusCode(200)
                .body("updated", equalTo(124));
        admin().queryParam("active", true).get(BANK).then().statusCode(200).body("matches", equalTo(3));
        admin().queryParam("active", false).get(BANK).then().statusCode(200).body("matches", equalTo(124));

        admin().queryParam("active", false).body(Map.of("active", true, "expectedCount", 124))
                .patch(endpoint).then().statusCode(200).body("updated", equalTo(124));
        admin().queryParam("active", true).get(BANK).then().statusCode(200).body("matches", equalTo(127));
        admin().body(Map.of("active", false, "expectedCount", 127)).patch(endpoint)
                .then().statusCode(200).body("updated", equalTo(127));
        client().get("/questions").then().statusCode(200).body("size()", equalTo(0));
        admin().body(Map.of("active", true)).patch(endpoint).then().statusCode(400);
    }

    @Test
    void deactivatesAllOneHundredActiveQuestionsInBankOfOneHundredFifty() {
        var questions = IntStream.rangeClosed(1, 149).mapToObj(i -> draft("Bankprøve " + i, "EASY")).toList();
        admin().body(questions).post(IMPORT).then().statusCode(201);
        List<Integer> ids = admin().queryParam("pageSize", 50).get(BANK).then().statusCode(200)
                .extract().jsonPath().getList("rows.id", Integer.class);
        admin().body(Map.of("active", false, "ids", ids)).patch(BANK + "/active").then().statusCode(200);
        admin().queryParam("active", true).get(BANK).then().statusCode(200)
                .body("matches", equalTo(100)).body("total", equalTo(150));

        admin().queryParam("active", true).queryParam("order", "newest").queryParam("pageSize", 25)
                .body(Map.of("active", false, "expectedCount", 100)).patch(BANK + "/active/filtered")
                .then().statusCode(200).body("updated", equalTo(100));
        admin().queryParam("active", true).get(BANK).then().statusCode(200)
                .body("matches", equalTo(0)).body("total", equalTo(150));
        admin().queryParam("active", false).get(BANK).then().statusCode(200).body("matches", equalTo(150));
    }

    @Test
    void previewValidatesCategoriesFieldsAndNormalizedDuplicatesWithoutWriting() {
        var good = draft("Hvad er Norges hovedstad?", "EASY");
        var duplicate = draft(" HVAD   ER NORGES HOVEDSTAD? ", "EASY");
        var unknown = draft("Ukendt kategori", "EASY");
        unknown.remove("categoryId");
        unknown.put("category", "Stavefejl");
        var identicalAnswers = draft("Identiske svar", "VERY_EASY");
        identicalAnswers.put("incorrectAnswers", List.of(" oslo ", "Aarhus", "Aalborg"));

        admin().body(List.of(good, duplicate, unknown, identicalAnswers))
                .post(IMPORT + "/preview").then().statusCode(200)
                .body("status", contains("valid", "duplicate", "invalid", "invalid"))
                .body("[2].message", containsString("Ukendt kategori"))
                .body("[2].unknownCategory", equalTo("Stavefejl"))
                .body("[3].message", containsString("forskellige"));
        admin().body("[{").post(IMPORT + "/preview").then().statusCode(400);
        admin().body("[]").post(IMPORT + "/preview").then().statusCode(400);
        admin().body(List.of(good, unknown)).post(IMPORT).then().statusCode(400);
        admin().body(List.of(good, duplicate)).post(IMPORT).then().statusCode(409);
        admin().get(BANK).then().statusCode(200).body("total", equalTo(1));

        database.inTransaction(em -> em.createNativeMutationQuery("""
                ALTER TABLE question ADD CONSTRAINT test_reject_import CHECK (text <> 'Afvist ved skrivning')
                """).executeUpdate());
        admin().body(List.of(good, draft("Afvist ved skrivning", "HARD"))).post(IMPORT)
                .then().statusCode(500).body("msg", equalTo("Der opstod en uventet serverfejl. Prøv igen senere."));
        admin().get(BANK).then().statusCode(200).body("total", equalTo(1));
    }

    @Test
    void webpPreviewIsPrivateCanBeCorrectedAndIsRemovedAfterCommit() {
        String data = "UklGRkAAAABXRUJQVlA4TDQAAAAvlcAYAA9wiPffIN8lev5DC2wjSYozREb+GeG1i/dITkT/R6KqZVRVVX8HAADmsW31/DkE";
        var image = Map.of("mimeType", "image/webp", "data", data);
        var flag = draft("Hvilket land?", "EASY");
        flag.put("image", image);
        var text = draft("Hvilket land?", "EASY");
        var batch = List.of(flag, text);
        String id = UUID.randomUUID().toString();
        String query = "?importId=" + id;
        var preview = admin().body(batch).post(IMPORT + "/preview" + query).then().statusCode(200)
                .body("status", contains("valid", "valid"))
                .body("[0].thumbnail", startsWith("data:image/jpeg;base64,"))
                .body("[0].draft.image", not(hasKey("data")))
                .body("[1].thumbnail", nullValue()).extract().jsonPath();
        assertEquals(0, imageCount());
        String path = IMPORT + "/" + id + "/images/" + preview.getString("[0].draft.image.ref");
        byte[] expected = Base64.getDecoder().decode(data);
        assertArrayEquals(expected, admin().get(path).then().statusCode(200)
                .header("Content-Type", startsWith("image/webp")).header("Cache-Control", "no-store")
                .extract().asByteArray());
        client().get(path).then().statusCode(401);
        client(userToken).get(path).then().statusCode(403);
        database.inTransaction(em -> em.createNativeMutationQuery("UPDATE app_users SET role = 'ADMIN'").executeUpdate());
        client(userToken).get(path).then().statusCode(400);
        client(userToken).delete(IMPORT + "/" + id).then().statusCode(204);

        Map<String, Object> edited = preview.getMap("[0].draft");
        edited.put("difficulty", "HARD");
        var selection = List.of(edited, text);
        client(userToken).body(selection).post(IMPORT + query).then().statusCode(400);
        admin().body(selection).post(IMPORT + "/preview" + query + "&recheck=true").then().statusCode(200)
                .body("status", contains("valid", "valid")).body("[0].draft.difficulty", equalTo("HARD"));
        admin().body(List.of(edited, edited)).post(IMPORT + query).then().statusCode(409);
        assertEquals(0, imageCount());
        admin().get(path).then().statusCode(200);
        admin().body(selection).post(IMPORT + query).then().statusCode(201).body("imported", equalTo(2));
        admin().get(path).then().statusCode(400);
        admin().body(selection).post(IMPORT + query).then().statusCode(400);
        String stored = admin().queryParam("hasImage", true).get(BANK).then().statusCode(200)
                .body("rows[0].difficulty", equalTo("HARD")).extract().path("rows[0].imagePath");
        assertArrayEquals(expected, client().get(stored).then().statusCode(200)
                .header("Content-Type", startsWith("image/webp")).extract().asByteArray());
        admin().body(batch).post(IMPORT).then().statusCode(409);
        assertEquals(1, imageCount());
    }

    @Test
    void invalidImagesRemainInvalidAfterCorrectionsAndCancelRemovesPreview() throws Exception {
        var bad = draft("Dårligt billede", "HARD");
        bad.put("image", Map.of("mimeType", "image/webp", "data", "%%%"));
        var good = draft("Godt billede", "EASY");
        good.put("image", image("png"));
        String id = UUID.randomUUID().toString();
        String query = "?importId=" + id;
        var preview = admin().body(List.of(good, bad)).post(IMPORT + "/preview" + query).then().statusCode(200)
                .body("status", contains("valid", "invalid")).body("[1].message", containsString("Base64"))
                .body("[1].thumbnail", nullValue()).extract().jsonPath();
        String path = IMPORT + "/" + id + "/images/" + preview.getString("[0].draft.image.ref");
        var edited = preview.getList("draft");
        admin().body(edited).post(IMPORT + "/preview" + query + "&recheck=true").then().statusCode(200)
                .body("status", contains("valid", "invalid"));
        admin().body(edited).post(IMPORT + query).then().statusCode(400);
        assertEquals(0, imageCount());
        admin().get(path).then().statusCode(200);
        admin().delete(IMPORT + "/" + id).then().statusCode(204);
        admin().get(path).then().statusCode(400);
        admin().body(edited).post(IMPORT + query).then().statusCode(400);
        assertEquals(0, imageCount());
    }

    @Test
    void duplicatesUseBothTextAndImageIncludingManualAndInactiveQuestions() throws Exception {
        var plain = draft("Hvilken by?", "HARD");
        var first = draft("Hvilken by?", "HARD");
        first.put("image", image("png"));
        var second = draft("Hvilken by?", "HARD");
        second.put("image", image("jpeg"));
        var otherText = draft("En anden tekst?", "HARD");
        otherText.put("image", first.get("image"));
        var duplicate = draft(" HVILKEN   BY? ", "EASY");
        duplicate.put("image", Map.of("mimeType", "image/png", "data", image("png").split(",")[1]));
        var batch = List.of(plain, first, second, otherText, duplicate);
        admin().body(batch).post(IMPORT + "/preview").then().statusCode(200)
                .body("status", contains("valid", "valid", "valid", "valid", "duplicate"));
        admin().body(batch).post(IMPORT).then().statusCode(409);
        assertEquals(0, imageCount());
        int id = admin().body(first).post(BANK).then().statusCode(201).extract().path("id");
        admin().body(Map.of("active", false)).patch(BANK + "/" + id + "/active").then().statusCode(200);
        admin().body(batch).post(IMPORT + "/preview").then().statusCode(200)
                .body("status", contains("valid", "duplicate", "valid", "valid", "duplicate"));
        var remaining = List.of(plain, second, otherText);
        admin().body(remaining).post(IMPORT).then().statusCode(201).body("imported", equalTo(3));
        admin().body(remaining).post(IMPORT).then().statusCode(409);
        admin().body(batch).post(IMPORT + "/preview").then().statusCode(200)
                .body("status", everyItem(equalTo("duplicate")));
        assertEquals(3, imageCount());

        var edit = draft("Hvilken by?", "EASY");
        int newId = admin().body(edit).put(BANK + "/" + id).then().statusCode(200)
                .body("imagePath", notNullValue()).extract().path("id");
        edit.put("image", null);
        admin().body(edit).put(BANK + "/" + newId).then().statusCode(409);
        admin().body(second).put(BANK + "/" + newId).then().statusCode(409);
        assertEquals(3, imageCount());
    }

    private long imageCount() {
        return database.fromSession(em -> em.createQuery("SELECT count(i) FROM QuestionImage i", Long.class)
                .getSingleResult());
    }

    @Test
    void imports500InOneTransactionAndPagesInCreationOrder() {
        var batch = IntStream.rangeClosed(1, 500).mapToObj(index -> draft("Testspørgsmål " + index, "VERY_HARD")).toList();
        admin().body(batch).post(IMPORT + "/preview").then().statusCode(200)
                .body("size()", equalTo(500)).body("status", everyItem(equalTo("valid")));
        admin().body(batch).post(IMPORT).then().statusCode(201).body("imported", equalTo(500));
        admin().body(batch).post(IMPORT).then().statusCode(409);
        admin().queryParam("difficulty", "VERY_HARD").queryParam("pageSize", 100).queryParam("page", 2)
                .queryParam("order", "oldest").get(BANK).then().statusCode(200)
                .body("total", equalTo(501)).body("matches", equalTo(500))
                .body("rows.size()", equalTo(100)).body("rows[0].question", equalTo("Testspørgsmål 101"));
        admin().queryParam("pageSize", 50).get(BANK).then().statusCode(200).body("rows.size()", equalTo(50));
        admin().queryParam("pageSize", 26).get(BANK).then().statusCode(400);
    }

    @Test
    void simultaneousImportsCanOnlyInsertOnce() {
        var questions = List.of(draft("Samtidig import", "MEDIUM"));
        var first = CompletableFuture.supplyAsync(() -> admin().body(questions).post(IMPORT).statusCode());
        var second = CompletableFuture.supplyAsync(() -> admin().body(questions).post(IMPORT).statusCode());
        assertEquals(List.of(201, 409), java.util.stream.Stream.of(first.join(), second.join()).sorted().toList());
        admin().get(BANK).then().statusCode(200).body("total", equalTo(2));
    }

    @Test
    void administrativeEditKeepsCurrentGameFacitAnswerIdPointsAndHistory() {
        var batch = IntStream.range(1, 6).mapToObj(i -> draft("Quizrække " + i, "EASY")).toList();
        admin().body(batch).post(IMPORT).then().statusCode(201);
        var started = client().body(Map.of("username", "Gæst", "numberOfQuestions", 5,
                        "categoryIds", List.of(categoryId), "difficulties", List.of("EASY")))
                .post("/quizzes").then().statusCode(201).extract();
        int quiz = started.path("sessionId");
        String participant = started.path("participantToken");
        var round = client().header("X-Quiz-Token", participant).get("/quizzes/" + quiz + "/question")
                .then().statusCode(200).extract();
        int id = round.path("question.id");
        String originalText = round.path("question.text");
        String originalCorrectAnswer = originalText.startsWith("Quizrække") ? "Oslo" : "København";
        Number answerId = round.path("question.answers.find { it.text == '" + originalCorrectAnswer + "' }.id");

        var replacement = draft("Et nyt spørgsmål til næste spil", "HARD");
        replacement.put("correctAnswer", "Helsinki");
        int replacementId = admin().body(replacement).put(BANK + "/" + id).then().statusCode(200)
                .body("questionId", equalTo(id)).extract().path("id");
        int higherId = admin().body(Map.of("direction", "up")).patch(BANK + "/" + replacementId + "/difficulty")
                .then().statusCode(200).body("difficulty", equalTo("VERY_HARD")).extract().path("id");
        admin().body(Map.of("direction", "up")).patch(BANK + "/" + higherId + "/difficulty")
                .then().statusCode(200).body("id", equalTo(higherId));
        admin().body(Map.of("direction", "down")).patch(BANK + "/" + replacementId + "/difficulty")
                .then().statusCode(409);
        client().header("X-Quiz-Token", participant).body(Map.of("answerId", answerId.longValue()))
                .post("/quizzes/" + quiz + "/answer").then().statusCode(200)
                .body("correct", equalTo(true)).body("pointsEarned", allOf(greaterThanOrEqualTo(500), lessThanOrEqualTo(1_000)));

        var history = new QuestionHistoryDAO(database);
        history.recordPresentation(new QuestionHistoryDAO.Presentation(quiz, adminId, 1, higherId), Instant.now());
        var entries = history.findForSelection(Set.of(adminId), Set.of((long) id));
        assertEquals(1, entries.size());
        assertEquals((long) id, entries.getFirst().questionId());
    }

    @Test
    void pagesTenThousandQuestionsWithoutReturningTheBank() {
        database.inTransaction(em -> em.createNativeMutationQuery("""
                INSERT INTO question (text, category_id, difficulty)
                SELECT concat('Sideprøve ', n), :category, 'MEDIUM' FROM generate_series(1, 10000) n
                """).setParameter("category", categoryId).executeUpdate());
        admin().queryParam("page", 400).queryParam("q", "SIDEPRØVE")
                .get(BANK).then().statusCode(200).body("matches", equalTo(10_000))
                .body("total", equalTo(10_001)).body("rows.size()", equalTo(25));
    }

    private Map<String, Object> draft(String text, String difficulty) {
        return new HashMap<>(Map.of("categoryId", categoryId, "difficulty", difficulty, "question", text,
                "correctAnswer", "Oslo", "incorrectAnswers", List.of("Madrid", "Bergen", "Rom")));
    }

    private static String image(String format) throws Exception {
        var raw = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), format, raw));
        return "data:image/" + format + ";base64," + Base64.getEncoder().encodeToString(raw.toByteArray());
    }

    private RequestSpecification client() {
        return given().baseUri("http://localhost").port(app.port()).contentType("application/json; charset=UTF-8");
    }

    private RequestSpecification client(String token) {
        return client().header("Authorization", "Bearer " + token);
    }

    private RequestSpecification admin() {
        return client(adminToken);
    }
}
