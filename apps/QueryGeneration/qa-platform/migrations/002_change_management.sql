-- Phase 3: change requests, approval, publish, rollback. ALL authorization happens here, inside the database.
-- The MCP role (qa_mcp_app) gets SELECT on rule tables + EXECUTE on these functions and NO write grants,
-- so even someone holding that connection string cannot edit rules, versions or the active pointer directly.
BEGIN;

ALTER TABLE users ADD COLUMN token_hash TEXT UNIQUE;     -- sha256 hex of the personal token; token itself is never stored
ALTER TABLE users ADD COLUMN active BOOLEAN NOT NULL DEFAULT TRUE;

-- ---------- helpers ----------
CREATE FUNCTION qa_user(p_token TEXT) RETURNS users AS $$
DECLARE u users;
BEGIN
  IF p_token IS NULL OR p_token = '' THEN RAISE EXCEPTION 'unauthenticated: QA_TOKEN is not set'; END IF;
  SELECT * INTO u FROM users WHERE token_hash = encode(sha256(convert_to(p_token,'UTF8')),'hex') AND active;
  IF NOT FOUND THEN RAISE EXCEPTION 'unauthenticated: unknown or disabled token'; END IF;
  RETURN u;
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

CREATE FUNCTION qa_require_admin(p_token TEXT) RETURNS users AS $$
DECLARE u users;
BEGIN
  u := qa_user(p_token);
  IF u.role <> 'qa_admin' THEN RAISE EXCEPTION 'forbidden: QA admin role required'; END IF;
  RETURN u;
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- Proposal shapes:
--  {"action":"add_rule","driver":null|"Name","data_type":"VARCHAR","operator":"NOT_LIKE","capability":"Filterable","supported":true,"source":"doc/ticket"}
--  {"action":"add_test_case","driver":null|"Name","data_type":"VARCHAR","code":"X","title":"..","description":"..","expected":".."}
CREATE FUNCTION qa_validate(p JSONB) RETURNS JSONB AS $$
DECLARE
  errs JSONB := '[]'; warns JSONB := '[]'; act TEXT := p->>'action'; snap JSONB; ex JSONB;
  drv TEXT := NULLIF(p->>'driver','');
BEGIN
  SELECT v.snapshot INTO snap FROM active_version a JOIN rule_versions v ON v.id = a.version_id;
  IF drv IS NOT NULL AND NOT EXISTS (SELECT 1 FROM drivers WHERE name = drv) THEN
    errs := errs || jsonb_build_array('unknown driver: ' || drv);
  END IF;
  IF act = 'add_rule' THEN
    IF NOT EXISTS (SELECT 1 FROM data_types WHERE name = upper(coalesce(p->>'data_type',''))) THEN
      errs := errs || jsonb_build_array('unknown data type: ' || coalesce(p->>'data_type','(missing)')); END IF;
    IF NOT EXISTS (SELECT 1 FROM operators WHERE name = upper(coalesce(p->>'operator',''))) THEN
      errs := errs || jsonb_build_array('unknown operator: ' || coalesce(p->>'operator','(missing)')); END IF;
    IF NOT EXISTS (SELECT 1 FROM column_capabilities WHERE lower(name) = lower(coalesce(p->>'capability',''))) THEN
      errs := errs || jsonb_build_array('unknown capability: ' || coalesce(p->>'capability','(missing)')); END IF;
    IF coalesce(p->>'source','') = '' THEN
      errs := errs || jsonb_build_array('source (driver doc or ticket) is required; driver support must not be assumed'); END IF;
    SELECT r INTO ex FROM jsonb_array_elements(snap->'rules') r
      WHERE r->>'data_type' = upper(coalesce(p->>'data_type','')) AND r->>'operator' = upper(coalesce(p->>'operator',''))
        AND lower(r->>'capability') = lower(coalesce(p->>'capability',''))
        AND coalesce(r->>'driver','') = coalesce(drv,'') LIMIT 1;
    IF ex IS NOT NULL THEN
      IF coalesce((ex->>'supported')::boolean, TRUE) = coalesce((p->>'supported')::boolean, TRUE) THEN
        errs := errs || jsonb_build_array('rule already exists in the active version');
      ELSE
        errs := errs || jsonb_build_array('conflicts with the existing rule (supported=' || coalesce(ex->>'supported','true') || ')');
      END IF;
    END IF;
    warns := warns || jsonb_build_array('target driver support cannot be checked automatically: reviewer must confirm against the driver documentation / a real run');
  ELSIF act = 'add_test_case' THEN
    IF coalesce(p->>'code','') = '' OR coalesce(p->>'title','') = '' THEN
      errs := errs || jsonb_build_array('code and title are required'); END IF;
    IF coalesce(p->>'description','') = '' OR coalesce(p->>'expected','') = '' THEN
      errs := errs || jsonb_build_array('description and expected behaviour are required'); END IF;
    IF NULLIF(p->>'data_type','') IS NOT NULL AND NOT EXISTS (SELECT 1 FROM data_types WHERE name = upper(p->>'data_type')) THEN
      errs := errs || jsonb_build_array('unknown data type: ' || (p->>'data_type')); END IF;
    IF EXISTS (SELECT 1 FROM jsonb_array_elements(snap->'test_cases') t WHERE t->>'code' = p->>'code') THEN
      errs := errs || jsonb_build_array('test case code already exists'); END IF;
  ELSE
    errs := errs || jsonb_build_array('unknown action (use add_rule or add_test_case)');
  END IF;
  RETURN jsonb_build_object('ok', jsonb_array_length(errs) = 0, 'errors', errs, 'warnings', warns);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- ---------- member operations ----------
