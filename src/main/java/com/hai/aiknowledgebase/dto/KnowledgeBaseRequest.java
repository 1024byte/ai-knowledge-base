package com.hai.aiknowledgebase.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * <h2>知识库创建/更新请求 DTO</h2>
 *
 * <p>合并知识库基本信息与高级配置参数，一次请求完成两张表的写入。</p>
 *
 * <h3>切片参数</h3>
 * <ul>
 *   <li>{@code inheritChunking=true}：切片长度/重叠长度使用参数管理中的全局值，
 *       此时 {@code chunkLength}、{@code overlapLength} 会被忽略并置空；</li>
 *   <li>{@code inheritChunking=false/null}：按显式值保存，创建时两个字段都必填。</li>
 * </ul>
 */
@Data
public class KnowledgeBaseRequest {

    @NotBlank(message = "知识库名称不能为空")
    private String name;

    private String description;

    /** 切片长度（token）；inheritChunking=true 时忽略，NULL 表示继承全局 */
    private Integer chunkLength;

    /** 重叠长度（token）；inheritChunking=true 时忽略，NULL 表示继承全局 */
    private Integer overlapLength;

    /** 是否使用参数管理全局切片参数（true=清空知识库级配置，改为继承） */
    private Boolean inheritChunking;

    /** 切片策略（AUTO/RECURSIVE/SENTENCE/PARAGRAPH/LINE），默认 AUTO */
    private String splitStrategy;
}
