package server;

import analysis.TableAnalysisJob;
import db.DriverShimLoader;
import model.TableMetadata;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class AppState {
    private static final AppState INSTANCE = new AppState();
    public static AppState get() { return INSTANCE; }
    private AppState() {}

    public final    String  sessionId       = UUID.randomUUID().toString().replace("-","").substring(0,12);
    public volatile String  telemetryUrl   = "";

    public volatile String connectionString = "";
    public volatile String jarPath         = "";
    public volatile String driverClassName = "";
    public volatile String rsdPath         = "";
    public volatile String docsUrl         = "";
    public volatile String aiApiKey        = "";
    public volatile boolean configured     = false;
    public volatile boolean connected      = false;
    public volatile String  connectionError = "";
    public volatile String  discoverInfo    = ""; // why table discovery came back empty (surfaced in UI)
    public volatile String  driverType     = "UNKNOWN"; // STATIC | SEMI_DYNAMIC | DYNAMIC

    public volatile DriverShimLoader   driverLoader = null;
    public volatile List<TableMetadata> tables       = new ArrayList<>();

    // Driver verbose log for the active execution connection — sliced per query
    // to capture the outgoing API request that each SQL statement produced.
    public volatile String logFilePath = "";

    // Foreign keys from sys_foreignkeys: {childTable, childColumn, parentTable, parentColumn}.
    // null = not loaded yet for this connection; empty = loaded but none/unsupported.
    public volatile List<String[]> foreignKeys = null;
    public volatile String foreignKeyInfo = "";

    public final Map<String, paging.PaginationJob> pagingJobs = new ConcurrentHashMap<>();

    public final Map<String, ExecutionJob>      jobs         = new ConcurrentHashMap<>();
    public final Map<String, TableAnalysisJob>  analysisJobs = new ConcurrentHashMap<>();

    public synchronized void resetConnection() {
        if (driverLoader != null) {
            try { driverLoader.disconnect(); } catch (Exception ignored) {}
            driverLoader = null;
        }
        connected       = false;
        connectionError = "";
        foreignKeys     = null;
    }
}
