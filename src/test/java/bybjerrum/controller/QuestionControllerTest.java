
package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.dto.ProviderQuestionDTO;
import bybjerrum.entity.Answer;
import bybjerrum.entity.Category;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.provider.QuestionProvider;
import bybjerrum.security.TokenService;
import bybjerrum.security.AuthSessions;
import bybjerrum.dao.UserDAO;
import bybjerrum.entity.User;
import jakarta.persistence.EntityManager;
import io.javalin.Javalin;
import io.restassured.http.ContentType;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.Clock;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

class QuestionControllerTest {

    private Javalin app;
    private String adminToken;
    private String userToken;

    @BeforeEach
    void setUp() {

        EntityManagerFactory emf =
                HibernateConfig.getEntityManagerFactoryForTest();

        CategoryDAO categoryDAO = new CategoryDAO(emf);
        QuestionDAO questionDAO = new QuestionDAO(emf);

        UserDAO userDAO = new UserDAO(emf);

        User admin = userDAO.createUser("admin@example.test", "Admin", "testpassword");
        User user = userDAO.createUser("regular@example.test", "Spiller", "testpassword");

        try (EntityManager em = emf.createEntityManager()) {
            em.getTransaction().begin();

            em.createNativeQuery(
                            "UPDATE app_users SET role = 'ADMIN' WHERE id = :id")
                    .setParameter("id", admin.getId())
                    .executeUpdate();

            em.getTransaction().commit();
        }

        TokenService tokenService = new TokenService("test-secret");

        var sessions = new AuthSessions(emf, tokenService, Clock.systemUTC());
        adminToken = sessions.start(admin).accessToken();
        userToken = sessions.start(user).accessToken();

        Category category =
                categoryDAO.create(new Category("Geografi"));

        Question question = new Question(
                "Hvad er Danmarks hovedstad?",
                Difficulty.EASY,
                category,
                new ArrayList<>()
        );

        question.getAnswers().add(
                new Answer("København", true, question));
        question.getAnswers().add(
                new Answer("Aarhus", false, question));
        question.getAnswers().add(
                new Answer("Odense", false, question));
        question.getAnswers().add(
                new Answer("Aalborg", false, question));

        questionDAO.create(question);

        QuestionProvider testProvider = () -> List.of(
                new ProviderQuestionDTO(
                        "Hvad er Norges hovedstad?",
                        "easy",
                        "Geografi",
                        List.of(
                                "Bergen",
                                "Trondheim",
                                "Stavanger",
                                "Oslo"
                        ),
                        List.of("Oslo")
                )
        );

        app = new ApplicationConfig()
                .createApp(emf, testProvider, tokenService)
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
    void getAllQuestionsReturnsQuestionWithAnswers() {

        given()
                .baseUri("http://localhost")
                .port(app.port())
                .when()
                .get("/questions")
                .then()
                .statusCode(200)
                .contentType(ContentType.JSON)
                .body("size()", equalTo(1))
                .body("[0].text",
                        equalTo("Hvad er Danmarks hovedstad?"))
                .body("[0].difficulty", equalTo("EASY"))
                .body("[0].category", equalTo("Geografi"))
                .body("[0].answers.text", containsInAnyOrder(
                        "København",
                        "Aarhus",
                        "Odense",
                        "Aalborg"))
                .body("[0].answers",
                        everyItem(not(hasKey("correct"))))
                .body("[0].answers",
                        everyItem(not(hasKey("isCorrect"))));
    }

    @Test
    void importQuestionsSavesQuestionWithAnswers() {

        given()
                .baseUri("http://localhost")
                .port(app.port())
                .header("Authorization", "Bearer " + adminToken)
                .when()
                .post("/questions/import")
                .then()
                .statusCode(201);

        given()
                .baseUri("http://localhost")
                .port(app.port())
                .when()
                .get("/questions")
                .then()
                .statusCode(200)
                .body("size()", equalTo(2))
                .body("find { it.text == 'Hvad er Norges hovedstad?' }.category",
                        equalTo("Geografi"))
                .body("find { it.text == 'Hvad er Norges hovedstad?' }.difficulty",
                        equalTo("EASY"))
                .body("find { it.text == 'Hvad er Norges hovedstad?' }.answers.text",
                        containsInAnyOrder(
                                "Oslo",
                                "Bergen",
                                "Trondheim",
                                "Stavanger"))
                .body("find { it.text == 'Hvad er Norges hovedstad?' }.answers.id",
                        everyItem(greaterThanOrEqualTo(1L << 52)));
    }

    @Test
    void importQuestionsDoesNotCreateDuplicates() {

        for (int i = 0; i < 2; i++) {
            given()
                    .baseUri("http://localhost")
                    .port(app.port())
                    .header("Authorization", "Bearer " + adminToken)
                    .when()
                    .post("/questions/import")
                    .then()
                    .statusCode(201);
        }

        given()
                .baseUri("http://localhost")
                .port(app.port())
                .when()
                .get("/questions")
                .then()
                .statusCode(200)
                .body("size()", equalTo(2))
                .body("findAll { it.text == 'Hvad er Norges hovedstad?' }.size()",
                        equalTo(1));
    }

    @Test
    void importQuestionsWithoutTokenReturns401() {
        given()
                .port(app.port())
                .when()
                .post("/questions/import")
                .then()
                .statusCode(401);
    }

    @Test
    void importQuestionsAsRegularUserReturns403() {
        given()
                .baseUri("http://localhost")
                .port(app.port())
                .header("Authorization", "Bearer " + userToken)
                .when()
                .post("/questions/import")
                .then()
                .statusCode(403);
    }

    @Test
    void importQuestionsWithInvalidTokenReturns401() {
        given()
                .baseUri("http://localhost")
                .port(app.port())
                .header("Authorization", "Bearer invalid-token")
                .when()
                .post("/questions/import")
                .then()
                .statusCode(401);
    }

    @Test
    void importQuestionsWithNonExistingUserReturns401() {
        String token = new TokenService("test-secret")
                .generateToken(Long.MAX_VALUE, UUID.randomUUID());

        given()
                .baseUri("http://localhost")
                .port(app.port())
                .header("Authorization", "Bearer " + token)
                .when()
                .post("/questions/import")
                .then()
                .statusCode(401);
    }

    @Test
    void registerCannotGrantAdminRole() {
        String token = given()
                .baseUri("http://localhost")
                .port(app.port())
                .contentType(ContentType.JSON)
                .header("X-BornQuiz-Auth", "1")
                .body(Map.of(
                        "email", "newuser@example.test",
                        "displayName", "Ny spiller",
                        "password", "testpassword",
                        "passwordConfirmation", "testpassword"
                ))
                .when()
                .post("/auth/register")
                .then()
                .statusCode(201).extract().path("token");

        given().baseUri("http://localhost").port(app.port())
                .header("Authorization", "Bearer " + token)
                .post("/questions/import").then().statusCode(403);
    }


}
