# S4-7 raw data (context experiment)

Report: [../../s4-context.md](../../s4-context.md). Tables: `python scripts/eval/s4_compare.py`.

| Directory | Context | research token budget | Turn awareness |
|---|---|---|---|
| `A/<batch>/` | legacy (last 6 turns, with the 4-A fixes) | 24000 | off |
| `B/<batch>/` | layered | 24000 | off |
| `C/<batch>/` | legacy | 8000 | off |
| `D/<batch>/` | layered | 8000 | off |
| `E/<batch>/` | layered | 24000 | on |

All groups: live, gpt-4o-mini, temperature 0.1, prompt v2 (pinned), dev v3, repeats 3, consistency check off,
`eval.path=java`, commit `fb21b6d` (see `git` in each `eval-meta.json`).

Batches as in S3: `f1a` C01,C04,C08,C12,C15,C16 · `f1b` C19,C23,C27,C30,C31,C34 · `f2a` C02,C05,C06,C09 ·
`f2b` C13,C17,C20,C21 · `f2c` C24,C28,C32,C35 · `f3a` C03,C07,C10,C11,C14,C18 · `f3b` C22,C25,C26,C29,C33 ·
`adva` A01–A05 · `advb` A06–A10. For each batch the groups ran A→B→C→D→E, one at a time, and each was copied here as
soon as it finished.

Files per batch: `eval-runs.csv` (one row per run; `controlled_final_turn` marks runs that reached the tool_choice-none
turn), `eval-turns.csv` (per turn; `context_mode`, `token_estimate`, `trim_level` from the context snapshot),
`eval-meta.json`, `eval-contexts.jsonl.gz` (exact messages sent to the model per turn).

Six batches (E/f2c, C/f3b, D/f3b, E/f3b, A/adva, B/adva) first ran while another batch was running, because a driver
that had been reported stopped was still alive. Those results were discarded and the six batches were rerun one at a
time; every batch here ran alone. Details in the report's 过程说明.
