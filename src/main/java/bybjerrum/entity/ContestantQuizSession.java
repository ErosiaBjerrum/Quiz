package bybjerrum.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.ColumnDefault;

@Entity
@Table(uniqueConstraints = @UniqueConstraint(
        name = "uq_quiz_participation_user", columnNames = {"quizSession_id", "user_id"}))
@Getter
@Setter
@NoArgsConstructor
public class ContestantQuizSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private int id;

    @ManyToOne
    private Contestant contestant;

    @ManyToOne
    private QuizSession quizSession;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", foreignKey = @ForeignKey(name = "fk_quiz_participation_user"))
    private User user;

    private int score;
    private Integer teamNumber;

    @ColumnDefault("false")
    private boolean leftGame;

    // Each participant gets a unique token to identify them in multiplayer
    @Column(unique = true)
    private String participantToken;
    private boolean answeredCurrentQuestion;
    private Long selectedAnswerId;
    private Long answerElapsedMillis;

    public ContestantQuizSession(Contestant contestant, QuizSession quizSession) {
        this.contestant = contestant;
        this.quizSession = quizSession;
        this.participantToken = java.util.UUID.randomUUID().toString();
    }
}
