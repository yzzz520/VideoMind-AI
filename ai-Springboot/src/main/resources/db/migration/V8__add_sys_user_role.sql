-- 角色列 + 管理员种子账号。
-- 只区分 USER / ADMIN：这套系统只有「普通用户」和「维护这台机器的人」两种身份，
-- 再细的权限矩阵在单机场景里没有收益（管理员面板只做观测和任务清理）。
ALTER TABLE sys_user
    ADD COLUMN role VARCHAR(16) NOT NULL DEFAULT 'USER' COMMENT 'USER / ADMIN' AFTER password_hash;

-- 演示 / 维护账号：yuanze / yuanze。
-- 密码哈希按 PasswordHasher 的格式写死（PBKDF2WithHmacSHA256，12 万次，16 字节盐），
-- 目的是「重建空库后管理员仍然能进」，不是生产做法；改密码走正常接口或直接换这一行。
UPDATE sys_user
SET role          = 'ADMIN',
    password_hash = 'pbkdf2$120000$2Ah+lI3p6rKg3as1Bm62Gw==$dnTWfjfOmyCOoI8ydH5p+YWVk1U6n+B+LDHidKhnCms='
WHERE username = 'yuanze';
