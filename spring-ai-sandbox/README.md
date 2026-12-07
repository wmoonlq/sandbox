# spring-ai-sandbox

Spring Boot + **Spring AI Alibaba**（Agent Framework + Sandbox）+ **DeepSeek** 的沙箱智能体示例。

模型在宿主机进程里推理，所有 **Python / Shell / 文件操作** 都在 AgentScope Runtime 启动的
**Docker 沙箱容器**里执行，沙箱按「用户 + 会话」隔离，用完自动回收。

---

## 1. 技术栈

| 组件 | 版本 | 说明 |
|---|---|---|
| JDK | 17+ | 本机验证 17.0.6 |
| Spring Boot | 3.5.16 | Web + Actuator |
| Spring AI | 1.1.2 | ChatModel / ToolCallback 抽象 |
| Spring AI Alibaba | 1.1.2.4-security-fix | `spring-ai-alibaba-agent-framework`（ReactAgent）+ `spring-ai-alibaba-sandbox` |
| AgentScope Runtime | agentscope-runtime-sandbox-core 1.0.2 | Sandbox 模块底层，docker-java 3.7.0 |
| DeepSeek | `deepseek-flash` | OpenAI 兼容接口 `https://api.deepseek.com` |
| 流式输出 | SSE（`text/event-stream`） | 模型 token、工具调用/结果实时推送到页面 |
| 沙箱镜像 | `agentscope-registry.ap-southeast-1.cr.aliyuncs.com/agentscope/runtime-sandbox-base:latest` | 库内置，首次使用自动拉取 |

## 2. 调用链

```
浏览器 / curl
   │  POST /api/chat
   ▼
SandboxAgentService ── 每个 session 一个 ReactAgent + 一个 BaseSandbox
   │                         │
   │  ChatModel(DeepSeek)    │  ToolCallback（Python / Shell）
   ▼                         ▼
 api.deepseek.com      SandboxService（docker-java，TCP）
                             │  创建/启动容器，端口 80 → 49152-59152
                             ▼
                    agentscope/runtime-sandbox-base 容器
                    （HTTP /fastapi 暴露 run_ipython_cell / run_shell_command 等工具）
```

关键点：

- **会话级隔离**：`BaseSandbox(userId, sessionId)` 对应一个容器；`/workspace` 挂载到宿主机
  `sessions_mount_dir/<randomId>/`。
- **懒创建**：会话对象很轻，容器在第一次真正调用工具时才创建（此时可能拉取镜像，耗时数分钟）。
- **上下文**：服务端按 session 保存最近 20 条消息并在每轮重放给 ReactAgent。

## 3. 前置条件

1. JDK 17+、Maven 3.9+
2. Docker Desktop 已启动（Linux 容器模式）即可，**不需要开启 TCP 2375**：
   `docker-java 3.7` 自带 `NamedPipeSocket`（Windows npipe）和 `UnixSocket`（Linux），
   默认走 `npipe:////./pipe/dockerDesktopLinuxEngine`。
3. 如果需要连**远端 Docker**（例如 Linux 虚拟机），再把 daemon 暴露成 TCP 并显式配置：

```powershell
$env:SANDBOX_DOCKER_URI="tcp://192.168.150.101:2375"
```

验证本机 Docker 是否可用：

```powershell
docker info --format '{{.ServerVersion}}'
```

## 4. 配置

`src/main/resources/application.yml`（可被环境变量覆盖）：

| 配置 | 默认值 | 说明 |
|---|---|---|
| `server.port` | `8088` | HTTP 端口 |
| `spring.ai.deepseek.api-key` | `DEEPSEEK_API_KEY` | 密钥；本地放在 `application-local.yml`（已 gitignore） |
| `spring.ai.deepseek.chat.options.model` | `deepseek-flash` | 可换 `deepseek-v4-pro` |
| `app.sandbox.docker-uri` | 空（自动） | Docker 端点：`npipe://…` / `unix:///var/run/docker.sock` / `tcp://host:2375`；留空时 Windows 用 npipe、Linux 用 unix socket |
| `app.sandbox.container-prefix` | `spring-ai-sandbox-` | 沙箱容器名前缀 |
| `app.sandbox.mount-dir` | `sessions_mount_dir` | 挂载到 `/workspace` 的宿主机目录 |
| `app.sandbox.port-range-start` / `-end` | `49152` / `59152` | 容器 80 端口映射范围 |
| `app.sandbox.max-sessions` | `4` | 最多同时存活的沙箱数量 |
| `app.sandbox.session-ttl` | `30m` | 空闲回收时间 |

