package com.example.sandbox.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.alibaba.cloud.ai.sandbox.ToolkitInit;
import io.agentscope.runtime.sandbox.box.BaseSandbox;
import io.agentscope.runtime.sandbox.manager.SandboxService;
import io.agentscope.runtime.sandbox.manager.fs.local.LocalFileSystemConfig;
import io.agentscope.runtime.sandbox.manager.model.container.ContainerModel;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.example.sandbox.config.SandboxProperties;
import com.example.sandbox.tools.HostShellTools;
import com.example.sandbox.tools.SandboxTaskTool;

/**
 * One {@link BaseSandbox} + one {@link ReactAgent} per chat session.
 *
 * <p>
 * The sandbox container is created lazily on the first tool call, so creating a
 * session is cheap. The agent is given Python, Shell and (optionally) filesystem
 * tools that all execute inside the sandbox container instead of the host JVM.
 * </p>
 */
@Service
public class SandboxAgentService {

    private static final Logger log = LoggerFactory.getLogger(SandboxAgentService.class);

    /** Upper bound of files returned by the workspace listing. */
    private static final int MAX_WORKSPACE_FILES = 200;

    /** How deep (in directories below /workspace) the file listing goes. */
    private static final int WORKSPACE_SCAN_DEPTH = 3;

    /** How much of a tool result is forwarded to the streaming client. */
    private static final int TOOL_PREVIEW_LIMIT = 400;

    /** Directories that are never useful in the workspace listing. */
    private static final Set<String> IGNORED_DIRS = Set.of("__pycache__", ".ipynb_checkpoints", "node_modules",
            "venv", ".venv", ".cache");

    /** Read-only host filesystem MCP tools that may be exposed to the agent. */
    private static final Set<String> HOST_FS_READ_TOOLS = Set.of("read_file", "read_text_file", "read_media_file",
            "read_multiple_files", "list_directory", "list_directory_with_sizes", "directory_tree", "search_files",
            "get_file_info", "list_allowed_directories");

    private static final String INSTRUCTION = """
            - 需要操作宿主机（Windows）上的进程、Docker、git、文件写入或执行任意命令时，使用 host_shell 工具（PowerShell）。
            - 需要执行代码、命令、验证计算或生成可预览的网页时，调用 sandbox_task 工具，把任务委派给沙箱执行子 agent。
              沙箱默认工作目录是 /workspace，也可能配置了额外挂载目录（子 agent 会收到清单）；
              不要把“当前目录”写死成 /workspace，委派时把目标路径说清楚，不确定就先让子 agent 用 pwd / ls 确认。
            - 另外还有一组 filesystem_* 工具，可直接读取宿主机上的文件（默认只读，只允许访问配置的 HOST_FS_ROOT 目录）。
              用户询问宿主机文件、日志、配置或 /workspace 之外的内容时，优先用这些工具读取；不要用 Python/Shell 去猜测宿主机路径。
            你是调度智能体：负责理解用户、规划步骤，并把执行类任务委派给子 agent。

            工作方式：
            - 需要计算、验证事实、处理文件或执行命令时，必须调用 sandbox_task 委派给沙箱执行子 agent，再根据其真实返回作答，不要凭空编造执行结果。
            - 沙箱的工作目录默认是 /workspace；子 agent 会在其中创建、读取、修改文件；如果配置了额外挂载，也可以在挂载目录中操作。
              用户说“当前目录/项目目录”时，根据会话上下文判断指的是哪个目录，委派任务时把目标路径写清楚。
            - 工具返回错误时先分析错误原因并尝试修正；确实无法完成时如实说明，不要假装成功。
            - 除非用户明确要求执行破坏性命令（删除、格式化、清空），否则不要执行危险操作。

            回答要求：使用简体中文，简洁清晰；涉及代码、命令或输出时使用 Markdown 代码块。
            不要揣测或评论自己“是否调用过工具”，只依据本轮工具的真实返回作答。
            """;

