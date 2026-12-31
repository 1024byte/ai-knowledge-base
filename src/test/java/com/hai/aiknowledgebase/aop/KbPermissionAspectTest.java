package com.hai.aiknowledgebase.aop;

import com.hai.aiknowledgebase.annotation.RequireGlobalAdmin;
import com.hai.aiknowledgebase.annotation.RequireKbRole;
import com.hai.aiknowledgebase.common.Role;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.security.SecurityUtils;
import com.hai.aiknowledgebase.service.KbPermissionService;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("知识库权限切面单元测试")
class KbPermissionAspectTest {

    @Mock
    private KbPermissionService kbPermissionService;

    @Mock
    private KbIdResolver kbIdResolver;

    @Mock
    private ProceedingJoinPoint joinPoint;

    @InjectMocks
    private KbPermissionAspect aspect;

    private MockedStatic<SecurityUtils> securityUtils;

    @BeforeEach
    void setUp() {
        securityUtils = mockStatic(SecurityUtils.class);
    }

    @AfterEach
    void tearDown() {
        securityUtils.close();
    }

    @Test
    @DisplayName("未登录直接 401，且不解析知识库")
    void shouldRejectAnonymous() {
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(null);

        assertThatThrownBy(() -> aspect.checkKbRole(joinPoint, requireKbRole()))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getCode())
                .isEqualTo(401);
        verify(kbIdResolver, never()).resolve(any(), any());
    }

    @Test
    @DisplayName("无法解析知识库 ID 时交给目标方法裁决")
    void shouldProceedWhenKbIdUnresolved() throws Throwable {
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        when(kbIdResolver.resolve(joinPoint, requireKbRole())).thenReturn(null);
        when(joinPoint.proceed()).thenReturn("ok");

        assertThat(aspect.checkKbRole(joinPoint, requireKbRole())).isEqualTo("ok");
        verify(kbPermissionService, never()).checkPermission(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("全局管理员直通，不再做知识库角色校验")
    void shouldBypassForGlobalAdmin() throws Throwable {
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        when(kbIdResolver.resolve(joinPoint, requireKbRole())).thenReturn(7L);
        when(kbPermissionService.isGlobalAdmin(1L)).thenReturn(true);
        when(joinPoint.proceed()).thenReturn("ok");

        assertThat(aspect.checkKbRole(joinPoint, requireKbRole())).isEqualTo("ok");
        verify(kbPermissionService, never()).checkPermission(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("普通用户按注解声明的角色校验")
    void shouldCheckDeclaredRole() throws Throwable {
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        when(kbIdResolver.resolve(joinPoint, requireKbRole())).thenReturn(7L);
        when(kbPermissionService.isGlobalAdmin(1L)).thenReturn(false);
        when(joinPoint.proceed()).thenReturn("ok");

        assertThat(aspect.checkKbRole(joinPoint, requireKbRole())).isEqualTo("ok");
        verify(kbPermissionService).checkPermission(1L, 7L, Role.EDITOR);
    }

    @Test
    @DisplayName("越权时抛出 403 且不执行业务方法")
    void shouldPropagateForbidden() throws Throwable {
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        when(kbIdResolver.resolve(joinPoint, requireKbRole())).thenReturn(7L);
        when(kbPermissionService.isGlobalAdmin(1L)).thenReturn(false);
        org.mockito.Mockito.doThrow(new BusinessException(403, "无权限访问该知识库"))
                .when(kbPermissionService).checkPermission(1L, 7L, Role.EDITOR);

        assertThatThrownBy(() -> aspect.checkKbRole(joinPoint, requireKbRole()))
                .isInstanceOf(BusinessException.class);
        verify(joinPoint, never()).proceed();
    }

    @Test
    @DisplayName("注解绑定为 null 时从方法签名兜底解析，不再抛 NPE")
    void shouldResolveAnnotationFromSignatureWhenBindingIsNull() throws Throwable {
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(1L);

        org.aspectj.lang.reflect.MethodSignature signature =
                org.mockito.Mockito.mock(org.aspectj.lang.reflect.MethodSignature.class);
        when(signature.getMethod()).thenReturn(AnnotatedSample.class.getMethod("search", Long.class));
        when(joinPoint.getSignature()).thenReturn(signature);
        when(kbIdResolver.resolve(any(), any())).thenReturn(7L);
        when(kbPermissionService.isGlobalAdmin(1L)).thenReturn(false);
        when(joinPoint.proceed()).thenReturn("ok");

        assertThat(aspect.checkKbRole(joinPoint, null)).isEqualTo("ok");
        verify(kbPermissionService).checkPermission(1L, 7L, Role.ADMIN);
    }

    /** 用于验证方法级注解兜底解析的样例。 */
    static class AnnotatedSample {
        @RequireKbRole(Role.ADMIN)
        public String search(Long kbId) {
            return "ok";
        }
    }

    @Test
    @DisplayName("全局管理员注解走 requireGlobalAdmin")
    void shouldRequireGlobalAdmin() throws Throwable {
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(1L);
        when(joinPoint.proceed()).thenReturn("ok");

        assertThat(aspect.checkGlobalAdmin(joinPoint, requireGlobalAdmin())).isEqualTo("ok");
        verify(kbPermissionService).requireGlobalAdmin(1L);
    }

    private RequireKbRole requireKbRole() {
        try {
            return Demo.class.getDeclaredMethod("edit", Long.class).getAnnotation(RequireKbRole.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    private RequireGlobalAdmin requireGlobalAdmin() {
        try {
            return Demo.class.getDeclaredMethod("admin").getAnnotation(RequireGlobalAdmin.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unused")
    private static class Demo {

        @RequireKbRole(Role.EDITOR)
        void edit(Long kbId) {
        }

        @RequireGlobalAdmin
        void admin() {
        }
    }
}
