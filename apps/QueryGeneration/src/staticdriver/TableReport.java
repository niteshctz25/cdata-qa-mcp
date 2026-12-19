package staticdriver;

import model.TableMetadata;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Everything recorded for one RSD-backed object. */
public class TableReport {
    public final TableMetadata meta;
    public String objectType = "TABLE";               // TABLE | VIEW (from sys_tables when available)
    public final List<TestRecord> records = new ArrayList<>();
    public final Set<String> testedColumns = new LinkedHashSet<>(); // lower-cased names referenced by any query
    public int baselineRows = -1;
    public boolean baselineComplete;
    public String baselineError = "";

    public TableReport(TableMetadata meta) { this.meta = meta; }

    public String name() { return meta.getTableName(); }
    public long count(String status) { return records.stream().filter(r -> status.equals(r.status)).count(); }
}
