package com.example.sandbox.agent;

import java.time.Instant;

/**
 * One regular file inside the session workspace (the host side of the
 * container's {@code /workspace}).
 *
 * @param name relative path with {@code /} separators
 * @param size file size in bytes
 * @param modifiedAt last modified timestamp
 */
public record WorkspaceFile(String name, long size, Instant modifiedAt) {
}
