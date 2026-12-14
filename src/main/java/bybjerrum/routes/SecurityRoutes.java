package bybjerrum.routes;

import bybjerrum.controller.SecurityController;
import io.javalin.apibuilder.EndpointGroup;

import static io.javalin.apibuilder.ApiBuilder.*;

public class SecurityRoutes {

    public static EndpointGroup getRoutes(SecurityController controller) {

        return () -> {
            path("auth", () -> {

                post("register", controller::register);
                post("login", controller::login);
                post("google/challenge", controller::beginGoogleLogin);
                post("google", controller::googleLogin);
                post("google/register", controller::registerGoogleUser);
                post("refresh", controller::refresh);
                post("logout", controller::logout);
                get("me", controller::getCurrentUser);
                patch("me", controller::updateDisplayName);
                delete("me", controller::deleteAccount);
            });
        };
    }

}
