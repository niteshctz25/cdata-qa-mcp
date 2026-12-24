package staticdriver;

/** One executed test query (or the baseline SELECT *) and its verdict. */
public class TestRecord {
    public String category = "";     // Baseline | Single-column filter | Negative (near-miss) | AND (keys) | AND | Enum value | Enum negative
    public String column   = "";     // column(s) referenced by the WHERE clause
    public String operator = "";     // filter operator(s)
    public String query    = "";
    public String status   = "";     // PASS | WARN | FAIL
    public String result   = "";     // "<n> row(s) returned" or "ERROR: <driver message>"
    public String comments = "";     // validator reasoning / error-message-quality verdict
    public Integer expectedRows;     // computed from the full SELECT * baseline (null = not computable)
    public Integer actualRows;       // null when the query errored
    public String pushdown = "";     // Server-side | Client-side | Partial | Not determinable
    public String request  = "";     // outgoing API request captured from the driver log
    public String aiComment = "";    // AI-written query-vs-API-request-vs-result mismatch note, filled right after the query ran
    public String error    = "";     // exception message, if any

    public String faStatus = "", faAnalysis = "";   // filter-handling verdict + API analysis text (see FilterAnalysis)
    public int requestCount;                         // outgoing API requests caused by the statement

    // Used by the stored-procedure, driver-property and CUD runners.
    public String object        = "";   // table / view / procedure / property the test belongs to
    public String testCase      = "";   // short name of the check
    public String operation     = "";   // INSERT | UPDATE | DELETE | EXEC | CONNECT | DOC
    public String rowsAffected  = "";
    public String generatedKeys = "";

    public static TestRecord of(String object, String category, String testCase, String query) {
        TestRecord r = new TestRecord();
        r.object = object; r.category = category; r.testCase = testCase; r.query = query;
        return r;
    }
}
