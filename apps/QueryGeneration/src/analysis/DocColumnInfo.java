package analysis;

public class DocColumnInfo {
    public final String  name;
    public final boolean filterable;
    public final String  operators;   // e.g. "=,LIKE,IN,<,>"

    public DocColumnInfo(String name, boolean filterable, String operators) {
        this.name       = name;
        this.filterable = filterable;
        this.operators  = operators;
    }
}
