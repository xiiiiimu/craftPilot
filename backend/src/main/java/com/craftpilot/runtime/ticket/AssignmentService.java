package com.craftpilot.runtime.ticket;

import com.craftpilot.common.ApiFailure;
import com.craftpilot.events.OutboxWriter;
import com.craftpilot.runtime.ResearchWorkflowDefaults;
import com.craftpilot.runtime.external.InternalProperties;
import com.craftpilot.runtime.platform.AgentPlatformClient;
import com.craftpilot.runtime.platform.AgentPlatformProperties;
import com.craftpilot.runtime.skill.SkillRegistry;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AssignmentService {
    private final JdbcClient jdbc;
    private final OutboxWriter outbox;
    private final SkillRegistry skills;
    private final InternalProperties internal;
    private final AgentPlatformProperties platform;
    private final AgentPlatformClient platformClient;
    private final ResearchWorkflowDefaults researchWorkflows;
    private final int researchTokenBudget;
    private final int superviseTokenBudget;

    public AssignmentService(JdbcClient jdbc, OutboxWriter outbox, SkillRegistry skills, InternalProperties internal,
                             AgentPlatformProperties platform, AgentPlatformClient platformClient,
                             ResearchWorkflowDefaults researchWorkflows,
                             @Value("${craftpilot.runtime.research-token-budget:24000}") int researchTokenBudget,
                             @Value("${craftpilot.runtime.supervise-token-budget:16000}") int superviseTokenBudget) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.skills = skills;
        this.internal = internal;
        this.platform = platform;
        this.platformClient = platformClient;
        this.researchWorkflows = researchWorkflows;
        this.researchTokenBudget = researchTokenBudget;
        this.superviseTokenBudget = superviseTokenBudget;
    }

    @Transactional
    public UUID allocate(UUID merchant, UUID surveyId, UUID ticketId, String eventId) {
        return allocate(merchant, surveyId, ticketId, eventId, researchWorkflows.defaultWorkflow());
    }

    @Transactional
    public UUID allocate(UUID merchant, UUID surveyId, UUID ticketId, String eventId, String workflowId) {
        var active = jdbc.sql("""
                SELECT id FROM assignment
                WHERE merchant_id = :m AND ticket_id = :t AND status IN ('READY','CLAIMED')
                """).param("m", merchant).param("t", ticketId).query(UUID.class).optional();
        if (active.isPresent()) {
            return active.get();
        }
        String workflow = workflowId == null || workflowId.isBlank()
                ? researchWorkflows.defaultWorkflow() : workflowId;
        if (InternalProperties.LG_WORKFLOW.equals(workflow) && !internal.enabled()) {
            throw ApiFailure.badRequest("WORKFLOW_DISABLED", "Workflow launch-research-lg is not enabled");
        }
        if (AgentPlatformProperties.WORKFLOW.equals(workflow)) {
            if (!platform.configured() || !internal.enabled()) {
                throw ApiFailure.badRequest("WORKFLOW_DISABLED", "Workflow agent-platform is not enabled");
            }
            return allocateOnPlatform(merchant, surveyId, ticketId, eventId);
        }
        if (!List.of("launch-research-r3", "launch-supervise-r4", InternalProperties.LG_WORKFLOW)
                .contains(workflow)) {
            throw ApiFailure.invalid("Unsupported workflow");
        }
        boolean supervise = "launch-supervise-r4".equals(workflow);
        String agentSpec = supervise ? "supervisor-agent-r4" : "research-agent-r3";
        String logicalKey = supervise ? "supervisor-main" : "research-main";
        String nodeId = supervise ? "plan" : "research";
        Integer attemptNo = jdbc.sql("""
                SELECT COALESCE(MAX(attempt_no), 0) + 1 FROM agent_run_attempt
                WHERE merchant_id = :m AND ticket_id = :t
                """).param("m", merchant).param("t", ticketId).query(Integer.class).single();
        UUID assignmentId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO assignment (merchant_id, id, survey_id, ticket_id, status)
                VALUES (:m, :id, :survey, :ticket, 'READY')
                """).param("m", merchant).param("id", assignmentId).param("survey", surveyId)
                .param("ticket", ticketId).update();
        jdbc.sql("""
                INSERT INTO agent_run_attempt
                (merchant_id, id, survey_id, ticket_id, assignment_id, attempt_no, status)
                VALUES (:m, :id, :survey, :ticket, :a, :n, 'PENDING')
                """).param("m", merchant).param("id", attemptId).param("survey", surveyId)
                .param("ticket", ticketId).param("a", assignmentId).param("n", attemptNo).update();
        jdbc.sql("""
                INSERT INTO agent_run
                (merchant_id, id, survey_id, ticket_id, attempt_id, workflow_id, workflow_version,
                 agent_spec_id, model_profile_id, status, execution_deadline, current_node,
                 max_turns, max_tool_calls, token_budget, cost_budget_usd)
                SELECT :m, :id, :survey, :ticket, :attempt, :wf, wr.version,
                       :agent, 'chat-default-r3', 'QUEUED',
                       clock_timestamp() + interval '20 minutes', :node,
                       a.max_turns, a.max_tool_calls, :tokens, 1.000000
                FROM workflow_release wr, agent_spec a
                WHERE wr.id = :wf AND a.id = :agent
                """).param("m", merchant).param("id", runId).param("survey", surveyId)
                .param("ticket", ticketId).param("attempt", attemptId).param("wf", workflow)
                .param("agent", agentSpec).param("node", nodeId)
                .param("tokens", supervise ? superviseTokenBudget : researchTokenBudget).update();
        jdbc.sql("""
                INSERT INTO agent_task
                (merchant_id, id, survey_id, run_id, logical_key, node_id, agent_spec_id, status)
                VALUES (:m, :id, :survey, :run, :key, :node, :agent, 'READY')
                """).param("m", merchant).param("id", UUID.randomUUID()).param("survey", surveyId)
                .param("run", runId).param("key", logicalKey).param("node", nodeId)
                .param("agent", agentSpec).update();
        if (supervise) {
            skills.snapshotForRun(merchant, surveyId, runId, workflow, "1", List.of(
                    Map.of("id", "supervisor-skill-r4", "version", "1"),
                    Map.of("id", "evidence-worker-skill-r4", "version", "1"),
                    Map.of("id", "material-worker-skill-r4", "version", "1")));
        }
        jdbc.sql("""
                UPDATE ticket SET status = 'RUNNING', updated_at = clock_timestamp(), version = version + 1
                WHERE merchant_id = :m AND id = :t
                """).param("m", merchant).param("t", ticketId).update();
        outbox.enqueue(merchant, "agent_run", runId, "RUNTIME_RUN_QUEUED", Map.of(
                "runId", runId,
                "ticketId", ticketId,
                "surveyId", surveyId,
                "eventId", eventId == null ? "" : eventId));
        return assignmentId;
    }

    /**
     * U4-3: the agent platform owns the run (lease, budget, model and tool calls, write-back). The business side keeps
     * a passive pointer under the same run id: a claimed assignment, an executing attempt and a RUNNING agent_run
     * without a lease, which the Java RunWorker never claims. Run tokens and the report and decision rows refer to
     * it. The platform run is created in this transaction, so a platform that refuses leaves nothing behind here.
     */
    private UUID allocateOnPlatform(UUID merchant, UUID surveyId, UUID ticketId, String eventId) {
        var ticket = jdbc.sql("""
                SELECT objective, created_by, deadline_at FROM ticket WHERE merchant_id = :m AND id = :t
                """).param("m", merchant).param("t", ticketId)
                .query((rs, i) -> Map.of("objective", rs.getString("objective"),
                        "createdBy", rs.getObject("created_by", UUID.class),
                        "deadlineAt", rs.getObject("deadline_at", java.time.OffsetDateTime.class).toInstant()))
                .single();
        List<UUID> revisions = jdbc.sql("""
                SELECT revision_id FROM ticket_revision WHERE merchant_id = :m AND ticket_id = :t ORDER BY revision_id
                """).param("m", merchant).param("t", ticketId).query(UUID.class).list();
        Integer attemptNo = jdbc.sql("""
                SELECT COALESCE(MAX(attempt_no), 0) + 1 FROM agent_run_attempt
                WHERE merchant_id = :m AND ticket_id = :t
                """).param("m", merchant).param("t", ticketId).query(Integer.class).single();
        UUID assignmentId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO assignment (merchant_id, id, survey_id, ticket_id, capability_profile, status, claimed_at)
                VALUES (:m, :id, :survey, :ticket, :profile, 'CLAIMED', clock_timestamp())
                """).param("m", merchant).param("id", assignmentId).param("survey", surveyId)
                .param("ticket", ticketId).param("profile", AgentPlatformProperties.WORKFLOW).update();
        jdbc.sql("""
                INSERT INTO agent_run_attempt
                (merchant_id, id, survey_id, ticket_id, assignment_id, attempt_no, status)
                VALUES (:m, :id, :survey, :ticket, :a, :n, 'EXECUTING')
                """).param("m", merchant).param("id", attemptId).param("survey", surveyId)
                .param("ticket", ticketId).param("a", assignmentId).param("n", attemptNo).update();
        jdbc.sql("""
                INSERT INTO agent_run
                (merchant_id, id, survey_id, ticket_id, attempt_id, workflow_id, workflow_version,
                 agent_spec_id, model_profile_id, status, execution_deadline, current_node,
                 max_turns, max_tool_calls, token_budget, cost_budget_usd, started_at)
                SELECT :m, :id, :survey, :ticket, :attempt, wr.id, wr.version,
                       a.id, 'chat-default-r3', 'RUNNING',
                       clock_timestamp() + interval '20 minutes', 'research',
                       a.max_turns, a.max_tool_calls, :tokens, 1.000000, clock_timestamp()
                FROM workflow_release wr, agent_spec a
                WHERE wr.id = :wf AND a.id = 'research-agent-r3'
                """).param("m", merchant).param("id", runId).param("survey", surveyId)
                .param("ticket", ticketId).param("attempt", attemptId).param("wf", AgentPlatformProperties.WORKFLOW)
                .param("tokens", researchTokenBudget).update();
        jdbc.sql("""
                UPDATE ticket SET status = 'RUNNING', updated_at = clock_timestamp(), version = version + 1
                WHERE merchant_id = :m AND id = :t
                """).param("m", merchant).param("t", ticketId).update();
        platformClient.create(new AgentPlatformClient.CreateRequest(merchant, surveyId, ticketId, runId,
                (String) ticket.get("objective"), revisions, (UUID) ticket.get("createdBy"),
                (java.time.Instant) ticket.get("deadlineAt"), eventId == null ? "MANUAL" : eventId,
                "ticket:" + ticketId + ":attempt:" + attemptNo));
        outbox.enqueue(merchant, "agent_run", runId, "RUNTIME_RUN_QUEUED", Map.of(
                "runId", runId,
                "ticketId", ticketId,
                "surveyId", surveyId,
                "eventId", eventId == null ? "" : eventId,
                "workflowId", AgentPlatformProperties.WORKFLOW));
        return assignmentId;
    }
}
