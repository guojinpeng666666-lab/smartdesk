package com.smartdesk.service;

import com.smartdesk.common.BusinessException;
import com.smartdesk.dto.LoginRequest;
import com.smartdesk.dto.LoginResponse;
import com.smartdesk.dto.UserProfileResponse;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.UserStatus;
import com.smartdesk.security.AuthenticatedUser;
import com.smartdesk.security.JwtService;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * 登录与当前用户查询服务。
 */
@Service
public class AuthService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(UserMapper userMapper, PasswordEncoder passwordEncoder, JwtService jwtService) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    public LoginResponse login(LoginRequest request) {
        SysUser user = userMapper.findByUsername(request.username().trim());
        if (user == null || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "账号已被禁用，请联系管理员");
        }

        String token = jwtService.generateToken(user);
        return new LoginResponse(
                token,
                "Bearer",
                jwtService.getExpirationSeconds(),
                UserProfileResponse.from(user)
        );
    }

    public UserProfileResponse currentUser(AuthenticatedUser principal) {
        SysUser user = userMapper.findById(principal.id());
        if (user == null) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "用户不存在或登录已失效");
        }
        return UserProfileResponse.from(user);
    }
}
