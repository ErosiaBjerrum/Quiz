-- Derived from docs/add-question-history.sql; Flyway manages the transaction.
-- Apply once to an existing 6C PostgreSQL schema before starting the updated backend.

ALTER TABLE contestantquizsession
    ADD COLUMN user_id bigint,
    ADD COLUMN last_presented_round integer NOT NULL DEFAULT 0,
    ADD CONSTRAINT fk_quiz_participation_user FOREIGN KEY (user_id) REFERENCES app_users (id),
    ADD CONSTRAINT uq_quiz_participation_user UNIQUE (quizsession_id, user_id),
    ADD CONSTRAINT ck_quiz_participation_last_presented_round CHECK (last_presented_round >= 0);

CREATE TABLE user_question_history (
    user_id bigint NOT NULL,
    question_id bigint NOT NULL,
    last_seen_at timestamp(6) with time zone NOT NULL,
    view_count bigint NOT NULL CHECK (view_count > 0),
    PRIMARY KEY (question_id, user_id),
    CONSTRAINT fk_user_question_history_user FOREIGN KEY (user_id) REFERENCES app_users (id),
    CONSTRAINT fk_user_question_history_question FOREIGN KEY (question_id) REFERENCES question (id)
);

CREATE INDEX ix_user_question_history_user ON user_question_history (user_id);

CREATE TABLE quiz_session_category_filter (
    quiz_session_id integer NOT NULL,
    category_id bigint NOT NULL,
    PRIMARY KEY (quiz_session_id, category_id),
    CONSTRAINT fk_quiz_category_filter_session FOREIGN KEY (quiz_session_id) REFERENCES quizsession (id),
    CONSTRAINT fk_quiz_category_filter_category FOREIGN KEY (category_id) REFERENCES category (id)
);

CREATE TABLE quiz_session_difficulty_filter (
    quiz_session_id integer NOT NULL,
    difficulty varchar(255) NOT NULL CHECK (difficulty IN ('VERY_EASY', 'EASY', 'MEDIUM', 'HARD', 'VERY_HARD')),
    PRIMARY KEY (quiz_session_id, difficulty),
    CONSTRAINT fk_quiz_difficulty_filter_session FOREIGN KEY (quiz_session_id) REFERENCES quizsession (id)
);
