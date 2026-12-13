# U5 prep: U4-5 platform baseline (12×3) + vision case inventory

Prepared on branch `feat/u5-workflow`. **Live evals not run.**

## 1. U4-5 platform correct count (12-case subset)

**Baseline correct count: 35 / 36**

### How derived

Source: [`docs/evaluation/runs/u4/compare-fix/eval-runs.csv`](../u4/compare-fix/eval-runs.csv) (U4-5 compare-fix live run; also summarized in `summary.json`).

Filter:

- `path == platform`
- `kind == research`
- `case_id` in `{C01,C02,C06,C07,C11,C12,C16,C17,C21,C22,C26,C27}`
- repeats = 3 → **36** rows expected

Score: count rows where `recommendation_correct == 1`.

| case | correct / 3 | miss detail |
|---|---|---|
| C01 | 3/3 | |
| C02 | 3/3 | |
| C06 | 3/3 | |
| C07 | 3/3 | |
| C11 | 3/3 | |
| C12 | 2/3 | r2: predicted HOLD, expected TRIAL |
| C16 | 3/3 | |
| C17 | 3/3 | |
| C21 | 3/3 | |
| C22 | 3/3 | |
| C26 | 3/3 | |
| C27 | 3/3 | |
| **total** | **35/36** | |

U5 regression gate (§8): `|correct_U5 − 35| ≤ 3`.

## 2. Dev v3 case inventory (vision / connectors)

File: `backend/src/test/resources/eval/research-cases-v3.json`, `split=dev` (**35** cases).

### Revisions with images / assetIds (fixture fields)

Revision object keys in v3 are only: `key`, `notes`, `materialCode`, `materialName`.

- **No** case declares `images`, `assetId(s)`, or other media fields on revisions.
- Cases with **≥2 revisions** (all `version_mix`): **C26, C27, C28, C29, C30** (5 cases) — still **no image/asset fields in JSON**.
- Cases qualifying as “≥2 revisions **with images/assetIds in the fixture**”: **0**.

Runtime note (harness, not fixture): `EvalRunnerTest.setUpCase` uploads one image asset per revision for every case, so C26–C30 effectively get two assets at run time. Objectives remain text/poll-centric (no visual-comparison ask). Treat fixture-declared vision suitability as **0**; do not count these five as vision-delegation eval cases.

### Connectors in fixtures

- No case has `mcp` / `connector` / `connectors`.
- Connector registration in the runner only runs when `c.path("mcp")` is present → **no connectors configured in research-cases-v3 fixtures**.

### Vision-delegation qualification

**Qualify count: 0 (< 4)** → artificial dataset authored (below).

## 3. Artificial delegation dataset

**Created:** `backend/src/test/resources/eval/delegation-cases-u5.json` (**5** cases: D01–D05).

Each case:

- `description` marked **人工编写**
- two revisions with intended `images` + `assetIds` (declarative; runner still uploads real assets at seed time)
- `objective` explicitly invites visual comparison / vision delegation
- schema aligned with research-cases (`id`, `scenario`, `split`, `style`, `revisions`, `targetRevision`, `objective`, `messages`, `polls`, `expected`)

Harness companions (so `-Deval.dataset=v5` works with current `EvalOutput`):

- `backend/src/test/resources/eval/research-cases-v5.json` — same cases, loadable name
- `backend/src/test/resources/eval/adversarial-cases-v5.json` — empty `cases` (required sibling)

Source of truth for authorship: **`delegation-cases-u5.json`**.

## 4. EvalRunnerTest platform invocation notes

| Knob | How it is applied |
|---|---|
| `eval.path=platform` | Platform child process + `craftpilot.runtime.default-research-workflow=agent-platform` (no separate `eval.workflow` property) |
| Follow-up off | Default `craftpilot.runtime.followup-enabled=false` / `CRAFTPILOT_RUNTIME_FOLLOWUP_ENABLED`; platform inherits `CRAFTPILOT_AGENT_FOLLOWUP_ENABLED` (unset → false) |
| Delegation | Java: `CRAFTPILOT_RUNTIME_DELEGATION_ENABLED`; platform process inherits `CRAFTPILOT_AGENT_DELEGATION_ENABLED` (not set explicitly in `AgentPlatformProcess` today) |
| U0 bundle | `-Deval.u0All=true` |
| Cost cap | `-Deval.maxCostUsd=0.3` |

### a) Regression 12×3 — platform, delegation off, followup off

```powershell
cd backend
$env:CRAFTPILOT_RUNTIME_FOLLOWUP_ENABLED = "false"
$env:CRAFTPILOT_RUNTIME_DELEGATION_ENABLED = "false"
$env:CRAFTPILOT_AGENT_FOLLOWUP_ENABLED = "false"
$env:CRAFTPILOT_AGENT_DELEGATION_ENABLED = "false"
.\mvnw.cmd -B -ntp test -Peval "-Dtest=EvalRunnerTest" "-Deval.mode=live" "-Deval.path=platform" "-Deval.dataset=v3" "-Deval.split=dev" "-Deval.u0All=true" "-Deval.repeats=3" "-Deval.maxCostUsd=0.3" "-Deval.cases=C01,C02,C06,C07,C11,C12,C16,C17,C21,C22,C26,C27" "-Deval.outDir=target/eval/u5-regression"
```

### b) Delegation-on — artificial cases ×3

```powershell
cd backend
$env:CRAFTPILOT_RUNTIME_FOLLOWUP_ENABLED = "false"
$env:CRAFTPILOT_RUNTIME_DELEGATION_ENABLED = "true"
$env:CRAFTPILOT_AGENT_FOLLOWUP_ENABLED = "false"
$env:CRAFTPILOT_AGENT_DELEGATION_ENABLED = "true"
.\mvnw.cmd -B -ntp test -Peval "-Dtest=EvalRunnerTest" "-Deval.mode=live" "-Deval.path=platform" "-Deval.dataset=v5" "-Deval.split=dev" "-Deval.u0All=true" "-Deval.repeats=3" "-Deval.maxCostUsd=0.3" "-Deval.cases=D01,D02,D03,D04,D05" "-Deval.outDir=target/eval/u5-delegation"
```

Do **not** run these live evals until acceptance criteria are confirmed.
