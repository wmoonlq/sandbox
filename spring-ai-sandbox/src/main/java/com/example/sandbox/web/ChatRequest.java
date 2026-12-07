package com.example.sandbox.web;

/**
 * Chat request payload.
 *
 * @param sessionId optional; a new session is created when blank
 * @param message user message
 */
public record ChatRequest(String sessionId, String message) {
}
