package com.hai.aiknowledgebase.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * <h2>调整系统角色请求</h2>
 */
@Data
public class AdminUserRoleRequest {

    /** USER / ADMIN */
    @NotBlank(message = "角色不能为空")
    private String role;
}
