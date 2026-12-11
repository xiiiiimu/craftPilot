package com.craftpilot.runtime.decision;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.runtime.memory.MemoryService;
import com.craftpilot.tenant.TenantAccess;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class MerchantDecisionService {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final TenantAccess tenant;
    private final MemoryService memory;

    public MerchantDecisionService(JdbcClient jdbc, ObjectMapper mapper, TenantAccess tenant, MemoryService memory) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tenant = tenant;
        this.memory = memory;
    }

    public record DecisionView(UUID id, String status, String recommendation, String reportHash, long version) {}

    @Transactional
    public UUID publishReport(UUID merchant, UUID surveyId, UUID runId, Map<String, Object> content,
                              List<UUID> evidenceIds) {
        var existing = jdbc.sql("""
                SELECT id FROM research_report WHERE merchant_id = :m AND run_id = :run
                """).param("m", merchant).param("run", runId).query(UUID.class).optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        String body = write(content);
        String hash = sha(body);
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO research_report
                (merchant_id, id, survey_id, run_id, content_hash, content_json, evidence_ids)
                VALUES (:m, :id, :survey, :run, :hash, CAST(:body AS jsonb), CAST(:ev AS jsonb))
                """).param("m", merchant).param("id", id).param("survey", surveyId).param("run", runId)
                .param("hash", hash).param("body", body).param("ev", write(evidenceIds)).update();
        return id;
    }

    @Transactional
    public DecisionView requestDecision(UUID actor, UUID merchant, UUID surveyId, UUID runId, UUID reportId,
                                        UUID revisionId, String recommendation) {
        tenant.requireOwner(actor, merchant);
        String reportHash = jdbc.sql("""
                SELECT content_hash FROM research_report WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", reportId).query(String.class)
                .optional().orElseThrow(ApiFailure::notFound);
        var existing = jdbc.sql("""
                SELECT id, status, recommendation, report_hash, version FROM merchant_decision
                WHERE merchant_id = :m AND report_id = :report AND revision_id = :rev
                """).param("m", merchant).param("report", reportId).param("rev", revisionId)
                .query((rs, i) -> new DecisionView(
                        rs.getObject("id", UUID.class), rs.getString("status"), rs.getString("recommendation"),
                        rs.getString("report_hash"), rs.getLong("version")))
                .optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO merchant_decision
                (merchant_id, id, survey_id, run_id, report_id, revision_id, recommendation, status, report_hash)
                VALUES (:m, :id, :survey, :run, :report, :rev, :rec, 'PENDING', :hash)
                """).param("m", merchant).param("id", id).param("survey", surveyId).param("run", runId)
                .param("report", reportId).param("rev", revisionId).param("rec", recommendation)
                .param("hash", reportHash).update();
        return new DecisionView(id, "PENDING", recommendation, reportHash, 0);
    }

    @Transactional
    public DecisionView decide(UUID actor, UUID merchant, UUID decisionId, String choice, String note,
                               long expectedVersion) {
        tenant.requireOwner(actor, merchant);
        if (!List.of("CONFIRMED", "REJECTED", "REVISION_REQUESTED").contains(choice)) {
            throw ApiFailure.invalid("Invalid decision choice");
        }
        int updated = jdbc.sql("""
                UPDATE merchant_decision
                SET status = :choice, decided_by = :actor, decision_choice = :choice, decision_note = :note,
                    decided_at = clock_timestamp(), version = version + 1
                WHERE merchant_id = :m AND id = :id AND status = 'PENDING' AND version = :v
                """).param("m", merchant).param("id", decisionId).param("choice", choice)
                .param("actor", actor).param("note", note == null ? "" : note)
                .param("v", expectedVersion).update();
        if (updated == 0) {
            throw ApiFailure.conflict("VERSION_CONFLICT", "Decision version mismatch");
        }
        if ("CONFIRMED".equals(choice)) {
            proposeMemoryFromReport(actor, merchant, decisionId);
        }
        return jdbc.sql("""
                SELECT id, status, recommendation, report_hash, version FROM merchant_decision
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", decisionId)
                .query((rs, i) -> new DecisionView(
                        rs.getObject("id", UUID.class), rs.getString("status"), rs.getString("recommendation"),
                        rs.getString("report_hash"), rs.getLong("version")))
                .single();
    }

    private void proposeMemoryFromReport(UUID actor, UUID merchant, UUID decisionId) {
        var decision = jdbc.sql("""
                SELECT survey_id, run_id, report_id, status FROM merchant_decision
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", decisionId)
                .query((rs, i) -> Map.of(
                        "surveyId", rs.getObject("survey_id", UUID.class),
                        "runId", rs.getObject("run_id", UUID.class),
                        "reportId", rs.getObject("report_id", UUID.class),
                        "status", rs.getString("status")))
                .single();
        if (!"CONFIRMED".equals(decision.get("status"))) {
            return;
        }
        var report = jdbc.sql("""
                SELECT content_json::text AS body, evidence_ids::text AS ev
                FROM research_report WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", decision.get("reportId"))
                .query((rs, i) -> Map.of("body", rs.getString("body"), "ev", rs.getString("ev")))
                .optional().orElse(null);
        if (report == null) {
            return;
        }
        String recommendation = "";
        String summary = "";
        try {
            var node = mapper.readTree(String.valueOf(report.get("body")));
            recommendation = node.path("recommendation").asText("");
            summary = node.path("summary").asText("");
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        memory.proposeFromPublishedReport(actor, merchant, (UUID) decision.get("surveyId"),
                (UUID) decision.get("runId"), decisionId, recommendation, summary,
                readUuidList(String.valueOf(report.get("ev"))));
    }

    private List<UUID> readUuidList(String json) {
        try {
            @SuppressWarnings("unchecked")
            List<String> raw = mapper.readValue(json == null ? "[]" : json, List.class);
            return raw.stream().map(UUID::fromString).toList();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String write(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String sha(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
