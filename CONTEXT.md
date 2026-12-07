# 项目上下文（交接文档）

> 最后更新：2026-12-08
> 仓库：https://github.com/wmoonlq/sandbox.git（main）

## 1. 这是什么

`spring-ai-sandbox` 是一个 Spring Boot + Spring AI Alibaba + DeepSeek 的 Agent 沙箱 demo：

- 模型：DeepSeek（`deepseek-flash`，OpenAI 兼容接口 `https://api.deepseek.com`）
- 沙箱执行：AgentScope Runtime `BaseSandbox`，每个会话一个 Docker 容器，暴露 Python / Shell 工具
- 宿主机文件：通过 MCP（Model Context Protocol）接入官方 filesystem server，**只读**
- 前端：单页 `static/index.html`，SSE 流式输出 + 会话文件预览

## 2. 目录与关键文件

```
E:\AICoding\sandbox\
├─ .gitignore                     # 根级忽略（.idea、sessions_mount_dir 等）
├─ CONTEXT.md                     # 本文档
└─ spring-ai-sandbox\
   ├─ pom.xml                     # Spring Boot 3.5.16 / Spring AI 1.1.2 / Alibaba 1.1.2.4-security-fix
   ├─ README.md                   # 使用说明（含 4.1 MCP 章节）
   ├─ docker\docker-compose.yml   # 可选：把 Docker socket 暴露为 tcp://127.0.0.1:2375
   └─ src\main\java\com\example\sandbox\
      ├─ SandboxApplication.java
      ├─ agent\SandboxAgentService.java   # 核心：每会话 ReactAgent + 工具注册 + 会话回收
      ├─ config\SandboxProperties.java    # app.sandbox.* 配置
      ├─ config\SandboxConfiguration.java # SandboxService Bean
      ├─ config\DockerEndpointStarter.java# npipe / unix / tcp 端点
      └─ web\*                            # REST + SSE
```

## 3. 运行方式

前提：JDK 17+、Maven、Node.js（npx）、Docker Desktop（沙箱执行必需）。

```powershell
cd E:\AICoding\sandbox\spring-ai-sandbox
mvn -DskipTests package
java -jar target\spring-ai-sandbox-0.0.1-SNAPSHOT.jar
# 或开发模式
mvn spring-boot:run
```

打开 http://localhost:8088/。

- DeepSeek Key 放在 `src\main\resources\application-local.yml`（已被 .gitignore，禁止提交）
- Docker 未启动时：宿主机文件读取仍可用，Python/Shell 工具报 `Failed to initialize sandbox`
- 首次启动/首次会话会通过 npx 准备 filesystem MCP 包，可能慢几分钟；包已缓存后正常

## 4. 本次新增：MCP 宿主机文件工具

### 4.1 组成

| 项 | 内容 |
|---|---|
| Maven 依赖 | `org.springframework.ai:spring-ai-starter-mcp-client`（版本随 BOM 1.1.2） |
| MCP 服务器 | `@modelcontextprotocol/server-filesystem`，stdio 子进程 |
| 启动命令 | `cmd /c npx -y @modelcontextprotocol/server-filesystem <root>` |
| 默认根目录 | `E:/AICoding`，环境变量 `HOST_FS_ROOT` 可覆盖 |
| 配置位置 | `application.yml` → `spring.ai.mcp.client.stdio.connections.filesystem` |

### 4.2 只读是怎么保证的

实测发现 npm 发布版服务器**不支持 `--read-only`**（会被当成目录参数跳过），会暴露 14 个工具（含 write/edit/move）。

因此在 `SandboxAgentService` 里做了应用侧白名单：

- `HOST_FS_READ_TOOLS` 只保留：`read_file`、`read_text_file`、`read_media_file`、`read_multiple_files`、`list_directory`、`list_directory_with_sizes`、`directory_tree`、`search_files`、`get_file_info`、`list_allowed_directories`
- 按"完全相等 或 `_` 后缀"匹配（兼容 MCP 客户端加前缀）
- 其余写类工具全部过滤，日志输出：`Registered 10 read-only host filesystem MCP tool(s), 4 write tool(s) filtered out`

