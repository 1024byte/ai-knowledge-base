package com.hai.aiknowledgebase.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hai.aiknowledgebase.entity.TokenUsageLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Token 消耗流水的聚合查询。
 *
 * <p>返回 {@code Map} 而非专用 DTO：聚合列随看板迭代变化频繁，
 * 由 {@code TokenUsageStatsService} 统一做类型收敛。</p>
 */
@Mapper
public interface TokenUsageLogMapper extends BaseMapper<TokenUsageLog> {

    /** 区间汇总：调用次数、云端 token、全部 token、估算条数。 */
    @Select("""
        <script>
        SELECT COUNT(*)                                                    AS calls,
               COALESCE(SUM(CASE WHEN is_cloud THEN total_tokens ELSE 0 END), 0) AS cloud_tokens,
               COALESCE(SUM(total_tokens), 0)                             AS all_tokens,
               COALESCE(SUM(CASE WHEN is_estimated THEN 1 ELSE 0 END), 0)  AS estimated_calls
        FROM token_usage_log
        WHERE create_time &gt;= #{start} AND create_time &lt; #{end}
        <if test="kbId != null"> AND kb_id = #{kbId} </if>
        </script>
        """)
    Map<String, Object> selectSummary(@Param("start") LocalDateTime start,
                                      @Param("end") LocalDateTime end,
                                      @Param("kbId") Long kbId);

    /** 按业务类型聚合（含平均耗时）。 */
    @Select("""
        <script>
        SELECT biz_type                                                   AS biz_type,
               COUNT(*)                                                   AS calls,
               COALESCE(SUM(total_tokens), 0)                             AS total_tokens,
               COALESCE(SUM(CASE WHEN is_cloud THEN total_tokens ELSE 0 END), 0) AS cloud_tokens,
               COALESCE(CAST(ROUND(AVG(latency_ms)) AS BIGINT), 0)        AS avg_latency_ms
        FROM token_usage_log
        WHERE create_time &gt;= #{start} AND create_time &lt; #{end}
        <if test="kbId != null"> AND kb_id = #{kbId} </if>
        GROUP BY biz_type
        ORDER BY total_tokens DESC
        </script>
        """)
    List<Map<String, Object>> selectByBiz(@Param("start") LocalDateTime start,
                                          @Param("end") LocalDateTime end,
                                          @Param("kbId") Long kbId);

    /** 按供应商聚合。 */
    @Select("""
        <script>
        SELECT COALESCE(provider, 'UNKNOWN')                              AS provider,
               COUNT(*)                                                   AS calls,
               COALESCE(SUM(total_tokens), 0)                             AS total_tokens
        FROM token_usage_log
        WHERE create_time &gt;= #{start} AND create_time &lt; #{end}
        <if test="kbId != null"> AND kb_id = #{kbId} </if>
        GROUP BY COALESCE(provider, 'UNKNOWN')
        ORDER BY total_tokens DESC
        </script>
        """)
    List<Map<String, Object>> selectByProvider(@Param("start") LocalDateTime start,
                                               @Param("end") LocalDateTime end,
                                               @Param("kbId") Long kbId);

    /** 按天聚合趋势。 */
    @Select("""
        <script>
        SELECT TO_CHAR(create_time, 'YYYY-MM-DD')                          AS stat_date,
               COUNT(*)                                                   AS calls,
               COALESCE(SUM(total_tokens), 0)                             AS total_tokens
        FROM token_usage_log
        WHERE create_time &gt;= #{start} AND create_time &lt; #{end}
        <if test="kbId != null"> AND kb_id = #{kbId} </if>
        GROUP BY TO_CHAR(create_time, 'YYYY-MM-DD')
        ORDER BY stat_date
        </script>
        """)
    List<Map<String, Object>> selectDaily(@Param("start") LocalDateTime start,
                                          @Param("end") LocalDateTime end,
                                          @Param("kbId") Long kbId);
}
