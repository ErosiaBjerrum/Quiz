package bybjerrum.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
public class RegisterRequestDTO {

    private String email;
    private String displayName;
    private String avatarId;
    private String password;
    private String passwordConfirmation;
}
