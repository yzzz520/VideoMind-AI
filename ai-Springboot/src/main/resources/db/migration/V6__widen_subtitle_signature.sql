-- 指纹长度是 1200 个字符（300 秒 / 0.25 秒 × 1 位十六进制），V5 给成了 700，这里放宽。
ALTER TABLE subtitle_library
    MODIFY COLUMN signature VARCHAR(1400) NOT NULL;
