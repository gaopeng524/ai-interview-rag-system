package com.example.demo.modules.chat.service;

import com.example.demo.modules.llmprovider.core.LlmProviderProperties.ProviderConfig;
import com.example.demo.modules.llmprovider.core.LlmProviderRegistry;
import com.openai.client.OpenAIClient;
import com.openai.core.http.StreamResponse;
import com.openai.models.chat.completions.ChatCompletionChunk;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.services.blocking.ChatService;
import com.openai.services.blocking.chat.ChatCompletionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallbackProvider;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@DisplayName("流式对话总超时与断连关闭上游流测试")
class ChatResilienceServiceTimeoutTest {

    @Test
    @DisplayName("流式对话超过整轮总超时后自动关闭底层 StreamResponse 并返回超时提示")
    void closesUpstreamStreamOnTotalTimeout() throws Exception {
        LlmProviderRegistry registry = mock(LlmProviderRegistry.class);
        ProviderConfig cfg = new ProviderConfig();
        cfg.setModel("test-model");
        when(registry.getDefaultProviderConfig()).thenReturn(cfg);

        OpenAIClient openAi = mock(OpenAIClient.class);
        ChatService chatSvc = mock(ChatService.class);
        ChatCompletionService completions = mock(ChatCompletionService.class);
        when(registry.getDefaultOpenAiClient()).thenReturn(openAi);
        when(openAi.chat()).thenReturn(chatSvc);
        when(chatSvc.completions()).thenReturn(completions);

        AtomicBoolean streamClosed = new AtomicBoolean(false);
        CountDownLatch closedLatch = new CountDownLatch(1);

        @SuppressWarnings("unchecked")
        StreamResponse<ChatCompletionChunk> slowResp = mock(StreamResponse.class);
        doAnswer(inv -> {
            streamClosed.set(true);
            closedLatch.countDown();
            return null;
        }).when(slowResp).close();

        // 模拟上游阻塞迟迟不吐首包
        when(slowResp.stream()).thenAnswer(inv -> Stream.generate(() -> {
            try {
                Thread.sleep(5_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return mock(ChatCompletionChunk.class);
        }));
        when(completions.createStreaming(any(ChatCompletionCreateParams.class))).thenReturn(slowResp);

        ChatResilienceService service = new ChatResilienceService(
                registry, ToolCallbackProvider.from(), 3, 50L, Duration.ofMillis(180));

        long start = System.currentTimeMillis();
        List<String> out = service.streamChat("s1", "hello", List.of()).collectList().block(Duration.ofSeconds(3));
        long elapsed = System.currentTimeMillis() - start;

        assertNotNull(out);
        assertEquals(1, out.size());
        assertTrue(out.get(0).contains("总超时上限"), "应返回超时提示，实际: " + out.get(0));
        assertTrue(elapsed < 1500, "应在总超时附近快速返回，实际耗时 " + elapsed + "ms");
        assertTrue(closedLatch.await(2, TimeUnit.SECONDS) && streamClosed.get(), "超时取消时应关闭底层 StreamResponse");
    }
}
