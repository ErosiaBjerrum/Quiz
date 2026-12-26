package bybjerrum.config;

import bybjerrum.controller.QuestionController;
import bybjerrum.controller.QuestionAdminController;
import bybjerrum.controller.CategoryAdminController;
import bybjerrum.controller.QuizWebSocketController;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.dao.QuestionHistoryDAO;
import bybjerrum.routes.QuestionRoutes;
import bybjerrum.service.QuestionAdminService;
import bybjerrum.service.QuestionImports;
import bybjerrum.service.CategoryAdminService;
import bybjerrum.service.QuestionPresentationService;
import bybjerrum.service.PersonalizedQuestionSelection;
import bybjerrum.controller.QuizController;
import bybjerrum.dao.ContestantQuizSessionDAO;
import bybjerrum.dao.QuizSessionDAO;
import bybjerrum.routes.QuizRoutes;
import bybjerrum.service.QuizService;
import bybjerrum.controller.SecurityController;
import bybjerrum.dao.UserDAO;
import bybjerrum.security.TokenService;
import bybjerrum.routes.SecurityRoutes;
import bybjerrum.controller.CategoryController;
import bybjerrum.routes.CategoryRoutes;
import bybjerrum.security.AuthSessions;
import bybjerrum.security.GoogleLogin;
import bybjerrum.security.GoogleIdTokens;
import io.javalin.Javalin;
import jakarta.persistence.EntityManagerFactory;

import java.util.Map;
import java.time.Clock;

public class ApplicationConfig {

    public void runApplication() {

        EntityManagerFactory emf =
                HibernateConfig.getEntityManagerFactory();

        Javalin app = createApp(
                emf,
                new TokenService()
        );

        app.start(7070);
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("quiz-shutdown").unstarted(app::stop));
    }

    public Javalin createApp(
            EntityManagerFactory emf,
            TokenService tokenService
    ) {
        return createApp(emf, tokenService, Clock.systemUTC(), System.getenv("DEPLOYED") != null);
    }

    public Javalin createApp(EntityManagerFactory emf, TokenService tokenService,
                             Clock clock, boolean deployed) {
        var googleVerifier = GoogleIdTokens.configured(System.getenv("GOOGLE_CLIENT_ID"), clock);
        return createApp(emf, tokenService, clock, deployed, googleVerifier);
    }

    public Javalin createApp(EntityManagerFactory emf, TokenService tokenService,
                             Clock clock, boolean deployed, GoogleLogin.Verifier googleVerifier) {
        QuestionDAO questionDAO = new QuestionDAO(emf);
        UserDAO userDAO = new UserDAO(emf);
        AuthSessions sessions = new AuthSessions(emf, tokenService, clock);
        var google = new GoogleLogin(clock, googleVerifier);
        SecurityController securityController = new SecurityController(userDAO, sessions, google, clock, deployed);
        CategoryDAO categoryDAO = new CategoryDAO(emf);
        var categoryAdministration = new CategoryAdminService(emf);
        CategoryController categoryController =
                new CategoryController(categoryDAO, categoryAdministration);

        CategoryRoutes categoryRoutes =
                new CategoryRoutes(categoryController);

        QuizSessionDAO quizSessionDAO = new QuizSessionDAO(emf);
        ContestantQuizSessionDAO participationDAO =
                new ContestantQuizSessionDAO(emf);

        var questionHistory = new QuestionHistoryDAO(emf);
        var presentations = new QuestionPresentationService(questionHistory, clock);
        QuizService quizService = new QuizService(
                quizSessionDAO,
                participationDAO,
                questionDAO,
                new PersonalizedQuestionSelection(questionHistory, clock),
                presentations, clock
        );

        QuizController quizController =
                new QuizController(quizService, categoryDAO, sessions);

        var questionRoutes = new QuestionRoutes(new QuestionController(questionDAO));
        var bank = new QuestionAdminService(emf);
        var imports = new QuestionImports(bank, clock);
        var administration = new QuestionAdminController(sessions, bank, imports);
        var categoryAdminController = new CategoryAdminController(categoryDAO, categoryAdministration);

        QuizWebSocketController webSocketController =
                new QuizWebSocketController(quizService, securityController.allowedOrigins());

        quizController.setWebSocketController(webSocketController);

        return Javalin.create(config -> {
            config.bundledPlugins.enableCors(cors -> {
                cors.addRule(rule -> {
                    rule.allowHost(securityController.allowedOrigins().getFirst());
                    rule.allowCredentials = true;
                });
            });

            config.routes.apiBuilder(
                    QuizRoutes.getRoutes(quizController)
            );

            config.routes.apiBuilder(
                    SecurityRoutes.getRoutes(securityController)
            );
            config.routes.exception(IllegalArgumentException.class, (e, ctx) ->
                    ctx.status(400).json(Map.of("status", 400, "msg", e.getMessage())));
            config.routes.exception(Exception.class, (e, ctx) -> {
                e.printStackTrace();
                String message = ctx.path().startsWith("/admin/")
                        ? "Der opstod en uventet serverfejl. Prøv igen senere."
                        : "An unexpected server error occurred";
                ctx.status(500).json(Map.of("status", 500, "msg", message));
            });

            config.routes.beforeMatched("/admin/*", administration::requireAdmin);
            config.routes.apiBuilder(administration.routes());
            config.routes.apiBuilder(categoryAdminController.routes());
            config.routes.apiBuilder(questionRoutes.getRoutes());
            config.routes.apiBuilder(categoryRoutes.getRoutes());
            config.routes.ws("/ws/quiz/{sessionId}", webSocketController::register);
            config.events.serverStarting(quizSessionDAO::closeAbandonedMultiplayerRooms);
            config.events.serverStarting(imports::start);
            config.events.serverStopped(imports::stop);
            config.events.serverStarting(webSocketController::startMaintenance);
            config.events.serverStopped(webSocketController::stop);
            config.events.serverStopped(presentations::stop);
        });
    }
}
