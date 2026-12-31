package com.hai.aiknowledgebase.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * <h2>停用 / 启用账号请求</h2>
 */
@Data
public class AdminUserStatusRequest {

    /** active / disabled */
    @NotBlank(message = "状态不能为空")
    private String status;
}
