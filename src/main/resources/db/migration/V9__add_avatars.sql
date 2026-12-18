ALTER TABLE app_users
    ADD COLUMN avatarid varchar(9) CHECK (avatarid ~ '^avatar-(0[1-9]|[12][0-9]|3[0-6])$');

ALTER TABLE contestant
    ADD COLUMN avatarid varchar(9) CHECK (avatarid ~ '^avatar-(0[1-9]|[12][0-9]|3[0-6])$');
