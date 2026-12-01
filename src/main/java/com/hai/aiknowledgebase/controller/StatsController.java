package com.hai.aiknowledgebase.controller;

import com.hai.aiknowledgebase.common.Result;
import com.hai.aiknowledgebase.dto.TokenUsageStatsVO;
import com.hai.aiknowledgebase.service.TokenUsageStatsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * <h2>系统看板接口</h2>
 *
 * <table>
 *   <tr><th>方法</th><th>路径</th><th>说明</th></tr>
 *   <tr><td>GET</td><td>/api/stats/token-usage?days=7&amp;kbId=</td><td>Token 消耗统计（汇总 / 按业务 / 按供应商 / 按天）</td></tr>
 * </table>
 */
@Slf4j
@RestController
@RequestMapping("/api/stats")
@RequiredArgsConstructor
public class StatsController {

    private final TokenUsageStatsService tokenUsageStatsService;

    /**
     * Token 消耗统计。
     *
     * @param days 最近 N 天（含今天），默认 7，收敛到 [1, 90]
     * @param kbId 知识库 ID（可空，空表示全量）
     */
    @GetMapping("/token-usage")
    public Result<TokenUsageStatsVO> tokenUsage(@RequestParam(defaultValue = "7") int days,
                                                @RequestParam(required = false) Long kbId) {
        return Result.success(tokenUsageStatsService.stats(days, kbId));
    }
}
