package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * <h3>召回 → 精排 → 返回 漏斗的生效值回显</h3>
 *
 * <p>把每一道闸门的实际数值一次性返回给前端，避免界面靠输入参数「估算」漏斗，
 * 也便于回答「为什么设了 topN=25 却只返回 10 条」——直接看 {@link #truncatedBy} 即可定位。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RetrievalLimits {

    /** 每路召回条数（召回闸门）：开启精排时为 topK × 候选池倍数（受候选池上限约束），否则为 topK */
    private Integer retrieveTopK;

    /** 本次生效的 Rerank 候选池（0 表示不额外限制，仅受安全上限约束） */
    private Integer candidateCount;

    /** 本次生效的安全上限 rerank.maxDocs */
    private Integer maxDocs;

    /** 实际送入精排的条数 = min(retrieveTopK, min(candidateCount, maxDocs))；未开启精排时为 0 */
    private Integer rerankInput;

    /** 精排 + 阈值过滤后剩余条数（未开启精排时为 0） */
    private Integer rerankOutput;

    /** 目标返回数 topN */
    private Integer topN;

    /** 实际最终返回条数 */
    private Integer finalCount;

    /**
     * 结果条数被哪一道闸门限制（仅当 finalCount &lt; topN 时给出具体原因）：
     * <ul>
     *   <li>{@code NONE}：已达到目标条数，未被限制</li>
     *   <li>{@code RECALL}：召回本身不足（召回条数 &lt; topN）</li>
     *   <li>{@code CANDIDATE_COUNT}：被 Rerank 候选池截断</li>
     *   <li>{@code MAX_DOCS}：被安全上限 rerank.maxDocs 截断</li>
     *   <li>{@code THRESHOLD}：召回与候选池都够，但被精排阈值过滤掉了</li>
     * </ul>
     */
    private String truncatedBy;
}
