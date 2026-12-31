package com.hai.aiknowledgebase.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * <h2>管理员重置密码请求</h2>
 */
@Data
public class AdminUserPasswordRequest {

    @NotBlank(message = "密码不能为空")
    private String password;
}
