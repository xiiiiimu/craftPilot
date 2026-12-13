# CraftPilot 后端本地开发

## 启动（U4-6 默认：Agent 平台）

1. 手动打开 Docker Desktop，等待 Linux Engine 就绪。
2. 从 `.env.example` 写好项目根目录 `.env`：除数据库 / MinIO 外，默认研究路径需要  
   `CRAFTPILOT_INTERNAL_ENABLED=true`、`CRAFTPILOT_INTERNAL_WORKER_SECRET`、`CRAFTPILOT_INTERNAL_RUN_TOKEN_KEY`、`CRAFTPILOT_AGENT_API_SECRET`（后三个均 ≥32 字节且两两不同）。
3. 在项目根目录运行 `.\scripts\dev-up.ps1`（Postgres / Redis / MinIO）。首次空库会创建业务库与 `craftpilot_agent`；已有数据目录则由 `agent-platform-up.ps1` 按需 `CREATE DATABASE`。
4. 设置 `JAVA_HOME` 为 Java 21，进入 `backend` 执行 `.\mvnw.cmd package`。
5. 回到根目录运行 `.\scripts\stack-up.ps1`：  
   - 启动 Java（`127.0.0.1:18080` + 管理端口 `18081`）；  
   - 待管理口可响应后启动 Agent 平台（`18082`），启动前向 Java 拉取提示词与 tools 的 `contentHash` 并写入 `CRAFTPILOT_AGENT_EXPECTED_*`；哈希不一致或 Java 未就绪则**退出并报错**，不会改走 Java。
6. 打开 `/actuator/health/liveness` 与 `/actuator/health/readiness`。平台另有 `GET http://127.0.0.1:18082/health`。

也可分步：`.\scripts\backend-up.ps1` 再另开终端 `.\scripts\agent-platform-up.ps1`。

### 切回 Java `launch-research-r3`

在 `.env` 设置：

```env
CRAFTPILOT_RUNTIME_DEFAULT_RESEARCH_WORKFLOW=launch-research-r3
```

然后只运行 `.\scripts\backend-up.ps1`（或 `stack-up.ps1`，此时不会起平台）。缺省 Ticket 不再调用平台；仍可在创建 Ticket 时显式传 `"workflowId":"agent-platform"`（仍需 internal + secret）。

启动脚本读取 Compose 同目录的 `.env`。可通过进程环境覆盖。应用直接启动时仍需 JDBC / Redis / MinIO 变量；U4-6 默认路径额外需要上述 internal / agent 变量，否则进程在启动时拒绝（`ResearchWorkflowDefaults`），避免静默退回 Java。

Flyway 只管理 `craftpilot_app`。连接池上限为 8，获取连接超时为 3 秒。就绪探针缓存 5 秒。

## 开发认证

开发认证要求唯一活动 profile 为 `dev`、显式设置 `CRAFTPILOT_DEV_AUTH_ENABLED=true`、且监听回环地址。启动脚本设置这些条件。外部环境的开发认证开关应保持关闭。

首次需要 API 账号时，在启动前通过当前进程的 `CRAFTPILOT_BOOTSTRAP_LOGIN` 和 `CRAFTPILOT_BOOTSTRAP_PASSWORD` 提供新的开发登录名与随机密码。密码长度至少 16 字符且不超过 72 UTF-8 字节。使用安全输入或终端环境注入，不把密码写进命令历史、仓库或日志。启动时一次性创建用户、独立商家、Owner 关系及 24 小时凭证。成功后从父终端移除这两个环境变量，后续启动沿用数据库记录。重复登录名会拒绝引导，凭证过期后可用新的开发登录名。R1-1 不开放公共注册。

API 客户端使用 HTTP Basic 访问本机服务。未认证返回 401；没有有效成员关系时商家资源返回 404；成员操作需要该商家的 Owner，否则返回 403。撤销成员时发送 UUID 格式的 Idempotency-Key；相同目标重放返回 204，同键改目标返回 409。Owner 成员关系受保护。请求和错误响应以 `X-Trace-Id` 关联。生产身份接入留待相应部署阶段。

用 PowerShell 安全输入初始化账号示例

```powershell
$env:CRAFTPILOT_BOOTSTRAP_LOGIN = Read-Host 'New local login'
$secure = Read-Host 'Development password' -AsSecureString
$env:CRAFTPILOT_BOOTSTRAP_PASSWORD = [Net.NetworkCredential]::new('', $secure).Password
try {
    .\scripts\backend-up.ps1
} finally {
    Remove-Item Env:CRAFTPILOT_BOOTSTRAP_LOGIN,Env:CRAFTPILOT_BOOTSTRAP_PASSWORD -ErrorAction SilentlyContinue
}
```

## 测试

从 `backend` 执行 `.\mvnw.cmd -B -ntp verify`。Testcontainers 使用临时端口及数据库，不依赖开发库或其数据。结果位于 `backend/target/surefire-reports`，测试无需先启动 Compose 服务。默认测试配置将 `craftpilot.runtime.default-research-workflow` 设为 `launch-research-r3`，以免现有 Runtime 测试依赖本机 Python 平台。
