package model;

import java.util.List;

public class TableMetadata {
    private final String tableName;
    private final List<ColumnMetadata> columns;
    private final boolean dynamic;   // true = discovered via JDBC, no RSD backing
    private volatile String catalog = "";
    private volatile String schema  = "";
    private volatile String tableType = "TABLE";   // TABLE or VIEW (from sys_tables)
    // Which DML operations the object supports (from RSD rsb:script methods; views are read-only)
    private volatile boolean insertSupported = false;
    private volatile boolean updateSupported = false;
    private volatile boolean deleteSupported = false;
    private volatile boolean capabilitiesKnown = false; // false until RSD parsed

    public TableMetadata(String tableName, List<ColumnMetadata> columns) {
        this(tableName, columns, false);
    }

    public TableMetadata(String tableName, List<ColumnMetadata> columns, boolean dynamic) {
        this.tableName = tableName;
        this.columns   = columns;
        this.dynamic   = dynamic;
    }

    public String  getTableName() { return tableName; }
    public List<ColumnMetadata> getColumns() { return columns; }
    public boolean isDynamic()    { return dynamic; }
    public String  getCatalog()   { return catalog; }
    public String  getSchema()    { return schema; }
    public void    setCatalog(String c) { this.catalog = c != null ? c : ""; }
    public void    setSchema(String s)  { this.schema  = s != null ? s : ""; }

    public String  getTableType() { return tableType; }
    public void    setTableType(String t) { this.tableType = t != null && !t.isEmpty() ? t : "TABLE"; }
    public boolean isView() { return "VIEW".equalsIgnoreCase(tableType); }

    public boolean isInsertSupported() { return insertSupported; }
    public boolean isUpdateSupported() { return updateSupported; }
    public boolean isDeleteSupported() { return deleteSupported; }
    public void setInsertSupported(boolean v) { this.insertSupported = v; }
    public void setUpdateSupported(boolean v) { this.updateSupported = v; }
    public void setDeleteSupported(boolean v) { this.deleteSupported = v; }
    public boolean isCapabilitiesKnown() { return capabilitiesKnown; }
    public void setCapabilitiesKnown(boolean v) { this.capabilitiesKnown = v; }

    /** Alias used in some UI-facing code. */
    public String getName() { return tableName; }

    @Override public String toString() { return tableName; }
}

