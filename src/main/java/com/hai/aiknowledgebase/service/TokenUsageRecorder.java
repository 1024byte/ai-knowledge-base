package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.entity.TokenUsageLog;
import com.hai.aiknowledgebase.mapper.TokenUsageLogMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Token 消耗计量记录器。
 *
 * <p>所有埋点统一走这里落库；任何异常内部吞掉，
 * 计量失败绝不能影响问答 / 精排 / 改写主流程。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TokenUsageRecorder {

    private final TokenUsageLogMapper tokenUsageLogMapper;

    public void record(TokenUsageLog row) {
        if (row == null) {
            return;
        }
        try {
            tokenUsageLogMapper.insert(row);
        } catch (Exception e) {
            log.warn("Token 计量落库失败: biz={}, err={}", row.getBizType(), e.getMessage());
        }
    }
}
