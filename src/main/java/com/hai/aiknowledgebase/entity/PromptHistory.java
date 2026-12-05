package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * <h2>Prompt 操作历史实体</h2>
 *
 * <p>对应数据库表 {@code prompt_history}，审计 CREATE_VERSION / APPLY / ROLLBACK 三类操作。</p>
 */
@Data
@TableName("prompt_history")
public class PromptHistory {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 模板 key（冗余存储，方便过滤） */
    private String templateKey;

    /** 操作前版本号（首次 save 为 null） */
    private Integer fromVersion;

    /** 操作后版本号（rollback 时指向默认版本号） */
    private Integer toVersion;

    /** 操作类型：CREATE_VERSION / APPLY / ROLLBACK */
    private String action;

    /** 操作附记 */
    private String summary;

    private Long operatorId;

    private String operatorName;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime operateTime;
}
