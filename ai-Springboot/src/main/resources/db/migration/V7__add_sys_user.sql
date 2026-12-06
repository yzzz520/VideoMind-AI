-- 用户表：只做「谁是谁」，不做角色权限。
-- 密码存 PBKDF2 派生值（pbkdf2$迭代次数$salt$hash），不存明文也不存裸 SHA。
CREATE TABLE IF NOT EXISTS sys_user
(
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    user_id       VARCHAR(64)  NOT NULL COMMENT '对外暴露的用户标识，格式 u_xxxxxxxx',
    username      VARCHAR(64)  NOT NULL COMMENT '登录名，唯一',
    password_hash VARCHAR(255) NOT NULL COMMENT 'PBKDF2 派生值',
    created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    UNIQUE KEY uk_sys_user_user_id (user_id),
    UNIQUE KEY uk_sys_user_username (username)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci;