CREATE FUNCTION qa_submit_change(p_token TEXT, p_title TEXT, p_proposal JSONB, p_submit BOOLEAN DEFAULT TRUE) RETURNS JSONB AS $$
DECLARE u users; v JSONB; st TEXT; cid INT;
BEGIN
  u := qa_user(p_token);
  v := qa_validate(p_proposal);
  IF p_submit AND NOT (v->>'ok')::boolean THEN
    RAISE EXCEPTION 'validation failed: %', v->'errors'; END IF;
  st := CASE WHEN p_submit THEN 'PENDING_REVIEW' ELSE 'DRAFT' END;
  INSERT INTO change_requests(submitted_by,status,title,proposal,validation,base_version_id)
    VALUES (u.id, st, p_title, p_proposal, v, (SELECT version_id FROM active_version)) RETURNING id INTO cid;
  INSERT INTO approval_logs(change_id,actor_id,action,note) VALUES (cid,u.id,'SUBMIT',st);
  RETURN jsonb_build_object('id', cid, 'status', st, 'validation', v);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

CREATE FUNCTION qa_update_draft(p_token TEXT, p_id INT, p_proposal JSONB, p_submit BOOLEAN DEFAULT FALSE) RETURNS JSONB AS $$
DECLARE u users; c change_requests; v JSONB; st TEXT;
BEGIN
  u := qa_user(p_token);
  SELECT * INTO c FROM change_requests WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'change % not found', p_id; END IF;
  IF c.submitted_by <> u.id THEN RAISE EXCEPTION 'forbidden: only the submitter can edit this change'; END IF;
  IF c.status NOT IN ('DRAFT','PENDING_REVIEW') THEN RAISE EXCEPTION 'change is % and can no longer be edited', c.status; END IF;
  v := qa_validate(p_proposal);
  IF p_submit AND NOT (v->>'ok')::boolean THEN RAISE EXCEPTION 'validation failed: %', v->'errors'; END IF;
  st := CASE WHEN p_submit THEN 'PENDING_REVIEW' ELSE 'DRAFT' END;
  UPDATE change_requests SET proposal = p_proposal, validation = v, status = st, updated_at = now() WHERE id = p_id;
  INSERT INTO approval_logs(change_id,actor_id,action,note) VALUES (p_id,u.id,'SUBMIT','updated -> '||st);
  RETURN jsonb_build_object('id', p_id, 'status', st, 'validation', v);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

