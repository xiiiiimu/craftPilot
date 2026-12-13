# CraftPilot Agent platform

Python service that owns the research agent runs of workflow `agent-platform` (U4): its own Agent DB (runs, leases,
turns, budget reservations, usage ledger, tool ledger, events), the model and tool gateways, the LangGraph research
graph, and the FINISHING write-back to the business side. The Java backend keeps all business data and is reached only
through the BusinessPort HTTP routes on its management port. Design: `docs/architecture/u4-agent-platform.md`.
Thin or missing parts: `NOTES.md`.

## Layout

| Package | What |
|---|---|
| `craftpilot_platform/db` | `schema.sql`, `schema_0002.sql` (Agent DB), pool with the jsonb codec |
| `craftpilot_platform/governance` | claim / heartbeat / fence (lease epoch), run tokens, budget, orphan recovery, research create / cancel, events |
| `craftpilot_platform/gateway` | model gateway (reserve -> call -> settle), tool gateway (operation key ledger, bounded parallel read-only tools), MCP client for `mcp_material_lookup` |
| `craftpilot_platform/graph` | Java-equivalent `legacy` context, LangGraph research graph |
| `craftpilot_platform/validate` | final-answer parse repair and checks |
| `craftpilot_platform/worker` | claim loop, FINISHING write-back, terminal-state sync to Java |
| `craftpilot_platform/prompt.py` | research prompt fetched from Java at startup, hash check |
| `craftpilot_platform/api` | `POST /v1/research:create`, `POST /v1/research:cancel`, `GET /v1/runs/{runId}/events`, `POST /v1/connectors:register`, `GET /health` |
| `alembic/` | migrations (`0001` applies `schema.sql`, `0002` applies `schema_0002.sql`) |

## Tests

Docker must be running (Testcontainers starts a pgvector PostgreSQL 16).

```powershell
cd agent-platform
python -m venv .venv
.\.venv\Scripts\pip install -r requirements-dev.txt -c constraints.txt
.\.venv\Scripts\python -m pytest
```

No test calls a real model or the Java backend: models are scripted stubs and the BusinessPort is an in-memory fake
that checks run tokens. `tests/fixtures/context_golden.json` is shared with the Java test
`ContextGoldenFixtureTest`, which renders the same transcripts with `ContextBuilder.legacyMessages`.

## Running

```powershell
$env:CRAFTPILOT_AGENT_DATABASE_URL = "postgresql://user:pass@127.0.0.1:5432/craftpilot_agent"
$env:CRAFTPILOT_AGENT_API_SECRET = "<same as craftpilot.agent-platform.secret on the Java side>"
$env:CRAFTPILOT_INTERNAL_WORKER_SECRET = "<craftpilot.internal.worker-secret>"
$env:CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY = "<craftpilot.internal.run-token-key>"
$env:CRAFTPILOT_BUSINESS_BASE_URL = "http://127.0.0.1:18081"   # Java management port
$env:CRAFTPILOT_CHAT_BASE_URL = "https://api.openai.com/v1"; $env:CRAFTPILOT_CHAT_API_KEY = "..."
# optional: refuse to start unless Java resolves this research prompt (agent_spec content_hash)
$env:CRAFTPILOT_AGENT_EXPECTED_PROMPT_HASH = "sha256:research-agent-r3-v5"
.\.venv\Scripts\alembic -x url=$env:CRAFTPILOT_AGENT_DATABASE_URL upgrade head
.\.venv\Scripts\python -m craftpilot_platform        # API on 127.0.0.1:18082 plus the worker loop
```

At startup the platform takes the research prompt from Java (`GET /internal/v1/agent-specs/research`) and refuses to
start if Java cannot be reached or the hash differs from `CRAFTPILOT_AGENT_EXPECTED_PROMPT_HASH`.

**U4-6:** Java's default research workflow is `agent-platform` (`CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW`).
Tickets that omit `workflowId` go to the platform when internal + `CRAFTPILOT_AGENT_API_SECRET` are set; otherwise
Java refuses to start (no silent fallback). To keep the Java loop, set the default to `launch-research-r3`.
Local start: `scripts/stack-up.ps1` (or `backend-up.ps1` then `agent-platform-up.ps1`); the platform script pins
prompt/tools hashes from Java before launch.
