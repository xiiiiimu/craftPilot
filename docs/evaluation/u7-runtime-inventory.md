# U7-3：Java Runtime 替代代码清单（只列不删）

2026-12-14，分支 `chore/u7-wrapup`。默认研究路径已是 `agent-platform`（U4-6）；本清单列出仍留在仓库、但已被平台替代或不再用于默认路径的 Java / 外部 Worker 相关代码，**不删除**，供单独确认。

## 汇总

| 项 | 默认路径引用 | 测试/评测引用 | 建议 |
|---|---|---|---|
| Java `AgentLoop`（`launch-research-r3`） | 否（可切回） | 是（大量 Runtime / U0–U2 / eval.path=java） | **保留** |
| `SupervisorLoop`（`launch-supervise-r4`） | 否 | 是（R4/U1/RuntimeBatchA） | **保留**（或日后标废弃） |
| `agent-py`（`launch-research-lg`） | 否 | 是（eval.path=lg、S3、CI 契约） | **保留** |
| 平台路径（`agent-platform`） | **是（默认）** | 是 | **保留（现行默认）** |

---

## 1. Java `AgentLoop`（`launch-research-r3`）

| | |
|---|---|
| **位置** | `backend/.../runtime/workflow/AgentLoop.java`；由 `RunWorker` 在 `workflow_id=launch-research-r3` 时驱动 |
| **是否默认引用** | **否**。生产默认 `craftpilot.runtime.default-research-workflow=agent-platform`；设为 `launch-research-r3` 可切回 |
| **测试 / 评测** | **是**。`R3RuntimeTest`、`RuntimeBatchATest`、`ContextAssemblyTest`、`AgentLoopFailFencingTest`、U0/U1/U2 业务测试、`eval.path=java` / `compare` 的 Java 侧、U7-1 第二阶段对照 |
| **删除影响** | 失去可切换的 Java 研究回退；大量单测与评测路径需整体改写或删除；`ExternalModelGateway` / 终态服务仍引用其常量与「同等写入」语义 |
| **建议** | **保留**。作为对照与灾难回退；与平台长期并存直到显式退役计划 |

---

## 2. `SupervisorLoop`（`launch-supervise-r4` 原型）

| | |
|---|---|
| **位置** | `backend/.../runtime/workflow/SupervisorLoop.java`；`AssignmentService` / `RunWorker` 识别 `launch-supervise-r4` |
| **是否默认引用** | **否**。Ticket 默认不会走 supervise；建议在代码中写死为 `REVISE`（见 loop 内 `report.put("recommendation", "REVISE")`），S5-4 已因此跳过公平对比 |
| **测试 / 评测** | **是**。`RuntimeBatchATest`（A3/C3）、`U1BusinessLoopTest`（注入 Supervisor）、R4/R5 能力矩阵与历史演示文档 |
| **删除影响** | 破坏 R4 扩展能力相关测试与「多 Agent 原型」史料；不影响默认调研正确性 |
| **建议** | **保留**；类已标 `@Deprecated`，文档注明非生产路径。**不要在未迁移测试前删除** |

---

## 3. `agent-py` 外部 Worker（`launch-research-lg`）

| | |
|---|---|
| **位置** | 仓库根 `agent-py/`；Java 侧 `ExternalRunService` / `ExternalModelGateway` / 管理端口 claim；评测 `LgWorkerProcess`（`eval.path=lg`） |
| **是否默认引用** | **否**。需 `craftpilot.internal.enabled` 且 Ticket `workflowId=launch-research-lg` |
| **测试 / 评测** | **是**。`ExternalWorkerClaimTest`、`ExternalWorkerConfigTest`、`InternalBusinessPortTest`、S3 Java vs LangGraph 对比、契约文档 |
| **删除影响** | 失去 S1 外部 Worker 契约实现与历史 S3 对照路径；平台（`agent-platform`）已是生产推理面，但契约测试仍绑在 lg 流程上 |
| **建议** | **保留**。与平台并存作「外部 Worker 协议」活文档；若删需先把契约测试迁到平台或改为纯 HTTP 契约夹具 |

---

## 4. 相关但非「整块可删」的共享件

| 组件 | 说明 | 建议 |
|---|---|---|
| `FinalAnswerValidator` / `FinalAnswerRepair` / `ContextBuilder` | Java 与外部终态、评测、部分平台等价测试仍用 | **保留** |
| `RunWorker` 调度 | 仍认领 `launch-research-r3` / supervise / 取消中的 lg | **保留** |
| `BusinessPort` + 管理端口 | 平台依赖；删 Runtime 循环也不删端口 | **保留** |
| `docs/architecture/runtime-architecture.md` 中 Supervisor 叙述 | 描述的是 R4 设计目标，与当前默认单 Agent 平台不完全一致 | **U7-2 已改为注明现行默认** |

---

## 5. 确认前不要做的事

- 不要从默认构建中排除仍被 `@SpringBootTest` 引用的 `AgentLoop` / `SupervisorLoop`
- 不要删除 `agent-py` 直至 S3/lg 评测路径与 CI 有替代
- 任何「仅保留平台」的删除应单开 PR，并附测试删改清单
