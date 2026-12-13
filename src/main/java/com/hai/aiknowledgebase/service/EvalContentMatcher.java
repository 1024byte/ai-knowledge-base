package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.dto.RecallTestResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <h3>评测内容级命中匹配</h3>
 *
 * <p>解决重叠切分导致的「假未命中」：答案句若落在重叠区，会被同时复制到相邻两个片段，
 * 检索命中副本片段时，chunk_id 精确匹配会判为未命中。这里提供两种互补判定：</p>
 * <ul>
 *   <li><b>多标签</b>：{@link #isOverlapCopy} 识别相邻重叠块，自动并入 gold 集</li>
 *   <li><b>子串匹配</b>：{@link #containsGoldSpan} 用滑动窗口检查检索块是否包含 gold 文本片段</li>
 * </ul>
 *
 * <p>阈值自适应：窗口默认 40 字符，但不超过 gold 文本长度的 1/3，避免短答案被阈值卡死。</p>
 */
public final class EvalContentMatcher {

    /** 子串匹配窗口上限（字符） */
    private static final int MAX_WINDOW = 40;

    /** 子串匹配窗口下限（字符） */
    private static final int MIN_WINDOW = 20;

    private static final String CONTEXT_PREFIX_MARKER = "**上下文**";

    private EvalContentMatcher() {
    }

    /** 两段文本是否存在重叠复制（任一方向包含对方的文本片段）。 */
    public static boolean isOverlapCopy(String textA, String textB) {
        return containsGoldSpan(textB, textA) || containsGoldSpan(textA, textB);
    }

    /**
     * 判断检索块是否包含 gold 块的文本片段。
     *
     * <p>以滑动窗口切 gold 文本，检索块命中任一窗口即认为包含。窗口大小取
     * {@code min(40, max(20, gold长度/3))}，短答案自动降级为整段包含判定。</p>
     */
    public static boolean containsGoldSpan(String retrievedText, String goldText) {
        String gold = normalize(goldText);
        String retrieved = normalize(retrievedText);
        if (gold.isEmpty() || retrieved.isEmpty()) {
            return false;
        }
        int window = Math.min(gold.length(), Math.min(MAX_WINDOW, Math.max(MIN_WINDOW, gold.length() / 3)));
        if (window <= 0) {
            return false;
        }
        int step = Math.max(1, window / 2);
        for (int start = 0; start + window <= gold.length(); start += step) {
            if (retrieved.contains(gold.substring(start, start + window))) {
                return true;
            }
        }
        // 覆盖尾部窗口 + 兜底整体包含
        if (window < gold.length()) {
            String tail = gold.substring(gold.length() - window);
            if (retrieved.contains(tail)) {
                return true;
            }
        }
        return retrieved.contains(gold);
    }

    /**
     * 生成内容级判定用的 id 序列：每个检索结果尽量映射到命中的 gold 块 id，
     * 未命中任何 gold 块时保留自身 chunkId（与 gold 集不相等即为未命中）。
     *
     * @param items     检索结果（按最终排序）
     * @param goldTexts gold 块 id → 文本
     * @return 与检索结果等长的 id 序列，可直接交给排名指标计算
     */
    /**
     * 内容级 gold 集。
     *
     * @param texts    参与命中判定的全部成员（标注块 + 自动并入的重叠副本）
     * @param sourceOf 成员 id → 归属的标注块 id（标注块指向自身，副本指向它复制的标注块）
     */
    public record GoldSet(Map<Long, String> texts, Map<Long, Long> sourceOf) {

        public boolean isEmpty() {
            return texts == null || texts.isEmpty();
        }

        /** 标注块 id 集合：作为 Recall / NDCG 的分母，不含自动并入的副本。 */
        public Set<Long> annotatedIds() {
            Set<Long> ids = new LinkedHashSet<>();
            if (sourceOf == null) {
                return ids;
            }
            for (Map.Entry<Long, Long> entry : sourceOf.entrySet()) {
                if (entry.getKey().equals(entry.getValue())) {
                    ids.add(entry.getKey());
                }
            }
            return ids;
        }
    }

    /**
     * 生成内容级判定用的 id 序列：命中块统一映射到其归属的标注块。
     *
     * <p>先按 chunkId 精确匹配，再退化为文本包含匹配；无论命中标注块本身还是它的重叠副本，
     * 都映射回同一个标注块 id，保证 Recall 分母只用标注块时不会因副本重复计分。</p>
     *
     * @param items   检索结果（按最终排序）
     * @param goldSet 内容级 gold 集
     * @return 与检索结果等长的 id 序列，可直接交给排名指标计算
     */
    public static List<Long> contentSequence(List<RecallTestResponse.RecallResultItem> items,
                                             GoldSet goldSet) {
        List<Long> sequence = new ArrayList<>(items.size());
        for (RecallTestResponse.RecallResultItem item : items) {
            Long matched = null;
            // 优先精确命中：避免副本被先出现的标注块"抢走"，也保证命中来源可追溯
            if (item.getChunkId() != null && goldSet.texts().containsKey(item.getChunkId())) {
                matched = item.getChunkId();
            } else {
                for (Map.Entry<Long, String> entry : goldSet.texts().entrySet()) {
                    if (containsGoldSpan(item.getContent(), entry.getValue())) {
                        matched = entry.getKey();
                        break;
                    }
                }
            }
            Long mapped = matched == null ? item.getChunkId()
                    : goldSet.sourceOf().getOrDefault(matched, matched);
            sequence.add(mapped);
        }
        return sequence;
    }

    /** 构建 gold 集：标注块 + 相邻重叠副本块，并记录每个副本归属的标注块。 */
    public static GoldSet expandGoldSet(Map<Long, String> annotated,
                                        Map<Long, String> neighborCandidates) {
        Map<Long, String> texts = new LinkedHashMap<>(annotated);
        Map<Long, Long> sourceOf = new LinkedHashMap<>();
        for (Long id : annotated.keySet()) {
            sourceOf.put(id, id);
        }
        if (neighborCandidates == null || neighborCandidates.isEmpty()) {
            return new GoldSet(texts, sourceOf);
        }
        for (Map.Entry<Long, String> candidate : neighborCandidates.entrySet()) {
            if (texts.containsKey(candidate.getKey())) {
                continue;
            }
            // 找到第一个与候选块重叠的已有成员，副本归属到该成员的标注块
            Long source = null;
            for (Map.Entry<Long, String> member : texts.entrySet()) {
                if (isOverlapCopy(member.getValue(), candidate.getValue())) {
                    source = sourceOf.getOrDefault(member.getKey(), member.getKey());
                    break;
                }
            }
            if (source != null) {
                texts.put(candidate.getKey(), candidate.getValue());
                sourceOf.put(candidate.getKey(), source);
            }
        }
        return new GoldSet(texts, sourceOf);
    }

    /**
     * 归一化文本：去掉上下文前缀行与全部空白。
     *
     * <p>上下文前缀（标题路径）在每个块开头都相同，参与匹配会造成大面积误判，必须先剔除。</p>
     */
    private static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String cleaned = stripContextPrefix(text);
        return cleaned.replaceAll("\\s+", "");
    }

    private static String stripContextPrefix(String text) {
        int markerIndex = text.indexOf(CONTEXT_PREFIX_MARKER);
        if (markerIndex < 0) {
            return text;
        }
        // 前缀形如 "**上下文**: 标题 > 子标题\n\n"，取空行之后的内容
        int lineEnd = text.indexOf('\n', markerIndex);
        if (lineEnd < 0) {
            return text.substring(0, markerIndex);
        }
        int bodyStart = lineEnd;
        while (bodyStart < text.length() && (text.charAt(bodyStart) == '\n' || text.charAt(bodyStart) == '\r')) {
            bodyStart++;
        }
        String before = text.substring(0, markerIndex);
        String after = bodyStart < text.length() ? text.substring(bodyStart) : "";
        return before + after;
    }
}