要开放写入：修改 `HOST_FS_READ_TOOLS` 白名单（风险自负，等于模型可改该目录下任意文件）。

### 4.3 已知坑
- MCP 工具名可能带前缀（如 `filesystem_read_text_file`），白名单用后缀匹配
- 首次初始化慢：npx 下载/解析包；缓存位于 `D:\nvm\nvm\node_cache\_npx\a3241bba59c344f5`
- 宿主机 `E:\AICoding` 与沙箱 `/workspace` 是两套视图：
  - `/workspace` ↔ 宿主 `<应用工作目录>\sessions_mount_dir\<随机ID>\`
  - 宿主机建目录不会出现在沙箱，反之亦然
- 应用当前从 `E:\AICoding\sandbox` 启动，所以运行期目录在仓库根 `sessions_mount_dir\`（已 gitignore）

## 4.4 会话记忆压缩（代码新增）

- 触发：单会话历史超过 `compression-trigger-messages`（默认 24 条）
- 动作：把较早消息交给同一个 ChatModel 压缩成摘要（`summary-max-chars` 默认 600 字），只保留最近 `keep-recent-messages`（默认 6 条）原文
- 注入：后续每轮把摘要作为 SystemMessage 放在历史前面
- 降级：压缩关闭或失败时回退到 `max-history-messages` 硬截断
- 可观测：`/api/sessions` 返回 `memorySummaryChars`
- 配置：`application.yml` 的 `app.sandbox.memory-compression-enabled` / `compression-trigger-messages` / `keep-recent-messages` / `summary-max-chars`

## 4.5 宿主机命令执行（host_shell，代码新增）

- 工具：`host_shell(command, timeoutSeconds)`，用 PowerShell 在宿主机执行（不是容器）
- 命令通过 `-EncodedCommand`（UTF-16LE base64）传入，避开 PowerShell 5.1 原生参数解析 bug（如 `docker ps --format "{{.Names}}"` 被拆成 `-inputFormat`）
- 工作目录：`app.sandbox.host-shell.working-dir`（默认 `HOST_FS_ROOT`）
- 超时：默认 60s；输出截断 20000 字符；返回 exit code + 合并输出
- 危险命令：默认拦截 format/diskpart/shutdown/wsl --unregister/rm -rf //docker prune/docker compose down -v/git clean -x/git reset --hard；`allow-destructive=true` 放行
- 注意：拥有当前用户权限，无逐次确认弹窗，不是安全沙箱

## 4.6 手动停止对话（代码新增）

- 前端：生成中「发送」旁出现「停止」按钮；点击后调用 `POST /api/sessions/{id}/stop` 并中止 SSE 连接
- 后端：`SandboxAgentService.stop(sessionId)` 标记取消并中断当前轮次线程；流式循环在每个事件前检查取消标记
- SSE：收到 `event: stopped`（`ChatStreamEvent.Stopped`），前端把气泡标记为「已停止」
- 同步接口：`/api/chat` 被停止时返回 409「对话已停止」
- 边界：已执行的工具/命令不会回滚；被停止的轮次不会写入会话历史

## 4.7 沙箱子 Agent（代码新增）

- 主 agent（调度）不再直接持有 Python/Shell 工具，改为调用 `sandbox_task` 委派
- `SandboxWorkerAgent`：独立 ReactAgent，只有 `RunPythonCodeTool` / `RunShellCommandTool`，instruction 限定只操作 `/workspace`
- 直接调用：`POST /api/sandbox/chat`（`{"sessionId":"...","message":"..."}`），绕过主 agent，只跑沙箱 worker
- 隔离：worker 没有 MCP 宿主机读取、没有 `host_shell`，只能碰容器
- 代价：每次委派多一次模型调用（主 agent + worker）
- 工作目录不写死：主/子 agent 的 instruction 都要求按会话上下文和任务描述判断（默认 `/workspace`，额外挂载见清单），不确定时先 `pwd`/`ls` 确认；委派任务时由主 agent 把目标路径写清楚

## 4.8 对话卡片（前端新增）

- 右侧新增「对话」面板：新建、切换、删除多个会话
- 每个会话的消息保存在 localStorage（`spring-ai-sandbox.conversations`，最多 20 个会话 / 每个 100 条）
- 切换会话会恢复该会话的消息、刷新工作区文件；会话服务端上下文仍按 sessionId 复用
- 删除会话会同时调用 `DELETE /api/sessions/{id}` 清理容器
- 「重置会话」按钮复用删除逻辑；「新建」生成新的 sessionId

## 4.9 Markdown 渲染增强（前端新增）

- 支持标题、GFM 表格、有序/无序列表、引用、分隔线、链接
- 代码块带语言标签和「复制」按钮；表格支持横向滚动
- 兼容模型常见的畸形表格（`||` 开头、列数不齐）

## 4.10 沙箱额外挂载（代码新增）

- `LocalFileSystemConfig` 支持 `addReadonlyMount(host, container)` / `addNonCopyMount(host, container)`
- 配置项 `app.sandbox.extra-mounts`：`host` / `container` / `mode`（ro/rw）
- 默认 `E:/AICoding` → `/host/AICoding`（ro），只对沙箱容器可见
- host 必须写 Windows 路径（`E:/AICoding`）；`/run/desktop/...` 会被 AgentScope 当成 Windows 相对路径跳过
- 已知小问题：docker-java 3.7 关闭带 Windows bind 的容器时会打一条 Bind 解析 ERROR，容器仍正常删除
- 子 agent instruction 会附带挂载清单，提示优先使用这些路径
- `rw` 等于把宿主机目录写权限交给沙箱，按需开启

## 4.11 会话隔离修复（2026-12-08）

- 活跃 sessionId 从 localStorage 改为 sessionStorage：每个标签页独立，避免多标签共用同一会话导致消息混在一起
- 同一 session 并发请求返回 409（`SessionBusyException`），不再排队进同一段历史
- 旧 SSE 连接关闭（onCompletion/onError）不再调用 `stop`，避免刚结束的流误停下一轮
- 对话卡片/消息仍存 localStorage，跨标签共享；`storage` 事件用于同步卡片列表

## 5. 验证记录（2026-12-08）

| 项 | 结果 |
|---|---|
| `mvn -DskipTests compile` | 通过 |
| Web / 页面 | `http://localhost:8088/` 200，约 8–10ms |
| DeepSeek 对话 | 正常 |
| MCP 宿主机读取 | 写入随机 token 文件 → agent 读取并原样返回，3.2s |
| Docker | 28.4.0，`dockerConnected:true` |
| 沙箱执行 | `mkdir -p /workspace/verify_dir && pwd && ls -la`，返回码 0，16.7s |
| 容器↔宿主挂载 | `verify_dir` 出现在 `sessions_mount_dir\<id>\` |
| 验证清理 | 测试会话/容器/挂载目录均已删除 |
| 记忆压缩 | 临时实例（8099，触发 6 条/保留 2 条）5 轮对话触发：压缩 6 条为 66 字摘要，保留最近 2 条，后续对话正常 |
| 沙箱子 agent | 主 agent 调用 `sandbox_task` 返回 338350；直连 `/api/sandbox/chat` 返回 `/workspace` 列表；容器随会话删除 |

## 6. Git 状态

- 远端：`https://github.com/wmoonlq/sandbox.git`，分支 `main`
- 仓库级代理：`http.proxy=http://127.0.0.1:7897`（本机直连 GitHub 会被重置，仅此仓库生效）
- 关键提交：
  - `d766a9f` 初始提交
  - `75aae1e` README：MCP 配置说明
  - `876c2ca` 只读白名单修复
  - `fbf6773` 忽略根级 sessions_mount_dir
  - 之后提交：本文档