CREATE FUNCTION qa_validate_change(p_token TEXT, p_proposal JSONB) RETURNS JSONB AS $$
BEGIN PERFORM qa_user(p_token); RETURN qa_validate(p_proposal); END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

CREATE FUNCTION qa_my_changes(p_token TEXT) RETURNS JSONB AS $$
DECLARE u users;
BEGIN
  u := qa_user(p_token);
  RETURN coalesce((SELECT jsonb_agg(jsonb_build_object('id',id,'status',status,'title',title,'updated_at',updated_at) ORDER BY id DESC)
                   FROM change_requests WHERE submitted_by = u.id), '[]');
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- ---------- admin operations ----------
CREATE FUNCTION qa_pending(p_token TEXT) RETURNS JSONB AS $$
BEGIN
  PERFORM qa_require_admin(p_token);
  RETURN coalesce((SELECT jsonb_agg(jsonb_build_object('id',c.id,'status',c.status,'title',c.title,'submitted_by',u.email,
            'action',c.proposal->>'action','validation_ok',c.validation->'ok','updated_at',c.updated_at) ORDER BY c.id)
          FROM change_requests c JOIN users u ON u.id = c.submitted_by WHERE c.status IN ('PENDING_REVIEW','APPROVED')), '[]');
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- Admin: any change. Member: only their own.
CREATE FUNCTION qa_change_details(p_token TEXT, p_id INT) RETURNS JSONB AS $$
DECLARE u users; c change_requests; snap JSONB; ex JSONB; impact INT; p JSONB;
BEGIN
  u := qa_user(p_token);
  SELECT * INTO c FROM change_requests WHERE id = p_id;
  IF NOT FOUND THEN RAISE EXCEPTION 'change % not found', p_id; END IF;
  IF u.role <> 'qa_admin' AND c.submitted_by <> u.id THEN RAISE EXCEPTION 'forbidden'; END IF;
  p := c.proposal;
  SELECT v.snapshot INTO snap FROM active_version a JOIN rule_versions v ON v.id = a.version_id;
  SELECT r INTO ex FROM jsonb_array_elements(snap->'rules') r
    WHERE r->>'data_type' = upper(coalesce(p->>'data_type','')) AND r->>'operator' = upper(coalesce(p->>'operator',''))
      AND lower(r->>'capability') = lower(coalesce(p->>'capability','')) AND coalesce(r->>'driver','') = coalesce(p->>'driver','') LIMIT 1;
  SELECT count(*) INTO impact FROM jsonb_array_elements(snap->'rules') r WHERE r->>'data_type' = upper(coalesce(p->>'data_type',''));
  RETURN jsonb_build_object('change', to_jsonb(c), 'existing_rule', ex, 'proposed', p,
         'validation_now', qa_validate(p), 'impact', jsonb_build_object('existing_rules_for_data_type', impact),
         'history', (SELECT coalesce(jsonb_agg(to_jsonb(a) ORDER BY a.id),'[]') FROM approval_logs a WHERE a.change_id = p_id));
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

CREATE FUNCTION qa_decide(p_token TEXT, p_id INT, p_approve BOOLEAN, p_note TEXT DEFAULT '') RETURNS JSONB AS $$
DECLARE u users; c change_requests; v JSONB;
BEGIN
  u := qa_require_admin(p_token);
  SELECT * INTO c FROM change_requests WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'change % not found', p_id; END IF;
  IF c.status <> 'PENDING_REVIEW' THEN RAISE EXCEPTION 'change is %, only PENDING_REVIEW can be decided', c.status; END IF;
  IF p_approve THEN
    v := qa_validate(c.proposal);
    IF NOT (v->>'ok')::boolean THEN RAISE EXCEPTION 'cannot approve, validation failed: %', v->'errors'; END IF;
    UPDATE change_requests SET status='APPROVED', validation=v, updated_at=now() WHERE id=p_id;
  ELSE
    IF coalesce(p_note,'') = '' THEN RAISE EXCEPTION 'a rejection reason is required'; END IF;
    UPDATE change_requests SET status='REJECTED', updated_at=now() WHERE id=p_id;
  END IF;
  INSERT INTO approval_logs(change_id,actor_id,action,note) VALUES (p_id,u.id,CASE WHEN p_approve THEN 'APPROVE' ELSE 'REJECT' END,p_note);
  RETURN jsonb_build_object('id',p_id,'status',CASE WHEN p_approve THEN 'APPROVED' ELSE 'REJECTED' END);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- Rebuilds the normalized mirror tables from a snapshot (the snapshot is the source of truth).
