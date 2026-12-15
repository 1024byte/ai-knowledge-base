package com.hai.aiknowledgebase.retrieve;

import com.hai.aiknowledgebase.common.KeywordIndex;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * 验证 BM25 检索结果元数据：仅 BM25 命中（不经过向量路径）的片段
 * 也必须携带 parent_chunk_id / context_prefix，否则 Auto-Merging 会跳过这些片段。
 */
class KeywordRetrieverTest {

    private KeywordIndex keywordIndex;
    private KeywordRetriever retriever;

    @BeforeEach
    void setUp() {
        keywordIndex = new KeywordIndex(null);
        ChunkIndexManager chunkIndexManager = Mockito.mock(ChunkIndexManager.class);
        when(chunkIndexManager.getKeywordIndex()).thenReturn(keywordIndex);
        retriever = new KeywordRetriever(chunkIndexManager, Mockito.mock(JdbcTemplate.class));
    }

    @Test
    @DisplayName("仅 BM25 命中的片段也携带 parent_chunk_id 与 context_prefix")
    void bm25HitCarriesParentMeta() {
        keywordIndex.index("1_提问的智慧.md_108", "纯文本 pure text",
                KeywordIndex.ChunkMeta.of(342L, "当你提问时 > 文件格式"));

        List<RankedResult> results = retriever.keywordSearchRanked("纯文本", 5, null);

        assertThat(results).hasSize(1);
        TextSegment segment = results.get(0).getSegment();
        assertThat(segment.metadata().getString("parent_chunk_id")).isEqualTo("342");
        assertThat(segment.metadata().getString("context_prefix")).isEqualTo("当你提问时 > 文件格式");
        assertThat(segment.metadata().getString("chunk_id")).isEqualTo("108");
    }

    @Test
    @DisplayName("无父块元数据的旧索引片段不写入相关字段")
    void bm25HitWithoutMetaOmitsFields() {
        keywordIndex.index("1_a.md_7", "hello world");

        List<RankedResult> results = retriever.keywordSearchRanked("hello", 5, null);

        assertThat(results).hasSize(1);
        TextSegment segment = results.get(0).getSegment();
        assertThat(segment.metadata().getString("parent_chunk_id")).isNull();
        assertThat(segment.metadata().getString("context_prefix")).isNull();
    }
}
