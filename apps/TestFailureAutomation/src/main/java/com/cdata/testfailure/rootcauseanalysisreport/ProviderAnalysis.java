package com.cdata.testfailure.rootcauseanalysisreport;

import java.util.List;

/**
 * Root-cause analysis result for a single failing provider.
 *
 * @param providerName  normalized provider name (without "Provider" prefix in display,
 *                      but stored with prefix internally)
 * @param prFound       {@code true} when at least one matching merged PR was found in the date range
 * @param matchedPRs    list of {@link PRCommit} records matched to this provider
 * @param analysis      short human-readable conclusion string
 */
public record ProviderAnalysis(
        String providerName,
        boolean prFound,
        List<PRCommit> matchedPRs,
        String analysis
) {}

