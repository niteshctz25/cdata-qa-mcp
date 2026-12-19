package com.cdata.testfailure.testfailurereport;

import java.util.List;
import java.util.concurrent.*;

/**
 * Orchestrates parallel execution of the 3 enrichment agents for Phase-1 report generation.
 * <pre>
 *   ┌── Jira Agent (HTTP) ──────────────────┐
 *   │                                        ├── PR Mapping ──────────┐
 *   ├── Azure PR Pre-fetch (HTTP) ───────────┘                        │
 *   │                                                                  │
 *   ├── Failure History Agent (browser CDP) ──────────────────────────┤
 *   └────────────────────────────────────────────────────────── DONE ─┘
 * </pre>
 * Each agent writes to non-overlapping fields on ProviderFailure,
 * so no synchronization is needed on the mutable objects.
 */
class EnrichmentOrchestrator {

    private static final int TIMEOUT_MINUTES = 10;

    static void enrichAll(List<CheckFailures.ProviderFailure> failures,
                           String dateForUrl,
                           boolean hasJiraCreds,
                           boolean hasAzureCreds) {
        if (failures.isEmpty()) return;

        System.out.println();
        System.out.println("═══════════════════════════════════════════════════════════");
        System.out.println("  Starting parallel enrichment with 3 agents...");
        System.out.println("  • Jira Agent     : Ticket status (In Progress / Code Review / Raised)");
        System.out.println("  • PR Agent       : Open PRs (Jira dev-status API + Azure fallback)");
        System.out.println("  • History Agent  : Failure duration (browser navigation)");
        System.out.println("═══════════════════════════════════════════════════════════");
        System.out.println();

        long startTime = System.currentTimeMillis();

        ExecutorService pool = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });

        try {
            // ── Agent 1: Jira enrichment (pure HTTP) ──────────────────────────
            CompletableFuture<Void> jiraFuture = CompletableFuture.runAsync(
                    () -> JiraEnrichmentAgent.enrich(failures, hasJiraCreds), pool);

            // ── Agent 2 Phase 1: Azure PR pre-fetch (one HTTP call) ───────────
            CompletableFuture<String> azurePreFetch = CompletableFuture.supplyAsync(
                    () -> PrEnrichmentAgent.prefetchActivePrs(hasAzureCreds), pool);

            // ── Agent 3: Failure History (browser CDP — slowest, fully independent) ──
            CompletableFuture<Void> historyFuture = CompletableFuture.runAsync(
                    () -> FailureHistoryAgent.enrich(failures, dateForUrl), pool);

            // ── Agent 2 Phase 2: PR mapping (depends on Jira + Azure body) ────
            CompletableFuture<Void> prMapping = jiraFuture
                    .thenCombineAsync(azurePreFetch, (ignored, azureBody) -> {
                        PrEnrichmentAgent.mapPrsToProviders(
                                failures, hasJiraCreds, hasAzureCreds, azureBody);
                        return null; // Void
                    }, pool);

            // ── Wait for all agents to complete ───────────────────────────────
            CompletableFuture.allOf(prMapping, historyFuture)
                    .orTimeout(TIMEOUT_MINUTES, TimeUnit.MINUTES)
                    .join();

        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TimeoutException) {
                System.out.println("⚠ Enrichment timed out after " + TIMEOUT_MINUTES
                        + " minutes — some data may be incomplete.");
            } else {
                System.out.println("⚠ Enrichment error: " + rootCause(e));
            }
            // Set N/A for any providers missing failure history
            for (CheckFailures.ProviderFailure f : failures) {
                if (f.failureSince == null || f.failureSince.isEmpty()) {
                    f.failureSince = "N/A";
                }
            }
        } finally {
            pool.shutdownNow();
            try { pool.awaitTermination(5, TimeUnit.SECONDS); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }

        long elapsed = (System.currentTimeMillis() - startTime) / 1000;
        System.out.println();
        System.out.println("═══════════════════════════════════════════════════════════");
        System.out.println("  All agents complete (" + elapsed + "s total)");
        System.out.println("═══════════════════════════════════════════════════════════");
        System.out.println();
    }

    private static String rootCause(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
    }
}
