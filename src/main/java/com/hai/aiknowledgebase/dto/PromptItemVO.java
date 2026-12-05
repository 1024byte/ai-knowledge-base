package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * <h2>Prompt 列表项 VO</h2>
 *
 * <p>用于 Prompt 模板管理页面的聚合展示：一个 template 一行，合并
 * 当前 APPLIED 版本号 + 最新 DRAFT 版本号 + APPLIED 内容预览。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PromptItemVO {

    private Long templateId;

    private String promptKey;

    private String name;

    private String category;

    private String description;

    private String variables;

    private Integer sortOrder;

    /** 当前生产生效版本号（无 APPLIED 时为 null，此时运行时走 Java 硬编码兜底） */
    private Integer appliedVersionNo;

    /** 生产版本内容（截断为预览，避免列表卡 DOM） */
    private String appliedContentPreview;

    /** 是否有未应用的 DRAFT 版本 */
    private Boolean hasDraft;

    /** 最新 DRAFT 版本号（用于「应用」按钮定位） */
    private Integer latestDraftVersionNo;

    /** 生产版本创建时间 */
    private LocalDateTime appliedAt;
}
