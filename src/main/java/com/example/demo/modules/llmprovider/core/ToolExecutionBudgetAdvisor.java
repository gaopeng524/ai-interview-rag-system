package com.example.demo.modules.llmprovider.core;

import com.example.demo.common.tool.ToolExecutionBudget;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import reactor.core.publisher.Flux;

import java.time.Duration;

/**
 * 为每次 ChatClient 同步/流式调用自动开启与清理单次请求的工具预算作用域
 * （调用次数上限 + 单次/总超时预算），无需在每个业务入口重复手写 try/finally。
 */
public class ToolExecutionBudgetAdvisor implements CallAdvisor, StreamAdvisor {

    private final int maxCallsPerRequest;
    private final Duration perCallTimeout;
    private final Duration totalTimeout;

    public ToolExecutionBudgetAdvisor(int maxCallsPerRequest, Duration perCallTimeout, Duration totalTimeout) {
        this.maxCallsPerRequest = Math.max(1, maxCallsPerRequest);
        this.perCallTimeout = perCallTimeout;
        this.totalTimeout = totalTimeout;
    }

    @Override
    public String getName() {
        return "ToolExecutionBudgetAdvisor";
    }

    @Override
    public int getOrder() {
        return 50;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        if (ToolExecutionBudget.current() != null) {
            return chain.nextCall(request);
        }
        try (ToolExecutionBudget.Scope ignored = ToolExecutionBudget.open(maxCallsPerRequest, perCallTimeout, totalTimeout)) {
            return chain.nextCall(request);
        }
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return Flux.defer(() -> {
            if (ToolExecutionBudget.current() != null) {
                return chain.nextStream(request);
            }
            ToolExecutionBudget.Scope scope = ToolExecutionBudget.open(maxCallsPerRequest, perCallTimeout, totalTimeout);
            return chain.nextStream(request).doFinally(sig -> scope.close());
        });
    }
}
