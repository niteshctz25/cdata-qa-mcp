package com.cdata.testfailure.rootcauseanalysisreport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Orchestrates the Phase-3 root-cause analysis pipeline:
 * <ol>
 *   <li>Run {@link GitLogService} to fetch merged-PR commits from the drivers repo.</li>
 *   <li>Parse raw lines into {@link PRCommit} records via {@link PRExtractor}.</li>
 *   <li>Map commits to failing providers via {@link FailureMapper}.</li>
 * </ol>
 *
 * <b>Phase-3 only — completely independent of Phase-1 and Phase-2.</b>
 */
public final class RootCauseAnalyzer {

    private RootCauseAnalyzer() {}

    // ── public API ─────────────────────────────────────────────────────────────

    /**
     * Runs the complete analysis and returns a result bundle.
     *
     * @param failingProviders optional list of provider names to correlate;
     *                         if empty, provider analysis section is skipped
     * @param driversPath      absolute path to the drivers git repository
     * @param since            start date, inclusive, {@code yyyy-MM-dd}
     * @param until            end date, inclusive, {@code yyyy-MM-dd}
     * @return {@link AnalysisResult} containing all PRs and per-provider analyses
     */
    public static AnalysisResult analyze(List<String> failingProviders,
                                         String driversPath,
                                         String since,
                                         String until) {

        System.out.println("[Phase-3] Fetching git log from: " + driversPath);
        System.out.println("[Phase-3] Date range: " + since + " → " + until);

        // Fetch with --name-only to get changed files per commit
        List<GitLogService.RawCommitBlock> blocks =
                GitLogService.fetchMergedPRCommitBlocks(driversPath, since, until);
        System.out.println("[Phase-3] Raw git log blocks : " + blocks.size());

        List<PRCommit> allCommits = PRExtractor.extractFromBlocks(blocks);
        System.out.println("[Phase-3] Merged PR commits : " + allCommits.size());

        // Fallback: for commits where git log returned no files, use git diff-tree
        long noFiles = allCommits.stream().filter(c -> c.changedFiles().isEmpty()).count();
        if (noFiles > 0) {
            System.out.println("[Phase-3] " + noFiles + " commit(s) have no files — fetching via diff-tree fallback");
            List<String> missingHashes = allCommits.stream()
                    .filter(c -> c.changedFiles().isEmpty())
                    .map(PRCommit::commitHash)
                    .toList();
            Map<String, List<String>> diffTreeFiles =
                    GitLogService.fetchFilesForCommits(driversPath, missingHashes);

            List<PRCommit> withFiles = new ArrayList<>(allCommits.size());
            for (PRCommit c : allCommits) {
                if (c.changedFiles().isEmpty() && diffTreeFiles.containsKey(c.commitHash())) {
                    List<String> files = diffTreeFiles.get(c.commitHash());
                    String impactArea = PRExtractor.classifyImpactArea(files);
                    List<String> affectedProviders = PRExtractor.extractAffectedProviders(files);
                    withFiles.add(new PRCommit(
                            c.prNumber(), c.jiraKeys(), c.description(),
                            c.commitHash(), c.commitDate(), c.mergedDate(), c.author(),
                            files, impactArea, c.body(), affectedProviders
                    ));
                } else {
                    withFiles.add(c);
                }
            }
            allCommits = withFiles;
            long resolved = allCommits.stream().filter(c -> !c.changedFiles().isEmpty()).count();
            System.out.println("[Phase-3] After fallback: " + resolved + "/" + allCommits.size() + " commits have file data");
        }

        // Fetch full commit bodies (PR descriptions) in one batch call
        if (!allCommits.isEmpty()) {
            List<String> hashes = allCommits.stream().map(PRCommit::commitHash).toList();
            Map<String, String> bodies = GitLogService.fetchCommitBodies(driversPath, hashes);
            if (!bodies.isEmpty()) {
                List<PRCommit> enriched = new ArrayList<>(allCommits.size());
                for (PRCommit c : allCommits) {
                    String body = bodies.getOrDefault(c.commitHash(), "");
                    enriched.add(new PRCommit(
                            c.prNumber(), c.jiraKeys(), c.description(),
                            c.commitHash(), c.commitDate(), c.mergedDate(), c.author(),
                            c.changedFiles(), c.impactArea(), body,
                            c.affectedProviderNames()   // preserve provider names extracted from file paths
                    ));
                }
                allCommits = enriched;
                System.out.println("[Phase-3] Enriched " + bodies.size() + " commits with PR descriptions");
            }
        }

        List<ProviderAnalysis> providerAnalyses = List.of();
        if (!failingProviders.isEmpty()) {
            providerAnalyses = FailureMapper.map(failingProviders, allCommits);
            long matched = providerAnalyses.stream().filter(ProviderAnalysis::prFound).count();
            System.out.println("[Phase-3] Providers matched to PRs: " + matched
                    + " / " + providerAnalyses.size());
        } else {
            System.out.println("[Phase-3] No failing providers specified — showing all PRs only.");
        }

        // Enrich with Jira ticket details + Azure DevOps PR descriptions
        System.out.println("[Phase-3] Fetching Jira & Azure enrichment data...");
        Phase3ApiEnricher enricher = new Phase3ApiEnricher();
        Phase3ApiEnricher.EnrichmentData enrichment = enricher.enrich(allCommits);

        return new AnalysisResult(allCommits, providerAnalyses, enrichment);
    }

    // ── result bundle ──────────────────────────────────────────────────────────

    /**
     * Immutable bundle returned by {@link #analyze}.
     *
     * @param allCommits       every merged-PR commit found in the date range
     * @param providerAnalyses per-provider analysis (empty list when no providers were provided)
     * @param enrichment       Jira ticket details + Azure DevOps PR descriptions
     */
    public record AnalysisResult(List<PRCommit> allCommits,
                                 List<ProviderAnalysis> providerAnalyses,
                                 Phase3ApiEnricher.EnrichmentData enrichment) {
        /** Backward-compat constructor without enrichment. */
        public AnalysisResult(List<PRCommit> allCommits, List<ProviderAnalysis> providerAnalyses) {
            this(allCommits, providerAnalyses, Phase3ApiEnricher.EnrichmentData.empty());
        }
    }
}
