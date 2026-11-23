package com.example.demo.modules.knowledgebase.service;

import com.example.demo.common.cache.RedisCacheHelper;
import com.example.demo.modules.chat.service.ChatResilienceService;
import com.example.demo.modules.knowledgebase.mapper.KnowledgeBaseMapper;
import com.example.demo.modules.llmprovider.core.LlmProviderRegistry;
import com.example.demo.modules.rag.config.RagPipelineOptions;
import com.example.demo.modules.rag.config.RagPipelineProperties;
import com.example.demo.modules.rag.engine.RagEngine;
import com.example.demo.modules.rag.model.RagSearchRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@DisplayName("问答检索链路开关（basic / modular）")
class KnowledgeBaseSearchServicePipelineTest {

    private final VectorStore vectorStore = mock(VectorStore.class);
    private final RagEngine ragEngine = mock(RagEngine.class);
    private final RedisCacheHelper cacheHelper = mock(RedisCacheHelper.class);

    private KnowledgeBaseSearchService service(String pipeline, boolean expansion, boolean rerank, boolean ushape, boolean parent) {
        RagPipelineProperties props = new RagPipelineProperties(pipeline, expansion, rerank, ushape, parent);
        return new KnowledgeBaseSearchService(vectorStore, mock(KnowledgeBaseMapper.class), mock(LlmProviderRegistry.class),
                mock(ChatResilienceService.class), ragEngine, props, cacheHelper);
    }

    private static Document doc(String text) {
        return Document.builder().text(text).metadata(java.util.Map.of("kb_id", "7")).build();
    }

    @Test
    @DisplayName("默认 basic：只做向量召回，不调用 RagEngine")
    void basicUsesVectorSearchOnly() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc("child")));

        List<Document> docs = service("basic", true, true, true, true).retrieveContext("什么是 AQS", List.of(7L), 4);

        assertEquals(1, docs.size());
        verifyNoInteractions(ragEngine);
    }

    @Test
    @DisplayName("modular：按开关组装 RagSearchRequest 交给 RagEngine")
    void modularDelegatesWithFlags() {
        when(ragEngine.retrieveAsSpringAiDocuments(any(RagSearchRequest.class))).thenReturn(List.of(doc("parent")));

        List<Document> docs = service("modular", false, true, false, true).retrieveContext("什么是 AQS", List.of(7L), 4);

        assertEquals("parent", docs.get(0).getText());
        ArgumentCaptor<RagSearchRequest> captor = ArgumentCaptor.forClass(RagSearchRequest.class);
        verify(ragEngine).retrieveAsSpringAiDocuments(captor.capture());
        RagSearchRequest req = captor.getValue();
        assertEquals(List.of(7L), req.getKnowledgeBaseIds(), "必须带上已校验过的知识库范围");
        assertEquals(4, req.getTopK());
        assertFalse(req.getEnableQueryExpansion());
        assertTrue(req.getEnableRerank());
        assertFalse(req.getEnableUShapedRerank());
        assertTrue(req.getEnableParentExpansion());
        verifyNoInteractions(vectorStore);
    }

    @Test
    @DisplayName("RagEngine 异常时降级为基础链路，问答不中断")
    void modularFallsBackToBasicOnError() {
        when(ragEngine.retrieveAsSpringAiDocuments(any(RagSearchRequest.class))).thenThrow(new RuntimeException("llm down"));
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc("child")));

        List<Document> docs = service("modular", true, true, true, true).retrieveContext("什么是 AQS", List.of(7L), 4);

        assertEquals("child", docs.get(0).getText());
    }

    @Test
    @DisplayName("显式传入 options 时以入参为准（评测用）")
    void explicitOptionsOverrideConfig() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc("child")));

        service("modular", true, true, true, true).retrieveContext("什么是 AQS", List.of(7L), 4, RagPipelineOptions.BASIC);

        verifyNoInteractions(ragEngine);
    }

    @Test
    @DisplayName("清缓存时一并清掉 RagRetriever 的向量检索缓存")
    void evictAlsoClearsRetrieverCache() {
        service("basic", true, true, true, true).evictRagCache();

        verify(cacheHelper).evictByPattern("cache:rag:vector:*");
    }
}
