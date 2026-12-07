package com.example.sandbox.web;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executor;

import com.example.sandbox.agent.ChatResult;
import com.example.sandbox.agent.ChatStoppedException;
import com.example.sandbox.agent.ChatStreamHandler;
import com.example.sandbox.agent.SandboxAgentService;
import com.example.sandbox.agent.WorkspaceFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Runs one blocking agent turn on a worker thread and forwards its callbacks
 * as Server-Sent Events through a Spring MVC {@link SseEmitter}.
 */
@Component
public class ChatSseStreamer {

    private static final Logger log = LoggerFactory.getLogger(ChatSseStreamer.class);

    /** Long turns may include the first sandbox image pull. */
    private static final long TIMEOUT_MS = Duration.ofMinutes(30).toMillis();

    private final SandboxAgentService agentService;

    private final Executor executor;

    public ChatSseStreamer(SandboxAgentService agentService,
            @Qualifier("chatStreamExecutor") Executor executor) {
        this.agentService = agentService;
        this.executor = executor;
    }

    /**
     * Start streaming a chat turn and return the emitter to Spring MVC.
     * Validation happens on the request thread so bad requests still get a 400.
     */
    public SseEmitter stream(String sessionId, String message) {
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message 不能为空");
        }

        SseEmitter emitter = new SseEmitter(TIMEOUT_MS);
        SseChatHandler handler = new SseChatHandler(emitter);
        emitter.onTimeout(handler::close);
        emitter.onError(error -> handler.close());
        emitter.onCompletion(handler::close);

        executor.execute(() -> runTurn(sessionId, message, handler, emitter));
        return emitter;
    }

    private void runTurn(String sessionId, String message, SseChatHandler handler, SseEmitter emitter) {
        try {
            agentService.streamChat(sessionId, message, handler);
        }
        catch (StreamClosedException ex) {
            // The browser disconnected; the turn was already abandoned.
        }
        catch (ChatStoppedException ex) {
            log.info("Chat turn stopped by user: {}", ex.getSessionId());
            try {
                if (handler.isOpen()) {
                    handler.onStopped(ex.getSessionId());
                }
            }
            catch (StreamClosedException ignored) {
                // client disconnected while the stop event was being sent
            }
        }
        catch (RuntimeException ex) {
            log.warn("Streaming chat failed: {}", ex.getMessage());
            try {
                if (handler.isOpen()) {
                    handler.onError(ex);
                }
            }
            catch (StreamClosedException ignored) {
                // client disconnected while the error was being reported
            }
        }
        finally {
            emitter.complete();
        }
    }

    /** Thrown when the SSE connection is gone and the turn should stop. */
    private static final class StreamClosedException extends RuntimeException {

        private StreamClosedException() {
            super("SSE 连接已断开", null, false, false);
        }
    }

    /** Translates {@link ChatStreamHandler} callbacks into named SSE events. */
    private final class SseChatHandler implements ChatStreamHandler {

        private final SseEmitter emitter;

        private volatile boolean open = true;

        private volatile String sessionId;

        private SseChatHandler(SseEmitter emitter) {
            this.emitter = emitter;
        }

        @Override
        public void onSession(String sessionId) {
            this.sessionId = sessionId;
            send("session", new ChatStreamEvent.Session(sessionId));
        }

        @Override
        public void onDelta(String text) {
            send("delta", new ChatStreamEvent.Delta(text));
        }

        @Override
        public void onToolCall(String toolName) {
            send("toolcall", new ChatStreamEvent.ToolCall(toolName));
        }

        @Override
        public void onToolResult(String toolName, String preview) {
            send("tool", new ChatStreamEvent.ToolResult(toolName, preview));
        }

        @Override
        public void onDone(ChatResult result, List<WorkspaceFile> files) {
            send("done", new ChatStreamEvent.Done(result.sessionId(), result.answer(), result.elapsedMs(),
                    result.sandboxId(), files));
        }

        private boolean isOpen() {
            return open;
        }

        private void onError(Throwable ex) {
            send("error", new ChatStreamEvent.Error("智能体执行失败", rootMessage(ex)));
        }

        private void onStopped(String sessionId) {
            send("stopped", new ChatStreamEvent.Stopped(sessionId));
        }

        private void close() {
            open = false;
            if (sessionId != null) {
                agentService.stop(sessionId);
            }
        }

        private void send(String event, Object data) {
            if (!open) {
                throw new StreamClosedException();
            }
            try {
                emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
            }
            catch (IOException | IllegalStateException ex) {
                open = false;
                throw new StreamClosedException();
            }
        }

        private static String rootMessage(Throwable throwable) {
            Throwable current = throwable;
            while (current.getCause() != null) {
                current = current.getCause();
            }
            return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
        }
    }
}
