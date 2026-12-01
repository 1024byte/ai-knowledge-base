package com.hai.aiknowledgebase.dto;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * 系统看板 · Token 消耗统计。
 *
 * <p>口径说明：{@code cloudTokens} 只累加计费的云端调用（本地 Ollama / ONNX 不计入），
 * 用于对账；{@code allTokens} 含本地推理，用于观察整体负载。</p>
 */
@Data
@Builder
public class TokenUsageStatsVO {

    /** 统计区间起始日（含），格式 yyyy-MM-dd */
    private String startDate;
    /** 统计区间结束日（含），格式 yyyy-MM-dd */
    private String endDate;

    private Summary summary;
    private List<BizRow> byBiz;
    private List<ProviderRow> byProvider;
    private List<DailyRow> daily;

    @Data
    @Builder
    public static class Summary {
        /** 云端计费 token 总量 */
        private long cloudTokens;
        /** 全部 token 总量（含本地推理） */
        private long allTokens;
        private long calls;
        /** 估算记录条数（模型未返回 usage 的兜底值） */
        private long estimatedCalls;
        /** 估算记录占比 0~1，越高说明统计越不可信 */
        private double estimatedRatio;
    }

    @Data
    @Builder
    public static class BizRow {
        private String bizType;
        private long calls;
        private long totalTokens;
        private long cloudTokens;
        private long avgLatencyMs;
    }

    @Data
    @Builder
    public static class ProviderRow {
        private String provider;
        private long calls;
        private long totalTokens;
    }

    @Data
    @Builder
    public static class DailyRow {
        private String statDate;
        private long calls;
        private long totalTokens;
    }
}
