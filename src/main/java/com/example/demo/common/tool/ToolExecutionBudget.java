package com.example.demo.common.tool;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单次请求级的工具执行预算（代码层硬护栏，不依赖提示词自觉）：
 * <ul>
 *   <li>限制单次请求内允许调用工具的最大次数，防止模型反复重调陷入死循环；</li>
 *   <li>限制单次请求的端到端总超时预算，以及每次工具调用的单次超时。</li>
 * </ul>
 */
public final class ToolExecutionBudget {

    private static final ThreadLocal<ToolExecutionBudget> CURRENT = new ThreadLocal<>();

    private final int maxCalls;
    private final long perCallTimeoutMillis;
    private final long deadlineNanos;
    private final AtomicInteger usedCalls = new AtomicInteger(0);

    private ToolExecutionBudget(int maxCalls, Duration perCallTimeout, Duration totalTimeout) {
        this.maxCalls = Math.max(1, maxCalls);
        this.perCallTimeoutMillis = Math.max(1L, perCallTimeout.toMillis());
        long totalNanos = Math.max(1_000_000L, totalTimeout.toNanos());
        this.deadlineNanos = System.nanoTime() + totalNanos;
    }

    /**
     * 为当前请求开启独立预算作用域，退出 try-with-resources 时自动恢复/清理 ThreadLocal。
     */
    public static Scope open(int maxCalls, Duration perCallTimeout, Duration totalTimeout) {
        ToolExecutionBudget previous = CURRENT.get();
        ToolExecutionBudget next = new ToolExecutionBudget(maxCalls, perCallTimeout, totalTimeout);
        CURRENT.set(next);
        return new Scope(previous, next);
    }

    public static ToolExecutionBudget current() {
        return CURRENT.get();
    }

    public int getMaxCalls() {
        return maxCalls;
    }

    public int getUsedCalls() {
        return usedCalls.get();
    }

    public long getPerCallTimeoutMillis() {
        return perCallTimeoutMillis;
    }

    /** 返回距离本轮总超时的剩余毫秒数（<= 0 表示已超时） */
    public long remainingMillis() {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0L) {
            return 0L;
        }
        return Math.max(1L, remainingNanos / 1_000_000L);
    }

    public boolean isExpired() {
        return System.nanoTime() >= deadlineNanos;
    }

    /**
     * 扣减一次工具调用额度；超过上限返回 false。
     */
    public boolean tryAcquireCall() {
        while (true) {
            int cur = usedCalls.get();
            if (cur >= maxCalls) {
                return false;
            }
            if (usedCalls.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    /** 计算本次工具调用允许等待的有效超时毫秒数 = min(单次超时, 剩余总预算) */
    public long effectiveCallTimeoutMillis() {
        return Math.min(perCallTimeoutMillis, remainingMillis());
    }

    public static final class Scope implements AutoCloseable {
        private final ToolExecutionBudget previous;
        private final ToolExecutionBudget budget;
        private boolean closed = false;

        private Scope(ToolExecutionBudget previous, ToolExecutionBudget budget) {
            this.previous = previous;
            this.budget = budget;
        }

        public ToolExecutionBudget budget() {
            return budget;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
