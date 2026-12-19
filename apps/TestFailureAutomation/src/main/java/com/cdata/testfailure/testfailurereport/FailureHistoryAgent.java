package com.cdata.testfailure.testfailurereport;

import java.util.List;

/**
 * Agent 3: Fetches failure history ("When did this start failing?") for each provider.
 * <p>
 * Opens a browser session via Edge CDP and navigates to each provider's detail page.
 * Completely independent of Jira and PR agents — runs fully in parallel.
 * This is typically the slowest agent (minutes of browser navigation).
 * <p>
 * Writes directly to {@link CheckFailures.ProviderFailure#failureSince}.
 */
class FailureHistoryAgent {

    /**
     * Enriches all failing providers with failure history data.
     * Opens an Edge CDP browser session and navigates to each provider's detail page
     * to determine when the test started failing.
     */
    static void enrich(List<CheckFailures.ProviderFailure> failures, String dateForUrl) {
        if (failures.isEmpty()) return;

        System.out.println("[History Agent] Starting failure history for "
                + failures.size() + " providers...");
        CheckFailures.fetchFailureHistory(failures, dateForUrl);
        System.out.println("[History Agent] Complete.");
    }
}
