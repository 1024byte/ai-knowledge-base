package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * <h2>Prompt 模板主表实体</h2>
 *
 * <p>对应数据库表 {@code prompt_template}，定义一个 Prompt 模板的逻辑身份
 * （如 {@code rag.system}、{@code rewrite.system}）。具体内容存储在
 * {@link PromptVersion} 中，每个 template 可有多个版本快照。</p>
 */
@Data
@TableName("prompt_template")
public class PromptTemplate {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** Prompt 唯一键，运行时通过 {@code PromptValueProvider.getText(key, fallback)} 读取 */
    private String promptKey;

    /** 中文名，前端展示 */
    private String name;

    /** 分类（前端按 category 折叠展示，如 RAG问答 / 查询改写） */
    private String category;

    private String description;

    /** 占位符说明，如 "{context},{question}" */
    private String variables;

    private Integer sortOrder;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
