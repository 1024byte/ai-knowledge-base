package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HaiChatResponse {
    private String answer;
    private String sessionId;
    private String messageId;
    private List<String> sources;
    private long processingTimeMs;
    /** 命中知识片段（带引用编号与预览链接），供前端直接渲染引用来源，无需二次请求 */
    private List<SourceSegment> sourceSegments;
}