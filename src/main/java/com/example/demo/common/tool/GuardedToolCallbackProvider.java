package com.example.demo.common.tool;

import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 带代码级硬护栏的 ToolCallbackProvider 包装器：
 * <ol>
 *   <li>校验单次请求是否超出总超时预算；</li>
 *   <li>校验单次请求工具调用次数是否超过硬上限（{@code maxCallsPerRequest}）；</li>
 *   <li>在独立守护线程里以 {@code min(单次超时, 剩余总预算)} 执行工具，超时立刻 cancel 中断，绝不拖死主链路。</li>
 * </ol>
 */
@Slf4j
public class GuardedToolCallbackProvider implements ToolCallbackProvider {

    private static final AtomicInteger WORKER_SEQ = new AtomicInteger(1);
    private static final ExecutorService TOOL_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "guarded-tool-worker-" + WORKER_SEQ.getAndIncrement());
        t.setDaemon(true);
        return t;
    });

    private final ToolCallbackProvider delegate;
    private final int defaultMaxCalls;
    private final Duration defaultPerCallTimeout;

    public GuardedToolCallbackProvider(ToolCallbackProvider delegate,
                                       int defaultMaxCalls,
                                       Duration defaultPerCallTimeout) {
        this.delegate = delegate;
        this.defaultMaxCalls = Math.max(1, defaultMaxCalls);
        this.defaultPerCallTimeout = defaultPerCallTimeout != null && !defaultPerCallTimeout.isNegative() && !defaultPerCallTimeout.isZero()
                ? defaultPerCallTimeout : Duration.ofSeconds(10);
    }

    @Override
    public ToolCallback[] getToolCallbacks() {
        ToolCallback[] raw = delegate.getToolCallbacks();
        if (raw == null || raw.length == 0) {
            return new ToolCallback[0];
        }
        return Arrays.stream(raw)
                .map(cb -> new GuardedToolCallback(cb, defaultMaxCalls, defaultPerCallTimeout))
                .toArray(ToolCallback[]::new);
    }

    static final class GuardedToolCallback implements ToolCallback {

        private final ToolCallback delegate;
        private final int defaultMaxCalls;
        private final Duration defaultPerCallTimeout;

        GuardedToolCallback(ToolCallback delegate, int defaultMaxCalls, Duration defaultPerCallTimeout) {
            this.delegate = delegate;
            this.defaultMaxCalls = defaultMaxCalls;
            this.defaultPerCallTimeout = defaultPerCallTimeout;
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return delegate.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            return executeGuarded(() -> delegate.call(toolInput));
        }

        @Override
        public String call(String toolInput, @Nullable ToolContext toolContext) {
            return executeGuarded(() -> delegate.call(toolInput, toolContext));
        }

        private String executeGuarded(Callable<String> action) {
            String toolName = delegate.getToolDefinition() != null ? delegate.getToolDefinition().name() : "unknown_tool";
            ToolExecutionBudget budget = ToolExecutionBudget.current();
            long timeoutMs;

            if (budget != null) {
                if (budget.isExpired()) {
                    log.warn("[ToolGuard] 工具 {} 被拦截：单次请求总超时预算已耗尽", toolName);
                    return "【系统超时保护】当前请求总处理时间已达上限，已停止继续调用工具。请直接基于已有信息向用户作答。";
                }
                if (!budget.tryAcquireCall()) {
                    log.warn("[ToolGuard] 工具 {} 被拦截：单次请求工具调用次数已达上限 ({}/{})",
                            toolName, budget.getUsedCalls(), budget.getMaxCalls());
                    return String.format(
                            "【系统熔断保护】单次请求最多允许调用 %d 次工具，已达上限，禁止继续调用工具，请直接基于现有信息给出最终回答。",
                            budget.getMaxCalls());
                }
                timeoutMs = budget.effectiveCallTimeoutMillis();
            } else {
                timeoutMs = defaultPerCallTimeout.toMillis();
            }

            if (timeoutMs <= 0L) {
                return "【系统超时保护】当前请求剩余预算不足，已停止调用工具。请直接基于已有信息向用户作答。";
            }

            Future<String> future = TOOL_EXECUTOR.submit(action);
            try {
                return future.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                log.warn("[ToolGuard] 工具 {} 执行超时（>{}ms），已中断任务", toolName, timeoutMs);
                return String.format("【工具超时】工具 %s 响应超过 %d 秒，已自动中止，请勿重复重试，直接说明暂时获取失败。",
                        toolName, Math.max(1L, (timeoutMs + 999L) / 1000L));
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                log.warn("[ToolGuard] 工具 {} 执行被中断", toolName);
                return "【工具中断】工具调用已中断，请直接整理现有信息回复用户。";
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                log.warn("[ToolGuard] 工具 {} 执行异常: {}", toolName, cause.getMessage());
                return "【工具异常】工具 " + toolName + " 执行失败（" + cause.getMessage() + "），请直接基于已有信息回复。";
            }
        }
    }
}
