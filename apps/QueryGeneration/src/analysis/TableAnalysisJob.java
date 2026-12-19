package analysis;

import model.ColumnMetadata;
import model.TableMetadata;
import query.ResultValidator;
import server.AppState;

import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Async job that performs deep per-column analysis for a single table:
 *
 *  1. Optionally fetches API docs to know the documented filterable flag.
 *  2. Runs a baseline SELECT * and captures the HTTP request (via CData Logfile).
 *  3. For every column, runs SELECT * WHERE col = <sample-value> and captures
 *     its HTTP request.
 *  4. Compares the two requests:
 *       same    → driver does client-side filtering (NON_FILTERABLE)
 *       differs → driver pushes filter to the API (FILTERABLE)
 *  5. Validates:
 *       – FILTERABLE  : returned rows satisfy the WHERE condition
 *       – NON_FILTERABLE : returned rows are the correct subset of baseline
 *  6. Flags mismatches between the RSD metadata, the API docs, and the actual
 *     driver behaviour.
 */
public class TableAnalysisJob {

    public enum Status { PENDING, RUNNING, DONE, FAILED, CANCELLED }

    public final String jobId;
    public final String tableName;

    public volatile Status  status          = Status.PENDING;
    public volatile String  statusMsg       = "";
    public volatile boolean cancelRequested = false;

    public final AtomicInteger progress = new AtomicInteger();
    public volatile int  total        = 0;
    public volatile int  baselineRows = 0;
    public volatile String baselineRequest = null;

    public final List<ColumnAnalysisResult> results =
        Collections.synchronizedList(new ArrayList<>());

    public TableAnalysisJob(String jobId, String tableName) {
        this.jobId     = jobId;
        this.tableName = tableName;
    }

    // ─── entry point ─────────────────────────────────────────────────────────

    public void runAsync(TableMetadata table, String docsUrl, AppState state) {
        Thread t = new Thread(() -> run(table, docsUrl, state), "analysis-" + jobId);
        t.setDaemon(true);
        t.start();
    }

    // ─── main analysis flow ───────────────────────────────────────────────────

    private void run(TableMetadata table, String docsUrl, AppState state) {
        status = Status.RUNNING;

        // ── 1. fetch API docs (optional) ─────────────────────────────────────
        Map<String, DocColumnInfo> docMap = new HashMap<>();
        if (docsUrl != null && !docsUrl.isBlank()) {
            statusMsg = "Fetching API docs…";
            try {
                for (DocColumnInfo d : ApiDocFetcher.fetch(docsUrl))
                    docMap.put(d.name.toLowerCase(), d);
                statusMsg = "Docs loaded: " + docMap.size() + " columns found";
            } catch (Exception e) {
                statusMsg = "Docs fetch failed (" + e.getMessage()
                          + ") — continuing without doc comparison";
            }
        }

        List<ColumnMetadata> cols = table.getColumns();
        total = cols.size();

        // ── 2. open a separate JDBC connection with CData logging enabled ─────
        Path logFile = Paths.get(System.getProperty("java.io.tmpdir"),
                                 "cdata_capture_" + jobId + ".log");
        RequestCapture capture = new RequestCapture(logFile);
        Connection conn = null;
        boolean captureEnabled = false;

        statusMsg = "Opening analysis connection…";
        try {
            String augConn = RequestCapture.augment(state.connectionString, logFile);
            conn = DriverManager.getConnection(augConn);
            captureEnabled = true;
        } catch (Exception e) {
            // Logging params not accepted — fall back to plain connection
            try {
                conn = DriverManager.getConnection(state.connectionString);
            } catch (Exception e2) {
                status    = Status.FAILED;
                statusMsg = "Cannot open analysis connection: " + e2.getMessage();
                cleanup(logFile);
                return;
            }
        }

        // ── 3. baseline SELECT * ──────────────────────────────────────────────
        statusMsg = "Running baseline SELECT *…";
        List<String>   baseCols = new ArrayList<>();
        List<String[]> baseData = new ArrayList<>();
        HttpRequestInfo baseReq = null;

        try {
            if (captureEnabled) capture.markStart();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM [" + tableName + "]")) {
                ResultSetMetaData meta = rs.getMetaData();
                int cc = meta.getColumnCount();
                for (int i = 1; i <= cc; i++) baseCols.add(meta.getColumnName(i));
                while (rs.next()) {
                    String[] row = new String[cc];
                    for (int i = 0; i < cc; i++) row[i] = rs.getString(i + 1);
                    baseData.add(row);
                }
            }
            baselineRows = baseData.size();
            if (captureEnabled) {
                baseReq        = capture.readSince();
                baselineRequest = baseReq != null ? baseReq.toString() : "(not captured)";
            }
        } catch (Exception e) {
            status    = Status.FAILED;
            statusMsg = "Baseline SELECT * failed: " + e.getMessage();
            close(conn);
            cleanup(logFile);
            return;
        }

