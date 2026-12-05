package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Token 消耗流水。
 *
 * <p>每次 LLM / Rerank 调用记录一条，供系统看板按业务类型、供应商、日期聚合。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("token_usage_log")
public class TokenUsageLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 业务类型：CHAT / RERANK / REWRITE / EVAL_GEN */
    private String bizType;

    /** 供应商：DASHSCOPE / OPENAI_COMPAT / OLLAMA / ONNX ... */
    private String provider;

    private String modelName;

    /** 是否为计费的云端调用（本地 Ollama / ONNX 为 false） */
    private Boolean isCloud;

    /** 是否为本地估算值（模型未返回 usage 时为 true） */
    private Boolean isEstimated;

    private Integer promptTokens;
    private Integer completionTokens;
    private Integer totalTokens;

    private Long latencyMs;

    private Boolean success;

    /** 回溯标识：sessionId / runId 等 */
    private String refId;

    @TableField("kb_id")
    private Long kbId;

    private String userId;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
