package com.example.demo.common.tool;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("工具调用次数上限与超时硬护栏测试")
class ToolExecutionGuardTest {

    private static ToolCallback fakeTool(String name, java.util.function.Function<String, String> handler) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder()
                        .name(name)
                        .description("test tool")
                        .inputSchema("{}")
                        .build();
            }

            @Override
            public String call(String toolInput) {
                return handler.apply(toolInput);
            }
        };
    }

    @Test
    @DisplayName("单次请求超过工具调用次数上限时直接代码级拦截，不再执行真实工具")
    void enforcesMaxCallsPerRequest() {
        AtomicInteger realExecutions = new AtomicInteger(0);
        ToolCallback raw = fakeTool("getWeather", input -> "ok-" + realExecutions.incrementAndGet());
        GuardedToolCallbackProvider provider = new GuardedToolCallbackProvider(
                ToolCallbackProvider.from(raw), 3, Duration.ofSeconds(5));
        ToolCallback guarded = provider.getToolCallbacks()[0];

        try (ToolExecutionBudget.Scope ignored = ToolExecutionBudget.open(3, Duration.ofSeconds(5), Duration.ofSeconds(30))) {
            assertEquals("ok-1", guarded.call("{\"city\":\"成都\"}"));
            assertEquals("ok-2", guarded.call("{\"city\":\"上海\"}"));
            assertEquals("ok-3", guarded.call("{\"city\":\"北京\"}"));

            String blocked = guarded.call("{\"city\":\"深圳\"}");
            assertTrue(blocked.contains("系统熔断保护"), "第 4 次调用应被熔断拦截: " + blocked);
            assertEquals(3, realExecutions.get(), "真实工具最多只执行 3 次");
        }
        assertNull(ToolExecutionBudget.current(), "退出作用域后 ThreadLocal 应清理");
    }

    @Test
    @DisplayName("单次工具执行超时会立刻中止工作线程并返回降级文案")
    void enforcesPerCallTimeoutAndInterruptsSlowTool() {
        AtomicBoolean interrupted = new AtomicBoolean(false);
        ToolCallback slowTool = fakeTool("slowTool", input -> {
            try {
                Thread.sleep(5_000L);
                return "too-late";
            } catch (InterruptedException e) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
                return "interrupted";
            }
        });
        GuardedToolCallbackProvider provider = new GuardedToolCallbackProvider(
                ToolCallbackProvider.from(slowTool), 5, Duration.ofMillis(120));
        ToolCallback guarded = provider.getToolCallbacks()[0];

        long start = System.currentTimeMillis();
        String result;
        try (ToolExecutionBudget.Scope ignored = ToolExecutionBudget.open(5, Duration.ofMillis(120), Duration.ofSeconds(5))) {
            result = guarded.call("{}");
        }
        long elapsed = System.currentTimeMillis() - start;

        assertTrue(result.contains("工具超时"), "应返回工具超时提示: " + result);
        assertTrue(elapsed < 1500, "应在超时阈值附近快速返回，实际耗时 " + elapsed + "ms");
        assertTrue(interrupted.get(), "超时后应通过 future.cancel(true) 中断卡住的工作线程");
    }

    @Test
    @DisplayName("整轮请求总超时预算耗尽后，拒绝新的工具调用")
    void blocksToolCallWhenTotalBudgetExpired() throws Exception {
        AtomicInteger realExecutions = new AtomicInteger(0);
        ToolCallback raw = fakeTool("getWeather", input -> "ok-" + realExecutions.incrementAndGet());
        GuardedToolCallbackProvider provider = new GuardedToolCallbackProvider(
                ToolCallbackProvider.from(raw), 5, Duration.ofSeconds(5));
        ToolCallback guarded = provider.getToolCallbacks()[0];

        try (ToolExecutionBudget.Scope ignored = ToolExecutionBudget.open(5, Duration.ofSeconds(5), Duration.ofMillis(80))) {
            Thread.sleep(110L);
            String result = guarded.call("{}");
            assertTrue(result.contains("系统超时保护"), "总预算过期后应拦截工具调用: " + result);
            assertEquals(0, realExecutions.get(), "过期后不应执行底层工具");
        }
    }
}
