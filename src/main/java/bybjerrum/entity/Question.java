package bybjerrum.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.ColumnDefault;

import java.util.List;
import java.util.UUID;

@Setter
@Getter
@NoArgsConstructor

@Entity
public class Question {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String text;

    @Column(nullable = false)
    @ColumnDefault("true")
    private boolean active = true;

    @Column(nullable = false)
    @ColumnDefault("false")
    private boolean replaced;

    @Column(name = "original_id")
    private Long originalId;

    @Column(name = "image_id")
    private UUID imageId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "original_id", insertable = false, updatable = false,
            foreignKey = @ForeignKey(name = "fk_question_original"))
    private Question original;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "image_id", insertable = false, updatable = false,
            foreignKey = @ForeignKey(name = "fk_question_image"))
    private QuestionImage image;

    @Enumerated(EnumType.STRING)
    private Difficulty difficulty;

    @ManyToOne
    private Category category;

    @OneToMany(mappedBy = "question", cascade = CascadeType.PERSIST)
    private List<Answer> answers;

    public Question(String text, Difficulty difficulty, Category category, List<Answer> answers) {
        this.text = text;
        this.difficulty = difficulty;
        this.category = category;
        this.answers = answers;
    }

    public Long historyId() {
        return originalId == null ? id : originalId;
    }
}
