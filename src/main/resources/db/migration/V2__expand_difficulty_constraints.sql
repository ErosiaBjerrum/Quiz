-- Derived from docs/expand-difficulty-constraints.sql; Flyway manages the transaction.
-- Run on existing PostgreSQL databases before adding questions at the new levels.

ALTER TABLE question
    DROP CONSTRAINT IF EXISTS question_difficulty_check,
    ADD CONSTRAINT question_difficulty_check
        CHECK (difficulty IN ('VERY_EASY', 'EASY', 'MEDIUM', 'HARD', 'VERY_HARD'));

ALTER TABLE quizsession
    DROP CONSTRAINT IF EXISTS quizsession_difficulty_check,
    ADD CONSTRAINT quizsession_difficulty_check
        CHECK (difficulty IN ('VERY_EASY', 'EASY', 'MEDIUM', 'HARD', 'VERY_HARD'));
