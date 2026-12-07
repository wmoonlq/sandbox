package com.example.sandbox.agent;

import java.time.Instant;

/**
 * Lightweight, API friendly view of a live agent session.
 */
public record SessionView(
        String sessionId,
        Instant createdAt,
        Instant lastUsedAt,
        String sandboxId,
        String containerName,
        String sandboxBaseUrl,
        boolean containerReady,
        int historyMessages,
        int memorySummaryChars) {
}
