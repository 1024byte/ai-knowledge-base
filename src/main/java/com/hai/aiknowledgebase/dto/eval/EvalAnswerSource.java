package com.hai.aiknowledgebase.dto.eval;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 评测模型答案的引用映射：[n] 编号 → 实际送入提示词的子切片。
 *
 * <p>编号按提示词上下文顺序分配（含父块合并与三明治重排），与召回排名不是一回事，
 * 因此必须随答案一起落库，才能让 Case 明细核对引用是否准确。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EvalAnswerSource {

    /** 提示词中的引用编号，对应答案正文里的 [n] */
    private Integer index;

    /** 对应的原始子切片 ID（父块合并单元按子切片逐个编号） */
    private Long chunkId;

    private Long documentId;

    /** 片段来源文件名 */
    private String source;
}
