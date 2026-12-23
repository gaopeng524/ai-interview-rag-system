package com.example.demo.modules.chat.service;

import com.example.demo.common.ai.AiStructuredClient;
import com.example.demo.modules.chat.mapper.ChatMessageMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("滚动摘要触发与首轮保留测试")
class ChatMemoryServiceTest {

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private ChatMessageMapper chatMessageMapper;
    private AiStructuredClient aiStructuredClient;
    private ChatMemoryService service;

    private final Map<String, String> kv = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        chatMessageMapper = mock(ChatMessageMapper.class);
        aiStructuredClient = mock(AiStructuredClient.class);

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(i -> kv.get(i.<String>getArgument(0)));
        doAnswer(i -> {
            kv.put(i.getArgument(0), i.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));

        service = new ChatMemoryService(redisTemplate, chatMessageMapper, aiStructuredClient);
    }

    @Test
    @DisplayName("第 1 轮对话结束后即触发摘要沉淀，避免第 3 轮滑动窗口淘汰首轮信息")
    @SuppressWarnings("unchecked")
    void firstTurnImmediatelyCompressesIntoSummary() throws Exception {
        CountDownLatch updated = new CountDownLatch(1);
        when(aiStructuredClient.callForStructured(anyString(), any(TypeReference.class), any(Supplier.class)))
                .thenAnswer(i -> {
                    String prompt = i.getArgument(0);
                    assertTrue(prompt.contains("JDK 17"), "首轮用户输入应参与摘要压缩");
                    return "用户使用 JDK 17 与 Spring Boot 3，关注 Redis 分布式锁设计。";
                });
        doAnswer(i -> {
            kv.put(i.getArgument(0), i.getArgument(1));
            updated.countDown();
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));

        service.asyncCheckAndCompressSummary(100L, "我项目用 JDK 17 和 Spring Boot 3，想聊 Redis 锁", "好的，我们从 SET NX 开始");

        assertTrue(updated.await(5, TimeUnit.SECONDS), "首轮结束应异步写入滚动摘要");
        assertEquals("用户使用 JDK 17 与 Spring Boot 3，关注 Redis 分布式锁设计。", service.getSummary(100L));
    }

    @Test
    @DisplayName("第 2 轮基于首轮摘要增量合并，连续保留关键上下文")
    @SuppressWarnings("unchecked")
    void secondTurnMergesIncrementallyWithExistingSummary() {
        kv.put("chat:summary:101", "用户使用 JDK 17，关注 Redis 锁。");
        when(aiStructuredClient.callForStructured(anyString(), any(TypeReference.class), any(Supplier.class)))
                .thenAnswer(i -> {
                    String prompt = i.getArgument(0);
                    assertTrue(prompt.contains("用户使用 JDK 17，关注 Redis 锁。"), "应携带上一轮已有摘要");
                    assertTrue(prompt.contains("RocketMQ 2PC"), "应携带本轮新对话");
                    return "用户使用 JDK 17，已讨论 Redis 锁，正在追问 RocketMQ 2PC 事务消息。";
                });

        service.compressSummary(101L, "接着聊聊 RocketMQ 2PC 吧", "2PC 通过半消息与本地事务回调保证一致");

        assertEquals("用户使用 JDK 17，已讨论 Redis 锁，正在追问 RocketMQ 2PC 事务消息。", service.getSummary(101L));
    }
}
