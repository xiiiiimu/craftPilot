# U4 step 0: chat completion request body diff

Captured / compared against Java `ChatModelGateway.chatRequestBody` and platform `build_chat_request_body` / `OpenAICompatibleChat`.

## Pre-fix field differences (code inspection + stub)

| field | Java | platform (before) | same? |
| --- | --- | --- | --- |
| `model` | configured chat model | same | yes |
| `messages` | always | always | (content separately golden-tested) |
| `tools` | always present (incl. `[]` on parse-repair) | omitted when empty / falsy | **no** → fixed |
| `tool_choice` | always (`auto` / `none`) | only when tools truthy | **no** → fixed |
| `temperature` | `0.1` always | absent | **no** → fixed |
| `max_tokens` | e.g. 800 | same | yes |
| `response_format` | only when non-null | only when non-null | yes |
| `top_p` | absent | absent | yes |
| `seed` | absent | absent | yes |
| `parallel_tool_calls` | absent | absent | yes |
| `tools` definitions | `tool_release` via `ToolBroker` (research set) | hardcoded `INPUT_SCHEMAS` (6 tools) | **no** → load `/internal/v1/tool-release` + hash |

## After fix

Platform `OpenAICompatibleChat` / `build_chat_request_body` uses the same field order and set as Java:

`model`, `messages`, `tools`, `tool_choice`, `temperature` (0.1), `max_tokens`, optional `response_format`.

Tools definitions load from `GET /internal/v1/tool-release` with `CRAFTPILOT_AGENT_EXPECTED_TOOLS_HASH` (same pattern as the research prompt hash).

Automated checks:

- Java `ChatRequestBodyTest`
- Platform `tests/test_chat_request_body.py`, `tests/test_request_round_equivalence.py`
- Optional stub capture: `ModelRequestEquivalenceTest` + `scripts/eval/capture_platform_gateway.py` → `target/eval/request-capture/`
