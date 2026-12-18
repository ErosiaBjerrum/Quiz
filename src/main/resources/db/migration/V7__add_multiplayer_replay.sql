-- Derived from docs/add-multiplayer-replay.sql; Flyway manages the transaction.
ALTER TABLE quizsession
    ADD COLUMN roomseriesid integer,
    ADD COLUMN replayavailable boolean;
