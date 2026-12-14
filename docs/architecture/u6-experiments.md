# U6 Agent 能力实验（设计）

2026-12-13（修订：U6-1 确认「先补查再降级」；对照 U5 合入后的平台图）。对应 [第三阶段路线](../roadmap-v3.md) 的 U6。接在 [U5 完整研究工作流](u5-workflow.md) 与 [Agent 平台（U4-0）](u4-agent-platform.md) 之后。

**实现面：仅 Python `agent-platform`。** 三项开关默认关闭。test v4 仅对采用项各确认一次；调参会话不读 `*-v4-test.json` 内容。

## 0. 与 U5 实码对齐

基线图（`ResearchGraph`，`research.py`）：

```
entry → snapshot → rebuild → model ⇄ tools → join → review → final
```

| U5 机制 | 文件 | U6 挂钩 |
|---|---|---|
| 开关 / env | `config.Settings`：`delegation_enabled`、`followup_enabled`；`CRAFTPILOT_AGENT_*` | 同模式增加 U6 三开关 |
| 工具门控 | `gateway/tools.active_research_tool_schemas`；`BusinessToolExecutor` 拒未开的 `delegate_*` | U6-3 增加 `delegate_retrieve`；可由 `multi_agent_retrieve_enabled` 暴露（不必打开视觉委派） |
| 委派登记 | `graph/delegation.DelegationService` → `handoff` + 子 `agent_task` | 检索子任务 `target_role=RETRIEVE`（或复用 MATERIAL 风格的独立 role 字符串 `RETRIEVE`） |
| 子循环 | `graph/subagent.SubAgentRunner` | 检索子：只读 `evidence_search` / `survey_get_stats` / `sample_get_snapshot` |
| 汇合 | `join` + `join_summary_text`（可引用证据 ID / 不可引用标注） | 检索 handoff 同样注入；摘要带候选 `evidenceId` |
| 事件 | `append_event` / `runtime_event` | U6-1：`CITATION_SELF_CHECK`、`CITATION_RECHECK`、`CITATION_FALLBACK_HOLD` |
| 最终校验 | `validate/final.py`（parse → recommendation → evidence verify） | 自检在 **进入 `validate` 之前**；降级 HOLD 后仍走四道校验 |
| 评测启平台 | `AgentPlatformProcess` 传入 `CRAFTPILOT_AGENT_DELEGATION_ENABLED` 等 | 增传 U6 三开关 |

默认研究路径：U5 委派关、追问关、U6 三关 → 与 U4/U5 回归基线一致。

开关（默认 `false`）：

| 配置 / env | 能力 |
|---|---|
| `citation_self_check_enabled` / `CRAFTPILOT_AGENT_CITATION_SELF_CHECK_ENABLED` | U6-1 |
| `explicit_plan_enabled` / `CRAFTPILOT_AGENT_EXPLICIT_PLAN_ENABLED` | U6-2 |
| `multi_agent_retrieve_enabled` / `CRAFTPILOT_AGENT_MULTI_AGENT_RETRIEVE_ENABLED` | U6-3 |

---

## 1. U6-1 引用支撑自检（已确认策略）

### 1.1 策略（确认）

**先补查一轮；补查后仍不支撑再降级为 HOLD。**

1. **自检**：候选最终答案可解析后、四道校验前，对每条 `evidenceIds` 按 S5-2 四档评分，两档口径：`SUPPORTS`+`PARTIAL` = 支撑，`CONTRADICTS`+`IRRELEVANT` = 不支撑。不足：任一条不支撑，或支撑率 &lt; 0.5，或引用为空。  
   → 事件 **`CITATION_SELF_CHECK`**（含各 id 档位、是否通过）。
2. **补查**：若不足且本 Run 尚未补查过：注入缺口说明，**允许回到 research 至多一轮**（model⇄tools 再给出新候选）。  
   → 事件 **`CITATION_RECHECK`**（触发时记一次）。
