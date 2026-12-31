package com.hai.aiknowledgebase.controller;

import com.hai.aiknowledgebase.annotation.RequireGlobalAdmin;
import com.hai.aiknowledgebase.annotation.RequireKbRole;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.dto.KnowledgeBaseRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("敏感接口鉴权注解守卫测试")
class ControllerAuthAnnotationTest {

    @Test
    @DisplayName("创建知识库必须要求系统管理员，防止只读用户自建库提权")
    void createKnowledgeBaseShouldRequireGlobalAdmin() throws NoSuchMethodException {
        Method method = KnowledgeBaseController.class.getDeclaredMethod("create", KnowledgeBaseRequest.class);
        assertThat(method.getAnnotation(RequireGlobalAdmin.class)).isNotNull();
    }

    @Test
    @DisplayName("账号管理接口必须要求系统管理员")
    void adminUserEndpointsShouldRequireGlobalAdmin() throws NoSuchMethodException {
        assertAdminAnnotated("list", String.class, String.class, String.class, int.class, int.class);
        assertAdminAnnotated("create", com.hai.aiknowledgebase.dto.AdminUserCreateRequest.class);
        assertAdminAnnotated("updateStatus", Long.class,
                com.hai.aiknowledgebase.dto.AdminUserStatusRequest.class);
        assertAdminAnnotated("updateRole", Long.class,
                com.hai.aiknowledgebase.dto.AdminUserRoleRequest.class);
        assertAdminAnnotated("resetPassword", Long.class,
                com.hai.aiknowledgebase.dto.AdminUserPasswordRequest.class);
    }

    @Test
    @DisplayName("用户搜索必须要求目标知识库管理员，避免账号枚举")
    void userSearchShouldRequireKbAdmin() throws NoSuchMethodException {
        Method method = UserController.class.getDeclaredMethod("search", Long.class, String.class);
        RequireKbRole annotation = method.getAnnotation(RequireKbRole.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.value()).isEqualTo(Role.ADMIN);
    }

    @Test
    @DisplayName("旧的成员建号接口已删除，账号只能从账号管理创建")
    void memberCreateEndpointShouldBeRemoved() {
        assertThatThrownBy(() -> KbMemberController.class.getDeclaredMethod("createMember", Long.class,
                Object.class)).isInstanceOf(NoSuchMethodException.class);
    }

    private void assertAdminAnnotated(String name, Class<?>... parameterTypes) throws NoSuchMethodException {
        Method method = UserAdminController.class.getDeclaredMethod(name, parameterTypes);
        assertThat(method.getAnnotation(RequireGlobalAdmin.class))
                .as("UserAdminController#%s 必须带 @RequireGlobalAdmin", name)
                .isNotNull();
    }
}