密钥管理：`application.yml` 里只写 `${DEEPSEEK_API_KEY:}`；`application-local.yml` 保存本机密钥，
并且已在 `.gitignore` 中排除。新环境复制 `application-local.yml.example` 即可。

## 4.1 宿主机文件系统工具（MCP，默认只读）

通过 Spring AI MCP Client 启动官方 `@modelcontextprotocol/server-filesystem` 子进程，把宿主机文件以 `filesystem_*` 工具暴露给 Agent：

- 默认根目录 `E:/AICoding`，可用环境变量 `HOST_FS_ROOT` 覆盖；
- 只读由应用侧白名单保证：`SandboxAgentService` 只注册读文件/列目录/搜索类工具（发布版 MCP 服务器尚不支持 `--read-only`，不能依赖服务端开关）；
- 连接参数见 `application.yml` 的 `spring.ai.mcp.client.stdio.connections.filesystem`；
- 前提：本机装有 Node.js（`npx` 可用），首次启动会自动下载 MCP 服务器包；
- 要开放写入，需修改 `SandboxAgentService` 中 `HOST_FS_READ_TOOLS` 白名单（模型将获得该目录下的写权限，风险自负）。

## 4.2 会话记忆压缩

会话历史超过 `compression-trigger-messages`（默认 24 条）时，应用会先让同一个 ChatModel 把较早的消息压缩成一段摘要（默认不超过 600 字），只保留最近 `keep-recent-messages`（默认 6 条）原文；后续每轮把摘要作为 SystemMessage 注入。压缩失败时自动退化为原来的硬截断。

| 配置 | 默认值 | 说明 |
|---|---|---|
| `app.sandbox.memory-compression-enabled` | `true` | 开关 |
| `app.sandbox.compression-trigger-messages` | `24` | 超过该条数触发压缩 |
| `app.sandbox.keep-recent-messages` | `6` | 压缩后保留的最近消息数 |
| `app.sandbox.summary-max-chars` | `600` | 摘要长度上限 |

## 4.3 宿主机命令执行（host_shell）

默认开启，在 Windows 宿主上以 PowerShell 执行命令（不是沙箱容器内），用于 Docker、git、进程、文件写入等场景。

| 配置 | 默认值 | 说明 |
|---|---|---|
| `app.sandbox.host-shell.enabled` | `true` | 开关 |
| `app.sandbox.host-shell.working-dir` | `HOST_FS_ROOT`（默认 `E:/AICoding`） | 命令工作目录 |
| `app.sandbox.host-shell.timeout-seconds` | `60` | 超时 |
| `app.sandbox.host-shell.max-output-chars` | `20000` | 输出截断 |
| `app.sandbox.host-shell.allow-destructive` | `false` | 是否放行危险命令（format/diskpart/shutdown/docker prune 等） |

注意：`host_shell` 拥有当前用户权限，且没有逐次确认弹窗；危险命令默认被正则拦截，但这不是安全沙箱。

## 4.4 沙箱额外挂载（extra-mounts）

默认把宿主机 `E:/AICoding` 只读挂载到沙箱容器 `/host/AICoding`，可在 `application.yml` 配置多个：

| 配置 | 说明 |
|---|---|
| `app.sandbox.extra-mounts[].host` | 宿主机路径，必须用 Windows 形式（如 `E:/AICoding`）；`/run/desktop/...` 会被 AgentScope 按 Windows 相对路径解析后跳过 |
| `app.sandbox.extra-mounts[].container` | 容器内绝对路径（如 `/host/AICoding`） |
| `app.sandbox.extra-mounts[].mode` | `ro`（默认，只读）/ `rw`（可写） |

