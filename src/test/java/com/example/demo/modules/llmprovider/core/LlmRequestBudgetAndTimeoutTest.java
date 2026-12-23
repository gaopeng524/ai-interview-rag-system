package com.example.demo.modules.llmprovider.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("大模型网关单次请求调用次数上限与总超时测试")
class LlmRequestBudgetAndTimeoutTest {

    private LlmProviderRegistry stubRegistry(int maxFailoverAttempts, int timeoutSeconds) {
        LlmProviderProperties props = new LlmProviderProperties();
        props.setDefaultProvider("xiaomi");
        props.setMaxFailoverAttempts(maxFailoverAttempts);
        props.setRequestTimeoutSeconds(timeoutSeconds);

        LlmProviderProperties.ProviderConfig cfg = new LlmProviderProperties.ProviderConfig();
        cfg.setApiKey("sk-test");
        cfg.setBaseUrl("https://api.example.com");
        cfg.setModel("test-model");

        props.setProviders(Map.of(
                "xiaomi", cfg,
                "dashscope", cfg,
                "glm", cfg,
                "deepseek", cfg
        ));

        LlmProviderRegistry registry = spy(new LlmProviderRegistry(props, new ApiKeyPool(), null, null));
        ChatClient fakeClient = mock(ChatClient.class);
        doReturn(fakeClient).when(registry).getChatClient(anyString());
        return registry;
    }

    @Test
    @DisplayName("同步故障转移严格受 maxFailoverAttempts 次数上限约束")
    void syncFailoverCapsAttemptCount() {
        LlmProviderRegistry registry = stubRegistry(2, 10);
        AtomicInteger attempts = new AtomicInteger(0);

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                registry.executeWithFailover("xiaomi", client -> {
                    attempts.incrementAndGet();
                    throw new RuntimeException("upstream 503");
                }));

        assertEquals(2, attempts.get(), "4 个可用供应商在上限为 2 时最多只应尝试 2 次");
        assertTrue(ex.getMessage().contains("已尝试 2 次"));
    }

    @Test
    @DisplayName("同步调用超过整轮总超时上限时立刻中断，不再继续切备用模型")
    void syncFailoverStopsImmediatelyWhenTotalTimeoutExceeded() {
        LlmProviderRegistry registry = stubRegistry(4, 1);
        AtomicInteger attempts = new AtomicInteger(0);

        long start = System.currentTimeMillis();
        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                registry.executeWithFailover("xiaomi", client -> {
                    attempts.incrementAndGet();
                    try {
                        Thread.sleep(5_000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return "never";
                }, 4, Duration.ofMillis(150)));
        long elapsed = System.currentTimeMillis() - start;

        assertEquals(1, attempts.get(), "总超时耗尽后不应再切下一个供应商");
        assertTrue(ex.getMessage().contains("超过总超时上限"), ex.getMessage());
        assertTrue(elapsed < 1500, "应在总超时附近立即返回，实际 " + elapsed + "ms");
    }

    @Test
    @DisplayName("流式故障转移在首包输出后禁止切换备用模型，避免半截拼接全文")
    void streamFailoverDoesNotSwitchAfterFirstChunk() {
        LlmProviderRegistry registry = stubRegistry(3, 5);
        AtomicInteger attempts = new AtomicInteger(0);

        Flux<String> flux = registry.executeStreamWithFailover("xiaomi", client -> {
            int n = attempts.incrementAndGet();
            if (n == 1) {
                return Flux.concat(Flux.just("前半句"), Flux.error(new RuntimeException("mid-stream disconnect")));
            }
            return Flux.just("备用模型全文");
        }, 3, Duration.ofSeconds(5));

        assertThrows(RuntimeException.class, () -> flux.collectList().block());
        assertEquals(1, attempts.get(), "已吐出首包后绝不能切备用模型重发");
    }

    @Test
    @DisplayName("withTotalTimeout 对持续慢滴水的流强制执行绝对墙钟总超时")
    void withTotalTimeoutStopsSlowTrickleStream() {
        Flux<String> trickle = Flux.interval(Duration.ofMillis(40)).map(i -> "chunk-" + i);
        Flux<String> guarded = LlmProviderRegistry.withTotalTimeout(trickle, Duration.ofMillis(140));

        long start = System.currentTimeMillis();
        Throwable thrown = assertThrows(Throwable.class, () -> guarded.collectList().block());
        long elapsed = System.currentTimeMillis() - start;

        boolean hasTimeout = (thrown instanceof TimeoutException) || (thrown.getCause() instanceof TimeoutException);
        assertTrue(hasTimeout, "应抛出 TimeoutException，实际为: " + thrown);
        assertTrue(elapsed < 1500, "慢滴水流应在总超时处强制中断，实际 " + elapsed + "ms");
    }
}
