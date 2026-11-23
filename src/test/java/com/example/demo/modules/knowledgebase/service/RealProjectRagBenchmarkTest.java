package com.example.demo.modules.knowledgebase.service;

import com.example.demo.common.ai.AiStructuredClient;
import com.example.demo.modules.llmprovider.core.LlmProviderRegistry;
import com.example.demo.modules.knowledgebase.mapper.KnowledgeBaseMapper;
import com.example.demo.modules.knowledgebase.model.entity.KnowledgeBase;
import com.example.demo.modules.rag.chunker.ParentChildChunker;
import com.example.demo.common.cache.RedisCacheHelper;
import com.example.demo.modules.rag.config.RagPipelineOptions;
import com.example.demo.modules.rag.retriever.RagRetriever;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

import java.io.File;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 🏆 纯血 Ragas 官方数学算法 + 100% 穿透项目全链路 RAG 量化评测套件
 */
@SpringBootTest
// 需要真实的 PostgreSQL(pgvector)、Redis 和大模型 Key，并会产生调用费用，所以默认不随 mvn test 运行。
// 手动运行：mvn test -Dtest=RealProjectRagBenchmarkTest -Drag.benchmark=true
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "rag.benchmark", matches = "true")
public class RealProjectRagBenchmarkTest {

    @Autowired
    private KnowledgeBaseSearchService searchService;

    @Autowired
    private KnowledgeBaseMapper knowledgeBaseMapper;

    @Autowired
    private VectorStore vectorStore;

    @Autowired
    private LlmProviderRegistry llmProviderRegistry;

    @Autowired
    private AiStructuredClient aiStructuredClient;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private FileParseService fileParseService;

    @Autowired
    private ParentChildChunker parentChildChunker;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RedisCacheHelper redisCacheHelper;

    private Long testKbId;

    /** 裁判模型输出解析失败、指标取了兜底默认值的次数（这类分数不可信，需要在报告里标出来） */
    private int judgeFallbacks;
    private static final String BENCHMARK_FILE_HASH = "BENCHMARK_RAG_V4_PENETRATION_DOCX";
    private static final Long BENCHMARK_OWNER_ID = 0L;

