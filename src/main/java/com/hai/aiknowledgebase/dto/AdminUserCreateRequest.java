package com.hai.aiknowledgebase.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * <h2>系统管理员创建账号请求</h2>
 */
@Data
public class AdminUserCreateRequest {

    @NotBlank(message = "用户名不能为空")
    @Size(min = 3, max = 50, message = "用户名长度需在 3-50 之间")
    private String username;

    @NotBlank(message = "密码不能为空")
    private String password;

    @Email(message = "邮箱格式不正确")
    private String email;

    /** 系统角色：USER / ADMIN，缺省 USER */
    private String role;

    /** 默认知识库 ID：填了就以 VIEWER 身份加入该库，让新账号登录后立刻有内容可看 */
    private Long defaultKbId;
}
