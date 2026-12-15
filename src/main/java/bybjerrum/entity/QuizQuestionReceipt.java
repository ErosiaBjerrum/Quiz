package bybjerrum.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.io.Serializable;

@Entity
@Table(name = "quiz_question_receipt",
        indexes = @Index(name = "ix_quiz_question_receipt_user", columnList = "user_id"))
@Check(constraints = "presented_rounds BETWEEN 1 AND 1048575")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class QuizQuestionReceipt {
    public static final int MAX_ROUNDS = 20;

    @Embeddable
    @EqualsAndHashCode
    @NoArgsConstructor(access = AccessLevel.PROTECTED)
    public static class Id implements Serializable {
        @Column(name = "user_id")
        private Long userId;

        @Column(name = "quiz_session_id")
        private Integer quizSessionId;
    }

    @EmbeddedId
    private Id id;

    @MapsId("userId")
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", foreignKey = @ForeignKey(name = "fk_quiz_question_receipt_user"))
    @OnDelete(action = OnDeleteAction.CASCADE)
    private User user;

    @Column(name = "presented_rounds", nullable = false)
    private int presentedRounds;
}
