-- Run during maintenance with all backends stopped and their history queues drained.
DELETE FROM quiz_question_receipt AS receipt
WHERE NOT EXISTS (
    SELECT 1 FROM quizsession AS quiz WHERE quiz.id = receipt.quiz_session_id
) OR EXISTS (
    SELECT 1 FROM quizsession AS quiz
    WHERE quiz.id = receipt.quiz_session_id
      AND quiz.hostcontestantid IS NOT NULL
      AND quiz.phase IN ('QUESTION', 'RESULT', 'FINISHED')
);
