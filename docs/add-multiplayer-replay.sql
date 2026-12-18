ALTER TABLE quizsession
    ADD COLUMN IF NOT EXISTS roomseriesid integer,
    ADD COLUMN IF NOT EXISTS replayavailable boolean;
