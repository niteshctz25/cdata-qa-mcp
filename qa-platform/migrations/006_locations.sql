-- Every change request now carries WHERE in the code the feature lives: a list of locations
-- {kind, path, lines, note} plus the git commit the line numbers refer to (code_ref).
--   kind  : skill | script | app | sql | doc
--   path  : repo-relative (no drive letter, no leading slash, no '..') so no local user names leak
--   lines : "120-140" or "12,40-52"
--   note  : what is there and what coverage is missing
-- Required when a request is submitted, except for skill = 'new-feature' (nothing exists yet).
-- Drafts may be incomplete. Existing requests keep NULL (shown as none). Nothing published is touched.
-- Run once as the owner after 005 (apply-006.ps1 does this and skips if already applied).
BEGIN;

ALTER TABLE change_requests ADD COLUMN locations JSONB;
ALTER TABLE change_requests ADD COLUMN code_ref TEXT;

-- Internal helper (not granted to qa_mcp_app). Raises a plain message naming the first problem.
CREATE FUNCTION qa_check_locations(p_locations JSONB, p_skill TEXT, p_code_ref TEXT) RETURNS VOID AS $$
DECLARE i INT := 0; e JSONB; n INT;
BEGIN
  IF p_locations IS NULL OR jsonb_typeof(p_locations) <> 'array' THEN
    RAISE EXCEPTION 'locations must be a list of {kind, path, lines, note}'; END IF;
  n := jsonb_array_length(p_locations);
  IF n = 0 THEN
    IF p_skill = 'new-feature' THEN RETURN; END IF;
    RAISE EXCEPTION 'locations are required: give the file, exact lines and a note for where this feature is implemented or tested (only new-feature may leave them empty)';
  END IF;
  IF n > 20 THEN RAISE EXCEPTION 'at most 20 locations per request'; END IF;
  IF coalesce(p_code_ref, '') !~ '^[0-9a-f]{7,40}$' THEN
    RAISE EXCEPTION 'code_ref is required: the git commit (7-40 hex characters) the line numbers refer to'; END IF;
  FOR e IN SELECT * FROM jsonb_array_elements(p_locations) LOOP
    i := i + 1;
    IF jsonb_typeof(e) <> 'object' THEN RAISE EXCEPTION 'location %: must be an object', i; END IF;
    IF coalesce(e->>'kind','') NOT IN ('skill','script','app','sql','doc') THEN
      RAISE EXCEPTION 'location %: kind must be skill, script, app, sql or doc', i; END IF;
    IF btrim(coalesce(e->>'path','')) = '' OR (e->>'path') ~ '^([A-Za-z]:|/|\\)' OR (e->>'path') ~ '\.\.' THEN
      RAISE EXCEPTION 'location %: path must be relative to the repository root (no drive letter, no leading slash, no ..)', i; END IF;
    IF coalesce(e->>'lines','') !~ '^[0-9]+(-[0-9]+)?(,[0-9]+(-[0-9]+)?)*$' THEN
      RAISE EXCEPTION 'location %: lines must look like 120-140 or 12,40-52', i; END IF;
    IF btrim(coalesce(e->>'note','')) = '' THEN
      RAISE EXCEPTION 'location %: note is required (what is there, what is missing)', i; END IF;
  END LOOP;
END $$ LANGUAGE plpgsql;

DROP FUNCTION qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN,TEXT,TEXT);
DROP FUNCTION qa_update_draft(TEXT,INT,JSONB,BOOLEAN,TEXT,TEXT);

CREATE FUNCTION qa_submit_change(p_token TEXT, p_title TEXT, p_proposal JSONB, p_submit BOOLEAN, p_requested_by TEXT,
                                 p_skill TEXT, p_locations JSONB, p_code_ref TEXT) RETURNS JSONB AS $$
