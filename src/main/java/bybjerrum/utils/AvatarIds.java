package bybjerrum.utils;

import io.javalin.http.BadRequestResponse;

public final class AvatarIds {
    private AvatarIds() {}

    public static String validate(String avatarId) {
        if (avatarId != null && !avatarId.matches("avatar-(0[1-9]|[12][0-9]|3[0-6])")) {
            throw new BadRequestResponse("Vælg en gyldig avatar.");
        }
        return avatarId;
    }
}
