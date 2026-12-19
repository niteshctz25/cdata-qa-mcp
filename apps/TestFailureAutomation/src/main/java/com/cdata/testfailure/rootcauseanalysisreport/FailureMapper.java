package com.cdata.testfailure.rootcauseanalysisreport;

import java.util.*;
import java.util.Locale;

/**
 * Maps merged {@link PRCommit} records to a list of failing provider names.
 * <p>
 * Matching strategy:
 * <ol>
 *   <li><b>Provider-specific</b>: Name match in PR description (raw, CamelCase-split, prefixed)</li>
 *   <li><b>Shared-code</b>: PRs touching Core, ExecModel, or ProviderBase files
 *       are matched to <b>all</b> failing providers — these shared layers can break any provider</li>
 * </ol>
 *
 * <b>Phase-3 only — no dependency on Phase-1 or Phase-2 classes.</b>
 */
public final class FailureMapper {

    /** Impact areas considered "shared" — changes here can affect any provider. */
    private static final Set<String> SHARED_IMPACT_AREAS =
            Set.of("Core", "ExecModel", "ProviderBase");

    private FailureMapper() {}

    /**
     * Produces one {@link ProviderAnalysis} per failing provider.
     */
    public static List<ProviderAnalysis> map(List<String> failingProviders, List<PRCommit> commits) {
        // Pre-collect shared-code PRs (Core/ExecModel/ProviderBase)
        List<PRCommit> sharedCodePRs = new ArrayList<>();
        for (PRCommit c : commits) {
            if (SHARED_IMPACT_AREAS.contains(c.impactArea())) {
                sharedCodePRs.add(c);
            }
        }

        List<ProviderAnalysis> results = new ArrayList<>();
        for (String rawName : failingProviders) {
            if (rawName == null || rawName.isBlank()) continue;
            String providerName = rawName.trim();

            // 1. Provider-specific matches (by name in description)
            List<PRCommit> nameMatched = findMatchingCommits(providerName, commits);

            // 2. Shared-code matches (Core/ExecModel/ProviderBase PRs → all providers)
            // Deduplicate by PR number
            Set<Integer> seenPrIds = new LinkedHashSet<>();
            List<PRCommit> allMatched = new ArrayList<>();
            for (PRCommit c : nameMatched) {
                if (seenPrIds.add(c.prNumber())) allMatched.add(c);
            }
            for (PRCommit c : sharedCodePRs) {
                if (seenPrIds.add(c.prNumber())) allMatched.add(c);
            }

            boolean prFound = !allMatched.isEmpty();
            String analysis = buildAnalysisText(nameMatched, sharedCodePRs, allMatched);
            results.add(new ProviderAnalysis(providerName, prFound, List.copyOf(allMatched), analysis));
        }
        return results;
    }

    // ── Analysis text ─────────────────────────────────────────────────────────

    private static String buildAnalysisText(List<PRCommit> nameMatched,
                                            List<PRCommit> sharedCodePRs,
                                            List<PRCommit> allMatched) {
        if (allMatched.isEmpty()) {
            return "No recent changes found (check older commits or environment)";
        }

        boolean hasProviderMatch = !nameMatched.isEmpty();
        boolean hasSharedMatch   = allMatched.stream()
                .anyMatch(c -> SHARED_IMPACT_AREAS.contains(c.impactArea()));

        if (hasProviderMatch && hasSharedMatch) {
            return "Provider-specific PR + shared code changes (Core/ProviderBase/ExecModel) found";
        } else if (hasProviderMatch) {
            return "Provider-specific PR may have caused failure";
        } else {
            // Only shared code matches
            long core = allMatched.stream().filter(c -> "Core".equals(c.impactArea())).count();
            long exec = allMatched.stream().filter(c -> "ExecModel".equals(c.impactArea())).count();
            long pb   = allMatched.stream().filter(c -> "ProviderBase".equals(c.impactArea())).count();
            List<String> areas = new ArrayList<>();
            if (core > 0) areas.add("Core(" + core + ")");
            if (exec > 0) areas.add("ExecModel(" + exec + ")");
            if (pb > 0)   areas.add("ProviderBase(" + pb + ")");
            return "Shared code change may have caused failure: " + String.join(", ", areas);
        }
    }

    // ── internal matching ─────────────────────────────────────────────────────

    private static List<PRCommit> findMatchingCommits(String providerName, List<PRCommit> commits) {
        Set<String> searchTerms = buildSearchTerms(providerName);
        List<PRCommit> matched = new ArrayList<>();
        for (PRCommit commit : commits) {
            if (commitsMatchProvider(commit, searchTerms)) {
                matched.add(commit);
            }
        }
        return matched;
    }

    /**
     * Builds a set of lowercase search terms for the given provider name.
     * <ul>
     *   <li>{@code bigcommerce} — raw normalized (no prefix)</li>
     *   <li>{@code big commerce} — CamelCase split with spaces</li>
     *   <li>{@code providerbigcommerce} — with "provider" prefix</li>
     * </ul>
     */
    static Set<String> buildSearchTerms(String providerName) {
        Set<String> terms = new LinkedHashSet<>();
        String stripped = providerName.startsWith("Provider")
                ? providerName.substring("Provider".length())
                : providerName;

        String lower        = stripped.toLowerCase(Locale.ROOT);
        String lowerWithPfx = providerName.toLowerCase(Locale.ROOT);
        String split        = splitCamelCase(stripped).toLowerCase(Locale.ROOT);

        terms.add(lower);
        terms.add(lowerWithPfx);
        if (!split.equals(lower)) terms.add(split);

        String joined = split.replace(" ", "");
        if (!joined.equals(lower)) terms.add(joined);

        return terms;
    }

    /**
     * Checks whether any of the provider search terms appear in the commit's description,
     * Jira keys are not used here since Phase-3 does not call Jira APIs.
     */
    private static boolean commitsMatchProvider(PRCommit commit, Set<String> terms) {
        String desc = commit.description().toLowerCase(Locale.ROOT);
        for (String term : terms) {
            if (desc.contains(term)) return true;
        }
        // Also check changed file paths for provider-specific directories
        for (String file : commit.changedFiles()) {
            String fileLower = file.toLowerCase(Locale.ROOT).replace('\\', '/');
            for (String term : terms) {
                if (fileLower.contains(term)) return true;
            }
        }
        return false;
    }

    /**
     * Splits a CamelCase string by inserting a space before each uppercase letter
     * that follows a lowercase letter. E.g. {@code BigCommerce} → {@code Big Commerce}.
     */
    static String splitCamelCase(String input) {
        return input.replaceAll("([a-z])([A-Z])", "$1 $2")
                    .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
    }
}

