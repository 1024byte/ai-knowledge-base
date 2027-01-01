package com.hai.aiknowledgebase.security;

import com.hai.aiknowledgebase.entity.RefreshToken;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.mapper.UserMapper;
import com.hai.aiknowledgebase.service.RefreshTokenService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("会话有效性判定测试")
class AuthSessionServiceTest {

    @Mock
    private UserMapper userMapper;

    @Mock
    private RefreshTokenService refreshTokenService;

    @InjectMocks
    private AuthSessionService authSessionService;

    @Test
    @DisplayName("账号被停用后会话立即失效")
    void disabledUserShouldInvalidateSession() {
        when(userMapper.selectById(1L)).thenReturn(user("disabled"));

        assertThat(authSessionService.isSessionActive(1L, "d1", 3)).isFalse();
    }

    @Test
    @DisplayName("设备版本与 token 不一致时会话失效")
    void versionMismatchShouldInvalidateSession() {
        when(userMapper.selectById(1L)).thenReturn(user("active"));
        when(refreshTokenService.findByUserIdAndDeviceId(1L, "d1")).thenReturn(token(5));

        assertThat(authSessionService.isSessionActive(1L, "d1", 4)).isFalse();
    }

    @Test
    @DisplayName("账号存在且版本一致时会话有效")
    void matchingSessionShouldBeActive() {
        when(userMapper.selectById(1L)).thenReturn(user("active"));
        when(refreshTokenService.findByUserIdAndDeviceId(1L, "d1")).thenReturn(token(5));

        assertThat(authSessionService.isSessionActive(1L, "d1", 5)).isTrue();
    }

    @Test
    @DisplayName("设备没有 refresh token 记录时视为已登出")
    void missingDeviceRecordShouldInvalidateSession() {
        when(userMapper.selectById(1L)).thenReturn(user("active"));
        when(refreshTokenService.findByUserIdAndDeviceId(1L, "d1")).thenReturn(null);

        assertThat(authSessionService.isSessionActive(1L, "d1", 1)).isFalse();
    }

    @Test
    @DisplayName("登录换到新版本号后，不再命中旧版本的失效缓存")
    void newVersionShouldBypassStaleNegativeCache() {
        when(userMapper.selectById(1L)).thenReturn(user("active"));
        when(refreshTokenService.findByUserIdAndDeviceId(1L, "d1")).thenReturn(token(4));

        // 旧 token（ver=3）判为失效并被缓存
        assertThat(authSessionService.isSessionActive(1L, "d1", 3)).isFalse();
        // 重新登录后拿到 ver=4，必须立即生效
        assertThat(authSessionService.isSessionActive(1L, "d1", 4)).isTrue();
    }

    private User user(String status) {
        User user = new User();
        user.setId(1L);
        user.setStatus(status);
        return user;
    }

    private RefreshToken token(int version) {
        RefreshToken token = new RefreshToken();
        token.setUserId(1L);
        token.setDeviceId("d1");
        token.setVersion(version);
        return token;
    }
}
