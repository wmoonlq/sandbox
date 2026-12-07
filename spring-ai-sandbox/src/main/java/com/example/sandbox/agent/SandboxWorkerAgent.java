package com.example.sandbox.agent;

import java.util.List;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.sandbox.ToolkitInit;
import io.agentscope.runtime.sandbox.box.BaseSandbox;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;

/**
 * Dedicated sub-agent that only operates the Docker sandbox.
 *
 * <p>
 * It has exactly two tools (Python / Shell inside the container), its own
 * focused instruction and no access to the host, MCP files or host_shell. The
 * main agent delegates work to it through the {@code sandbox_task} tool.
 * </p>
 */
public class SandboxWorkerAgent {

    private static final String INSTRUCTION = """
            你是沙箱执行子 agent，只负责在 Docker 沙箱的 /workspace 中执行 Python / Shell 任务。

            工作方式：
            - 收到任务后直接执行，必要时分多步验证；Python 与 Shell 命令都以 /workspace 为当前目录。
            - 返回结果时给出关键 stdout/stderr、退出码、生成或修改的文件路径；不要寒暄，不要重复任务原文。
            - 工具报错时先分析原因并尝试修正；确实无法完成时如实说明。
            - 不要尝试访问宿主机、沙箱外资源或网络；你只能操作容器内的 /workspace。
            """;

    private final ReactAgent agent;

    public SandboxWorkerAgent(BaseSandbox sandbox, ChatModel chatModel, String extraMountsHint) {
        String instruction = INSTRUCTION;
        if (extraMountsHint != null && !extraMountsHint.isBlank()) {
            instruction += """

                    额外挂载（宿主机目录映射到容器内，标注 ro 为只读、rw 为可写）：
                    """ + extraMountsHint + """
                    需要访问宿主机其他目录时，优先使用这些挂载；不要访问未挂载的路径。
                    """;
        }
        List<ToolCallback> tools = List.of(
                ToolkitInit.RunPythonCodeTool(sandbox),
                ToolkitInit.RunShellCommandTool(sandbox));
        this.agent = ReactAgent.builder()
                .name("sandbox-worker")
                .description("在 Docker 沙箱容器中执行 Python / Shell 任务")
                .instruction(instruction)
                .model(chatModel)
                .tools(tools)
                .build();
    }

    /** Run one task in the sandbox and return the sub-agent's final answer. */
    public String run(String task) {
        try {
            AssistantMessage answer = agent.call(List.of(new UserMessage(task)));
            return answer == null || answer.getText() == null ? "" : answer.getText();
        }
        catch (Exception ex) {
            throw new IllegalStateException("沙箱执行失败: " + ex.getMessage(), ex);
        }
    }
}
