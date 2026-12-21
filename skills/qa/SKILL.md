---
name: qa
description: Easy commands for the central QA rules (qa-knowledge MCP). Use /qa status|cases|skills|operators|history|propose|mine|pending|approve|reject|publish|rollback|help. Reads approved rules, proposes changes, and (admins) reviews and publishes them.
---

Use ONLY the `qa-knowledge` MCP tools (names start `mcp__qa-knowledge__`). If they are missing, say: "qa-knowledge is not active in this session. Run `claude mcp list`; if it is missing run `.\register-mcp.ps1` in cdata-qa-mcp\qa-platform, then start a NEW session." Never guess rules and never use old local copies of rules. Always state the rule version a result came from. If a tool returns `{"error": ...}`, show the error plainly.

Route by the first word after /qa (no word = `help`):

| Command | Action |
|---|---|
| `status` | `get_active_version`; report label, date, summary, and that the connection works |
| `cases [datatype] [driver]` | `get_test_cases`; show a short table: code, title, expected |
| `skills` | `list_skills`; offer `get_skill <name>` to show one |
| `operators <datatype> [capability]` | `get_supported_operators` |
| `rules <datatype>` | `get_rule_by_data_type` |
| `capabilities` | `get_column_capabilities` |
| `history` | `get_rule_history` |
| `propose <text>` | Ask who is requesting (the person's name) unless it was given earlier in this session; pass it as `requested_by`. Also ask where it should be implemented (REQUIRED, pick one: `static-driver-testing` = driver testing, `phase-2-provider-setup` = test failures, `fix-provider-build` = build failures, `qa-verify-ticket` = JDBC ticket verification, `new-feature` = a new skill or feature that does not exist yet, or `all`); for `new-feature` ask for a short name and put it in the title; infer it from the text if obvious and confirm, then pass it as `skill`. Turn the text into a proposal ({action add_rule: data_type, operator, capability, supported, source} or add_test_case: code, title, description, expected). A source (doc or ticket) is REQUIRED: ask for it if missing. Call `validate_rule_change`, show the result, and only after the user says yes call `submit_rule_change` |
| `mine [name]` | `get_my_changes` with `requested_by` = the name (ask once if unknown) |
| `pending` (admin) | `get_pending_changes` |
| `show <id>` (admin) | `get_change_details`: existing vs proposed, validation, impact |
| `approve <id>` (admin) | confirm with the user, then `approve_rule_change` (does not publish) |
| `reject <id> <reason>` (admin) | `reject_rule_change` (reason required) |
| `publish <id>` (admin) | confirm, then `publish_rule_change`; report the new version label |
| `rollback <Vx.y>` (admin) | confirm, then `rollback_rule_version`; report the new version label |
| `help` | print this table in one short list |

Admin commands are enforced by the database: if the user is not an admin, report the `forbidden` message and stop. Before approve / reject / publish / rollback, restate what will change and wait for an explicit yes.
