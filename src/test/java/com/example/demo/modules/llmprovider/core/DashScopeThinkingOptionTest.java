package com.example.demo.modules.llmprovider.core;

import com.openai.client.OpenAIClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("千问思考模式开关：enable_thinking 写进请求体")
class DashScopeThinkingOptionTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    @Test
    @DisplayName("只有 dashscope 主机识别为千问")
    void detectsDashScopeHost() {
        assertTrue(LlmProviderRegistry.isDashScope("https://dashscope.aliyuncs.com/compatible-mode"));
        assertFalse(LlmProviderRegistry.isDashScope("https://api.deepseek.com"));
        assertFalse(LlmProviderRegistry.isDashScope("https://evil.com/dashscope.aliyuncs.com"));
        assertFalse(LlmProviderRegistry.isDashScope(null));
    }

    @Test
    @DisplayName("extraBody 会原样出现在发给模型的 JSON 里")
    void extraBodyIsSent() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] resp = """
                    {"id":"x","object":"chat.completion","created":1,"model":"m",
                     "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}],
                     "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        OpenAIClient client = ApiPathResolver.buildOpenAiClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "test");
        OpenAiChatModel model = OpenAiChatModel.builder()
                .openAiClient(client)
                .openAiClientAsync(client.async())
                .options(OpenAiChatOptions.builder()
                        .model("qwen3.8-max")
                        .extraBody(Map.of("enable_thinking", false))
                        .build())
                .build();

        model.call(new Prompt("hi"));

        assertNotNull(body.get());
        assertTrue(body.get().replace(" ", "").contains("\"enable_thinking\":false"), body.get());
    }
}
