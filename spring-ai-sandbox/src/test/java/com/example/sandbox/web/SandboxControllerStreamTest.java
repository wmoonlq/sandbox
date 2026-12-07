package com.example.sandbox.web;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.example.sandbox.agent.ChatResult;
import com.example.sandbox.agent.ChatStreamHandler;
import com.example.sandbox.agent.SandboxAgentService;
import com.example.sandbox.agent.WorkspaceFile;
import com.example.sandbox.config.DockerEndpointStarter;
import com.example.sandbox.config.SandboxProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web layer tests for the SSE chat endpoint and the workspace preview
 * endpoint. The agent service is mocked, so Docker and DeepSeek are not needed.
 */
class SandboxControllerStreamTest {

    private final SandboxAgentService agentService = mock(SandboxAgentService.class);

    private final DockerEndpointStarter dockerEndpoint = mock(DockerEndpointStarter.class);

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ChatSseStreamer streamer = new ChatSseStreamer(agentService, new SyncTaskExecutor());
        SandboxController controller = new SandboxController(agentService, new SandboxProperties(), dockerEndpoint,
                streamer, "test-model");
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test
    void streamChatWritesSseFrames() throws Exception {
        doAnswer(invocation -> {
            ChatStreamHandler handler = invocation.getArgument(2);
            handler.onSession("s-1");
            handler.onDelta("你");
            handler.onDelta("好");
            handler.onToolCall("run_python_code");
            handler.onToolResult("run_python_code", "ok");
            handler.onDone(new ChatResult("s-1", "你好", 120, "abc"), List.of(
                    new WorkspaceFile("index.html", 1947L, Instant.parse("2026-01-01T00:00:00Z"))));
            return null;
        }).when(agentService).streamChat(eq("s-1"), eq("hi"), any(ChatStreamHandler.class));

        MvcResult result = mvc.perform(post("/api/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{\"sessionId\":\"s-1\",\"message\":\"hi\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mvc.perform(asyncDispatch(result))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("event:session")))
                .andExpect(content().string(containsString("event:delta")))
                .andExpect(content().string(containsString("event:toolcall")))
                .andExpect(content().string(containsString("event:tool")))
                .andExpect(content().string(containsString("event:done")))
                .andExpect(content().string(containsString("\"files\":[{\"name\":\"index.html\"")));
    }

    @Test
    void rawServesWorkspaceFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("index.html");
        Files.writeString(file, "<h1>hi</h1>");
        when(agentService.resolveWorkspaceFile("s-1", "index.html")).thenReturn(Optional.of(file));

        mvc.perform(get("/api/sessions/s-1/raw").param("path", "index.html"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("<h1>hi</h1>")));
    }

    @Test
    void rawReturns404ForUnknownFile() throws Exception {
        when(agentService.resolveWorkspaceFile("s-1", "missing.html")).thenReturn(Optional.empty());

        mvc.perform(get("/api/sessions/s-1/raw").param("path", "missing.html"))
                .andExpect(status().isNotFound());
    }
}
