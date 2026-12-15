
package bybjerrum.entity;

import org.junit.jupiter.api.Test;
import org.mindrot.jbcrypt.BCrypt;

import static org.junit.jupiter.api.Assertions.*;

class UserTest {

    @Test
    void passwordIsHashed() {
        User user = new User("anders@example.test", "Anders", "Secret123");

        assertNotEquals("Secret123", user.getPasswordHash());
        assertTrue(user.getPasswordHash().startsWith("$2"));
    }

    @Test
    void correctPasswordIsAccepted() {
        User user = new User("anders@example.test", "Anders", "Secret123");

        assertTrue(BCrypt.checkpw("Secret123", user.getPasswordHash()));
    }

    @Test
    void wrongPasswordIsRejected() {
        User user = new User("anders@example.test", "Anders", "Secret123");

        assertFalse(BCrypt.checkpw("WrongPassword", user.getPasswordHash()));
    }
}