DECLARE u users; v JSONB; st TEXT; cid INT; who TEXT; sk TEXT; loc JSONB; ref TEXT;
BEGIN
  u := qa_user(p_token);
  who := btrim(coalesce(p_requested_by, ''));
  IF who = '' THEN RAISE EXCEPTION 'requested_by (the requester''s name) is required'; END IF;
  sk := qa_check_skill(p_skill);
  loc := coalesce(p_locations, '[]'::jsonb);
  ref := nullif(lower(btrim(coalesce(p_code_ref, ''))), '');
  IF p_submit THEN PERFORM qa_check_locations(loc, sk, ref); END IF;
  v := qa_validate(p_proposal);
  IF p_submit AND NOT (v->>'ok')::boolean THEN RAISE EXCEPTION 'validation failed: %', v->'errors'; END IF;
  st := CASE WHEN p_submit THEN 'PENDING_REVIEW' ELSE 'DRAFT' END;
  INSERT INTO change_requests(submitted_by,status,title,proposal,validation,base_version_id,requested_by,skill,locations,code_ref)
    VALUES (u.id, st, p_title, p_proposal, v, (SELECT version_id FROM active_version), who, sk, loc, ref) RETURNING id INTO cid;
  INSERT INTO approval_logs(change_id,actor_id,action,note)
    VALUES (cid,u.id,'SUBMIT', st || ' by ' || who || ' for ' || sk || ' (' || jsonb_array_length(loc) || ' locations)');
  RETURN jsonb_build_object('id', cid, 'status', st, 'requested_by', who, 'skill', sk,
                            'locations', jsonb_array_length(loc), 'validation', v);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- NULL skill / locations / code_ref keep the current values.
CREATE FUNCTION qa_update_draft(p_token TEXT, p_id INT, p_proposal JSONB, p_submit BOOLEAN, p_requested_by TEXT,
                                p_skill TEXT DEFAULT NULL, p_locations JSONB DEFAULT NULL, p_code_ref TEXT DEFAULT NULL) RETURNS JSONB AS $$
DECLARE u users; c change_requests; v JSONB; st TEXT; who TEXT; sk TEXT; loc JSONB; ref TEXT;
BEGIN
  u := qa_user(p_token);
  who := btrim(coalesce(p_requested_by, ''));
  SELECT * INTO c FROM change_requests WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'change % not found', p_id; END IF;
  IF c.submitted_by <> u.id OR lower(coalesce(c.requested_by,'')) <> lower(who) THEN
    RAISE EXCEPTION 'forbidden: only the requester (%) can edit this change', coalesce(c.requested_by,'unknown'); END IF;
  IF c.status NOT IN ('DRAFT','PENDING_REVIEW') THEN RAISE EXCEPTION 'change is % and can no longer be edited', c.status; END IF;
  sk  := CASE WHEN btrim(coalesce(p_skill,'')) = '' THEN c.skill ELSE qa_check_skill(p_skill) END;
  loc := coalesce(p_locations, c.locations, '[]'::jsonb);
  ref := coalesce(nullif(lower(btrim(coalesce(p_code_ref,''))), ''), c.code_ref);
  IF p_submit THEN PERFORM qa_check_locations(loc, sk, ref); END IF;
  v := qa_validate(p_proposal);
  IF p_submit AND NOT (v->>'ok')::boolean THEN RAISE EXCEPTION 'validation failed: %', v->'errors'; END IF;
  st := CASE WHEN p_submit THEN 'PENDING_REVIEW' ELSE 'DRAFT' END;
  UPDATE change_requests SET proposal = p_proposal, validation = v, status = st, skill = sk, locations = loc, code_ref = ref, updated_at = now()
    WHERE id = p_id;
  INSERT INTO approval_logs(change_id,actor_id,action,note) VALUES (p_id,u.id,'SUBMIT','updated -> ' || st || ' by ' || who);
  RETURN jsonb_build_object('id', p_id, 'status', st, 'skill', sk, 'locations', jsonb_array_length(loc), 'validation', v);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- Admin list shows how many locations each request carries.
CREATE OR REPLACE FUNCTION qa_pending(p_token TEXT) RETURNS JSONB AS $$
BEGIN
  PERFORM qa_require_admin(p_token);
  RETURN coalesce((SELECT jsonb_agg(jsonb_build_object('id',c.id,'status',c.status,'title',c.title,
            'requested_by', coalesce(c.requested_by, u.email), 'skill', coalesce(c.skill,'unspecified'),
            'locations', jsonb_array_length(coalesce(c.locations,'[]'::jsonb)), 'action',c.proposal->>'action',
            'validation_ok',c.validation->'ok','updated_at',c.updated_at) ORDER BY c.id)
          FROM change_requests c JOIN users u ON u.id = c.submitted_by WHERE c.status IN ('PENDING_REVIEW','APPROVED')), '[]');
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- qa_change_details already returns to_jsonb(change_requests), so locations and code_ref appear with no change.

REVOKE ALL ON FUNCTION qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN,TEXT,TEXT,JSONB,TEXT),
  qa_update_draft(TEXT,INT,JSONB,BOOLEAN,TEXT,TEXT,JSONB,TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN,TEXT,TEXT,JSONB,TEXT),
  qa_update_draft(TEXT,INT,JSONB,BOOLEAN,TEXT,TEXT,JSONB,TEXT) TO qa_mcp_app;

COMMIT;
