package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 切片预览结果。
 *
 * <p>{@code maxTokens / overlapTokens / minTokens / effectiveMaxTokens} 是本次试切实际生效的
 * 尺寸方案（最小块为自动推导值），前端据此向用户解释「切出来大概多大」，
 * 避免用户自己去做 {@code max - overlap} 的心算。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChunkPreviewVO {

    private int maxTokens;
    private int overlapTokens;
    /** 自动推导的最小块，非用户配置 */
    private int minTokens;
    /** 实际正文切分目标 = maxTokens - overlapTokens */
    private int effectiveMaxTokens;

    /** 实际切出的切片总数 */
    private int totalChunks;
    /** 其中由「单句超长硬切」产生的切片数 */
    private int hardSplitChunks;
    /** 是否只返回了前 limit 个 */
    private boolean truncated;

    private List<ChunkItem> chunks;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChunkItem {
        private int index;
        private int tokens;
        private String text;
        /** 该切片是否由硬切产生（原文过长且缺少可切分边界） */
        private boolean hardSplit;
    }
}
