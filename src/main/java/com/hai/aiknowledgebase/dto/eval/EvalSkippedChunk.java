package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 生成任务中被跳过的片段明细。
 *
 * <p>用于前端在任务结束后弹窗告知「哪条片段被跳过、为什么被跳过」，
 * 避免用户只看到「跳过 N 个片段」却无从排查。</p>
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class EvalSkippedChunk {

    private Long documentId;

    /** 文档标题（无标题时用文件名） */
    private String documentName;

    private Long chunkId;

    /** 片段在文档内的序号，从 0 开始 */
    private Integer chunkIndex;

    /** 跳过原因：模型调用失败 / 未返回有效问题 / 质检未通过 */
    private String reason;

    /** 片段正文摘要，方便定位是哪段内容 */
    private String preview;
}
