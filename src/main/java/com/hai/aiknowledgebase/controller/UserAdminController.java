package com.hai.aiknowledgebase.controller;

import com.hai.aiknowledgebase.annotation.RequireGlobalAdmin;
import com.hai.aiknowledgebase.common.Result;
import com.hai.aiknowledgebase.dto.AdminUserCreateRequest;
import com.hai.aiknowledgebase.dto.AdminUserPasswordRequest;
import com.hai.aiknowledgebase.dto.AdminUserRoleRequest;
import com.hai.aiknowledgebase.dto.AdminUserStatusRequest;
import com.hai.aiknowledgebase.dto.AdminUserVO;
import com.hai.aiknowledgebase.dto.PageResult;
import com.hai.aiknowledgebase.service.UserAccountService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * <h2>账号管理接口（系统管理员）</h2>
 *
 * <table>
 *   <tr><th>方法</th><th>路径</th><th>说明</th></tr>
 *   <tr><td>GET</td><td>/api/admin/users</td><td>分页查询账号</td></tr>
 *   <tr><td>POST</td><td>/api/admin/users</td><td>创建账号（可选默认知识库，以只读身份加入）</td></tr>
 *   <tr><td>PUT</td><td>/api/admin/users/{id}/status</td><td>停用 / 启用</td></tr>
 *   <tr><td>PUT</td><td>/api/admin/users/{id}/role</td><td>调整系统角色</td></tr>
 *   <tr><td>PUT</td><td>/api/admin/users/{id}/password</td><td>重置密码</td></tr>
 * </table>
 */
@Slf4j
@RestController
@RequestMapping("/api/admin/users")
@RequiredArgsConstructor
public class UserAdminController {

    private final UserAccountService userAccountService;

    @RequireGlobalAdmin
    @GetMapping
    public Result<PageResult<AdminUserVO>> list(@RequestParam(required = false) String keyword,
                                                @RequestParam(required = false) String role,
                                                @RequestParam(required = false) String status,
                                                @RequestParam(defaultValue = "1") int page,
                                                @RequestParam(defaultValue = "20") int size) {
        return Result.success(userAccountService.list(keyword, role, status, page, size));
    }

    @RequireGlobalAdmin
    @PostMapping
    public Result<AdminUserVO> create(@Valid @RequestBody AdminUserCreateRequest request) {
        log.info("创建账号请求: username={}", request.getUsername());
        return Result.success(userAccountService.create(request));
    }

    @RequireGlobalAdmin
    @PutMapping("/{id}/status")
    public Result<Void> updateStatus(@PathVariable Long id,
                                     @Valid @RequestBody AdminUserStatusRequest request) {
        userAccountService.updateStatus(id, request.getStatus());
        return Result.success();
    }

    @RequireGlobalAdmin
    @PutMapping("/{id}/role")
    public Result<Void> updateRole(@PathVariable Long id,
                                   @Valid @RequestBody AdminUserRoleRequest request) {
        userAccountService.updateRole(id, request.getRole());
        return Result.success();
    }

    @RequireGlobalAdmin
    @PutMapping("/{id}/password")
    public Result<Void> resetPassword(@PathVariable Long id,
                                      @Valid @RequestBody AdminUserPasswordRequest request) {
        userAccountService.resetPassword(id, request.getPassword());
        return Result.success();
    }
}
