-- Shared team token: members use ONE common 'member' token and state who is requesting (free-text name).
-- The name is recorded on every change and in the audit log. Admin identity stays personal (own token).
-- Run once as the owner after 002.
BEGIN;

ALTER TABLE change_requests ADD COLUMN requested_by TEXT;

DROP FUNCTION qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN);
DROP FUNCTION qa_update_draft(TEXT,INT,JSONB,BOOLEAN);
DROP FUNCTION qa_my_changes(TEXT);

CREATE FUNCTION qa_submit_change(p_token TEXT, p_title TEXT, p_proposal JSONB, p_submit BOOLEAN, p_requested_by TEXT) RETURNS JSONB AS $$
DECLARE u users; v JSONB; st TEXT; cid INT; who TEXT;
BEGIN
  u := qa_user(p_token);
  who := btrim(coalesce(p_requested_by, ''));
  IF who = '' THEN RAISE EXCEPTION 'requested_by (the requester''s name) is required'; END IF;
  v := qa_validate(p_proposal);
  IF p_submit AND NOT (v->>'ok')::boolean THEN RAISE EXCEPTION 'validation failed: %', v->'errors'; END IF;
  st := CASE WHEN p_submit THEN 'PENDING_REVIEW' ELSE 'DRAFT' END;
  INSERT INTO change_requests(submitted_by,status,title,proposal,validation,base_version_id,requested_by)
    VALUES (u.id, st, p_title, p_proposal, v, (SELECT version_id FROM active_version), who) RETURNING id INTO cid;
  INSERT INTO approval_logs(change_id,actor_id,action,note) VALUES (cid,u.id,'SUBMIT', st || ' by ' || who);
  RETURN jsonb_build_object('id', cid, 'status', st, 'requested_by', who, 'validation', v);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

CREATE FUNCTION qa_update_draft(p_token TEXT, p_id INT, p_proposal JSONB, p_submit BOOLEAN, p_requested_by TEXT) RETURNS JSONB AS $$
DECLARE u users; c change_requests; v JSONB; st TEXT; who TEXT;
BEGIN
  u := qa_user(p_token);
  who := btrim(coalesce(p_requested_by, ''));
  SELECT * INTO c FROM change_requests WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'change % not found', p_id; END IF;
  IF c.submitted_by <> u.id OR lower(coalesce(c.requested_by,'')) <> lower(who) THEN
    RAISE EXCEPTION 'forbidden: only the requester (%) can edit this change', coalesce(c.requested_by,'unknown'); END IF;
  IF c.status NOT IN ('DRAFT','PENDING_REVIEW') THEN RAISE EXCEPTION 'change is % and can no longer be edited', c.status; END IF;
  v := qa_validate(p_proposal);
  IF p_submit AND NOT (v->>'ok')::boolean THEN RAISE EXCEPTION 'validation failed: %', v->'errors'; END IF;
  st := CASE WHEN p_submit THEN 'PENDING_REVIEW' ELSE 'DRAFT' END;
  UPDATE change_requests SET proposal = p_proposal, validation = v, status = st, updated_at = now() WHERE id = p_id;
  INSERT INTO approval_logs(change_id,actor_id,action,note) VALUES (p_id,u.id,'SUBMIT','updated -> ' || st || ' by ' || who);
  RETURN jsonb_build_object('id', p_id, 'status', st, 'validation', v);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- With a name: that person's requests. Without: everything submitted through this token.
CREATE FUNCTION qa_my_changes(p_token TEXT, p_requested_by TEXT) RETURNS JSONB AS $$
DECLARE u users;
BEGIN
  u := qa_user(p_token);
  RETURN coalesce((SELECT jsonb_agg(jsonb_build_object('id',id,'status',status,'title',title,'requested_by',requested_by,'updated_at',updated_at) ORDER BY id DESC)
                   FROM change_requests
                   WHERE submitted_by = u.id
                     AND (btrim(coalesce(p_requested_by,'')) = '' OR lower(requested_by) = lower(btrim(p_requested_by)))), '[]');
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- Admin list now shows who asked.
CREATE OR REPLACE FUNCTION qa_pending(p_token TEXT) RETURNS JSONB AS $$
BEGIN
  PERFORM qa_require_admin(p_token);
  RETURN coalesce((SELECT jsonb_agg(jsonb_build_object('id',c.id,'status',c.status,'title',c.title,
            'requested_by', coalesce(c.requested_by, u.email), 'action',c.proposal->>'action',
            'validation_ok',c.validation->'ok','updated_at',c.updated_at) ORDER BY c.id)
          FROM change_requests c JOIN users u ON u.id = c.submitted_by WHERE c.status IN ('PENDING_REVIEW','APPROVED')), '[]');
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

REVOKE ALL ON FUNCTION qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN,TEXT), qa_update_draft(TEXT,INT,JSONB,BOOLEAN,TEXT),
  qa_my_changes(TEXT,TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN,TEXT), qa_update_draft(TEXT,INT,JSONB,BOOLEAN,TEXT),
  qa_my_changes(TEXT,TEXT) TO qa_mcp_app;

COMMIT;