        // ── 4. per-column analysis ────────────────────────────────────────────
        for (ColumnMetadata col : cols) {
            if (cancelRequested) { status = Status.CANCELLED; break; }
            statusMsg = "Analysing “" + col.getName() + "”…";
            ColumnAnalysisResult r = analyzeColumn(
                col, baseCols, baseData, baseReq,
                docMap.get(col.getName().toLowerCase()),
                capture, captureEnabled, conn
            );
            results.add(r);
            progress.incrementAndGet();
        }

        close(conn);
        cleanup(logFile);
        if (status != Status.CANCELLED) status = Status.DONE;
        statusMsg = "";
    }

    // ─── per-column analysis ──────────────────────────────────────────────────

    private ColumnAnalysisResult analyzeColumn(
        ColumnMetadata col,
        List<String>    baseCols,
        List<String[]>  baseRows,
        HttpRequestInfo baseReq,
        DocColumnInfo   doc,
        RequestCapture  capture,
        boolean         captureEnabled,
        Connection      conn
    ) {
        ColumnAnalysisResult.Builder b = new ColumnAnalysisResult.Builder()
            .col(col.getName(), col.getDisplayType(), col.isFilterable())
            .doc(doc != null ? doc.filterable : null,
                 doc != null ? doc.operators  : null)
            .counts(baseRows.size(), 0);

        // pick a non-null sample value from the baseline for this column
        String val = pickValue(col.getName(), baseCols, baseRows);
        if (val == null) {
            return b.res(ColumnAnalysisResult.Status.SKIP,
                         "No baseline value available for this column")
                    .build();
        }

        String query = buildQuery(tableName, col, val);
        b.test(query, val);

        // execute the filtered query
        List<String[]>  filtRows = new ArrayList<>();
        HttpRequestInfo filtReq  = null;
        String          qErr     = null;

        try {
            if (captureEnabled) capture.markStart();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(query)) {
                ResultSetMetaData meta = rs.getMetaData();
                int cc = meta.getColumnCount();
                while (rs.next()) {
                    String[] row = new String[cc];
                    for (int i = 0; i < cc; i++) row[i] = rs.getString(i + 1);
                    filtRows.add(row);
                }
            }
            if (captureEnabled) filtReq = capture.readSince();
        } catch (Exception e) {
            qErr = e.getMessage();
        }

        b.counts(baseRows.size(), filtRows.size());
        b.reqs(baseReq  != null ? baseReq.toString()  : null,
               filtReq  != null ? filtReq.toString()   : null);

        if (qErr != null) {
            return b.res(ColumnAnalysisResult.Status.FAIL, "Query error: " + qErr).build();
        }

        // ── determine actual behaviour from request comparison ─────────────
        boolean capturedBoth  = baseReq != null && filtReq != null;
        boolean requestDiffer = capturedBoth && !baseReq.isSameAs(filtReq);

        ColumnAnalysisResult.Behavior beh =
            !capturedBoth  ? ColumnAnalysisResult.Behavior.UNKNOWN      :
            requestDiffer  ? ColumnAnalysisResult.Behavior.FILTERABLE    :
                             ColumnAnalysisResult.Behavior.NON_FILTERABLE;
        b.beh(beh);

        // ── mismatch flags ─────────────────────────────────────────────────
        boolean mmDoc    = doc != null && (col.isFilterable() != doc.filterable);
        boolean mmActual = col.isFilterable()
                        && beh == ColumnAnalysisResult.Behavior.NON_FILTERABLE;
        b.mm(mmDoc, mmActual);

        // ── request validation ─────────────────────────────────────────────
        if (beh == ColumnAnalysisResult.Behavior.FILTERABLE && doc != null && filtReq != null) {
            if (!doc.filterable) {
                b.req(ColumnAnalysisResult.Status.WARN,
                      "Request changed but API docs say this column is not filterable");
            } else {
                String opsNote = doc.operators != null && !doc.operators.isBlank()
                    ? " (supported: " + doc.operators + ")" : "";
                b.req(ColumnAnalysisResult.Status.PASS,
                      "Request correctly uses server-side filter per API docs" + opsNote);
            }
        } else if (beh == ColumnAnalysisResult.Behavior.NON_FILTERABLE) {
            b.req(ColumnAnalysisResult.Status.SKIP,
                  "Driver sends same request as SELECT — filtering is client-side");
        } else {
            String why = capturedBoth
                ? (doc == null ? "No docs URL provided" : "")
                : "Request not captured — add Logfile+Verbosity to connection string";
            b.req(ColumnAnalysisResult.Status.SKIP, why);
        }

        // ── result validation ──────────────────────────────────────────────
        if (filtRows.isEmpty()) {
            b.res(ColumnAnalysisResult.Status.WARN,
                  "0 rows returned — no records matched value ‘" + val + "’");
        } else if (beh == ColumnAnalysisResult.Behavior.NON_FILTERABLE) {
            String err = validateNonFilterable(col.getName(), val, baseCols, baseRows, filtRows);
            b.res(err == null ? ColumnAnalysisResult.Status.PASS : ColumnAnalysisResult.Status.FAIL,
                  err == null
                    ? filtRows.size() + " rows — correct subset of baseline"
                    : err);
        } else {
            String violation = ResultValidator.validate(query, baseCols, filtRows);
            b.res(violation == null ? ColumnAnalysisResult.Status.PASS : ColumnAnalysisResult.Status.FAIL,
                  violation == null
                    ? filtRows.size() + " rows satisfy the filter"
                    : violation);
        }

        return b.build();
    }

    // ─── non-filterable result check ──────────────────────────────────────────

    private String validateNonFilterable(
        String colName, String testVal,
        List<String> cols, List<String[]> baseRows, List<String[]> filtRows
    ) {
        int colIdx = -1;
        for (int i = 0; i < cols.size(); i++)
            if (cols.get(i).equalsIgnoreCase(colName)) { colIdx = i; break; }
        if (colIdx < 0) return null; // column not in baseline result-set, can’t validate
        final int idx = colIdx;

        // All filtered rows must satisfy the condition
        for (int i = 0; i < filtRows.size(); i++) {
            String[] row = filtRows.get(i);
            if (idx < row.length && !testVal.equalsIgnoreCase(row[idx]))
                return "Row " + (i + 1) + " violates filter: "
                     + colName + "=’" + row[idx] + "’ (expected ‘" + testVal + "’)";
        }

        // Count expected from baseline
        long expected = baseRows.stream()
            .filter(r -> idx < r.length && testVal.equalsIgnoreCase(r[idx]))
            .count();
        if (expected > 0 && filtRows.size() != expected) {
            return "Expected " + expected + " rows from baseline (where "
                 + colName + "=‘" + testVal + "’) but got " + filtRows.size();
        }

        return null;
    }

    // ─── helpers ──────────────────────────────────────────────────────────────

    private String pickValue(String colName, List<String> cols, List<String[]> rows) {
        int idx = -1;
        for (int i = 0; i < cols.size(); i++)
            if (cols.get(i).equalsIgnoreCase(colName)) { idx = i; break; }
        if (idx < 0) return null;
        for (String[] row : rows)
            if (idx < row.length && row[idx] != null && !row[idx].isBlank())
                return row[idx];
        return null;
    }

    private String buildQuery(String table, ColumnMetadata col, String value) {
        String quoted = switch (col.getDisplayType()) {
            case "numeric", "boolean" -> value;
            default -> "'" + value.replace("'", "''") + "'";
        };
        return "SELECT * FROM [" + table + "] WHERE [" + col.getName() + "] = " + quoted;
    }

    private void close(Connection c) {
        if (c != null) try { c.close(); } catch (Exception ignored) {}
    }

    private void cleanup(Path p) {
        try { Files.deleteIfExists(p); } catch (IOException ignored) {}
    }

    // ─── JSON serialisation ───────────────────────────────────────────────────

    public String toProgressJson() {
        return "{"
            + "\"status\":"   + js(status.name().toLowerCase())
            + ",\"progress\":" + progress.get()
            + ",\"total\":"    + total
            + ",\"msg\":"      + js(statusMsg)
            + ",\"baselineRows\":" + baselineRows
            + "}";
    }

    public String toResultsJson() {
        long mismatches   = results.stream().filter(ColumnAnalysisResult::hasMismatch).count();
        long passCount    = results.stream().filter(r -> r.resStatus == ColumnAnalysisResult.Status.PASS).count();
        long failCount    = results.stream().filter(r -> r.resStatus == ColumnAnalysisResult.Status.FAIL).count();
        long warnCount    = results.stream().filter(r -> r.resStatus == ColumnAnalysisResult.Status.WARN).count();
        long filterable   = results.stream().filter(r -> r.behavior  == ColumnAnalysisResult.Behavior.FILTERABLE).count();
        long nonFiltrable = results.stream().filter(r -> r.behavior  == ColumnAnalysisResult.Behavior.NON_FILTERABLE).count();

        StringBuilder sb = new StringBuilder()
            .append("{\"table\":").append(js(tableName))
            .append(",\"baselineRows\":").append(baselineRows)
            .append(",\"baselineRequest\":").append(js(baselineRequest))
            .append(",\"total\":").append(results.size())
            .append(",\"mismatches\":").append(mismatches)
            .append(",\"pass\":").append(passCount)
            .append(",\"fail\":").append(failCount)
            .append(",\"warn\":").append(warnCount)
            .append(",\"filterable\":").append(filterable)
            .append(",\"nonFilterable\":").append(nonFiltrable)
            .append(",\"columns\":[");

        boolean first = true;
        for (ColumnAnalysisResult r : results) {
            if (!first) sb.append(",");
            first = false;
            sb.append("{")
              .append("\"col\":").append(js(r.colName))
              .append(",\"type\":").append(js(r.colType))
              .append(",\"rsdFilter\":").append(r.rsdFilterable)
              .append(",\"docFilter\":").append(r.docFilterable == null ? "null" : r.docFilterable)
              .append(",\"docOps\":").append(js(r.docOperators))
              .append(",\"behavior\":").append(js(r.behavior.name()))
              .append(",\"mismatchRsdDoc\":").append(r.mismatchRsdDoc)
              .append(",\"mismatchRsdActual\":").append(r.mismatchRsdActual)
              .append(",\"baselineReq\":").append(js(r.baselineReq))
              .append(",\"filteredReq\":").append(js(r.filteredReq))
              .append(",\"reqStatus\":").append(js(r.reqStatus.name()))
              .append(",\"reqDetail\":").append(js(r.reqDetail))
              .append(",\"resStatus\":").append(js(r.resStatus.name()))
              .append(",\"resDetail\":").append(js(r.resDetail))
              .append(",\"testQuery\":").append(js(r.testQuery))
              .append(",\"testValue\":").append(js(r.testValue))
              .append(",\"baselineRows\":").append(r.baselineRows)
              .append(",\"filteredRows\":").append(r.filteredRows)
              .append("}");
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String js(String s) {
        if (s == null) return "null";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                       .replace("\n", "\\n").replace("\r", "").replace("\t", "\\t")
                + "\"";
    }
}
