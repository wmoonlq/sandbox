package com.example.sandbox.agent;

/**
 * Raised when the user stops a running chat turn via
 * {@code POST /api/sessions/{id}/stop}.
 */
public class ChatStoppedException extends RuntimeException {

    private final String sessionId;

    public ChatStoppedException(String sessionId) {
        super("对话已停止", null, false, false);
        this.sessionId = sessionId;
    }

    public String getSessionId() {
        return sessionId;
    }
}
