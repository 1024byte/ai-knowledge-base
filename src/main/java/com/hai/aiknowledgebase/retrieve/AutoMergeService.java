package com.hai.aiknowledgebase.retrieve;

import com.hai.aiknowledgebase.entity.KnowledgeDocumentParentChunk;
import com.hai.aiknowledgebase.mapper.KnowledgeDocumentParentChunkMapper;
import com.hai.aiknowledgebase.service.ParamValueProvider;
import dev.langchain4j.data.segment.TextSegment;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <h2>父块自动合并（Auto-Merging）</h2>
 *
 * <p>检索仍以子切片为单位进行（向量 / BM25 / 精排 / 评测 / 引用口径全部不变），
 * 只有在拼装 LLM Prompt 时，若同一父块命中的子切片数达到阈值，才用父块全文替代这些子切片。</p>
 *
 * <h3>为什么不是无条件扩展</h3>
 * <ul>
 *   <li>只命中 1 个子切片时，检索已经给出了最相关的片段，扩展到父块反而引入噪音</li>
 *   <li>命中 2 个以上同一父块，说明该父块整体与问题相关，补齐兄弟切片能避免上下文断裂</li>
 *   <li>超过 parentMaxTokens 的父块不合并，避免一次挤占大量 Prompt 预算</li>
 * </ul>
 *
 * <h3>引用口径</h3>
 * <p>合并后 Prompt 中的一个块对应多个子切片编号，引用与前端来源展示仍然落到原始子切片。</p>
 *
 * @see com.hai.aiknowledgebase.entity.KnowledgeDocumentParentChunk
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AutoMergeService {

    /** 自动合并开关的代码兜底值（参数管理未配置时生效） */
    private static final boolean FALLBACK_ENABLED = true;

    /** 触发合并的最少命中子切片数 */
    private static final int FALLBACK_MIN_CHILDREN = 2;

    /** 父块长度上限的代码兜底值 */
    private static final int FALLBACK_PARENT_MAX_TOKENS = 2000;

    private final KnowledgeDocumentParentChunkMapper parentChunkMapper;
    private final ParamValueProvider paramValueProvider;

    /**
     * <h3>把命中切片转换为 Prompt 单元</h3>
     *
     * @param segments 检索命中切片（按相关性降序）
     * @return Prompt 单元列表，顺序与输入一致；未命中父块的切片单独成单元
     */
    public List<PromptUnit> merge(List<TextSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return List.of();
        }
        if (!paramValueProvider.getBoolean("retrieval.autoMergeEnabled", FALLBACK_ENABLED)) {
            return singleUnits(segments);
        }
        int minChildren = Math.max(1, paramValueProvider.getInt(
                "retrieval.autoMergeMinChildren", FALLBACK_MIN_CHILDREN));
        int parentMaxTokens = paramValueProvider.getInt(
                "chunk.parentMaxTokens", FALLBACK_PARENT_MAX_TOKENS);

        // 按父块分组：保持命中顺序，父块合并只对同一父块的子切片生效
        Map<Long, List<TextSegment>> childrenByParent = new LinkedHashMap<>();
        for (TextSegment segment : segments) {
            Long parentId = readParentChunkId(segment);
            if (parentId != null) {
                childrenByParent.computeIfAbsent(parentId, key -> new ArrayList<>()).add(segment);
            }
        }
        if (childrenByParent.isEmpty()) {
            return singleUnits(segments);
        }

        Map<Long, KnowledgeDocumentParentChunk> parents = loadParents(childrenByParent.keySet());

        List<PromptUnit> units = new ArrayList<>(segments.size());
        Set<Long> mergedParents = new HashSet<>();
        int mergedChildren = 0;
        for (TextSegment segment : segments) {
            Long parentId = readParentChunkId(segment);
            if (parentId == null) {
                units.add(new PromptUnit(segment, List.of(segment)));
                continue;
            }
            List<TextSegment> children = childrenByParent.get(parentId);
            KnowledgeDocumentParentChunk parent = parents.get(parentId);
            boolean mergeable = children.size() >= minChildren
                    && parent != null
                    && parent.getText() != null && !parent.getText().isBlank()
                    && (parent.getTokenCount() == null || parent.getTokenCount() <= parentMaxTokens);
            if (!mergeable) {
                units.add(new PromptUnit(segment, List.of(segment)));
                continue;
            }
            if (mergedParents.add(parentId)) {
                // 父块单元继承最佳子切片的元数据（source/document_id 等），分数仍取子切片原分
                TextSegment parentSegment = TextSegment.from(parent.getText(), segment.metadata());
                units.add(new PromptUnit(parentSegment, children));
                mergedChildren += children.size();
            }
        }

        if (!mergedParents.isEmpty()) {
            log.info("父块自动合并: {} 个子切片 → {} 个父块单元（阈值 {}）",
                    mergedChildren, mergedParents.size(), minChildren);
        }
        return units;
    }

    private List<PromptUnit> singleUnits(List<TextSegment> segments) {
        List<PromptUnit> units = new ArrayList<>(segments.size());
        for (TextSegment segment : segments) {
            units.add(new PromptUnit(segment, List.of(segment)));
        }
        return units;
    }

    private Map<Long, KnowledgeDocumentParentChunk> loadParents(Set<Long> parentIds) {
        Map<Long, KnowledgeDocumentParentChunk> map = new HashMap<>();
        if (parentIds.isEmpty()) {
            return map;
        }
        List<KnowledgeDocumentParentChunk> parents = parentChunkMapper.selectBatchIds(parentIds);
        if (parents != null) {
            for (KnowledgeDocumentParentChunk parent : parents) {
                map.put(parent.getId(), parent);
            }
        }
        return map;
    }

    /** 从切片元数据读取父块 ID，缺失或非法返回 null */
    private Long readParentChunkId(TextSegment segment) {
        if (segment == null || segment.metadata() == null) {
            return null;
        }
        Object value = segment.metadata().toMap().get("parent_chunk_id");
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Prompt 单元：{@code promptSegment} 是实际拼入 Prompt 的文本，
     * {@code children} 是它对应的原始命中子切片（用于引用编号与来源展示）。
     */
    public record PromptUnit(TextSegment promptSegment, List<TextSegment> children) {
    }
}
