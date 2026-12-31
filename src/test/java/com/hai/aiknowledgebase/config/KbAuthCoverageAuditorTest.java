package com.hai.aiknowledgebase.config;

import com.hai.aiknowledgebase.annotation.RequireKbRole;
import com.hai.aiknowledgebase.common.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("端点鉴权覆盖审计单元测试")
class KbAuthCoverageAuditorTest {

    @Test
    @DisplayName("存在未注解端点时 fail-fast 抛异常")
    void shouldFailFastWhenEndpointUncovered() throws NoSuchMethodException {
        KbAuthCoverageAuditor auditor = auditor("/api/demo", "plain", true);
        assertThatThrownBy(() -> auditor.run(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未声明鉴权");
    }

    @Test
    @DisplayName("已注解端点不触发 fail-fast")
    void shouldPassWhenEndpointAnnotated() throws NoSuchMethodException {
        KbAuthCoverageAuditor auditor = auditor("/api/demo", "edit", true);
        assertThatCode(() -> auditor.run(null)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("白名单端点不参与未覆盖统计")
    void shouldIgnorePermitAllEndpoint() throws NoSuchMethodException {
        KbAuthCoverageAuditor auditor = auditor("/api/auth/login", "plain", true);
        assertThatCode(() -> auditor.run(null)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("默认只告警不阻断启动")
    void shouldNotFailFastByDefault() throws NoSuchMethodException {
        KbAuthCoverageAuditor auditor = auditor("/api/demo", "plain", false);
        assertThatCode(() -> auditor.run(null)).doesNotThrowAnyException();
    }

    private KbAuthCoverageAuditor auditor(String path, String methodName, boolean failFast)
            throws NoSuchMethodException {
        RequestMappingHandlerMapping mapping = mock(RequestMappingHandlerMapping.class);
        RequestMappingInfo info = RequestMappingInfo.paths(path).methods(RequestMethod.GET).build();
        HandlerMethod handlerMethod = new HandlerMethod(new DemoController(),
                DemoController.class.getDeclaredMethod(methodName));
        when(mapping.getHandlerMethods()).thenReturn(Map.of(info, handlerMethod));

        KbAuthCoverageAuditor auditor = new KbAuthCoverageAuditor(mapping);
        ReflectionTestUtils.setField(auditor, "failFast", failFast);
        return auditor;
    }

    @SuppressWarnings("unused")
    private static class DemoController {

        public void plain() {
        }

        @RequireKbRole(Role.EDITOR)
        public void edit() {
        }
    }
}
