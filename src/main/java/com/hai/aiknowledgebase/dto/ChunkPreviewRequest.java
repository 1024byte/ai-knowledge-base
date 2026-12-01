package com.hai.aiknowledgebase.dto;

import lombok.Data;

/**
 * 切片预览请求：用给定文本与参数试切，验证切块效果。
 */
@Data
public class ChunkPreviewRequest {

    /** 待试切的示例文本 */
    private String text;

    /** 切片长度（token），为空则取参数管理全局值 */
    private Integer chunkLength;

    /** 重叠长度（token），为空则取参数管理全局值 */
    private Integer overlapLength;

    /** 切片策略（AUTO/RECURSIVE/SENTENCE/PARAGRAPH/LINE），为空按 AUTO */
    private String splitStrategy;

    /** 最多返回多少个切片，默认 20 */
    private Integer limit;
}
