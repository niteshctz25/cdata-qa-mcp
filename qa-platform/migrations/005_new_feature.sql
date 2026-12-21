-- Adds 'new-feature' to the allowed skill values: for an idea that belongs to no existing skill (a new skill or feature).
-- The proposal title / description should then name the new feature. Nothing else changes.
CREATE OR REPLACE FUNCTION qa_check_skill(p_skill TEXT) RETURNS TEXT AS $$
DECLARE s TEXT := lower(btrim(coalesce(p_skill, '')));
BEGIN
  IF s NOT IN ('static-driver-testing','fix-provider-build','phase-2-provider-setup','qa-verify-ticket','new-feature','all') THEN
    RAISE EXCEPTION 'skill is required, one of: static-driver-testing, fix-provider-build, phase-2-provider-setup, qa-verify-ticket, new-feature, all (got: %)', coalesce(nullif(btrim(p_skill),''),'nothing');
  END IF;
  RETURN s;
END $$ LANGUAGE plpgsql;
