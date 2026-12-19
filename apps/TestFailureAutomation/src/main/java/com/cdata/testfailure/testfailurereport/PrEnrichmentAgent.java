package com.cdata.testfailure.testfailurereport;

import java.util.*;

/**
 * Agent 2: Detects open PRs linked to failing providers.
 * <p>
 * Two-phase execution:
 * <ol>
 *   <li><b>Pre-fetch</b> (Phase 1): Fetches all active Azure DevOps PRs in one HTTP call.
 *       Runs in parallel with Jira Agent and Failure History Agent.</li>
 *   <li><b>Map</b> (Phase 2): Maps PRs to providers using Jira dev-status API (primary)
 *       + Azure text search (fallback). Depends on Jira Agent results.</li>
 * </ol>
 * Writes directly to ProviderFailure fields: prIds, openPrCount.
 */
class PrEnrichmentAgent {

    /**
     * Phase 1: Pre-fetches all active Azure DevOps PRs.
     * Returns the raw JSON response body for use in Phase 2.
     */
    static String prefetchActivePrs(boolean hasAzureCreds) {
        if (!hasAzureCreds) return "";

        System.out.println("[PR Agent] Pre-fetching all active Azure DevOps PRs...");
        try {
            return CheckFailures.fetchAllActivePrBody();
        } catch (Exception e) {
            System.out.println("[PR Agent] Pre-fetch failed: " + e.getMessage());
            return "";
        }
    }

    /**
     * Phase 2: Maps PRs to providers using Jira dev-status API + Azure text search fallback.
     * Must run AFTER Jira Agent completes (needs keyToId maps from ProviderFailure).
     */
    static void mapPrsToProviders(List<CheckFailures.ProviderFailure> failures,
                                   boolean hasJiraCreds, boolean hasAzureCreds,
                                   String prBody) {
        if ((!hasJiraCreds && !hasAzureCreds) || failures.isEmpty()) return;

        System.out.println("[PR Agent] Mapping PRs to " + failures.size() + " providers...");

        // Collect ALL unique Jira key→id across all failing providers for batch API extraction
        Map<String, String> allKeyToId = new LinkedHashMap<>();
        for (CheckFailures.ProviderFailure f : failures) {
            allKeyToId.putAll(f.jiraKeyToIdIp);
            allKeyToId.putAll(f.jiraKeyToIdCr);
        }

        // PRIMARY: Extract open PRs via Jira dev-status REST API (no browser, no CAPTCHA)
        Map<String, Set<Integer>> keyToPrIds = Map.of();
        if (hasJiraCreds && !allKeyToId.isEmpty()) {
            keyToPrIds = CheckFailures.fetchJiraLinkedOpenPrs(allKeyToId);
        }

        // Map PRs back to each provider
        System.out.print("[PR Agent] Assigning PRs to providers");
        for (CheckFailures.ProviderFailure f : failures) {
            try {
                Set<Integer> mergedPrIds = new LinkedHashSet<>();

                // Add PRs found via Jira dev-status API
                for (String key : f.jiraKeysIp) {
                    mergedPrIds.addAll(keyToPrIds.getOrDefault(key, Set.of()));
                }
                for (String key : f.jiraKeysCr) {
                    mergedPrIds.addAll(keyToPrIds.getOrDefault(key, Set.of()));
                }

                // FALLBACK: Azure text-based search (only when Jira API found no PRs)
                if (hasAzureCreds && mergedPrIds.isEmpty()
                        && prBody != null && !prBody.isEmpty()) {
                    Set<String> providerKeys = new LinkedHashSet<>(f.jiraKeysIp);
                    providerKeys.addAll(f.jiraKeysCr);
                    // Also match PRs titled with a raised / recently-fixed failure ticket key (e.g. a shared
                    // umbrella ticket whose PR title names only one of its providers).
                    providerKeys.addAll(f.jiraKeysRaised);
                    providerKeys.addAll(f.jiraKeysFixed);
                    List<Integer> azureIds = CheckFailures.findMatchingPrIds(
                            f.provider, providerKeys, prBody);
                    mergedPrIds.addAll(azureIds);
                }

                f.prIds       = new ArrayList<>(mergedPrIds);
                f.openPrCount = f.prIds.size();
            } catch (Exception ignored) {}
            System.out.print(".");
        }
        System.out.println(" done.");
        System.out.println("[PR Agent] Complete.");
    }
}
