# CraftPilot

CraftPilot 面向原创手作商家。计划用站内群聊组织限时调研，收集样品反馈并生成可追溯的改版、试产或上新建议，由商家确认决定。

[![CraftPilot CI](https://github.com/xiiiiimu/craftPilot/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/xiiiiimu/craftPilot/actions/workflows/ci.yml)

## 当前状态

| 状态 | 范围 |
|---|---|
| 已实现 | Java 21 + Spring Boot 模块化单体基础、Flyway 身份迁移、开发认证、商家成员权限、健康检查和请求追踪。 |
| 已测试 | PostgreSQL、Redis、MinIO 本机连接、空库迁移、租户隔离、成员撤销和真实容器集成。实际结果见实施报告。 |
| 已实现（仅后端） | 商品企划（上新活动、候选款）、样品版本与 BOM、群聊、48 小时调查与投票、反馈观点抽取与检索、视觉对比、证据引用和商家人工决策。**默认研究路径为独立 Python Agent 平台**（`agent-platform/`，U4-6）；Java 仍保留业务权威与可切换的 `launch-research-r3` Runtime。评测工具见 `docs/evaluation/`。目前没有前端。 |
| 已评测（模拟数据） | 建议正确率、证据召回与引用支撑、检索质量、输入扰动和工具故障下的表现、最小规模压测；第三阶段 U0–U7 见[评测总览](docs/evaluation/README.md)。 |
| U0 冲刺（默认打开，可关闭） | 解析修复链、只读工具并行、研究记忆读取、成功后发布报告并请求商家决策、SSE 事件流。12 个 dev 案例 × 3 的合并开关对比见 [u0-sprint.md](docs/evaluation/u0-sprint.md)：通过率 88.9% → 94.4%，工具阶段 p50 3326 ms → 1017 ms。本次评测商家没有 ACTIVE 记忆，research-memory 不生效。 |
| U5 / U6（默认关闭） | U5 委派与追问、U6 引用自检 / 显式规划 / 多 Agent 检索均已实现且**默认关**；U6 结论见 [u6-experiments.md](docs/evaluation/u6-experiments.md)。 |
| U7 收尾 | test v4 最终对照（平台 vs 第二阶段 Java）只报告不调参；Runtime 替代清单见 [u7-wrapup.md](docs/evaluation/u7-wrapup.md)、[u7-runtime-inventory.md](docs/evaluation/u7-runtime-inventory.md)。**v4 不再用于调整。** |
| 待真实验证 | 真实商家数据上的研究质量（目前的评测都基于模拟数据）。 |

PostgreSQL 16 + pgvector 保存业务数据和向量（同一实例上另有 `craftpilot_agent` 库给平台）；MinIO 存储私有对象。**Redis 目前只用于健康检查**（就绪探针执行 PING）。默认调研由 Python Agent 平台治理与推理（独立 Agent DB、租约、预算、LangGraph），Java 提供 BusinessPort（管理端口）与商家 API；切回 Java 循环见下方。评测结论见[评测总览](docs/evaluation/README.md)与 [U4-5 迁移验收](docs/evaluation/u4-migration.md)。每个调研 Run 的 token 预算默认 24000。

## 本地开发

手动打开 Docker Desktop，进入项目根目录。新工作区从 `.env.example` 配置 `.env`（U4-6 需 `CRAFTPILOT_INTERNAL_ENABLED=true` 与 ≥32 字节的 internal / agent 密钥）。

```powershell
.\scripts\dev-up.ps1
Push-Location backend
.\mvnw.cmd -B -ntp clean verify
Pop-Location
# 默认研究路径 agent-platform：先起 Java（含管理端口），再起平台并钉死提示词/tools 哈希
.\scripts\stack-up.ps1
```

| 服务 | 地址 |
|---|---|
| Java 商家 API | `127.0.0.1:18080` |
| Java 管理端口（BusinessPort / agent-specs / tool-release） | `127.0.0.1:18081` |
| Agent 平台 API + Worker | `127.0.0.1:18082` |

启动顺序：Compose（Postgres/Redis/MinIO）→ Java（`internal` 已开）→ 平台（从 Java 拉取 prompt/tools hash；不一致或 Java 未就绪则**报错退出**，不会静默改走 Java）。只起 Java：`.\scripts\backend-up.ps1`。只起平台（Java 已在跑）：`.\scripts\agent-platform-up.ps1`。

**切回 Java Runtime**：`.env` 设 `CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW=launch-research-r3` 后只跑 `backend-up.ps1`（`stack-up.ps1` 在该配置下也不会起平台）。Ticket 仍可显式传 `"workflowId":"agent-platform"` 或 `"launch-research-r3"`。

使用 `/actuator/health/readiness` 检查依赖。Ctrl+C 停止前台进程，再运行 `.\scripts\dev-down.ps1` 停容器。

## 项目文档

- [第三阶段路线图](docs/roadmap-v3.md)（U0–U7）、[第二阶段路线图](docs/roadmap-v2.md)与[评测总览](docs/evaluation/README.md)
- [U4 Agent 平台](docs/architecture/u4-agent-platform.md)、[U5 工作流](docs/architecture/u5-workflow.md)、[U6 实验设计](docs/architecture/u6-experiments.md)、[平台边界契约](docs/architecture/agent-platform-contract.md)
- [Runtime 架构](docs/architecture/runtime-architecture.md)（已对齐默认平台）、[契约](docs/architecture/runtime-contracts.md)、[数据模型](docs/architecture/runtime-data-model.md)和[状态机](docs/architecture/runtime-state-machines.md)
- [架构与实施路线图](docs/architecture/implementation-roadmap.md)
- [Docker 配置](docs/development/docker-setup.md)与[后端启动](docs/development/backend-setup.md)
- [R1-1 实施与测试](docs/development/R1-1-implementation-report.md)
- [分支与 PR](docs/development/git-workflow.md)、[CI 门禁](docs/development/ci-setup.md)和[阶段证据](docs/development/R1-1.5-ci-report.md)
