-- Datenbank, wie Schema-Version 9 sie angelegt hat, mit einem Eintrag je Tabelle.
-- Nie anpassen: DatabaseTest prüft damit, dass spätere Migrationen vorhandene Daten behalten.
CREATE TABLE users (
    id INTEGER PRIMARY KEY,
    username TEXT NOT NULL UNIQUE COLLATE NOCASE,
    display_name TEXT,
    email TEXT COLLATE NOCASE,
    password_hash TEXT,
    is_admin INTEGER NOT NULL DEFAULT 0,
    oidc_subject TEXT UNIQUE,
    created_at INTEGER NOT NULL,
    groups TEXT NOT NULL DEFAULT '[]'
);
CREATE TABLE sessions (
    token_hash TEXT PRIMARY KEY,
    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    created_at INTEGER NOT NULL,
    last_used_at INTEGER NOT NULL
);
CREATE TABLE items (
    id INTEGER PRIMARY KEY,
    title TEXT NOT NULL,
    creator TEXT,
    duration_seconds REAL,
    audio_path TEXT NOT NULL,
    cover_path TEXT,
    description TEXT,
    source_url TEXT,
    source_key TEXT UNIQUE,
    added_at INTEGER NOT NULL,
    is_ambient INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE item_tags (
    item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
    tag TEXT NOT NULL COLLATE NOCASE,
    level INTEGER NOT NULL DEFAULT 5,
    PRIMARY KEY (item_id, tag)
);
CREATE INDEX item_tags_tag ON item_tags(tag);
CREATE TABLE favorites (
    user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
    created_at INTEGER NOT NULL,
    PRIMARY KEY (user_id, item_id)
);
CREATE TABLE import_jobs (
    id INTEGER PRIMARY KEY,
    url TEXT NOT NULL,
    status TEXT NOT NULL,
    item_id INTEGER REFERENCES items(id) ON DELETE SET NULL,
    error TEXT,
    requested_by INTEGER REFERENCES users(id) ON DELETE SET NULL,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
CREATE UNIQUE INDEX items_audio_path ON items(audio_path);
CREATE TABLE folder_access (
    path TEXT PRIMARY KEY,
    groups TEXT NOT NULL DEFAULT '[]',
    user_ids TEXT NOT NULL DEFAULT '[]'
);
CREATE TABLE creators (
    name TEXT PRIMARY KEY COLLATE NOCASE,
    links TEXT NOT NULL DEFAULT '[]',
    avatar_path TEXT,
    is_creator INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE categories (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    icon TEXT NOT NULL,
    color TEXT NOT NULL,
    position INTEGER NOT NULL DEFAULT 0,
    is_ambient INTEGER NOT NULL DEFAULT 0,
    image TEXT
);
CREATE TABLE category_items (
    category_id INTEGER NOT NULL REFERENCES categories(id) ON DELETE CASCADE,
    item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
    PRIMARY KEY (category_id, item_id)
);
CREATE TABLE category_folders (
    category_id INTEGER NOT NULL REFERENCES categories(id) ON DELETE CASCADE,
    path TEXT NOT NULL,
    PRIMARY KEY (category_id, path)
);
CREATE TABLE ambient_folders (path TEXT PRIMARY KEY);
CREATE TABLE playlists (
    id INTEGER PRIMARY KEY,
    owner_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    shared INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL
);
CREATE TABLE playlist_items (
    playlist_id INTEGER NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    PRIMARY KEY (playlist_id, item_id)
);
CREATE TABLE trigger_groups (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL UNIQUE COLLATE NOCASE,
    position INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE triggers (
    id INTEGER PRIMARY KEY,
    group_id INTEGER NOT NULL REFERENCES trigger_groups(id) ON DELETE CASCADE,
    name TEXT NOT NULL UNIQUE COLLATE NOCASE,
    position INTEGER NOT NULL DEFAULT 0
);

-- Passwort "altes-passwort", Sitzung "alte-sitzung"
INSERT INTO users VALUES
    (1, 'alice', 'Alice', 'alice@example.test', 'pbkdf2$1000$AAECAwQFBgcICQoLDA0ODw==$QyH+ywXnb0a9kVWS/kn4T7h4JoP+3gqbqv9BpA55i4Q=', 1, NULL, 1700000000000, '[]'),
    (2, 'bob', NULL, NULL, NULL, 0, 'sub-bob', 1700000000000, '["night-owls"]');
INSERT INTO sessions VALUES ('e164265d0f1fa631500758084b8977c57b8c9f07d3ea90912cfbca9f93e77151', 1, 1700000000000, 1700000000000);
INSERT INTO items VALUES
    (1, 'Regen am Fenster', 'Creator A', 1834.5, 'Creator A/regen.mp3', 'Creator A/regen.jpg', 'Zum Einschlafen', 'https://video.example.test/1', 'youtube:vid1', 1700000000000, 1),
    (2, 'Späte Runde', NULL, NULL, 'Gesperrt/Sub/späte runde.mp3', NULL, NULL, NULL, NULL, 1700000000001, 0);
INSERT INTO item_tags VALUES (1, 'Rain', 8), (1, 'Tapping', 5), (2, 'Whispering', 3);
INSERT INTO favorites VALUES (2, 1, 1700000000000);
INSERT INTO import_jobs VALUES
    (1, 'https://video.example.test/1', 'DONE', 1, NULL, 2, 1700000000000, 1700000000000),
    (2, 'https://video.example.test/2', 'QUEUED', NULL, NULL, 1, 1700000000000, 1700000000000);
INSERT INTO folder_access VALUES ('Gesperrt', '["night-owls"]', '[7]');
INSERT INTO creators VALUES ('Creator A', '["https://www.patreon.com/a"]', '@avatars/a.jpg', 1);
INSERT INTO categories VALUES (1, 'Natur', 'leaf', '#3B5A4C', 0, 1, '@avatars/category-1-17.jpg');
INSERT INTO category_items VALUES (1, 1);
INSERT INTO category_folders VALUES (1, 'Gesperrt/Sub');
INSERT INTO ambient_folders VALUES ('Creator A');
INSERT INTO playlists VALUES (1, 2, 'Einschlafen', 1, 1700000000000);
INSERT INTO playlist_items VALUES (1, 2, 1), (1, 1, 2);
INSERT INTO trigger_groups VALUES (1, 'Eigene Gruppe', 0);
INSERT INTO triggers VALUES (1, 1, 'Eigener Regler', 0);

PRAGMA user_version = 9;
