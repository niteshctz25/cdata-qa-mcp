package paging;

import paging.PaginationJob.Result;

import java.io.File;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pagination regression for every selected object (read-only SELECTs only).
 *
 * Per object: two reference fetches (SELECT *) identify the row count N and volatile columns,
 * then for every PageSize the five paging queries (+ COUNT(*), WHERE+LIMIT, ORDER BY+LIMIT) run,
 * EACH ON A NEW CONNECTION WITH ITS OWN LOG FILE so the number of HTTP requests is exact
 * (the connection is closed before the log is read, which flushes it).
 */
public class PaginationTester {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final int ROW_CAP = 300_000;

    private static final Pattern REQ_LINE = Pattern.compile("(?i)\\b(GET|POST|PUT|PATCH|DELETE)\\b\\s+(https?://\\S+)");
    private static final Pattern PAGE_PARAM = Pattern.compile(
        "(?i)[\"']?\\b(per_page|per-page|perpage|page_size|pagesize|limit|\\$top|top|maxresults|max_results|pagelength|count|take)\\b[\"']?\\s*[=:]\\s*[\"']?(\\d+)");
    private static final Pattern SECRET = Pattern.compile(
        "(?i)((?:access_token|token|secret|client_secret|apikey|api_key|key|password|pwd|auth|signature|sig|code)=)[^&\\s\"']+");

    // ── entry point ──────────────────────────────────────────────────────────

    public static void run(PaginationJob job, Map<String, String> objectTypes, String baseConnStr) {
        PaginationJob.Config cfg = job.config;
        try (Connection c = DriverManager.getConnection(connStr(baseConnStr, null, 0, null))) {
            job.driverVersion = c.getMetaData().getDriverVersion();
        } catch (Exception ignored) {}

        for (String obj : job.objects) {
            if (job.cancelRequested) break;
            job.current = obj;
            String type = objectTypes.getOrDefault(obj.toLowerCase(), "TABLE");
            try {
                testObject(job, obj, type, baseConnStr, cfg);
            } catch (Throwable t) {
                Result r = new Result();
                r.object = obj; r.objectType = type; r.status = "Not tested";
                r.notes = "Runner error: " + describe(t);
                job.results.add(r);
            }
            job.progress.incrementAndGet();
        }
        job.status = job.cancelRequested ? PaginationJob.Status.CANCELLED : PaginationJob.Status.DONE;
        job.current = "";
    }

    // ── per object ───────────────────────────────────────────────────────────

    private static class Ref {
        List<String> cols = new ArrayList<>();
        boolean[] numeric;
        List<String[]> rows = new ArrayList<>();
        Set<Integer> volatileIdx = new HashSet<>();
    }

    private static void testObject(PaginationJob job, String obj, String type, String base, PaginationJob.Config cfg) {
        Ref ref;
        try {
            ref = fetchRef(base, obj);
        } catch (Exception e) {
            Result r = new Result();
            r.object = obj; r.objectType = type; r.query = "SELECT * FROM [" + obj + "]";
            r.status = "Not tested";
            r.notes = "SELECT * failed: " + describe(e);
            job.results.add(r);
            return;
        }
        int n = ref.rows.size();
        boolean derived = cfg.derivedViews.contains(obj.toLowerCase());

        if (n == 0) {
            Result r = new Result();
            r.object = obj; r.objectType = type; r.query = "SELECT * FROM [" + obj + "]";
            r.status = "Pass (paging not exercised)";
            r.expectedRows = "0"; r.returnedRows = "0";
            r.notes = "Object has 0 rows — the query succeeds but paging cannot be exercised.";
            job.results.add(r);
            return;
        }

        LinkedHashSet<Integer> sizes = new LinkedHashSet<>(cfg.pageSizes);
        int maxPs = Collections.max(cfg.pageSizes), minPs = Collections.min(cfg.pageSizes);
        if (cfg.smallPageSize > 0 && n <= maxPs) sizes.add(cfg.smallPageSize);        // force cursor paging on small objects
        if (cfg.bigPageSize > 0 && n > minPs) sizes.add(cfg.bigPageSize);             // large objects at the API maximum

        for (int ps : sizes) {
            if (job.cancelRequested) return;
            List<Spec> specs = specsFor(ref, n);
            for (Spec sp : specs) {
                if (job.cancelRequested) return;
                job.results.add(runSpec(job, obj, type, base, ps, n, ref, sp, derived));
            }
        }
    }

