package bybjerrum.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;

import java.io.Serializable;
import java.time.Instant;

@Entity
@Table(name = "user_question_history",
        indexes = @Index(name = "ix_user_question_history_user", columnList = "user_id"))
@Check(constraints = "view_count > 0")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class UserQuestionHistory {

    @Embeddable
    @EqualsAndHashCode
    @NoArgsConstructor(access = AccessLevel.PROTECTED)
    @AllArgsConstructor
    public static class Id implements Serializable {
        @Column(name = "user_id")
        private Long userId;

        @Column(name = "question_id")
        private Long questionId;
    }

    @EmbeddedId
    private Id id;

    @MapsId("userId")
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", foreignKey = @ForeignKey(name = "fk_user_question_history_user"))
    private User user;

    @MapsId("questionId")
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "question_id", foreignKey = @ForeignKey(name = "fk_user_question_history_question"))
    private Question question;

    @Column(name = "last_seen_at", nullable = false)
    private Instant lastSeenAt;

    @Column(name = "view_count", nullable = false)
    private long viewCount;

    public UserQuestionHistory(User user, Question question, Instant lastSeenAt, long viewCount) {
        this.id = new Id(user.getId(), question.getId());
        this.user = user;
        this.question = question;
        this.lastSeenAt = lastSeenAt;
        this.viewCount = viewCount;
    }
}
