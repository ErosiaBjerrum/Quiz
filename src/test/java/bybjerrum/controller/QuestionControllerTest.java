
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
                BANK + "/1", "PUT", BANK + "/1/difficulty", "PATCH", BANK + "/1/active", "PATCH");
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
                .body("correct", equalTo(true)).body("pointsEarned", equalTo(2));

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
