package com.example.sandbox.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import com.example.sandbox.agent.SandboxWorkerAgent;

/**
 * Tool exposed to the main agent: delegates a task to the sandbox sub-agent.
 */
public class SandboxTaskTool {

    private final SandboxWorkerAgent worker;

    public SandboxTaskTool(SandboxWorkerAgent worker) {
        this.worker = worker;
    }

    @Tool(name = "sandbox_task", description = "Delegate a task to the sandbox execution sub-agent. "
            + "Use it for any Python / Shell / code execution or file work inside the sandbox /workspace. "
            + "The sub-agent runs the task in the container and returns the result.")
    public String run(@ToolParam(description = "Task for the sandbox sub-agent") String task) {
        if (task == null || task.isBlank()) {
            return "Error: task is empty";
        }
        return worker.run(task);
    }
}
