package com.hai.aiknowledgebase.service;

/**
 * <h2>切片尺寸方案</h2>
 *
 * <p>把「切片长度 / 重叠 / 最小块 / 实际切分目标」这组互相耦合的参数收敛成一个不可变对象，
 * 让正式入库、预览、不同切片策略三处使用完全相同的推导规则，避免各写一套导致行为不一致。</p>
 *
 * <p><b>只暴露两个用户可调维度：</b>切片长度（maxTokens）与重叠（overlapTokens）。
 * 最小块不再由用户配置，而是按长度自动推导——它本质是「过短片段要不要与相邻块合并」的
 * 实现策略，交给用户填只会产生互相矛盾的配置。</p>
 *
 * <pre>
 * 推导规则：
 *   effectiveMax = maxTokens - overlapTokens          // 为重叠预留空间
 *   minTokens    = min(max(100, maxTokens / 2), effectiveMax)
 *
 * 由于 minTokens 不会超过 effectiveMax，历史上「overlap 过大导致候选上限小于最小块、
 * 进而退化为 maxTokens / 2」的兜底分支不会再被触发。
 * </pre>
 *
 * @param maxTokens        切片长度上限（用户视角的「分段粒度」）
 * @param overlapTokens    相邻切片重叠 token 数
 * @param minTokens        自动推导的最小块 token 数（低于此值尝试合并）
 * @param effectiveMaxTokens 实际正文切分目标（已为重叠预留空间）
 */
public record ChunkSizePlan(int maxTokens, int overlapTokens, int minTokens, int effectiveMaxTokens) {

    /** 切片长度硬下限，防止极端配置导致切出空块 */
    public static final int MIN_ALLOWED_MAX_TOKENS = 64;

    /** 自动推导的最小块下限 */
    public static final int AUTO_MIN_TOKEN_FLOOR = 100;

    /**
     * 由「切片长度 + 重叠」推导出完整方案。
     *
     * @param maxTokens     切片长度上限
     * @param overlapTokens 期望的重叠 token 数
     */
    public static ChunkSizePlan of(int maxTokens, int overlapTokens) {
        int max = Math.max(MIN_ALLOWED_MAX_TOKENS, maxTokens);
        // 重叠必须小于长度，否则切不出正文
        int overlap = Math.max(0, Math.min(overlapTokens, max - 1));
        int effectiveMax = max - overlap;
        int autoMin = Math.min(Math.max(AUTO_MIN_TOKEN_FLOOR, max / 2), effectiveMax);
        return new ChunkSizePlan(max, overlap, Math.max(1, autoMin), effectiveMax);
    }
}
