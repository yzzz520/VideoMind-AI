/*
 * AuthService 注册与登录。
 *
 * 只做「用户表 + JWT + 任务归属」这一层，没有角色、没有权限矩阵、没有找回密码。
 * 第一个注册的人会接手历史上匿名提交的任务（见 TaskRepository.claimAnonymousTasks）。
 */
package org.example.aispringboot.auth;

import java.security.SecureRandom;
import java.util.regex.Pattern;

import org.example.aispringboot.common.BusinessException;
import org.example.aispringboot.common.ErrorCode;
import org.example.aispringboot.task.TaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /** 用户名只放行字母、数字、下划线、中文：拼 JWT payload 时不用再做复杂转义 */
    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[A-Za-z0-9_\\u4e00-\\u9fa5]{3,20}$");
    private static final int MIN_PASSWORD_LENGTH = 6;
    private static final String USER_ID_CHARS = "0123456789abcdef";

    private final SysUserRepository users;
    private final PasswordHasher hasher;
    private final JwtService jwtService;
    private final TaskRepository taskRepository;
    private final SecureRandom random = new SecureRandom();

    public AuthService(SysUserRepository users, PasswordHasher hasher,
                       JwtService jwtService, TaskRepository taskRepository) {
        this.users = users;
        this.hasher = hasher;
        this.jwtService = jwtService;
        this.taskRepository = taskRepository;
    }

    public AuthView register(String username, String password) {
        String name = username == null ? "" : username.trim();
        if (!USERNAME_PATTERN.matcher(name).matches()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "用户名需 3-20 位，只能是字母、数字、下划线或中文");
        }
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "密码至少 6 位");
        }
        if (users.existsByUsername(name)) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "该用户名已被注册");
        }

        boolean firstUser = users.count() == 0;
        String userId = newUserId();
        // 第一个注册的人就是这台机器的 owner：空库重建后不会出现「谁都不是管理员」的死局
        String role = firstUser ? "ADMIN" : "USER";
        users.insert(userId, name, hasher.hash(password), role);

        if (firstUser) {
            int claimed = taskRepository.claimAnonymousTasks(userId);
            log.info("首个用户 {} 接手了 {} 条历史匿名任务，并授予 ADMIN", userId, claimed);
        }

        log.info("新用户注册：{}（{}，{}）", name, userId, role);
        return buildView(userId, name, role, java.time.OffsetDateTime.now().toString());
    }

    public AuthView login(String username, String password) {
        String name = username == null ? "" : username.trim();
        if (name.isEmpty() || password == null || password.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_PARAM, "请填写用户名和密码");
        }
        SysUserRepository.SysUser user = users.findByUsername(name)
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED, "用户名或密码不正确"));
        if (!hasher.matches(password, user.passwordHash())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "用户名或密码不正确");
        }
        return buildView(user.userId(), user.username(), user.role(), user.createdAt().toString());
    }

    private AuthView buildView(String userId, String username, String role, String createdAt) {
        String token = jwtService.issue(userId, username, role);
        return new AuthView(token, new AuthView.UserView(userId, username, role, createdAt));
    }

    private String newUserId() {
        StringBuilder builder = new StringBuilder("u_");
        for (int i = 0; i < 10; i++) {
            builder.append(USER_ID_CHARS.charAt(random.nextInt(USER_ID_CHARS.length())));
        }
        return builder.toString();
    }
}
