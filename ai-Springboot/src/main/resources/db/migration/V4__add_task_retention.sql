ALTER TABLE `translate_task`
    ADD COLUMN `expires_at` DATETIME DEFAULT NULL
        COMMENT '自动清理时间，永久保留时为空' AFTER `updated_at`,
    ADD COLUMN `retain_forever` BOOLEAN NOT NULL DEFAULT FALSE
        COMMENT '用户是否永久保留该任务及媒体文件' AFTER `expires_at`;

UPDATE `translate_task`
SET `expires_at` = CASE
    WHEN `status` = 'SUCCEEDED' THEN DATE_ADD(NOW(), INTERVAL 7 DAY)
    ELSE DATE_ADD(NOW(), INTERVAL 1 DAY)
END
WHERE `expires_at` IS NULL AND `retain_forever` = FALSE;

CREATE INDEX `idx_task_expiry`
    ON `translate_task` (`retain_forever`, `status`, `expires_at`);
