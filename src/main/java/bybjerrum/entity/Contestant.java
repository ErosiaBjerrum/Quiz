package bybjerrum.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Getter
@Setter
@NoArgsConstructor
public class Contestant {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private int id;

    private String username;

    @Column(length = 9)
    private String avatarId;

    public Contestant(String username) {
        this(username, null);
    }

    public Contestant(String username, String avatarId) {
        this.username = username;
        this.avatarId = avatarId;
    }
}
