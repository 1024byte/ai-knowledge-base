package com.hai.aiknowledgebase.dto;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * <h2>账号管理列表项</h2>
 *
 * <p>仅暴露账号管理需要的字段，不包含密码哈希。</p>
 */
@Data
@Builder
public class AdminUserVO {

    private Long id;

    private String username;

    private String email;

    /** 系统角色：USER / ADMIN */
    private String role;

    /** 账号状态：active / disabled */
    private String status;

    /** 加入的知识库数量 */
    private long kbCount;

    private LocalDateTime createTime;
}
