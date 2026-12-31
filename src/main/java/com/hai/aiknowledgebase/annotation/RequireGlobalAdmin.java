package com.hai.aiknowledgebase.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * <h2>全局管理员权限声明</h2>
 *
 * <p>标注在系统级接口（如模型配置写操作）上，由 {@code KbPermissionAspect} 校验
 * 当前登录用户的全局角色 {@code users.role} 是否为 {@code ADMIN}，不足直接抛 403。</p>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RequireGlobalAdmin {
}
