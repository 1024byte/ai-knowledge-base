package com.hai.aiknowledgebase.dto;

import lombok.Data;

/**
 * 问答请求
 *
 * <p>检索参数（topK、minScore）不由前端传入，统一由服务端参数管理
 * （retrieval.topK / retrieval.vectorMinScore）控制，避免绕过运维调优或传入越界值。</p>
 */
@Data
public class ChatRequest {
    private String sessionId;
    private String question;

    /** 知识库 ID，用于检索/问答数据隔离；不传时在用户可见知识库范围内检索 */
    private Long kbId;
}