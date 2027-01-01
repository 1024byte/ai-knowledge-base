package com.hai.aiknowledgebase.security;

import com.hai.aiknowledgebase.entity.RefreshToken;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.mapper.UserMapper;
import com.hai.aiknowledgebase.service.RefreshTokenService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <h2>会话有效性判定</h2>
 *
 * <p>JWT 本身无状态，但停用账号、改角色、改密、登出之后旧 access token 必须尽快失效。
 * 这里在验签之后追加一次「账号状态 + 设备令牌版本」校验：</p>
 * <ul>
 *   <li>账号不存在或 status 不是 active → 会话失效；</li>
 *   <li>token 中的 ver 与 refresh_token 表中该设备的当前版本不一致 → 会话失效。</li>
 * </ul>
 *
 * <p>结果缓存 30 秒，避免每个请求都查库；代价是权限变更最多延迟 30 秒生效。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthSessionService {

    private static final long TTL_MS = 30_000L;
    private static final int MAX_CACHE_ENTRIES = 2000;
    private static final String STATUS_ACTIVE = "active";

    private final UserMapper userMapper;
    private final RefreshTokenService refreshTokenService;

    private final Map<String, SessionState> cache = new ConcurrentHashMap<>();

    /**
     * 判断当前 token 对应的会话是否仍然有效。
     *
     * @param userId       用户 ID
     * @param deviceId     设备标识
     * @param tokenVersion token 中携带的版本号
     * @return true 表示会话有效
     */
    public boolean isSessionActive(Long userId, String deviceId, int tokenVersion) {
        if (userId == null || deviceId == null) {
            return false;
        }
        // 缓存必须带版本号：否则登录/刷新换到新版本后，仍会命中上一个版本的失效结果，导致刚登录就 401
        String key = userId + ":" + deviceId + ":" + tokenVersion;
        long now = System.currentTimeMillis();

        SessionState state = cache.get(key);
        if (state == null || state.expireAt() < now) {
            if (cache.size() > MAX_CACHE_ENTRIES) {
                cache.clear();
            }
            state = load(userId, deviceId, now);
            cache.put(key, state);
        }

        return state.active() && state.version() == tokenVersion;
    }

    private SessionState load(Long userId, String deviceId, long now) {
        User user = userMapper.selectById(userId);
        if (user == null || !STATUS_ACTIVE.equals(user.getStatus())) {
            return new SessionState(false, -1, now + TTL_MS);
        }
        RefreshToken token = refreshTokenService.findByUserIdAndDeviceId(userId, deviceId);
        if (token == null) {
            return new SessionState(false, -1, now + TTL_MS);
        }
        int version = token.getVersion() == null ? 0 : token.getVersion();
        return new SessionState(true, version, now + TTL_MS);
    }

    private record SessionState(boolean active, int version, long expireAt) {
    }
}
