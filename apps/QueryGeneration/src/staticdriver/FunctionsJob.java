package staticdriver;

import db.DriverShimLoader;
import model.ColumnMetadata;
import model.TableMetadata;

import java.io.File;
import java.sql.Connection;
import java.util.*;

/** One run of the Functions tab (same tests as the Functions sheet). Runs in a background thread; the UI polls results. */
public class FunctionsJob {
    public static volatile FunctionsJob LAST;      // newest finished/ running job, used by the consolidated download

    public final String id;
    public String table;
    public final List<TestRecord> results = Collections.synchronizedList(new ArrayList<>());
    public volatile String status = "running";     // running | done | cancelled | error
    public volatile String error = "";
    public volatile int total;
    public volatile boolean cancel;
    public volatile String version = "";
    public String strCol, numCol, dateCol;

    public FunctionsJob(String id, String table) { this.id = id; this.table = table; }

    /** group -> number of cases, in display order. */
    public static LinkedHashMap<String, Integer> groups() {
        LinkedHashMap<String, Integer> m = new LinkedHashMap<>();
        for (FunctionTests.Case k : FunctionTests.cases()) m.merge(k.group, 1, Integer::sum);
        return m;
    }

    public void start(DriverShimLoader loader, String conn, List<TableMetadata> tables, Set<String> groups,
                      java.util.function.BiFunction<String, String, String> ai) {
        total = 0;
        for (FunctionTests.Case k : FunctionTests.cases()) if (groups.isEmpty() || groups.contains(k.group)) total++;
        pickColumns(tables);
        Thread t = new Thread(() -> {
            File log = null;
            Connection c = null;
            try {
                log = File.createTempFile("functions_", ".log"); log.deleteOnExit();
                c = loader.connect(StaticDriverTester.withLogging(conn, log.getAbsolutePath()));
                try { version = c.getMetaData().getDriverVersion(); } catch (Exception ignored) {}
                if (strCol == null || numCol == null || dateCol == null) fillFromDriver(c);   // dynamic object: no RSD, read its columns
                FunctionTests.run(c, log, 100, table, strCol, numCol, dateCol, version, groups, () -> cancel, ai == null ? null : r -> r.aiComment = aiComment(ai, r), results);
                status = cancel ? "cancelled" : "done";
            } catch (Throwable e) {
                error = String.valueOf(e.getMessage()); status = "error";
            } finally {
                if (c != null) try { c.close(); } catch (Exception ignored) {}
            }
        }, "functions-" + id);
        t.setDaemon(true);
        LAST = this;
        t.start();
    }

    static final String AI_SYSTEM = "You are a CData JDBC driver QA engineer reviewing ONE executed SQL test. CData drivers parse the SQL in their own engine and may send REST API requests. "
        + "Compare three things: (1) what the query asks for, (2) what the driver actually did (the API request, or none when the engine handled it), (3) the result. "
        + "You are only called for rows that look wrong (FAIL / WARN), or show a data-type mismatch against the API, a data-mapping problem, or a filter the RSD / driver help declares filterable but the driver evaluates on the client. "
        + "Write 2-3 plain sentences naming the mismatch or gap between the query and its result (wrong value, valid SQL rejected, parser error before any API call, request that ignores part of the query, internal null-reference error, type or mapping disagreement, client-side filtering of a declared-filterable column). Be specific, no bullets, no preamble. If the documented API behaviour for the driver matters, say what to verify in the vendor API docs.";

    /** The AI only comments when something looks wrong: FAIL / WARN, a data-type or mapping mismatch, or a filter the RSD / help
     *  declares but the driver handles on the client. Rows whose result and API call are what the query expects stay empty. */
    static boolean needsAi(TestRecord r) {
        if ("FAIL".equals(r.status) || "WARN".equals(r.status)) return true;
        String t = ((r.comments == null ? "" : r.comments) + " " + (r.result == null ? "" : r.result)).toLowerCase();
        return t.contains("type mismatch") || t.contains("data type") || t.contains("mapping") || t.contains("client-side")
            || t.contains("client side") || t.contains("undocumented") || t.contains("declared filterable");
    }

    static String aiComment(java.util.function.BiFunction<String, String, String> ai, TestRecord r) {
        if (!needsAi(r)) return "";
        StringBuilder u = new StringBuilder();
        u.append("Group: ").append(r.category).append("\nTest: ").append(r.testCase).append("\n");
        if (r.operator != null && !r.operator.isEmpty()) u.append("Reference: ").append(r.operator).append("\n");
        u.append("Query: ").append(r.query).append("\n");
        u.append("Result: ").append(r.result).append("\n");
        u.append("Expectation / verdict note: ").append(r.comments).append("\n");
        u.append("API requests sent: ").append(r.requestCount == 0 ? "none" : r.request == null ? "" : (r.request.length() > 600 ? r.request.substring(0, 600) + "..." : r.request)).append("\n");
        return ai.apply(AI_SYSTEM, u.toString());
    }

    /** Dynamic / no-RSD object: take the missing string / numeric / date column from sys_tablecolumns, else from the result set. */
    void fillFromDriver(Connection c) {
        if (table == null || table.isEmpty()) return;
        List<ColumnMetadata> cl = StaticDriverTester.sysColumns(c, new HashSet<>(List.of(table.toLowerCase()))).get(table.toLowerCase());
        if (cl == null || cl.isEmpty()) cl = StaticDriverTester.resultSetColumns(c, table);
        if (cl == null) return;
        for (ColumnMetadata k : cl) {
            String f = OpsRunner.family(k.getXsType());
            if (strCol == null && f.equals("string")) strCol = k.getName();
            else if (numCol == null && f.equals("number")) numCol = k.getName();
            else if (dateCol == null && f.equals("datetime")) dateCol = k.getName();
        }
    }

    void pickColumns(List<TableMetadata> tables) {
        for (TableMetadata t : tables) {
            if (!t.getTableName().equalsIgnoreCase(table)) continue;
            for (ColumnMetadata k : t.getColumns()) {
                if (k.isInputOnly()) continue;
                String f = OpsRunner.family(k.getXsType());
                if (strCol == null && f.equals("string")) strCol = k.getName();
                else if (numCol == null && f.equals("number")) numCol = k.getName();
                else if (dateCol == null && (f.equals("datetime") || f.equals("date"))) dateCol = k.getName();
            }
        }
        if (strCol != null && numCol != null && dateCol != null) return;
        // The chosen table lacks a numeric/date column: use the first table that has all three so the cases run.
        for (TableMetadata t : tables) {
            String sc = null, nc = null, dc = null;
            for (ColumnMetadata k : t.getColumns()) {
                if (k.isInputOnly()) continue;
                String f = OpsRunner.family(k.getXsType());
                if (sc == null && f.equals("string")) sc = k.getName();
                else if (nc == null && f.equals("number")) nc = k.getName();
                else if (dc == null && f.equals("datetime")) dc = k.getName();
            }
            if (sc != null && nc != null && dc != null) { table = t.getTableName(); strCol = sc; numCol = nc; dateCol = dc; return; }
        }
    }

    /** Records in the shape the Excel writers expect. */
    public List<TestRecord> snapshot() { synchronized (results) { return new ArrayList<>(results); } }
}
