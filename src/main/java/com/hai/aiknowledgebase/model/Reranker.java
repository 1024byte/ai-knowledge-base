package com.hai.aiknowledgebase.model;

import java.util.List;

/**
 * 精排接口。
 *
 * <p>{@code RerankerService}（本地 ONNX）与 {@code RerankProvider}（按配置分发）
 * 均实现本接口；消费方注入接口类型即可支持运行时切换供应商。</p>
 */
public interface Reranker {

    /**
     * 单次精排候选数的全局硬上限（业务约束，非供应商接口限制）。
     *
     * <p>本地 ONNX 精排在普通配置下调大后延迟明显上升且有 OOM 风险；
     * 云端魔力方舟 rerank ≤25 为免费档，阿里云百炼按送入量计费。
     * 因此生产问答、召回测试、评测三条链路统一在该上限内取候选。</p>
     */
    int MAX_DOCS_LIMIT = 25;

    /** 精排总开关（沿用 {@code reranker.enabled}）。 */
    boolean isEnabled();

    /** 当前是否有可用的精排实现（本地模型已加载，或云端已配置）。 */
    boolean isAvailable();

    /** 精排最低分数阈值。 */
    double getMinScore();

    /** 单次精排最大候选数的兜底默认值。 */
    int getMaxDocs();

    /** 单次精排超时时间的兜底默认值（毫秒）。 */
    long getTimeoutMs();

    /** 精排（使用兜底候选数与超时）。 */
    List<RerankResult> rerank(String query, List<String> docs, int topN);

    /** 精排（可覆盖候选数与超时）。 */
    List<RerankResult> rerank(String query, List<String> docs, int topN, int maxDocs, long timeoutMs);
}
