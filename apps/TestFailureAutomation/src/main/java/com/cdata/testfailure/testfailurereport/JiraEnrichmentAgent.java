package com.cdata.testfailure.testfailurereport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 1: Fetches Jira ticket status (In Progress, Code Review, Ticket Raised)
 * for each failing provider via the Jira REST API.
 * <p>
 * Runs in parallel with the PR Agent and Failure History Agent.
 * Writes directly to ProviderFailure fields:
 * jiraInProgress, jiraKeysIp, jiraKeyToIdIp, jiraCodeReview, jiraKeysCr,
 * jiraKeyToIdCr, jiraTicketRaised, jiraKeysRaised.
 */
class JiraEnrichmentAgent {

    /** Summary terms that mark a ticket as being about a test/build failure (used for Raised and Fixed-today). */
    private static final String FAILURE_TERMS =
            "Fix test|failing test|test failing|test failure|test case failure|Fix failing|RCA for|OfflineTests|fails in|ARCESB|libs update|Invalid JSON";

    /**
     * Enriches all failing providers with Jira ticket data using BATCH queries.
     * Instead of N×4 sequential HTTP calls, makes only 4 bulk calls (one per status)
     * using {@code component IN (...)} JQL, then distributes results back to each provider.
     */
    static void enrich(List<CheckFailures.ProviderFailure> failures, boolean hasJiraCreds) {
        if (!hasJiraCreds || failures.isEmpty()) return;

        System.out.println("[Jira Agent] Starting BATCH enrichment for " + failures.size() + " providers...");
        long start = System.currentTimeMillis();

        // Build component list and mapping: component → list of ProviderFailure
        Map<String, List<CheckFailures.ProviderFailure>> componentToProviders = new LinkedHashMap<>();
        List<String> allComponents = new ArrayList<>();

        for (CheckFailures.ProviderFailure f : failures) {
            String comp = CheckFailures.toJiraComponent(f.provider);
            componentToProviders.computeIfAbsent(comp, k -> new ArrayList<>()).add(f);
            if (!allComponents.contains(comp)) {
                allComponents.add(comp);
            }
        }

        // Batch 1: In Progress (one API call for all components)
        try {
            Map<String, CheckFailures.JiraStatusResult> ipResults =
                    CheckFailures.queryJiraByStatusBatch(allComponents, "In Progress", null);
            for (Map.Entry<String, List<CheckFailures.ProviderFailure>> entry : componentToProviders.entrySet()) {
                CheckFailures.JiraStatusResult result = ipResults.getOrDefault(entry.getKey(),
                        new CheckFailures.JiraStatusResult(0, List.of(), Map.of()));
                for (CheckFailures.ProviderFailure f : entry.getValue()) {
                    f.jiraInProgress = result.count();
                    f.jiraKeysIp     = result.keys();
                    f.jiraKeyToIdIp  = result.keyToId();
                }
            }
        } catch (Exception e) {
            System.out.println("[Jira Agent] Batch In Progress failed: " + e.getMessage());
        }

        // Batch 2: Code Review (one API call)
        try {
            Map<String, CheckFailures.JiraStatusResult> crResults =
                    CheckFailures.queryJiraByStatusBatch(allComponents, "Code Review", null);
            for (Map.Entry<String, List<CheckFailures.ProviderFailure>> entry : componentToProviders.entrySet()) {
                CheckFailures.JiraStatusResult result = crResults.getOrDefault(entry.getKey(),
                        new CheckFailures.JiraStatusResult(0, List.of(), Map.of()));
                for (CheckFailures.ProviderFailure f : entry.getValue()) {
                    f.jiraCodeReview = result.count();
                    f.jiraKeysCr     = result.keys();
                    f.jiraKeyToIdCr  = result.keyToId();
                }
            }
        } catch (Exception e) {
            System.out.println("[Jira Agent] Batch Code Review failed: " + e.getMessage());
        }

        // Batch 3+4: Ticket Raised (New + Ready with "Fix failing test" summary)
        try {
            List<String> raisedKeysAll = new ArrayList<>();
            Map<String, List<String>> raisedByComponent = new LinkedHashMap<>();

            // Any not-yet-started/parked status counts as "raised" (a ticket exists, so don't pick it up again):
            // New/Ready plus On Hold (e.g. RCA parked behind a shared umbrella ticket), Refinement and Selected for Development.
            // Summary terms also cover the RCA-task wording ("Test case failure", "RCA for") and shared libs-change tickets
            // ("Fix failing tests after libs update from ARCESB-16113", "Invalid JSON") whose summary names no provider.
            for (String status : List.of("New", "Ready", "On Hold", "Refinement", "Selected for Development")) {
                Map<String, CheckFailures.JiraStatusResult> nrResults =
                        CheckFailures.queryJiraByStatusBatch(allComponents, status, FAILURE_TERMS);
                for (Map.Entry<String, CheckFailures.JiraStatusResult> r : nrResults.entrySet()) {
                    raisedByComponent.computeIfAbsent(r.getKey(), k -> new ArrayList<>())
                            .addAll(r.getValue().keys());
                }
            }

            for (Map.Entry<String, List<CheckFailures.ProviderFailure>> entry : componentToProviders.entrySet()) {
                // de-duplicate (a key can match more than one status/summary pass)
                List<String> raised = new ArrayList<>(new java.util.LinkedHashSet<>(
                        raisedByComponent.getOrDefault(entry.getKey(), List.of())));
                for (CheckFailures.ProviderFailure f : entry.getValue()) {
                    f.jiraKeysRaised   = raised;
                    f.jiraTicketRaised = raised.size();
                }
            }
        } catch (Exception e) {
            System.out.println("[Jira Agent] Batch Ticket Raised failed: " + e.getMessage());
        }

        // Batch 5+6: "Fixed today" — failure tickets Closed / Resolved(D) in the last 2 days. The nightly build still
        // lists the provider as failing until it re-runs, so show it as fixed instead of "Pickup Priority".
        try {
            Map<String, List<String>> fixedByComponent = new LinkedHashMap<>();
            for (String status : List.of("Closed", "Resolved(D)")) {
                Map<String, CheckFailures.JiraStatusResult> fxResults =
                        CheckFailures.queryJiraByStatusBatch(allComponents, status, FAILURE_TERMS, " AND updated >= -2d");
                for (Map.Entry<String, CheckFailures.JiraStatusResult> r : fxResults.entrySet()) {
                    fixedByComponent.computeIfAbsent(r.getKey(), k -> new ArrayList<>()).addAll(r.getValue().keys());
                }
            }
            for (Map.Entry<String, List<CheckFailures.ProviderFailure>> entry : componentToProviders.entrySet()) {
                List<String> fixed = new ArrayList<>(new java.util.LinkedHashSet<>(
                        fixedByComponent.getOrDefault(entry.getKey(), List.of())));
                for (CheckFailures.ProviderFailure f : entry.getValue()) {
                    f.jiraKeysFixed = fixed;
                }
            }
        } catch (Exception e) {
            System.out.println("[Jira Agent] Batch Fixed-today failed: " + e.getMessage());
        }

        long elapsed = (System.currentTimeMillis() - start) / 1000;
        System.out.println("[Jira Agent] Complete — " + failures.size() + " providers enriched in " + elapsed + "s (4 batch calls).");
    }
}
