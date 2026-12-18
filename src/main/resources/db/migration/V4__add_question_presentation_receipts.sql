-- Derived from docs/add-question-presentation-receipts.sql; Flyway manages the transaction.
-- Apply once after add-question-history.sql, with the old backend stopped.

CREATE TABLE quiz_question_receipt (
    user_id bigint NOT NULL,
    quiz_session_id integer NOT NULL,
    presented_rounds integer NOT NULL CHECK (presented_rounds BETWEEN 1 AND 1048575),
    PRIMARY KEY (quiz_session_id, user_id),
    CONSTRAINT fk_quiz_question_receipt_user FOREIGN KEY (user_id) REFERENCES app_users (id) ON DELETE CASCADE
);

CREATE INDEX ix_quiz_question_receipt_user ON quiz_question_receipt (user_id);

-- Preserve the old deduplication boundary. The aggregate history cannot reconstruct gaps per quiz.
INSERT INTO quiz_question_receipt (user_id, quiz_session_id, presented_rounds)
SELECT user_id, quizsession_id, (1 << LEAST(last_presented_round, 20)) - 1
FROM contestantquizsession
WHERE user_id IS NOT NULL AND last_presented_round > 0;

ALTER TABLE contestantquizsession DROP COLUMN last_presented_round;
