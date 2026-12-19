-- QA Knowledge Platform - Phase 1 schema (Neon PostgreSQL). Run once as the owner role.
-- Working rows live in the normalized tables; a PUBLISHED version is an immutable JSON snapshot in rule_versions.
BEGIN;

CREATE TABLE users (
  id          SERIAL PRIMARY KEY,
  email       TEXT UNIQUE NOT NULL,
  display_name TEXT,
  role        TEXT NOT NULL DEFAULT 'member' CHECK (role IN ('member','qa_admin')),
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE drivers (            -- driver-specific rules: NULL driver_id in a rule = applies to all drivers
  id    SERIAL PRIMARY KEY,
  name  TEXT UNIQUE NOT NULL,     -- e.g. Pipedrive
  notes TEXT
);

CREATE TABLE data_types (
  id   SERIAL PRIMARY KEY,
  name TEXT UNIQUE NOT NULL       -- INTEGER, VARCHAR, DATE ...
);

CREATE TABLE operators (
  id     SERIAL PRIMARY KEY,
  name   TEXT UNIQUE NOT NULL,    -- EQUALS, NOT_LIKE ...
  symbol TEXT NOT NULL            -- =, NOT LIKE ...
);

CREATE TABLE column_capabilities (
  id   SERIAL PRIMARY KEY,
  name TEXT UNIQUE NOT NULL       -- Filterable, Sortable, Groupable, Selectable, Searchable
);

-- Which operators apply to which data type under which capability (optionally per driver).
CREATE TABLE data_type_rules (
  id            SERIAL PRIMARY KEY,
  driver_id     INT REFERENCES drivers(id),
  data_type_id  INT NOT NULL REFERENCES data_types(id),
  operator_id   INT NOT NULL REFERENCES operators(id),
  capability_id INT NOT NULL REFERENCES column_capabilities(id),
  supported     BOOLEAN NOT NULL DEFAULT TRUE,
  source        TEXT,             -- doc / ticket the rule comes from (never invent driver support)
  UNIQUE (driver_id, data_type_id, operator_id, capability_id)
);

CREATE TABLE test_case_templates (
  id            SERIAL PRIMARY KEY,
  code          TEXT UNIQUE NOT NULL,
  driver_id     INT REFERENCES drivers(id),
  data_type_id  INT REFERENCES data_types(id),
  title         TEXT NOT NULL,
  description   TEXT,
  expected      TEXT,
  generation_instructions TEXT,
  active        BOOLEAN NOT NULL DEFAULT TRUE
);

-- Immutable published versions. snapshot = full rule set at publish time.
CREATE TABLE rule_versions (
  id           SERIAL PRIMARY KEY,
  label        TEXT UNIQUE NOT NULL,          -- V1.0, V1.1 ...
  parent_id    INT REFERENCES rule_versions(id),
  snapshot     JSONB NOT NULL,
  summary      TEXT,
  published_by INT REFERENCES users(id),
  published_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE FUNCTION forbid_version_change() RETURNS trigger AS $$
BEGIN RAISE EXCEPTION 'rule_versions rows are immutable'; END $$ LANGUAGE plpgsql;
CREATE TRIGGER rule_versions_immutable BEFORE UPDATE OR DELETE ON rule_versions
  FOR EACH ROW EXECUTE FUNCTION forbid_version_change();

-- Single-row pointer to the active version (updated transactionally on publish / rollback).
CREATE TABLE active_version (
  singleton  BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
  version_id INT NOT NULL REFERENCES rule_versions(id),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE change_requests (
  id           SERIAL PRIMARY KEY,
  submitted_by INT NOT NULL REFERENCES users(id),
  status       TEXT NOT NULL DEFAULT 'DRAFT'
               CHECK (status IN ('DRAFT','PENDING_REVIEW','APPROVED','REJECTED','PUBLISHED')),
  title        TEXT NOT NULL,
  proposal     JSONB NOT NULL,                -- proposed rule / test-case change
  validation   JSONB,                         -- backend validation result
  base_version_id INT REFERENCES rule_versions(id),
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE approval_logs (
  id          SERIAL PRIMARY KEY,
  change_id   INT REFERENCES change_requests(id),
  version_id  INT REFERENCES rule_versions(id),
  actor_id    INT NOT NULL REFERENCES users(id),
  action      TEXT NOT NULL CHECK (action IN ('SUBMIT','APPROVE','REJECT','PUBLISH','ROLLBACK')),
  note        TEXT,
  at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE execution_logs (
  id          SERIAL PRIMARY KEY,
  user_id     INT REFERENCES users(id),
  version_id  INT NOT NULL REFERENCES rule_versions(id),   -- exact rule version used
  driver_id   INT REFERENCES drivers(id),
  sql_text    TEXT,
  status      TEXT,
  error       TEXT,
  expected    TEXT,
  actual      TEXT,
  at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Skill instructions kept centrally too, so nobody redistributes SKILL.md files by hand.
CREATE TABLE skills (
  name       TEXT PRIMARY KEY,
  content    TEXT NOT NULL,
  version_id INT REFERENCES rule_versions(id),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX ON change_requests(status);
CREATE INDEX ON execution_logs(version_id);
CREATE INDEX ON approval_logs(change_id);

-- Seed: vocabularies only. NO rules are seeded: import them from the real MD / help docs (see README).
INSERT INTO data_types(name) VALUES ('INTEGER'),('SMALLINT'),('BIGINT'),('DECIMAL'),('FLOAT'),('DOUBLE'),
  ('VARCHAR'),('CHAR'),('DATE'),('TIME'),('TIMESTAMP'),('BOOLEAN');
INSERT INTO operators(name,symbol) VALUES ('EQUALS','='),('NOT_EQUALS','!='),('GREATER_THAN','>'),('LESS_THAN','<'),
  ('GREATER_THAN_OR_EQUAL','>='),('LESS_THAN_OR_EQUAL','<='),('LIKE','LIKE'),('NOT_LIKE','NOT LIKE'),('IN','IN'),
  ('NOT_IN','NOT IN'),('BETWEEN','BETWEEN'),('IS_NULL','IS NULL'),('IS_NOT_NULL','IS NOT NULL');
INSERT INTO column_capabilities(name) VALUES ('Filterable'),('Sortable'),('Groupable'),('Selectable'),('Searchable');

-- V0 placeholder so the active pointer exists; the first real import publishes V1.0.
INSERT INTO rule_versions(label, snapshot, summary) VALUES ('V0.0', '{"rules":[],"test_cases":[]}', 'Empty baseline');
INSERT INTO active_version(version_id) SELECT id FROM rule_versions WHERE label='V0.0';

COMMIT;

-- Restricted read-only role for the MCP server. Run separately, replacing the password:
--   CREATE ROLE qa_mcp_reader LOGIN PASSWORD '<generate one>';
--   GRANT SELECT ON rule_versions, active_version, skills, test_case_templates, data_type_rules, data_types,
--         operators, column_capabilities, drivers TO qa_mcp_reader;
