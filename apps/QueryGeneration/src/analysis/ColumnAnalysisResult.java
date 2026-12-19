package analysis;

public class ColumnAnalysisResult {

    public enum Behavior { FILTERABLE, NON_FILTERABLE, UNKNOWN }
    public enum Status   { PASS, WARN, FAIL, SKIP }

    // ── column metadata ───────────────────────────────────────────────────────
    public final String  colName;
    public final String  colType;
    public final boolean rsdFilterable;

    // ── API documentation ─────────────────────────────────────────────────────
    public final Boolean docFilterable;   // null = no docs provided
    public final String  docOperators;    // e.g. "=,LIKE,IN"

    // ── request comparison ────────────────────────────────────────────────────
    public final String   baselineReq;   // toString of baseline HttpRequestInfo
    public final String   filteredReq;   // toString of filtered HttpRequestInfo
    public final Behavior behavior;      // from request diff

    // ── mismatch flags ────────────────────────────────────────────────────────
    /** RSD filterable flag differs from API docs filterable flag. */
    public final boolean mismatchRsdDoc;
    /** RSD says filterable but driver sends the same request as SELECT *. */
    public final boolean mismatchRsdActual;

    // ── validation ────────────────────────────────────────────────────────────
    public final Status reqStatus;
    public final String reqDetail;
    public final Status resStatus;
    public final String resDetail;

    // ── test info ─────────────────────────────────────────────────────────────
    public final String testQuery;
    public final String testValue;
    public final int    baselineRows;
    public final int    filteredRows;

    private ColumnAnalysisResult(Builder b) {
        colName           = b.colName;
        colType           = b.colType;
        rsdFilterable     = b.rsdFilterable;
        docFilterable     = b.docFilterable;
        docOperators      = b.docOperators;
        baselineReq       = b.baselineReq;
        filteredReq       = b.filteredReq;
        behavior          = b.behavior;
        mismatchRsdDoc    = b.mismatchRsdDoc;
        mismatchRsdActual = b.mismatchRsdActual;
        reqStatus         = b.reqStatus;
        reqDetail         = b.reqDetail;
        resStatus         = b.resStatus;
        resDetail         = b.resDetail;
        testQuery         = b.testQuery;
        testValue         = b.testValue;
        baselineRows      = b.baselineRows;
        filteredRows      = b.filteredRows;
    }

    public boolean hasMismatch() { return mismatchRsdDoc || mismatchRsdActual; }

    // ── builder ───────────────────────────────────────────────────────────────

    public static class Builder {
        String  colName = "", colType = "";
        boolean rsdFilterable;
        Boolean docFilterable;
        String  docOperators, baselineReq, filteredReq, reqDetail, resDetail, testQuery, testValue;
        Behavior behavior  = Behavior.UNKNOWN;
        boolean  mismatchRsdDoc, mismatchRsdActual;
        Status   reqStatus = Status.SKIP, resStatus = Status.SKIP;
        int      baselineRows, filteredRows;

        public Builder col(String n, String t, boolean f) { colName=n; colType=t; rsdFilterable=f; return this; }
        public Builder doc(Boolean f, String ops)          { docFilterable=f; docOperators=ops; return this; }
        public Builder reqs(String base, String filt)      { baselineReq=base; filteredReq=filt; return this; }
        public Builder beh(Behavior v)                     { behavior=v; return this; }
        public Builder mm(boolean doc, boolean actual)     { mismatchRsdDoc=doc; mismatchRsdActual=actual; return this; }
        public Builder req(Status s, String d)             { reqStatus=s; reqDetail=d; return this; }
        public Builder res(Status s, String d)             { resStatus=s; resDetail=d; return this; }
        public Builder test(String q, String v)            { testQuery=q; testValue=v; return this; }
        public Builder counts(int base, int filt)          { baselineRows=base; filteredRows=filt; return this; }
        public ColumnAnalysisResult build()                { return new ColumnAnalysisResult(this); }
    }
}
