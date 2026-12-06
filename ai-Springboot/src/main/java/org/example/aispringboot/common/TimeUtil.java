/*
 * TimeUtil 时间格式化工具。
 * 契约要求所有时间输出为 ISO 8601 UTC（如 2026-12-03T08:30:00Z）。
 * 数据库存的是东八区 DATETIME，这里统一按 Asia/Shanghai 解释后转 UTC 输出。
 */
package org.example.aispringboot.common;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

public final class TimeUtil {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter ISO_UTC = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");

    private TimeUtil() {
    }

    public static String toIsoUtc(LocalDateTime local) {
        if (local == null) {
            return null;
        }
        Instant instant = local.atZone(ZONE).toInstant();
        return ISO_UTC.format(instant.atOffset(java.time.ZoneOffset.UTC));
    }
}