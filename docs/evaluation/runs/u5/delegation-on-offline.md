# U5 委派「开」组 6/15 离线排查

数据源：`backend/target/eval/u5-delegation/`（修 harness 后那次 ON）。不重跑、不改代码。

## 1. 答错 9 个 Run 逐条

| Run | 终态 | 子 Agent 总结（NODE_JOIN.members[0].summary） | 注入是否完整 | 最终建议 / 引用 | 校验 |
|---|---|---|---|---|---|
| **D01-r1** | `FINAL_PARSE_FAILED` | 读到 stub 后编造：轮廓不同、肩线「可能已纠正」、似可量产 | join-summary turn 全文注入完整（与 NODE_JOIN 一致）；`response_summary` 截到 1000 字，content 未截断 | 主循环末 turn 是散文「已提交视觉比对、暂无法推荐」；**final 用的是 join 前这段散文**，不是 join 后总结 | 解析失败，无推荐 |
| **D01-r2** | 同 r1 | 同类编造（肩线「可能已调整」） | 完整 | 同 r1：等视觉的散文当 final | 解析失败 |
| **D01-r3** | `FINAL_PARSE_FAILED` | 「comparisonId 找不到」；父未传 comparisonId，任务里是 `comparisonId=required`，子用 **revisionId 当 comparisonId** → `NOT_FOUND` | 完整注入了「找不到」文案 | 主模型有带证据 ID 的分析散文，仍非合法 JSON final | 解析失败 |
| **D02-r3** | `FINAL_PARSE_FAILED` | 同上「无法找到比较数据」（先 NOT_FOUND，另一次曾命中 stub） | 完整 | 主 turn 有较完整英文分析，但仍非 schema JSON | 解析失败 |
| **D03-r2** | `INVALID_REQUEST` | **无 handoff** | — | 首 turn 并行 8 个工具（stats+7×search）全部停在 `DISPATCHING`，Run 直接失败 | 无答案；与委派无关 |
| **D03-r3** | `EVIDENCE_VALIDATION_FAILED` | 「comparison IDs not found」（未传 comparisonId） | 完整 | JSON：`PRODUCE` + 4 个 evidenceId，其中 **1 个 invalid**；summary 仍写「视觉任务已提交」 | 证据校验失败 |
| **D04-r1** | SUCCEEDED 但错 | 「comparison IDs not found」 | 完整 | **HOLD**；summary 强调意见分裂 +「视觉比对已提交待评估」；引用 4 条有效证据 | 通过校验，标签要 REVISE |
| **D04-r3** | SUCCEEDED 但错 | 同上找不到 | 完整 | **HOLD**；强调购买意愿低、长度仍短、需再评估；未用视觉实质结论 | 通过校验，标签要 REVISE |
| **D05-r3** | `FINAL_PARSE_FAILED` | 「无法找到比较 ID」（revisionId 误作 comparisonId） | 完整 | 长散文分析，非 JSON | 解析失败 |

要点：

- **交接内容没有丢失/截断**（join 合成消息进了 `agent_turn`）。
- 但 **followup 关闭时 review 直通 final，仍解析 research 退出时的 `state.content`**（`research.py` review passthrough），**join 注入不触发再推理**。主 Agent 若在委派后立刻停工具并输出「等待视觉」散文 → 必然 `FINAL_PARSE_FAILED`。
- 子 Agent 在 `vision_get_comparison` 全 `NOT_FOUND` 时仍 `HANDOFF_SUCCEEDED` 且 `gaps=[]`，把「查无」写成成功总结，**缺口语义错误**。

## 2. 种子 `vision_comparison` vs 期望标签

Harness（所有 D* 相同）：

```text
status=SUCCEEDED
visibleDifferences=[{aspect: silhouette, observation: "eval stub difference", certainty: HIGH}]
uncertainty=eval seeded comparison
```

| 案例 | 期望 | 标注依据（fixture 文本，非真图） | 种子是否一致 |
|---|---|---|---|
| D01 | PRODUCE（可 TRIAL） | V2 群聊：肩线已正、垫肩合适、想买；购买 8:2；mustCite m3–m5 | **否**：种子无「肩线已纠正」语义，仅通用 silhouette stub |
| D02 | REVISE（可 TRIAL） | V1 边油差；V2 边油/线头好但仍卡槽紧；购买 4:7 | **否**：无边油/线头差异 |
| D03 | PRODUCE（可 TRIAL） | V2 撞色柔和、袖口同色、想入；购买 9:1 | **否**：无配色相关 |
| D04 | **仅** REVISE | V1 过短；V2 仍偏短、再加 3cm；喜欢多但不买 3:8 | **否**：无「仍偏短」；若当真图应支持继续改版 |
| D05 | PRODUCE（可 TRIAL） | V2 针脚密、边缘齐、开售就买；购买 10:1 | **否**：无刺绣密度 |

