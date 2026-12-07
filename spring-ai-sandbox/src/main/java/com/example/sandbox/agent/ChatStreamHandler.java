package com.example.sandbox.agent;

import java.util.List;

/**
 * Callbacks used by {@link SandboxAgentService#streamChat} while one agent turn
 * is being streamed.
 *
 * <p>
 * Implementations may throw {@link RuntimeException}s to abort the turn (for
 * example when the SSE client has disconnected).
 * </p>
 */
public interface ChatStreamHandler {

    /** Called once the session has been resolved (before any model output). */
    default void onSession(String sessionId) {
    }

    /** A piece of assistant answer text (token or chunk). */
    default void onDelta(String text) {
    }

    /** The model decided to call a tool for the first time in this turn. */
    default void onToolCall(String toolName) {
    }

    /** A tool finished; {@code preview} is a truncated view of the raw result. */
    default void onToolResult(String toolName, String preview) {
    }

    /** The turn completed successfully. */
    default void onDone(ChatResult result, List<WorkspaceFile> files) {
    }
}
