# CraftPilot

CraftPilot 面向原创手作商家。计划用站内群聊组织限时调研，收集样品反馈并生成可追溯的改版、试产或上新建议，由商家确认决定。

[![CraftPilot CI](https://github.com/xiiiiimu/craftPilot/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/xiiiiimu/craftPilot/actions/workflows/ci.yml)

## 当前状态

| 状态 | 范围 |
|---|---|
| 已实现 | Java 21 + Spring Boot 模块化单体基础、Flyway 身份迁移、开发认证、商家成员权限、健康检查和请求追踪。 |
| 已测试 | PostgreSQL、Redis、MinIO 本机连接、空库迁移、租户隔离、成员撤销和真实容器集成。实际结果见实施报告。 |
| 已实现（仅后端） | 商品企划（上新活动、候选款）、样品版本与 BOM、群聊、48 小时调查与投票、反馈观点抽取与检索、视觉对比、证据引用和商家人工决策。自研 Agent Runtime：Workflow、Supervisor 多 Agent、Skills、MCP、RAG 检索、Memory、Checkpoint 与租约、预算账本、HITL，以及评测工具（模拟数据集，见 `docs/evaluation/`）。目前没有前端。 |
| 已评测（模拟数据） | 建议正确率、证据召回与引用支撑、检索质量、输入扰动和工具故障下的表现、最小规模压测，见[评测总览](docs/evaluation/README.md)。 |
| U0 冲刺（默认打开，可关闭） | 解析修复链、只读工具并行、研究记忆读取、成功后发布报告并请求商家决策、SSE 事件流。12 个 dev 案例 × 3 的合并开关对比见 [u0-sprint.md](docs/evaluation/u0-sprint.md)：通过率 88.9% → 94.4%，工具阶段 p50 3326 ms → 1017 ms。本次评测商家没有 ACTIVE 记忆，research-memory 不生效。 |
| 待真实验证 | 真实商家数据上的研究质量（目前的评测都基于模拟数据）。 |

PostgreSQL 16 + pgvector 保存业务数据和向量，MinIO 存储私有对象。**Redis 目前只用于健康检查**（就绪探针执行 PING），没有业务读写；架构文档里的限流、缓存和会话还没有实现。自研 Agent Runtime 已实现（`backend/src/main/java/com/craftpilot/runtime/`）：Workflow 与 Supervisor 多 Agent、工具代理与 MCP、Checkpoint 与租约、预算账本、HITL 决策，由 R3/R4/R5 测试覆盖；调研建议的质量在模拟数据集上评测，各轮结论和数字见[评测总览](docs/evaluation/README.md)，默认提示词为 v2。每个调研 Run 的 token 预算默认 24000（`CRAFTPILOT_RUNTIME_RESEARCH_TOKEN_BUDGET`），与评测所用的预算一致；8000 下正确率低约 13–14 个百分点，见 [S4 实验](docs/evaluation/s4-context.md)。DeerFlow 与 DeepSeek SuperAgent 仅作远程源码参考。

## 本地开发

手动打开 Docker Desktop，进入项目根目录。新工作区按配置指南设置 `.env`，业务对象使用私有桶。

```powershell
.\scripts\dev-up.ps1
Push-Location backend
.\mvnw.cmd -B -ntp clean verify
Pop-Location
.\scripts\backend-up.ps1
```

后端默认监听 `127.0.0.1:18080`。使用 `/actuator/health/readiness` 检查依赖。Ctrl+C 停止后端，再运行 `.\scripts\dev-down.ps1` 停止容器。所有服务的重启策略为 `no`，数据保留在本机 `data/`。开发认证仅用于回环地址，镜像及依赖风险见 CI 报告。

## 项目文档

- [第二阶段路线图](docs/roadmap-v2.md)与[评测总览](docs/evaluation/README.md)
- [Runtime 架构](docs/architecture/runtime-architecture.md)、[契约](docs/architecture/runtime-contracts.md)、[数据模型](docs/architecture/runtime-data-model.md)和[状态机](docs/architecture/runtime-state-machines.md)
- [架构与实施路线图](docs/architecture/implementation-roadmap.md)
- [Docker 配置](docs/development/docker-setup.md)与[后端启动](docs/development/backend-setup.md)
- [R1-1 实施与测试](docs/development/R1-1-implementation-report.md)
- [分支与 PR](docs/development/git-workflow.md)、[CI 门禁](docs/development/ci-setup.md)和[阶段证据](docs/development/R1-1.5-ci-report.md)
