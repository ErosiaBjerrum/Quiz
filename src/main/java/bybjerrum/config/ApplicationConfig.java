package bybjerrum.config;

import bybjerrum.controller.QuestionController;
import bybjerrum.controller.QuizWebSocketController;
import bybjerrum.dao.CategoryDAO;
import bybjerrum.dao.QuestionDAO;
import bybjerrum.dao.QuestionHistoryDAO;
import bybjerrum.provider.QuestionProvider;
import bybjerrum.provider.TdbQuestionProvider;
import bybjerrum.routes.QuestionRoutes;
import bybjerrum.service.QuestionImportService;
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
import bybjerrum.entity.Role;
import bybjerrum.entity.User;
import bybjerrum.controller.CategoryController;
import bybjerrum.routes.CategoryRoutes;
import io.javalin.http.ForbiddenResponse;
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
                new TdbQuestionProvider(),
                new TokenService()
        );

        app.start(7070);
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("quiz-shutdown").unstarted(app::stop));
    }

    public Javalin createApp(
            EntityManagerFactory emf,
            QuestionProvider questionProvider,
            TokenService tokenService
    ) {
        return createApp(emf, questionProvider, tokenService, Clock.systemUTC(), System.getenv("DEPLOYED") != null);
    }

    public Javalin createApp(EntityManagerFactory emf, QuestionProvider questionProvider, TokenService tokenService,
                             Clock clock, boolean deployed) {
        var googleVerifier = GoogleIdTokens.configured(System.getenv("GOOGLE_CLIENT_ID"), clock);
        return createApp(emf, questionProvider, tokenService, clock, deployed, googleVerifier);
    }

    public Javalin createApp(EntityManagerFactory emf, QuestionProvider questionProvider, TokenService tokenService,
                             Clock clock, boolean deployed, GoogleLogin.Verifier googleVerifier) {
        QuestionDAO questionDAO = new QuestionDAO(emf);
        UserDAO userDAO = new UserDAO(emf);
        AuthSessions sessions = new AuthSessions(emf, tokenService, clock);
        var google = new GoogleLogin(clock, googleVerifier);
        SecurityController securityController = new SecurityController(userDAO, sessions, google, clock, deployed);
        CategoryDAO categoryDAO = new CategoryDAO(emf);
        CategoryController categoryController =
                new CategoryController(categoryDAO);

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
                presentations
        );

        QuizController quizController =
                new QuizController(quizService, categoryDAO, sessions);

        QuestionImportService questionImportService =
                new QuestionImportService(
                        questionProvider,
                        questionDAO,
                        categoryDAO
                );

        QuestionController questionController =
                new QuestionController(
                        questionDAO,
                        questionImportService
                );

        QuestionRoutes questionRoutes =
                new QuestionRoutes(questionController);

        QuizWebSocketController webSocketController =
                new QuizWebSocketController(quizService);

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
                ctx.status(500).json(Map.of("status", 500, "msg", "An unexpected server error occurred"));
            });

            config.routes.before("/questions/import", ctx -> {
                User user = sessions.requireUser(ctx);
                if (user.getRole() != Role.ADMIN) {
                    throw new ForbiddenResponse("Administrator access required");
                }
            });

            config.routes.apiBuilder(questionRoutes.getRoutes());
            config.routes.apiBuilder(categoryRoutes.getRoutes());
            config.routes.ws("/ws/quiz/{sessionId}", webSocketController::register);
            config.events.serverStarting(quizSessionDAO::closeAbandonedMultiplayerRooms);
            config.events.serverStarting(webSocketController::startMaintenance);
            config.events.serverStopped(webSocketController::stop);
            config.events.serverStopped(presentations::stop);
        });
    }
}
