package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 问答知识库范围选项
 *
 * <p>仅包含当前用户可见且已启用的知识库，用于智能问答的范围选择器。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class KnowledgeBaseOptionVO {
    private Long id;
    private String name;
}
