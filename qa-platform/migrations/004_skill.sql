-- Every change request now says WHICH skill / feature it belongs to, so the admin can review it in context.
-- Allowed values: static-driver-testing, fix-provider-build, phase-2-provider-setup, qa-verify-ticket, all.
-- Existing requests keep skill = NULL (shown as 'unspecified'). Nothing published is touched.
-- Run once as the owner after 003 (admin/apply_004.py does this and skips if already applied).
BEGIN;

ALTER TABLE change_requests ADD COLUMN skill TEXT;

-- Internal helper (not granted to qa_mcp_app).
CREATE FUNCTION qa_check_skill(p_skill TEXT) RETURNS TEXT AS $$
DECLARE s TEXT := lower(btrim(coalesce(p_skill, '')));
BEGIN
  IF s NOT IN ('static-driver-testing','fix-provider-build','phase-2-provider-setup','qa-verify-ticket','all') THEN
    RAISE EXCEPTION 'skill is required, one of: static-driver-testing, fix-provider-build, phase-2-provider-setup, qa-verify-ticket, all (got: %)', coalesce(nullif(btrim(p_skill),''),'nothing');
  END IF;
  RETURN s;
END $$ LANGUAGE plpgsql;

DROP FUNCTION qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN,TEXT);
DROP FUNCTION qa_update_draft(TEXT,INT,JSONB,BOOLEAN,TEXT);

CREATE FUNCTION qa_submit_change(p_token TEXT, p_title TEXT, p_proposal JSONB, p_submit BOOLEAN, p_requested_by TEXT, p_skill TEXT) RETURNS JSONB AS $$
DECLARE u users; v JSONB; st TEXT; cid INT; who TEXT; sk TEXT;
BEGIN
  u := qa_user(p_token);
  who := btrim(coalesce(p_requested_by, ''));
  IF who = '' THEN RAISE EXCEPTION 'requested_by (the requester''s name) is required'; END IF;
  sk := qa_check_skill(p_skill);
  v := qa_validate(p_proposal);
  IF p_submit AND NOT (v->>'ok')::boolean THEN RAISE EXCEPTION 'validation failed: %', v->'errors'; END IF;
  st := CASE WHEN p_submit THEN 'PENDING_REVIEW' ELSE 'DRAFT' END;
  INSERT INTO change_requests(submitted_by,status,title,proposal,validation,base_version_id,requested_by,skill)
    VALUES (u.id, st, p_title, p_proposal, v, (SELECT version_id FROM active_version), who, sk) RETURNING id INTO cid;
  INSERT INTO approval_logs(change_id,actor_id,action,note) VALUES (cid,u.id,'SUBMIT', st || ' by ' || who || ' for ' || sk);
  RETURN jsonb_build_object('id', cid, 'status', st, 'requested_by', who, 'skill', sk, 'validation', v);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- p_skill NULL keeps the current value.
CREATE FUNCTION qa_update_draft(p_token TEXT, p_id INT, p_proposal JSONB, p_submit BOOLEAN, p_requested_by TEXT, p_skill TEXT DEFAULT NULL) RETURNS JSONB AS $$
DECLARE u users; c change_requests; v JSONB; st TEXT; who TEXT; sk TEXT;
BEGIN
  u := qa_user(p_token);
  who := btrim(coalesce(p_requested_by, ''));
  SELECT * INTO c FROM change_requests WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RAISE EXCEPTION 'change % not found', p_id; END IF;
  IF c.submitted_by <> u.id OR lower(coalesce(c.requested_by,'')) <> lower(who) THEN
    RAISE EXCEPTION 'forbidden: only the requester (%) can edit this change', coalesce(c.requested_by,'unknown'); END IF;
  IF c.status NOT IN ('DRAFT','PENDING_REVIEW') THEN RAISE EXCEPTION 'change is % and can no longer be edited', c.status; END IF;
  sk := CASE WHEN btrim(coalesce(p_skill,'')) = '' THEN c.skill ELSE qa_check_skill(p_skill) END;
  v := qa_validate(p_proposal);
  IF p_submit AND NOT (v->>'ok')::boolean THEN RAISE EXCEPTION 'validation failed: %', v->'errors'; END IF;
  st := CASE WHEN p_submit THEN 'PENDING_REVIEW' ELSE 'DRAFT' END;
  UPDATE change_requests SET proposal = p_proposal, validation = v, status = st, skill = sk, updated_at = now() WHERE id = p_id;
  INSERT INTO approval_logs(change_id,actor_id,action,note) VALUES (p_id,u.id,'SUBMIT','updated -> ' || st || ' by ' || who);
  RETURN jsonb_build_object('id', p_id, 'status', st, 'skill', sk, 'validation', v);
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- Same signature as 003; now also returns the skill.
CREATE OR REPLACE FUNCTION qa_my_changes(p_token TEXT, p_requested_by TEXT) RETURNS JSONB AS $$
DECLARE u users;
BEGIN
  u := qa_user(p_token);
  RETURN coalesce((SELECT jsonb_agg(jsonb_build_object('id',id,'status',status,'title',title,'requested_by',requested_by,
                                                       'skill',coalesce(skill,'unspecified'),'updated_at',updated_at) ORDER BY id DESC)
                   FROM change_requests
                   WHERE submitted_by = u.id
                     AND (btrim(coalesce(p_requested_by,'')) = '' OR lower(requested_by) = lower(btrim(p_requested_by)))), '[]');
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- Admin list shows the skill too.
CREATE OR REPLACE FUNCTION qa_pending(p_token TEXT) RETURNS JSONB AS $$
BEGIN
  PERFORM qa_require_admin(p_token);
  RETURN coalesce((SELECT jsonb_agg(jsonb_build_object('id',c.id,'status',c.status,'title',c.title,
            'requested_by', coalesce(c.requested_by, u.email), 'skill', coalesce(c.skill,'unspecified'), 'action',c.proposal->>'action',
            'validation_ok',c.validation->'ok','updated_at',c.updated_at) ORDER BY c.id)
          FROM change_requests c JOIN users u ON u.id = c.submitted_by WHERE c.status IN ('PENDING_REVIEW','APPROVED')), '[]');
END $$ LANGUAGE plpgsql SECURITY DEFINER SET search_path = public;

-- qa_change_details already returns to_jsonb(change_requests), so it includes the new skill column with no change.

REVOKE ALL ON FUNCTION qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN,TEXT,TEXT), qa_update_draft(TEXT,INT,JSONB,BOOLEAN,TEXT,TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION qa_submit_change(TEXT,TEXT,JSONB,BOOLEAN,TEXT,TEXT), qa_update_draft(TEXT,INT,JSONB,BOOLEAN,TEXT,TEXT) TO qa_mcp_app;

COMMIT;
