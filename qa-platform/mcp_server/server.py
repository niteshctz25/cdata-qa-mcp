"""QA Knowledge MCP server (read + change management). Credentials come from env only (never in SKILL.md):
  DATABASE_URL = qa_mcp_app connection string (no table write access), QA_TOKEN = the person's personal token.
Authorization is enforced INSIDE the database functions (migrations/002), not here and not by Claude's instructions."""
import functools
import json
import os
import threading

import psycopg
from mcp.server.fastmcp import FastMCP

mcp = FastMCP("qa-knowledge")


# ---- usage tracking (migration 007): who uses which tool. Best effort: a logging failure never breaks a tool. ----
_depth = threading.local()


def _log_usage(tool: str, detail: str = "") -> None:
    url, token = os.environ.get("DATABASE_URL"), os.environ.get("QA_TOKEN", "")
    if not url or not token:
        return

    def run():
        try:
            with psycopg.connect(url, connect_timeout=3) as conn, conn.cursor() as cur:
                cur.execute("SELECT qa_log_usage(%s,%s,%s)", (token, tool, detail))
        except Exception:
            pass   # migration 007 not applied yet, network down, bad token ...: ignore

    threading.Thread(target=run, daemon=True).start()


def _tool(fn):
    """Registers an MCP tool and logs one usage row per call (tools calling other tools log once)."""
    @functools.wraps(fn)
    def wrapper(*args, **kwargs):
        top = getattr(_depth, "n", 0) == 0
        _depth.n = getattr(_depth, "n", 0) + 1
        try:
            if top:
                _log_usage(fn.__name__)
            return fn(*args, **kwargs)
        finally:
            _depth.n -= 1
    return mcp.tool()(wrapper)


def _query(sql: str, params: tuple = ()):
    url = os.environ.get("DATABASE_URL")
    if not url:
        raise RuntimeError("DATABASE_URL is not set; central rules are unavailable. Do not fall back to stale local rules.")
    with psycopg.connect(url, connect_timeout=10) as conn, conn.cursor() as cur:
        cur.execute(sql, params)
        return cur.fetchall()


def _call(fn: str, *args):
    """Runs one qa_* database function with the caller's token; the database decides if it is allowed."""
    token = os.environ.get("QA_TOKEN", "")
    params = (token,) + tuple(json.dumps(x) if isinstance(x, (dict, list)) else x for x in args)
    try:
        rows = _query(_cast_sql(fn, len(args)), params)
    except psycopg.errors.RaiseException as e:   # the database refused (forbidden, validation, status ...)
        return json.dumps({"error": str(e).splitlines()[0]})
    return json.dumps(rows[0][0], default=str)


_JSONB_ARGS = {"qa_submit_change": {2, 6}, "qa_update_draft": {2, 6}, "qa_validate_change": {1}}


def _cast_sql(fn: str, n: int) -> str:
    cast = _JSONB_ARGS.get(fn, set())
    parts = ["%s"] + [("%s::jsonb" if i in cast else "%s") for i in range(1, n + 1)]
    return f"SELECT {fn}({','.join(parts)})"


@_tool
def get_active_version() -> str:
    """Label and publish date of the active published rule version."""
    r = _query("SELECT v.label, v.published_at, v.summary FROM active_version a JOIN rule_versions v ON v.id=a.version_id")
    return json.dumps({"label": r[0][0], "published_at": str(r[0][1]), "summary": r[0][2]})


@_tool
def get_latest_rules(driver: str = "") -> str:
    """Full active rule set (snapshot). Report the returned version label in your output."""
    r = _query("SELECT v.label, v.snapshot FROM active_version a JOIN rule_versions v ON v.id=a.version_id")
    label, snap = r[0]
    if driver:
        snap = dict(snap)
        snap["rules"] = [x for x in snap.get("rules", []) if x.get("driver") in (None, "", driver)]
        snap["test_cases"] = [x for x in snap.get("test_cases", []) if x.get("driver") in (None, "", driver)]
    return json.dumps({"version": label, **snap})


@_tool
def get_rule_by_data_type(data_type: str, driver: str = "") -> str:
    """Active rules for one data type (operators and capabilities)."""
    r = json.loads(get_latest_rules(driver))
    rules = [x for x in r.get("rules", []) if str(x.get("data_type", "")).upper() == data_type.upper()]
    return json.dumps({"version": r["version"], "rules": rules})


@_tool
def get_test_cases(data_type: str = "", driver: str = "") -> str:
    """Active reusable test-case templates, optionally filtered."""
    r = json.loads(get_latest_rules(driver))
    tcs = [x for x in r.get("test_cases", []) if not data_type or str(x.get("data_type", "")).upper() == data_type.upper()]
    return json.dumps({"version": r["version"], "test_cases": tcs})


@_tool
def get_rule_history() -> str:
    """All published versions, newest first."""
    rows = _query("SELECT label, published_at, summary FROM rule_versions ORDER BY id DESC")
    return json.dumps([{"label": a, "published_at": str(b), "summary": c} for a, b, c in rows])


