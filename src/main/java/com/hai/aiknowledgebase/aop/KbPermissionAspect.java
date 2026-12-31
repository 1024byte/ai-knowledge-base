package com.hai.aiknowledgebase.aop;

import com.hai.aiknowledgebase.annotation.RequireGlobalAdmin;
import com.hai.aiknowledgebase.annotation.RequireKbRole;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.security.SecurityUtils;
import com.hai.aiknowledgebase.service.KbPermissionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * <h2>知识库权限切面</h2>
 *
 * <p>拦截 {@link RequireKbRole} 与 {@link RequireGlobalAdmin} 标注的方法，
 * 在业务逻辑执行前完成鉴权，避免「新增接口忘记手工调用 checkPermission」导致越权。</p>
 *
 * <h3>校验顺序</h3>
 * <ol>
 *   <li>未登录 → 401</li>
 *   <li>解析知识库 ID（分辨率见 {@link ResourceKbIdResolver}）</li>
 *   <li>全局管理员直通（注解 allowGlobalAdmin = true 时）</li>
 *   <li>{@link KbPermissionService#checkPermission} 判定角色，不足 → 403</li>
 * </ol>
 */
@Slf4j
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
@RequiredArgsConstructor
public class KbPermissionAspect {

    private final KbPermissionService kbPermissionService;
    private final KbIdResolver kbIdResolver;

    @Around("@annotation(requireKbRole) || @within(requireKbRole)")
    public Object checkKbRole(ProceedingJoinPoint joinPoint, RequireKbRole requireKbRole) throws Throwable {
        // @annotation 与 @within 共用绑定时，类上没有注解会绑定为 null，这里兜底解析
        if (requireKbRole == null) {
            requireKbRole = resolveAnnotation(joinPoint, RequireKbRole.class);
        }
        if (requireKbRole == null) {
            throw new IllegalStateException("缺少 @RequireKbRole 注解");
        }

        Long userId = SecurityUtils.getCurrentUserId();
        if (userId == null) {
            throw new BusinessException(401, "未登录");
        }

        Long kbId = kbIdResolver.resolve(joinPoint, requireKbRole);
        if (kbId == null) {
            // 全局作用域参数等场景，交由目标方法内的管理员规则裁决
            return joinPoint.proceed();
        }

        if (requireKbRole.allowGlobalAdmin() && kbPermissionService.isGlobalAdmin(userId)) {
            return joinPoint.proceed();
        }

        kbPermissionService.checkPermission(userId, kbId, requireKbRole.value());
        return joinPoint.proceed();
    }

    @Around("@annotation(requireGlobalAdmin) || @within(requireGlobalAdmin)")
    public Object checkGlobalAdmin(ProceedingJoinPoint joinPoint, RequireGlobalAdmin requireGlobalAdmin) throws Throwable {
        if (requireGlobalAdmin == null) {
            requireGlobalAdmin = resolveAnnotation(joinPoint, RequireGlobalAdmin.class);
        }
        if (requireGlobalAdmin == null) {
            throw new IllegalStateException("缺少 @RequireGlobalAdmin 注解");
        }

        Long userId = SecurityUtils.getCurrentUserId();
        if (userId == null) {
            throw new BusinessException(401, "未登录");
        }
        kbPermissionService.requireGlobalAdmin(userId);
        return joinPoint.proceed();
    }

    /**
     * 从方法签名或目标类上解析注解，兼容方法级与类级两种写法。
     */
    private <A extends java.lang.annotation.Annotation> A resolveAnnotation(ProceedingJoinPoint joinPoint, Class<A> type) {
        if (joinPoint.getSignature() instanceof MethodSignature signature) {
            A annotation = org.springframework.core.annotation.AnnotationUtils
                    .findAnnotation(signature.getMethod(), type);
            if (annotation != null) {
                return annotation;
            }
        }
        Object target = joinPoint.getTarget();
        return target == null ? null
                : org.springframework.core.annotation.AnnotationUtils.findAnnotation(target.getClass(), type);
    }
}
