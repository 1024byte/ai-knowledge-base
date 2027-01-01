package com.hai.aiknowledgebase.service;

import com.hai.aiknowledgebase.dto.AdminUserCreateRequest;
import com.hai.aiknowledgebase.dto.ChangePasswordRequest;
import com.hai.aiknowledgebase.entity.KbMember;
import com.hai.aiknowledgebase.entity.KnowledgeBase;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.KbMemberMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeBaseMapper;
import com.hai.aiknowledgebase.mapper.UserMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("账号管理服务测试")
class UserAccountServiceTest {

    private static final Long OPERATOR_ID = 1L;

    @Mock
    private UserMapper userMapper;

    @Mock
    private KbMemberMapper kbMemberMapper;

    @Mock
    private KnowledgeBaseMapper knowledgeBaseMapper;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private RefreshTokenService refreshTokenService;

    @Mock
    private KbPermissionService kbPermissionService;

    @InjectMocks
    private UserAccountService userAccountService;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(OPERATOR_ID, null, Collections.emptyList()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("弱密码不允许创建账号")
    void createShouldRejectWeakPassword() {
        AdminUserCreateRequest request = createRequest("zhangsan", "abc123", "USER");
        when(userMapper.selectCount(any())).thenReturn(0L);

        assertThatThrownBy(() -> userAccountService.create(request))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("密码长度至少 8 位");
        verify(userMapper, never()).insert(any(User.class));
    }

    @Test
    @DisplayName("纯数字或纯字母密码同样被拒绝")
    void createShouldRejectPasswordWithoutBothKinds() {
        AdminUserCreateRequest request = createRequest("zhangsan", "12345678", "USER");
        when(userMapper.selectCount(any())).thenReturn(0L);

        assertThatThrownBy(() -> userAccountService.create(request))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("字母和数字");
    }

    @Test
    @DisplayName("用户名重复返回 409")
    void createShouldRejectDuplicateUsername() {
        AdminUserCreateRequest request = createRequest("zhangsan", "abc12345", "USER");
        when(userMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> userAccountService.create(request))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(409);
    }

    @Test
    @DisplayName("创建成功：系统角色缺省 USER、状态 active")
    void createShouldSucceedWithDefaults() {
        AdminUserCreateRequest request = createRequest("zhangsan", "abc12345", null);
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(passwordEncoder.encode("abc12345")).thenReturn("hashed");

        var vo = userAccountService.create(request);

        assertThat(vo.getRole()).isEqualTo("USER");
        assertThat(vo.getStatus()).isEqualTo("active");
        assertThat(vo.getUsername()).isEqualTo("zhangsan");
    }

    @Test
    @DisplayName("未选默认知识库：不写入成员、所属知识库数为 0")
    void createShouldNotJoinAnyKbByDefault() {
        AdminUserCreateRequest request = createRequest("zhangsan", "abc12345", "USER");
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(passwordEncoder.encode("abc12345")).thenReturn("hashed");
        when(userMapper.insert(any(User.class))).thenReturn(1);

        var vo = userAccountService.create(request);

        assertThat(vo.getKbCount()).isZero();
        verify(kbMemberMapper, never()).insert(any(KbMember.class));
    }

    @Test
    @DisplayName("指定默认知识库：以只读身份写入成员并计入所属知识库数")
    void createShouldJoinDefaultKbAsViewer() {
        AdminUserCreateRequest request = createRequest("lisi", "abc12345", "USER");
        request.setDefaultKbId(9L);
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(passwordEncoder.encode("abc12345")).thenReturn("hashed");
        when(knowledgeBaseMapper.selectById(9L)).thenReturn(knowledgeBase(9L));
        when(userMapper.insert(any(User.class))).thenAnswer(invocation -> {
            ((User) invocation.getArgument(0)).setId(20L);
            return 1;
        });

        var vo = userAccountService.create(request);

        ArgumentCaptor<KbMember> captor = ArgumentCaptor.forClass(KbMember.class);
        verify(kbMemberMapper).insert(captor.capture());
        KbMember member = captor.getValue();
        assertThat(member.getKbId()).isEqualTo(9L);
        assertThat(member.getUserId()).isEqualTo(20L);
        assertThat(member.getRole()).isEqualTo("VIEWER");
        assertThat(member.getCreatedBy()).isEqualTo(OPERATOR_ID);
        assertThat(vo.getKbCount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("默认知识库不存在：返回 404 且不创建账号")
    void createShouldRejectMissingDefaultKb() {
        AdminUserCreateRequest request = createRequest("lisi", "abc12345", "USER");
        request.setDefaultKbId(99L);
        when(userMapper.selectCount(any())).thenReturn(0L);
        when(knowledgeBaseMapper.selectById(99L)).thenReturn(null);

        assertThatThrownBy(() -> userAccountService.create(request))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(404);
        verify(userMapper, never()).insert(any(User.class));
        verify(kbMemberMapper, never()).insert(any(KbMember.class));
    }


    @Test
    @DisplayName("不能停用自己的账号")
    void updateStatusShouldRejectSelf() {
        User self = user(OPERATOR_ID, "admin", "ADMIN", "active");
        when(userMapper.selectById(OPERATOR_ID)).thenReturn(self);

        assertThatThrownBy(() -> userAccountService.updateStatus(OPERATOR_ID, "disabled"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不能修改自己");
    }

    @Test
    @DisplayName("不能停用最后一个启用的系统管理员")
    void updateStatusShouldProtectLastAdmin() {
        when(userMapper.selectById(2L)).thenReturn(user(2L, "admin2", "ADMIN", "active"));
        when(userMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> userAccountService.updateStatus(2L, "disabled"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("至少保留一名");
        verify(refreshTokenService, never()).revokeAllDevices(any());
    }

    @Test
    @DisplayName("停用普通账号：更新状态并撤销全部登录态")
    void updateStatusShouldRevokeSessions() {
        User target = user(3L, "viewer", "USER", "active");
        when(userMapper.selectById(3L)).thenReturn(target);

        userAccountService.updateStatus(3L, "disabled");

        assertThat(target.getStatus()).isEqualTo("disabled");
        verify(userMapper).updateById(target);
        verify(refreshTokenService).revokeAllDevices(3L);
    }

    @Test
    @DisplayName("不能降级自己的系统角色")
    void updateRoleShouldRejectSelfDemotion() {
        when(userMapper.selectById(OPERATOR_ID)).thenReturn(user(OPERATOR_ID, "admin", "ADMIN", "active"));

        assertThatThrownBy(() -> userAccountService.updateRole(OPERATOR_ID, "USER"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不能降级自己");
    }

    @Test
    @DisplayName("不能降级最后一个启用的系统管理员")
    void updateRoleShouldProtectLastAdmin() {
        when(userMapper.selectById(2L)).thenReturn(user(2L, "admin2", "ADMIN", "active"));
        when(userMapper.selectCount(any())).thenReturn(1L);

        assertThatThrownBy(() -> userAccountService.updateRole(2L, "USER"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("至少保留一名");
    }

    @Test
    @DisplayName("管理员重置密码后撤销该账号全部登录态")
    void resetPasswordShouldRevokeSessions() {
        User target = user(3L, "viewer", "USER", "active");
        when(userMapper.selectById(3L)).thenReturn(target);
        when(passwordEncoder.encode("newpass123")).thenReturn("new-hash");

        userAccountService.resetPassword(3L, "newpass123");

        assertThat(target.getPassword()).isEqualTo("new-hash");
        verify(refreshTokenService).revokeAllDevices(3L);
    }

    @Test
    @DisplayName("本人改密：原密码错误直接拒绝")
    void changeOwnPasswordShouldRejectWrongOldPassword() {
        User self = user(OPERATOR_ID, "admin", "ADMIN", "active");
        self.setPassword("old-hash");
        when(userMapper.selectById(OPERATOR_ID)).thenReturn(self);
        when(passwordEncoder.matches("wrong", "old-hash")).thenReturn(false);

        ChangePasswordRequest request = new ChangePasswordRequest();
        request.setOldPassword("wrong");
        request.setNewPassword("newpass123");

        assertThatThrownBy(() -> userAccountService.changeOwnPassword(OPERATOR_ID, request))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("原密码不正确");
        verify(refreshTokenService, never()).revokeAllDevices(any());
    }

    @Test
    @DisplayName("本人改密成功：写入新密码并踢掉所有设备")
    void changeOwnPasswordShouldSucceed() {
        User self = user(OPERATOR_ID, "admin", "ADMIN", "active");
        self.setPassword("old-hash");
        when(userMapper.selectById(OPERATOR_ID)).thenReturn(self);
        when(passwordEncoder.matches("oldpass123", "old-hash")).thenReturn(true);
        when(passwordEncoder.encode("newpass123")).thenReturn("new-hash");

        ChangePasswordRequest request = new ChangePasswordRequest();
        request.setOldPassword("oldpass123");
        request.setNewPassword("newpass123");

        userAccountService.changeOwnPassword(OPERATOR_ID, request);

        assertThat(self.getPassword()).isEqualTo("new-hash");
        verify(refreshTokenService).revokeAllDevices(eq(OPERATOR_ID));
    }

    @Test
    @DisplayName("列表查询需要系统管理员：非管理员直接 403")
    void listShouldRequireAdmin() {
        org.mockito.Mockito.doThrow(new BusinessException(403, "无权限操作，需全局管理员"))
                .when(kbPermissionService).requireGlobalAdmin(OPERATOR_ID);

        assertThatThrownBy(() -> userAccountService.list(null, null, null, 1, 20))
                .isInstanceOf(BusinessException.class)
                .extracting("code").isEqualTo(403);
    }

    private AdminUserCreateRequest createRequest(String username, String password, String role) {
        AdminUserCreateRequest request = new AdminUserCreateRequest();
        request.setUsername(username);
        request.setPassword(password);
        request.setRole(role);
        return request;
    }

    private KnowledgeBase knowledgeBase(Long id) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(id);
        kb.setName("默认库");
        return kb;
    }

    private User user(Long id, String username, String role, String status) {
        User user = new User();
        user.setId(id);
        user.setUsername(username);
        user.setRole(role);
        user.setStatus(status);
        user.setPassword("hash");
        return user;
    }
}
