package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.hai.aiknowledgebase.config.ThresholdsConfig;
import com.hai.aiknowledgebase.dto.QueryRewriteResult;
import com.hai.aiknowledgebase.dto.RecallTestRequest;
import com.hai.aiknowledgebase.dto.RecallTestResponse;
import com.hai.aiknowledgebase.dto.RetrievalLimits;
import com.hai.aiknowledgebase.dto.RewriteRequest;
import com.hai.aiknowledgebase.dto.RewriteStrategyEnum;
import com.hai.aiknowledgebase.entity.KnowledgeBase;
import com.hai.aiknowledgebase.entity.KnowledgeDocument;
import com.hai.aiknowledgebase.entity.KnowledgeDocumentChunk;
import com.hai.aiknowledgebase.entity.KnowledgeDocumentParentChunk;
import com.hai.aiknowledgebase.mapper.KnowledgeBaseMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentChunkMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentParentChunkMapper;
import com.hai.aiknowledgebase.queryrewrite.QueryRewriteService;
import com.hai.aiknowledgebase.retrieve.RankedResult;
import com.hai.aiknowledgebase.retrieve.RerankedResult;
import com.hai.aiknowledgebase.retrieve.RetrievalCoordinator;
import com.hai.aiknowledgebase.retrieve.RetrievalTrace;
import dev.langchain4j.data.segment.TextSegment;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * <h2>召回测试服务</h2>
 *
 * <p>复用 {@link RetrievalCoordinator#retrieveWithTrace} 的生产检索编排（向量 / BM25 / RRF 融合 / Rerank），
 * 仅保留「分词观测 + 数据补全 + 响应组装」等测试展示职责，确保召回测试观测到的检索行为
 * 与智慧问答生产链路使用同一套底层检索原语。</p>
 *
 * <h3>职责边界</h3>
 * <ul>
 *   <li><b>检索编排</b>：委托 {@link RetrievalCoordinator#retrieveWithTrace}（单路检索、阈值过滤、融合、精排）</li>
 *   <li><b>本服务保留</b>：BM25 分词观测、chunkId/documentId/source/kbName 数据补全、三路响应组装</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecallTestService {

    private final RetrievalCoordinator retrievalCoordinator;
    private final QueryRewriteService queryRewriteService;
    private final ChineseTokenizerService tokenizerService;
    private final KnowledgeDocumentChunkMapper chunkMapper;
    private final KnowledgeDocumentParentChunkMapper parentChunkMapper;
    private final KnowledgeDocumentMapper documentMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final ThresholdsConfig thresholdsConfig;
    private final ParamValueProvider paramValueProvider;

    /**
     * 执行一次召回测试。
     */
    public RecallTestResponse run(RecallTestRequest request) {
        return run(request, Collections.emptyMap());
    }

    /**
     * 在参数快照作用域内执行一次召回测试（检索评测专用）。
     *
     * <p>快照非空时，本次执行全程读取快照参数而非实时参数管理值，
     * 保证「运行期间修改参数不影响本次评测」；空快照与 {@link #run(RecallTestRequest)} 完全等价。</p>
     *
     * @param request        召回测试请求（配置快照展开后的完整字段）
     * @param paramOverrides 参数快照 key=paramKey，value=生效值
     */
    public RecallTestResponse run(RecallTestRequest request, Map<String, String> paramOverrides) {
        return ParamOverrideScope.callWith(paramOverrides, () -> doRun(request));
    }

    private RecallTestResponse doRun(RecallTestRequest request) {
        long totalStart = System.currentTimeMillis();

        String query = request.getQuery();
        String strategy = request.getStrategy();
        int topK = request.getTopK();
        double threshold = request.getThreshold();
        double bm25Threshold = request.getBm25Threshold() == null ? 0.0 : request.getBm25Threshold();
        int rrfK = request.getRrfK() == null ? 60 : request.getRrfK();
        boolean enableRerank = request.isEnableRerank();
        int candidateMultiplier = request.getCandidateMultiplier() == null ? 3 : request.getCandidateMultiplier();
        int maxCandidates = request.getMaxCandidates() == null ? 100 : request.getMaxCandidates();
        int topN = request.getTopN() == null ? topK : request.getTopN();
        String rerankStage = request.getRerankStage() == null ? "fuse_rerank" : request.getRerankStage();
        // 精排候选上限：0 表示不覆盖，使用参数管理 rerank.maxDocs
        int rerankMaxDocs = request.getRerankMaxDocs() == null ? 0 : request.getRerankMaxDocs();
        // 精排候选数：0 表示不覆盖，使用参数管理 rerank.candidateCount（默认 10）
        int candidateCount = request.getCandidateCount() == null ? 0 : request.getCandidateCount();
        double rerankThreshold = request.getRerankThreshold() == null
                ? paramValueProvider.getDouble("rerank.minScore",
                        thresholdsConfig.getReranker().getMinScore())
                : request.getRerankThreshold();

        // 1. 检索范围解析：kbIds 必选；documentIds 为空表示所选知识库下全部文档（不过滤文档范围）
        Set<Long> kbIds = new HashSet<>(request.getKbIds());
        Set<Long> documentIds = (request.getDocumentIds() == null || request.getDocumentIds().isEmpty())
                ? null
                : new HashSet<>(request.getDocumentIds());

        // 查询改写：请求显式指定优先，否则跟随参数管理 queryRewrite.enabled
        boolean enableRewrite = request.getEnableRewrite() != null
                ? request.getEnableRewrite()
                : paramValueProvider.getBoolean("queryRewrite.enabled", false);
        // 仅当用户显式传 enableRewrite=true 时，绕过全局总开关强制执行改写（调参对照场景）
        boolean forceRewrite = Boolean.TRUE.equals(request.getEnableRewrite());
        String searchQuery = query;
        Long rewriteMs = null;
        String rewritePath = "NONE";
        double rewriteConfidence = 0.0;
        boolean rewriteEffective = false;
        String rewriteStrategy = null;
        String rewriteFallbackReason = null;
        List<String> rewriteSubQueries = new ArrayList<>();
        List<String> rewriteRetrievalQueries = new ArrayList<>();
        List<String> rewriteExcludeKeywords = new ArrayList<>();
        if (enableRewrite) {
            long rewriteStart = System.currentTimeMillis();
            QueryRewriteResult rewriteResult = queryRewriteService.rewrite(RewriteRequest.builder()
                    .query(query)
                    .strategy(recallRewriteStrategy())
                    .forceEnable(forceRewrite)
                    .build());
            rewriteMs = System.currentTimeMillis() - rewriteStart;
            if (rewriteResult.getRewrittenQuery() != null && !rewriteResult.getRewrittenQuery().isBlank()) {
                searchQuery = rewriteResult.getRewrittenQuery();
            }
            rewritePath = rewriteResult.getPath() != null ? rewriteResult.getPath().name() : "NONE";
            rewriteConfidence = rewriteResult.getConfidence();
            rewriteEffective = rewriteResult.isEffectiveRewrite();
            rewriteStrategy = rewriteResult.getStrategy() == null ? null : rewriteResult.getStrategy().name();
            rewriteFallbackReason = rewriteResult.getFallbackReason();
            if (rewriteResult.getSubQueries() != null) {
                rewriteSubQueries = new ArrayList<>(rewriteResult.getSubQueries());
            }
            if (rewriteResult.getRetrievalQueries() != null) {
                rewriteRetrievalQueries = new ArrayList<>(rewriteResult.getRetrievalQueries());
            }
            if (rewriteResult.getExcludeKeywords() != null) {
                rewriteExcludeKeywords = new ArrayList<>(rewriteResult.getExcludeKeywords());
            }
        }

        // 排除关键词：请求手填 ∪ 改写产出（对齐生产链路阶段2，空表示不过滤）
        Set<String> mergedExclude = new LinkedHashSet<>();
        if (request.getExcludeKeywords() != null) {
            mergedExclude.addAll(request.getExcludeKeywords());
        }
        mergedExclude.addAll(rewriteExcludeKeywords);
        List<String> excludeKeywords = mergedExclude.isEmpty() ? null : new ArrayList<>(mergedExclude);

        // 2. BM25 分词结果（vector 策略返回空数组；分词口径与实际检索 query 一致）
        List<String> tokens = "vector".equals(strategy)
                ? new ArrayList<>()
                : new ArrayList<>(new LinkedHashSet<>(tokenizerService.tokenize(searchQuery, true)));

        // 3. 复用生产检索编排。多查询模式灰度开启时按生产 multi-query 链路取最终结果，
        //    分路 trace 暂不展开，避免伪装不存在的向量/BM25 分路数据。
        RetrievalTrace trace = null;
        List<RankedResult> multiQueryResults = null;
        boolean evalMultiQuery = paramValueProvider.getBoolean("queryRewrite.eval.multiQueryEnabled", false)
                && paramValueProvider.getBoolean("queryRewrite.multiQueryEnabled", true)
                && !rewriteSubQueries.isEmpty();
        if (evalMultiQuery) {
            multiQueryResults = retrievalCoordinator.retrieveSegmentsMultiQuery(
                    searchQuery, rewriteSubQueries, topK, threshold,
                    Collections.emptyList(), excludeKeywords, kbIds);
            log.info("召回测试多查询检索: 主查询={}, 子查询数={}, 合并结果={}",
                    searchQuery, rewriteSubQueries.size(),
                    multiQueryResults == null ? 0 : multiQueryResults.size());
        } else {
            trace = retrievalCoordinator.retrieveWithTrace(
                    searchQuery, strategy, topK, threshold, bm25Threshold, kbIds, documentIds,
                    rrfK, enableRerank, rerankThreshold, excludeKeywords,
                    candidateMultiplier, maxCandidates, topN, rerankStage, rerankMaxDocs, candidateCount);
        }

        // 4. 数据补全：以片段主键为锚点反查 documentId / source / kbName
        CompletionContext context = evalMultiQuery
                ? buildCompletionContext(multiQueryResults)
                : buildCompletionContext(trace);
        List<RecallTestResponse.RecallResultItem> vectorItems = evalMultiQuery
                ? new ArrayList<>() : complete(trace.getVector(), context);
        List<RecallTestResponse.RecallResultItem> bm25Items = evalMultiQuery
                ? new ArrayList<>() : complete(trace.getBm25(), context);
        List<RecallTestResponse.RecallResultItem> fusionItems = evalMultiQuery
                ? new ArrayList<>() : completeFusion(trace, context);
        List<RecallTestResponse.RecallResultItem> coarseItems = evalMultiQuery
                ? new ArrayList<>()
                : ("vector".equals(strategy) ? vectorItems : ("bm25".equals(strategy) ? bm25Items : fusionItems));
        List<RecallTestResponse.RecallResultItem> rerankItems = evalMultiQuery
                ? new ArrayList<>() : completeRerank(trace, context, coarseItems);

        // 5. 统一最终结果与分数口径：final 指向实际生效的那一路
        List<RecallTestResponse.RecallResultItem> finalItems;
        String scoreType;
        boolean rerankApplied = trace != null && trace.isRerankApplied();
        if (evalMultiQuery) {
            finalItems = complete(multiQueryResults, context);
            scoreType = "multi_query";
        } else {
            boolean rerankFuse = enableRerank && "hybrid".equals(strategy) && "rerank_fuse".equals(rerankStage);
            if (rerankFuse) {
                finalItems = fusionItems;
                scoreType = "rrf";
            } else if (trace.isRerankApplied()) {
                finalItems = rerankItems;
                scoreType = "rerank_logits";
            } else if ("hybrid".equals(strategy)) {
                finalItems = fusionItems;
                scoreType = "rrf";
            } else if ("vector".equals(strategy)) {
                finalItems = vectorItems;
                scoreType = "cosine";
            } else {
                finalItems = bm25Items;
                scoreType = "bm25_normalized";
            }
        }
        if (finalItems.size() > topN) {
            finalItems = new ArrayList<>(finalItems.subList(0, Math.max(1, topN)));
        }

        // 6. 漏斗生效值回显：让前端展示真实数值，并能定位结果条数被哪一道闸门限制
        RetrievalLimits retrievalLimits =
                buildRetrievalLimits(trace, enableRerank, topN, finalItems.size());

        // 7. 父块视图（可选）：只由召回测试前端按需开启，评测链路不传该开关，避免额外查询
        List<RecallTestResponse.ParentGroup> parentGroups = new ArrayList<>();
        int parentViewUngrouped = 0;
        if (Boolean.TRUE.equals(request.getIncludeParentView()) && !finalItems.isEmpty()) {
            ParentView parentView = buildParentGroups(finalItems, context);
            parentGroups = parentView.groups();
            parentViewUngrouped = parentView.ungrouped();
        }

        long totalMs = System.currentTimeMillis() - totalStart;
        int vectorSize = trace == null ? 0 : trace.getVector().size();
        int bm25Size = trace == null ? 0 : trace.getBm25().size();
        Integer rawBm25Count = trace == null ? null : trace.getRawBm25Count();
        Integer bm25FilteredCount = trace == null ? null : bm25Size;

        log.info("召回测试完成: query={}, 改写={}, 检索query={}, strategy={}, multiQuery={}, 向量命中={}, BM25原始={}, BM25过滤后={}, 融合={}, 重排={}, 精排生效={}, 分数口径={}, 改写耗时={}ms, 总耗时={}ms",
                query, enableRewrite, searchQuery, strategy, evalMultiQuery, vectorSize, rawBm25Count, bm25Size,
                fusionItems.size(), rerankItems.size(), rerankApplied, scoreType, rewriteMs, totalMs);

        return RecallTestResponse.builder()
                .query(query)
                .strategy(strategy)
                .originalQuery(query)
                .rewrittenQuery(searchQuery)
                .rewriteApplied(enableRewrite)
                .rewriteEffective(rewriteEffective)
                .rewriteStrategy(rewriteStrategy)
                .fallbackReason(rewriteFallbackReason)
                .retrievalQueries(rewriteRetrievalQueries)
                .rewriteMs(rewriteMs)
                .rewritePath(rewritePath)
                .rewriteConfidence(rewriteConfidence)
                .rewriteSubQueries(rewriteSubQueries)
                .rewriteExcludeKeywords(rewriteExcludeKeywords)
                .totalMs(totalMs)
                .vectorMs(trace == null ? null : trace.getVectorMs())
                .bm25Ms(trace == null ? null : trace.getBm25Ms())
                .rawBm25Count(rawBm25Count)
                .bm25FilteredCount(bm25FilteredCount)
                .rerankMs(trace == null ? null : trace.getRerankMs())
                .rerankApplied(rerankApplied)
                .rerankMaxDocs(trace == null ? null : trace.getRerankMaxDocs())
                .candidateCount(trace == null ? null : trace.getCandidateCount())
                .retrievalLimits(retrievalLimits)
                .scoreType(scoreType)
                .tokens(tokens)
                .results(RecallTestResponse.Results.builder()
                        .fusion(fusionItems)
                        .vector(vectorItems)
                        .bm25(bm25Items)
                        .rerank(rerankItems)
                        .finalResults(finalItems)
                        .build())
                .parentGroups(parentGroups)
                .parentViewUngrouped(parentViewUngrouped)
                .build();
    }

    /**
     * 汇总「召回 → 精排 → 返回」漏斗的生效值，并定位最终条数被哪一道闸门限制。
     *
     * <p>判定顺序：召回不足 → 候选池/安全上限截断 → 精排阈值过滤；
     * 仅在 {@code finalCount < topN} 时给出具体原因，达到目标时返回 {@code NONE}。</p>
     */
    private RetrievalLimits buildRetrievalLimits(RetrievalTrace trace, boolean enableRerank,
                                                 int topN, int finalCount) {
        if (trace == null) {
            return RetrievalLimits.builder()
                    .retrieveTopK(topN)
                    .candidateCount(0)
                    .maxDocs(0)
                    .rerankInput(0)
                    .rerankOutput(0)
                    .topN(topN)
                    .finalCount(finalCount)
                    .truncatedBy(finalCount >= topN ? "NONE" : "RECALL")
                    .build();
        }
        int retrieveTopK = trace.getRetrieveTopK();
        int candidateCount = trace.getCandidateCount();
        int maxDocs = trace.getRerankMaxDocs();
        int candidateLimit = trace.getRerankCandidateLimit();
        int rerankInput = enableRerank ? Math.min(retrieveTopK, candidateLimit) : 0;
        int rerankOutput = enableRerank ? trace.getRerank().size() : 0;

        String truncatedBy = "NONE";
        if (finalCount < topN) {
            if (!enableRerank) {
                truncatedBy = "RECALL";
            } else if (rerankInput < topN) {
                if (candidateLimit < retrieveTopK) {
                    // 候选池与安全上限取小后，判断实际生效的是哪一个
                    truncatedBy = (maxDocs > 0 && (candidateCount <= 0 || maxDocs <= candidateCount))
                            ? "MAX_DOCS" : "CANDIDATE_COUNT";
                } else {
                    truncatedBy = "RECALL";
                }
            } else {
                truncatedBy = "THRESHOLD";
            }
        }
        return RetrievalLimits.builder()
                .retrieveTopK(retrieveTopK)
                .candidateCount(candidateCount)
                .maxDocs(maxDocs)
                .rerankInput(rerankInput)
                .rerankOutput(rerankOutput)
                .topN(topN)
                .finalCount(finalCount)
                .truncatedBy(truncatedBy)
                .build();
    }

    /**
     * 评测链路改写策略覆盖：默认交给 QueryRouter 自动判定；关闭自动路由时回退为强制 SIMPLE_REWRITE。
     */
    private RewriteStrategyEnum recallRewriteStrategy() {
        boolean autoRoute = paramValueProvider.getBoolean("queryRewrite.router.autoRouteEnabled", true);
        return autoRoute ? null : RewriteStrategyEnum.SIMPLE_REWRITE;
    }

    // ==================== 数据补全 ====================

    private CompletionContext buildCompletionContext(List<RankedResult> results) {
        Set<Long> chunkIds = new HashSet<>();
        if (results != null) {
            for (RankedResult r : results) {
                addChunkId(chunkIds, r.getSegment());
            }
        }
        return buildCompletionContext(chunkIds);
    }

    /**
     * 构建数据补全上下文：以片段主键为锚点，逐级反查「片段 → 文档 → 知识库」，
     * 得到 documentId / fileName（source）/ kbName。
     */
    private CompletionContext buildCompletionContext(RetrievalTrace trace) {
        Set<Long> chunkIds = new HashSet<>();
        for (RankedResult r : trace.getVector()) {
            addChunkId(chunkIds, r.getSegment());
        }
        for (RankedResult r : trace.getBm25()) {
            addChunkId(chunkIds, r.getSegment());
        }
        for (RankedResult r : trace.getFusion()) {
            addChunkId(chunkIds, r.getSegment());
        }
        for (RerankedResult rr : trace.getRerank()) {
            addChunkId(chunkIds, rr.getSegment());
        }
        return buildCompletionContext(chunkIds);
    }

    private CompletionContext buildCompletionContext(Set<Long> chunkIds) {
        // 片段 → 文档 / 片段实体（父块视图需要 parent_chunk_id，复用同一次查询）
        Map<Long, Long> chunkToDocument = new HashMap<>();
        Map<Long, KnowledgeDocumentChunk> chunkMap = new HashMap<>();
        if (!chunkIds.isEmpty()) {
            for (KnowledgeDocumentChunk chunk : chunkMapper.selectBatchIds(chunkIds)) {
                if (chunk != null) {
                    chunkToDocument.put(chunk.getId(), chunk.getDocumentId());
                    chunkMap.put(chunk.getId(), chunk);
                }
            }
        }

        // 文档 → (fileName, kbId)
        Set<Long> documentIds = chunkToDocument.values().stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, KnowledgeDocument> documentMap = new HashMap<>();
        if (!documentIds.isEmpty()) {
            for (KnowledgeDocument document : documentMapper.selectBatchIds(documentIds)) {
                if (document != null) {
                    documentMap.put(document.getId(), document);
                }
            }
        }

        // 知识库 → name
        Set<Long> kbIds = documentMap.values().stream()
                .map(KnowledgeDocument::getKbId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, KnowledgeBase> kbMap = new HashMap<>();
        if (!kbIds.isEmpty()) {
            for (KnowledgeBase kb : kbMapper.selectBatchIds(kbIds)) {
                if (kb != null) {
                    kbMap.put(kb.getId(), kb);
                }
            }
        }

        return new CompletionContext(chunkToDocument, chunkMap, documentMap, kbMap);
    }

    private void addChunkId(Set<Long> chunkIds, TextSegment segment) {
        Long chunkId = chunkIdOf(segment);
        if (chunkId != null) {
            chunkIds.add(chunkId);
        }
    }

    /**
     * 将单路检索结果组装为响应项（向量 / BM25 共用）。
     */
    private List<RecallTestResponse.RecallResultItem> complete(List<RankedResult> results,
                                                               CompletionContext context) {
        return results.stream()
                .map(r -> buildItem(chunkIdOf(r.getSegment()), r.getSegment().text(), r.getScore(), context))
                .collect(Collectors.toList());
    }

    /**
     * 组装 RRF 融合结果：补齐 vectorRank / bm25Rank。
     */
    private List<RecallTestResponse.RecallResultItem> completeFusion(RetrievalTrace trace,
                                                                     CompletionContext context) {
        Map<Long, Integer> vectorRank = rankMap(trace.getVector());
        Map<Long, Integer> bm25Rank = rankMap(trace.getBm25());

        List<RecallTestResponse.RecallResultItem> items = new ArrayList<>();
        for (RankedResult r : trace.getFusion()) {
            Long chunkId = chunkIdOf(r.getSegment());
            RecallTestResponse.RecallResultItem base =
                    buildItem(chunkId, r.getSegment().text(), r.getScore(), context);
            items.add(RecallTestResponse.RecallResultItem.builder()
                    .chunkId(chunkId)
                    .documentId(base.getDocumentId())
                    .source(base.getSource())
                    .kbName(base.getKbName())
                    .content(base.getContent())
                    .score(base.getScore())
                    .vectorRank(vectorRank.get(chunkId))
                    .bm25Rank(bm25Rank.get(chunkId))
                    .build());
        }
        return items;
    }

    /**
     * 组装 Rerank 精排结果：以片段主键回填基础字段，补齐 rerankScore / coarseRank / rerankRank。
     *
     * <p>精排输入可能是融合结果（hybrid）或单路结果（vector / bm25），因此不能按下标
     * 直接索引融合列表，统一按 chunk_id 回填；chunk_id 缺失时再按粗排下标兜底。</p>
     */
    private List<RecallTestResponse.RecallResultItem> completeRerank(RetrievalTrace trace,
                                                                     CompletionContext context,
                                                                     List<RecallTestResponse.RecallResultItem> coarseItems) {
        Map<Long, RecallTestResponse.RecallResultItem> baseByChunk = new HashMap<>();
        for (RecallTestResponse.RecallResultItem item : coarseItems) {
            if (item.getChunkId() != null) {
                baseByChunk.putIfAbsent(item.getChunkId(), item);
            }
        }

        List<RecallTestResponse.RecallResultItem> items = new ArrayList<>();
        int rerankRank = 1;
        for (RerankedResult rr : trace.getRerank()) {
            Long chunkId = chunkIdOf(rr.getSegment());
            RecallTestResponse.RecallResultItem base = chunkId == null ? null : baseByChunk.get(chunkId);
            if (base == null) {
                int coarseIdx = rr.getCoarseRank() - 1;
                if (coarseIdx >= 0 && coarseIdx < coarseItems.size()) {
                    base = coarseItems.get(coarseIdx);
                }
            }
            items.add(RecallTestResponse.RecallResultItem.builder()
                    .chunkId(chunkId)
                    .documentId(base != null ? base.getDocumentId() : null)
                    .source(base != null ? base.getSource() : null)
                    .kbName(base != null ? base.getKbName() : null)
                    .content(rr.getSegment().text())
                    .score(base != null ? base.getScore() : null)
                    .vectorRank(base != null ? base.getVectorRank() : null)
                    .bm25Rank(base != null ? base.getBm25Rank() : null)
                    .rerankScore(rr.getRerankScore())
                    .coarseRank(rr.getCoarseRank())
                    .rerankRank(rerankRank++)
                    .build());
        }
        return items;
    }

    /**
     * 依据补全上下文组装单个结果项。
     */
    private RecallTestResponse.RecallResultItem buildItem(Long chunkId, String content, double score,
                                                          CompletionContext context) {
        Long documentId = chunkId == null ? null : context.chunkToDocument.get(chunkId);
        KnowledgeDocument document = documentId == null ? null : context.documentMap.get(documentId);
        Long kbId = document == null ? null : document.getKbId();
        KnowledgeBase kb = kbId == null ? null : context.kbMap.get(kbId);

        return RecallTestResponse.RecallResultItem.builder()
                .chunkId(chunkId)
                .documentId(documentId)
                .source(document != null ? document.getFileName() : null)
                .kbName(kb != null ? kb.getName() : null)
                .content(content)
                .score(score)
                .build();
    }

    // ==================== 解析工具 ====================

    /**
     * 从 TextSegment 元数据中解析片段主键。
     */
    private Long chunkIdOf(TextSegment segment) {
        String value = segment.metadata().getString("chunk_id");
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 构建「片段主键 → 1-based 排名」映射，用于融合结果补齐分路排名。
     */
    private Map<Long, Integer> rankMap(List<RankedResult> results) {
        Map<Long, Integer> map = new HashMap<>();
        for (int i = 0; i < results.size(); i++) {
            Long chunkId = chunkIdOf(results.get(i).getSegment());
            if (chunkId != null) {
                map.putIfAbsent(chunkId, i + 1);
            }
        }
        return map;
    }

    // ==================== 父块视图 ====================

    /**
     * 按父块对最终结果分组，并补齐同父块下未被召回的兄弟切片。
     *
     * <p>纯只读视图，不改变检索结果与指标口径：命中判定、分数、排名仍以子切片为准，
     * 这里只是换个粒度让人能直接看出「漏了哪一块」。</p>
     */
    private ParentView buildParentGroups(List<RecallTestResponse.RecallResultItem> finalItems,
                                         CompletionContext context) {
        // 命中切片 → 父块，按最终结果排名顺序收集
        Map<Long, List<Integer>> hitIndexByParent = new LinkedHashMap<>();
        int ungrouped = 0;
        for (int i = 0; i < finalItems.size(); i++) {
            Long chunkId = finalItems.get(i).getChunkId();
            KnowledgeDocumentChunk chunk = chunkId == null ? null : context.chunkMap.get(chunkId);
            Long parentId = chunk == null ? null : chunk.getParentChunkId();
            if (parentId == null) {
                ungrouped++;
                continue;
            }
            hitIndexByParent.computeIfAbsent(parentId, key -> new ArrayList<>()).add(i);
        }
        if (hitIndexByParent.isEmpty()) {
            return new ParentView(new ArrayList<>(), ungrouped);
        }

        Map<Long, KnowledgeDocumentParentChunk> parentMap = new HashMap<>();
        for (KnowledgeDocumentParentChunk parent : parentChunkMapper.selectBatchIds(hitIndexByParent.keySet())) {
            if (parent != null) {
                parentMap.put(parent.getId(), parent);
            }
        }

        Map<Long, List<KnowledgeDocumentChunk>> childrenByParent = new HashMap<>();
        for (KnowledgeDocumentChunk child : chunkMapper.selectList(
                Wrappers.<KnowledgeDocumentChunk>lambdaQuery()
                        .in(KnowledgeDocumentChunk::getParentChunkId, hitIndexByParent.keySet())
                        .orderByAsc(KnowledgeDocumentChunk::getChunkIndex))) {
            childrenByParent.computeIfAbsent(child.getParentChunkId(), key -> new ArrayList<>()).add(child);
        }

        List<RecallTestResponse.ParentGroup> groups = new ArrayList<>(hitIndexByParent.size());
        for (Map.Entry<Long, List<Integer>> entry : hitIndexByParent.entrySet()) {
            Long parentId = entry.getKey();
            List<Integer> hitIndexes = entry.getValue();
            RecallTestResponse.RecallResultItem first = finalItems.get(hitIndexes.get(0));
            KnowledgeDocumentParentChunk parent = parentMap.get(parentId);
            KnowledgeDocumentChunk firstChunk =
                    first.getChunkId() == null ? null : context.chunkMap.get(first.getChunkId());

            List<RecallTestResponse.ParentHitItem> hits = new ArrayList<>(hitIndexes.size());
            Set<Long> hitChunkIds = new HashSet<>();
            for (Integer index : hitIndexes) {
                RecallTestResponse.RecallResultItem item = finalItems.get(index);
                hitChunkIds.add(item.getChunkId());
                hits.add(RecallTestResponse.ParentHitItem.builder()
                        .chunkId(item.getChunkId())
                        .content(item.getContent())
                        .score(item.getScore())
                        .rerankScore(item.getRerankScore())
                        .finalRank(index + 1)
                        .build());
            }

            List<RecallTestResponse.SiblingChunkItem> siblings = new ArrayList<>();
            for (KnowledgeDocumentChunk child : childrenByParent.getOrDefault(parentId, List.of())) {
                if (hitChunkIds.contains(child.getId())) {
                    continue;
                }
                siblings.add(RecallTestResponse.SiblingChunkItem.builder()
                        .chunkId(child.getId())
                        .chunkIndex(child.getChunkIndex())
                        .content(child.getText())
                        .tokenCount(child.getTokenCount())
                        .enabled(child.getEnabled() == null || child.getEnabled())
                        .build());
            }

            groups.add(RecallTestResponse.ParentGroup.builder()
                    .parentChunkId(parentId)
                    .parentIndex(parent != null ? parent.getParentIndex() : null)
                    .contextPrefix(parent != null ? parent.getContextPrefix()
                            : (firstChunk != null ? firstChunk.getContextPrefix() : null))
                    .tokenCount(parent != null ? parent.getTokenCount() : null)
                    .documentId(first.getDocumentId())
                    .source(first.getSource())
                    .hitCount(hits.size())
                    .siblingCount(siblings.size())
                    .hits(hits)
                    .siblings(siblings)
                    .build());
        }
        return new ParentView(groups, ungrouped);
    }

    /** 父块视图构建结果 */
    private record ParentView(List<RecallTestResponse.ParentGroup> groups, int ungrouped) {
    }

    // ==================== 内部结构 ====================

    /** 数据补全上下文：片段 → 文档 → 知识库 三级映射，附带片段实体供父块视图使用 */
    private static class CompletionContext {
        final Map<Long, Long> chunkToDocument;
        final Map<Long, KnowledgeDocumentChunk> chunkMap;
        final Map<Long, KnowledgeDocument> documentMap;
        final Map<Long, KnowledgeBase> kbMap;

        CompletionContext(Map<Long, Long> chunkToDocument,
                          Map<Long, KnowledgeDocumentChunk> chunkMap,
                          Map<Long, KnowledgeDocument> documentMap,
                          Map<Long, KnowledgeBase> kbMap) {
            this.chunkToDocument = chunkToDocument;
            this.chunkMap = chunkMap;
            this.documentMap = documentMap;
            this.kbMap = kbMap;
        }
    }
}