CREATE FUNCTION qa_sync_mirror(snap JSONB) RETURNS VOID AS $$
BEGIN
  DELETE FROM data_type_rules;
  DELETE FROM test_case_templates;
  INSERT INTO data_type_rules(driver_id,data_type_id,operator_id,capability_id,supported,source)
    SELECT (SELECT id FROM drivers WHERE name = r->>'driver'), dt.id, o.id, c.id, coalesce((r->>'supported')::boolean, TRUE), r->>'source'
    FROM jsonb_array_elements(snap->'rules') r
    JOIN data_types dt ON dt.name = r->>'data_type' JOIN operators o ON o.name = r->>'operator'
    JOIN column_capabilities c ON lower(c.name) = lower(r->>'capability');
  INSERT INTO test_case_templates(code,driver_id,data_type_id,title,description,expected)
    SELECT t->>'code', (SELECT id FROM drivers WHERE name = t->>'driver'), (SELECT id FROM data_types WHERE name = upper(t->>'data_type')),
           t->>'title', t->>'description', t->>'expected'
    FROM jsonb_array_elements(snap->'test_cases') t;
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

CREATE FUNCTION qa_next_label() RETURNS TEXT AS $$
DECLARE cur TEXT; maj INT; mn INT; lbl TEXT;
BEGIN
  SELECT v.label INTO cur FROM active_version a JOIN rule_versions v ON v.id = a.version_id;
  maj := split_part(substr(cur,2),'.',1)::int; mn := split_part(substr(cur,2),'.',2)::int;
  LOOP
    mn := mn + 1; lbl := 'V' || maj || '.' || mn;
    EXIT WHEN NOT EXISTS (SELECT 1 FROM rule_versions WHERE label = lbl);
  END LOOP;
  RETURN lbl;
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

CREATE FUNCTION qa_publish(p_token TEXT, p_id INT) RETURNS JSONB AS $$
DECLARE u users; c change_requests; v JSONB; snap JSONB; p JSONB; lbl TEXT; vid INT; act_id INT; entry JSONB;
BEGIN
  u := qa_require_admin(p_token);
  SELECT version_id INTO act_id FROM active_version FOR UPDATE;          -- serialize publishers
  SELECT * INTO c FROM change_requests WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'change % not found', p_id; END IF;
  IF c.status <> 'APPROVED' THEN RAISE EXCEPTION 'change is %, only APPROVED can be published', c.status; END IF;
  p := c.proposal;
  v := qa_validate(p);                                                    -- mandatory re-validation against the CURRENT active version
  IF NOT (v->>'ok')::boolean THEN RAISE EXCEPTION 'cannot publish, validation failed now: %', v->'errors'; END IF;
  SELECT snapshot INTO snap FROM rule_versions WHERE id = act_id;
  IF p->>'action' = 'add_rule' THEN
    entry := jsonb_build_object('driver', NULLIF(p->>'driver',''), 'data_type', upper(p->>'data_type'), 'operator', upper(p->>'operator'),
        'capability', (SELECT name FROM column_capabilities WHERE lower(name) = lower(p->>'capability')),
        'supported', coalesce((p->>'supported')::boolean, TRUE), 'source', p->>'source');
    snap := jsonb_set(snap, '{rules}', coalesce(snap->'rules','[]') || jsonb_build_array(entry));
  ELSE
    entry := jsonb_build_object('driver', NULLIF(p->>'driver',''), 'data_type', NULLIF(upper(p->>'data_type'),''), 'code', p->>'code',
        'title', p->>'title', 'description', p->>'description', 'expected', p->>'expected');
    snap := jsonb_set(snap, '{test_cases}', coalesce(snap->'test_cases','[]') || jsonb_build_array(entry));
  END IF;
  lbl := qa_next_label();
  INSERT INTO rule_versions(label,parent_id,snapshot,summary,published_by) VALUES (lbl, act_id, snap, c.title, u.id) RETURNING id INTO vid;
  PERFORM qa_sync_mirror(snap);
  UPDATE active_version SET version_id = vid, updated_at = now();
  UPDATE change_requests SET status = 'PUBLISHED', updated_at = now() WHERE id = p_id;
  INSERT INTO approval_logs(change_id,version_id,actor_id,action,note) VALUES (p_id,vid,u.id,'PUBLISH',lbl);
  RETURN jsonb_build_object('published', lbl, 'change_id', p_id);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- Rollback = publish a NEW version whose snapshot equals an earlier one. History is never deleted.
