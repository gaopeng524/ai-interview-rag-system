package com.example.demo.modules.rag.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 问答检索链路的配置开关（application.yml 中的 app.rag.*）。
 * 默认走基础链路；设置 RAG_PIPELINE=modular 切到 RagEngine。
 */
@Slf4j
@Component
public class RagPipelineProperties {

    private final RagPipelineOptions options;

    public RagPipelineProperties(
            @Value("${app.rag.pipeline:basic}") String pipeline,
            @Value("${app.rag.query-expansion:true}") boolean queryExpansion,
            @Value("${app.rag.rerank:true}") boolean rerank,
            @Value("${app.rag.u-shaped-reorder:true}") boolean uShapedReorder,
            @Value("${app.rag.parent-expansion:true}") boolean parentExpansion) {
        boolean modular = "modular".equalsIgnoreCase(pipeline == null ? "" : pipeline.trim());
        this.options = modular
                ? new RagPipelineOptions(true, queryExpansion, rerank, uShapedReorder, parentExpansion)
                : RagPipelineOptions.BASIC;
        log.info("RAG 问答检索链路: {}", options.label());
    }

    public RagPipelineOptions options() {
        return options;
    }
}
