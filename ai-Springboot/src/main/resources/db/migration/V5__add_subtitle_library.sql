-- 影片字幕库：按音频指纹复用已经生成好的字幕。
--
-- 为什么要这张表：
--   同一部片子第二次上传（或者同一个团队里别人已经跑过），没必要再烧一遍 GPU。
--   百度网盘那种"上传完秒出字幕"，靠的就是内容命中片库，不是真的一秒识别完三小时电影。
--
-- 只存指纹和字幕，不存视频。视频仍按 translate_task 的保留策略清理。

CREATE TABLE IF NOT EXISTS subtitle_library (
    id           BIGINT       NOT NULL AUTO_INCREMENT,
    -- 视频时长（毫秒）。作为第一道粗筛：时长差太多的直接不可能是同一部片
    duration_ms  INT          NOT NULL,
    -- 音频能量指纹：前 300 秒，每 0.25 秒一个能量等级，量化成 0-15 的十六进制串
    signature    VARCHAR(700) NOT NULL,
    source_lang  VARCHAR(16)  NOT NULL,
    target_lang  VARCHAR(16)  NOT NULL,
    -- 完整 result.json，命中后原样下发，前端结构完全一致
    result_json  JSON         NOT NULL,
    subtitle_path VARCHAR(512) NULL,
    hit_count    INT          NOT NULL DEFAULT 0,
    created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id),
    KEY idx_library_lookup (duration_ms, source_lang, target_lang)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
