package com.example.demo.modules.rag.config;

/**
 * 问答检索链路的开关组合。
 *
 * <ul>
 *   <li>{@code modular = false}：基础链路，按知识库过滤后向量召回子块，直接作为上下文；</li>
 *   <li>{@code modular = true}：走 {@code RagEngine}，可分别开关查询扩展、LLM 重排、U 型重排和父块还原。</li>
 * </ul>
 * 只影响"检索出哪些上下文"，各入口的回答 Prompt 不变，便于对比两条链路。
 */
public record RagPipelineOptions(
        boolean modular,
        boolean queryExpansion,
        boolean rerank,
        boolean uShapedReorder,
        boolean parentExpansion) {

    public static final RagPipelineOptions BASIC = new RagPipelineOptions(false, false, false, false, false);

    public static final RagPipelineOptions MODULAR_FULL = new RagPipelineOptions(true, true, true, true, true);

    /** 只做父块还原，不调用模型（隔离"上下文变长"本身的影响） */
    public static final RagPipelineOptions PARENT_ONLY = new RagPipelineOptions(true, false, false, false, true);

    public String label() {
        if (!modular) {
            return "basic";
        }
        return "modular(" +
                (queryExpansion ? "expand+" : "") +
                (rerank ? "rerank+" : "") +
                (uShapedReorder ? "ushape+" : "") +
                (parentExpansion ? "parent" : "noparent") + ")";
    }
}
