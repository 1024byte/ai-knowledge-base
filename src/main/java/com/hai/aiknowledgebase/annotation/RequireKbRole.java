package com.hai.aiknowledgebase.annotation;

import com.hai.aiknowledgebase.common.Role;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * <h2>知识库级权限声明</h2>
 *
 * <p>标注在 Controller 方法（或类）上，由 {@code KbPermissionAspect} 在方法执行前
 * 校验当前登录用户在该知识库中是否具备所需角色，越权直接抛 403。</p>
 *
 * <h3>使用示例</h3>
 * <pre>{@code
 * @RequireKbRole(Role.EDITOR)
 * @PostMapping("/upload")
 * public Result<?> upload(@RequestParam Long kbId, ...) { ... }
 *
 * @RequireKbRole(value = Role.EDITOR, resource = KbResource.DOCUMENT)
 * @DeleteMapping("/{id}")
 * public Result<?> delete(@PathVariable Long id) { ... }
 * }</pre>
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface RequireKbRole {

    /** 所需的最低角色 */
    Role value() default Role.EDITOR;

    /** 方法参数指向的资源类型，决定如何反查知识库 ID */
    KbResource resource() default KbResource.KB;

    /** 资源 ID 的参数名；留空时使用 {@link KbResource#getDefaultIdParam()} */
    String idParam() default "";

    /** 是否允许全局管理员（users.role = ADMIN）直通 */
    boolean allowGlobalAdmin() default true;
}