CREATE FUNCTION qa_rollback(p_token TEXT, p_label TEXT, p_note TEXT DEFAULT '') RETURNS JSONB AS $$
DECLARE u users; t rule_versions; lbl TEXT; vid INT; act_id INT;
BEGIN
  u := qa_require_admin(p_token);
  SELECT version_id INTO act_id FROM active_version FOR UPDATE;
  SELECT * INTO t FROM rule_versions WHERE label = p_label;
  IF NOT FOUND THEN RAISE EXCEPTION 'version % not found', p_label; END IF;
  lbl := qa_next_label();
  INSERT INTO rule_versions(label,parent_id,snapshot,summary,published_by)
    VALUES (lbl, act_id, t.snapshot, 'Rollback to ' || p_label || CASE WHEN p_note <> '' THEN ': ' || p_note ELSE '' END, u.id) RETURNING id INTO vid;
  PERFORM qa_sync_mirror(t.snapshot);
  UPDATE active_version SET version_id = vid, updated_at = now();
  INSERT INTO approval_logs(version_id,actor_id,action,note) VALUES (vid,u.id,'ROLLBACK','to '||p_label);
  RETURN jsonb_build_object('published', lbl, 'restored_from', p_label);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- Lock everything down, then grant only what the MCP role needs.
REVOKE ALL ON FUNCTION qa_user(TEXT), qa_require_admin(TEXT), qa_validate(JSONB), qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN),
  qa_update_draft(TEXT,INT,JSONB,BOOLEAN), qa_validate_change(TEXT,JSONB), qa_my_changes(TEXT), qa_pending(TEXT),
  qa_change_details(TEXT,INT), qa_decide(TEXT,INT,BOOLEAN,TEXT), qa_sync_mirror(JSONB), qa_next_label(),
  qa_publish(TEXT,INT), qa_rollback(TEXT,TEXT,TEXT) FROM PUBLIC;

COMMIT;

-- Run once (replace the password). Replaces the Phase 1 read-only role; no write access to any table, no access to users.
--   CREATE ROLE qa_mcp_app LOGIN PASSWORD '<generate>';
--   GRANT SELECT ON rule_versions, active_version, skills, test_case_templates, data_type_rules, data_types,
--         operators, column_capabilities, drivers TO qa_mcp_app;
--   GRANT EXECUTE ON FUNCTION qa_validate_change(TEXT,JSONB), qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN),
--         qa_update_draft(TEXT,INT,JSONB,BOOLEAN), qa_my_changes(TEXT), qa_pending(TEXT), qa_change_details(TEXT,INT),
--         qa_decide(TEXT,INT,BOOLEAN,TEXT), qa_publish(TEXT,INT), qa_rollback(TEXT,TEXT,TEXT) TO qa_mcp_app;
--   -- (qa_user, qa_require_admin, qa_validate, qa_sync_mirror, qa_next_label stay internal: NOT granted.)
