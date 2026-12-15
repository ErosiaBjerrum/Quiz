-- Separate maintenance step. Take a backup, rehearse on a copy, and stop all writers.
BEGIN;

DELETE FROM contestant AS c
WHERE NOT EXISTS (
    SELECT 1 FROM contestantquizsession AS p WHERE p.contestant_id = c.id
)
AND NOT EXISTS (
    SELECT 1 FROM quizsession AS q WHERE q.hostcontestantid = c.id
);

COMMIT;
