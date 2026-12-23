package com.example.demo.modules.llmprovider.core;

import com.example.demo.common.exception.BusinessException;
import com.example.demo.common.exception.ErrorCode;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.util.Map;
import java.util.Set;

/**
 * 多供应商配置绑定类（app.ai.*）
 */
@Data
@ConfigurationProperties(prefix = "app.ai")
public class LlmProviderProperties {

    /** 默认供应商 id */
    private String defaultProvider;

    /** 供应商配置表：key = 供应商 id（deepseek、glm…） */
    private Map<String, ProviderConfig> providers;

    /** 额外可信的 HTTPS 模型供应商主机白名单 */
    private Set<String> additionalAllowedHosts = Set.of();

    /**
     * 是否开启通义千问 3.x 的思考模式（enable_thinking）。
     * 默认关闭：思考模式会先输出大段推理过程，同样的打分请求耗时约 5 倍、输出 token 约 9 倍，
     * 对问答、出题、结构化打分都没有必要。
     */
    private boolean dashscopeEnableThinking = false;

    /** 单次大模型请求跨供应商故障转移的最大尝试次数 */
    private int maxFailoverAttempts = 3;

    /** 单次大模型请求（同步 / 流式）的总超时预算（秒） */
    private int requestTimeoutSeconds = 90;

    /** 单次请求内允许工具调用的最大总次数（防模型死循环） */
    private int toolMaxCallsPerRequest = 5;

    /** 单次工具执行的超时上限（秒） */
    private int toolPerCallTimeoutSeconds = 10;

    /** 单次请求内所有工具调用共享的总超时预算（秒） */
    private int toolTotalTimeoutSeconds = 60;

    public URI requireAllowedEndpoint(String baseUrl) {
        URI endpoint = parseEndpoint(baseUrl);
        if (endpoint != null) {
            String host = endpoint.getHost();
            boolean configured = providers != null && providers.values().stream()
                    .map(ProviderConfig::getBaseUrl)
                    .map(LlmProviderProperties::parseEndpoint)
                    .anyMatch(uri -> uri != null && host.equalsIgnoreCase(uri.getHost()));
            if (configured || additionalAllowedHosts.stream().anyMatch(host::equalsIgnoreCase)) {
                return endpoint;
            }
        }
        throw new BusinessException(ErrorCode.BAD_REQUEST, "模型地址必须使用已配置的可信 HTTPS 主机");
    }

    private static URI parseEndpoint(String baseUrl) {
        if (baseUrl == null) {
            return null;
        }
        try {
            URI uri = URI.create(baseUrl.trim());
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Invalid or ambiguous URL.
        }
        return null;
    }

    /**
     * 单个供应商的连接配置
     */
    @Data
    public static class ProviderConfig {
        private String baseUrl;
        private String apiKey;
        private String model;
        private Double temperature;
        private String embeddingModel;
        private Integer embeddingDimensions;
        private Boolean supportsEmbedding;
    }
}