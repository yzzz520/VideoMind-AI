-- 角色列：只区分 USER / ADMIN。
-- 这套系统只有两种身份——普通用户，和能进后台看任务、清任务的维护者。
-- 更细的权限矩阵在单机场景里没有收益，后台面板也只做观测和清理。
ALTER TABLE sys_user
    ADD COLUMN role VARCHAR(16) NOT NULL DEFAULT 'USER' COMMENT 'USER / ADMIN' AFTER password_hash;
