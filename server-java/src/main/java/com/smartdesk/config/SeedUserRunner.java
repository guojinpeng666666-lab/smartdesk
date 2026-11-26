package com.smartdesk.config;

import com.smartdesk.mapper.UserMapper;
import com.smartdesk.model.Role;
import com.smartdesk.model.SysUser;
import com.smartdesk.model.UserStatus;
import java.util.List;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 本地开发种子账号初始化器（幂等插入四个角色各一的测试账号，仅存 BCrypt 哈希，不存明文）。
 */
@Component
@Order(2)
public class SeedUserRunner implements ApplicationRunner {

    private record SeedAccount(String username, String passwordHash, Role role, String department) {
    }

    private static final List<SeedAccount> SEED_ACCOUNTS = List.of(
            new SeedAccount(
                    "employee1",
                    "$2a$10$EC4A1fPBLCqJMpPycmXqRuKsKzk5KRvYA3IFY.iv102MzvFuA/A/.",
                    Role.EMPLOYEE,
                    "研发部"
            ),
            new SeedAccount(
                    "l1_support",
                    "$2a$10$RccERhBk54T/Qz222qbR5OnDTkEn8URUvCrpOemXplEUyYXMLr10e",
                    Role.L1,
                    "IT服务台"
            ),
            new SeedAccount(
                    "l2_engineer",
                    "$2a$10$XsAvwzjrwcKau/cYugK/cORzCUCshJ7gM/i.29Www54AF8eD8U7um",
                    Role.L2,
                    "基础架构组"
            ),
            new SeedAccount(
                    "admin",
                    "$2a$10$2GK20os3506FjnFaLdhev.rk/Xw7T8Uu8ujeZ6qC3qyui3KvTQgNO",
                    Role.ADMIN,
                    "IT管理部"
            )
    );

    private final UserMapper userMapper;

    public SeedUserRunner(UserMapper userMapper) {
        this.userMapper = userMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (SeedAccount seed : SEED_ACCOUNTS) {
            if (userMapper.findByUsername(seed.username()) == null) {
                SysUser user = new SysUser();
                user.setUsername(seed.username());
                user.setPasswordHash(seed.passwordHash());
                user.setRole(seed.role());
                user.setDepartment(seed.department());
                user.setStatus(UserStatus.ACTIVE);
                userMapper.insert(user);
            }
        }
    }
}