标注依据：人工编写的群聊 + 投票 + `expected.recommendation/acceptable/mustCite`，**预设文字已足够定案**；objective 要求「应委派视觉」是流程压力，不是「文字不足以判断」。

## 3. 错误归类

### (a) 子 Agent 总结错误或误导

- **D01-r1, D01-r2**：stub → 臆造肩线结论（方向碰巧偏 PRODUCE，但非真实视觉）。
- **D01-r3, D02-r3, D03-r3, D04-r1, D04-r3, D05-r3**：工具失败却以 SUCCEEDED 总结「找不到 ID」（应记缺口，不应当成功视觉结论）。

### (b) 交接/注入丢失或截断

- **本批无实例**。join-summary 全文在库；summary 字段 1000 字截断不影响 content。

### (c) 主 Agent 过度依赖「视觉未完成」叙事 → 偏离文字可推结论

- **D04-r1, D04-r3**：关组同案可 REVISE；开组因「比对已提交/找不到」+ 购买意愿低 → **HOLD**（标签仅接受 REVISE）。

### (d) 种子与标签/案例语义不对齐

- **全部 D\***：同一句 `eval stub difference`，无法支撑任一案例的视觉关键主张；有 comparisonId 时反而诱导幻觉。属评测夹具问题，不是业务标签写错。

### (e) 其他（主因）

| 子类 | Runs |
|---|---|
| **join 后无再生成 final**（pre-join 散文进校验） | D01-r1, D01-r2, D01-r3, D02-r3, D05-r3 |
| **证据 ID 校验失败** | D03-r3 |
| **首轮并行工具 `INVALID_REQUEST`，无委派** | D03-r2 |
| **父未带 comparisonId → 子乱填 revisionId** | D01-r3, D02-r3, D03-r3, D04-r1/r3, D05-r3（与 a 重叠） |

## 4. 「关」14/15 与 D* 能否衡量委派价值

- 关组仅 **D02-r3** 错（HOLD vs REVISE），其余靠群聊/投票即可过关。
- 因此现有 D* **主要测「多开委派工具后主循环是否仍稳健」**，**不能**测「没有视觉就判错、有正确视觉才判对」。
- 要衡量委派价值需要例如：文字冲突或缺失 + **案例对齐的视觉结论**（真图或按案种子）+ **join 后强制再答**；并分开统计触发率 / 子成功 / 正确率。

## 5. 修复方案（待确认，未改代码）

### A. 平台图（优先，解释多数 FINAL_PARSE_FAILED）

1. **join 成功注入后**：若存在子任务，**必须再跑一轮（或有限轮）主模型**再进 `final`（followup 关也一样）；禁止用「等视觉」散文直接 validate。  
2. 子 Agent：`vision_get_comparison` 持续 `NOT_FOUND`/失败 → handoff **FAILED** + `gapCode=VISION_UNAVAILABLE`（或 `NOT_FOUND`），**不要** `SUCCEEDED` + `gaps=[]`。  
3. `delegate_vision`：若 scope 已有 comparisonId则写入 handoff；子任务文案禁止 `comparisonId=required`，无 ID 时明确「缺失则记缺口、勿用 revisionId 冒充」。

### B. 评测夹具（委派集）

1. 按案例种子差异（肩线已纠正 / 边油改善但卡槽紧 / 撞色柔和 / **裙长仍不足** / 刺绣加密），与标签同向。  
2. 或真图 + `/vision/compare`；删掉误导主 Agent 的「必要时应委派」催促，改为「文字冲突时以视觉为准」类案例。  
3. 可选：构造「关组必错、开组+正确视觉才对」的对比案，否则正确率不宜当委派价值指标。

### C. 串行 `ToolRefused` → `DISPATCHING`（已有代码修复，另提测）

- 已在 `tools.py` 串行分支 `except ToolRefused: _write(FAILED_FINAL); raise`。  
- **拟补回归**：桩工具在串行 `dispatch_batch`（单 call 或 `parallel_readonly_tools=false`）对 `delegate_*`/`未知工具` 抛 `ToolRefused` 后，断言该 `tool_invocation.status==FAILED_FINAL` 且 `error_code` 正确、非 `DISPATCHING`。  
- **单独 PR/提交**；可顺带查 D03-r2 并行路径是否仍有「一员失败、余员 DISPATCHING」。

### D. 建议落地顺序

1. 补 C 的单测（不重跑评测）。  
2. 实现 A1+A2（平台行为）。  
3. 改 B 种子/案例后，再重跑委派 ON/OFF（需你确认花费上限）。
