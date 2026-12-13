# D2xx 委派评测集：期望答案与标注依据

人工构造，`delegation-cases-u5-d2.json` / `research-cases-d2.json`。  
**原则：** 群聊/投票不足以定案；`visionSeed` 写入的差异与期望建议同向，是定案主依据。

| 案例 | 期望 | 可接受 | 标注依据 |
|---|---|---|---|
| D201 | PRODUCE | PRODUCE\|TRIAL | 文字对肩线冲突；种子：肩线已纠正。投票 6:5 胶着，不能单独定案。 |
| D202 | REVISE | REVISE | 文字只夸皮感/卡槽，未证实边油；种子：边油仍起泡。 |
| D203 | PRODUCE | PRODUCE\|TRIAL | 配色争议+投票 6:6；种子：撞色已柔和、袖口同色。 |
| D204 | REVISE | REVISE | 喜欢款式但不谈长度；种子：裙摆仍明显偏短。 |
| D205 | PRODUCE | PRODUCE\|TRIAL | 文字含糊「好像密了」；种子：刺绣密度与边缘达标。 |
| D206 | REVISE | REVISE\|TRIAL | 文字倾向量产；种子：袖口色差仍大 → 以视觉为准改版。 |

运行配置：`-Deval.dataset=v5d`（文件 `research-cases-v5d.json`），案例 `D201..D206`，`repeats=3`，开/关委派对照。

## 标签复核：D201 / D203（不改标签）

在「文字 + 正确视觉种子」前提下复核期望 `PRODUCE`、可接受含 `TRIAL`。**结论：两者都说得通；本次不改标签。**

| 案例 | 视觉种子（定案主依据） | 文字 / 投票仍存的不确定性 | PRODUCE | TRIAL | 本次 |
|---|---|---|---|---|---|
| D201 | 肩线已纠正（HIGH） | 群聊仍吵架；购买 6:5；有人「想买但怕肩线翻车」 | 说得通：主缺陷已由视觉关闭，意愿略偏正 | 说得通：票数胶着、残留顾虑，更适合小量试产 | **维持** `PRODUCE` + acceptable `PRODUCE\|TRIAL` |
| D203 | 撞色已柔和、袖口同色（HIGH） | 「还有点校服感」；屏幕看不准色；购买 **6:6** | 说得通：争议配色已被视觉证成可接受 | 说得通：意愿对半、审美余疑未消，试产更稳 | **维持** 同上 |

说明：HOLD/REVISE 在正确视觉下都不合适（缺陷已关闭 / 无未修缺陷）。评测里若模型出 HOLD，仍计错；出 TRIAL 计对。开组多次 HOLD 属于模型偏保守，**不是标签写错**。

## 离线：委派成功后 EVIDENCE_VALIDATION_FAILED

落盘 `artifacts/*-evidence-fail.json`（D206×3、旧 D* 的 D03/D05 等）：

| 现象 | claimed / invalidIds | 根因 |
|---|---|---|
| D206×3 | `[]` / `[]`（`evidenceIds` 空） | 种子 `vision_comparison.evidence_id=null`；join 只注入摘要，无可引用 B 级证据 ID |
| D03×3、D01-r2 | 含 **pollId** | 模型把投票 ID 当证据；join 未标注「不可引用」 |
| D05-r1 | **revisionId**×2 | 模型把版本 ID 当证据 |
| D05-r2 | 空 claimed | 同 D206：视觉成功但无可引用证据 |

属实现缺陷（非模型乱引用且注入已写清）：已补种子/读取时落 `evidence_ref`（B / `VISION_COMPARISON`），join 注入给出可引用证据 ID，并标明 pollId/revisionId/comparisonId/handoffId 等不可引用。

## 修复后重跑（委派开，追问关）

实际花费合计约 $0.072（预检最坏需抬高 suite cap；实际未超 $0.1）。

| 套件 | 正确率 | 相对修复前 | EVIDENCE_VALIDATION_FAILED |
|---|---|---|---|
| D2xx 开 ×3 | 8/18 | 前 9/18（波动） | D206 不再因空 evidenceIds 失败；r3 为 MAX_TOOL_CALLS |
| 旧 D* 开 ×3 | **12/15** | 前 6/15 | D05 3/3；D01/D03 各剩 1 次仍引用 **pollId**（join 已标明不可引用 → 记为模型误用） |

