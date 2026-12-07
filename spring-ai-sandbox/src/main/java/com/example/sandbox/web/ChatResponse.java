package com.example.sandbox.web;

/**
 * Chat response payload.
 *
 * @param sessionId session used for this turn
 * @param answer model answer
 * @param elapsedMs agent run time in milliseconds
 * @param sandboxId sandbox container id, {@code null} when no tool has run yet
 */
public record ChatResponse(String sessionId, String answer, long elapsedMs, String sandboxId) {
}