    // ── query specs ──────────────────────────────────────────────────────────

    private static class Spec {
        String kind;            // SELECT_ALL | LIMIT | COUNT | WHERE_LIMIT | ORDER_LIMIT | NOT_TESTED
        int limit = -1, offset = -1;
        String sql;
        String whereCol, whereVal; int whereIdx;
        int orderIdx = -1;
        String skipReason = "";
    }

    private static List<Spec> specsFor(Ref ref, int n) {
        List<Spec> out = new ArrayList<>();
        // table name is substituted later via placeholder {T}
        out.add(spec("SELECT_ALL", "SELECT * FROM {T}", -1, -1));
        out.add(spec("LIMIT", "SELECT * FROM {T} LIMIT 5", 5, 0));
        out.add(spec("LIMIT", "SELECT * FROM {T} LIMIT 11", 11, 0));
        out.add(spec("LIMIT", "SELECT * FROM {T} LIMIT 2 OFFSET 3", 2, 3));
        out.add(spec("LIMIT", "SELECT * FROM {T} LIMIT 2 OFFSET 9", 2, 9));
        out.add(spec("COUNT", "SELECT COUNT(*) FROM {T}", -1, -1));

        // WHERE + LIMIT: a real value from the first row of a non-volatile column
        Spec w = new Spec(); w.kind = "WHERE_LIMIT"; w.limit = 3;
        for (int i = 0; i < ref.cols.size() && w.whereCol == null; i++) {
            if (ref.volatileIdx.contains(i)) continue;
            String v = ref.rows.get(0)[i];
            if (v == null || v.isEmpty() || v.length() > 100 || v.contains("\n")) continue;
            w.whereCol = ref.cols.get(i); w.whereVal = v; w.whereIdx = i;
        }
        if (w.whereCol != null) {
            String lit = ref.numeric[w.whereIdx] && isNumber(w.whereVal) ? w.whereVal : "'" + w.whereVal.replace("'", "''") + "'";
            w.sql = "SELECT * FROM {T} WHERE [" + w.whereCol + "] = " + lit + " LIMIT 3";
        } else { w.kind = "NOT_TESTED"; w.sql = "SELECT * FROM {T} WHERE <column> = <value> LIMIT 3"; w.skipReason = "no non-null column value available for a WHERE filter"; }
        out.add(w);

        // ORDER BY + LIMIT: a fully-populated, numeric (or datetime) column with >= 2 distinct values
        Spec o = new Spec(); o.kind = "ORDER_LIMIT"; o.limit = 5;
        for (int i = 0; i < ref.cols.size() && o.orderIdx < 0; i++) {
            if (ref.volatileIdx.contains(i)) continue;
            Set<String> distinct = new HashSet<>();
            boolean ok = true;
            for (String[] r : ref.rows) {
                if (r[i] == null || r[i].isEmpty() || sortKey(r[i]) == null) { ok = false; break; }
                distinct.add(r[i]);
            }
            if (ok && distinct.size() >= 2) o.orderIdx = i;
        }
        if (o.orderIdx >= 0) o.sql = "SELECT * FROM {T} ORDER BY [" + ref.cols.get(o.orderIdx) + "] LIMIT 5";
        else { o.kind = "NOT_TESTED"; o.sql = "SELECT * FROM {T} ORDER BY <column> LIMIT 5"; o.skipReason = "no fully-populated numeric/datetime column with 2+ distinct values to verify ordering"; }
        out.add(o);
        return out;
    }

    private static Spec spec(String kind, String sql, int limit, int offset) {
        Spec s = new Spec(); s.kind = kind; s.sql = sql; s.limit = limit; s.offset = Math.max(offset, 0);
        if (offset < 0) s.offset = 0;
        return s;
    }

