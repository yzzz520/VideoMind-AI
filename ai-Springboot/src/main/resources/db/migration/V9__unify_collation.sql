-- 统一排序规则，修 JOIN 报错：
--   Illegal mix of collations (utf8mb4_unicode_ci) and (utf8mb4_0900_ai_ci) for operation '='
--
-- 原因是 V1 建 translate_task 时写死了 utf8mb4_unicode_ci，而 V5/V7 建的表用了 MySQL 8
-- 默认的 utf8mb4_0900_ai_ci，管理员面板要 JOIN sys_user 和 translate_task 就撞上了。
--
-- 统一到 utf8mb4_0900_ai_ci（MySQL 8 默认，排序和比较都更快）。
-- translate_task 目前只有个位数记录，重建表是秒级；数据量变大后再跑这条会很慢，
-- 所以这件事必须在早期做掉。
ALTER TABLE translate_task
    CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
