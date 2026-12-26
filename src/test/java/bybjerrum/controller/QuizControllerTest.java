
package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.entity.*;
import bybjerrum.security.TokenService;
import io.javalin.Javalin;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class QuizControllerTest {

    private static final String TOKEN_HEADER = "X-Quiz-Token";
    private record QuizAccess(int sessionId, String participantToken) {
        String path(String action) {
            return "/quizzes/" + sessionId + "/" + action;
        }
    }

    private Javalin app;

    @BeforeEach
    void setUp() {

        EntityManagerFactory emf =
                HibernateConfig.getEntityManagerFactoryForTest();

        CategoryDAO categoryDAO = new CategoryDAO(emf);
        QuestionDAO questionDAO = new QuestionDAO(emf);


        Category category =
                categoryDAO.create(new Category("Geografi"));

        for (int i = 1; i <= 5; i++) {
            Question question = new Question(
                    "Testspørgsmål " + i,
                    Difficulty.EASY,
                    category,
                    new ArrayList<>()
            );

            question.getAnswers().add(
                    new Answer("Korrekt", true, question));
            question.getAnswers().add(
                    new Answer("Forkert 1", false, question));
            question.getAnswers().add(
                    new Answer("Forkert 2", false, question));
            question.getAnswers().add(
                    new Answer("Forkert 3", false, question));

            questionDAO.create(question);
        }


        app = new ApplicationConfig()
                .createApp(emf, new TokenService("test-secret"), Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), false)
                .start(0);
    }

    @AfterEach
    void tearDown() {

        try {
            if (app != null) {
                app.stop();
            }
        } finally {
            HibernateConfig.shutdownTestEmf();
        }
    }

    @Test
    void categoryApiIsAvailableWithoutTheEmbeddedBrowserClient() {
        given().port(app.port()).header("Origin", "http://localhost:5173")
                .get("/categories").then().statusCode(200)
                .header("Access-Control-Allow-Origin", "http://localhost:5173")
                .body("name", hasItem("Geografi"));

        for (String path : List.of("/", "/index.html", "/style.css", "/script.js")) {
            given().port(app.port()).get(path).then().statusCode(404);
        }
    }

    @Test
    void inactiveCategoriesAreExcludedFromNewQuizzesAndCataloguesButPreserveExistingQuestions() {
        var emf = HibernateConfig.getEntityManagerFactoryForTest();
        var category = new CategoryDAO(emf).create(new Category("Historie"));
        var questions = new QuestionDAO(emf);
        for (int i = 1; i <= 5; i++) {
            Question question = new Question("Historiespørgsmål " + i, Difficulty.EASY, category, new ArrayList<>());
            question.getAnswers().add(new Answer("Korrekt", true, question));
            question.getAnswers().add(new Answer("Forkert", false, question));
            questions.create(question);
        }

        var categorySettings = Map.of("username", "Testspiller", "numberOfQuestions", 5,
                "categoryIds", List.of(category.getId()));
        var existing = given().port(app.port()).contentType(ContentType.JSON).body(categorySettings)
                .post("/quizzes").then().statusCode(201)
                .body("round.question.categoryIconKey", equalTo("history")).extract().jsonPath();
        var access = new QuizAccess(existing.getInt("sessionId"), existing.getString("participantToken"));

        var database = emf.unwrap(SessionFactory.class);
        database.inTransaction(em -> {
            var stored = em.find(Category.class, category.getId());
            stored.setName("Verdenshistorie");
            stored.setActive(false);
        });
        given().port(app.port()).get("/categories").then().statusCode(200)
                .body("name", not(hasItem("Verdenshistorie")))
                .body("iconKey", contains("geography"));
        given().port(app.port()).get("/questions").then().statusCode(200)
                .body("size()", equalTo(5)).body("category", everyItem(equalTo("Geografi")))
                .body("categoryIconKey", everyItem(equalTo("geography")));
        for (String route : List.of("/quizzes", "/quizzes/rooms")) {
            given().port(app.port()).contentType(ContentType.JSON).body(categorySettings)
                    .post(route).then().statusCode(400);
            given().port(app.port()).contentType(ContentType.JSON)
                    .body(Map.of("username", "Testspiller", "numberOfQuestions", 10, "difficulties", List.of("EASY")))
                    .post(route).then().statusCode(400).body("code", equalTo("NOT_ENOUGH_QUESTIONS"));
        }
        given().port(app.port()).contentType(ContentType.JSON)
                .body(Map.of("username", "Testspiller", "numberOfQuestions", 5, "difficulties", List.of("EASY")))
                .post("/quizzes").then().statusCode(201).body("round.question.category", equalTo("Geografi"));

        quizRequest(access).get(access.path("question")).then().statusCode(200)
                .body("question.category", equalTo("Verdenshistorie"))
                .body("question.categoryIconKey", equalTo("history"));

        database.inTransaction(em -> em.find(Category.class, category.getId()).setActive(true));
        given().port(app.port()).get("/categories").then().statusCode(200)
                .body("find { it.name == 'Verdenshistorie' }.iconKey", equalTo("history"));
        given().port(app.port()).get("/questions").then().statusCode(200)
                .body("size()", equalTo(10)).body("findAll { it.category == 'Verdenshistorie' }.categoryIconKey", everyItem(equalTo("history")));
        given().port(app.port()).contentType(ContentType.JSON).body(categorySettings)
                .post("/quizzes").then().statusCode(201).body("round.question.categoryIconKey", equalTo("history"));
    }

    @Test
    void testStartQuizEndpoint() {

        Map<String, Object> request = Map.of(
                "username", "Testspiller",
                "numberOfQuestions", 5,
                "difficulties", List.of("EASY")
        );

        given()
                .port(app.port())
                .contentType(ContentType.JSON)
                .body(request)
                .when()
                .post("/quizzes")
                .then()
                .statusCode(201)
                .header("Cache-Control", equalTo("no-store"))
                .body("sessionId", greaterThan(0))
                .body("participantToken", not(emptyOrNullString()))
                .body("round.progress.current", equalTo(1))
                .body("round.progress.total", equalTo(5))
                .body("round.question.answers.size()", equalTo(4))
                .body("round.question.answers[0].correct", nullValue())
                .body("round.question.answers[0].isCorrect", nullValue());
    }

    @Test
    void testGetCurrentQuestionEndpoint() {

        QuizAccess quiz = startQuiz("/quizzes");

        quizRequest(quiz)
                .when()
                .get(quiz.path("question"))
                .then()

                .statusCode(200)

                .body("question.text", notNullValue())
                .body("question.difficulty", equalTo("EASY"))
                .body("progress.current", equalTo(1))
                .body("progress.total", equalTo(5))

                .body("question.answers.size()", equalTo(4))

                .body("participantToken", nullValue())
                .body("question.answers[0].correct", nullValue())
                .body("question.answers[0].isCorrect", nullValue());
    }

    @Test
    void testAnswerFeedbackEndpoint() {

        QuizAccess quiz = startQuiz("/quizzes");

        var question = quizRequest(quiz)
                .when()
                .get(quiz.path("question"))
                .then()
                .statusCode(200)
                .extract()
                .jsonPath();


        Long answerId = question.getList(
                "question.answers.id", Long.class
        ).stream().findFirst().orElseThrow();

        var response = quizRequest(quiz)
                .header("Origin", "http://localhost:" + app.port())
                .contentType(ContentType.JSON)
                .body(Map.of("answerId", answerId))
                .when()
                .post(quiz.path("answer"))
                .then()
                .statusCode(200)
                .header("Access-Control-Allow-Origin", nullValue())
                .body("correctAnswer", equalTo("Korrekt"))
                .body("finished", equalTo(false))
                .body("maxScore", nullValue())
                .extract()
                .jsonPath();

        boolean correct = response.getBoolean("correct");
        int pointsEarned = response.getInt("pointsEarned");
        int totalScore = response.getInt("totalScore");

        assertEquals(correct ? 1_000 : 0, pointsEarned);
        assertEquals(pointsEarned, totalScore);
    }

    @Test
    void testCompleteQuizThroughRestApi() {

        QuizAccess quiz = startQuiz("/quizzes");

        for (int i = 0; i < 5; i++) {

            Long answerId = quizRequest(quiz)
                    .when()
                    .get(quiz.path("question"))
                    .then()
                    .statusCode(200)
                    .body("progress.current", equalTo(i + 1))
                    .body("progress.total", equalTo(5))
                    .extract()
                    .jsonPath()
                    .getLong("question.answers[0].id");

            quizRequest(quiz)
                    .contentType(ContentType.JSON)
                    .body(Map.of("answerId", answerId))
                    .when()
                    .post(quiz.path("answer"))
                    .then()
                    .statusCode(200)
                    .body("finished", equalTo(i == 4))
                    .body("maxScore", i == 4 ? equalTo(5_000) : nullValue());
        }

        quizRequest(quiz)
                .when()
                .get(quiz.path("status"))
                .then()
                .statusCode(200)
                .body("answeredQuestions", equalTo(5))
                .body("totalQuestions", equalTo(5))
                .body("finished", equalTo(true));
    }

    @Test
    void testInvalidQuizSettings() {

        given()
                .port(app.port())
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "username", "",
                        "numberOfQuestions", 5,
                        "difficulties", List.of("EASY")
                ))
                .when()
                .post("/quizzes")
                .then()
                .statusCode(400)
                .body("msg", equalTo("Username is required"));

        given()
                .port(app.port())
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "username", "Testspiller",
                        "numberOfQuestions", -5,
                        "difficulties", List.of("EASY")
                ))
                .when()
                .post("/quizzes")
                .then()
                .statusCode(400)
                .body("msg", equalTo(
                        "Number of questions must be 5, 10, 15, 20, 30 or 50"
                ));
    }

    @Test
    void testInvalidAnswerId() {

        QuizAccess quiz = startQuiz("/quizzes");

        quizRequest(quiz)
                .contentType(ContentType.JSON)
                .body(Map.of("answerId", -1))
                .when()
                .post(quiz.path("answer"))
                .then()
                .statusCode(400)
                .body("msg", equalTo("Invalid answer ID"));

        quizRequest(quiz)
                .when()
                .get(quiz.path("status"))
                .then()
                .statusCode(200)
                .body("answeredQuestions", equalTo(0))
                .body("score", equalTo(0));
    }

    @Test
    void singleplayerDeniesMissingInvalidAndForeignTokensWithoutChangingTheGame() {
        QuizAccess quiz = startQuiz("/quizzes");
        QuizAccess otherQuiz = startQuiz("/quizzes");
        var originalQuestion = quizRequest(quiz).get(quiz.path("question"))
                .then().statusCode(200).extract().jsonPath();
        long correctAnswer = originalQuestion.getLong("question.answers.find { it.text == 'Korrekt' }.id");

        for (String token : new String[]{null, "invalid-participant", otherQuiz.participantToken()}) {
            requestWithToken(token).get(quiz.path("question")).then().statusCode(403);
            requestWithToken(token).get(quiz.path("status")).then().statusCode(403);
            requestWithToken(token).contentType(ContentType.JSON)
                    .body(Map.of("answerId", correctAnswer)).post(quiz.path("answer")).then().statusCode(403);
        }

        quizRequest(quiz).get(quiz.path("question")).then().statusCode(200)
                .body("question.id", equalTo(originalQuestion.getInt("question.id")));
        quizRequest(quiz).get(quiz.path("status")).then().statusCode(200)
                .body("answeredQuestions", equalTo(0)).body("score", equalTo(0)).body("finished", equalTo(false));
        quizRequest(quiz).contentType(ContentType.JSON)
                .body(Map.of("answerId", correctAnswer)).post(quiz.path("answer")).then().statusCode(200)
                .body("totalScore", equalTo(1_000));
    }

    @Test
    void onlyMembersCanReadTheRoomListAndSingleplayerRoutesRejectRoomTokens() {
        QuizAccess room = startQuiz("/quizzes/rooms");
        QuizAccess otherRoom = startQuiz("/quizzes/rooms");
        QuizAccess singleplayer = startQuiz("/quizzes");
        String participants = "/quizzes/rooms/" + room.sessionId() + "/participants";

        for (String token : new String[]{null, "invalid-participant", otherRoom.participantToken()}) {
            requestWithToken(token).get(participants).then().statusCode(403);
        }

        quizRequest(room).get(participants).then().statusCode(200)
                .header("Cache-Control", equalTo("no-store")).body("", empty());
        quizRequest(singleplayer).get("/quizzes/rooms/" + singleplayer.sessionId() + "/participants")
                .then().statusCode(404);
        quizRequest(room).get(room.path("question")).then().statusCode(404);
        quizRequest(room).get(room.path("status")).then().statusCode(404);
        quizRequest(room).contentType(ContentType.JSON).body(Map.of("answerId", 1))
                .post(room.path("answer")).then().statusCode(404);
    }

    private RequestSpecification quizRequest(QuizAccess quiz) {
        return requestWithToken(quiz.participantToken());
    }

    private RequestSpecification requestWithToken(String token) {
        RequestSpecification request = given().port(app.port());
        return token == null ? request : request.header(TOKEN_HEADER, token);
    }

    private QuizAccess startQuiz(String path) {
        var response = given()
                .port(app.port())
                .contentType(ContentType.JSON)
                .body(Map.of(
                        "username", "Testspiller",
                        "numberOfQuestions", 5,
                        "difficulties", List.of("EASY")
                ))
                .when()
                .post(path)
                .then()
                .statusCode(201)
                .extract()
                .jsonPath();
        return new QuizAccess(response.getInt("sessionId"), response.getString("participantToken"));
    }

}
