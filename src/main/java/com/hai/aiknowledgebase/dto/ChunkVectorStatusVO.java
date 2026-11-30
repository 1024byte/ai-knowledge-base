package com.hai.aiknowledgebase.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * <h2>片段向量化状态</h2>
 *
 * <p>用于「重新向量化」接口的受理响应与状态轮询接口，
 * 避免前端为获取状态而拉取整份片段正文列表。</p>
 */
@Data
public class ChunkVectorStatusVO {

    /** 片段主键 */
    private Long chunkId;

    /** 片段向量化状态：0=待处理, 1=处理中, 2=已完成, 3=失败 */
    private Integer vectorStatus;

    /** 片段向量化状态文案：pending / processing / completed / failed */
    private String vectorStatusText;

    /** 失败原因（成功/处理中为 null） */
    private String vectorError;

    /** 状态最后更新时间 */
    private LocalDateTime updatedAt;
}
