package com.hai.aiknowledgebase.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * <h2>文档父块实体</h2>
 *
 * <p>对应数据库表 {@code knowledge_document_parent_chunk}。父块是切片器按 Markdown 标题层级
 * 划分出的语义完整单元，一个父块被切成多个子切片，父块文本只在入库时存一份。</p>
 *
 * <h3>与子切片的关系</h3>
 * <ul>
 *   <li>{@code knowledge_document_chunk.parent_chunk_id} 指向本表主键</li>
 *   <li>子切片仍独立参与向量检索 / BM25 / 精排 / 评测 / 引用</li>
 *   <li>仅当同一父块命中达到阈值时，才用父块全文替代子切片拼入 LLM Prompt（Auto-Merging）</li>
 * </ul>
 *
 * @see KnowledgeDocumentChunk 子切片实体
 */
@Data
@TableName("knowledge_document_parent_chunk")
public class KnowledgeDocumentParentChunk {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 关联 knowledge_document.id，级联删除 */
    private Long documentId;

    /** 父块序号（从 0 开始，按文档顺序递增） */
    private Integer parentIndex;

    /** 父块全文（不含子切片的上下文前缀） */
    private String text;

    /** 父块 Token 估算值 */
    private Integer tokenCount;

    /** 父块起始标题路径，如 "第一章 > 1.1 概述"（可为空） */
    private String contextPrefix;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
