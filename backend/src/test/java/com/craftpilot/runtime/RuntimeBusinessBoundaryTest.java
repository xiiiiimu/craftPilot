package com.craftpilot.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * U3-2 (agent-platform contract 1 and 9): code under {@code runtime/} reaches business data only through
 * {@link com.craftpilot.runtime.business.BusinessPort}. A source scan, so it needs no extra dependency.
 *
 * <p>Whitelist: {@code runtime/business/**} may contain only the port types and {@code InProcessBusinessPort}.
 * Outside that package, runtime may import {@code BusinessPort} / {@code BusinessScope} (and nested types of the
 * port) and nothing else from {@code runtime.business}, and must not import the business service packages
 * {@code com.craftpilot.decision} / {@code com.craftpilot.memory}.
 *
 * <p>Table list matches contract §7.1. Narrow exceptions for the business→Agent research-request path are listed
 * below with reasons; do not widen the whitelist to absorb new Agent→business reads.
 */
class RuntimeBusinessBoundaryTest {
    private static final Path RUNTIME = Path.of("src/main/java/com/craftpilot/runtime");
    private static final Path WHITELIST = RUNTIME.resolve("business");

    /** Business domain packages Agent code must not import (tools/evidence go through the port). */
    private static final Pattern BUSINESS_PACKAGE = Pattern.compile(
            "\\bcom\\.craftpilot\\.(evidence|feedback|retrieval|groupchat|survey|decision|memory|catalog|vision)\\.");

    /**
     * Outside the whitelist, the only allowed {@code runtime.business} imports are {@code BusinessPort},
     * {@code BusinessScope}, and nested types of {@code BusinessPort}.
     */
    private static final Pattern RUNTIME_BUSINESS_IMPORT = Pattern.compile(
            "import\\s+com\\.craftpilot\\.runtime\\.business\\.([\\w.]+)\\s*;");

    private static final Set<String> ALLOWED_RUNTIME_BUSINESS_TYPES = Set.of(
            "BusinessPort",
            "BusinessScope");

    /**
     * Contract §7.1 business tables (identifiers). Tenant tables ({@code principal}, {@code merchant},
     * {@code merchant_member}, {@code dev_credential}) are omitted: runtime never owns them and membership checks
     * go through {@code TenantAccess}, not raw SQL in Agent loops.
     */
    private static final Pattern BUSINESS_TABLE = Pattern.compile("\\b("
            + "craft_group|group_member|group_message|message_survey_link|message_asset|"
            + "launch_campaign|candidate_style|sample_revision|bom_item|asset|revision_asset|"
            + "survey_session|survey_revision|survey_poll|survey_poll_option|survey_vote|"
            + "message_attribution|feedback_opinion|feedback_issue|issue_opinion|feedback_attribution_event|"
            + "evidence_ref|evidence_chunk|retrieval_execution|vision_comparison|"
            + "subscription|source_event|trigger_evaluation|"
            + "research_report|merchant_decision|"
            + "memory_proposal|memory_entry|"
            + "api_command|consumer_receipt"
            + ")\\b");

    /**
     * Survey window / revision tables stay readable where research requests are accepted (ticket creation and
     * survey-close triggers — contract 2.1 business→Agent) and where the merchant API authorizes a run read by
     * group membership ({@code RuntimeQueryService}). Agent loops and follow-ups use {@code BusinessPort}.
     */
    private static final Set<Path> SURVEY_TABLE_ALLOWED = Set.of(
            RUNTIME.resolve("ticket"),
            RUNTIME.resolve("trigger"),
            RUNTIME.resolve("api/RuntimeQueryService.java"));

    /**
     * Trigger evaluation tables are the business authority for "should we open a research ticket?" (contract 7.1
     * subscription / source_event / trigger_evaluation). They are written and read only on the research-request
     * acceptance path in {@code runtime/trigger}, not by Agent tool or write-back code.
     */
    private static final Pattern TRIGGER_TABLE = Pattern.compile(
            "\\b(subscription|source_event|trigger_evaluation)\\b");

    private static final Set<Path> TRIGGER_TABLE_ALLOWED = Set.of(RUNTIME.resolve("trigger"));

    /**
     * {@code api_command} stores Idempotency-Key receipts for merchant ticket create/cancel (business API surface
     * of research requests). Kept on {@code TicketService} until create/cancel move behind an Agent-platform HTTP
     * API in U4; not an Agent→business tool path.
     */
    private static final Pattern API_COMMAND_TABLE = Pattern.compile("\\bapi_command\\b");

    private static final Set<Path> API_COMMAND_ALLOWED = Set.of(RUNTIME.resolve("ticket"));

    @Test
    void runtimeDoesNotImportBusinessPackagesOutsideThePort() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path file : runtimeSources()) {
            scan(file, BUSINESS_PACKAGE, violations);
        }
        assertThat(violations).as("business packages referenced outside runtime/business").isEmpty();
    }

    @Test
    void runtimeOutsideWhitelistOnlyImportsBusinessPortAndScope() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path file : runtimeSources()) {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                Matcher matcher = RUNTIME_BUSINESS_IMPORT.matcher(lines.get(i));
                while (matcher.find()) {
                    String imported = matcher.group(1);
                    String top = imported.contains(".") ? imported.substring(0, imported.indexOf('.')) : imported;
                    if (!ALLOWED_RUNTIME_BUSINESS_TYPES.contains(top)) {
                        violations.add(RUNTIME.relativize(file) + ":" + (i + 1) + " " + imported);
                    }
                }
            }
        }
        assertThat(violations)
                .as("only BusinessPort/BusinessScope may be imported from runtime.business outside the whitelist")
                .isEmpty();
    }

    @Test
    void runtimeDoesNotQueryBusinessTablesOutsideThePort() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path file : runtimeSources()) {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                Matcher matcher = BUSINESS_TABLE.matcher(lines.get(i));
                while (matcher.find()) {
                    String table = matcher.group(1);
                    if (allowedException(file, table)) {
                        continue;
                    }
                    violations.add(RUNTIME.relativize(file) + ":" + (i + 1) + " " + table);
                }
            }
        }
        assertThat(violations).as("business tables referenced outside runtime/business (and listed exceptions)")
                .isEmpty();
    }

    @Test
    void theScanSeesTheRuntimeSources() throws IOException {
        List<Path> sources = runtimeSources();
        assertThat(sources).contains(RUNTIME.resolve("tool/ToolBroker.java"),
                RUNTIME.resolve("followup/FollowupService.java"));
        assertThat(sources).noneMatch(file -> file.startsWith(WHITELIST));
        assertThat(Files.list(WHITELIST).filter(p -> p.toString().endsWith(".java")).map(Path::getFileName)
                .map(Path::toString).toList())
                .containsExactlyInAnyOrder("BusinessPort.java", "BusinessScope.java", "InProcessBusinessPort.java");
    }

    private static boolean allowedException(Path file, String table) {
        if (("survey_session".equals(table) || "survey_revision".equals(table))
                && SURVEY_TABLE_ALLOWED.stream().anyMatch(file::startsWith)) {
            return true;
        }
        if (TRIGGER_TABLE.matcher(table).matches()
                && TRIGGER_TABLE_ALLOWED.stream().anyMatch(file::startsWith)) {
            return true;
        }
        if (API_COMMAND_TABLE.matcher(table).matches()
                && API_COMMAND_ALLOWED.stream().anyMatch(file::startsWith)) {
            return true;
        }
        return false;
    }

    private static List<Path> runtimeSources() throws IOException {
        try (Stream<Path> files = Files.walk(RUNTIME)) {
            return files.filter(file -> file.toString().endsWith(".java"))
                    .filter(file -> !file.startsWith(WHITELIST))
                    .sorted()
                    .toList();
        }
    }

    private static void scan(Path file, Pattern pattern, List<String> violations) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            Matcher matcher = pattern.matcher(lines.get(i));
            while (matcher.find()) {
                violations.add(RUNTIME.relativize(file) + ":" + (i + 1) + " " + matcher.group());
            }
        }
    }
}
