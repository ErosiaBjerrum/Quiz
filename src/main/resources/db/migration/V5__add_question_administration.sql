-- Derived from docs/add-question-administration.sql; Flyway manages the transaction.
-- Apply to the existing BornQuiz schema before starting the new backend.

CREATE TABLE question_image (
    id uuid PRIMARY KEY,
    mediatype varchar(10) NOT NULL,
    content bytea NOT NULL
);

ALTER TABLE question
    ADD COLUMN active boolean NOT NULL DEFAULT true,
    ADD COLUMN replaced boolean NOT NULL DEFAULT false,
    ADD COLUMN original_id bigint,
    ADD COLUMN image_id uuid,
    ADD CONSTRAINT fk_question_original FOREIGN KEY (original_id) REFERENCES question(id),
    ADD CONSTRAINT fk_question_image FOREIGN KEY (image_id) REFERENCES question_image(id);
