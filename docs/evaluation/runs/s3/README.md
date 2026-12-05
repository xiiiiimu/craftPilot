# S3-2 raw data (Java loop vs LangGraph worker)

Report: [../../s3-compare.md](../../s3-compare.md). Tables: `python scripts/eval/s3_compare.py --recovery-ok yes`
(add `--lg-batch f3b=dev-lg-fix/f3b` for the variant with the fixed worker).

| Directory | What | Mode | Commit |
|---|---|---|---|
| `dev-java/<batch>/` | dev v3, Java loop (`eval.path=java`), repeats 3 | live, gpt-4o-mini | `2c66c95` |
| `dev-lg/<batch>/` | dev v3, LangGraph worker (`eval.path=lg`), same batches | live, gpt-4o-mini | `2c66c95` |
| `dev-lg-fix/f3b/` | lg f3b again after the worker fix (`888a299`), supplementary | live, gpt-4o-mini | `888a299` |
| `test-java/<batch>/` | test v3-test, Java loop only (the selected path) | live, gpt-4o-mini | `888a299` |
| `fault/<variant>/` | `eval.lgKill` fault injection: the worker is hard-killed in every run and a second worker recovers it; ledger reconciliation columns at the end of `eval-runs.csv` | stub | `2c66c95` |
| `recovery-tests/` | output of the recovery-related Java test classes and pytest | — | see report |

Batches (dev): `f1a` C01,C04,C08,C12,C15,C16 · `f1b` C19,C23,C27,C30,C31,C34 · `f2a` C02,C05,C06,C09 ·
`f2b` C13,C17,C20,C21 · `f2c` C24,C28,C32,C35 · `f3a` C03,C07,C10,C11,C14,C18 · `f3b` C22,C25,C26,C29,C33 ·
`adva` A01–A05 · `advb` A06–A10. Test: `t1`–`t5` T01–T30 in sixes, `tx` X01–X06. Each batch ran Java then lg,
one at a time, and was copied here as soon as it finished.

Files per batch: `eval-runs.csv` (one row per run; last column `raw_final_content`), `eval-turns.csv`,
`eval-meta.json`, `eval-contexts.jsonl.gz` (exact messages sent to the model per turn). The lg batches also wrote
`agent-py*.log` (the worker's log: run ids and outcomes only, no secrets or run tokens); `.log` files are kept out of
the repository by policy, so they stay local. What they show (epochs, stops, outcomes) is also in `eval-runs.csv`.

`backend/src/main` and `agent-py/` at `2c66c95` are identical to main after #23 (`d4eaf41`); `888a299` changes only
`agent-py/` (the isError fix) and test code, so the Java loop is the same code in every batch.