    private final SandboxService sandboxService;

    private final ChatModel chatModel;

    private final SandboxProperties properties;

    /** Optional: host filesystem tools exposed by the filesystem MCP server. */
    private final ObjectProvider<SyncMcpToolCallbackProvider> mcpToolCallbackProvider;

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /** Currently running turn per session, used by the stop endpoint. */
    private final Map<String, TurnControl> activeTurns = new ConcurrentHashMap<>();

    public SandboxAgentService(SandboxService sandboxService, ChatModel chatModel, SandboxProperties properties,
            ObjectProvider<SyncMcpToolCallbackProvider> mcpToolCallbackProvider) {
        this.sandboxService = sandboxService;
        this.chatModel = chatModel;
        this.properties = properties;
        this.mcpToolCallbackProvider = mcpToolCallbackProvider;
    }

    /**
     * Run one chat turn. Conversation memory is kept per session and replayed to
     * the agent on every turn.
     */
    public ChatResult chat(String requestedSessionId, String message) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message 不能为空");
        }
        String sessionId = normalizeSessionId(requestedSessionId);
        Session session = sessions.computeIfAbsent(sessionId, this::createSession);
        evictIfTooManySessions();

        if (session.busy.get()) {
            throw new SessionBusyException(session.id);
        }
        synchronized (session.lock) {
            TurnControl control = beginTurn(session);
            long started = System.currentTimeMillis();
            try {
                List<Message> messages = promptMessages(session, message);

                AssistantMessage answer;
                try {
                    answer = session.agent.call(messages);
                }
                catch (Exception ex) {
                    if (control.isStopped()) {
                        throw new ChatStoppedException(session.id);
                    }
                    throw new IllegalStateException("智能体执行失败: " + rootMessage(ex), ex);
                }
                if (control.isStopped()) {
                    throw new ChatStoppedException(session.id);
                }

                String text = answer == null || answer.getText() == null ? "" : answer.getText();
                session.history.addLast(new UserMessage(message));
                session.history.addLast(new AssistantMessage(text));
                compressHistory(session);
                session.lastUsedAt = Instant.now();

                return new ChatResult(session.id, text, System.currentTimeMillis() - started, session.sandboxId());
            }
            finally {
                endTurn(session, control);
            }
        }
    }

    /**
     * Run a task directly on the session's sandbox sub-agent, bypassing the
     * main agent. Useful for scripts or for testing the sandbox worker alone.
     */
    public ChatResult sandboxChat(String requestedSessionId, String task) {
        if (task == null || task.isBlank()) {
            throw new IllegalArgumentException("task 不能为空");
        }
        String sessionId = normalizeSessionId(requestedSessionId);
        Session session = sessions.computeIfAbsent(sessionId, this::createSession);
        evictIfTooManySessions();

        if (session.busy.get()) {
            throw new SessionBusyException(session.id);
        }
        synchronized (session.lock) {
            TurnControl control = beginTurn(session);
            long started = System.currentTimeMillis();
            try {
                String answer = session.worker.run(task);
                if (control.isStopped()) {
                    throw new ChatStoppedException(session.id);
                }
                session.lastUsedAt = Instant.now();
                return new ChatResult(session.id, answer, System.currentTimeMillis() - started, session.sandboxId());
            }
            finally {
                endTurn(session, control);
            }
        }
    }

    /**
     * Run one chat turn and push incremental events (model token chunks, tool
     * calls/results) to the given handler. Conversation memory is updated
     * exactly like {@link #chat}, so streamed and non-streamed turns can be
     * mixed freely on the same session.
     */
    public void streamChat(String requestedSessionId, String message, ChatStreamHandler handler) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message 不能为空");
        }
        String sessionId = normalizeSessionId(requestedSessionId);
        Session session = sessions.computeIfAbsent(sessionId, this::createSession);
        evictIfTooManySessions();

        if (session.busy.get()) {
            throw new SessionBusyException(session.id);
        }
        synchronized (session.lock) {
            TurnControl control = beginTurn(session);
            long started = System.currentTimeMillis();
            try {
                List<Message> messages = promptMessages(session, message);

                handler.onSession(session.id);

                StringBuilder answer = new StringBuilder();
                Set<String> announcedToolCalls = new HashSet<>();
                try {
                    for (NodeOutput output : session.agent.stream(messages).toIterable()) {
                        if (control.isStopped()) {
                            throw new ChatStoppedException(session.id);
                        }
                        if (!(output instanceof StreamingOutput<?> streaming)) {
                            continue;
                        }
                        handleStreamingOutput(streaming, answer, announcedToolCalls, handler);
                    }
                }
                catch (Exception ex) {
                    if (control.isStopped()) {
                        throw new ChatStoppedException(session.id);
                    }
                    throw new IllegalStateException("智能体执行失败: " + rootMessage(ex), ex);
                }
                if (control.isStopped()) {
                    throw new ChatStoppedException(session.id);
                }

                String text = answer.toString();
                session.history.addLast(new UserMessage(message));
                session.history.addLast(new AssistantMessage(text));
                compressHistory(session);
                session.lastUsedAt = Instant.now();

                ChatResult result = new ChatResult(session.id, text, System.currentTimeMillis() - started,
                        session.sandboxId());
                handler.onDone(result, listFiles(session));
            }
            finally {
                endTurn(session, control);
            }
        }
    }

    /** Files currently visible in the session workspace (empty when unknown). */
    public List<WorkspaceFile> listWorkspaceFiles(String sessionId) {
        Session session = sessionId == null ? null : sessions.get(sessionId);
        return session == null ? List.of() : listFiles(session);
    }

    /**
     * Resolve a workspace-relative path to a real host file, refusing anything
     * that escapes the workspace directory.
     */
    public Optional<Path> resolveWorkspaceFile(String sessionId, String relativePath) {
        if (sessionId == null || relativePath == null || relativePath.isBlank()) {
            return Optional.empty();
        }
        Session session = sessions.get(sessionId);
        if (session == null) {
            return Optional.empty();
        }
        Path dir = workspaceDir(session);
        if (dir == null) {
            return Optional.empty();
        }
        try {
            Path target = dir.resolve(relativePath).normalize();
            if (!target.startsWith(dir) || !Files.isRegularFile(target)) {
                return Optional.empty();
            }
            Path realDir = dir.toRealPath();
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(realDir) || !Files.isRegularFile(realTarget)) {
                return Optional.empty();
            }
            return Optional.of(realTarget);
        }
        catch (IOException | RuntimeException ex) {
            return Optional.empty();
        }
    }

    /**
     * Force creation of the sandbox container (first call may pull the sandbox
     * image, which can take several minutes) and return its info.
     */
    public ContainerModel warmup(String requestedSessionId) {
        String sessionId = normalizeSessionId(requestedSessionId);
        Session session = sessions.computeIfAbsent(sessionId, this::createSession);
        try {
            ContainerModel info = session.sandbox.getInfo();
            session.lastUsedAt = Instant.now();
            return info;
        }
        catch (Exception ex) {
            throw new IllegalStateException("沙箱容器初始化失败: " + rootMessage(ex), ex);
        }
    }

    public List<SessionView> listSessions() {
        return sessions.values()
                .stream()
                .map(session -> {
                    String sandboxId = session.sandboxId();
                    // Only look the container up, never trigger a lazy container creation here.
                    ContainerModel info = sandboxId == null ? null : sandboxService.getInfo(sandboxId);
                    return session.toView(info);
                })
                .sorted(Comparator.comparing(SessionView::lastUsedAt).reversed())
                .toList();
    }

    /**
     * Request the currently running turn of a session to stop. Returns false
     * when no turn is active.
     */
    public boolean stop(String sessionId) {
        TurnControl control = sessionId == null ? null : activeTurns.get(sessionId);
        if (control == null) {
            return false;
        }
        control.stop();
        log.info("Stop requested for session {}", sessionId);
        return true;
    }

    public boolean close(String sessionId) {
        stop(sessionId);
        Session session = sessions.remove(sessionId);
        if (session == null) {
            return false;
        }
        closeQuietly(session);
        return true;
    }

    @Scheduled(fixedDelayString = "${app.sandbox.cleanup-interval-ms:60000}")
    public void evictIdleSessions() {
        Instant deadline = Instant.now().minus(properties.getSessionTtl());
        sessions.entrySet().removeIf(entry -> {
            Session session = entry.getValue();
            if (session.lastUsedAt.isBefore(deadline)) {
                log.info("Evicting idle sandbox session {} (last used {})", session.id, session.lastUsedAt);
                closeQuietly(session);
                return true;
            }
            return false;
        });
    }

    @PreDestroy
    public void shutdown() {
        sessions.values().forEach(this::closeQuietly);
        sessions.clear();
    }

    // ------------------------------------------------------------------
    // internals
    // ------------------------------------------------------------------

    private Session createSession(String sessionId) {
        log.info("Creating sandbox agent session {}", sessionId);

        LocalFileSystemConfig.Builder fsBuilder = LocalFileSystemConfig.builder()
                .mountDir(properties.getMountDir());
        StringBuilder mountsHint = new StringBuilder();
        for (SandboxProperties.Mount mount : properties.getExtraMounts()) {
            if (mount == null || mount.getHost() == null || mount.getHost().isBlank()
                    || mount.getContainer() == null || mount.getContainer().isBlank()) {
                continue;
            }
            String host = mount.getHost().trim();
            String container = mount.getContainer().trim();
            if (!container.startsWith("/")) {
                log.warn("Ignoring extra mount with non-absolute container path: {}", container);
                continue;
            }
            String mode = "rw".equalsIgnoreCase(mount.getMode()) ? "rw" : "ro";
            if ("rw".equals(mode)) {
                fsBuilder.addNonCopyMount(host, container);
            }
            else {
                fsBuilder.addReadonlyMount(host, container);
            }
            mountsHint.append("- ").append(container).append(" (").append(mode).append(") <- ").append(host)
                    .append('\n');
            log.info("Extra sandbox mount: {} -> {} ({})", host, container, mode);
        }
        LocalFileSystemConfig fileSystemConfig = fsBuilder.build();
        BaseSandbox sandbox = new BaseSandbox(sandboxService, properties.getUserId(), sessionId, fileSystemConfig);

        // Dedicated sub-agent that only operates the sandbox (Python / Shell).
        SandboxWorkerAgent worker = new SandboxWorkerAgent(sandbox, chatModel, mountsHint.toString());

        List<ToolCallback> tools = new ArrayList<>();
        tools.addAll(List.of(MethodToolCallbackProvider.builder()
                .toolObjects(new SandboxTaskTool(worker))
                .build()
                .getToolCallbacks()));
        log.info("Registered sandbox_task tool (delegates to sandbox-worker)");
        // Host filesystem tools (read-only by default) served by the
        // @modelcontextprotocol/server-filesystem process over stdio.
        mcpToolCallbackProvider.ifAvailable(provider -> {
            try {
                ToolCallback[] callbacks = provider.getToolCallbacks();
                // The published filesystem MCP server version ignores --read-only,
                // so enforce read-only here: only read/list/search tools are exposed.
                List<ToolCallback> readOnly = List.of(callbacks)
                        .stream()
                        .filter(callback -> isReadOnlyHostTool(callback.getToolDefinition().name()))
                        .toList();
                tools.addAll(readOnly);
                log.info("Registered {} read-only host filesystem MCP tool(s), {} write tool(s) filtered out",
                        readOnly.size(), callbacks.length - readOnly.size());
            }
            catch (Exception ex) {
                log.warn("Host filesystem MCP tools unavailable: {}", ex.getMessage());
            }
        });
        // Host shell: run PowerShell commands on the Windows host (like a coding agent terminal).
        if (properties.getHostShell().isEnabled()) {
            HostShellTools hostShellTools = new HostShellTools(properties.getHostShell());
            tools.addAll(List.of(MethodToolCallbackProvider.builder()
                    .toolObjects(hostShellTools)
                    .build()
                    .getToolCallbacks()));
            log.info("Registered host_shell tool (cwd={}, allowDestructive={})",
                    properties.getHostShell().getWorkingDir(), properties.getHostShell().isAllowDestructive());
        }
        // NOTE: ToolkitInit 的文件工具（ReadFileTool/WriteFileTool/...）只支持
        // FilesystemSandbox，挂在 BaseSandbox 上会返回 "Only FilesystemSandbox supported"。
        // BaseSandbox 需要读写文件时用 Python 或 shell 命令（cat/ls/echo >）即可。

        ReactAgent agent = ReactAgent.builder()
                .name("sandbox-agent")
                .description("调度助手：宿主机命令、宿主机文件读取，以及把执行任务委派给沙箱子 agent")
                .instruction(INSTRUCTION)
                .model(chatModel)
                .tools(tools)
                .build();

        return new Session(sessionId, sandbox, agent, worker);
    }

    private void evictIfTooManySessions() {
        if (sessions.size() < properties.getMaxSessions()) {
            return;
        }
        sessions.values()
                .stream()
                .min(Comparator.comparing(s -> s.lastUsedAt))
                .ifPresent(oldest -> {
                    if (sessions.remove(oldest.id, oldest)) {
                        log.info("Session limit reached, evicting {}", oldest.id);
                        closeQuietly(oldest);
                    }
                });
    }

    private void trimHistory(Session session) {
        int max = Math.max(2, properties.getMaxHistoryMessages());
        while (session.history.size() > max) {
            session.history.removeFirst();
        }
    }

    private TurnControl beginTurn(Session session) {
        if (!session.busy.compareAndSet(false, true)) {
            throw new SessionBusyException(session.id);
        }
        TurnControl control = new TurnControl(Thread.currentThread());
        activeTurns.put(session.id, control);
        return control;
    }

    private void endTurn(Session session, TurnControl control) {
        activeTurns.remove(session.id, control);
        session.busy.set(false);
    }

    /**
     * Build the message list for one turn: optional compressed memory first,
     * then the recent conversation, then the new user message.
     */
    private List<Message> promptMessages(Session session, String message) {
        List<Message> messages = new ArrayList<>();
        if (session.summary != null && !session.summary.isBlank()) {
            messages.add(new SystemMessage("以下是本次会话较早内容的压缩记忆，用于保持上下文连贯：\n" + session.summary));
        }
        messages.addAll(session.history);
        messages.add(new UserMessage(message));
        return messages;
    }

    /**
     * Compress older history into a summary once the conversation grows past the
     * configured trigger, keeping only the most recent messages verbatim. Falls
     * back to plain trimming when compression is disabled or fails.
     */
    private void compressHistory(Session session) {
        if (!properties.isMemoryCompressionEnabled()) {
            trimHistory(session);
            return;
        }
        int keep = Math.max(2, properties.getKeepRecentMessages());
        int trigger = Math.max(keep + 2, properties.getCompressionTriggerMessages());
        if (session.history.size() <= trigger) {
            return;
        }
        int compressCount = session.history.size() - keep;
        List<Message> older = new ArrayList<>(session.history).subList(0, compressCount);
        try {
            String summary = summarize(session.summary, older);
            session.summary = summary;
            for (int i = 0; i < compressCount; i++) {
                session.history.removeFirst();
            }
            log.info("Compressed {} message(s) into session memory ({} chars) for {}", compressCount, summary.length(),
                    session.id);
        }
        catch (Exception ex) {
            log.warn("Memory compression failed for session {}: {}", session.id, ex.getMessage());
            trimHistory(session);
        }
    }

    /**
     * Ask the chat model to fold the previous summary and the older messages
     * into one compact memory block.
     */
    private String summarize(String previousSummary, List<Message> messages) {
        StringBuilder transcript = new StringBuilder();
        if (previousSummary != null && !previousSummary.isBlank()) {
            transcript.append("已有压缩记忆：\n").append(previousSummary).append("\n\n");
        }
        transcript.append("新增对话：\n");
        for (Message message : messages) {
            transcript.append(messageText(message)).append('\n');
        }

        int maxChars = Math.max(100, properties.getSummaryMaxChars());
        String system = "你是会话记忆压缩器。把给定的对话压缩成一段可以继续对话的记忆，保留：用户目标、关键事实与数字、"
                + "已做的决定、文件路径或命令、未完成事项。不要编造，不要添加评论。"
                + "只输出压缩后的记忆正文，不超过 " + maxChars + " 个字符。";
        ChatResponse response = chatModel.call(new Prompt(List.of(new SystemMessage(system),
                new UserMessage(transcript.toString()))));
        String text = response == null || response.getResult() == null || response.getResult().getOutput() == null
                ? null : response.getResult().getOutput().getText();
        if (text == null || text.isBlank()) {
            throw new IllegalStateException("empty summary");
        }
        text = text.trim();
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }

    private static String messageText(Message message) {
        if (message instanceof UserMessage user) {
            return "用户: " + user.getText();
        }
        if (message instanceof AssistantMessage assistant) {
            return "助手: " + assistant.getText();
        }
        return "消息: " + message;
    }

    private void handleStreamingOutput(StreamingOutput<?> streaming, StringBuilder answer,
            Set<String> announcedToolCalls, ChatStreamHandler handler) {
        OutputType type = streaming.getOutputType();
        if (type == OutputType.AGENT_MODEL_STREAMING) {
            announceToolCalls(streaming.message(), announcedToolCalls, handler);
            String chunk = streaming.chunk();
            if (chunk != null && !chunk.isEmpty()) {
                answer.append(chunk);
                handler.onDelta(chunk);
            }
        }
        else if (type == OutputType.AGENT_MODEL_FINISHED) {
            // The finished message repeats the text that was already streamed, so
            // only its tool calls are interesting here.
            announceToolCalls(streaming.message(), announcedToolCalls, handler);
        }
        else if (type == OutputType.AGENT_TOOL_FINISHED) {
            publishToolResults(streaming.message(), handler);
        }
    }

    private static void announceToolCalls(Message message, Set<String> announced, ChatStreamHandler handler) {
        if (!(message instanceof AssistantMessage assistant) || !assistant.hasToolCalls()) {
            return;
        }
        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            String key = call.id() == null || call.id().isBlank() ? call.name() : call.id();
            if (key != null && announced.add(key)) {
                handler.onToolCall(call.name());
            }
        }
    }

    private static void publishToolResults(Message message, ChatStreamHandler handler) {
        if (!(message instanceof ToolResponseMessage toolMessage)) {
            return;
        }
        for (ToolResponseMessage.ToolResponse response : toolMessage.getResponses()) {
            handler.onToolResult(response.name(), truncate(response.responseData(), TOOL_PREVIEW_LIMIT));
        }
    }

    /**
     * Tool names may be prefixed by the MCP client (e.g. {@code filesystem_read_file}),
     * so match on the suffix as well as the exact name.
     */
    private static boolean isReadOnlyHostTool(String name) {
        if (name == null) {
            return false;
        }
        for (String tool : HOST_FS_READ_TOOLS) {
            if (name.equals(tool) || name.endsWith("_" + tool)) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String text, int limit) {
        if (text == null) {
            return null;
        }
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    /**
     * Host directory that backs {@code /workspace} for this session, or
     * {@code null} while no sandbox container exists yet.
     */
    private Path workspaceDir(Session session) {
        String sandboxId = session.sandbox.getSandboxId();
        if (sandboxId == null) {
            return null;
        }
        try {
            ContainerModel info = sandboxService.getInfo(sandboxId);
            if (info != null && info.getMountDir() != null && !info.getMountDir().isBlank()) {
                return Path.of(info.getMountDir()).toAbsolutePath().normalize();
            }
        }
        catch (Exception ex) {
            log.debug("Failed to resolve mount dir of sandbox {}: {}", sandboxId, ex.getMessage());
        }
        return Path.of(properties.getMountDir()).toAbsolutePath().normalize().resolve(sandboxId);
    }

    private List<WorkspaceFile> listFiles(Session session) {
        Path dir = workspaceDir(session);
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> paths = Files.walk(dir, WORKSPACE_SCAN_DEPTH)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> !isIgnored(dir.relativize(path)))
                    .map(path -> toWorkspaceFile(dir, path))
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(WorkspaceFile::modifiedAt).reversed()
                            .thenComparing(WorkspaceFile::name))
                    .limit(MAX_WORKSPACE_FILES)
                    .toList();
        }
        catch (IOException | RuntimeException ex) {
            log.warn("Failed to list workspace files of {}: {}", session.id, ex.getMessage());
            return List.of();
        }
    }

    private static WorkspaceFile toWorkspaceFile(Path dir, Path file) {
        try {
            String name = dir.relativize(file).toString().replace('\\', '/');
            return new WorkspaceFile(name, Files.size(file), Files.getLastModifiedTime(file).toInstant());
        }
        catch (IOException ex) {
            return null;
        }
    }

    private static boolean isIgnored(Path relative) {
        for (Path segment : relative) {
            String name = segment.toString();
            if (name.startsWith(".") || IGNORED_DIRS.contains(name)) {
                return true;
            }
        }
        return false;
    }

    private void closeQuietly(Session session) {
        try {
            session.sandbox.close();
        }
        catch (Exception ex) {
            log.warn("Failed to close sandbox session {}: {}", session.id, ex.getMessage());
        }
    }

    private static String normalizeSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return "s-" + UUID.randomUUID().toString().substring(0, 8);
        }
        return sessionId.trim();
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    private static final class TurnControl {

        private final Thread thread;

        private final AtomicBoolean stopped = new AtomicBoolean();

        private TurnControl(Thread thread) {
            this.thread = thread;
        }

        private void stop() {
            stopped.set(true);
            thread.interrupt();
        }

        private boolean isStopped() {
            return stopped.get();
        }
    }

    private static final class Session {

        private final String id;

        private final BaseSandbox sandbox;

        private final ReactAgent agent;

        private final SandboxWorkerAgent worker;

        private final Instant createdAt = Instant.now();

        private final Object lock = new Object();

        private final Deque<Message> history = new ArrayDeque<>();

        /** Guards against two clients running turns on the same session. */
        private final AtomicBoolean busy = new AtomicBoolean(false);

        /** Compressed memory of messages that are no longer kept verbatim. */
        private volatile String summary = "";

        private volatile Instant lastUsedAt = Instant.now();

        private Session(String id, BaseSandbox sandbox, ReactAgent agent, SandboxWorkerAgent worker) {
            this.id = id;
            this.sandbox = sandbox;
            this.agent = agent;
            this.worker = worker;
        }

        private String sandboxId() {
            return sandbox.getSandboxId();
        }

        private SessionView toView(ContainerModel info) {
            return new SessionView(id, createdAt, lastUsedAt, sandbox.getSandboxId(),
                    info == null ? null : info.getContainerName(), info == null ? null : info.getBaseUrl(),
                    sandbox.getSandboxId() != null, history.size(), summary.length());
        }
    }
}
