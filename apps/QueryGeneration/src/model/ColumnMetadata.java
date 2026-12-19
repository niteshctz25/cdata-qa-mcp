package model;

public class ColumnMetadata {
    private String name;
    private String xsType; // string, datetime, boolean, int, etc.
    private boolean isKey;
    private boolean isReadonly;
    private boolean isFilterable;
    private boolean isMirror;
    private boolean isPseudoColumn; // <input> element
    private String supportedOperators; // from RSD
    private boolean isQueryable;
    private String description;
    private boolean isRequired;
    private String references = ""; // RSD references="Table.col" (foreign key target)
    private Boolean insertable;   // RSD insertable / other:isInsertable (null = not stated)
    private Boolean insertRequired; // other:isRequired - required when INSERTing (NOT a mandatory SELECT filter)
    private Boolean updatable;    // RSD updatable / other:isUpdateable (null = not stated)
    private boolean isPathParameter; // other:pathparameter - request input, not a returned/filterable data column
    // Valid values for enum/picklist columns — from RSD other:allowedValues or <item> children
    private java.util.List<String> allowedValues = new java.util.ArrayList<>();

    public ColumnMetadata(String name, String xsType, boolean isKey, boolean isReadonly,
                          boolean isFilterable, boolean isMirror, boolean isPseudoColumn,
                          String supportedOperators, boolean isQueryable, String description,
                          boolean isRequired) {
        this.name = name;
        this.xsType = xsType;
        this.isKey = isKey;
        this.isReadonly = isReadonly;
        this.isFilterable = isFilterable;
        this.isMirror = isMirror;
        this.isPseudoColumn = isPseudoColumn;
        this.supportedOperators = supportedOperators;
        this.isQueryable = isQueryable;
        this.description = description;
        this.isRequired = isRequired;
    }

    public String getName() { return name; }
    public String getXsType() { return xsType; }
    public boolean isKey() { return isKey; }
    public void setKey(boolean v) { this.isKey = v; }
    public boolean isReadonly() { return isReadonly; }
    public void setReadonly(boolean v) { this.isReadonly = v; }
    public boolean isFilterable() { return isFilterable; }
    public void setFilterable(boolean v) { this.isFilterable = v; }
    public boolean isMirror() { return isMirror; }
    public boolean isPseudoColumn() { return isPseudoColumn; }
    public String getReferences() { return references; }
    public void setReferences(String v) { this.references = v != null ? v : ""; }
    public void setInsertRequired(Boolean v) { this.insertRequired = v; }
    public boolean isInsertRequired() { return Boolean.TRUE.equals(insertRequired); }
    public Boolean getInsertable() { return insertable; }
    public void setInsertable(Boolean v) { this.insertable = v; }
    public Boolean getUpdatable() { return updatable; }
    public void setUpdatable(Boolean v) { this.updatable = v; }
    /** INSERT-able: explicit attribute wins; otherwise any non-readonly, non-key, non-input column. */
    public boolean canInsert() {
        if (isPseudoColumn) return false;
        if (insertable != null) return insertable && !(isReadonly && !insertable);
        return !isReadonly && !isKey;
    }
    /** UPDATE-able: explicit attribute wins; otherwise any non-readonly, non-key, non-input column. */
    public boolean canUpdate() {
        if (isPseudoColumn) return false;
        if (updatable != null) return updatable;
        return !isReadonly && !isKey;
    }
    public boolean isPathParameter() { return isPathParameter; }
    public void setPathParameter(boolean v) { this.isPathParameter = v; }
    /** Input-only columns (pseudocolumns / path parameters) are only tested with =, IN and OR. */
    public boolean isInputOnly() { return isPseudoColumn || isPathParameter; }
    public String getSupportedOperators() { return supportedOperators; }
    public boolean isQueryable() { return isQueryable; }
    public String getDescription() { return description; }
    public boolean isRequired() { return isRequired; }
    public void setRequired(boolean v) { this.isRequired = v; }
    public java.util.List<String> getAllowedValues() { return allowedValues; }
    public void setAllowedValues(java.util.List<String> v) { this.allowedValues = v != null ? v : new java.util.ArrayList<>(); }

    /**
     * Maps any RSD / JDBC type name to one of the generator's categories using the SQL-92
     * type families: numeric, datetime, boolean, binary, string (character types and the default).
     * Length / precision suffixes ("varchar(255)", "decimal(10,2)") and an "xs:" prefix are ignored.
     */
    public String getDisplayType() {
        if (xsType == null) return "string";
        String t = xsType.toLowerCase().trim();
        if (t.startsWith("xs:")) t = t.substring(3);
        t = t.replaceAll("\\(.*\\)", "").replaceAll("[^a-z0-9 ]", "").trim();
        if (t.startsWith("unsigned ")) t = t.substring(9);
        switch (t) {
            // SQL-92 exact + approximate numerics (and common vendor aliases)
            case "int": case "integer": case "smallint": case "bigint": case "tinyint": case "mediumint":
            case "short": case "long": case "byte": case "ubyte": case "ushort": case "uint": case "ulong":
            case "numeric": case "decimal": case "dec": case "number": case "money": case "smallmoney":
            case "currency": case "float": case "real": case "double": case "double precision":
            case "serial": case "bigserial": case "int32": case "int64": case "integer32": case "integer64":
                return "numeric";
            // SQL-92 datetime types (+ vendor aliases)
            case "date": case "time": case "timestamp": case "datetime": case "datetime2": case "smalldatetime":
            case "timestamptz": case "timetz": case "timestamp with time zone": case "time with time zone":
            case "timestamp without time zone": case "time without time zone": case "datetimeoffset":
            case "interval":
                return "datetime";
            case "boolean": case "bool": case "bit":
                return "boolean";
            // binary data cannot be compared with <, LIKE etc.
            case "binary": case "varbinary": case "blob": case "bytea": case "image": case "bytes": case "base64":
                return "binary";
            // SQL-92 character types, text, identifiers and anything unknown
            default:
                return "string";
        }
    }
}