> 已知小问题：docker-java 3.7 在关闭带 Windows bind 的容器时会打一条 `Failed to get container status ... Error parsing Bind 'E:/...'` 的 ERROR，容器仍会正常停止并删除，可忽略。

注意：`rw` 会让沙箱子 agent 直接修改宿主机目录；不需要时删掉该配置。挂载只对沙箱容器可见，主 agent 仍走 `host_shell` / MCP。

## 5. 启动

```powershell
cd E:\AICoding\sandbox\spring-ai-sandbox
mvn -DskipTests package
java -jar target\spring-ai-sandbox-0.0.1-SNAPSHOT.jar
# 或开发模式
mvn spring-boot:run
```

打开 <http://localhost:8088/> 使用页面；首次提问会触发镜像拉取。

## 6. API

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/chat` | `{"sessionId":"可选","message":"..."}` → 回答、耗时、沙箱 id（一次性返回） |
| POST | `/api/sandbox/chat` | 直接调用沙箱子 agent（绕过主 agent），在容器内执行任务 |
| POST | `/api/chat/stream` | 同上，但以 SSE 流式返回：`session` / `delta` / `toolcall` / `tool` / `done` / `stopped` / `error` |
| POST | `/api/sessions/{id}/warmup` | 提前创建沙箱容器（首次拉镜像，耗时长） |
| GET | `/api/sessions` | 当前会话与容器信息 |
| GET | `/api/sessions/{id}/files` | 工作区文件列表（相对路径、大小、修改时间） |
| GET | `/api/sessions/{id}/raw?path=index.html` | 读取工作区文件（页面预览 / 「运行」用） |
| POST | `/api/sessions/{id}/stop` | 停止当前正在执行的一轮对话（SSE 会收到 `stopped` 事件） |
| DELETE | `/api/sessions/{id}` | 停止并删除该会话的容器 |
| GET | `/api/status` | 模型、Docker 连通性、镜像、会话列表、提示信息 |
| GET | `/actuator/health` | 健康检查 |

SSE 事件示例（每帧为 `event: <name>` + `data: <json>`）：

```
event:session   data:{"sessionId":"s-1a2b3c4d"}
event:delta     data:{"text":"好的，"}
event:toolcall  data:{"name":"run_python_code"}
event:tool      data:{"name":"run_python_code","preview":"..."}
event:done      data:{"sessionId":"...","answer":"...","elapsedMs":3210,"sandboxId":"...","files":[...]}
```

curl 示例（一次性返回 / 流式）：

```powershell
curl.exe -s -X POST http://localhost:8088/api/chat `
  -H "Content-Type: application/json" `
  -d '{\"message\":\"用 Python 计算 1 到 100 的平方和，并给出代码和结果\"}'

curl.exe -N -X POST http://localhost:8088/api/chat/stream `
  -H "Content-Type: application/json" `
  -d '{\"message\":\"用 HTML 写一个计数器页面，保存为 index.html\"}'
```

## 7. 页面功能（流式 + 运行）

- **流式回答**：`/api/chat/stream` 把模型输出按 token 推送，页面逐字渲染；模型调用工具时气泡里会先出现
  `正在执行 run_python_code …`，结束后显示 `✓` 并可展开查看工具输出。控制器只负责返回 `SseEmitter`，
  事件映射与异常兜底集中在 `web/ChatSseStreamer`。
- **工作区**：右侧卡片列出容器 `/workspace` 里的文件（挂载到宿主机
  `sessions_mount_dir/<sandboxId>/`）。智能体生成 `index.html` 等文件后，点 **运行** 会在弹窗 iframe 里
  直接预览；也可以点 **↗** 在新标签页打开。
- **一键示例**：页面底部提供了「用 HTML + CSS 写一个计数器页面，保存为 index.html」的示例，方便验证运行功能。

- **对话卡片**：右侧「对话」列表保存多个会话（localStorage），支持新建、切换、删除；切换会恢复该会话的消息记录。
- **Markdown 渲染**：支持标题、GFM 表格、有序/无序列表、引用、链接；代码块带语言标签和「复制」按钮。

## 8. 首次运行会发生什么

