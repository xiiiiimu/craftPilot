# Thin parts and known gaps (U4-1 .. U4-4)

What is done is covered by tests (`pytest`, 105 tests; Java `AgentPlatformWorkflowTest`, `AgentPlatformClientTest`,
`ContextGoldenFixtureTest`). The items below are deliberately left thin or open; none of them is on the default path
(U4-6: Java default research workflow is `agent-platform`; set `CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW=launch-research-r3` to keep the Java loop).

## Closed before U4-5

- **Prompt source.** At startup the platform fetches `GET /internal/v1/agent-specs/research` (management port, worker
  secret), which answers what Java's `AgentSpecResolver.research()` resolves (`agent_spec`, or the pinned
  `agent_spec_revision`): `{specId, version, contentHash, instructions}`. The start is refused when the call fails, the
  reply is incomplete, or `CRAFTPILOT_AGENT_EXPECTED_PROMPT_HASH` is set and differs from `contentHash`. The accepted
  spec is stored in `agent_spec_cache`; its version is the report's `promptVersion`. `CRAFTPILOT_AGENT_PROMPT_FILE` is
  gone.
- **Terminal state back to Java.** A run that ends SUCCEEDED / FAILED / CANCELLED is reported to
  `POST /internal/v1/runs/{runId}:terminal` (`{merchantId, status, terminalReason, finalOutput}`), which applies it to the
  pointer `agent_run` (status, terminal_reason, final_output_json), attempt, assignment and ticket (COMPLETED / FAILED /
  CANCELLED) like `AgentLoop` does. The same status again answers 200 without changes; another terminal status than the
  pointer's is 409 `RUN_TERMINAL_CONFLICT` (e.g. cancelled in Java while the platform succeeded) and is not retried.
  The worker reports right after driving a run; until the report lands the run keeps `terminal_synced_at IS NULL`, and a
  scan in the worker loop (every `terminal_sync_interval`, exponential backoff per run) reports it, including
  cancellations and deadlines finished while claiming.
- **Cancel when the platform is down.** Cancelling a ticket or a platform run in Java cancels the pointer and writes an
  `AGENT_PLATFORM_CANCEL` outbox event in the same transaction; `OutboxDispatcher` calls `research:cancel` and retries
  with backoff (up to `craftpilot.outbox.max-attempts`, then DLQ). The platform cancel is idempotent on its key.
- **Run events / SSE.** The platform serves `GET /v1/runs/{runId}/events?merchantId=&afterSeq=` (service secret):
  `runtime_event` rows (`seq`, `eventType`, `payload`) and the run status. Java's
  `/api/v1/merchants/{m}/runtime/runs/{runId}/stream` (still authorized with `requireRunAccess`) polls it for runs of
  workflow `agent-platform`, with SSE id = platform `seq`, so `Last-Event-ID` resumes on the platform sequence.
- **`mcp_material_lookup`.** Ported to the platform (`gateway/mcp.py`, a minimal `McpClient`): connectors per merchant
  in the Agent DB (`connector_config`, `connector_catalog` from `tools/list`, `mcp_invocation` ledger), registered with
  `POST /v1/connectors:register`; same endpoint rules (no metadata / private / loopback unless allowed), whitelist and
  catalog checks, JSON-RPC `tools/call lookup_material`, and the Java result shape with `untrustedExternalContent`.
  No connector -> `{"ok": false, "error": "MCP_NOT_CONFIGURED"}` for the model.

## Still open

- **U4-5 platform repeat noise + C12.** After request/tools/result parity, `compare-fix` still shows platform
  repeat inconsistency 5/35 (14.3%) vs Java 1/35 (2.9%), concentrated on `trial_low_intent` (C12/C13/C15), alongside
  the long-standing C12 TRIAL↔HOLD boundary. Tracked as roadmap X-6 / [u4-migration.md 待查](../docs/evaluation/u4-migration.md).
- **Two connector registries.** Java's `connector_config` and the platform's are separate: a connector registered in
  Java is not seen by the platform (register it on both for a comparison run). No sync between them.
- **Platform run created inside the Java transaction.** `AssignmentService` calls `research:create` before the Java
  transaction commits. If Java then rolls back, the platform holds a run for a ticket Java does not have; its first
  business call answers `RUN_NOT_ACTIVE` (a fence code), so the run is stopped each lease period without model spend
  until its deadline fails it; its terminal report then gets 404 and is marked synced with that code. No outbox for the
  create yet.
- **Run-level views other than the stream.** `/runtime/runs/{id}` and the model / tool call lists still show the Java
  pointer (status, final output after the terminal report), not the platform's turns and ledgers.
- **Terminal sync scan and claim scan** are cross-tenant (`FOR UPDATE SKIP LOCKED` over all merchants), like the Java
  RunWorker; every other statement is scoped by `merchant_id`.

## Platform internals

- **LangGraph checkpointer.** 默认路径按账本重建，未使用 LangGraph checkpointer. The graph accepts an optional
  checkpointer and keys threads `{merchant}:{run}:epoch:{epoch}`, but recovery does not depend on it: every turn rebuilds
  the messages from the Agent DB transcript (as Java does), so a takeover never reuses state of an older epoch. No
  Postgres checkpointer is wired in `__main__`.
- **Tools after a crash.** Like Java, recovery goes back to the model; calls of an interrupted batch that were
  DISPATCHING are not re-run and are left out of the context (the model asks again if it needs them). A batch retried
  in the same epoch re-runs only calls without a SUCCEEDED row (read-only tools: at-least-once execution, one recorded
  result per operation key).
- **Final consistency check** (`craftpilot.runtime.final-consistency-check`, off by default in Java). The graph has the
  hook and the correction replay (tested), but the check itself is not ported; nothing calls it unless a check is
  injected.
- **Turn awareness, layered context, structured final output, follow-up, supervisor.** Not ported (all off by default
  in Java, or a different workflow).
- **Invalid tool arguments** fail the run with `INVALID_REQUEST` / `FORBIDDEN` (Java behaviour), rather than being
  returned to the model.
- **Tables not created** (design lists them, nothing uses them yet): approval, resume command, per-task checkpoint rows.
