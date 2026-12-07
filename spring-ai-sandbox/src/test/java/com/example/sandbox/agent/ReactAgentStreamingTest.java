package com.example.sandbox.agent;

import java.util.ArrayList;
import java.util.List;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.streaming.OutputType;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link ReactAgent#stream} really emits token level
 * {@code AGENT_MODEL_STREAMING} chunks, which is what the SSE endpoint relies
 * on. Uses a fake model so no network or sandbox is involved.
 */
class ReactAgentStreamingTest {

    @Test
    void streamEmitsTokenChunks() throws Exception {
        ReactAgent agent = ReactAgent.builder()
                .name("stream-test-agent")
                .instruction("你是一个测试助手。")
                .model(new FakeChatModel())
                .build();

        List<String> chunks = new ArrayList<>();
        boolean sawFinished = false;
        for (NodeOutput output : agent.stream(new UserMessage("你好")).toIterable()) {
            if (output instanceof StreamingOutput<?> streaming) {
                if (streaming.getOutputType() == OutputType.AGENT_MODEL_STREAMING) {
                    chunks.add(String.valueOf(streaming.chunk()));
                }
                else if (streaming.getOutputType() == OutputType.AGENT_MODEL_FINISHED) {
                    sawFinished = true;
                }
            }
        }

        assertEquals(List.of("你", "好", "！"), chunks);
        assertTrue(sawFinished, "the agent should emit AGENT_MODEL_FINISHED after streaming");
    }

    /** Streams three text deltas, like an OpenAI compatible token stream. */
    private static final class FakeChatModel implements ChatModel {

        @Override
        public ChatResponse call(Prompt prompt) {
            return new ChatResponse(List.of(new Generation(new AssistantMessage("你好！"))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.just("你", "好", "！")
                    .map(text -> new ChatResponse(List.of(new Generation(new AssistantMessage(text)))));
        }
    }
}
