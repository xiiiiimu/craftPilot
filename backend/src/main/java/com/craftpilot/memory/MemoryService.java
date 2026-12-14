package com.craftpilot.memory;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.evidence.EvidenceDtos.EvidenceVerifyRequest;
import com.craftpilot.evidence.EvidenceService;
import com.craftpilot.tenant.TenantAccess;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class MemoryService {
    private final JdbcClient jdbc;
    private final ObjectMapper mapper;
    private final TenantAccess tenant;
    private final EvidenceService evidence;

    public MemoryService(JdbcClient jdbc, ObjectMapper mapper, TenantAccess tenant, EvidenceService evidence) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tenant = tenant;
        this.evidence = evidence;
    }

    public record ProposalView(UUID id, String status, String scopeType, String scopeKey, String summary) {}
    public record EntryView(
            UUID id,
            String status,
            long version,
            String summary,
            String scopeType,
            String scopeKey,
            OffsetDateTime publishedAt
    ) {
        public EntryView(UUID id, String status, long version, String summary) {
            this(id, status, version, summary, null, null, null);
        }
    }
    /** {@code created} is false when an idempotency key returned an existing proposal. */
    public record ProposeResult(ProposalView proposal, boolean created) {}

    @Transactional
    public ProposalView propose(UUID actor, UUID merchant, UUID surveyId, UUID runId, String scopeType,
                                String scopeKey, String summary, List<UUID> evidenceIds) {
        return propose(actor, merchant, surveyId, runId, scopeType, scopeKey, summary, evidenceIds, null).proposal();
    }

    /**
     * Without {@code idempotencyKey} every call creates a proposal. With one, the proposal id is derived from the
     * merchant and the key: a retry with the same content returns it, different content is IDEMPOTENCY_CONFLICT.
     */
    @Transactional
    public ProposeResult propose(UUID actor, UUID merchant, UUID surveyId, UUID runId, String scopeType,
                                 String scopeKey, String summary, List<UUID> evidenceIds, String idempotencyKey) {
        tenant.requireOwner(actor, merchant);
        if (evidenceIds == null || evidenceIds.isEmpty()) {
            throw ApiFailure.invalid("Memory requires evidence");
        }
        String hash = sha(scopeType + "|" + scopeKey + "|" + summary + "|" + evidenceIds);
        UUID id = idempotencyKey == null ? UUID.randomUUID() : UUID.nameUUIDFromBytes(
                ("memory-proposal:" + merchant + ":" + idempotencyKey).getBytes(StandardCharsets.UTF_8));
        if (idempotencyKey != null) {
            var existing = jdbc.sql("""
                    SELECT id, status, scope_type, scope_key, summary, content_hash FROM memory_proposal
                    WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", id)
                    .query((rs, i) -> Map.entry(rs.getString("content_hash"), new ProposalView(
                            rs.getObject("id", UUID.class), rs.getString("status"), rs.getString("scope_type"),
                            rs.getString("scope_key"), rs.getString("summary"))))
                    .optional().orElse(null);
            if (existing != null) {
                if (!hash.equals(existing.getKey())) {
                    throw ApiFailure.idempotencyConflict();
                }
                return new ProposeResult(existing.getValue(), false);
            }
        }
        if (surveyId != null) {
            var verified = evidence.verify(actor, merchant, surveyId, new EvidenceVerifyRequest(evidenceIds));
            if (!verified.invalidIds().isEmpty() || verified.validIds().isEmpty()) {
                throw ApiFailure.conflict("EVIDENCE_INVALID", "Memory evidence failed verification");
            }
        }
        jdbc.sql("""
                INSERT INTO memory_proposal
                (merchant_id, id, survey_id, run_id, scope_type, scope_key, summary, content_hash,
                 evidence_ids, status, created_by)
                VALUES (:m, :id, :survey, :run, :stype, :skey, :summary, :hash, CAST(:ev AS jsonb),
                        'PROPOSED', :actor)
                """).param("m", merchant).param("id", id).param("survey", surveyId).param("run", runId)
                .param("stype", scopeType).param("skey", scopeKey).param("summary", summary)
                .param("hash", hash).param("ev", write(evidenceIds)).param("actor", actor).update();
        return new ProposeResult(new ProposalView(id, "PROPOSED", scopeType, scopeKey, summary), true);
    }

    @Transactional
    public EntryView publish(UUID actor, UUID merchant, UUID proposalId, UUID approvalId) {
        tenant.requireOwner(actor, merchant);
        var proposal = jdbc.sql("""
                SELECT id, survey_id, scope_type, scope_key, summary, content_hash, evidence_ids::text AS ev,
                       status
                FROM memory_proposal WHERE merchant_id = :m AND id = :id FOR UPDATE
                """).param("m", merchant).param("id", proposalId)
                .query((rs, i) -> Map.of(
                        "id", rs.getObject("id", UUID.class),
                        "surveyId", rs.getObject("survey_id", UUID.class),
                        "scopeType", rs.getString("scope_type"),
                        "scopeKey", rs.getString("scope_key"),
                        "summary", rs.getString("summary"),
                        "hash", rs.getString("content_hash"),
                        "ev", rs.getString("ev"),
                        "status", rs.getString("status")))
                .optional().orElseThrow(ApiFailure::notFound);
        if (!List.of("PROPOSED", "APPROVED").contains(String.valueOf(proposal.get("status")))) {
            throw ApiFailure.conflict("PROPOSAL_NOT_PUBLISHABLE", "Proposal cannot be published");
        }
        if (approvalId != null) {
            String approvalStatus = jdbc.sql("""
                    SELECT status FROM approval WHERE merchant_id = :m AND id = :id
                    """).param("m", merchant).param("id", approvalId).query(String.class)
                    .optional().orElseThrow(ApiFailure::notFound);
            if (!List.of("APPROVED", "CONSUMED").contains(approvalStatus)) {
                throw ApiFailure.conflict("APPROVAL_REQUIRED", "Memory publish requires approval");
            }
        }
        UUID surveyId = (UUID) proposal.get("surveyId");
        List<UUID> evidenceIds = readUuidList(String.valueOf(proposal.get("ev")));
        if (surveyId != null) {
            var verified = evidence.verify(actor, merchant, surveyId, new EvidenceVerifyRequest(evidenceIds));
            if (!verified.invalidIds().isEmpty()) {
                throw ApiFailure.conflict("EVIDENCE_INVALID", "Evidence no longer valid for memory");
            }
        }
        UUID entryId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO memory_entry
                (merchant_id, id, proposal_id, scope_type, scope_key, summary, content_hash, evidence_ids,
                 version, status, published_by)
                VALUES (:m, :id, :proposal, :stype, :skey, :summary, :hash, CAST(:ev AS jsonb),
                        1, 'ACTIVE', :actor)
                """).param("m", merchant).param("id", entryId).param("proposal", proposalId)
                .param("stype", proposal.get("scopeType")).param("skey", proposal.get("scopeKey"))
                .param("summary", proposal.get("summary")).param("hash", proposal.get("hash"))
                .param("ev", write(evidenceIds)).param("actor", actor).update();
        jdbc.sql("""
                UPDATE memory_proposal SET status = 'PUBLISHED', approval_id = :approval
                WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", proposalId).param("approval", approvalId).update();
        return new EntryView(entryId, "ACTIVE", 1, String.valueOf(proposal.get("summary")));
    }

    @Transactional
    public EntryView revoke(UUID actor, UUID merchant, UUID entryId, long expectedVersion) {
        tenant.requireOwner(actor, merchant);
        int updated = jdbc.sql("""
                UPDATE memory_entry SET status = 'REVOKED', revoked_at = clock_timestamp(), revoked_by = :actor,
                       version = version + 1
                WHERE merchant_id = :m AND id = :id AND status = 'ACTIVE' AND version = :v
                """).param("m", merchant).param("id", entryId).param("actor", actor)
                .param("v", expectedVersion).update();
        if (updated == 0) {
            throw ApiFailure.conflict("VERSION_CONFLICT", "Memory revoke version mismatch");
        }
        return jdbc.sql("""
                SELECT id, status, version, summary FROM memory_entry WHERE merchant_id = :m AND id = :id
                """).param("m", merchant).param("id", entryId)
                .query((rs, i) -> new EntryView(
                        rs.getObject("id", UUID.class), rs.getString("status"),
                        rs.getLong("version"), rs.getString("summary")))
                .single();
    }

    /** Active memories of one merchant, used by research when {@code craftpilot.runtime.research-memory} is on. */
    public List<EntryView> listActive(UUID merchant) {
        return jdbc.sql("""
                SELECT id, status, version, summary, scope_type, scope_key, published_at FROM memory_entry
                WHERE merchant_id = :m AND status = 'ACTIVE'
                ORDER BY published_at DESC, id
                """).param("m", merchant)
                .query((rs, i) -> new EntryView(
                        rs.getObject("id", UUID.class), rs.getString("status"),
                        rs.getLong("version"), rs.getString("summary"),
                        rs.getString("scope_type"), rs.getString("scope_key"),
                        rs.getObject("published_at", OffsetDateTime.class)))
                .list();
    }

    /**
     * U1-2: after the merchant confirms a decision, propose memory whose text comes only from the published report
     * and the confirmation itself. The existing approval and publish flow stays unchanged.
     */
    @Transactional
    public ProposalView proposeFromPublishedReport(UUID actor, UUID merchant, UUID surveyId, UUID runId,
                                                   UUID decisionId, String recommendation, String reportSummary,
                                                   List<UUID> evidenceIds) {
        if (decisionId == null) {
            return null;
        }
        var existing = proposalForDecision(merchant, decisionId);
        if (existing != null) {
            return existing;
        }
        if (evidenceIds == null || evidenceIds.isEmpty()) {
            return null;
        }
        tenant.requireOwner(actor, merchant);
        if (surveyId != null) {
            var verified = evidence.verify(actor, merchant, surveyId, new EvidenceVerifyRequest(evidenceIds));
            if (!verified.invalidIds().isEmpty() || verified.validIds().isEmpty()) {
                throw ApiFailure.conflict("EVIDENCE_INVALID", "Memory evidence failed verification");
            }
        }
        String summary = "调研结论：" + nullToEmpty(recommendation) + "。" + nullToEmpty(reportSummary)
                + "。商家决策：CONFIRMED。";
        UUID id = UUID.randomUUID();
        String scopeKey = surveyId == null ? merchant.toString() : surveyId.toString();
        String hash = sha("SURVEY|" + scopeKey + "|" + summary + "|" + evidenceIds);
        jdbc.sql("""
                INSERT INTO memory_proposal
                (merchant_id, id, survey_id, run_id, decision_id, scope_type, scope_key, summary, content_hash,
                 evidence_ids, status, created_by)
                VALUES (:m, :id, :survey, :run, :decision, 'SURVEY', :skey, :summary, :hash, CAST(:ev AS jsonb),
                        'PROPOSED', :actor)
                ON CONFLICT (merchant_id, decision_id) WHERE decision_id IS NOT NULL DO NOTHING
                """).param("m", merchant).param("id", id).param("survey", surveyId).param("run", runId)
                .param("decision", decisionId).param("skey", scopeKey).param("summary", summary)
                .param("hash", hash).param("ev", write(evidenceIds)).param("actor", actor).update();
        return proposalForDecision(merchant, decisionId);
    }

    private ProposalView proposalForDecision(UUID merchant, UUID decisionId) {
        return jdbc.sql("""
                SELECT id, status, scope_type, scope_key, summary FROM memory_proposal
                WHERE merchant_id = :m AND decision_id = :d
                """).param("m", merchant).param("d", decisionId)
                .query((rs, i) -> new ProposalView(
                        rs.getObject("id", UUID.class), rs.getString("status"), rs.getString("scope_type"),
                        rs.getString("scope_key"), rs.getString("summary")))
                .optional().orElse(null);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    public List<EntryView> searchActive(UUID actor, UUID merchant, String scopeType, String scopeKey) {
        tenant.requireMember(actor, merchant);
        return jdbc.sql("""
                SELECT id, status, version, summary FROM memory_entry
                WHERE merchant_id = :m AND scope_type = :stype AND scope_key = :skey AND status = 'ACTIVE'
                ORDER BY published_at DESC
                """).param("m", merchant).param("stype", scopeType).param("skey", scopeKey)
                .query((rs, i) -> new EntryView(
                        rs.getObject("id", UUID.class), rs.getString("status"),
                        rs.getLong("version"), rs.getString("summary")))
                .list();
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
