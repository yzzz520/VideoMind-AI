-- ============================================================
-- V1 初始化脚本（开发环境）
-- 创建正式翻译任务表 translate_task，字段与「前端接口契约 v1」对齐。
-- 注意：Flyway 已执行过的脚本切勿修改，变更请新增 V2__xxx.sql。
-- ============================================================

CREATE TABLE IF NOT EXISTS `translate_task` (
    `id`                BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `task_id`           VARCHAR(64)  NOT NULL COMMENT '对外任务号，前端轮询用（如 tsk_xxx）',
    `user_id`           VARCHAR(64)  DEFAULT NULL COMMENT '用户ID（登录体系接入后使用）',
    `client_request_id` VARCHAR(64)  DEFAULT NULL COMMENT '客户端幂等ID，用户+该字段去重',
    `file_path`         VARCHAR(512) NOT NULL COMMENT '落盘相对路径，如 tsk_xxx/movie.mp4',
    `file_name`         VARCHAR(255) NOT NULL COMMENT '原始文件名',
    `source_lang`       VARCHAR(16)  NOT NULL DEFAULT 'auto' COMMENT '源语言，auto 表示自动检测',
    `target_lang`       VARCHAR(16)  NOT NULL DEFAULT 'zh' COMMENT '目标语言',
    `formats`           VARCHAR(64)  NOT NULL DEFAULT 'srt' COMMENT '输出格式，逗号分隔 srt,vtt,json',
    `status`            VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/QUEUED/RUNNING/SUCCEEDED/FAILED/CANCELLED',
    `stage`             VARCHAR(24)  DEFAULT NULL COMMENT '处理阶段 EXTRACT_AUDIO/VAD/ASR/TRANSLATE/RENDER',
    `progress`          INT          NOT NULL DEFAULT 0 COMMENT '进度 0-100',
    `error_code`        VARCHAR(32)  DEFAULT NULL COMMENT '错误码',
    `error_message`     VARCHAR(512) DEFAULT NULL COMMENT '错误信息（用户可见）',
    `result_json`       JSON         DEFAULT NULL COMMENT '成功后的结果（字幕预览与下载地址）',
    `retry_count`       INT          NOT NULL DEFAULT 0 COMMENT '重试次数',
    `created_at`        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_task_id` (`task_id`),
    KEY `idx_status` (`status`),
    KEY `idx_user_created` (`user_id`, `created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci COMMENT ='翻译任务表';