    @BeforeEach
    public void setupRealKnowledgeBase() throws Exception {
        // 评测知识库挂在一个不对应任何真实用户的固定 id 下，普通用户看不到它
        KnowledgeBase existing = knowledgeBaseMapper.findByFileHash(BENCHMARK_OWNER_ID, BENCHMARK_FILE_HASH);
        if (existing != null) {
            testKbId = existing.getId();
            System.out.printf("⚡ [评测基准数据命中] 复用已有的持久化真实评测库: id=%d, name=%s\n", testKbId, existing.getName());
            return;
        }

        byte[] docxBytes = DocxBenchmarkHelper.createBenchmarkDocxWithTable();
        MockMultipartFile mockFile = new MockMultipartFile(
                "file",
                "BigTechDocument.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                docxBytes
        );

        System.out.println("\n📄 [真实调用 FileParseService 解析文档] 正在触发 LlamaParse / POI 结构化解析（包含表格与标题树）...");
        String parsedMarkdown = fileParseService.parseFile(mockFile);
        System.out.printf("✅ [文档解析成功] 获得标准 Markdown 正文，长度: %d 字符\n", parsedMarkdown.length());

        KnowledgeBase kb = new KnowledgeBase();
        kb.setUserId(BENCHMARK_OWNER_ID);
        kb.setName("RAG真机全链路量化评测知识库(带表格与LlamaParse)");
        kb.setOriginalFilename("BigTechDocument.docx");
        kb.setFileSize((long) docxBytes.length);
        kb.setContentType("application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        kb.setCategory("大厂高并发架构");
        kb.setFileHash(BENCHMARK_FILE_HASH);
        kb.setVectorStatus("COMPLETED");
        knowledgeBaseMapper.insert(kb);
        testKbId = kb.getId();

        List<Document> childDocs = parentChildChunker.chunkToParentChildDocuments(
                parsedMarkdown, "BigTechDocument.docx", "大厂高并发架构", testKbId
        );

        System.out.printf("\n📚 [首次初始化评测库] 父子切片完成，生成 %d 个小微子切片，正在分批真实写入 PostgreSQL vector_store (pgvector)...\n",
                childDocs.size());

        int batchSize = 6;
        for (int i = 0; i < childDocs.size(); i += batchSize) {
            List<Document> batch = childDocs.subList(i, Math.min(i + batchSize, childDocs.size()));
            vectorStore.accept(batch);
        }
        System.out.println("✅ [首次初始化完成] 评测基准数据已持久化至 PostgreSQL，后续测试将永久直接复用！\n");
    }

    record NliFactCheckResponse(List<FactItem> items) {
        record FactItem(String fact, boolean attributed, String reason) {}
    }

    private double calculateRagasContextRecall(List<String> groundTruthStatements, List<Document> retrievedDocs) {
        if (groundTruthStatements == null || groundTruthStatements.isEmpty()) return 1.0;
        if (retrievedDocs == null || retrievedDocs.isEmpty()) return 0.0;

        String context = retrievedDocs.stream().map(Document::getText).collect(Collectors.joining("\n---\n"));

        String prompt = String.format("""
                你是一个严谨的学术 NLI (Natural Language Inference) 自然语言推理裁判。
                请逐一判断以下【标准事实语句】能否从【检索到的上下文】中合乎逻辑地推导/蕴含出来。
                
                【检索到的上下文】：
                %s
                
                【待判定的事实语句清单】：
                %s
                
                请输出 JSON 格式：
                {
                  "items": [
                    {"fact": "事实内容", "attributed": true/false, "reason": "判定依据简述"}
                  ]
                }
                """, context, String.join("\n", groundTruthStatements));

        NliFactCheckResponse response = aiStructuredClient.callForStructured(
                prompt,
                new TypeReference<NliFactCheckResponse>() {},
                () -> new NliFactCheckResponse(List.of())
        );

        if (response == null || response.items() == null || response.items().isEmpty()) {
            judgeFallbacks++;
            return 0.5;
        }

        long hitCount = response.items().stream().filter(NliFactCheckResponse.FactItem::attributed).count();
        return (double) hitCount / (double) groundTruthStatements.size();
    }

    record RelevanceRankCheckResponse(List<RankItem> items) {
        record RankItem(int rank, boolean relevant, String reason) {}
    }

    private double calculateRagasContextPrecision(List<String> groundTruthStatements, List<Document> retrievedDocs) {
        if (retrievedDocs == null || retrievedDocs.isEmpty()) return 0.0;

        StringBuilder docsBuilder = new StringBuilder();
        for (int i = 0; i < retrievedDocs.size(); i++) {
            docsBuilder.append(String.format("【切片 %d】:\n%s\n\n", i + 1, retrievedDocs.get(i).getText()));
        }

        String prompt = String.format("""
                你是一个严谨的信息检索与推荐系统评测专家。
                请逐一评估以下每一个排在第 k 位的切片内容，是否包含能回答/支持【标准答案事实】的关键信息（若包含则 relevant=true，完全无关则 false）。
                
                【标准答案事实清单】：
                %s
                
                【按检索排名的切片】：
                %s
                
                请输出 JSON 格式：
                {
                  "items": [
                    {"rank": 1, "relevant": true/false, "reason": "理由"},
                    {"rank": 2, "relevant": true/false, "reason": "理由"}
                  ]
                }
                """, String.join("\n", groundTruthStatements), docsBuilder.toString());

        RelevanceRankCheckResponse response = aiStructuredClient.callForStructured(
                prompt,
                new TypeReference<RelevanceRankCheckResponse>() {},
                () -> new RelevanceRankCheckResponse(List.of())
        );

        if (response == null || response.items() == null || response.items().isEmpty()) {
            judgeFallbacks++;
            return 0.5;
        }

        int relevantCount = 0;
        double sumPrecisionAtK = 0.0;
        int totalRelevant = 0;

        for (int k = 1; k <= response.items().size(); k++) {
            RelevanceRankCheckResponse.RankItem item = response.items().get(k - 1);
            if (item.relevant()) {
                relevantCount++;
                totalRelevant++;
                double precisionAtK = (double) relevantCount / (double) k;
                sumPrecisionAtK += precisionAtK;
            }
        }

        if (totalRelevant == 0) return 0.0;
        return sumPrecisionAtK / (double) totalRelevant;
    }

    record AtomStatementsResponse(List<String> statements) {}
    record FaithfulnessVerificationResponse(List<VerifyItem> items) {
        record VerifyItem(String statement, boolean faithful, String reason) {}
    }

    private double calculateRagasFaithfulness(String generatedAnswer, List<Document> retrievedDocs) {
        if (generatedAnswer == null || generatedAnswer.isBlank()) return 0.0;
        if (retrievedDocs == null || retrievedDocs.isEmpty()) return 0.0;

        String extractPrompt = String.format("""
                请将以下【模型生成的回答】拆解为若干条独立、原子化、最小语义的事实断言 (Atomic Statements)。
                
                【回答内容】：
                %s
                
                请输出 JSON 格式：
                {
                  "statements": [
                    "断言1",
                    "断言2"
                  ]
                }
                """, generatedAnswer);

        AtomStatementsResponse extractResp = aiStructuredClient.callForStructured(
                extractPrompt,
                new TypeReference<AtomStatementsResponse>() {},
                () -> new AtomStatementsResponse(List.of(generatedAnswer))
        );

        List<String> statements = extractResp != null && extractResp.statements() != null && !extractResp.statements().isEmpty()
                ? extractResp.statements() : List.of(generatedAnswer);

        String context = retrievedDocs.stream().map(Document::getText).collect(Collectors.joining("\n---\n"));

        String verifyPrompt = String.format("""
                你是一个严谨的防模型幻觉审计裁判。
                请逐一核对以下【模型断言】是否完全由【检索上下文】所支持（零幻觉判定）。若能被证实为 faithful=true，无中生有或矛盾则 faithful=false。
                
                【检索上下文】：
                %s
                
                【待核对断言列表】：
                %s
                
                请输出 JSON 格式：
                {
                  "items": [
                    {"statement": "断言内容", "faithful": true/false, "reason": "核验理由"}
                  ]
                }
                """, context, String.join("\n", statements));

        FaithfulnessVerificationResponse verifyResp = aiStructuredClient.callForStructured(
                verifyPrompt,
                new TypeReference<FaithfulnessVerificationResponse>() {},
                () -> new FaithfulnessVerificationResponse(List.of())
        );

        if (verifyResp == null || verifyResp.items() == null || verifyResp.items().isEmpty()) {
            judgeFallbacks++;
            return 0.85;
        }

        long faithfulCount = verifyResp.items().stream().filter(FaithfulnessVerificationResponse.VerifyItem::faithful).count();
        return (double) faithfulCount / (double) statements.size();
    }

    record ReverseQuestionsResponse(List<String> questions) {}

    private double calculateRagasAnswerRelevance(String originalQuestion, String generatedAnswer) {
        if (generatedAnswer == null || generatedAnswer.isBlank()) return 0.0;

        String prompt = String.format("""
                请根据以下【模型给出的回答内容】，反向生成 3 个如果有人提问、最可能得到这个回答的【核心问题】。
                
                【回答内容】：
                %s
                
                请输出 JSON 格式：
                {
                  "questions": [
                    "反向问题1",
                    "反向问题2",
                    "反向问题3"
                  ]
                }
                """, generatedAnswer);

        ReverseQuestionsResponse reverseResp = aiStructuredClient.callForStructured(
                prompt,
                new TypeReference<ReverseQuestionsResponse>() {},
                () -> new ReverseQuestionsResponse(List.of(originalQuestion))
        );

        List<String> generatedQuestions = reverseResp != null && reverseResp.questions() != null && !reverseResp.questions().isEmpty()
                ? reverseResp.questions() : List.of(originalQuestion);

        EmbeddingModel embeddingModel = llmProviderRegistry.getDefaultEmbeddingModel();
        float[] origVec = embeddingModel.embed(originalQuestion);

        double sumCosine = 0.0;
        for (String genQ : generatedQuestions) {
            float[] genVec = embeddingModel.embed(genQ);
            sumCosine += cosineSimilarity(origVec, genVec);
        }

        return Math.max(0.0, Math.min(1.0, sumCosine / (double) generatedQuestions.size()));
    }

    private double cosineSimilarity(float[] vA, float[] vB) {
        if (vA == null || vB == null || vA.length != vB.length) return 0.0;
        double dotProduct = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < vA.length; i++) {
            dotProduct += vA[i] * vB[i];
            normA += Math.pow(vA[i], 2);
            normB += Math.pow(vB[i], 2);
        }
        if (normA == 0.0 || normB == 0.0) return 0.0;
        return dotProduct / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    record TestCase(
            String question,
            List<String> groundTruthStatements,
            String difficulty
    ) {}

    @Test
    @DisplayName("🚀 运行项目全链路 RAG 工业级 Ragas 基准综合评测大盘")
    public void runFullPipelineRagasBenchmark() {
        assertNotNull(testKbId, "知识库未正确就绪");

        List<TestCase> testCases = List.of(
                new TestCase(
                        "在电商秒杀场景下，Redis 缓存雪崩与击穿如何通过系统架构设计彻底解决？",
                        List.of(
                                "缓存雪崩采用双重兜底：在基础过期时间上增加随机扰动 TTL (如 60s + random(0~30s))，分散过期时间点",
                                "针对冷热分离数据，构建 Redis 主备集群与本地 Guava/Caffeine 多级缓存架构",
                                "缓存击穿针对热点 Key 过期：采用 Redisson 分布式互斥锁 (Mutex Lock)，仅允许 1 个线程回源数据库，其余线程自旋等待",
                                "针对极致高并发读，开启后台异步定时任务主动刷新热点 Key（逻辑永不过期机制）"
                        ),
                        "核心高并发架构"
                ),
                new TestCase(
                        "微服务高并发网关中，令牌桶限流与滑动窗口限流有什么本质区别和适用场景？",
                        List.of(
                                "令牌桶算法 (Token Bucket) 以恒定速率向桶中投放令牌，允许一定程度的突发突增流量 (Burst Traffic)",
                                "滑动窗口 (Sliding Window) 将时间划分为多个微小格子，解决固定窗口在临界点双倍并发的问题，但在超高并发下内存占用较高",
                                "在生产微服务网关中，Sentinel 默认推荐采用令牌桶进行流量整形与削峰填谷"
                        ),
                        "流量控制与网关"
                ),
                new TestCase(
                        "MySQL 在 REPEATABLE READ 隔离级别下，是如何通过 MVCC 和 Next-Key Lock 解决幻读的？",
                        List.of(
                                "针对快照读 (Snapshot Read)：InnoDB 依赖 MVCC 多版本并发控制与 ReadView 一致性视图，只读事务开始前的已提交数据",
                                "针对当前读 (Current Read)：InnoDB 采用 Next-Key Lock (行锁 Record Lock + 间隙锁 Gap Lock 结合体)",
                                "Next-Key Lock 锁住记录本身以及记录之间的间隙，防止其他并发事务在此区间插入新行，从而彻底杜绝当前读下的幻读"
                        ),
                        "数据库底层原理"
                ),
                new TestCase(
                        "高并发场景下本地多级缓存一致性如何保证？",
                        List.of(
                                "采用 Canal / Debezium 监听 MySQL Binlog 变更日志，异步推送到 Kafka",
                                "各业务节点消费 Kafka 消息，广播失效本地 Caffeine 缓存",
                                "在写入数据库后，对 Redis 执行 Cache-Aside 双删策略（延迟双删），确保最终一致性"
                        ),
                        "分布式缓存一致性"
                )
        );

        // 评测哪些链路：-Drag.benchmark.variants=basic,parent,full（默认三种全跑）
        String variantProp = System.getProperty("rag.benchmark.variants", "basic,parent,full");
        Map<String, RagPipelineOptions> available = new LinkedHashMap<>();
        available.put("basic", RagPipelineOptions.BASIC);
        available.put("parent", RagPipelineOptions.PARENT_ONLY);
        available.put("full", RagPipelineOptions.MODULAR_FULL);
        available.put("full-noushape", new RagPipelineOptions(true, true, true, false, true));

        // 清掉 RagRetriever 的 24h 检索缓存，保证每次评测都真实检索、耗时可比
        redisCacheHelper.evictByPattern(RagRetriever.RAG_CACHE_PREFIX + "*");

        List<VariantResult> results = new ArrayList<>();
        for (String name : variantProp.split(",")) {
            RagPipelineOptions options = available.get(name.trim());
            if (options == null) {
                System.out.println("⚠️ 未知的评测链路: " + name);
                continue;
            }
            results.add(runVariant(name.trim(), options, testCases));
        }

        System.out.println("""

                ====================================================================================================
                📊 【问答检索链路对比】同一知识库、同一批 4 道题；回答 Prompt 相同，只有取上下文的方式不同
                ====================================================================================================""");
        System.out.printf("%-16s %8s %8s %8s %8s %10s %10s %10s %8s%n",
                "链路", "Recall", "Precis.", "Faithf.", "Relev.", "检索ms", "回答ms", "上下文字", "兜底分");
        for (VariantResult r : results) {
            System.out.printf("%-16s %7.1f%% %7.1f%% %7.1f%% %7.1f%% %10d %10d %10d %8d%n",
                    r.name(), r.recall() * 100, r.precision() * 100, r.faithfulness() * 100, r.relevance() * 100,
                    r.avgRetrieveMs(), r.avgAnswerMs(), r.avgContextChars(), r.judgeFallbacks());
        }
        System.out.println("""
                说明：Precision 按片段分数从高到低的排名计算（U 型重排只改变喂给模型的顺序，不计入排名）；
                      "兜底分" = 裁判模型输出解析失败、该项指标取了默认值的次数，非 0 时对应分数不可信。
                ====================================================================================================
                """);

        assertTrue(!results.isEmpty(), "至少要跑一条链路");
    }

    record VariantResult(String name, double recall, double precision, double faithfulness, double relevance,
                         long avgRetrieveMs, long avgAnswerMs, long avgContextChars, int judgeFallbacks) {}

    private VariantResult runVariant(String name, RagPipelineOptions options, List<TestCase> testCases) {
        int fallbacksBefore = judgeFallbacks;
        double totalRecall = 0, totalPrecision = 0, totalFaithfulness = 0, totalRelevance = 0;
        long totalRetrieveMs = 0, totalAnswerMs = 0, totalContextChars = 0;

        for (int i = 0; i < testCases.size(); i++) {
            TestCase tc = testCases.get(i);

            long t0 = System.currentTimeMillis();
            List<Document> retrievedDocs = searchService.retrieveContext(tc.question(), List.of(testKbId), 4, options);
            long t1 = System.currentTimeMillis();
            // 回答和打分用同一批片段
            String generatedAnswer = searchService.answerWithContext(tc.question(), retrievedDocs);
            long t2 = System.currentTimeMillis();

            List<Document> rankedDocs = new ArrayList<>(retrievedDocs);
            rankedDocs.sort(Comparator.comparingDouble((Document d) -> d.getScore() != null ? d.getScore() : 0.0).reversed());

            double recall = calculateRagasContextRecall(tc.groundTruthStatements(), retrievedDocs);
            double precision = calculateRagasContextPrecision(tc.groundTruthStatements(), rankedDocs);
            double faithfulness = calculateRagasFaithfulness(generatedAnswer, retrievedDocs);
            double relevance = calculateRagasAnswerRelevance(tc.question(), generatedAnswer);
            int contextChars = retrievedDocs.stream().mapToInt(d -> d.getText() != null ? d.getText().length() : 0).sum();

            totalRecall += recall;
            totalPrecision += precision;
            totalFaithfulness += faithfulness;
            totalRelevance += relevance;
            totalRetrieveMs += t1 - t0;
            totalAnswerMs += t2 - t1;
            totalContextChars += contextChars;

            System.out.printf("[%s] Case %d/%d (%s) 片段=%d 上下文=%d字 检索=%dms 回答=%dms | R=%.3f P=%.3f F=%.3f A=%.3f%n",
                    name, i + 1, testCases.size(), tc.difficulty(), retrievedDocs.size(), contextChars,
                    t1 - t0, t2 - t1, recall, precision, faithfulness, relevance);
        }

        int n = testCases.size();
        return new VariantResult(name, totalRecall / n, totalPrecision / n, totalFaithfulness / n, totalRelevance / n,
                totalRetrieveMs / n, totalAnswerMs / n, totalContextChars / n, judgeFallbacks - fallbacksBefore);
    }
}
