INSERT INTO app_users (createdAt, email, displayName, googleSubject, passwordHash, role) VALUES
    ('2026-01-01T10:00:00Z', 'email@example.test', 'Email player', NULL, 'fixture-hash', 'ADMIN'),
    ('2026-01-02T10:00:00Z', 'google@example.test', 'Google player', 'fixture-subject', NULL, 'USER');
INSERT INTO refresh_sessions (id, createdAt, expiresAt, user_id, tokenHash) VALUES
    ('00000000-0000-0000-0000-000000000001', '2026-01-01T10:00:00Z', '2026-02-01T10:00:00Z', 1, 'fixture-token-hash');

INSERT INTO category (name) VALUES ('Geography'), ('History');
INSERT INTO question (category_id, difficulty, text) VALUES
    (1, 'EASY', 'First fixture question'), (2, 'HARD', 'Second fixture question');
INSERT INTO answer (question_id, text, iscorrect) VALUES
    (1, 'Correct', true), (1, 'Wrong', false), (2, 'Correct', true), (2, 'Wrong', false);

INSERT INTO contestant (username) VALUES ('Singleplayer'), ('Host'), ('Guest');
INSERT INTO quizsession (numberOfQuestions, currentQuestionIndex, finished, hostContestantId, roomCode,
                         category_id, difficulty, phase, scoringMode) VALUES
    (5, 1, false, NULL, NULL, 1, 'EASY', 'LOBBY', NULL),
    (5, 5, true, 2, '1234', NULL, NULL, 'FINISHED', 'SPEED_BONUS');
INSERT INTO quizsession_question (quizsession_id, questions_order, questions_id) VALUES
    (1, 0, 1), (2, 0, 2), (2, 1, 1);
INSERT INTO contestantquizsession (contestant_id, quizsession_id, participantToken, score,
                                   answeredCurrentQuestion, selectedAnswerId, answerElapsedMillis) VALUES
    (1, 1, 'fixture-single', 2, false, NULL, NULL),
    (2, 2, 'fixture-host', 3200, true, 3, 1040),
    (3, 2, 'fixture-guest', 1700, true, 4, 2010);
