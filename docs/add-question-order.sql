-- Existing quizzes keep their original ordering.
ALTER TABLE quizsession
    ADD COLUMN IF NOT EXISTS questionorder varchar(255)
        CHECK (questionorder IN ('ASCENDING', 'RANDOM'));
