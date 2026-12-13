package com.hai.aiknowledgebase.retrieve;

import com.hai.aiknowledgebase.entity.KnowledgeDocumentParentChunk;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentParentChunkMapper;
import com.hai.aiknowledgebase.service.ParamValueProvider;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * AutoMergeService 单元测试
 *
 * <p>覆盖：同一父块命中达到阈值才合并、单命中不合并、无父块切片保持独立。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("父块自动合并（Auto-Merging）")
class AutoMergeServiceTest {

    @Mock
    private KnowledgeDocumentParentChunkMapper parentChunkMapper;

    @Mock
    private ParamValueProvider paramValueProvider;

    private AutoMergeService service;

    @BeforeEach
    void setUp() {
        service = new AutoMergeService(parentChunkMapper, paramValueProvider);
        lenient().when(paramValueProvider.getBoolean("retrieval.autoMergeEnabled", true)).thenReturn(true);
        lenient().when(paramValueProvider.getInt("retrieval.autoMergeMinChildren", 2)).thenReturn(2);
        lenient().when(paramValueProvider.getInt("chunk.parentMaxTokens", 2000)).thenReturn(2000);
    }

    private TextSegment segment(String text, String chunkId, String parentChunkId) {
        Metadata metadata = Metadata.from("chunk_id", chunkId).put("source", "doc.md");
        if (parentChunkId != null) {
            metadata.put("parent_chunk_id", parentChunkId);
        }
        return TextSegment.from(text, metadata);
    }

    private KnowledgeDocumentParentChunk parent(long id, String text, int tokenCount) {
        KnowledgeDocumentParentChunk parent = new KnowledgeDocumentParentChunk();
        parent.setId(id);
        parent.setParentIndex(0);
        parent.setText(text);
        parent.setTokenCount(tokenCount);
        return parent;
    }

    @Test
    @DisplayName("同一父块命中 2 个子切片时应合并为父块单元")
    void shouldMergeWhenThresholdReached() {
        TextSegment first = segment("子切片一", "1", "10");
        TextSegment second = segment("子切片二", "2", "10");
        TextSegment standalone = segment("无父块切片", "3", null);
        when(parentChunkMapper.selectBatchIds(any())).thenReturn(List.of(parent(10, "父块全文", 100)));

        List<AutoMergeService.PromptUnit> units = service.merge(List.of(first, second, standalone));

        assertThat(units).hasSize(2);
        assertThat(units.get(0).promptSegment().text()).isEqualTo("父块全文");
        assertThat(units.get(0).children()).containsExactly(first, second);
        assertThat(units.get(1).children()).containsExactly(standalone);
    }

    @Test
    @DisplayName("同一父块只命中 1 个子切片时不合并")
    void shouldNotMergeSingleChild() {
        TextSegment only = segment("子切片一", "1", "10");

        List<AutoMergeService.PromptUnit> units = service.merge(List.of(only));

        assertThat(units).hasSize(1);
        assertThat(units.get(0).promptSegment().text()).isEqualTo("子切片一");
        assertThat(units.get(0).children()).containsExactly(only);
    }

    @Test
    @DisplayName("父块超过长度上限时不合并，避免挤占 Prompt 预算")
    void shouldNotMergeOversizedParent() {
        TextSegment first = segment("子切片一", "1", "10");
        TextSegment second = segment("子切片二", "2", "10");
        when(parentChunkMapper.selectBatchIds(any())).thenReturn(List.of(parent(10, "超长父块", 5000)));

        List<AutoMergeService.PromptUnit> units = service.merge(List.of(first, second));

        assertThat(units).hasSize(2);
        assertThat(units.get(0).promptSegment().text()).isEqualTo("子切片一");
    }

    @Test
    @DisplayName("关闭自动合并开关后全部按子切片单独成单元")
    void shouldKeepChildrenWhenDisabled() {
        when(paramValueProvider.getBoolean("retrieval.autoMergeEnabled", true)).thenReturn(false);
        TextSegment first = segment("子切片一", "1", "10");
        TextSegment second = segment("子切片二", "2", "10");

        List<AutoMergeService.PromptUnit> units = service.merge(List.of(first, second));

        assertThat(units).hasSize(2);
        assertThat(units.get(0).promptSegment().text()).isEqualTo("子切片一");
        assertThat(units.get(1).promptSegment().text()).isEqualTo("子切片二");
    }
}