## 7. 已知限制 / 下一步

1. **宿主写入未开放**：如需写工具，改 `HOST_FS_READ_TOOLS`，建议同时加目录白名单校验（参考 opencode 的 `containsPath` 思路）。
2. **无逐次确认 UI**：当前安全模型是"目录白名单 + 只读"，不是 opencode 那种每次操作弹窗。要补：SSE `approval` 事件 + 前端确认 + 后端阻塞。
3. **未跑测试**：项目有 `ReactAgentStreamingTest`、`SandboxControllerStreamTest`，目前只用 `-DskipTests` 构建。
4. **工具数量**：DeepSeek 小模型工具过多易乱选，当前 2 个沙箱工具 + 10 个 MCP 工具，若加写入建议按需再裁剪。
5. **备选方案**：`spring-ai-agent-utils`（FileSystemTools/Grep/Glob/Shell，带 allowedDirectory 三层防护）功能更全，但要求 Spring AI 2.x，与本项目 1.1.2 不兼容，未采用。

## 8. 相关背景（已调研）

- opencode 的文件工具实现思路：工具跑在宿主进程 + 每次操作权限询问 + 输出截断（2000 行 / 50KB）+ 路径边界校验（`containsPath` / `external_directory`）。本项目只借鉴了"目录白名单 + 输出可控"的最小集。
- 之前清理过：根目录 `c.jar` / `com` / `META-INF`（docker-java 解压残留）、旧 `sessions_mount_dir`、`target`（可随时重建）。