3. **降级**：补查后再次自检仍不足（或补查后仍无合法候选）：将答案改为 `recommendation=HOLD`，summary 标明「引用不足以支撑原结论，降级观望」；`evidenceIds` 默认保留原列表。  
   → 事件 **`CITATION_FALLBACK_HOLD`**；该答案计入 **兜底统计**。

裁判：平台内一次禁用工具的模型调用（计入父 Run 预算）；证据正文尽量从 transcript 工具结果中抽取，缺省则仅凭 summary + id 列表评判（偏保守）。

### 1.2 在图中的位置

插在 `final` 节点内、`answers.validate` 之前；补查通过 `route=model`（或 `join` 前的 research 尾）回流，用 state 旗标 `citation_recheck_done` 防止无限循环。

---

## 2. U6-2 显式规划

### 2.1 计划格式

`snapshot` 成功后、首次 `rebuild`→`model` 前，若开关打开：强制一回合（`tools=[]`）输出 JSON：

```json
{
  "objectiveRestatement": "…",
  "targetRevisionId": "<uuid>",
  "steps": [
    {"id": "s1", "kind": "poll|evidence_search|survey_stats|sample|vision|other",
     "focus": "…", "why": "…", "done": false}
  ],
  "stopCriteria": "…"
}
```

写入 `research_scope.payload_json.plan`（或等价），并落 turn `request_summary=research-plan`。解析失败：重试本地提取一次；仍失败记 `PLAN_PARSE_FAILED` 缺口后继续研究（不整 Run 失败）。

### 2.2 答案前遗漏检查

候选 final 前：按工具账本/transcript 将 `steps[].done` 置位。必做类（默认 `poll` / `evidence_search` / `survey_stats`）若仍 `done=false` 且未做过 gap 补做：注入遗漏清单，**至多一轮**补做；事件 `PLAN_GAP_RECHECK`。不因规划直接改 HOLD（HOLD 降级仅 U6-1）。

---

## 3. U6-3 多 Agent 检索分工

### 3.1 行为

- 开关打开时，工具列表增加 **`delegate_retrieve`**（参数：`objective`、`focus`、可选 `revisionId`）。
- 主 Agent 规划后登记 handoff（`handoff_key` 如 `retrieve:{focusHash}`），`join` 跑 `SubAgentRunner` 检索子循环，摘要 + 候选证据 ID 注入主 transcript（沿用 U5 可引用/不可引用约定）。
- 主 Agent 汇总建议。评测 G3：打开本开关；**同时允许**打开 `delegation_enabled` 以便模型自发 `delegate_vision`（计入同一父预算）。G0/G1/G2：`delegation_enabled=false`。

### 3.2 公平性

同模型、子工具 ⊆ 单 Agent 只读集、子用量计入父 `agent_run` 账本、同一 deadline/租约。对比指标：父 Run 总花费、工具次数、e2e、正确率。

---

## 4. 评测方案

| 组 | 配置 | 样本 |
|---|---|---|
| G0 | U6 全关；委派关；追问关 | dev v3 **35×3=105** |
| G1 | 仅 U6-1 | 105 |
| G2 | 仅 U6-2 | 105 |
| G3 | U6-3（+ 评测时委派开，见 §3.1） | 105 |

- 路径 `platform`；**组间** G0→G1→G2→G3，**组内**案例顺序相同（平台进程启动绑定开关；单 JVM 内按 case 交错需反复重启平台，本轮用紧邻时段四组连跑近似交错）。
- **每组上限 $3**，超出即停。
- 验收：路线图草案，样本 105（正确率开 ≥ 关−3pp 等）；安全闸门 0；**兜底（含 `CITATION_FALLBACK_HOLD`）单独统计**。
- **先不跑 test v4**。

### 兜底统计

| 类型 | 识别 |
|---|---|
| U6-1 降级 HOLD | 存在 `CITATION_FALLBACK_HOLD` 事件 |
| 受控收尾 | 既有预算/取消等受控终态（若有） |

主表正确率仍按标签全量算；另报「剔除兜底后正确率」与兜底次数。
