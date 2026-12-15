package com.hai.aiknowledgebase.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * avgDocLength 增量维护的正确性回归：新增 / 覆盖更新 / 删除 / 前缀删除 / clear 后，
 * 增量计算结果必须与全量重算完全一致（修复前为每次写入全量 stream 平均，重建索引 O(N²)）。
 */
class KeywordIndexTest {

    private KeywordIndex newIndex() {
        // avgDocLength 与分词无关，传 null tokenizer 走非中文分词即可
        return new KeywordIndex(null);
    }

    private double avgOf(KeywordIndex index) throws Exception {
        Field f = KeywordIndex.class.getDeclaredField("avgDocLength");
        f.setAccessible(true);
        return (double) f.get(index);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> docsOf(KeywordIndex index) throws Exception {
        Field f = KeywordIndex.class.getDeclaredField("docs");
        f.setAccessible(true);
        return (Map<String, String>) f.get(index);
    }

    private double fullRecompute(KeywordIndex index) throws Exception {
        return docsOf(index).values().stream()
                .mapToInt(String::length).average().orElse(1.0);
    }

    @Test
    @DisplayName("空索引平均文档长度为 1.0")
    void emptyIndexDefaultsToOne() throws Exception {
        assertThat(avgOf(newIndex())).isEqualTo(1.0);
    }

    @Test
    @DisplayName("新增/覆盖/删除后 avgDocLength 与全量重算一致")
    void avgMatchesFullRecompute() throws Exception {
        KeywordIndex index = newIndex();

        index.index("1_a.md_1", "abcd");
        assertThat(avgOf(index)).isCloseTo(4.0, within(1e-9));

        index.index("1_a.md_2", "abcdef");
        assertThat(avgOf(index)).isCloseTo(5.0, within(1e-9));

        // 覆盖更新：旧文本 4 字符需先扣除，再加新文本 2 字符 → (2+6)/2 = 4
        index.index("1_a.md_1", "ab");
        assertThat(avgOf(index)).isCloseTo(4.0, within(1e-9));
        assertThat(avgOf(index)).isCloseTo(fullRecompute(index), within(1e-9));

        index.remove("1_a.md_2");
        assertThat(avgOf(index)).isCloseTo(2.0, within(1e-9));

        index.remove("1_a.md_not_exist");
        assertThat(avgOf(index)).isCloseTo(2.0, within(1e-9));

        index.remove("1_a.md_1");
        assertThat(avgOf(index)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("clear 后字符总数与平均长度重置")
    void clearResetsState() throws Exception {
        KeywordIndex index = newIndex();
        index.index("1_a.md_1", "abcd");
        index.clear();
        assertThat(avgOf(index)).isEqualTo(1.0);

        // clear 后重新索引，字符总数不得残留旧值
        index.index("1_a.md_2", "ab");
        assertThat(avgOf(index)).isCloseTo(2.0, within(1e-9));
    }

    @Test
    @DisplayName("removeByPrefix 后 avgDocLength 仍与全量重算一致")
    void removeByPrefixKeepsAvgConsistent() throws Exception {
        KeywordIndex index = newIndex();
        index.index("1_a.md_1", "aaaa");
        index.index("1_a.md_2", "bbbbbb");
        index.index("2_b.md_1", "cc");

        index.removeByPrefix("1_a.md_");

        assertThat(index.size()).isEqualTo(1);
        assertThat(avgOf(index)).isCloseTo(2.0, within(1e-9));
        assertThat(avgOf(index)).isCloseTo(fullRecompute(index), within(1e-9));
    }

    @Test
    @DisplayName("ChunkMeta 随索引写入、覆盖、删除与 clear 同步")
    void chunkMetaLifecycle() {
        KeywordIndex index = newIndex();
        index.index("1_a.md_1", "aaaa", KeywordIndex.ChunkMeta.of(342L, "章节A"));
        assertThat(index.getChunkMeta("1_a.md_1").parentChunkId()).isEqualTo(342L);
        assertThat(index.getChunkMeta("1_a.md_1").contextPrefix()).isEqualTo("章节A");

        // 无元数据的旧签名覆盖后应清空，避免残留旧父块归属
        index.index("1_a.md_1", "bbbb");
        assertThat(index.getChunkMeta("1_a.md_1")).isNull();

        index.index("1_a.md_1", "bbbb", KeywordIndex.ChunkMeta.of(343L, "章节B"));
        index.remove("1_a.md_1");
        assertThat(index.getChunkMeta("1_a.md_1")).isNull();

        index.index("1_a.md_2", "cccc", KeywordIndex.ChunkMeta.of(null, "仅前缀"));
        index.clear();
        assertThat(index.getChunkMeta("1_a.md_2")).isNull();
    }

    @Test
    @DisplayName("ChunkMeta.of 空值归一化为 null")
    void chunkMetaOfNormalizesEmpty() {
        assertThat(KeywordIndex.ChunkMeta.of(null, null)).isNull();
        assertThat(KeywordIndex.ChunkMeta.of(null, "  ")).isNull();
        assertThat(KeywordIndex.ChunkMeta.of(1L, null)).isNotNull();
        assertThat(KeywordIndex.ChunkMeta.of(null, "标题")).isNotNull();
    }
}
