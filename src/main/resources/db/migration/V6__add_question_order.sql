-- Derived from docs/add-question-order.sql; Flyway manages the transaction.
-- Existing quizzes keep their original ordering.
ALTER TABLE quizsession
    ADD COLUMN questionorder varchar(255)
        CHECK (questionorder IN ('ASCENDING', 'RANDOM'));