    // ── execute + judge one query ────────────────────────────────────────────

    private static Result runSpec(PaginationJob job, String obj, String type, String base, int ps, int n,
                                  Ref ref, Spec sp, boolean derivedView) {
        Result r = new Result();
        r.object = obj; r.objectType = type; r.pageSize = ps;
        r.query = sp.sql.replace("{T}", "[" + obj + "]") + ";";
        if (sp.kind.equals("NOT_TESTED")) {
            r.status = "Not tested"; r.notes = "Skipped: " + sp.skipReason + ".";
            return r;
        }
        String exec = sp.sql.replace("{T}", "[" + obj + "]");

        File log = new File(System.getProperty("java.io.tmpdir"),
                "qg_pg_" + job.id + "_" + SEQ.incrementAndGet() + "_" + System.nanoTime() + ".log");
        List<String[]> rows = new ArrayList<>();
        int total = 0;
        String error = null;
        try (Connection c = DriverManager.getConnection(connStr(base, log, ps, "3"));
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(exec)) {
            int cc = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                total++;
                if (rows.size() < ROW_CAP) {
                    String[] row = new String[cc];
                    for (int i = 0; i < cc; i++) row[i] = rs.getString(i + 1);
                    rows.add(row);
                }
            }
        } catch (Exception e) { error = describe(e); }
        // connection is closed here (try-with-resources) → log flushed
        String logText = readLog(log);
        log.delete();

        List<String> reqs = requests(logText);
        r.observedRequests = String.valueOf(reqs.size());
        r.cursorRequests = String.valueOf(Math.max(0, reqs.size() - 1));
        r.requestLog = redact(String.join("\n", reqs.size() > 6
                ? concat(reqs.subList(0, 3), List.of("... (" + (reqs.size() - 6) + " more) ..."), reqs.subList(reqs.size() - 3, reqs.size()))
                : reqs));
        String firstPer = reqs.isEmpty() ? null : perPage(firstRequestChunk(logText, reqs.get(0)));
        r.observedPerPage = firstPer == null ? (reqs.isEmpty() ? "no request logged" : "not found in request") : firstPer;

        if (error != null) {
            r.status = "Fail"; r.notes = "Query raised an error: " + error;
            r.returnedRows = "error";
            return r;
        }
        r.returnedRows = String.valueOf(total);

        List<String> notes = new ArrayList<>();
        boolean fail = false;

