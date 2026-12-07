package com.example.sandbox.agent;

/**
 * Result of a single chat turn.
 *
 * @param sessionId session that handled the turn
 * @param answer model answer (may be empty when the model only called tools)
 * @param elapsedMs wall clock time of the agent run
 * @param sandboxId Docker container id, {@code null} when no container was created yet
 */
public record ChatResult(String sessionId, String answer, long elapsedMs, String sandboxId) {
}
