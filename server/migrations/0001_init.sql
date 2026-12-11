-- NotedAway schema. Times are Unix milliseconds.

CREATE TABLE users (
  id          TEXT PRIMARY KEY,          -- "g_" + Google subject id
  email       TEXT NOT NULL,
  name        TEXT NOT NULL DEFAULT '',
  picture     TEXT NOT NULL DEFAULT '',
  rev         INTEGER NOT NULL DEFAULT 0, -- bumped on every change; clients poll it
  created_at  INTEGER NOT NULL
);

CREATE TABLE sessions (
  id            TEXT PRIMARY KEY,         -- public id, used to list and revoke
  token_hash    TEXT NOT NULL UNIQUE,     -- SHA-256 of the bearer token
  user_id       TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  kind          TEXT NOT NULL,            -- 'web' or 'minecraft'
  label         TEXT NOT NULL DEFAULT '',
  created_at    INTEGER NOT NULL,
  last_used_at  INTEGER NOT NULL,
  expires_at    INTEGER NOT NULL
);
CREATE INDEX sessions_user ON sessions(user_id);

CREATE TABLE link_codes (
  code         TEXT PRIMARY KEY,          -- shown in Minecraft, typed or opened on the phone
  secret_hash  TEXT NOT NULL,             -- only the mod that asked for the code can collect the token
  label        TEXT NOT NULL DEFAULT '',
  user_id      TEXT REFERENCES users(id) ON DELETE CASCADE, -- set once confirmed
  created_at   INTEGER NOT NULL,
  expires_at   INTEGER NOT NULL
);

CREATE TABLE plans (
  id          TEXT PRIMARY KEY,
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  title       TEXT NOT NULL,
  note        TEXT NOT NULL DEFAULT '',
  position    REAL NOT NULL,
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL
);
CREATE INDEX plans_user ON plans(user_id);

CREATE TABLE items (
  id          TEXT PRIMARY KEY,
  plan_id     TEXT NOT NULL REFERENCES plans(id) ON DELETE CASCADE,
  user_id     TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  text        TEXT NOT NULL,
  done        INTEGER NOT NULL DEFAULT 0,
  position    REAL NOT NULL,
  created_at  INTEGER NOT NULL,
  updated_at  INTEGER NOT NULL
);
CREATE INDEX items_plan ON items(plan_id);
CREATE INDEX items_user ON items(user_id);
