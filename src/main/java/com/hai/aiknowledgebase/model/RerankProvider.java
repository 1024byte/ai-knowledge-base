package com.hai.aiknowledgebase.model;

import com.hai.aiknowledgebase.service.RerankerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 精排提供者（按配置分发，{@code @Primary}）。
 *
 * <ul>
 *   <li>{@code ONNX} / 未配置：走本地 {@link RerankerService}</li>
 *   <li>{@code DASHSCOPE}：走阿里云原生 Rerank，失败回退本地</li>
 *   <li>{@code AUTO}：云端优先，失败/超时回退本地</li>
 * </ul>
 */
@Slf4j
@Primary
@Component
@RequiredArgsConstructor
public class RerankProvider implements Reranker {

    /**
     * 云端精排单请求候选硬上限（供应商接口保护）。
     *
     * <p>阿里云 Rerank 大批量请求的候选文本上限为 200 条，超出直接拒绝。
     * 业务侧已通过 {@link Reranker#MAX_DOCS_LIMIT}（25）统一收口，
     * 此处仅在直改库等绕过校验的场景下兜底，避免请求被打回后静默降级到本地 ONNX。</p>
     */
    private static final int MAX_CLOUD_DOCS = 200;

    private final ModelProfileResolver profileResolver;
    private final RerankerService localReranker;
    private final DashScopeReranker dashScopeReranker;

    @Override
    public boolean isEnabled() {
        return localReranker.isEnabled();
    }

    @Override
    public boolean isAvailable() {
        ModelProfile profile = safeResolve();
        if (profile != null && isCloud(profile) && profile.hasApiKey()) {
            return true;
        }
        return localReranker.isAvailable();
    }

    @Override
    public double getMinScore() {
        return localReranker.getMinScore();
    }

    @Override
    public int getMaxDocs() {
        return localReranker.getMaxDocs();
    }

    @Override
    public long getTimeoutMs() {
        return localReranker.getTimeoutMs();
    }

    @Override
    public List<RerankResult> rerank(String query, List<String> docs, int topN) {
        return rerank(query, docs, topN, 0, 0);
    }

    @Override
    public List<RerankResult> rerank(String query, List<String> docs, int topN, int maxDocs, long timeoutMs) {
        ModelProfile profile = safeResolve();
        if (profile == null || !isCloud(profile)) {
            return localReranker.rerank(query, docs, topN, maxDocs, timeoutMs);
        }
        int limit = maxDocs > 0 ? maxDocs : getMaxDocs();
        // 硬钳制：云端接口单请求最多接受 200 条候选，超出会被拒绝
        if (limit > MAX_CLOUD_DOCS) {
            log.warn("云端精排候选数超过平台上限，已钳制: {} -> {}", limit, MAX_CLOUD_DOCS);
            limit = MAX_CLOUD_DOCS;
        }
        List<String> candidates = docs.size() > limit ? docs.subList(0, limit) : docs;
        try {
            List<RerankResult> results = dashScopeReranker.rerank(profile, query, candidates);
            if (results.isEmpty() && !candidates.isEmpty()) {
                // 云端返回空列表通常是响应结构不匹配 / 模型名不对 / 鉴权异常：
                // 此处不抛异常，若直接返回空会让整条检索链结果清空且无任何报错，故重试本地并告警
                log.warn("云端精排返回空结果，回退本地 ONNX: model={}, docs={}",
                        profile.getModelName(), candidates.size());
                return localReranker.rerank(query, docs, topN, maxDocs, timeoutMs);
            }
            return results.size() > topN ? results.subList(0, topN) : results;
        } catch (Exception e) {
            log.warn("云端精排失败，回退本地 ONNX: {}", e.getMessage());
            return localReranker.rerank(query, docs, topN, maxDocs, timeoutMs);
        }
    }

    private boolean isCloud(ModelProfile profile) {
        return profile.getProvider() == ModelProviderType.DASHSCOPE
                || profile.getProvider() == ModelProviderType.AUTO;
    }

    private ModelProfile safeResolve() {
        try {
            return profileResolver.resolve(ModelBizType.RERANK);
        } catch (Exception e) {
            log.warn("解析精排配置失败，使用本地 ONNX: {}", e.getMessage());
            return null;
        }
    }
}
