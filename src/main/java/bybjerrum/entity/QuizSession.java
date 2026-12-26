package bybjerrum.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.ListIndexBase;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Entity
@Getter
@Setter
@NoArgsConstructor
public class QuizSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private int id;

    private int numberOfQuestions;

    @Enumerated(EnumType.STRING)
    private Difficulty difficulty;

    @ManyToOne
    private Category category;

    @ManyToMany
    @JoinTable(name = "quiz_session_category_filter",
            joinColumns = @JoinColumn(name = "quiz_session_id"),
            inverseJoinColumns = @JoinColumn(name = "category_id"),
            foreignKey = @ForeignKey(name = "fk_quiz_category_filter_session"),
            inverseForeignKey = @ForeignKey(name = "fk_quiz_category_filter_category"))
    private Set<Category> categoryFilters = new HashSet<>();

    @ElementCollection
    @CollectionTable(name = "quiz_session_difficulty_filter",
            joinColumns = @JoinColumn(name = "quiz_session_id"),
            foreignKey = @ForeignKey(name = "fk_quiz_difficulty_filter_session"))
    @Enumerated(EnumType.STRING)
    @Column(name = "difficulty", nullable = false)
    private Set<Difficulty> difficultyFilters = new HashSet<>();

    @ManyToMany
    @OrderColumn
    private List<Question> questions;

    private int currentQuestionIndex;
    private boolean finished;

    @Enumerated(EnumType.STRING)
    private QuizPhase phase = QuizPhase.LOBBY;

    @Column(unique = true, length = 4)
    private String roomCode;
    private Integer hostContestantId;
    private Integer roomSeriesId;
    private Boolean replayAvailable;

    @Column(updatable = false)
    private Integer teamCount;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "quiz_team", joinColumns = @JoinColumn(name = "quiz_session_id"))
    @OrderColumn(name = "team_number", nullable = false)
    @ListIndexBase(1)
    @Column(name = "name", nullable = false, length = 15)
    private List<String> teamNames = new ArrayList<>();

    private Long answerStartMillis;

    @Enumerated(EnumType.STRING)
    private QuestionOrder questionOrder;

    public QuizSession(int numberOfQuestions, Difficulty difficulty, Category category) {
        this.numberOfQuestions = numberOfQuestions;
        this.difficulty = difficulty;
        this.category = category;
    }
}
