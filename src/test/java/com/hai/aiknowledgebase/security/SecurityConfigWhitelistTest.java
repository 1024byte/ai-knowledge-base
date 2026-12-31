package com.hai.aiknowledgebase.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("匿名白名单守卫测试")
class SecurityConfigWhitelistTest {

    @Test
    @DisplayName("白名单不得包含调试接口与文档预览接口")
    void whitelistShouldNotExposeDebugOrDocumentEndpoints() {
        assertThat(SecurityConfig.PERMIT_ALL)
                .noneMatch(pattern -> pattern.contains("debug"))
                .noneMatch(pattern -> pattern.startsWith("/api/documents"))
                .noneMatch(pattern -> pattern.startsWith("/api/knowledge-documents"));
    }

    @Test
    @DisplayName("登录、刷新、登出保持匿名可用")
    void whitelistShouldKeepAuthEntrypoints() {
        assertThat(SecurityConfig.PERMIT_ALL)
                .contains("/api/auth/login", "/api/auth/refresh", "/api/auth/logout");
    }
}
