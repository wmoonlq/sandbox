package com.example.sandbox.tools;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.example.sandbox.config.SandboxProperties;

class HostShellToolsTest {

    private HostShellTools tools() {
        SandboxProperties.HostShell config = new SandboxProperties.HostShell();
        config.setWorkingDir("E:/AICoding");
        config.setTimeoutSeconds(15);
        config.setMaxOutputChars(5000);
        return new HostShellTools(config);
    }

    @Test
    void blocksFormatCommand() {
        String result = tools().hostShell("format.com C:", null);
        assertTrue(result.startsWith("Refused"), result);
    }

    @Test
    void doesNotBlockDockerFormatFlag() {
        String result = tools().hostShell("Write-Output 'docker ps --format {{.Names}}'", null);
        assertFalse(result.contains("Refused"), result);
        assertTrue(result.contains("docker ps --format"), result);
    }

    @Test
    void doubleQuotedDockerFormatIsPassedThrough() {
        String result = tools().hostShell("docker ps --format \"{{.Names}}\"", null);
        assertFalse(result.contains("Refused"), result);
        assertFalse(result.contains("-inputFormat"), result);
        assertTrue(result.contains("exit="), result);
    }

    @Test
    void outputHasNoClixmlProgressNoise() {
        String result = tools().hostShell("Write-Output NOISE-CHECK", null);
        assertFalse(result.contains("CLIXML"), result);
        assertTrue(result.contains("NOISE-CHECK"), result);
    }

    @Test
    void runsSimpleCommand() {
        String result = tools().hostShell("Write-Output HOST-TEST-OK", null);
        assertTrue(result.contains("HOST-TEST-OK"), result);
        assertTrue(result.contains("exit=0"), result);
    }
}