1. 启动时只会尝试连接 Docker（失败不阻断启动，页面顶部会提示）。
2. 第一次提问若模型决定调用工具：
   - 拉取 `runtime-sandbox-base:latest` 镜像（体积较大，视网络可能需要数分钟）；
   - 创建容器 `spring-ai-sandbox-<随机串>`，映射 80 端口到 49152-59152 区间；
   - 挂载 `sessions_mount_dir/<随机串>` 到容器 `/workspace`；
   - 容器内 FastAPI 接收 `run_ipython_cell` / `run_shell_command` 等调用。
3. 之后同一 session 复用该容器；空闲 30 分钟或手动 DELETE 后自动停止并删除。

建议先用页面上的 **“初始化沙箱”** 按钮触发一次预热，避免第一次提问等待过久。

## 9. 常见问题

| 现象 | 处理 |
|---|---|
| `/api/status` 显示 Docker 未连接 | 启动 Docker Desktop；确认 `docker info` 正常；如果改过 `SANDBOX_DOCKER_URI`，检查 npipe/unix/tcp 地址是否正确 |
| `Failed to initialize sandbox` / `Can not get image` | 镜像拉取失败：手动 `docker pull agentscope-registry.ap-southeast-1.cr.aliyuncs.com/agentscope/runtime-sandbox-base:latest` 后重试 |
| `No sandbox available` | 同上，通常是镜像未就绪或 Docker 端口不通 |
| 端口范围被占用 | 调整 `app.sandbox.port-range-start/end`（避开 Windows 动态端口保留段） |
| 容器残留 | `docker ps -a --filter "name=spring-ai-sandbox-"`，确认后可 `docker rm -f` |
| Windows 路径挂载失败 | Docker Desktop 需开启对应磁盘共享；把项目放在已共享磁盘下 |
| 模型报 400 | 检查 `DEEPSEEK_MODEL` 是否是账号可用模型（`/v1/models` 可查） |

## 10. 目录结构

```
spring-ai-sandbox/
├─ docker/docker-compose.yml          # 可选：把 Docker socket 暴露成 TCP（仅在需要 tcp:// 场景时用）
├─ src/main/java/com/example/sandbox/
│  ├─ SandboxApplication.java
│  ├─ config/SandboxProperties.java   # app.sandbox.* 配置
│  ├─ config/DockerEndpointStarter.java # npipe / unix / tcp 端点适配
│  ├─ config/SandboxConfiguration.java# SandboxService Bean（start / cleanup 生命周期）
│  ├─ agent/SandboxAgentService.java  # 会话、沙箱、ReactAgent、流式对话、工作区文件
│  ├─ agent/ChatResult.java
│  ├─ agent/ChatStreamHandler.java    # 流式回调（token / 工具 / 完成）
│  ├─ agent/WorkspaceFile.java        # 工作区文件条目
│  ├─ agent/SessionView.java
│  ├─ config/ChatStreamConfiguration.java # 流式对话专用线程池
│  ├─ web/                            # REST API + 异常处理
│  ├─ web/ChatSseStreamer.java        # ChatStreamHandler → SSE（SseEmitter）
│  └─ web/ChatStreamEvent.java        # SSE 事件负载
├─ src/main/resources/
│  ├─ application.yml
│  ├─ application-local.yml           # 本机密钥（gitignore）
│  └─ static/index.html               # 单页聊天界面
└─ sessions_mount_dir/                # 运行时生成：沙箱工作目录
```

## 11. 安全边界

- 沙箱只隔离代码执行环境，**不隔离网络**；容器默认能访问外网。
- 容器名、端口、镜像由库固定（镜像不可配置）；生产使用需额外加资源限制、镜像白名单与网络策略。
- `runtime-sandbox-base` 镜像内的 FastAPI 通过随机 `SECRET_TOKEN` 鉴权，端口映射在宿主机 localhost。
- 「运行」预览会把智能体生成的文件从 **应用同源** 提供（`/api/sessions/{id}/raw`），仅供本机演示；
  不要把该服务暴露到不可信网络。
- 不要把 2375 暴露到公网；不要把 `application-local.yml` 提交到仓库。
