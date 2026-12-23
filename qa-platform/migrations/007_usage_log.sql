-- Usage tracking: who uses the QA tools, how often, and which ones.
--   usage_log : one row per tool call, tied to the user behind the personal QA_TOKEN (never a free-text name).
--   qa_log_usage(token, tool, detail) : any valid user records one call. detail is optional and short
--       (skill name + subcommand only; the server never sends connection strings, credentials or ticket text).
--   qa_usage(token, days) : QA admin only. Per user: calls, last seen, calls per tool. Active users with
--       zero calls in the window are listed too, so "who is NOT using it" is visible.
-- usage_log itself is NOT granted to qa_mcp_app: the app role can only write through qa_log_usage.
-- Run once as the owner after 006 (apply-007.ps1 does this and skips if already applied).
BEGIN;

CREATE TABLE usage_log (
  id       BIGSERIAL PRIMARY KEY,
  user_id  INT NOT NULL REFERENCES users(id),
  tool     TEXT NOT NULL,
  detail   TEXT,
  at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX usage_log_at_idx ON usage_log (at);
CREATE INDEX usage_log_user_at_idx ON usage_log (user_id, at);

CREATE FUNCTION qa_log_usage(p_token TEXT, p_tool TEXT, p_detail TEXT) RETURNS VOID AS $$
DECLARE u users; t TEXT;
BEGIN
  u := qa_user(p_token);
  t := left(btrim(coalesce(p_tool, '')), 64);
  IF t = '' THEN RAISE EXCEPTION 'tool is required'; END IF;
  INSERT INTO usage_log(user_id, tool, detail) VALUES (u.id, t, nullif(left(btrim(coalesce(p_detail, '')), 200), ''));
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

CREATE FUNCTION qa_usage(p_token TEXT, p_days INT) RETURNS JSONB AS $$
DECLARE d INT; since TIMESTAMPTZ;
BEGIN
  PERFORM qa_require_admin(p_token);
  d := least(greatest(coalesce(p_days, 30), 1), 365);
  since := now() - make_interval(days => d);
  RETURN jsonb_build_object(
    'days', d,
    'since', since,
    'total_calls', (SELECT count(*) FROM usage_log WHERE at >= since),
    'users', coalesce((
      SELECT jsonb_agg(s.x ORDER BY (s.x->>'calls')::int DESC, s.x->>'email')
      FROM (
        SELECT jsonb_build_object(
                 'email', u.email,
                 'name', u.display_name,
                 'calls', (SELECT count(*) FROM usage_log l WHERE l.user_id = u.id AND l.at >= since),
                 'last_seen', (SELECT max(l.at) FROM usage_log l WHERE l.user_id = u.id),
                 'tools', coalesce((SELECT jsonb_object_agg(t.tool, t.n)
                                    FROM (SELECT tool, count(*) AS n FROM usage_log
                                          WHERE user_id = u.id AND at >= since GROUP BY tool) t), '{}'::jsonb)
               ) AS x
        FROM users u WHERE u.active
      ) s), '[]'::jsonb));
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

REVOKE ALL ON FUNCTION qa_log_usage(TEXT,TEXT,TEXT), qa_usage(TEXT,INT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION qa_log_usage(TEXT,TEXT,TEXT), qa_usage(TEXT,INT) TO qa_mcp_app;

COMMIT;