## 9. 会话记忆（压缩版，供新会话快速恢复）

### 9.1 时间线（压缩）

1. 盘点 `E:\AICoding\sandbox`：项目本体 + 运行期 `sessions_mount_dir` + docker-java 解压残留（`c.jar`/`com`/`META-INF`）+ `target`；确认后删除残留。
2. 讨论"能否操作本地文件夹"：本会话有 PowerShell、内置读写工具、filesystem MCP（当时白名单仅 `E:\AICoding\sandbox`）。
3. 研究 `SandboxApplication`：Agent 只有容器内 Python/Shell 工具，宿主通道仅 `/workspace` 挂载；宿主侧 API 只读且带路径穿越防护。
4. 研究 opencode 源码：文件工具跑在宿主进程，靠 `ctx.ask` 权限、`external_directory` 越界询问、输出截断、多策略 edit 兜底；结论是"抄工具便宜，抄安全配套贵"。
5. 方案对比：A = 官方 MCP filesystem（兼容 Spring AI 1.1.2）；B = spring-ai-agent-utils（功能全但要求 Spring AI 2.x，不兼容）；C = 自写。选 A。
6. 接入 A：`pom.xml` 加 `spring-ai-starter-mcp-client`；`application.yml` 配 stdio；`SandboxAgentService` 合并 `ToolCallback`。
7. 探针发现 npm 发布版不支持 `--read-only`（14 个工具含写类）→ 改为应用侧白名单，只暴露 10 个只读工具。
8. 初始化 git、根 `.gitignore`、推送 GitHub；README 补 4.1；根 `.gitignore` 补 `sessions_mount_dir/`。
9. 排查 8088：启动窗口期 + Docker 未启动；用户启动 Docker 后沙箱恢复；端到端验证读取、执行、挂载均通过。
10. 输出 `CONTEXT.md`（本文档）。

### 9.2 稳定结论（别再重复验证）

- 只读由代码白名单保证，不要依赖服务器 `--read-only`。
- MCP 读取不依赖 Docker；沙箱 Python/Shell 依赖 Docker Desktop。
- MCP 工具名可能带前缀，白名单用"完全相等或 `_` 后缀"匹配。
- 首次启动 npx 准备包会慢；缓存路径 `D:\nvm\nvm\node_cache\_npx\a3241bba59c344f5`。
- 本机 GitHub 直连会被重置，仓库级代理 `http://127.0.0.1:7897` 有效。
- 应用当前工作目录是 `E:\AICoding\sandbox`，运行期挂载目录在仓库根。

### 9.3 用户偏好（本会话观察）

- 先问"是什么/有什么代价"，再决定做不做；不喜欢只有结论没有成本。
- 删除/破坏性操作先列清单确认。
- 不代启应用/服务，重启由用户手动执行。
- 文档要能直接交接给下一个会话。

### 9.4 恢复工作步骤

1. 读本文件 + `spring-ai-sandbox/README.md`。
2. `git -C E:\AICoding\sandbox log --oneline -5` 确认版本。
3. 检查 `http://localhost:8088/api/status`（`dockerConnected`、`sessions`）。
4. 需要沙箱执行时先确认 Docker Desktop 已启动。
5. 改动后 `mvn -q -DskipTests compile`，必要时发一次端到端 chat 验证。
