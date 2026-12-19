package com.cdata.testfailure.rootcauseanalysisreport;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Generates {@code root-cause-analysis-report.html} — the Phase-3 standalone report.
 * <p>
 * Features:
 * <ul>
 *   <li>Light, clean theme</li>
 *   <li>Clickable Azure DevOps PR links with detail modal (changed files summary)</li>
 *   <li>Confidence Score column (computed by {@link ConfidenceCalculator})</li>
 *   <li>URL param filtering: {@code ?provider=BigCommerce} auto-filters provider table</li>
 *   <li>"Back to Failure Report" navigation to {@code providers-report.html}</li>
 * </ul>
 * <b>NEVER modifies providers-report.html (Phase-1 output).</b>
 */
public final class ReportGeneratorPhase3 {

    private static final String AZURE_PR_URL =
            "https://dev.azure.com/cdatasoftware/drivers/_git/drivers/pullrequest/";
    private static final String JIRA_URL =
            "https://cdatajira.atlassian.net/browse/";

    private ReportGeneratorPhase3() {}

    /**
     * Writes the HTML report to {@code outputPath}, overwriting any existing file.
     */
    public static void generate(RootCauseAnalyzer.AnalysisResult result,
                                String startDate,
                                String endDate,
                                Path outputPath) throws IOException {
        generate(result, startDate, endDate, "v25", outputPath);
    }

