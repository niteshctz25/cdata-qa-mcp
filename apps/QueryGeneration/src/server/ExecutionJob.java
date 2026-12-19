package server;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

public class ExecutionJob {
    public enum Status { RUNNING, DONE, CANCELLED }

    public final String        id;
    public final String        tableName;
    public volatile Status     status          = Status.RUNNING;
    public final AtomicInteger progress        = new AtomicInteger(0);
    public volatile int        total;
    public volatile boolean    cancelRequested = false;

    // Baseline: SELECT * snapshot captured before query execution. Used both for
    // AI context (first rows) and to compute the expected result set of a WHERE query.
    public volatile List<String>   baselineCols = new ArrayList<>();
    public volatile List<String[]> baselineRows = new ArrayList<>();
    // True when the baseline holds the ENTIRE table (row count < capture cap), so
    // the expected result set of a filter can be computed exactly.
    public volatile boolean        baselineComplete = false;
    // Outgoing API request for the plain SELECT * baseline — the reference we diff
    // each filtered query's request against to decide server- vs client-side filtering.
    public volatile String         baselineRequest  = "";

    // Each entry: [query, "PASS"|"WARN"|"FAIL", message, rowsJson, requestText, filterClass]
    // rowsJson: compact JSON array of the first 5 result rows (columns as keys)
    // requestText: outgoing API request sliced from the driver verbose log ("" if unavailable)
    // filterClass: "SERVER" | "CLIENT" | "" — derived by diffing this query's request vs baseline
    // Index-aligned 1:1 with the queries the client submitted — nothing else is added
    // here, since the UI builds its result rows from that same query list by index.
    public final List<String[]> results = new CopyOnWriteArrayList<>();

    // One-time column data-mapping check on the baseline SELECT * (declared vs
    // returned columns). Kept separate from `results` so it doesn't shift the
    // per-query index alignment between the UI's query list and job.results.
    // {label, "PASS"|"WARN"|"FAIL", message, rowsJson, requestText, filterClass}
    public volatile String[] dataMappingResult = null;

    // Tables fetched (twice, to detect volatile columns) for independent join verification.
    public final java.util.Map<String, query.JoinValidator.Table> joinTables = new java.util.HashMap<>();

    public ExecutionJob(String id, String tableName, int total) {
        this.id        = id;
        this.tableName = tableName;
        this.total     = total;
    }

    public long passed() { return results.stream().filter(r -> "PASS".equals(r[1])).count(); }
    public long warned() { return results.stream().filter(r -> "WARN".equals(r[1])).count(); }
    public long failed() { return results.stream().filter(r -> "FAIL".equals(r[1])).count(); }
}
