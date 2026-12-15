package com.hai.aiknowledgebase.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hai.aiknowledgebase.common.CustomDocument;
import dev.langchain4j.model.TokenCountEstimator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * <h2>文档切片路由器</h2>
 *
 * <p>按格式分派切片方式，切片参数统一由「知识库配置 &gt; 全局参数管理 &gt; 硬编码兜底」决定，
 * 不再按文档内容做分类推断。</p>
 *
 * <pre>
 * 输入文档
 *     │
 *     ├── Excel / CSV → 按行切分（表头 + 数据行）
 *     │
 *     └── 其他格式 → 统一参数切分（Markdown / 纯文本）
 * </pre>
 *
 * <p>参数优先级：知识库显式配置（chunkLength / overlapLength）&gt;
 * 参数管理中的 chunk.maxTokens / chunk.overlapTokens &gt; 代码兜底常量。
 * 最小块不参与配置，由 {@link ChunkSizePlan} 按长度自动推导。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentRouter {

    /** 全局参数缺失时的兜底切片长度 */
    private static final int FALLBACK_MAX_TOKENS = 800;
    private static final int FALLBACK_OVERLAP_TOKENS = 160;
    private static final int FALLBACK_PARENT_MAX_TOKENS = 2000;

    /** Token 估算器，用于估算每个 Chunk 的 token 数 */
    private final TokenCountEstimator tokenEstimator;

    /** 全局参数读取器（参数管理中的 chunk.* 兜底参数） */
    private final ParamValueProvider paramValueProvider;

    /**
     * Chunker 实例缓存，Key 为「min_max_overlap」参数组合，
     * 避免为每个文档重复创建切片器；限制容量并按访问时间过期，防止调参导致无限累积。
     */
    private final Cache<String, MarkdownDocumentChunker> chunkerCache = Caffeine.newBuilder()
            .maximumSize(32)
            .expireAfterAccess(1, TimeUnit.HOURS)
            .build();

    /**
     * 路由入口：Excel/CSV 按行切分，其余格式按统一参数切分。
     *
     * @param customDocument 统一文档对象（含格式、内容、文件名）
     * @param chunkLength    知识库配置的切片长度（token，可为 null）
     * @param overlapLength  知识库配置的重叠长度（token，可为 null）
     * @return 切片结果列表
     */
    public List<MarkdownDocumentChunker.Chunk> route(CustomDocument customDocument,
                                                     Integer chunkLength,
                                                     Integer overlapLength) {
        String content = customDocument.getContent();
        if (content == null || content.isBlank()) {
            log.warn("文档 [{}] 内容为空，跳过切片", customDocument.getFileName());
            return List.of();
        }

        if (customDocument.getFormat() == CustomDocument.Format.EXCEL ||
                customDocument.getFormat() == CustomDocument.Format.CSV) {
            return chunkExcelByRows(customDocument, chunkLength, overlapLength);
        }

        return chunkUnified(content, chunkLength, overlapLength, customDocument.getFileName());
    }

    // ======================== 统一切分 ========================

    /**
     * 按统一参数切分：知识库显式配置优先，其次读取参数管理中的全局切片参数。
     */
    private List<MarkdownDocumentChunker.Chunk> chunkUnified(String content,
                                                             Integer chunkLength,
                                                             Integer overlapLength,
                                                             String fileName) {
        ChunkSizePlan plan = resolvePlan(chunkLength, overlapLength);
        int parentMaxTokens = paramValueProvider.getInt(
                "chunk.parentMaxTokens", FALLBACK_PARENT_MAX_TOKENS);

        String cacheKey = buildCacheKey(plan.minTokens(), plan.maxTokens(),
                plan.overlapTokens(), parentMaxTokens);
        MarkdownDocumentChunker chunker = chunkerCache.get(cacheKey, key ->
                new MarkdownDocumentChunker(plan.minTokens(), plan.maxTokens(), plan.overlapTokens(),
                        parentMaxTokens, tokenEstimator));

        List<MarkdownDocumentChunker.Chunk> chunks = chunker.chunk(content);
        log.info("文档 [{}] 切分完成: {} 个 chunk（min={}, max={}, overlap={}, 父块上限={}, 实际正文目标={}）",
                fileName, chunks.size(), plan.minTokens(), plan.maxTokens(),
                plan.overlapTokens(), parentMaxTokens, plan.effectiveMaxTokens());
        return chunks;
    }

    /**
     * 解析切片尺寸：知识库显式配置优先，其次全局参数管理，最小块按长度自动推导。
     *
     * <p>预览接口与正式入库共用此方法，保证「所见即所得」。</p>
     */
    public ChunkSizePlan resolvePlan(Integer chunkLength, Integer overlapLength) {
        int maxTokens = (chunkLength != null && chunkLength > 0)
                ? chunkLength
                : paramValueProvider.getInt("chunk.maxTokens", FALLBACK_MAX_TOKENS);
        int overlapTokens = (overlapLength != null && overlapLength >= 0)
                ? overlapLength
                : paramValueProvider.getInt("chunk.overlapTokens", FALLBACK_OVERLAP_TOKENS);
        return ChunkSizePlan.of(maxTokens, overlapTokens);
    }

    private String buildCacheKey(int minTokens, int maxTokens, int overlapTokens, int parentMaxTokens) {
        return minTokens + "_" + maxTokens + "_" + overlapTokens + "_" + parentMaxTokens;
    }

    // ======================== Excel/CSV 按行切分 ========================

    /**
     * Excel/CSV 按行切分：每个 Chunk = 表头 + 当前数据行，
     * 保证检索时每行数据都带完整字段名上下文。
     */
    private List<MarkdownDocumentChunker.Chunk> chunkExcelByRows(
            CustomDocument customDocument, Integer chunkLength, Integer overlapLength) {
        String content = customDocument.getContent();
        String[] lines = content.split("\n");
        if (lines.length < 2) {
            log.warn("Excel 内容行数过少，降级为统一切分");
            return chunkUnified(content, chunkLength, overlapLength, customDocument.getFileName());
        }

        String header = lines[0].strip();
        List<MarkdownDocumentChunker.Chunk> chunks = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String row = lines[i].strip();
            if (row.isBlank()) continue;

            String chunkText = header + "\n" + row;
            int tokenCount = tokenEstimator.estimateTokenCountInText(chunkText);
            chunks.add(new MarkdownDocumentChunker.Chunk(chunkText, tokenCount, "ExcelRow"));
        }

        log.info("Excel 按行切分完成: {} 行", chunks.size());
        return chunks;
    }
}
