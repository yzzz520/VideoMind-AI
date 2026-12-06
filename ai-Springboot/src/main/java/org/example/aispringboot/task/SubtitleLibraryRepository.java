package org.example.aispringboot.task;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 影片字幕库。
 *
 * 只存"看起来是同一部片"的指纹和结果，不存视频文件。
 * 视频该清就清，命中时用户重新上传一份即可，字幕立刻就有。
 */
@Repository
public class SubtitleLibraryRepository {

    private static final Logger log = LoggerFactory.getLogger(SubtitleLibraryRepository.class);

    /** 时长容差。同一部片不同封装常有几十毫秒误差，2 秒足够覆盖。 */
    private static final int DURATION_TOLERANCE_MS = 2000;
    /** 相似度阈值。同一部片重编码实测在 0.97 以上，不同片基本低于 0.8。 */
    private static final double MATCH_THRESHOLD = 0.94;

    private final NamedParameterJdbcTemplate jdbc;

    public SubtitleLibraryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbcTemplate);
    }

    private record Entry(long id, int durationMs, String signature, String resultJson) {
    }

    private static final RowMapper<Entry> ENTRY_MAPPER = (ResultSet rs, int rowNum) -> new Entry(
            rs.getLong("id"),
            rs.getInt("duration_ms"),
            rs.getString("signature"),
            rs.getString("result_json"));

    /**
     * 查片库。命中返回结果 JSON，没命中返回 null。
     *
     * sourceLang 传 auto 时不按源语言过滤：用户第一次上传选的是 auto，
     * 入库时存的是探测出来的 en，下次还是选 auto 就查不到了。
     */
    public String findMatch(long durationMs, String signature, String sourceLang, String targetLang) {
        if (signature == null || signature.isEmpty() || durationMs <= 0) {
            return null;
        }
        boolean anySource = sourceLang == null || sourceLang.isBlank() || "auto".equals(sourceLang);
        StringBuilder sql = new StringBuilder("""
                SELECT id, duration_ms, signature, result_json
                FROM subtitle_library
                WHERE duration_ms BETWEEN :low AND :high
                  AND target_lang = :target_lang
                """);
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("low", durationMs - DURATION_TOLERANCE_MS)
                .addValue("high", durationMs + DURATION_TOLERANCE_MS)
                .addValue("target_lang", targetLang);
        if (!anySource) {
            sql.append(" AND source_lang = :source_lang");
            params.addValue("source_lang", sourceLang);
        }
        sql.append(" ORDER BY id DESC LIMIT 50");

        List<Entry> candidates = jdbc.query(sql.toString(), params, ENTRY_MAPPER);

        Entry best = null;
        double bestScore = 0.0;
        for (Entry candidate : candidates) {
            double score = AudioFingerprintService.similarity(signature, candidate.signature());
            if (score > bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        if (best == null || bestScore < MATCH_THRESHOLD) {
            if (best != null) {
                log.info("片库最接近的条目相似度只有 {}，按未命中处理", String.format("%.3f", bestScore));
            }
            return null;
        }

        log.info("片库命中：id={} 相似度={}", best.id(), String.format("%.4f", bestScore));
        jdbc.update("UPDATE subtitle_library SET hit_count = hit_count + 1 WHERE id = :id",
                new MapSqlParameterSource("id", best.id()));
        return best.resultJson();
    }

    /**
     * 新片跑完后入库。同一部片重跑时覆盖，避免越积越多。
     *
     * 注意不能只按时长删：两部不同的片完全可能一样长（比如同一部剧的上下集），
     * 只按 ±2 秒删会把别人的缓存干掉。这里逐个比指纹，只有真的像才删。
     */
    public void save(long durationMs, String signature, String sourceLang, String targetLang,
                     String resultJson, String subtitlePath) {
        if (signature == null || signature.isEmpty() || resultJson == null || resultJson.isBlank()) {
            return;
        }
        List<Entry> candidates = jdbc.query("""
                SELECT id, duration_ms, signature, result_json
                FROM subtitle_library
                WHERE duration_ms BETWEEN :low AND :high
                """, new MapSqlParameterSource()
                .addValue("low", durationMs - DURATION_TOLERANCE_MS)
                .addValue("high", durationMs + DURATION_TOLERANCE_MS), ENTRY_MAPPER);

        for (Entry candidate : candidates) {
            if (AudioFingerprintService.similarity(signature, candidate.signature()) >= MATCH_THRESHOLD) {
                jdbc.update("DELETE FROM subtitle_library WHERE id = :id",
                        new MapSqlParameterSource("id", candidate.id()));
            }
        }

        jdbc.update("""
                INSERT INTO subtitle_library
                    (duration_ms, signature, source_lang, target_lang, result_json, subtitle_path)
                VALUES
                    (:duration_ms, :signature, :source_lang, :target_lang,
                     CAST(:result_json AS JSON), :subtitle_path)
                """, new MapSqlParameterSource()
                .addValue("duration_ms", (int) Math.min(Integer.MAX_VALUE, durationMs))
                .addValue("signature", signature)
                .addValue("source_lang", sourceLang)
                .addValue("target_lang", targetLang)
                .addValue("result_json", resultJson)
                .addValue("subtitle_path", subtitlePath));
    }
}
