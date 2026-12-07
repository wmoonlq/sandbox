package com.example.sandbox.agent;

/**
 * Raised when a second chat turn is started on a session that is already
 * running another turn (for example from two browser tabs).
 */
public class SessionBusyException extends RuntimeException {

    private final String sessionId;

    public SessionBusyException(String sessionId) {
        super("会话正在执行另一条消息", null, false, false);
        this.sessionId = sessionId;
    }

    public String getSessionId() {
        return sessionId;
    }
}
