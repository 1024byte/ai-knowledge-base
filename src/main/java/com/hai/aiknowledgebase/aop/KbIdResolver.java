package com.hai.aiknowledgebase.aop;

import com.hai.aiknowledgebase.annotation.KbResource;
import com.hai.aiknowledgebase.annotation.RequireKbRole;
import org.aspectj.lang.ProceedingJoinPoint;

/**
 * <h2>知识库 ID 解析器</h2>
 *
 * <p>把 {@link RequireKbRole} 声明的资源 ID 反查成所属知识库 ID，
 * 供 {@link KbPermissionAspect} 复用。</p>
 */
public interface KbIdResolver {

    /**
     * 是否支持该资源类型。
     *
     * @param resource 资源类型
     * @return true 表示可以解析
     */
    boolean supports(KbResource resource);

    /**
     * 解析知识库 ID。
     *
     * @param joinPoint 切点（用于读取方法参数）
     * @param annotation 权限注解
     * @return 知识库 ID；无法解析且允许全局作用域时返回 null
     */
    Long resolve(ProceedingJoinPoint joinPoint, RequireKbRole annotation);
}
