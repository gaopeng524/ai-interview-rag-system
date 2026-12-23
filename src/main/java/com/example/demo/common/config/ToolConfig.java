package com.example.demo.common.config;

import com.example.demo.common.tool.GuardedToolCallbackProvider;
import com.example.demo.common.tool.WeatherTools;
import com.example.demo.modules.llmprovider.core.LlmProviderProperties;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * 把 {@link WeatherTools} 里标了 {@code @Tool} 的方法注册成带代码级硬护栏的函数调用工具：
 * 统一受单次请求调用次数上限、单次工具超时和整轮总超时预算保护。
 */
@Configuration
public class ToolConfig {
    @Bean
    public ToolCallbackProvider weatherToolProvider(WeatherTools weatherTools, LlmProviderProperties properties) {
        ToolCallbackProvider raw = MethodToolCallbackProvider.builder().toolObjects(weatherTools).build();
        int maxCalls = properties != null ? properties.getToolMaxCallsPerRequest() : 5;
        int perCallTimeoutSec = properties != null ? properties.getToolPerCallTimeoutSeconds() : 10;
        return new GuardedToolCallbackProvider(raw, maxCalls, Duration.ofSeconds(Math.max(1, perCallTimeoutSec)));
    }
}
