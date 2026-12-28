-- Datenbank, wie Schema-Version 4 sie angelegt hat (steht für eine ältere Sicherung). Nie anpassen, siehe DatabaseTest.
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
    avatar_path TEXT
);
CREATE TABLE categories (
    id INTEGER PRIMARY KEY,
    name TEXT NOT NULL,
    icon TEXT NOT NULL,
    color TEXT NOT NULL,
    position INTEGER NOT NULL DEFAULT 0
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

INSERT INTO users VALUES (1, 'alice', NULL, NULL, NULL, 1, NULL, 1700000000000, '[]');
INSERT INTO items VALUES
    (1, 'Regen am Fenster', 'Creator A', 1834.5, 'Creator A/regen.mp3', NULL, NULL, NULL, 'youtube:vid1', 1700000000000, 0),
    (2, 'Tapping', 'Creator B', 60.0, 'Creator B/tapping.mp3', NULL, NULL, NULL, NULL, 1700000000001, 0);
INSERT INTO item_tags VALUES (1, 'Rain', 8);
INSERT INTO favorites VALUES (1, 1, 1700000000000);
INSERT INTO creators VALUES
    ('Creator A', '["https://www.patreon.com/a"]', NULL),
    ('Creator B', '[]', NULL),
    ('Creator C', '[]', '@avatars/c.jpg');
INSERT INTO categories VALUES (1, 'Natur', 'leaf', '#3B5A4C', 0);
INSERT INTO category_items VALUES (1, 1);
INSERT INTO playlists VALUES (1, 1, 'Einschlafen', 0, 1700000000000);
INSERT INTO playlist_items VALUES (1, 2, 1), (1, 1, 2);

PRAGMA user_version = 4;
