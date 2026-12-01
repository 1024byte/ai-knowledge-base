package com.hai.aiknowledgebase.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@AllArgsConstructor
public class ChatSessionDTO {
    private String sessionId;
    private String preview;        // 最后一条消息摘要（前20字）
    private LocalDateTime lastActiveTime;
    /** 该会话最近一次问答使用的知识库 ID；null 表示全部可见知识库 */
    private Long kbId;
}