package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.dto.TokenUsageStatsVO;
import com.hai.aiknowledgebase.mapper.TokenUsageLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 系统看板 · Token 消耗聚合。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TokenUsageStatsService {

    private static final int MAX_DAYS = 90;

    private final TokenUsageLogMapper tokenUsageLogMapper;

    /**
     * @param days 统计最近 N 天（含今天），收敛到 [1, 90]
     * @param kbId 知识库 ID，null 表示全量
     */
    public TokenUsageStatsVO stats(int days, Long kbId) {
        int effectiveDays = Math.max(1, Math.min(days, MAX_DAYS));
        LocalDate endDate = LocalDate.now();
        LocalDate startDate = endDate.minusDays(effectiveDays - 1L);
        LocalDateTime start = startDate.atStartOfDay();
        LocalDateTime end = endDate.plusDays(1).atStartOfDay();

        Map<String, Object> summaryRow = tokenUsageLogMapper.selectSummary(start, end, kbId);
        long calls = asLong(summaryRow, "calls");
        long estimatedCalls = asLong(summaryRow, "estimated_calls");

        return TokenUsageStatsVO.builder()
                .startDate(startDate.toString())
                .endDate(endDate.toString())
                .summary(TokenUsageStatsVO.Summary.builder()
                        .cloudTokens(asLong(summaryRow, "cloud_tokens"))
                        .allTokens(asLong(summaryRow, "all_tokens"))
                        .calls(calls)
                        .estimatedCalls(estimatedCalls)
                        .estimatedRatio(calls == 0 ? 0.0 : (double) estimatedCalls / calls)
                        .build())
                .byBiz(tokenUsageLogMapper.selectByBiz(start, end, kbId).stream()
                        .map(r -> TokenUsageStatsVO.BizRow.builder()
                                .bizType(asString(r, "biz_type"))
                                .calls(asLong(r, "calls"))
                                .totalTokens(asLong(r, "total_tokens"))
                                .cloudTokens(asLong(r, "cloud_tokens"))
                                .avgLatencyMs(asLong(r, "avg_latency_ms"))
                                .build())
                        .toList())
                .byModel(tokenUsageLogMapper.selectByModel(start, end, kbId).stream()
                        .map(r -> TokenUsageStatsVO.ModelRow.builder()
                                .modelName(asString(r, "model_name"))
                                .provider(asString(r, "provider"))
                                .calls(asLong(r, "calls"))
                                .totalTokens(asLong(r, "total_tokens"))
                                .build())
                        .toList())
                .estimatedByModel(tokenUsageLogMapper.selectEstimatedByModel(start, end, kbId).stream()
                        .map(r -> TokenUsageStatsVO.ModelRow.builder()
                                .modelName(asString(r, "model_name"))
                                .provider(asString(r, "provider"))
                                .calls(asLong(r, "calls"))
                                .totalTokens(asLong(r, "total_tokens"))
                                .build())
                        .toList())
                .daily(buildDaily(tokenUsageLogMapper.selectDaily(start, end, kbId), startDate, endDate))
                .build();
    }

    /** 补零：没有消耗的日期也返回 0，前端折线图不会断档。 */
    private List<TokenUsageStatsVO.DailyRow> buildDaily(List<Map<String, Object>> rows,
                                                        LocalDate startDate, LocalDate endDate) {
        Map<String, Map<String, Object>> byDate = new java.util.HashMap<>();
        for (Map<String, Object> row : rows) {
            byDate.put(asString(row, "stat_date"), row);
        }
        List<TokenUsageStatsVO.DailyRow> result = new java.util.ArrayList<>();
        for (LocalDate d = startDate; !d.isAfter(endDate); d = d.plusDays(1)) {
            String key = d.toString();
            Map<String, Object> row = byDate.get(key);
            result.add(TokenUsageStatsVO.DailyRow.builder()
                    .statDate(key)
                    .calls(asLong(row, "calls"))
                    .totalTokens(asLong(row, "total_tokens"))
                    .build());
        }
        return result;
    }

    private static long asLong(Map<String, Object> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value == null) {
            return 0L;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String asString(Map<String, Object> row, String key) {
        Object value = row == null ? null : row.get(key);
        return value == null ? null : value.toString();
    }
}
