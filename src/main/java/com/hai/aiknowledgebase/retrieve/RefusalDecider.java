package com.hai.aiknowledgebase.retrieve;

import com.hai.aiknowledgebase.service.ParamValueProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 系统级无答案拒答判定器。
 *
 * <h2>判定规则</h2>
 * <pre>
 * 1. 检索结果为空                         → NO_RESULT
 * 2. 有效片段数 < retrieval.refusalMinChunks → TOO_FEW_EVIDENCE（默认 0 表示不启用该条）
 * 3. 有精排分且 top1 精排分 < 阈值          → LOW_RERANK_SCORE
 * 4. 无精排分、有向量分且 top1 < 阈值        → LOW_VECTOR_SCORE
 * </pre>
 *
 * <p>精排分为 Cross-Encoder 原始 logits，向量分为余弦相似度，两者量纲不同，
 * 因此分别使用 <b>retrieval.refusalMinRerankScore</b> 与 <b>retrieval.refusalMinVectorScore</b>
 * 两个阈值，阈值建议在评测集上按负样本标定。</p>
 *
 * <p>生产链路默认关闭（retrieval.refusalEnabled=false）；评测链路可通过运行配置
 * {@code enableRefusal} 强制开启，用于测量拒答准确率。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RefusalDecider {

    /** 检索结果为空 */
    public static final String REASON_NO_RESULT = "NO_RESULT";
    /** 有效片段数不足 */
    public static final String REASON_TOO_FEW_EVIDENCE = "TOO_FEW_EVIDENCE";
    /** 精排置信度不足 */
    public static final String REASON_LOW_RERANK_SCORE = "LOW_RERANK_SCORE";
    /** 向量相似度不足 */
    public static final String REASON_LOW_VECTOR_SCORE = "LOW_VECTOR_SCORE";

    private final ParamValueProvider paramValueProvider;

    /**
     * 判定是否拒答。
     *
     * @param forceEnabled  是否强制开启（评测链路使用，true 时忽略全局开关）
     * @param resultCount   最终生效的检索片段数
     * @param topRerankScore top1 精排 logits，未精排时传 null
     * @param topVectorScore top1 向量余弦相似度，非向量命中时传 null
     */
    public Decision decide(boolean forceEnabled, int resultCount,
                           Double topRerankScore, Double topVectorScore) {
        boolean enabled = forceEnabled
                || paramValueProvider.getBoolean("retrieval.refusalEnabled", false);
        if (!enabled) {
            return Decision.notRefused();
        }
        if (resultCount <= 0) {
            return Decision.refuse(REASON_NO_RESULT);
        }
        int minChunks = paramValueProvider.getInt("retrieval.refusalMinChunks", 0);
        if (minChunks > 0 && resultCount < minChunks) {
            return Decision.refuse(REASON_TOO_FEW_EVIDENCE);
        }
        if (topRerankScore != null) {
            double min = paramValueProvider.getDouble("retrieval.refusalMinRerankScore", 0.0);
            if (topRerankScore < min) {
                log.info("拒答判定命中：精排分 {} < 阈值 {}", topRerankScore, min);
                return Decision.refuse(REASON_LOW_RERANK_SCORE);
            }
            return Decision.notRefused();
        }
        if (topVectorScore != null) {
            double min = paramValueProvider.getDouble("retrieval.refusalMinVectorScore", 0.35);
            if (topVectorScore < min) {
                log.info("拒答判定命中：向量相似度 {} < 阈值 {}", topVectorScore, min);
                return Decision.refuse(REASON_LOW_VECTOR_SCORE);
            }
        }
        return Decision.notRefused();
    }

    /** 拒答判定结果：refused=false 时 reason 为 null。 */
    public record Decision(boolean refused, String reason) {

        static Decision refuse(String reason) {
            return new Decision(true, reason);
        }

        static Decision notRefused() {
            return new Decision(false, null);
        }
    }
}
