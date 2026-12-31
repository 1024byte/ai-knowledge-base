package com.hai.aiknowledgebase.controller;

import com.hai.aiknowledgebase.common.Result;
import com.hai.aiknowledgebase.dto.*;
import com.hai.aiknowledgebase.entity.RefreshToken;
import com.hai.aiknowledgebase.entity.User;
import com.hai.aiknowledgebase.exception.BusinessException;
import com.hai.aiknowledgebase.mapper.UserMapper;
import com.hai.aiknowledgebase.security.CustomUserDetails;
import com.hai.aiknowledgebase.security.JwtTokenUtil;
import com.hai.aiknowledgebase.service.RefreshTokenService;
import com.hai.aiknowledgebase.service.UserAccountService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthenticationManager authenticationManager;
    private final JwtTokenUtil jwtTokenUtil;
    private final UserMapper userMapper;
    private final RefreshTokenService refreshTokenService;
    private final UserAccountService userAccountService;

    @PostMapping("/login")
    public Result<LoginResponse> login(@RequestBody LoginRequest request,
                                       HttpServletRequest httpRequest) {
        if (request.getUsername() == null || request.getUsername().trim().isEmpty()) {
            throw new BusinessException(400, "用户名不能为空");
        }
        if (request.getPassword() == null || request.getPassword().trim().isEmpty()) {
            throw new BusinessException(400, "密码不能为空");
        }

        String deviceId = request.getDeviceId() != null && !request.getDeviceId().trim().isEmpty()
                ? request.getDeviceId().trim() : UUID.randomUUID().toString();
        String deviceName = request.getDeviceName();
        String loginIp = getClientIp(httpRequest);

        log.info("用户登录: username={}, deviceId={}", request.getUsername(), deviceId);

        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(request.getUsername(), request.getPassword())
            );
        } catch (DisabledException e) {
            log.warn("登录失败: 账号已停用, username={}", request.getUsername());
            throw new BusinessException(403, "账号已停用，请联系系统管理员");
        } catch (BadCredentialsException e) {
            log.warn("登录失败: 用户名或密码错误, username={}", request.getUsername());
            throw new BusinessException(401, "用户名或密码错误");
        } catch (AuthenticationException e) {
            log.warn("登录失败: username={}, reason={}", request.getUsername(), e.getMessage());
            throw new BusinessException(401, "登录失败，请稍后重试");
        }

        CustomUserDetails userDetails = (CustomUserDetails) authentication.getPrincipal();
        User user = userDetails.getUser();

        // 版本单调递增，避免登出/改密后重新登录让旧 access token 重新生效
        int tokenVersion = refreshTokenService.nextVersion(user.getId(), deviceId);
        String accessToken = jwtTokenUtil.generateAccessToken(
                user.getId(), user.getUsername(), user.getRole(), deviceId, tokenVersion);
        String refreshToken = jwtTokenUtil.generateRefreshToken(
                user.getId(), user.getUsername(), deviceId, tokenVersion);

        refreshTokenService.saveOrUpdate(user.getId(), deviceId, refreshToken, tokenVersion,
                deviceName, loginIp);

        log.info("用户登录成功: userId={}, username={}, deviceId={}",
                user.getId(), user.getUsername(), deviceId);

        return Result.success(LoginResponse.builder()
                .accessToken(accessToken)
                .refreshToken(refreshToken)
                .deviceId(deviceId)
                .userId(user.getId())
                .username(user.getUsername())
                .role(user.getRole() != null ? user.getRole() : "USER")
                .build());
    }

    @PostMapping("/refresh")
    public Result<LoginResponse> refresh(@RequestBody RefreshTokenRequest request) {
        if (request.getRefreshToken() == null || !jwtTokenUtil.validateToken(request.getRefreshToken())) {
            throw new BusinessException(401, "RefreshToken无效或已过期");
        }

        Long userId = jwtTokenUtil.getUserId(request.getRefreshToken());
        String deviceId = jwtTokenUtil.getDeviceId(request.getRefreshToken());
        int tokenVer = jwtTokenUtil.getVersion(request.getRefreshToken());

        RefreshToken record = refreshTokenService.findByUserIdAndDeviceIdForRefresh(userId, deviceId);
        if (record == null) {
            throw new BusinessException(401, "RefreshToken不存在或已过期");
        }

        if (record.getVersion() != tokenVer) {
            throw new BusinessException(401, "RefreshToken已失效，请重新登录");
        }

        User user = userMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(404, "用户不存在");
        }

        String newAccessToken = jwtTokenUtil.generateAccessToken(
                user.getId(), user.getUsername(), user.getRole(), deviceId, record.getVersion());
        String newRefreshToken = jwtTokenUtil.generateRefreshToken(
                user.getId(), user.getUsername(), deviceId, record.getVersion());

        refreshTokenService.rotateTokenHash(userId, deviceId, newRefreshToken);

        log.info("Token刷新: userId={}, deviceId={}, version={}", userId, deviceId, record.getVersion());

        return Result.success(LoginResponse.builder()
                .accessToken(newAccessToken)
                .refreshToken(newRefreshToken)
                .deviceId(deviceId)
                .userId(user.getId())
                .username(user.getUsername())
                .role(user.getRole() != null ? user.getRole() : "USER")
                .build());
    }

    @GetMapping("/me")
    public Result<UserInfoResponse> getCurrentUser() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new BusinessException(401, "未登录");
        }

        Long userId = (Long) authentication.getPrincipal();
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(404, "用户不存在");
        }

        return Result.success(UserInfoResponse.builder()
                .userId(user.getId())
                .username(user.getUsername())
                .email(user.getEmail())
                .role(user.getRole() != null ? user.getRole() : "USER")
                .build());
    }

    /**
     * <h3>修改自己的密码</h3>
     *
     * <p>校验原密码后更新，并撤销该账号所有设备的登录态，需要重新登录。</p>
     */
    @PutMapping("/password")
    public Result<Void> changePassword(@Valid @RequestBody ChangePasswordRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        Long userId = authentication == null || !authentication.isAuthenticated()
                ? null : (Long) authentication.getPrincipal();
        log.info("修改密码请求: userId={}", userId);
        userAccountService.changeOwnPassword(userId, request);
        return Result.success();
    }

    @PostMapping("/logout")
    public Result<Void> logout(HttpServletRequest request) {
        String token = getTokenFromRequest(request);
        if (token != null && jwtTokenUtil.validateToken(token)) {
            Long userId = jwtTokenUtil.getUserId(token);
            String deviceId = jwtTokenUtil.getDeviceId(token);
            if (deviceId != null) {
                refreshTokenService.revokeDevice(userId, deviceId);
            }
        }

        SecurityContextHolder.clearContext();
        return Result.success();
    }

    private String getTokenFromRequest(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (bearerToken != null && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }

    private String getClientIp(HttpServletRequest request) {
        String ip = request.getHeader("X-Forwarded-For");
        if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            ip = request.getHeader("X-Real-IP");
        }
        if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            ip = request.getRemoteAddr();
        }
        return ip;
    }
}