    public static void generate(RootCauseAnalyzer.AnalysisResult result,
                                String startDate,
                                String endDate,
                                String version,
                                Path outputPath) throws IOException {

        String timestamp = LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("MM/dd/yyyy HH:mm:ss"));
        String monthYear = LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("MMMM yyyy"));

        List<PRCommit>         allCommits       = result.allCommits();
        List<ProviderAnalysis> providerAnalyses = result.providerAnalyses();
        Phase3ApiEnricher.EnrichmentData enrichment = result.enrichment();

        long matched = providerAnalyses.stream().filter(ProviderAnalysis::prFound).count();

        // ── Provider analysis table rows ──────────────────────────────────────
        StringBuilder providerRows = new StringBuilder();
        if (!providerAnalyses.isEmpty()) {
            int idx = 1;
            for (ProviderAnalysis pa : providerAnalyses) {
                ConfidenceCalculator.ConfidenceResult conf =
                        ConfidenceCalculator.calculate(pa, endDate);
                providerRows.append(buildProviderRow(idx++, pa, conf));
            }
        }

        // ── All PRs table rows ────────────────────────────────────────────────
        StringBuilder prRows = new StringBuilder();
        int idx = 1;
        for (PRCommit commit : allCommits) {
            prRows.append(buildPrRow(idx++, commit, providerAnalyses));
        }

        // ── Build PR detail JSON for modal ────────────────────────────────────
        String prDataJson = buildPrDataJson(allCommits, enrichment);

        // ── Stat values ───────────────────────────────────────────────────────
        String totalPRs       = String.valueOf(allCommits.size());
        String matchedCount   = providerAnalyses.isEmpty() ? "N/A" : String.valueOf(matched);
        String totalProviders = providerAnalyses.isEmpty() ? "N/A" : String.valueOf(providerAnalyses.size());

        // ── Provider analysis section ─────────────────────────────────────────
        String providerSection;
        if (providerAnalyses.isEmpty()) {
            providerSection = "<div class='info-banner'>"
                    + "&#x2139;&#xFE0F; No failing providers specified — "
                    + "enter provider names in the dialog to see per-provider root-cause mapping."
                    + "</div>";
        } else {
            providerSection = buildProviderSection(providerRows.toString());
        }

        String prSection = buildPrSection(prRows.toString());

        String html = HTML_TEMPLATE
                .replace("{{START_DATE}}",       startDate)
                .replace("{{END_DATE}}",         endDate)
                .replace("{{VERSION}}",          version != null ? version.toUpperCase() : "V25")
                .replace("{{TOTAL_PRS}}",        totalPRs)
                .replace("{{MATCHED_COUNT}}",    matchedCount)
                .replace("{{TOTAL_PROVIDERS}}",  totalProviders)
                .replace("{{TIMESTAMP}}",        timestamp)
                .replace("{{MONTH_YEAR}}",       monthYear)
                .replace("{{PROVIDER_SECTION}}", providerSection)
                .replace("{{PR_SECTION}}",       prSection)
                .replace("{{PR_DATA_JSON}}",     prDataJson);

        Files.writeString(outputPath, html, StandardCharsets.UTF_8);
        System.out.println("[Phase-3] Report saved → " + outputPath.toAbsolutePath());
    }

    // ── PR data JSON builder ──────────────────────────────────────────────────

    /**
     * Builds a JSON object mapping PR number → detail object for the modal.
     * Each entry: { desc, author, commitDate, mergedDate, impactArea, jiraKeys, files, azureUrl }
     */
    private static String buildPrDataJson(List<PRCommit> commits,
                                          Phase3ApiEnricher.EnrichmentData enrichment) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (PRCommit c : commits) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"").append(c.prNumber()).append("\":{");
            sb.append("\"desc\":\"").append(escapeJsonStr(c.description())).append("\",");
            // PR description: git commit body (local, always available)
            String gitBody = c.body() != null ? c.body() : "";
            sb.append("\"body\":\"").append(escapeJsonStr(gitBody)).append("\",");
            // azureDesc falls back to git body — Azure REST API calls are skipped for performance
            sb.append("\"azureDesc\":\"").append(escapeJsonStr(gitBody)).append("\",");

            sb.append("\"author\":\"").append(escapeJsonStr(c.author())).append("\",");
            sb.append("\"commitDate\":\"").append(escapeJsonStr(safe10(c.commitDate()))).append("\",");
            sb.append("\"mergedDate\":\"").append(escapeJsonStr(safe10(c.mergedDate()))).append("\",");
            sb.append("\"impact\":\"").append(escapeJsonStr(c.impactArea())).append("\",");

            // Jira keys array + enriched Jira details
            sb.append("\"jira\":[");
            for (int i = 0; i < c.jiraKeys().size(); i++) {
                if (i > 0) sb.append(",");
                sb.append("\"").append(escapeJsonStr(c.jiraKeys().get(i))).append("\"");
            }
            sb.append("],");

            // Jira details object: { "DRIVERS-NNN": { summary, description, status, assignee } }
            sb.append("\"jiraDetails\":{");
            boolean fjd = true;
            for (String key : c.jiraKeys()) {
                Phase3ApiEnricher.JiraTicketDetail detail = enrichment.jiraDetails().get(key);
                if (detail == null) continue;
                if (!fjd) sb.append(",");
                fjd = false;
                sb.append("\"").append(escapeJsonStr(key)).append("\":{");
                sb.append("\"summary\":\"").append(escapeJsonStr(detail.summary())).append("\",");
                sb.append("\"description\":\"").append(escapeJsonStr(detail.description())).append("\",");
                sb.append("\"status\":\"").append(escapeJsonStr(detail.status())).append("\",");
                sb.append("\"assignee\":\"").append(escapeJsonStr(detail.assignee())).append("\",");
                sb.append("\"majorVersion\":\"").append(escapeJsonStr(detail.majorVersionAffected())).append("\"");
                sb.append("}");
            }
            sb.append("},");

            sb.append("\"files\":[");
            for (int i = 0; i < c.changedFiles().size(); i++) {
                if (i > 0) sb.append(",");
                sb.append("\"").append(escapeJsonStr(c.changedFiles().get(i))).append("\"");
            }
            sb.append("],\"affectedProviders\":[");
            List<String> affProv = c.affectedProviderNames() != null ? c.affectedProviderNames() : List.of();
            for (int i = 0; i < affProv.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append("\"").append(escapeJsonStr(affProv.get(i))).append("\"");
            }
            sb.append("],\"url\":\"").append(AZURE_PR_URL).append(c.prNumber()).append("\"}");
        }
        sb.append("}");
        return sb.toString();
    }

    private static String safe10(String s) {
        if (s == null) return "—";
        return s.length() >= 10 ? s.substring(0, 10) : s;
    }

    private static String escapeJsonStr(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "").replace("\t", "\\t");
    }

    // ── Row builders ──────────────────────────────────────────────────────────

    private static String buildProviderRow(int idx, ProviderAnalysis pa,
                                           ConfidenceCalculator.ConfidenceResult conf) {
        String displayName = pa.providerName().startsWith("Provider")
                ? pa.providerName().substring("Provider".length())
                : pa.providerName();

        String prCell, jiraCell;

        if (pa.prFound()) {
            StringBuilder prLinks = new StringBuilder("<div class='cell-v'>");
            Set<String> seenJira = new LinkedHashSet<>();
            for (PRCommit c : pa.matchedPRs()) {
                prLinks.append("<a class='pr-link' href='javascript:void(0)' onclick='showPrDetail(")
                       .append(c.prNumber()).append(")'>&#x1F517; PR #").append(c.prNumber()).append("</a>");
                seenJira.addAll(c.jiraKeys());
            }
            prLinks.append("</div>");
            prCell = "<td>" + prLinks + "</td>";

            StringBuilder jiraLinks = new StringBuilder("<div class='cell-v'>");
            for (String key : seenJira) {
                jiraLinks.append("<a class='item-link' href='")
                         .append(JIRA_URL).append(key)
                         .append("' target='_blank'>").append(key).append("</a>");
            }
            if (seenJira.isEmpty()) jiraLinks.append("<span class='muted'>—</span>");
            jiraLinks.append("</div>");
            jiraCell = "<td>" + jiraLinks + "</td>";
        } else {
            prCell   = "<td><span class='badge-no'>No PR</span></td>";
            jiraCell = "<td><span class='muted'>—</span></td>";
        }

        String prFoundBadge = pa.prFound()
                ? "<span class='badge-yes'>Yes</span>"
                : "<span class='badge-no'>No</span>";

        // Merged date
        String mergedDateCell;
        if (pa.prFound() && !pa.matchedPRs().isEmpty()) {
            String latest = pa.matchedPRs().stream()
                    .map(PRCommit::commitDate)
                    .filter(d -> d != null && d.length() >= 10)
                    .map(d -> d.substring(0, 10))
                    .max(String::compareTo)
                    .orElse("—");
            mergedDateCell = "<td><span class='date-badge'>" + latest + "</span></td>";
        } else {
            mergedDateCell = "<td><span class='muted'>—</span></td>";
        }

        // Impact area badges — show actual provider names when available
        String impactAreaCell;
        if (pa.prFound()) {
            Set<String> areas = new LinkedHashSet<>();
            Set<String> specificProviders = new LinkedHashSet<>();
            for (PRCommit c : pa.matchedPRs()) {
                if (c.impactArea() != null && !"Unknown".equals(c.impactArea()) && !"Other".equals(c.impactArea())) {
                    areas.add(c.impactArea());
                }
                if (c.affectedProviderNames() != null) {
                    specificProviders.addAll(c.affectedProviderNames());
                }
            }
            if (areas.isEmpty() && specificProviders.isEmpty()) {
                impactAreaCell = "<td><span class='impact-other'>Other</span></td>";
            } else {
                StringBuilder sb = new StringBuilder("<td><div class='cell-v'>");
                for (String area : areas) {
                    if ("Provider".equals(area) && !specificProviders.isEmpty()) {
                        // Show specific provider names instead of generic "Provider"
                        for (String pName : specificProviders) {
                            sb.append("<span class='impact-provider-specific' title='Provider-specific change'>")
                              .append(escapeHtml(pName)).append("</span>");
                        }
                    } else {
                        sb.append("<span class='impact-").append(area.toLowerCase()).append("'>")
                          .append(escapeHtml(area)).append("</span>");
                    }
                }
                // If only specific providers (no broad area), show them directly
                if (areas.isEmpty()) {
                    for (String pName : specificProviders) {
                        sb.append("<span class='impact-provider-specific' title='Provider-specific change'>")
                          .append(escapeHtml(pName)).append("</span>");
                    }
                }
                sb.append("</div></td>");
                impactAreaCell = sb.toString();
            }
        } else {
            impactAreaCell = "<td><span class='muted'>—</span></td>";
        }

        String analysisClass = pa.prFound() ? "analysis-found" : "analysis-none";
        String rowClass = pa.prFound() ? "row-match" : "";

        return "<tr class='" + rowClass + "' data-product='" + displayName.toLowerCase() + "'>"
                + "<td class='row-num'>" + idx + "</td>"
                + "<td class='provider-name'><strong>" + escapeHtml(displayName) + "</strong></td>"
                + "<td><span class='badge-fail'>Failed</span></td>"
                + "<td>" + prFoundBadge + "</td>"
                + prCell
                + jiraCell
                + mergedDateCell
                + impactAreaCell
                + "<td><span class='" + conf.cssClass() + "'>" + escapeHtml(conf.label()) + "</span></td>"
                + "<td><span class='" + analysisClass + "'>" + escapeHtml(pa.analysis()) + "</span></td>"
                + "</tr>\n";
    }

    private static String buildPrRow(int idx, PRCommit commit, List<ProviderAnalysis> analyses) {
        StringBuilder relatedProviders = new StringBuilder();
        for (ProviderAnalysis pa : analyses) {
            for (PRCommit matched : pa.matchedPRs()) {
                if (matched.prNumber() == commit.prNumber()) {
                    String dn = pa.providerName().startsWith("Provider")
                            ? pa.providerName().substring("Provider".length())
                            : pa.providerName();
                    if (!relatedProviders.isEmpty()) relatedProviders.append(", ");
                    relatedProviders.append(dn);
                }
            }
        }

        StringBuilder jiraCell = new StringBuilder();
        if (commit.jiraKeys().isEmpty()) {
            jiraCell.append("<span class='muted'>—</span>");
        } else {
            for (String key : commit.jiraKeys()) {
                jiraCell.append("<a class='item-link' href='")
                        .append(JIRA_URL).append(key)
                        .append("' target='_blank'>").append(key).append("</a> ");
            }
        }

        String dateDisplay = commit.commitDate() != null && commit.commitDate().length() >= 10
                ? commit.commitDate().substring(0, 10) : commit.commitDate();

        String mergedDisplay = commit.mergedDate() != null && commit.mergedDate().length() >= 10
                ? commit.mergedDate().substring(0, 10) : "—";

        String authorHtml = commit.author() != null && !commit.author().isBlank()
                ? "<span class='author-tag'>" + escapeHtml(commit.author()) + "</span>"
                : "<span class='muted'>—</span>";

        String relatedHtml = relatedProviders.isEmpty()
                ? "<span class='muted'>—</span>"
                : "<span class='related-badge'>" + escapeHtml(relatedProviders.toString()) + "</span>";

        // Impact area badge — show specific provider names when available
        String area = commit.impactArea() != null ? commit.impactArea() : "Other";
        String impactHtml;
        List<String> affProv = commit.affectedProviderNames();
        if ("Provider".equals(area) && affProv != null && !affProv.isEmpty()) {
            StringBuilder ib = new StringBuilder("<div class='cell-v'>");
            for (String pName : affProv) {
                ib.append("<span class='impact-provider-specific' title='Provider-specific change'>")
                  .append(escapeHtml(pName)).append("</span>");
            }
            ib.append("</div>");
            impactHtml = ib.toString();
        } else {
            impactHtml = "<span class='impact-" + area.toLowerCase() + "'>"
                    + escapeHtml(area) + "</span>";
        }

        String rowClass = !relatedProviders.isEmpty() ? "row-match" : "";

        return "<tr class='" + rowClass + "'>"
                + "<td class='row-num'>" + idx + "</td>"
                + "<td><span class='date-badge'>" + dateDisplay + "</span></td>"
                + "<td><span class='merged-badge'>" + mergedDisplay + "</span></td>"
                + "<td><a class='pr-link' href='javascript:void(0)' onclick='showPrDetail("
                + commit.prNumber() + ")'>&#x1F517; PR #" + commit.prNumber() + "</a></td>"
                + "<td>" + jiraCell + "</td>"
                + "<td class='desc-cell'>" + escapeHtml(commit.description()) + "</td>"
                + "<td>" + impactHtml + "</td>"
                + "<td>" + authorHtml + "</td>"
                + "<td>" + relatedHtml + "</td>"
                + "</tr>\n";
    }

    // ── Section builders ──────────────────────────────────────────────────────

    private static String buildProviderSection(String rows) {
        return "<section class='section'>"
                + "<h2 class='section-title'>&#x1F50D; Provider Root Cause Analysis</h2>"
                + "<div class='controls'>"
                + "<input class='search' id='providerFilter' type='text' "
                + "placeholder='&#x1F50D; Filter by provider name...' oninput='filterProviderTable()'>"
                + "</div>"
                + "<div class='table-wrap'>"
                + "<table id='providerTable'>"
                + "<thead><tr>"
                + "<th style='width:36px'>#</th>"
                + "<th onclick='sortTbl(\"providerTable\",1)'>Provider <span class='sort-icon'>&#x21C5;</span></th>"
                + "<th>Status</th>"
                + "<th onclick='sortTbl(\"providerTable\",3)'>PR Found <span class='sort-icon'>&#x21C5;</span></th>"
                + "<th>PR Number(s)</th>"
                + "<th>Jira Ticket(s)</th>"
                + "<th onclick='sortTbl(\"providerTable\",6)'>Merged Date <span class='sort-icon'>&#x21C5;</span></th>"
                + "<th onclick='sortTbl(\"providerTable\",7)'>Impact Area <span class='sort-icon'>&#x21C5;</span></th>"
                + "<th onclick='sortTbl(\"providerTable\",8)'>Confidence <span class='sort-icon'>&#x21C5;</span></th>"
                + "<th>Root Cause Analysis</th>"
                + "</tr></thead>"
                + "<tbody>" + rows + "</tbody>"
                + "</table></div></section>";
    }

    private static String buildPrSection(String rows) {
        return "<section class='section'>"
                + "<h2 class='section-title'>&#x1F4CB; All Merged PRs in Date Range</h2>"
                + "<div class='controls'>"
                + "<input class='search' id='prFilter' type='text' "
                + "placeholder='&#x1F50D; Filter by description or PR...' oninput='filterPrTable()'>"
                + "</div>"
                + "<div class='table-wrap'>"
                + "<table id='prTable'>"
                + "<thead><tr>"
                + "<th style='width:36px'>#</th>"
                + "<th onclick='sortTbl(\"prTable\",1)'>Commit Date <span class='sort-icon'>&#x21C5;</span></th>"
                + "<th onclick='sortTbl(\"prTable\",2)'>Merged Date <span class='sort-icon'>&#x21C5;</span></th>"
                + "<th>PR Number</th>"
                + "<th>Jira Ticket(s)</th>"
                + "<th>Description</th>"
                + "<th onclick='sortTbl(\"prTable\",6)'>Impact Area <span class='sort-icon'>&#x21C5;</span></th>"
                + "<th>Author</th>"
                + "<th>Matched Providers</th>"
                + "</tr></thead>"
                + "<tbody>" + rows + "</tbody>"
                + "</table></div></section>";
    }

    // ── HTML escaping ─────────────────────────────────────────────────────────

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    // ── HTML template (light theme) ───────────────────────────────────────────

    private static final String HTML_TEMPLATE = loadTemplate("root-cause-analysis-template.html");

    private static String loadTemplate(String name) {
        try (java.io.InputStream in = ReportGeneratorPhase3.class.getResourceAsStream("/" + name)) {
            if (in == null) throw new IllegalStateException("Missing classpath resource: " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load template: " + name, e);
        }
    }
}
