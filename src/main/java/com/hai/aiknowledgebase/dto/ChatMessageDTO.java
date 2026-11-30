package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class ChatMessageDTO {
    private String role;          // 'user' 或 'assistant'
    private String content;
    private LocalDateTime createTime;
    private List<String> sources;  // 仅文件名列表（旧格式，兼容保留）
    /** 结构化引用片段（含编号、正文快照、预览链接），历史消息回看时离线可用 */
    private List<SourceSegment> sourceSegments;
}