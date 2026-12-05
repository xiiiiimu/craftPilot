# agent-py：LangGraph 研究 Agent（外部 Worker）

路线图 S2：用 LangGraph 写的研究 Agent，作为 Java Runtime 的外部 Worker 运行。接口约定见
[`docs/architecture/external-worker-contract.md`](../docs/architecture/external-worker-contract.md)。

Java 侧继续负责租约、预算、模型调用（网关）、工具执行（MCP → `ToolBroker`）和最终答案的判定。这里只决定“下一步问模型什么”。

## 与 Java 循环的等价性（第一版）

- 提示词：领取时由 Java 下发，原样作为 `messages[0]`（网关逐字节校验）。
- 任务描述：领取时下发的 `taskMessage`，即 Java 循环第一条 user 消息。
- 上下文：最近 6 个已提交轮次，渲染规则与 `ContextBuilder.buildMessages` 相同，包括回复截到 900 个 UTF-16 单元、工具结果按 jsonb 文本输出、一致性纠正的位置。见 `craftpilot_agent/context.py`。
- 状态只放在内存里，不用 LangGraph checkpointer。被接管的 Run 先读 transcript 重建：缺结果的工具调用补调，未提交的答案重新提交，带纠正的轮次重新问模型。
- 只要收到 401 或 409，Worker 立即停下，不重试；只有 `TURN_IN_PROGRESS` 和网络错误例外，它们用同一个幂等键重试，不会重复扣费。心跳是独立的 asyncio 任务。

## 运行

```powershell
cd agent-py
python -m venv .venv
.\.venv\Scripts\python -m pip install -r requirements-dev.txt -c constraints.txt
.\.venv\Scripts\python -m pytest
```

启动 Worker 需要 Java 打开管理端口（`CRAFTPILOT_INTERNAL_ENABLED=true`）：

```powershell
$env:CRAFTPILOT_INTERNAL_WORKER_SECRET = "<与 Java 相同的服务凭据>"   # 必填，没有默认值
$env:CRAFTPILOT_INTERNAL_BASE_URL = "http://127.0.0.1:18081"        # 默认值
.\.venv\Scripts\python -m craftpilot_agent [--max-runs N] [--poll-seconds 1]
```

日志里只有 Run ID、轮次 ID 和结果，不会打印服务凭据和 Run 令牌。

## 评测（S3）

```powershell
cd backend
.\mvnw.cmd -B -ntp test -Peval "-Deval.path=lg" "-Deval.outDir=target/eval/lg"
```

运行器会把这个 Worker 作为子进程启动，日志写到输出目录下的 `agent-py.log`。默认使用 `agent-py/.venv` 里的 Python，可以用 `-Deval.python=...` 指定别的解释器。

## 依赖

`requirements.txt` 只列直接依赖。`constraints.txt` 锁定整棵依赖树，CI 和本地都用它安装，保证两边版本一致。升级依赖时：在新建的 venv 里装好，然后运行 `pip freeze > constraints.txt`。
