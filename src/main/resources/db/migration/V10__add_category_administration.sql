ALTER TABLE category ADD COLUMN active boolean NOT NULL DEFAULT true,
    ADD COLUMN icon_key varchar(64) NOT NULL DEFAULT 'default';

UPDATE category SET icon_key = CASE name
    WHEN '90''erne' THEN '90s'
    WHEN 'Bornholm' THEN 'bornholm'
    WHEN 'Danmark' THEN 'denmark'
    WHEN 'Film og tv' THEN 'film-tv'
    WHEN 'Gaming' THEN 'gaming'
    WHEN 'Geografi' THEN 'geography'
    WHEN 'Historie' THEN 'history'
    WHEN 'Natur' THEN 'nature'
    WHEN 'Politik' THEN 'politics'
    WHEN 'Programmering' THEN 'programming'
    WHEN 'Sprog' THEN 'language'
    WHEN 'Teknologi' THEN 'technology'
    WHEN 'Underholdning' THEN 'entertainment'
    WHEN 'Videnskab' THEN 'science'
    WHEN 'Warcraft' THEN 'warcraft'
    ELSE 'default'
END;

CREATE TABLE category_icon (
    id uuid PRIMARY KEY,
    name varchar(255) NOT NULL,
    content bytea NOT NULL
);