        // ── rows ────────────────────────────────────────────────────────────
        switch (sp.kind) {
            case "COUNT" -> {
                long got = -1;
                if (!rows.isEmpty() && rows.get(0).length > 0 && rows.get(0)[0] != null)
                    try { got = new BigDecimal(rows.get(0)[0].trim()).longValue(); } catch (Exception ignored) {}
                r.expectedRows = String.valueOf(n); r.returnedRows = String.valueOf(got);
                if (got != n) { fail = true; notes.add("COUNT(*) returned " + got + " but SELECT * returns " + n + " rows."); }
                else notes.add("COUNT(*) matches the row count.");
                r.status = fail ? "Fail" : "Pass";
                r.notes = String.join(" ", notes);
                return r;
            }
            case "SELECT_ALL" -> {
                r.expectedRows = String.valueOf(n);
                String d = compare(ref, rows, 0, n, true);
                if (total != n || d != null) { fail = true; notes.add(total != n ? "Expected " + n + " row(s), got " + total + "." : d); }
                else notes.add("All " + n + " rows equal the reference rows.");
            }
            case "LIMIT" -> {
                int want = Math.max(0, Math.min(sp.limit, n - sp.offset));
                r.expectedRows = String.valueOf(want);
                String d = compare(ref, rows, sp.offset, want, true);
                if (total != want || d != null) { fail = true; notes.add(total != want ? "Expected " + want + " row(s) (min(limit, N-offset)), got " + total + "." : d); }
                else notes.add("Rows equal reference rows [" + sp.offset + ".." + (sp.offset + want) + ").");
            }
            case "WHERE_LIMIT" -> {
                List<String[]> match = new ArrayList<>();
                for (String[] rr : ref.rows) if (same(rr[sp.whereIdx], sp.whereVal)) match.add(rr);
                int want = Math.min(sp.limit, match.size());
                r.expectedRows = String.valueOf(want);
                if (total != want) { fail = true; notes.add("Expected " + want + " row(s) (min(LIMIT " + sp.limit + ", " + match.size() + " matching)), got " + total + "."); }
                else {
                    // when more rows match than the limit, any `want` of them are valid → subset check
                    String d = subset(ref, rows, match, match.size() == want);
                    if (d != null) { fail = true; notes.add(d); } else notes.add("Returned rows are rows of the filtered reference set.");
                }
            }
            case "ORDER_LIMIT" -> {
                int want = Math.min(sp.limit, n);
                r.expectedRows = String.valueOf(want);
                List<String> keys = new ArrayList<>();
                for (String[] rr : ref.rows) keys.add(rr[sp.orderIdx]);
                keys.sort(Comparator.comparing(PaginationTester::sortKey));
                boolean ok = total == want;
                if (!ok) notes.add("Expected " + want + " row(s), got " + total + ".");
                for (int i = 0; ok && i < want; i++) {
                    if (!same(rows.get(i)[sp.orderIdx], keys.get(i))) {
                        ok = false;
                        notes.add("ORDER BY [" + ref.cols.get(sp.orderIdx) + "] LIMIT: row " + (i + 1) + " has " + rows.get(i)[sp.orderIdx] + " but the " + (i + 1) + (i == 0 ? "st" : i == 1 ? "nd" : i == 2 ? "rd" : "th") + " smallest value is " + keys.get(i) + ".");
                    }
                }
                if (ok) notes.add("Ordered values equal the " + want + " smallest values of the reference.");
                else fail = true;
            }
            default -> {}
        }

        // ── requests ────────────────────────────────────────────────────────
        boolean core = sp.kind.equals("SELECT_ALL") || sp.kind.equals("LIMIT");
        if (reqs.isEmpty()) {
            notes.add("No HTTP request found in the driver log — request/per_page checks were not performed.");
        } else if (core) {
            int needed = sp.kind.equals("SELECT_ALL") ? n : Math.min(sp.limit + sp.offset, n);
            int expPer = sp.kind.equals("SELECT_ALL") ? ps : Math.min(sp.limit + sp.offset, ps);
            int expReq = Math.max(1, (needed + ps - 1) / ps);
            r.expectedPerPage = String.valueOf(expPer);
            r.expectedRequests = String.valueOf(expReq);
            if (firstPer != null && !firstPer.equals(String.valueOf(expPer))) {
                fail = true; notes.add("First request sent per_page=" + firstPer + ", expected " + expPer + ".");
            }
            int obs = reqs.size();
            boolean boundary = sp.kind.equals("SELECT_ALL") && n % ps == 0;   // a full last page may legitimately trigger one extra probe
            if (obs > expReq && !(boundary && obs == expReq + 1)) {
                if (derivedView) notes.add("Request count " + obs + " ≠ " + expReq + " — expected for a derived view (paging runs over parent records).");
                else { fail = true; notes.add("Sent " + obs + " request(s), expected " + expReq + " (extra requests after enough rows were fetched)."); }
            } else if (obs < expReq) {
                notes.add("Sent " + obs + " request(s) vs " + expReq + " expected — server returned larger pages than requested.");
            } else if (boundary && obs == expReq + 1) {
                notes.add("One extra request because the last page was exactly full (N is a multiple of PageSize).");
            }
            // cursor URLs must carry the same page size and nothing stale
            if (reqs.size() > 1 && firstPer != null) {
                for (int i = 1; i < reqs.size(); i++) {
                    String pp = perPage(reqs.get(i));
                    if (pp != null && isNumber(pp) && Integer.parseInt(pp) > ps) { fail = true; notes.add("Cursor request " + i + " carries per_page=" + pp + ", larger than the configured PageSize " + ps + " (stale or wrong page size)."); break; }
                    if (pp == null && i == 1) notes.add("Cursor URL has no explicit per_page (may be encoded inside the cursor token).");
                }
            }
        } else {
            notes.add("Requests: " + reqs.size() + " (first per_page " + r.observedPerPage + ") — request counts are checked on the SELECT */LIMIT queries only.");
        }

