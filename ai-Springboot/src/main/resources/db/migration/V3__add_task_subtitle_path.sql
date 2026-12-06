ALTER TABLE `translate_task`
    ADD COLUMN `subtitle_path` VARCHAR(512) DEFAULT NULL
        COMMENT '导入的 SRT 相对路径，可为空' AFTER `file_path`;
