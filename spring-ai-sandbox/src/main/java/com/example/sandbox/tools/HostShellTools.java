package com.example.sandbox.tools;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import com.example.sandbox.config.SandboxProperties;

/**
 * Host-side shell tool: runs commands on the Windows host (not inside the
 * sandbox container), similar to a coding agent's terminal tool.
 *
 * <p>
 * Commands are executed with PowerShell, the output is capped, and a small
 * set of catastrophic commands is refused unless {@code allow-destructive}
 * is enabled. There is no interactive approval prompt.
 * </p>
 */
public class HostShellTools {

    private static final Logger log = LoggerFactory.getLogger(HostShellTools.class);

    private static final List<Pattern> BLOCKED = List.of(
            Pattern.compile("(?im)(?:^|[;&|]\\s*)format(?:\\.com)?(?=\\s|$)"),
            Pattern.compile("(?i)\\bdiskpart\\b"),
            Pattern.compile("(?i)\\b(shutdown|restart-computer|stop-computer)\\b"),
            Pattern.compile("(?i)\\bvssadmin\\s+delete\\s+shadows\\b"),
            Pattern.compile("(?i)\\bcipher\\s+/w\\b"),
            Pattern.compile("(?i)\\bwsl\\s+--unregister\\b"),
            Pattern.compile("(?i)\\brm\\s+-[a-z]*r[a-z]*f?\\s+/(\\s|$)"),
            Pattern.compile("(?i)\\b(rd|rmdir)\\s+/s.*\\b[a-z]:\\\\(\\s|$)"),
            Pattern.compile("(?i)\\bdel\\s+/[fsq].*\\b[a-z]:\\\\(\\s|$)"),
            Pattern.compile("(?i)\\bremove-item\\b.*-recurse.*\\b[a-z]:\\\\(\\s|$)"),
            Pattern.compile("(?i)\\bdocker\\s+(system|volume)\\s+prune\\b"),
            Pattern.compile("(?i)\\bdocker\\s+compose\\s+down\\b.*\\s-v\\b"),
            Pattern.compile("(?i)\\bgit\\s+clean\\s+-[a-z]*x"),
            Pattern.compile("(?i)\\bgit\\s+reset\\s+--hard\\b"));

    private final SandboxProperties.HostShell config;

    public HostShellTools(SandboxProperties.HostShell config) {
        this.config = config;
    }

    @Tool(name = "host_shell", description = "Execute a command on the Windows host with PowerShell. "
            + "Use this for host processes, Docker CLI, git, file writes or anything outside the sandbox. "
            + "The sandbox run_shell_command tool only runs inside the container. "
            + "Returns exit code and merged stdout/stderr.")
    public String hostShell(
            @ToolParam(description = "PowerShell command to execute on the host") String command,
            @ToolParam(description = "Timeout in seconds (optional)", required = false) Integer timeoutSeconds) {
        if (command == null || command.isBlank()) {
            return "Error: command is empty";
        }
        if (!config.isAllowDestructive()) {
            for (Pattern pattern : BLOCKED) {
                if (pattern.matcher(command).find()) {
                    return "Refused: command looks destructive (" + pattern.pattern()
                            + "). Set app.sandbox.host-shell.allow-destructive=true to allow it.";
                }
            }
        }

        int timeout = timeoutSeconds == null ? config.getTimeoutSeconds()
                : Math.max(1, Math.min(600, timeoutSeconds));
        int maxChars = Math.max(1000, config.getMaxOutputChars());
        Path dir = resolveWorkingDir();
        log.info("host_shell (cwd={}): {}", dir, truncate(command, 200));

        long started = System.currentTimeMillis();
        Process process;
        try {
            // -EncodedCommand avoids PowerShell 5.1 native-argument parsing bugs
            // (e.g. `docker ps --format "{{.Names}}"` turning into -inputFormat).
            String script = "$ProgressPreference='SilentlyContinue'\n" + command;
            String encoded = Base64.getEncoder()
                    .encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
            ProcessBuilder builder = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive",
                    "-EncodedCommand", encoded);
            builder.directory(dir.toFile());
            builder.redirectErrorStream(true);
            process = builder.start();
        }
        catch (Exception ex) {
            return "Error: failed to start host shell: " + ex.getMessage();
        }

        StringBuffer output = new StringBuffer();
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), Charset.defaultCharset()))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (output.length() < maxChars + 2000) {
                        output.append(line).append('\n');
                    }
                }
            }
            catch (Exception ex) {
                output.append("\n[reader error: ").append(ex.getMessage()).append(']');
            }
        }, "host-shell-reader");
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = process.waitFor(timeout, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(3, TimeUnit.SECONDS);
            }
            reader.join(2000);
        }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return "Error: interrupted while waiting for the command";
        }

        int exit = finished ? process.exitValue() : -1;
        String text = output.toString();
        if (text.length() > maxChars) {
            text = text.substring(0, maxChars) + "\n...[output truncated at " + maxChars + " chars]";
        }
        long elapsed = System.currentTimeMillis() - started;
        String header = "exit=" + exit + (finished ? "" : " (timeout after " + timeout + "s)")
                + " elapsed=" + elapsed + "ms";
        return header + "\n" + text;
    }

    private Path resolveWorkingDir() {
        String configured = config.getWorkingDir();
        if (configured != null && !configured.isBlank()) {
            try {
                Path path = Path.of(configured).toAbsolutePath().normalize();
                if (Files.isDirectory(path)) {
                    return path;
                }
            }
            catch (Exception ex) {
                log.warn("Invalid host-shell working dir '{}': {}", configured, ex.getMessage());
            }
        }
        return Path.of("").toAbsolutePath();
    }

    private static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }
}
