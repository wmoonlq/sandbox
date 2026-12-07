package com.example.sandbox.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

import com.example.sandbox.agent.ChatResult;
import com.example.sandbox.agent.SandboxAgentService;
import com.example.sandbox.agent.SessionView;
import com.example.sandbox.agent.WorkspaceFile;
import com.example.sandbox.config.DockerEndpointStarter;
import com.example.sandbox.config.SandboxProperties;
import io.agentscope.runtime.sandbox.manager.model.container.ContainerModel;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api")
public class SandboxController {

    /** Image used by the base sandbox in AgentScope Runtime (fixed by the library). */
    static final String SANDBOX_IMAGE = "agentscope-registry.ap-southeast-1.cr.aliyuncs.com/agentscope/runtime-sandbox-base:latest";

    private final SandboxAgentService agentService;

    private final SandboxProperties properties;

    private final DockerEndpointStarter dockerEndpoint;

    private final ChatSseStreamer chatSseStreamer;

    private final String model;

    public SandboxController(SandboxAgentService agentService, SandboxProperties properties,
            DockerEndpointStarter dockerEndpoint, ChatSseStreamer chatSseStreamer,
            @Value("${spring.ai.deepseek.chat.options.model:deepseek-chat}") String model) {
        this.agentService = agentService;
        this.properties = properties;
        this.dockerEndpoint = dockerEndpoint;
        this.chatSseStreamer = chatSseStreamer;
        this.model = model;
    }

    @PostMapping("/chat")
    public ChatResponse chat(@RequestBody ChatRequest request) {
        ChatResult result = agentService.chat(request.sessionId(), request.message());
        return new ChatResponse(result.sessionId(), result.answer(), result.elapsedMs(), result.sandboxId());
    }

    /**
     * Same turn as {@link #chat}, but streamed as Server-Sent Events:
     * {@code session}, {@code delta}, {@code toolcall}, {@code tool}, {@code done}
     * and {@code error}.
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody ChatRequest request) {
        return chatSseStreamer.stream(request.sessionId(), request.message());
    }

    /**
     * Direct access to the sandbox sub-agent: runs the task in the container
     * without going through the main scheduling agent.
     */
    @PostMapping("/sandbox/chat")
    public ChatResponse sandboxChat(@RequestBody ChatRequest request) {
        ChatResult result = agentService.sandboxChat(request.sessionId(), request.message());
        return new ChatResponse(result.sessionId(), result.answer(), result.elapsedMs(), result.sandboxId());
    }

    @PostMapping("/sessions/{sessionId}/warmup")
    public WarmupResponse warmup(@PathVariable String sessionId) {
        ContainerModel info = agentService.warmup(sessionId);
        return new WarmupResponse(sessionId, info.getContainerId(), info.getContainerName(), info.getBaseUrl(),
                info.getPorts(), info.getMountDir());
    }

    @GetMapping("/sessions")
    public List<SessionView> sessions() {
        return agentService.listSessions();
    }

    /** Files the agent created in {@code /workspace} during this session. */
    @GetMapping("/sessions/{sessionId}/files")
    public List<WorkspaceFile> files(@PathVariable String sessionId) {
        return agentService.listWorkspaceFiles(sessionId);
    }

    /** Raw bytes of one workspace file (used by the page preview / "运行" feature). */
    @GetMapping("/sessions/{sessionId}/raw")
    public ResponseEntity<Resource> raw(@PathVariable String sessionId, @RequestParam("path") String path) {
        Path file = agentService.resolveWorkspaceFile(sessionId, path).orElse(null);
        if (file == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok()
                .contentType(mediaType(file))
                .cacheControl(CacheControl.noStore())
                .header("Content-Disposition", "inline")
                .body(new FileSystemResource(file));
    }

    @PostMapping("/sessions/{sessionId}/stop")
    public StopResponse stop(@PathVariable String sessionId) {
        boolean stopped = agentService.stop(sessionId);
        return new StopResponse(sessionId, stopped);
    }

    @DeleteMapping("/sessions/{sessionId}")
    public DeleteResponse deleteSession(@PathVariable String sessionId) {
        boolean removed = agentService.close(sessionId);
        return new DeleteResponse(sessionId, removed);
    }

    @GetMapping("/status")
    public StatusResponse status() {
        boolean connected = dockerEndpoint.isConnected();
        String hint = connected ? "Docker daemon connected"
                : "Docker daemon not reachable at " + dockerEndpoint.getDockerUri()
                        + " - start Docker Desktop, or set app.sandbox.docker-uri to a reachable daemon";
        return new StatusResponse(model, dockerEndpoint.getDockerUri(), connected, SANDBOX_IMAGE,
                properties.getMaxSessions(), properties.getSessionTtl(), agentService.listSessions(), hint);
    }

    private static MediaType mediaType(Path file) {
        try {
            String probed = Files.probeContentType(file);
            if (probed != null) {
                MediaType type = MediaType.parseMediaType(probed);
                return isTextLike(type) ? new MediaType(type, StandardCharsets.UTF_8) : type;
            }
        }
        catch (IOException | RuntimeException ignored) {
            // fall back to the extension based mapping below
        }
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".html") || name.endsWith(".htm")) {
            return new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8);
        }
        if (name.endsWith(".css")) {
            return new MediaType("text", "css", StandardCharsets.UTF_8);
        }
        if (name.endsWith(".js") || name.endsWith(".mjs")) {
            return new MediaType("text", "javascript", StandardCharsets.UTF_8);
        }
        if (name.endsWith(".json")) {
            return new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8);
        }
        if (name.endsWith(".svg")) {
            return new MediaType("image", "svg+xml", StandardCharsets.UTF_8);
        }
        if (name.endsWith(".md") || name.endsWith(".txt") || name.endsWith(".csv") || name.endsWith(".log")) {
            return new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8);
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    private static boolean isTextLike(MediaType type) {
        String subtype = type.getSubtype().toLowerCase(Locale.ROOT);
        return "text".equalsIgnoreCase(type.getType())
                || subtype.contains("json")
                || subtype.contains("javascript")
                || subtype.contains("xml")
                || subtype.contains("svg");
    }

    public record WarmupResponse(String sessionId, String containerId, String containerName, String baseUrl,
            String[] ports, String mountDir) {
    }

    public record DeleteResponse(String sessionId, boolean removed) {
    }

    public record StopResponse(String sessionId, boolean stopped) {
    }

    public record StatusResponse(String model, String dockerUri, boolean dockerConnected, String sandboxImage,
            int maxSessions, Duration sessionTtl, List<SessionView> sessions, String hint) {
    }
}
