ALTER TABLE quizsession
    ADD COLUMN teamcount integer CHECK (teamcount BETWEEN 2 AND 8);

CREATE TABLE quiz_team (
    quiz_session_id integer NOT NULL REFERENCES quizsession(id) ON DELETE CASCADE,
    team_number integer NOT NULL CHECK (team_number BETWEEN 1 AND 8),
    name varchar(15) NOT NULL CHECK (btrim(name) <> ''),
    PRIMARY KEY (quiz_session_id, team_number)
);

-- Hibernate may flush player assignments before the ordered team names in the same transaction.
ALTER TABLE contestantquizsession
    ADD COLUMN teamnumber integer,
    ADD COLUMN leftgame boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT fk_participation_team FOREIGN KEY (quizsession_id, teamnumber)
        REFERENCES quiz_team (quiz_session_id, team_number) DEFERRABLE INITIALLY DEFERRED;
