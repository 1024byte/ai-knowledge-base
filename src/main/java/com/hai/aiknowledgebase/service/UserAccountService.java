package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.AdminUserCreateRequest;
import com.hai.aiknowledgebase.dto.AdminUserVO;
import com.hai.aiknowledgebase.dto.ChangePasswordRequest;
import com.hai.aiknowledgebase.dto.PageResult;
import com.hai.aiknowledgebase.entity.KbMember;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.KbMemberMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeBaseMapper;
import com.hai.aiknowledgebase.mapper.UserMapper;
import com.hai.aiknowledgebase.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * <h2>账号管理服务</h2>
 *
 * <p>负责系统级账号的生命周期：创建、列表、停用/启用、调整系统角色、重置密码，
 * 以及用户本人的修改密码。</p>
 *
 * <p>所有管理类操作都要求调用者是系统管理员（控制器切面 + 本层校验双重保护）。
 * 停用、改角色、改密都会撤销该账号的全部 refresh token，配合
 * {@code AuthSessionService} 让旧 access token 在秒级失效。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserAccountService {

    private static final String ROLE_ADMIN = "ADMIN";
    private static final String ROLE_USER = "USER";
    private static final String STATUS_ACTIVE = "active";
    private static final String STATUS_DISABLED = "disabled";
    private static final int MIN_PASSWORD_LENGTH = 8;

    private final UserMapper userMapper;
    private final KbMemberMapper kbMemberMapper;
    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final PasswordEncoder passwordEncoder;
    private final RefreshTokenService refreshTokenService;
    private final KbPermissionService kbPermissionService;

    // ======================== 查询 ========================

    /**
     * 分页查询账号，支持按用户名/邮箱模糊搜索与角色、状态过滤。
     */
    public PageResult<AdminUserVO> list(String keyword, String role, String status, int page, int size) {
        requireAdmin();

        int pageNo = Math.max(page, 1);
        int pageSize = size <= 0 || size > 100 ? 20 : size;

        LambdaQueryWrapper<User> wrapper = new LambdaQueryWrapper<>();
        String kw = keyword == null ? null : keyword.trim();
        if (kw != null && !kw.isEmpty()) {
            wrapper.and(q -> q.like(User::getUsername, kw).or().like(User::getEmail, kw));
        }
        if (role != null && !role.isBlank()) {
            wrapper.eq(User::getRole, normalizeRole(role));
        }
        if (status != null && !status.isBlank()) {
            wrapper.eq(User::getStatus, normalizeStatus(status));
        }
        wrapper.orderByDesc(User::getCreateTime);

        Page<User> result = userMapper.selectPage(new Page<>(pageNo, pageSize), wrapper);
        Map<Long, Long> kbCounts = countKbMembers(result.getRecords().stream().map(User::getId).toList());

        List<AdminUserVO> items = result.getRecords().stream()
                .map(user -> toVO(user, kbCounts.getOrDefault(user.getId(), 0L)))
                .toList();
        return new PageResult<>(items, result.getTotal(), pageNo, pageSize);
    }

    // ======================== 创建 ========================

    /**
     * 创建账号，可选地以只读身份加入一个默认知识库。
     */
    @Transactional
    public AdminUserVO create(AdminUserCreateRequest request) {
        requireAdmin();
        Long operatorId = SecurityUtils.getCurrentUserId();

        String username = request.getUsername() == null ? "" : request.getUsername().trim();
        if (username.length() < 3 || username.length() > 50) {
            throw new BusinessException(400, "用户名长度需在 3-50 之间");
        }
        if (userMapper.selectCount(new LambdaQueryWrapper<User>().eq(User::getUsername, username)) > 0) {
            throw new BusinessException(409, "用户名已存在");
        }
        validatePassword(request.getPassword());
        String role = request.getRole() == null || request.getRole().isBlank()
                ? ROLE_USER : normalizeRole(request.getRole());
        Long defaultKbId = request.getDefaultKbId();
        if (defaultKbId != null && knowledgeBaseMapper.selectById(defaultKbId) == null) {
            throw new BusinessException(404, "默认知识库不存在");
        }

        User user = new User();
        user.setUsername(username);
        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setEmail(request.getEmail());
        user.setRole(role);
        user.setStatus(STATUS_ACTIVE);
        userMapper.insert(user);

        if (defaultKbId != null) {
            KbMember member = new KbMember();
            member.setKbId(defaultKbId);
            member.setUserId(user.getId());
            member.setRole(Role.VIEWER.getCode());
            member.setCreatedBy(operatorId);
            kbMemberMapper.insert(member);
        }

        log.info("创建账号: userId={}, username={}, role={}, defaultKbId={}",
                user.getId(), username, role, defaultKbId);
        return toVO(user, defaultKbId == null ? 0L : 1L);
    }

    // ======================== 状态 ========================

    /**
     * 停用 / 启用账号。停用会立即撤销该账号所有设备的登录态。
     */
    @Transactional
    public void updateStatus(Long id, String status) {
        requireAdmin();
        String target = normalizeStatus(status);
        User user = requireUser(id);

        if (Objects.equals(id, SecurityUtils.getCurrentUserId())) {
            throw new BusinessException(400, "不能修改自己的账号状态");
        }
        if (STATUS_DISABLED.equals(target) && ROLE_ADMIN.equals(user.getRole())) {
            requireNotLastActiveAdmin("至少保留一名启用状态的系统管理员");
        }

        user.setStatus(target);
        userMapper.updateById(user);
        if (STATUS_DISABLED.equals(target)) {
            refreshTokenService.revokeAllDevices(id);
        }
        log.info("账号状态变更: userId={}, status={}", id, target);
    }

    // ======================== 角色 ========================

    /**
     * 调整系统角色（USER / ADMIN）。变更后强制该账号重新登录以刷新角色。
     */
    @Transactional
    public void updateRole(Long id, String role) {
        requireAdmin();
        String target = normalizeRole(role);
        User user = requireUser(id);

        if (Objects.equals(id, SecurityUtils.getCurrentUserId()) && !ROLE_ADMIN.equals(target)) {
            throw new BusinessException(400, "不能降级自己的系统角色");
        }
        if (ROLE_ADMIN.equals(user.getRole()) && !ROLE_ADMIN.equals(target)) {
            requireNotLastActiveAdmin("至少保留一名启用状态的系统管理员");
        }

        user.setRole(target);
        userMapper.updateById(user);
        refreshTokenService.revokeAllDevices(id);
        log.info("系统角色变更: userId={}, role={}", id, target);
    }

    // ======================== 密码 ========================

    /**
     * 管理员重置指定账号的密码。
     */
    @Transactional
    public void resetPassword(Long id, String password) {
        requireAdmin();
        User user = requireUser(id);
        validatePassword(password);

        user.setPassword(passwordEncoder.encode(password));
        userMapper.updateById(user);
        refreshTokenService.revokeAllDevices(id);
        log.info("重置密码: userId={}", id);
    }

    /**
     * 用户本人修改密码，成功后所有设备都需要重新登录。
     */
    @Transactional
    public void changeOwnPassword(Long userId, ChangePasswordRequest request) {
        if (userId == null) {
            throw new BusinessException(401, "未登录");
        }
        User user = requireUser(userId);
        if (!passwordEncoder.matches(request.getOldPassword(), user.getPassword())) {
            throw new BusinessException(400, "原密码不正确");
        }
        if (Objects.equals(request.getOldPassword(), request.getNewPassword())) {
            throw new BusinessException(400, "新密码不能与原密码相同");
        }
        validatePassword(request.getNewPassword());

        user.setPassword(passwordEncoder.encode(request.getNewPassword()));
        userMapper.updateById(user);
        refreshTokenService.revokeAllDevices(userId);
        log.info("修改密码: userId={}", userId);
    }

    // ======================== 内部方法 ========================

    private void requireAdmin() {
        Long userId = SecurityUtils.getCurrentUserId();
        if (userId == null) {
            throw new BusinessException(401, "未登录");
        }
        kbPermissionService.requireGlobalAdmin(userId);
    }

    private User requireUser(Long id) {
        User user = id == null ? null : userMapper.selectById(id);
        if (user == null) {
            throw new BusinessException(404, "账号不存在");
        }
        return user;
    }

    private Map<Long, Long> countKbMembers(List<Long> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return kbMemberMapper.selectList(new LambdaQueryWrapper<KbMember>().in(KbMember::getUserId, userIds))
                .stream()
                .collect(Collectors.groupingBy(KbMember::getUserId, Collectors.counting()));
    }

    private long countActiveAdmins() {
        Long count = userMapper.selectCount(new LambdaQueryWrapper<User>()
                .eq(User::getRole, ROLE_ADMIN)
                .eq(User::getStatus, STATUS_ACTIVE));
        return count == null ? 0 : count;
    }

    private void requireNotLastActiveAdmin(String message) {
        if (countActiveAdmins() <= 1) {
            throw new BusinessException(400, message);
        }
    }

    private String normalizeRole(String role) {
        String value = role == null ? "" : role.trim().toUpperCase();
        if (!ROLE_USER.equals(value) && !ROLE_ADMIN.equals(value)) {
            throw new BusinessException(400, "系统角色只能是 USER 或 ADMIN");
        }
        return value;
    }

    private String normalizeStatus(String status) {
        String value = status == null ? "" : status.trim().toLowerCase();
        if (!STATUS_ACTIVE.equals(value) && !STATUS_DISABLED.equals(value)) {
            throw new BusinessException(400, "账号状态只能是 active 或 disabled");
        }
        return value;
    }

    private void validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new BusinessException(400, "密码长度至少 8 位");
        }
        boolean hasLetter = password.chars().anyMatch(Character::isLetter);
        boolean hasDigit = password.chars().anyMatch(Character::isDigit);
        if (!hasLetter || !hasDigit) {
            throw new BusinessException(400, "密码需同时包含字母和数字");
        }
    }

    private AdminUserVO toVO(User user, long kbCount) {
        return AdminUserVO.builder()
                .id(user.getId())
                .username(user.getUsername())
                .email(user.getEmail())
                .role(user.getRole())
                .status(user.getStatus())
                .kbCount(kbCount)
                .createTime(user.getCreateTime())
                .build();
    }
}