        r.status = fail ? "Fail" : (derivedView ? "Pass (derived view)" : "Pass");
        r.notes = String.join(" ", notes);
        return r;
    }

    // ── comparisons ──────────────────────────────────────────────────────────

    /** Compare returned rows with reference rows [from, from+count). Volatile columns are ignored. */
    private static String compare(Ref ref, List<String[]> got, int from, int count, boolean ordered) {
        for (int i = 0; i < count && i < got.size(); i++) {
            String[] a = ref.rows.get(from + i), b = got.get(i);
            for (int c = 0; c < a.length && c < b.length; c++) {
                if (ref.volatileIdx.contains(c)) continue;
                if (!same(a[c], b[c]))
                    return "Row " + (i + 1) + " differs from reference row " + (from + i + 1) + " in column [" + ref.cols.get(c) + "]: expected '" + a[c] + "' got '" + b[c] + "'.";
            }
        }
        return null;
    }

    private static String subset(Ref ref, List<String[]> got, List<String[]> pool, boolean mustCoverAll) {
        Map<String, Integer> poolCount = new HashMap<>();
        for (String[] p : pool) poolCount.merge(key(ref, p), 1, Integer::sum);
        for (String[] g : got) {
            String k = key(ref, g);
            Integer c = poolCount.get(k);
            if (c == null || c == 0) return "A returned row is not in the filtered reference set: " + k.replace('\u0001', '|');
            poolCount.put(k, c - 1);
        }
        return null;
    }

    private static String key(Ref ref, String[] row) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < row.length; i++) {
            sb.append(ref.volatileIdx.contains(i) ? "~" : String.valueOf(normalize(row[i]))).append('\u0001');
        }
        return sb.toString();
    }

    private static boolean same(String a, String b) {
        if (a == null || b == null) return a == b;
        if (a.equals(b)) return true;
        String x = normalize(a), y = normalize(b);
        return x != null && x.equals(y);
    }

    private static String normalize(String v) {
        if (v == null) return null;
        try { return new BigDecimal(v.trim()).stripTrailingZeros().toPlainString(); } catch (Exception e) { return v; }
    }

    private static boolean isNumber(String v) { try { new BigDecimal(v.trim()); return true; } catch (Exception e) { return false; } }

    /** Comparable key for numeric / ISO-datetime values, null if the value is neither. */
    private static String sortKey(String v) {
        if (v == null) return null;
        try { return String.format("%040.10f", new BigDecimal(v.trim()).add(new BigDecimal("1e15"))); } catch (Exception ignored) {}
        String t = v.trim().replace(' ', 'T');
        try { return "D" + java.time.OffsetDateTime.parse(t).toInstant().toString(); } catch (Exception ignored) {}
        try { return "D" + java.time.LocalDateTime.parse(t).toString(); } catch (Exception ignored) {}
        return null;
    }

    // ── reference fetch ──────────────────────────────────────────────────────

    private static Ref fetchRef(String base, String obj) throws Exception {
        Ref a = fetchOnce(base, obj), b = fetchOnce(base, obj);
        // columns that differ between two identical fetches (pre-signed URLs, timestamps) are volatile
        if (a.rows.size() == b.rows.size()) {
            for (int c = 0; c < a.cols.size(); c++)
                for (int i = 0; i < a.rows.size(); i++)
                    if (!Objects.equals(a.rows.get(i)[c], b.rows.get(i)[c])) { a.volatileIdx.add(c); break; }
        }
        return a;
    }

    private static Ref fetchOnce(String base, String obj) throws Exception {
        Ref r = new Ref();
        try (Connection c = DriverManager.getConnection(connStr(base, null, 0, null));
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM [" + obj + "]")) {
            ResultSetMetaData m = rs.getMetaData();
            int cc = m.getColumnCount();
            r.numeric = new boolean[cc];
            for (int i = 1; i <= cc; i++) {
                r.cols.add(m.getColumnName(i));
                int t = m.getColumnType(i);
                r.numeric[i - 1] = t == Types.INTEGER || t == Types.BIGINT || t == Types.SMALLINT || t == Types.TINYINT
                        || t == Types.DECIMAL || t == Types.NUMERIC || t == Types.DOUBLE || t == Types.FLOAT || t == Types.REAL;
            }
            while (rs.next()) {
                if (r.rows.size() >= ROW_CAP) throw new SQLException("object has more than " + ROW_CAP + " rows — too large for the full-row comparison");
                String[] row = new String[cc];
                for (int i = 0; i < cc; i++) row[i] = rs.getString(i + 1);
                r.rows.add(row);
            }
        }
        return r;
    }

    // ── log parsing ──────────────────────────────────────────────────────────

    private static List<String> requests(String log) {
        List<String> out = new ArrayList<>();
        if (log == null) return out;
        for (String line : log.split("\\r?\\n")) {
            String l = line.toLowerCase();
            if (l.contains("response")) continue;                 // skip "response" lines that echo the URL
            Matcher m = REQ_LINE.matcher(line);
            if (m.find()) out.add(m.group(1).toUpperCase() + " " + m.group(2));
        }
        // Some verbosity levels log each request twice — if every URL occurs an even number of times, halve.
        Map<String, Integer> cnt = new LinkedHashMap<>();
        for (String u : out) cnt.merge(u, 1, Integer::sum);
        boolean allEven = !cnt.isEmpty();
        for (int c : cnt.values()) if (c % 2 != 0) { allEven = false; break; }
        if (allEven && out.size() >= 2 && out.size() == 2 * cnt.size()) {
            return new ArrayList<>(cnt.keySet());
        }
        return out;
    }

    /** Text of the log from the first request line onwards (used to find per_page in a request body). */
    private static String firstRequestChunk(String log, String firstReq) {
        int i = log.indexOf(firstReq.substring(firstReq.indexOf(' ') + 1));
        if (i < 0) return firstReq;
        return log.substring(i, Math.min(log.length(), i + 1500));
    }

    private static String perPage(String text) {
        if (text == null) return null;
        Matcher m = PAGE_PARAM.matcher(text);
        return m.find() ? m.group(2) : null;
    }

    private static String readLog(File f) {
        try {
            if (!f.exists()) return "";
            byte[] b = Files.readAllBytes(f.toPath());
            if (b.length > 8_000_000) b = Arrays.copyOf(b, 8_000_000);
            return new String(b, StandardCharsets.UTF_8);
        } catch (Exception e) { return ""; }
    }

    static String redact(String s) { return s == null ? "" : SECRET.matcher(s).replaceAll("$1***"); }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** Base connection string minus any Logfile/Verbosity/PageSize, plus the requested values. */
    static String connStr(String base, File log, int pageSize, String verbosity) {
        StringBuilder sb = new StringBuilder();
        for (String part : base.split(";")) {
            String lp = part.trim().toLowerCase();
            if (lp.isEmpty()) continue;
            if (log != null && (lp.startsWith("logfile=") || lp.startsWith("verbosity=") || lp.startsWith("pagesize="))) continue;
            if (log == null && (lp.startsWith("logfile=") || lp.startsWith("verbosity="))) continue;
            sb.append(part.trim()).append(';');
        }
        if (log != null) {
            sb.append("PageSize=").append(pageSize).append(';');
            sb.append("Logfile=").append(log.getAbsolutePath()).append(';');
            sb.append("Verbosity=").append(verbosity).append(';');
        }
        return sb.toString();
    }

    private static List<String> concat(List<String> a, List<String> b, List<String> c) {
        List<String> out = new ArrayList<>(a); out.addAll(b); out.addAll(c); return out;
    }

    static String describe(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) m = e.getClass().getSimpleName();
        return m.length() > 600 ? m.substring(0, 600) + "…" : m;
    }
}
