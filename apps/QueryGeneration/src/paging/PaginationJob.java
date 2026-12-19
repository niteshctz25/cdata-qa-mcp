package paging;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** State of one pagination run over many objects. */
public class PaginationJob {
    public enum Status { RUNNING, DONE, CANCELLED }

    /** One executed query (or a "Not tested" / "paging not exercised" object row). */
    public static class Result {
        public String object = "", objectType = "TABLE", query = "";
        public int pageSize;                       // 0 = not applicable
        public String status = "";                 // Pass | Fail | Pass (derived view) | Pass (paging not exercised) | Not tested
        public String expectedRows = "", returnedRows = "";
        public String expectedPerPage = "", observedPerPage = "";
        public String expectedRequests = "", observedRequests = "", cursorRequests = "";
        public String notes = "";
        public String requestLog = "";             // redacted request lines from this query's own log
    }

    public static class Config {
        public List<Integer> pageSizes = List.of(8);
        public int smallPageSize = 3;              // used for objects whose row count fits in one page
        public int bigPageSize = 0;                // 0 = off; e.g. 500 (API maximum) for objects larger than a page
        public java.util.Set<String> derivedViews = new java.util.HashSet<>();   // lower-cased names
    }

    public final String id;
    public final Config config;
    public final List<String> objects;
    public volatile Status status = Status.RUNNING;
    public final AtomicInteger progress = new AtomicInteger(0);   // objects completed
    public volatile String current = "";
    public volatile boolean cancelRequested = false;
    public volatile String driverVersion = "";
    public final List<Result> results = new CopyOnWriteArrayList<>();

    public PaginationJob(String id, List<String> objects, Config config) {
        this.id = id; this.objects = objects; this.config = config;
    }

    public int total() { return objects.size(); }
    public long count(String status) { return results.stream().filter(r -> status.equals(r.status)).count(); }
}
