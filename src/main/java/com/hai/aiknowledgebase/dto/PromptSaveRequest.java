package com.hai.aiknowledgebase.dto;

import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * <h2>Prompt 保存请求体</h2>
 *
 * <pre>{@code
 * POST /api/prompts/save
 * {
 *   "templateKey": "rag.system",
 *   "content": "...完整 prompt 内容...",
 *   "changeSummary": "调整引用编号规则"
 * }
 * }</pre>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PromptSaveRequest {

    @NotNull(message = "promptKey 不能为空")
    private String templateKey;

    @NotNull(message = "content 不能为空")
    private String content;

    /** 可选，改动摘要，帮助将来回忆 */
    private String changeSummary;
}
