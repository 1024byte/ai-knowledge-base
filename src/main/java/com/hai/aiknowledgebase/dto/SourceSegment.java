package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 命中知识片段
 *
 * <p>RAG 检索阶段命中并实际进入上下文的文档片段，包含片段正文、来源文档名、
 * 相关性分数和引用编号。{@code index} 对应提示词中给该片段标注的 [n] 编号，
 * 与 LLM 回答正文中的内联引用编号一一对应，供前端点击角标定位原文。
 * 供 /api/chat/sources/{messageId} 接口返回给前端展示参考来源。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SourceSegment {
    /** 引用编号，对应回答中的 [n]；从 1 开始 */
    private Integer index;
    private String content;
    /** 来源文件名（metadata.source） */
    private String source;
    /** 检索相关性分数（来自 RankedResult，非 metadata） */
    private double score;
    /** 来源文档数据库 ID（metadata.document_id），用于拼接预览链接；可能为 null */
    private Long docId;
    /** 片段在文档内的序号（metadata.chunk_index，0 基）；可能为 null */
    private Integer chunkIndex;
    /** 文档分类（metadata.category）；可能为 null */
    private String category;
    /** 原文预览地址（相对路径，如 /api/documents/123/content）；docId 缺失时为 null */
    private String previewUrl;
}