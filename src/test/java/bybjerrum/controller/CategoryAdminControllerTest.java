package bybjerrum.controller;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;
import bybjerrum.dao.UserDAO;
import bybjerrum.entity.Category;
import bybjerrum.entity.CategoryIcon;
import bybjerrum.entity.Difficulty;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizSession;
import bybjerrum.security.AuthSessions;
import bybjerrum.security.TokenService;
import io.javalin.Javalin;
import io.restassured.specification.RequestSpecification;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

class CategoryAdminControllerTest {
    private static final String CATEGORIES = "/admin/categories";
    private static final String ICONS = "/admin/category-icons";
    private static final TokenService TOKENS = new TokenService("test-secret");

    private Javalin app;
    private SessionFactory database;
    private String adminToken;
    private String userToken;

    @BeforeEach
    void setUp() {
        var emf = HibernateConfig.getEntityManagerFactoryForTest();
        database = emf.unwrap(SessionFactory.class);
        var users = new UserDAO(emf);
        var admin = users.createUser("category-admin@example.test", "Admin", "testpassword");
        var user = users.createUser("category-user@example.test", "Spiller", "testpassword");
        database.inTransaction(em -> em.createNativeMutationQuery("UPDATE app_users SET role = 'ADMIN' WHERE id = :id")
                .setParameter("id", admin.getId()).executeUpdate());
        var sessions = new AuthSessions(emf, TOKENS, Clock.systemUTC());
        adminToken = sessions.start(admin).accessToken();
        userToken = sessions.start(user).accessToken();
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
    void categoryAndIconAdministrationRequireCurrentAdminRole() {
        for (String token : new String[]{null, userToken}) {
            int status = token == null ? 401 : 403;
            client(token).get(CATEGORIES + "/overview").then().statusCode(status);
            client(token).put(CATEGORIES + "/1").then().statusCode(status);
            client(token).delete(CATEGORIES + "/1").then().statusCode(status);
            client(token).get(ICONS).then().statusCode(status);
            client(token).post(ICONS).then().statusCode(status);
        }
    }

    @Test
    void createsAndUpdatesCategoriesWithStableIconsAndUniqueNames() {
        int geography = admin().body(Map.of("name", " Geografi ")).post(CATEGORIES).then().statusCode(201)
                .body("name", equalTo("Geografi")).body("iconKey", equalTo("geography"))
                .body("active", equalTo(true)).extract().path("id");
        int other = admin().body(Map.of("name", "Andet", "active", false, "iconKey", "science"))
                .post(CATEGORIES).then().statusCode(201).body("active", equalTo(false)).extract().path("id");
        admin().body(Map.of("name", "  geografi ", "active", true, "iconKey", "default"))
                .put(CATEGORIES + "/" + other).then().statusCode(409).body("details.code", equalTo("DUPLICATE_CATEGORY"));
        admin().body(Map.of("name", " ", "active", true, "iconKey", "default"))
                .put(CATEGORIES + "/" + other).then().statusCode(400);
        admin().body(Map.of("name", "Andet", "active", true, "iconKey", UUID.randomUUID().toString()))
                .put(CATEGORIES + "/" + other).then().statusCode(400);
        admin().body(Map.of("name", "Verdenshistorie", "active", false, "iconKey", "geography"))
                .put(CATEGORIES + "/" + geography).then().statusCode(200)
                .body("name", equalTo("Verdenshistorie")).body("iconKey", equalTo("geography"));
        admin().get(CATEGORIES).then().statusCode(200).body("name", hasItems("Andet", "Verdenshistorie"));
        admin().get(CATEGORIES + "/overview").then().statusCode(200).body("questionCount", everyItem(equalTo(0)))
                .body("canDelete", everyItem(equalTo(true))).body("active", everyItem(equalTo(false)));
        admin().delete(CATEGORIES + "/" + other).then().statusCode(204);
        admin().get(CATEGORIES).then().statusCode(200).body("name", contains("Verdenshistorie"));
    }

    @Test
    void countsCurrentQuestionsAndProtectsAllHistoricalReferencesFromDeletion() {
        int[] ids = database.fromTransaction(em -> {
            var populated = new Category("Spørgsmål");
            var historical = new Category("Tidligere spørgsmål");
            var quizCategory = new Category("Tidligere quiz");
            var filtered = new Category("Tidligere filter");
            for (var category : new Category[]{populated, historical, quizCategory, filtered}) em.persist(category);
            em.persist(new Question("Aktiv", Difficulty.EASY, populated, new ArrayList<>()));
            var inactive = new Question("Inaktiv", Difficulty.HARD, populated, new ArrayList<>());
            inactive.setActive(false);
            em.persist(inactive);
            var replaced = new Question("Historisk", Difficulty.MEDIUM, historical, new ArrayList<>());
            replaced.setReplaced(true);
            em.persist(replaced);
            var quiz = new QuizSession(1, Difficulty.EASY, quizCategory);
            quiz.getCategoryFilters().add(filtered);
            em.persist(quiz);
            return new int[]{populated.getId().intValue(), historical.getId().intValue(),
                    quizCategory.getId().intValue(), filtered.getId().intValue()};
        });
        admin().get(CATEGORIES + "/overview").then().statusCode(200)
                .body("find { it.name == 'Spørgsmål' }.questionCount", equalTo(2))
                .body("findAll { it.name != 'Spørgsmål' }.questionCount", everyItem(equalTo(0)))
                .body("canDelete", everyItem(equalTo(false)));
        for (int id : ids) admin().delete(CATEGORIES + "/" + id).then().statusCode(409);
        admin().body(Map.of("name", "Spørgsmål", "active", false, "iconKey", "default"))
                .put(CATEGORIES + "/" + ids[0]).then().statusCode(200);
        admin().get(CATEGORIES + "/overview").then().statusCode(200)
                .body("find { it.name == 'Spørgsmål' }.questionCount", equalTo(2));
    }

    @Test
    void uploadedIconsAreValidatedPersistedReusedAndServedWithTransparency() throws Exception {
        admin().contentType("image/png").queryParam("name", "broken.png").body(new byte[]{1, 2, 3})
                .post(ICONS).then().statusCode(400);
        admin().contentType("image/svg+xml").queryParam("name", "invalid.svg").body("<svg/>")
                .post(ICONS).then().statusCode(400);
        admin().contentType("image/png").queryParam("name", "large.png").body(new byte[2 * 1024 * 1024 + 1])
                .post(ICONS).then().statusCode(413);
        var png = new BufferedImage(800, 400, BufferedImage.TYPE_INT_ARGB);
        png.setRGB(400, 200, 0xffff0000);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(png, "png", bytes);
        String key = admin().contentType("image/png").queryParam("name", "Nyt ikon.webp").body(bytes.toByteArray())
                .post(ICONS).then().log().ifValidationFails().statusCode(201).body("name", equalTo("Nyt ikon.webp")).extract().path("iconKey");
        database.inSession(em -> assertNotNull(em.find(CategoryIcon.class, UUID.fromString(key))));
        admin().get(ICONS).then().statusCode(200).body("iconKey", contains(key));
        int first = admin().body(Map.of("name", "Første", "iconKey", key)).post(CATEGORIES).then().statusCode(201)
                .body("iconKey", equalTo(key)).extract().path("id");
        admin().body(Map.of("name", "Anden", "iconKey", key)).post(CATEGORIES).then().statusCode(201)
                .body("iconKey", equalTo(key));
        admin().delete(CATEGORIES + "/" + first).then().statusCode(204);
        admin().get(ICONS).then().statusCode(200).body("iconKey", contains(key));
        byte[] stored = client(null).get("/categories/icons/" + key).then().statusCode(200)
                .header("Content-Type", startsWith("image/png")).header("X-Content-Type-Options", "nosniff").extract().asByteArray();
        var image = ImageIO.read(new ByteArrayInputStream(stored));
        assertEquals(512, image.getWidth());
        assertEquals(256, image.getHeight());
        assertTrue(image.getColorModel().hasAlpha());
        assertEquals(0, image.getRGB(0, 0) >>> 24);
    }

    private RequestSpecification client(String token) {
        var request = given().baseUri("http://localhost").port(app.port()).contentType("application/json; charset=UTF-8");
        return token == null ? request : request.header("Authorization", "Bearer " + token);
    }

    private RequestSpecification admin() {
        return client(adminToken).accept("application/json");
    }
}
