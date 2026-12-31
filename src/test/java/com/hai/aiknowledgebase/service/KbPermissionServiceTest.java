package com.hai.aiknowledgebase.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.entity.KbMember;
import com.hai.aiknowledgebase.entity.KnowledgeBase;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.KbMemberMapper;
import com.hai.aiknowledgebase.mapper.KnowledgeBaseMapper;
import com.hai.aiknowledgebase.mapper.UserMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("知识库权限服务单元测试")
class KbPermissionServiceTest {

    private static final Long USER_ID = 1L;
    private static final Long KB_ID = 10L;

    @Mock
    private KbMemberMapper kbMemberMapper;

    @Mock
    private KnowledgeBaseMapper knowledgeBaseMapper;

    @Mock
    private UserMapper userMapper;

    @InjectMocks
    private KbPermissionService kbPermissionService;

    @BeforeAll
    static void initMybatisPlus() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, KbMember.class);
        TableInfoHelper.initTableInfo(assistant, KnowledgeBase.class);
    }

    @Test
    @DisplayName("成员记录优先于创建者与公开库")
    void getRoleShouldPreferMemberRecord() {
        KbMember member = member(KB_ID, USER_ID, "ADMIN");
        when(kbMemberMapper.selectOne(any())).thenReturn(member);

        assertThat(kbPermissionService.getRole(USER_ID, KB_ID)).isEqualTo(Role.ADMIN);
        verify(knowledgeBaseMapper, never()).selectById(any());
    }

    @Test
    @DisplayName("无成员记录时创建者兜底为 OWNER")
    void getRoleShouldFallbackToOwner() {
        when(kbMemberMapper.selectOne(any())).thenReturn(null);
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(knowledgeBase(KB_ID, USER_ID, false));

        assertThat(kbPermissionService.getRole(USER_ID, KB_ID)).isEqualTo(Role.OWNER);
    }

    @Test
    @DisplayName("非创建者访问公开库得到 VIEWER")
    void getRoleShouldFallbackToPublicViewer() {
        when(kbMemberMapper.selectOne(any())).thenReturn(null);
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(knowledgeBase(KB_ID, 99L, true));

        assertThat(kbPermissionService.getRole(USER_ID, KB_ID)).isEqualTo(Role.VIEWER);
    }

    @Test
    @DisplayName("无成员、非创建者、非公开库时返回 null")
    void getRoleShouldReturnNullWhenNotVisible() {
        when(kbMemberMapper.selectOne(any())).thenReturn(null);
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(knowledgeBase(KB_ID, 99L, false));

        assertThat(kbPermissionService.getRole(USER_ID, KB_ID)).isNull();
    }

    @Test
    @DisplayName("批量角色按成员 > 创建者 > 公开库合并")
    void getRolesShouldMergeAllSources() {
        KnowledgeBase owned = knowledgeBase(1L, USER_ID, false);
        KnowledgeBase publicKb = knowledgeBase(2L, 99L, true);
        KnowledgeBase invisible = knowledgeBase(3L, 99L, false);
        when(knowledgeBaseMapper.selectList(any())).thenReturn(List.of(owned, publicKb, invisible));
        when(kbMemberMapper.selectList(any())).thenReturn(List.of(member(1L, USER_ID, "EDITOR")));

        Map<Long, Role> roles = kbPermissionService.getRoles(USER_ID, List.of(1L, 2L, 3L));

        assertThat(roles).containsEntry(1L, Role.EDITOR)
                .containsEntry(2L, Role.VIEWER)
                .doesNotContainKey(3L);
    }

    @Test
    @DisplayName("入参为空时批量角色返回空 Map 且不查库")
    void getRolesShouldReturnEmptyForBlankInput() {
        assertThat(kbPermissionService.getRoles(null, List.of(1L))).isEmpty();
        assertThat(kbPermissionService.getRoles(USER_ID, List.of())).isEmpty();
        verify(knowledgeBaseMapper, never()).selectList(any());
    }

    @Test
    @DisplayName("checkPermission 在权限不足时抛出 403")
    void checkPermissionShouldThrowWhenRoleInsufficient() {
        when(kbMemberMapper.selectOne(any())).thenReturn(member(KB_ID, USER_ID, "VIEWER"));

        assertThatThrownBy(() -> kbPermissionService.checkPermission(USER_ID, KB_ID, Role.EDITOR))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getCode())
                .isEqualTo(403);
    }

    @Test
    @DisplayName("全局管理员判定只认 users.role = ADMIN")
    void isGlobalAdminShouldCheckUserRole() {
        User admin = new User();
        admin.setId(USER_ID);
        admin.setRole("ADMIN");
        when(userMapper.selectById(USER_ID)).thenReturn(admin);

        assertThat(kbPermissionService.isGlobalAdmin(USER_ID)).isTrue();
        assertThat(kbPermissionService.isGlobalAdmin(null)).isFalse();

        User normal = new User();
        normal.setId(2L);
        normal.setRole("USER");
        when(userMapper.selectById(2L)).thenReturn(normal);
        assertThat(kbPermissionService.isGlobalAdmin(2L)).isFalse();
    }

    @Test
    @DisplayName("系统管理员在任意知识库上都按 OWNER 呈现")
    void getRoleShouldReturnOwnerForGlobalAdmin() {
        User admin = new User();
        admin.setId(USER_ID);
        admin.setRole("ADMIN");
        when(kbMemberMapper.selectOne(any())).thenReturn(null);
        when(knowledgeBaseMapper.selectById(KB_ID)).thenReturn(knowledgeBase(KB_ID, 99L, false));
        when(userMapper.selectById(USER_ID)).thenReturn(admin);

        assertThat(kbPermissionService.getRole(USER_ID, KB_ID)).isEqualTo(Role.OWNER);
    }

    @Test
    @DisplayName("系统管理员可见全部知识库")
    void getVisibleKbIdsShouldReturnAllForGlobalAdmin() {
        User admin = new User();
        admin.setId(USER_ID);
        admin.setRole("ADMIN");
        when(userMapper.selectById(USER_ID)).thenReturn(admin);
        when(knowledgeBaseMapper.selectList(any())).thenReturn(List.of(
                knowledgeBase(10L, 99L, false),
                knowledgeBase(11L, 98L, false)));

        assertThat(kbPermissionService.getVisibleKbIds(USER_ID)).containsExactlyInAnyOrder(10L, 11L);
    }

    @Test
    @DisplayName("系统管理员批量角色一律为 OWNER")
    void getRolesShouldReturnOwnerForGlobalAdmin() {
        User admin = new User();
        admin.setId(USER_ID);
        admin.setRole("ADMIN");
        when(userMapper.selectById(USER_ID)).thenReturn(admin);
        when(knowledgeBaseMapper.selectList(any())).thenReturn(List.of(knowledgeBase(10L, 99L, false)));

        assertThat(kbPermissionService.getRoles(USER_ID, List.of(10L)))
                .containsEntry(10L, Role.OWNER);
    }

    private KbMember member(Long kbId, Long userId, String role) {
        KbMember member = new KbMember();
        member.setKbId(kbId);
        member.setUserId(userId);
        member.setRole(role);
        return member;
    }

    private KnowledgeBase knowledgeBase(Long id, Long createdBy, boolean isPublic) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(id);
        kb.setCreatedBy(createdBy);
        kb.setIsPublic(isPublic);
        return kb;
    }
}