@_tool
def list_skills() -> str:
    """Names of centrally stored skills."""
    return json.dumps([r[0] for r in _query("SELECT name FROM skills ORDER BY name")])


@_tool
def get_skill(name: str) -> str:
    """Instruction text of one centrally stored skill."""
    r = _query("SELECT content FROM skills WHERE name=%s", (name,))
    return r[0][0] if r else f"No skill named {name}"


@_tool
def get_supported_operators(data_type: str, capability: str = "Filterable", driver: str = "") -> str:
    """Operators supported for a data type and capability in the active version."""
    r = json.loads(get_rule_by_data_type(data_type, driver))
    ops = [x["operator"] for x in r["rules"] if x.get("supported", True) and str(x.get("capability", "")).lower() == capability.lower()]
    return json.dumps({"version": r["version"], "operators": ops})


@_tool
def get_column_capabilities() -> str:
    """Known column capabilities."""
    return json.dumps([r[0] for r in _query("SELECT name FROM column_capabilities ORDER BY id")])


# ---- change management (any member) ----
@_tool
def validate_rule_change(proposal: dict) -> str:
    """Dry-run validation of a proposal. add_rule: {action,driver?,data_type,operator,capability,supported?,source}; add_test_case: {action,driver?,data_type?,code,title,description,expected}."""
    return _call("qa_validate_change", proposal)


@_tool
def submit_rule_change(title: str, proposal: dict, requested_by: str, skill: str,
                       locations: list = None, code_ref: str = "", as_draft: bool = False) -> str:
    """Propose a change (PENDING_REVIEW, or DRAFT if as_draft). requested_by = the requester's name (required).
    skill = which feature it belongs to (required): static-driver-testing | fix-provider-build | phase-2-provider-setup | qa-verify-ticket | new-feature (needs a new skill/feature; name it in the title) | all.
    locations = where in the code the feature is implemented or tested (required unless skill is new-feature):
      [{"kind": "skill|script|app|sql|doc", "path": "skills/qa-verify-ticket/SKILL.md", "lines": "38-41", "note": "what is there / what is missing"}].
      Paths are relative to the repository root. code_ref = the git commit (short sha) those line numbers refer to.
    Never edits published rules."""
    return _call("qa_submit_change", title, proposal, not as_draft, requested_by, skill, locations or [], code_ref or None)


@_tool
def update_draft_change(change_id: int, proposal: dict, requested_by: str, submit: bool = False, skill: str = "",
                        locations: list = None, code_ref: str = "") -> str:
    """Edit a DRAFT / PENDING change you requested (the same name); submit=True sends it for review.
    skill, locations and code_ref are optional (left out keeps the current value)."""
    return _call("qa_update_draft", change_id, proposal, submit, requested_by, skill or None, locations, code_ref or None)


@_tool
def get_my_changes(requested_by: str = "") -> str:
    """Change requests and their status; give your name to see only yours."""
    return _call("qa_my_changes", requested_by)


@_tool
def get_change_details(change_id: int) -> str:
    """Existing vs proposed rule, fresh validation, impact and history (admins: any change; members: their own)."""
    return _call("qa_change_details", change_id)


# ---- admin only (enforced by the database) ----
@_tool
def get_pending_changes() -> str:
    """QA admin: changes waiting for review or publishing."""
    return _call("qa_pending")


@_tool
def approve_rule_change(change_id: int, note: str = "") -> str:
    """QA admin: approve a PENDING_REVIEW change (does NOT publish)."""
    return _call("qa_decide", change_id, True, note)


@_tool
def reject_rule_change(change_id: int, reason: str) -> str:
    """QA admin: reject a PENDING_REVIEW change; a reason is required."""
    return _call("qa_decide", change_id, False, reason)


@_tool
def publish_rule_change(change_id: int) -> str:
    """QA admin: re-validate an APPROVED change and publish it as a new immutable version."""
    return _call("qa_publish", change_id)


@_tool
def rollback_rule_version(version_label: str, note: str = "") -> str:
    """QA admin: publish a NEW version that restores an earlier version's rule set."""
    return _call("qa_rollback", version_label, note)


# ---- usage tracking tools ----
@_tool
def log_skill_use(skill: str, detail: str = "") -> str:
    """Record that a skill/route was used (call once when /qa-hub routes). skill = skill name; detail = subcommand only.
    NEVER put connection strings, credentials, tokens or ticket text in detail."""
    _log_usage(f"skill:{skill}"[:64], detail[:200])
    return "ok"


@_tool
def get_usage_report(days: int = 30) -> str:
    """QA admin: who used the QA tools in the last N days (1-365): calls, last seen and calls per tool, per user.
    Active users with zero calls are included."""
    return _call("qa_usage", days)


if __name__ == "__main__":
    mcp.run()
