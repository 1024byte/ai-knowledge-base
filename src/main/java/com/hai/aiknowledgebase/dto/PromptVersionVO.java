package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * <h2>Prompt 版本 VO</h2>
 *
 * <p>前端点击某个 template 查看版本历史时返回；含完整 content。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PromptVersionVO {

    private Long versionId;

    private Integer versionNo;

    private String content;

    private String changeSummary;

    /** DRAFT / APPLIED */
    private String state;

    private Boolean isDefault;

    private String createdByName;

    private LocalDateTime createdAt;
}
