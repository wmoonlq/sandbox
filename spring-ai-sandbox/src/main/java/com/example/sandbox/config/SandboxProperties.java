package com.example.sandbox.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Sandbox / agent settings.
 *
 * <p>
 * The Docker endpoint must be reachable from the JVM process: the sandbox module
 * talks to the Docker daemon with docker-java over plain TCP, so Docker Desktop
 * needs "Expose daemon on tcp://localhost:2375 without TLS" enabled, or a TCP
 * socket proxy in front of the Docker socket.</p>
 */
@ConfigurationProperties(prefix = "app.sandbox")
public class SandboxProperties {

    /** Logical user id used to isolate sandboxes (one sandbox per user + session). */
    private String userId = "local-user";

    /**
     * Docker endpoint used by docker-java. Supports npipe://, unix:// and tcp://.
     * Leave empty to auto detect (npipe on Windows, unix socket on Linux).
     */
    private String dockerUri = "";

    /** Prefix of sandbox containers created on the Docker host. */
    private String containerPrefix = "spring-ai-sandbox-";

    /** Host directory (relative to the working dir) mounted into /workspace. */
    private String mountDir = "sessions_mount_dir";

    /** First host port that can be allocated for a sandbox container. */
    private int portRangeStart = 49152;

    /** Last host port that can be allocated for a sandbox container. */
    private int portRangeEnd = 59152;

    /** Maximum number of concurrently alive sandboxes (sessions). */
    private int maxSessions = 4;

    /** Idle time after which a sandbox is stopped and removed. */
    private Duration sessionTtl = Duration.ofMinutes(30);

    /** Number of chat messages kept as conversation memory per session. */
    private int maxHistoryMessages = 20;

    /** Whether older conversation history is summarized instead of silently dropped. */
    private boolean memoryCompressionEnabled = true;

    /** History size that triggers memory compression. */
    private int compressionTriggerMessages = 24;

    /** Number of recent messages kept verbatim after compression. */
    private int keepRecentMessages = 6;

    /** Upper bound of the generated memory summary, in characters. */
    private int summaryMaxChars = 600;

    /**
     * Extra host directories mounted into the sandbox container.
     * mode=ro uses a read-only bind; mode=rw uses a read-write bind.
     */
    private List<Mount> extraMounts = new ArrayList<>();

    public List<Mount> getExtraMounts() {
        return extraMounts;
    }

    public void setExtraMounts(List<Mount> extraMounts) {
        this.extraMounts = extraMounts;
    }

    public static class Mount {

        /** Host path, e.g. {@code E:/AICoding}. */
        private String host;

        /** Absolute path inside the container, e.g. {@code /host/AICoding}. */
        private String container;

        /** {@code ro} (default) or {@code rw}. */
        private String mode = "ro";

        public String getHost() {
            return host;
        }

        public void setHost(String host) {
            this.host = host;
        }

        public String getContainer() {
            return container;
        }

        public void setContainer(String container) {
            this.container = container;
        }

        public String getMode() {
            return mode;
        }

        public void setMode(String mode) {
            this.mode = mode;
        }
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getDockerUri() {
        return dockerUri;
    }

    public void setDockerUri(String dockerUri) {
        this.dockerUri = dockerUri;
    }

    public String getContainerPrefix() {
        return containerPrefix;
    }

    public void setContainerPrefix(String containerPrefix) {
        this.containerPrefix = containerPrefix;
    }

    public String getMountDir() {
        return mountDir;
    }

    public void setMountDir(String mountDir) {
        this.mountDir = mountDir;
    }

    public int getPortRangeStart() {
        return portRangeStart;
    }

    public void setPortRangeStart(int portRangeStart) {
        this.portRangeStart = portRangeStart;
    }

    public int getPortRangeEnd() {
        return portRangeEnd;
    }

    public void setPortRangeEnd(int portRangeEnd) {
        this.portRangeEnd = portRangeEnd;
    }

    public int getMaxSessions() {
        return maxSessions;
    }

    public void setMaxSessions(int maxSessions) {
        this.maxSessions = maxSessions;
    }

    public Duration getSessionTtl() {
        return sessionTtl;
    }

    public void setSessionTtl(Duration sessionTtl) {
        this.sessionTtl = sessionTtl;
    }

    public int getMaxHistoryMessages() {
        return maxHistoryMessages;
    }

    public void setMaxHistoryMessages(int maxHistoryMessages) {
        this.maxHistoryMessages = maxHistoryMessages;
    }

    public boolean isMemoryCompressionEnabled() {
        return memoryCompressionEnabled;
    }

    public void setMemoryCompressionEnabled(boolean memoryCompressionEnabled) {
        this.memoryCompressionEnabled = memoryCompressionEnabled;
    }

    public int getCompressionTriggerMessages() {
        return compressionTriggerMessages;
    }

    public void setCompressionTriggerMessages(int compressionTriggerMessages) {
        this.compressionTriggerMessages = compressionTriggerMessages;
    }

    public int getKeepRecentMessages() {
        return keepRecentMessages;
    }

    public void setKeepRecentMessages(int keepRecentMessages) {
        this.keepRecentMessages = keepRecentMessages;
    }

    public int getSummaryMaxChars() {
        return summaryMaxChars;
    }

    public void setSummaryMaxChars(int summaryMaxChars) {
        this.summaryMaxChars = summaryMaxChars;
    }

    /** Host-side shell tool settings (runs on the Windows host, not in the sandbox). */
    private HostShell hostShell = new HostShell();

    public HostShell getHostShell() {
        return hostShell;
    }

    public void setHostShell(HostShell hostShell) {
        this.hostShell = hostShell;
    }

    public static class HostShell {

        /** Whether the host_shell tool is exposed to the agent. */
        private boolean enabled = true;

        /** Working directory for host commands; empty = current JVM directory. */
        private String workingDir = "";

        /** Default command timeout in seconds. */
        private int timeoutSeconds = 60;

        /** Maximum characters of command output returned to the model. */
        private int maxOutputChars = 20000;

        /** Allow commands that match the destructive-pattern blocklist. */
        private boolean allowDestructive = false;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getWorkingDir() {
            return workingDir;
        }

        public void setWorkingDir(String workingDir) {
            this.workingDir = workingDir;
        }

        public int getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public void setTimeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }

        public int getMaxOutputChars() {
            return maxOutputChars;
        }

        public void setMaxOutputChars(int maxOutputChars) {
            this.maxOutputChars = maxOutputChars;
        }

        public boolean isAllowDestructive() {
            return allowDestructive;
        }

        public void setAllowDestructive(boolean allowDestructive) {
            this.allowDestructive = allowDestructive;
        }
    }
}
