package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.common.CustomDocument;
import com.hai.aiknowledgebase.common.FileUtils;
import com.hai.aiknowledgebase.common.SplitStrategy;
import com.hai.aiknowledgebase.config.ThresholdsConfig;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.TokenCountEstimator;
import dev.langchain4j.model.embedding.EmbeddingModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 基于 Markdown 标题层级和段落边界的递归文档切片服务。
 * <p>
 * 实现 LangChain4j 的 {@link DocumentSplitter} 接口，可直接替换原有 splitter。
 * 支持语义动态切分（利用 Embedding 模型检测话题转折点）。
 */
@Slf4j
@Service
public class DocumentChunkerService implements DocumentSplitter {

    /** 参数管理未命中（如未执行 param_config.sql）时的代码兜底默认值 */
    private static final int FALLBACK_MIN_TOKENS = 400;
    private static final int FALLBACK_MAX_TOKENS = 800;
    private static final int FALLBACK_OVERLAP_TOKENS = 160;

    private final ThresholdsConfig thresholdsConfig;
    private final ParamValueProvider paramValueProvider;

    // 复用估算器实例（无状态，可共享）
    private final TokenCountEstimator  tokenCountEstimator;

    // Embedding 模型（本地运行，免费，无需 API Key）
    private final EmbeddingModel embeddingModel;

    private final DocumentRouter documentRouter;

    // 通用切分器（RECURSIVE/SENTENCE/PARAGRAPH/LINE 手动策略落点）
    private final GenericDocumentChunker genericDocumentChunker;

    // 构造器注入（Spring 4.3+ 自动注入，无需 @Autowired）
    public DocumentChunkerService(TokenCountEstimator tokenEstimator,
                                  EmbeddingModel embeddingModel,
                                  DocumentRouter documentRouter,
                                  GenericDocumentChunker genericDocumentChunker,
                                  ThresholdsConfig thresholdsConfig,
                                  ParamValueProvider paramValueProvider) {
        this.tokenCountEstimator = tokenEstimator;
        this.embeddingModel = embeddingModel;
        this.documentRouter = documentRouter;
        this.genericDocumentChunker = genericDocumentChunker;
        this.thresholdsConfig = thresholdsConfig;
        this.paramValueProvider = paramValueProvider;
    }

    /**
     * 对 Markdown 文本进行切片，返回 chunk 列表。
     */
    public List<MarkdownDocumentChunker.Chunk> chunkMarkdown(String markdown) {
        MarkdownDocumentChunker chunker = createChunker();
        List<MarkdownDocumentChunker.Chunk> chunks = chunker.chunk(markdown);
        log.info("Markdown 切片完成: 输入 {} 字符 → {} 个 chunk", markdown.length(), chunks.size());
        return chunks;
    }

    /**
     * 对纯文本进行切片。
     */
    public List<MarkdownDocumentChunker.Chunk> chunkPlainText(String text) {
        MarkdownDocumentChunker chunker = createChunker();
        List<MarkdownDocumentChunker.Chunk> chunks = chunker.chunk(text);
        log.info("纯文本切片完成: 输入 {} 字符 → {} 个 chunk", text.length(), chunks.size());
        return chunks;
    }

    /**
     * 对任意文本自动判断格式并切片。
     */
    public List<MarkdownDocumentChunker.Chunk> chunk(String text) {
        if (isLikelyMarkdown(text)) {
            return chunkMarkdown(text);
        } else {
            return chunkPlainText(text);
        }
    }

    /**
     * <h3>按切片策略分派</h3>
     *
     * <p>知识库文档切片的统一入口：{@code AUTO} 走统一参数切分（Excel/CSV 按行切分），
     * 其余四种手动策略走通用切分器，保证预览、快速切片、正式向量化三处结果一致。</p>
     *
     * @param customDocument 待切分文档（含文件名/格式/内容）
     * @param splitStrategy  切片策略存储值（枚举名或 code，未知值回退 AUTO）
     * @param chunkLength    知识库切片长度（token），AUTO 与手动策略统一生效
     * @param overlapLength  知识库重叠长度（token），AUTO 与手动策略统一生效
     * @return 切分后的 Chunk 列表
     */
    public List<MarkdownDocumentChunker.Chunk> chunkByStrategy(CustomDocument customDocument, String splitStrategy,
                                                              Integer chunkLength, Integer overlapLength) {
        SplitStrategy strategy = SplitStrategy.from(splitStrategy);
        if (strategy == SplitStrategy.AUTO) {
            return documentRouter.route(customDocument, chunkLength, overlapLength);
        }
        return genericDocumentChunker.chunk(customDocument.getContent(), strategy, chunkLength, overlapLength);
    }

    // ======================== LangChain4j DocumentSplitter 接口实现 ========================

    @Override
    public List<TextSegment> split(Document document) {
        String fileName = document.metadata().getString("source");
        String extension = FileUtils.getFileExtension(fileName);

        Metadata metadata = document.metadata();
        Map <String, Object> metadataMap = metadata.toMap();
        CustomDocument customDocument =  CustomDocument.builder()
                .fileName(metadataMap.get("source").toString())
                .content(document.text())
                .format(CustomDocument.Format.fromString(extension)).build();

        List<MarkdownDocumentChunker.Chunk> chunks = documentRouter.route(customDocument, null, null);

        String text = document.text();

//        List<MarkdownDocumentChunker.Chunk> chunks = chunk(text);

        List<TextSegment> segments = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            MarkdownDocumentChunker.Chunk chunk = chunks.get(i);

            Metadata chunkMetadata = Metadata.from(metadata.toMap());
            chunkMetadata.put("chunk_index", i);
            chunkMetadata.put("chunk_total", chunks.size());
            if (!chunk.contextPrefix().isEmpty()) {
                chunkMetadata.put("context_prefix", chunk.contextPrefix());
            }
            // 传递 Chunk 级别的元数据（如 content_type、parent_text）
            for (Map.Entry<String, String> entry : chunk.metadata().entrySet()) {
                chunkMetadata.put(entry.getKey(), entry.getValue());
            }

            segments.add(TextSegment.from(chunk.text(), chunkMetadata));
        }

        log.debug("Document 切片完成: {} 字符 → {} 个 TextSegment", text.length(), segments.size());
        return segments;
    }

    // ======================== 内部方法 ========================

    private MarkdownDocumentChunker createChunker() {
        return new MarkdownDocumentChunker(
                paramValueProvider.getInt("chunk.minTokens", FALLBACK_MIN_TOKENS),
                paramValueProvider.getInt("chunk.maxTokens", FALLBACK_MAX_TOKENS),
                paramValueProvider.getInt("chunk.overlapTokens", FALLBACK_OVERLAP_TOKENS),
                tokenCountEstimator ,
                embeddingModel,
                thresholdsConfig.getChunking().getSemantic()
        );
    }

    /**
     * 简单启发式判断文本是否为 Markdown 格式。
     */
    private boolean isLikelyMarkdown(String text) {
        if (text == null || text.length() < 10) return false;

        String[] lines = text.split("\\n", 50);
        int headingCount = 0;
        int tableCount = 0;

        for (String line : lines) {
            String trimmed = line.strip();
            if (trimmed.matches("^#{1,6}\\s+.+")) {
                headingCount++;
            }
            if (trimmed.startsWith("|") && trimmed.endsWith("|")) {
                tableCount++;
            }
        }

        return headingCount >= 1 || tableCount >= 1;
    }
}