package staticdriver;

import model.ColumnMetadata;
import model.TableMetadata;

import java.io.File;
import java.sql.Connection;
import java.util.*;
import java.util.regex.*;

/**
 * Extra per-object checks taken from the QA skill's filter / general-testing / perf workflows, added on top of what
 * StaticDriverTester already generates (nothing here repeats an existing query):
 *   - Date matrix D1-D6 on EVERY date/datetime column: missing operators are run, then one verdict per column built from
 *     all runs (param / value format sent, direction coverage, BETWEEN, declared vs actual pushdown)
 *   - Path-parameter lookups PP-1..PP-3: single path call, IN list = slicing (one call per value) or an include param
 *   - Boolean variants: = true / = 'true' / = 1 must agree
 *   - Solo SELECT [col] row count must equal the SELECT * row count
 *   - Post-pass over all records: UNDOCUMENTED pushdown (works server-side though the RSD does not declare it), repeated
 *     identical API requests, auth/token calls during a data query
 */
final class ExtraChecks {
    private ExtraChecks() {}

    static final Pattern ISO = Pattern.compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}(:\\d{2})?([.,]\\d+)?(Z|[+-]\\d{2}:?\\d{2})?");
    static final Pattern DATE_ONLY = Pattern.compile("(?<![\\d-])\\d{4}-\\d{2}-\\d{2}(?![\\dT ])");
    static final Pattern EPOCH_MS = Pattern.compile("(?<!\\d)\\d{13}(?!\\d)");
    static final Pattern EPOCH_S = Pattern.compile("(?<!\\d)\\d{10}(?!\\d)");
    static final Pattern TOKEN_CALL = Pattern.compile("(?i)(/oauth2?/|/token(\\?|\\s|$)|grant_type=refresh|/connect/token|login\\.microsoftonline|accounts\\.google\\.com/o/oauth2)");

    // ───────────────────────── date matrix ─────────────────────────

    static List<TestRecord> run(Connection c, TableMetadata t, String tbl, List<String> baseCols, List<String[]> baseRows,
                                boolean complete, Map<String, String[]> sample, String reqWhere, String baselineRequest,
                                File log, long wait, List<TestRecord> existing) {
        List<TestRecord> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (TestRecord r : existing) seen.add(norm(r.query));
        String pre = reqWhere.isEmpty() ? "" : reqWhere + " AND ";

        for (ColumnMetadata col : t.getColumns()) {
            if (col.isInputOnly()) continue;
            String type = col.getDisplayType();
            String[] sv = sample.get(col.getName());
            if (sv == null || sv[0] == null) continue;
            String ref = "[" + col.getName() + "]";

            if (type.equals("datetime")) dateMatrix(c, t, tbl, col, ref, sv, pre, baseCols, baseRows, complete, baselineRequest, log, wait, existing, seen, out);
            else if (type.equals("boolean")) booleanVariants(c, t, tbl, col, ref, pre, baseCols, baseRows, complete, baselineRequest, log, wait, seen, out);
            else if (col.isPathParameter() || col.isKey() || col.isFilterable()) pathParam(c, t, tbl, col, ref, sv, type, pre, baseCols, baseRows, complete, baselineRequest, log, wait, seen, out);
        }
        soloColumnCounts(c, t, tbl, baseCols, baseRows, complete, reqWhere, log, wait, out);
        return out;
    }

    static String norm(String q) { return q == null ? "" : q.replaceAll("\\s+", " ").replaceAll(";$", "").trim().toLowerCase(); }

    static String lit(String v) { return "'" + v.replace("'", "''") + "'"; }

    private static void dateMatrix(Connection c, TableMetadata t, String tbl, ColumnMetadata col, String ref, String[] sv, String pre,
                                   List<String> baseCols, List<String[]> baseRows, boolean complete, String baselineRequest,
                                   File log, long wait, List<TestRecord> existing, Set<String> seen, List<TestRecord> out) {
        String v1 = sv[0], v2 = sv.length > 1 && sv[1] != null ? sv[1] : sv[0];
        String[][] ops = {{"D1", "=", ref + " = " + lit(v1)}, {"D2", ">", ref + " > " + lit(v1)}, {"D3", ">=", ref + " >= " + lit(v1)},
                          {"D4", "<", ref + " < " + lit(v1)}, {"D5", "<=", ref + " <= " + lit(v1)},
                          {"D6", "BETWEEN", ref + " BETWEEN " + lit(v1.compareTo(v2) <= 0 ? v1 : v2) + " AND " + lit(v1.compareTo(v2) <= 0 ? v2 : v1)}};
        Map<String, TestRecord> byOp = new LinkedHashMap<>();
        for (String[] o : ops) {
            String q = "SELECT * FROM [" + tbl + "] WHERE " + pre + o[2] + ";";
            TestRecord hit = null;
            for (TestRecord r : existing) if (norm(r.query).equals(norm(q))) hit = r;
            if (hit == null && seen.add(norm(q))) {
                hit = StaticDriverTester.execute(c, t, q, "-- @date", baseCols, baseRows, complete, baselineRequest, log, wait);
                hit.category = "Date matrix " + o[0] + " (" + o[1] + ")";
                out.add(hit);
            }
            if (hit == null) {   // an equivalent existing record with the same column + operator
                for (TestRecord r : existing) if (r.column != null && r.column.equalsIgnoreCase(col.getName()) && r.operator != null && r.operator.trim().equals(o[1]) && r.query.toUpperCase().indexOf(" AND ") < 0) hit = r;
            }
            if (hit != null) byOp.put(o[0] + " " + o[1], hit);
        }
        if (byOp.isEmpty()) return;

        boolean declared = !t.isDynamic() && (col.isFilterable() || (col.getSupportedOperators() != null && !col.getSupportedOperators().isBlank()));
        StringBuilder detail = new StringBuilder();
        Set<String> formats = new LinkedHashSet<>();
        Set<String> pushed = new LinkedHashSet<>(), client = new LinkedHashSet<>();
        for (Map.Entry<String, TestRecord> e : byOp.entrySet()) {
            TestRecord r = e.getValue();
            boolean srv = r.pushdown != null && r.pushdown.startsWith("Server");
            (srv ? pushed : client).add(e.getKey().substring(e.getKey().indexOf(' ') + 1));
            String f = formatOf(r.request);
            if (!f.isEmpty() && srv) formats.add(f.substring(f.indexOf('|') + 1));
            detail.append(e.getKey()).append(": ").append(r.pushdown == null || r.pushdown.isEmpty() ? "n/a" : r.pushdown).append(f.isEmpty() ? "" : " [" + f + "]").append("; ");
        }
        TestRecord s = new TestRecord();
        s.category = "Date matrix (summary)"; s.column = col.getName(); s.operator = "D1-D6";
        s.query = "(summary of the date operators on [" + col.getName() + "])";
        s.pushdown = pushed.isEmpty() ? "Client-side" : client.isEmpty() ? "Server-side" : "Partial";
        s.requestCount = 0;
        String v;
        if (declared) {
            if (pushed.isEmpty()) { s.status = "FAIL"; v = "The column is declared filterable but every date operator was evaluated client-side (full fetch)."; }
            else if (client.isEmpty()) { s.status = "PASS"; v = "All date operators were pushed to the API."; }
            else if (client.contains("BETWEEN") && pushed.containsAll(Arrays.asList(">", "<"))) { s.status = "FAIL"; v = "BETWEEN was not pushed although > and < were: missing BETWEEN pushdown (the bounds are applied in memory)."; }
            else { s.status = "WARN"; v = "PARTIAL pushdown. Pushed: " + pushed + "; client-side: " + client + ". File one bug per missing direction/operator."; }
        } else {
            if (pushed.isEmpty()) { s.status = "PASS"; v = "Not declared filterable and every operator ran client-side (correct: the driver cannot push what the RSD does not declare)."; }
            else { s.status = "WARN"; v = "UNDOCUMENTED / underclaim: " + pushed + " reached the API although the RSD does not declare this column filterable. Check the vendor API docs; if the parameter is documented, the RSD should declare it."; }
        }
        if (formats.size() > 1) { s.status = s.status.equals("PASS") ? "WARN" : s.status; v += " Value formats differ between operators: " + formats + "."; }
        else if (formats.size() == 1) v += " Value format sent: " + formats.iterator().next() + ".";
        TestRecord g = byOp.get("D2 >"), ge = byOp.get("D3 >=");
        if (g != null && ge != null && g.pushdown != null && g.pushdown.startsWith("Server") && ge.pushdown != null && ge.pushdown.startsWith("Server")
                && firstLine(g.request).equals(firstLine(ge.request))) v += " Note: > and >= send the same request (API may treat both as inclusive - confirm in the API docs).";
        s.result = "pushed " + pushed + " / client-side " + client;
        s.comments = v + " | " + detail;
        out.add(s);
    }

    /** "paramName|format" of the first date-like value in the request, "" when none. */
    static String formatOf(String request) {
        if (request == null || request.isEmpty()) return "";
        String first = request.split("\n\n")[0];
        String[][] kinds = {{"ISO 8601 datetime", ISO.pattern()}, {"epoch milliseconds", EPOCH_MS.pattern()}, {"epoch seconds", EPOCH_S.pattern()}, {"date only (YYYY-MM-DD)", DATE_ONLY.pattern()}};
        for (String[] k : kinds) {
            Matcher m = Pattern.compile(k[1]).matcher(first);
            if (m.find()) {
                String before = first.substring(Math.max(0, m.start() - 40), m.start());
                Matcher pm = Pattern.compile("([A-Za-z_][\\w.\\[\\]-]*)(?:=|\":\\s*\"?|:\\s*)[^=]{0,12}$").matcher(before);
                String name = pm.find() ? pm.group(1) : "?";
                return name + "|" + k[0];
            }
        }
        return "";
    }

    static String firstLine(String request) {
        if (request == null) return "";
        String f = request.split("\n\n")[0];
        int nl = f.indexOf('\n');
        return (nl > 0 ? f.substring(0, nl) : f).trim();
    }

    // ───────────────────────── boolean variants ─────────────────────────

    private static void booleanVariants(Connection c, TableMetadata t, String tbl, ColumnMetadata col, String ref, String pre,
                                        List<String> baseCols, List<String[]> baseRows, boolean complete, String baselineRequest,
                                        File log, long wait, Set<String> seen, List<TestRecord> out) {
        String[] forms = {"true", "'true'", "1"};
        Integer[] counts = new Integer[forms.length];
        String[] errs = new String[forms.length];
        List<TestRecord> recs = new ArrayList<>();
        for (int i = 0; i < forms.length; i++) {
            String q = "SELECT * FROM [" + tbl + "] WHERE " + pre + ref + " = " + forms[i] + ";";
            TestRecord r = StaticDriverTester.execute(c, t, q, "-- @bool", baseCols, baseRows, complete, baselineRequest, log, wait);
            r.category = "Boolean variant (= " + forms[i] + ")";
            counts[i] = r.actualRows; errs[i] = r.error;
            recs.add(r);
            if (i > 0 && !seen.add(norm(q))) continue;
            if (i > 0) out.add(r);
        }
        TestRecord s = new TestRecord();
        s.category = "Boolean variants (summary)"; s.column = col.getName(); s.operator = "= true / 'true' / 1";
        s.query = "(= true vs = 'true' vs = 1 on [" + col.getName() + "])";
        Set<Integer> distinct = new HashSet<>();
        for (int i = 0; i < forms.length; i++) if (errs[i] == null || errs[i].isEmpty()) distinct.add(counts[i]);
        boolean anyErr = false; for (String e : errs) if (e != null && !e.isEmpty()) anyErr = true;
        s.result = "rows: true=" + counts[0] + ", 'true'=" + counts[1] + ", 1=" + counts[2];
        if (!anyErr && distinct.size() == 1) { s.status = "PASS"; s.comments = "All three boolean spellings return the same rows."; }
        else { s.status = "WARN"; s.comments = "The boolean spellings disagree" + (anyErr ? " (at least one was rejected: " + String.join(" | ", errs) + ")" : "") + ". Test every variant the API may expect (true, 'true', 1) and document which the driver accepts."; }
        out.add(s);
    }

    // ───────────────────────── path parameter ─────────────────────────

    private static void pathParam(Connection c, TableMetadata t, String tbl, ColumnMetadata col, String ref, String[] sv, String type, String pre,
                                  List<String> baseCols, List<String[]> baseRows, boolean complete, String baselineRequest,
                                  File log, long wait, Set<String> seen, List<TestRecord> out) {
        if (type.equals("boolean") || type.equals("binary") || type.equals("datetime")) return;
        boolean num = type.equals("numeric");
        String id1 = sv[0], id2 = sv.length > 1 ? sv[1] : null;
        String l1 = num ? id1 : lit(id1);
        String q1 = "SELECT * FROM [" + tbl + "] WHERE " + pre + ref + " = " + l1 + ";";
        TestRecord p1 = StaticDriverTester.execute(c, t, q1, "-- @pp", baseCols, baseRows, complete, baselineRequest, log, wait);
        boolean path = col.isPathParameter() || inPath(p1.request, id1);
        if (!path) return;                                    // only path parameters are in scope here
        p1.category = "Path param PP-1 (= single id)";
        if (seen.add(norm(q1))) {
            if (p1.requestCount > 1) { if ("PASS".equals(p1.status)) p1.status = "WARN"; p1.comments = "Single-record lookup sent " + p1.requestCount + " API requests (N+1 / extra calls). " + p1.comments; }
            out.add(p1);
        }
        if (id2 == null) return;
        String l2 = num ? id2 : lit(id2);
        String q2 = "SELECT * FROM [" + tbl + "] WHERE " + pre + ref + " IN (" + l1 + ", " + l2 + ");";
        TestRecord p2 = StaticDriverTester.execute(c, t, q2, "-- @pp", baseCols, baseRows, complete, baselineRequest, log, wait);
        p2.category = "Path param PP-2 (IN, 2 ids)";
        List<String> reqs = p2.request == null || p2.request.isEmpty() ? List.of() : Arrays.asList(p2.request.split("\n\n"));
        int withId1 = 0, withId2 = 0, inPath1 = 0;
        Set<String> urls = new LinkedHashSet<>();
        for (String r : reqs) {
            String fl = firstLine(r); urls.add(fl);
            if (fl.contains(id1)) withId1++;
            if (fl.contains(id2)) withId2++;
            if (inPath(r, id1) || inPath(r, id2)) inPath1++;
        }
        String verdict, status;
        if (!p2.error.isEmpty()) { status = "FAIL"; verdict = "The IN query failed: " + p2.error; }
        else if (reqs.size() == 2 && withId1 >= 1 && withId2 >= 1 && urls.size() == 2) { status = "PASS"; verdict = "Slicing: one request per IN value, each with its own id in the path."; }
        else if (reqs.size() == 2 && urls.size() == 1) { status = "FAIL"; verdict = "The same URL was requested twice - the ids are not substituted into the path."; }
        else if (reqs.size() == 1 && withId1 >= 1 && withId2 >= 1) { status = "PASS"; verdict = "Include parameter: a single request carries both ids. Confirm in the API docs that this multi-id parameter exists (otherwise it is an overclaim)."; }
        else if (reqs.size() == 1 && inPath1 == 0) { status = "FAIL"; verdict = "A single list request with no id filter: the driver fetched everything and filtered client-side instead of slicing."; }
        else if (reqs.size() == 1) { status = "FAIL"; verdict = "Only one id was requested; the second IN value was dropped."; }
        else { status = "WARN"; verdict = reqs.size() + " requests for 2 ids - check whether this is slicing plus extra calls."; }
        p2.status = status; p2.comments = verdict + " | " + p2.comments;
        if (seen.add(norm(q2))) out.add(p2);
    }

    static boolean inPath(String request, String id) {
        if (request == null || id == null || id.isEmpty()) return false;
        String fl = firstLine(request);
        int sp = fl.indexOf(' ');
        String url = sp >= 0 ? fl.substring(sp + 1).trim() : fl;
        int q = url.indexOf('?');
        String path = q >= 0 ? url.substring(0, q) : url;
        String enc;
        try { enc = java.net.URLEncoder.encode(id, "UTF-8"); } catch (Exception e) { enc = id; }
        return path.contains("/" + id) || path.contains("/" + enc);
    }

    // ───────────────────────── solo column counts ─────────────────────────

    private static void soloColumnCounts(Connection c, TableMetadata t, String tbl, List<String> baseCols, List<String[]> baseRows,
                                         boolean complete, String reqWhere, File log, long wait, List<TestRecord> out) {
        if (!complete || baseRows.isEmpty()) return;
        int done = 0;
        for (ColumnMetadata col : t.getColumns()) {
            if (col.isInputOnly() || done >= 3) continue;
            if (baseCols.stream().noneMatch(x -> x.equalsIgnoreCase(col.getName()))) continue;
            String q = "SELECT [" + col.getName() + "] FROM [" + tbl + "]" + (reqWhere.isEmpty() ? "" : " WHERE " + reqWhere) + ";";
            TestRecord r = TestRecord.of(tbl, "Consistency (solo column)", "SELECT <col> count = SELECT * count", q);
            r.column = col.getName(); r.operator = "projection"; r.operation = "SELECT";
            long from = StaticDriverTester.size(log);
            int n = 0;
            try (java.sql.Statement st = c.createStatement(); java.sql.ResultSet rs = st.executeQuery(q.substring(0, q.length() - 1))) { while (rs.next()) n++; }
            catch (Exception e) { r.error = StaticDriverTester.msg(e); r.result = "ERROR: " + r.error; r.status = "FAIL"; r.comments = "Selecting a single column failed although SELECT * works."; }
            List<String> reqs = StaticDriverTester.captureRequests(log, from, wait);
            r.request = String.join("\n\n", reqs); r.requestCount = reqs.size();
            if (r.error.isEmpty()) {
                r.actualRows = n; r.expectedRows = baseRows.size();
                r.result = n + " row(s) vs " + baseRows.size() + " from SELECT *";
                r.status = n == baseRows.size() ? "PASS" : "FAIL";
                r.comments = n == baseRows.size() ? "Projection returns the same number of rows as SELECT *."
                        : "BUG: a single-column SELECT returned " + n + " row(s) but SELECT * returned " + baseRows.size() + " - pagination or lazy-loading inconsistency.";
            }
            out.add(r);
            done++;
        }
    }

    // ───────────────────────── post-pass over every record ─────────────────────────

    /** UNDOCUMENTED pushdown, repeated identical requests, auth calls during a data query. Appends to comments; never re-runs. */
    static void postProcess(TableMetadata t, List<TestRecord> records) {
        Map<String, ColumnMetadata> cols = new HashMap<>();
        for (ColumnMetadata c : t.getColumns()) cols.put(c.getName().toLowerCase(), c);
        for (TestRecord r : records) {
            if (r.request == null || r.request.isEmpty()) continue;
            String[] reqs = r.request.split("\n\n");
            // repeated identical request (not slicing: slicing has distinct URLs)
            Map<String, Integer> cnt = new HashMap<>();
            for (String q : reqs) cnt.merge(firstLine(q), 1, Integer::sum);
            for (Map.Entry<String, Integer> e : cnt.entrySet()) if (e.getValue() > 1 && !r.category.startsWith("Pagination")) {
                note(r, "Repeated request: \"" + abbreviate(e.getKey()) + "\" was sent " + e.getValue() + " times for one statement (redundant call / cache opportunity).", true);
                break;
            }
            for (String q : reqs) if (TOKEN_CALL.matcher(firstLine(q)).find() && !r.category.startsWith("Baseline")) {
                note(r, "An authentication / token request was sent during a data query - the token may be refreshed on every query.", true);
                break;
            }
            // underclaim: filter reached the API although the RSD does not declare the column filterable
            if (r.category != null && r.category.startsWith("Single-column filter") && r.pushdown != null && r.pushdown.startsWith("Server")
                    && r.column != null && !r.column.contains(",")) {
                ColumnMetadata col = cols.get(r.column.toLowerCase());
                if (col != null && !col.isFilterable() && (col.getSupportedOperators() == null || col.getSupportedOperators().isBlank())
                        && !col.isKey() && !col.isMirror() && !col.isInputOnly())
                    note(r, "UNDOCUMENTED: this filter reached the API but the RSD does not declare [" + col.getName() + "] filterable. If the vendor API documents the parameter, add the declaration (missed optimisation); if not, treat the pushdown as unreliable.", true);
            }
        }
    }

    static String abbreviate(String s) { return s.length() > 110 ? s.substring(0, 110) + "..." : s; }

    static void note(TestRecord r, String text, boolean warn) {
        r.comments = (r.comments == null || r.comments.isEmpty() ? "" : r.comments + " | ") + text;
        if (warn && "PASS".equals(r.status)) r.status = "WARN";
    }
}
