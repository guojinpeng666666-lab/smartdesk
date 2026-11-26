package com.smartdesk.service;

import com.smartdesk.common.BusinessException;
import com.smartdesk.dto.CreateUserRequest;
import com.smartdesk.dto.UserProfileResponse;
import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.UserStatus;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 管理员用户管理服务。
 */
@Service
public class UserService {

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;

    public UserService(UserMapper userMapper, PasswordEncoder passwordEncoder) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
    }

    @Transactional
    public UserProfileResponse createUser(CreateUserRequest request) {
        String username = request.username().trim();
        if (userMapper.findByUsername(username) != null) {
            throw new BusinessException(HttpStatus.CONFLICT, "用户名已存在: " + username);
        }

        SysUser user = new SysUser();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setRole(request.role());
        user.setDepartment(request.department().trim());
        user.setStatus(request.status() != null ? request.status() : UserStatus.ACTIVE);

        userMapper.insert(user);
        SysUser saved = userMapper.findById(user.getId());
        return UserProfileResponse.from(saved);
    }

    public List<UserProfileResponse> listUsers() {
        return userMapper.findAll().stream()
                .map(UserProfileResponse::from)
                .toList();
    }
}
