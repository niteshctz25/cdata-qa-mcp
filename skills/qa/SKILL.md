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
| `propose <text>` | Ask who is requesting (the person's name) unless it was given earlier in this session; pass it as `requested_by`. Also ask where it should be implemented (REQUIRED, pick one: `static-driver-testing` = driver testing, `phase-2-provider-setup` = test failures, `fix-provider-build` = build failures, `qa-verify-ticket` = JDBC ticket verification, `new-feature` = a new skill or feature that does not exist yet, or `all`); for `new-feature` ask for a short name and put it in the title; infer it from the text if obvious and confirm, then pass it as `skill`. Turn the text into a proposal ({action add_rule: data_type, operator, capability, supported, source} or add_test_case: code, title, description, expected). A source (doc or ticket) is REQUIRED: ask for it if missing. FIND THE CODE LOCATIONS before submitting (required unless the skill is `new-feature`): search the user's local clone of this repository (ask for its path if you do not know it) with Grep/Read for the skill sections, scripts or app code that implement or test the feature, and for where the coverage is missing. For each place give `kind` (skill, script, app, sql, doc), `path` relative to the repository root (never a drive letter or user folder), exact `lines` (for example `38-41` or `12,40-52`), and a one-line `note`: what is there and what is missing. Read the lines back to confirm they are right. Get the commit they refer to with `git rev-parse --short HEAD` in that clone (`code_ref`); if the clone has uncommitted changes to those files, say so and ask the user to commit or stash first. Show the list to the user and let them correct it. Then call `validate_rule_change` and BEFORE submitting open a review window: use the AskUserQuestion tool (load it with ToolSearch if it is deferred) with the question "Submit this request to the QA admin?" and the options "Submit", "Change something", "Cancel". Put the full request in the Submit option's `preview` as plain text: title, requested by, skill, source, the action and its fields (data type, operator, capability, or test case code/title/expected), the validation result, every code location (path, lines, note) and the code_ref. Call `submit_rule_change` (with `locations` and `code_ref`) only when the user picks Submit; for "Change something" ask what to change and show the window again; for Cancel stop. If AskUserQuestion is not available, print the same summary in chat and wait for an explicit yes. After submitting, report the request id and status |
| `mine [name]` | `get_my_changes` with `requested_by` = the name (ask once if unknown) |
| `usage [days]` (admin) | `get_usage_report` (default 30 days); show a table: user, calls, last seen, top tools; list users with 0 calls separately; state the window |
| `pending` (admin) | `get_pending_changes` |
| `show <id>` (admin) | `get_change_details`: existing vs proposed, validation, impact, plus the skill and the code `locations` (file, lines, note) at `code_ref`. Show them as a table. If the admin has that commit locally, offer to open each location and check that the lines still match before approving |
| `approve <id>` (admin) | confirm with the user, then `approve_rule_change` (does not publish) |
| `reject <id> <reason>` (admin) | `reject_rule_change` (reason required) |
| `publish <id>` (admin) | confirm, then `publish_rule_change`; report the new version label |
| `rollback <Vx.y>` (admin) | confirm, then `rollback_rule_version`; report the new version label |
| `help` | print this table in one short list |

Admin commands are enforced by the database: if the user is not an admin, report the `forbidden` message and stop. Before approve / reject / publish / rollback, restate what will change and wait for an explicit yes.
