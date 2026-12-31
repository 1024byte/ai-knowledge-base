package com.hai.aiknowledgebase.config;

import com.hai.aiknowledgebase.annotation.RequireGlobalAdmin;
import com.hai.aiknowledgebase.annotation.RequireKbRole;
import com.hai.aiknowledgebase.security.SecurityConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * <h2>端点鉴权覆盖审计</h2>
 *
 * <p>应用启动完成后扫描所有 {@code /api/**} 端点，统计「匿名白名单 / 已声明式鉴权 /
 * 未覆盖」三类数量，并把未覆盖清单按 Controller 分组打印，用于发现新增接口漏加
 * {@link RequireKbRole} 或 {@link RequireGlobalAdmin} 的情况。</p>
 *
 * <p>默认只告警不阻断启动；把 {@code kb.auth.audit.fail-fast} 设为 true 可在测试环境
 * 强制失败。</p>
 */
@Slf4j
@Component
public class KbAuthCoverageAuditor implements ApplicationRunner {

    private final RequestMappingHandlerMapping handlerMapping;

    @Value("${kb.auth.audit.fail-fast:false}")
    private boolean failFast;

    public KbAuthCoverageAuditor(
            @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping handlerMapping) {
        this.handlerMapping = handlerMapping;
    }

    @Override
    public void run(ApplicationArguments args) {
        AntPathMatcher matcher = new AntPathMatcher();
        int total = 0;
        int permitAll = 0;
        int annotated = 0;
        int uncovered = 0;
        Map<String, List<String>> uncoveredByController = new TreeMap<>();

        for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : handlerMapping.getHandlerMethods().entrySet()) {
            Set<String> apiPatterns = apiPatternsOf(entry.getKey());
            if (apiPatterns.isEmpty()) {
                continue;
            }
            total++;

            if (isPermitAll(matcher, apiPatterns)) {
                permitAll++;
                continue;
            }

            HandlerMethod handlerMethod = entry.getValue();
            if (isAnnotated(handlerMethod)) {
                annotated++;
                continue;
            }

            uncovered++;
            String endpoint = describe(entry.getKey(), apiPatterns);
            uncoveredByController
                    .computeIfAbsent(handlerMethod.getBeanType().getSimpleName(), key -> new ArrayList<>())
                    .add(endpoint);
        }

        log.info("[KbAuth] 端点 {} 个 | permitAll {} | 已注解 {} | 未覆盖 {}",
                total, permitAll, annotated, uncovered);
        uncoveredByController.forEach((controller, endpoints) ->
                log.warn("[KbAuth] 未覆盖: {} -> {}", controller, endpoints));

        if (failFast && uncovered > 0) {
            throw new IllegalStateException("存在 " + uncovered + " 个未声明鉴权的端点，请补充 @RequireKbRole");
        }
    }

    private Set<String> apiPatternsOf(RequestMappingInfo info) {
        Set<String> patterns = new LinkedHashSet<>(info.getPatternValues());
        return patterns.stream()
                .filter(pattern -> pattern.startsWith("/api/"))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private boolean isPermitAll(AntPathMatcher matcher, Set<String> apiPatterns) {
        for (String pattern : apiPatterns) {
            for (String permit : SecurityConfig.PERMIT_ALL) {
                if (matcher.match(permit, pattern)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isAnnotated(HandlerMethod handlerMethod) {
        return handlerMethod.hasMethodAnnotation(RequireKbRole.class)
                || handlerMethod.hasMethodAnnotation(RequireGlobalAdmin.class)
                || handlerMethod.getBeanType().isAnnotationPresent(RequireKbRole.class)
                || handlerMethod.getBeanType().isAnnotationPresent(RequireGlobalAdmin.class);
    }

    private String describe(RequestMappingInfo info, Set<String> apiPatterns) {
        String methods = info.getMethodsCondition().getMethods().isEmpty()
                ? "*"
                : info.getMethodsCondition().getMethods().iterator().next().name();
        return methods + " " + String.join(", ", apiPatterns);
    }
}
