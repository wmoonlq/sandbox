package com.example.sandbox.web;

import java.util.List;

import com.example.sandbox.agent.WorkspaceFile;

/**
 * Payloads of the Server-Sent Events emitted by {@link ChatSseStreamer}.
 */
public final class ChatStreamEvent {

    private ChatStreamEvent() {
    }

    public record Session(String sessionId) {
    }

    public record Delta(String text) {
    }

    public record ToolCall(String name) {
    }

    public record ToolResult(String name, String preview) {
    }

    public record Done(String sessionId, String answer, long elapsedMs, String sandboxId,
            List<WorkspaceFile> files) {
    }

    public record Stopped(String sessionId) {
    }

    public record Error(String error, String detail) {
    }
}
