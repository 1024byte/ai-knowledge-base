package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.hai.aiknowledgebase.mapper.handler.JsonbHandlers;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/** 评测基线。基线只引用运行，不复制指标。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName(value = "eval_baseline", autoResultMap = true)
public class EvalBaseline {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long datasetId;
    private Long runId;
    private String name;
    private String remark;

    @TableField(value = "tags", typeHandler = JsonbHandlers.StringList.class)
    private List<String> tags;

    /** MANUAL / AUTO_RELEASE */
    private String source;

    /** ACTIVE / ARCHIVED */
    private String status;

    private Boolean isDefault;

    private Long createdBy;
    private String createdByName;
    private LocalDateTime createdAt;
    private LocalDateTime archivedAt;
}
