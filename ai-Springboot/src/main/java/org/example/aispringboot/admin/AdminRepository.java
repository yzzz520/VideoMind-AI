/*
 * AdminRepository 管理员面板的只读聚合查询。
 *
 * 全部用一条 SQL 做完分组，不把任务拉进内存再算：单机数据量小，
 * 但「按用户统计」这类需求一旦在 Java 里 for 循环，很容易随着任务数变成 O(n) 次查询。
 */
package org.example.aispringboot.admin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdminRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public AdminRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 按用户聚合任务量。LEFT JOIN 保证「注册了但一个任务都没传」的用户也出现 */
    private static final String USER_USAGE_SQL = """
            SELECT u.user_id,
                   u.username,
                   u.role,
                   u.created_at,
                   MAX(t.created_at)                                            AS last_active,
                   COUNT(t.id)                                                  AS task_total,
                   COALESCE(SUM(CASE WHEN t.status = 'SUCCEEDED' THEN 1 ELSE 0 END), 0) AS succeeded,
                   COALESCE(SUM(CASE WHEN t.status = 'FAILED' THEN 1 ELSE 0 END), 0)    AS failed,
                   COALESCE(SUM(CASE WHEN t.status IN ('QUEUED', 'RUNNING') THEN 1 ELSE 0 END), 0) AS active,
                   COUNT(DISTINCT t.file_path)                                  AS video_count,
                   COALESCE(SUM(CASE WHEN t.retain_forever = 1 THEN 1 ELSE 0 END), 0)  AS retained
            FROM sys_user u
                     LEFT JOIN translate_task t ON t.user_id = u.user_id
            GROUP BY u.user_id, u.username, u.role, u.created_at
            ORDER BY task_total DESC, u.created_at ASC
            """;

    private static final RowMapper<AdminViews.UserUsage> USAGE_MAPPER = (rs, i) -> new AdminViews.UserUsage(
            rs.getString("user_id"),
            rs.getString("username"),
            rs.getString("role"),
            rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime().toString(),
            rs.getTimestamp("last_active") == null ? null : rs.getTimestamp("last_active").toLocalDateTime().toString(),
            rs.getLong("task_total"),
            rs.getLong("succeeded"),
            rs.getLong("failed"),
            rs.getLong("active"),
            rs.getLong("video_count"),
            0L,
            rs.getLong("retained"));

    public List<AdminViews.UserUsage> findUserUsage() {
        return jdbc.query(USER_USAGE_SQL, new MapSqlParameterSource(), USAGE_MAPPER);
    }

    /** 账号体系上线前提交、还没被认领的任务，单独合计一行；一条都没有时返回 null，页面不显示这一行 */
    public AdminViews.UserUsage findAnonymousUsage() {
        String sql = """
                SELECT COUNT(*)                                                    AS task_total,
                       COALESCE(SUM(CASE WHEN status = 'SUCCEEDED' THEN 1 ELSE 0 END), 0) AS succeeded,
                       COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0)    AS failed,
                       COALESCE(SUM(CASE WHEN status IN ('QUEUED', 'RUNNING') THEN 1 ELSE 0 END), 0) AS active,
                       COUNT(DISTINCT file_path)                                   AS video_count,
                       COALESCE(SUM(CASE WHEN retain_forever = 1 THEN 1 ELSE 0 END), 0)   AS retained,
                       MAX(created_at)                                             AS last_active
                FROM translate_task
                WHERE user_id IS NULL
                """;
        AdminViews.UserUsage usage = jdbc.queryForObject(sql, new MapSqlParameterSource(),
                (rs, i) -> new AdminViews.UserUsage(
                        null,
                        "（匿名历史）",
                        "USER",
                        null,
                        rs.getTimestamp("last_active") == null ? null : rs.getTimestamp("last_active").toLocalDateTime().toString(),
                        rs.getLong("task_total"),
                        rs.getLong("succeeded"),
                        rs.getLong("failed"),
                        rs.getLong("active"),
                        rs.getLong("video_count"),
                        0L,
                        rs.getLong("retained")));
        return usage == null || usage.taskTotal() == 0 ? null : usage;
    }

    /** 每个任务的文件路径，用来把磁盘占用归到用户名下（同一 file_path 只算一次） */
    public List<Map.Entry<String, String>> findUserFilePaths() {
        String sql = "SELECT user_id, file_path FROM translate_task WHERE file_path IS NOT NULL";
        List<Map.Entry<String, String>> rows = new java.util.ArrayList<>();
        jdbc.query(sql, new MapSqlParameterSource(), rs -> {
            rows.add(Map.entry(rs.getString("user_id") == null ? "" : rs.getString("user_id"),
                    rs.getString("file_path")));
        });
        return rows;
    }

    private static final RowMapper<AdminViews.AdminTask> TASK_MAPPER = (rs, i) -> new AdminViews.AdminTask(
            rs.getString("task_id"),
            rs.getString("user_id"),
            rs.getString("username") == null ? "（已删除用户）" : rs.getString("username"),
            rs.getString("file_name"),
            rs.getString("status"),
            rs.getString("stage"),
            rs.getInt("progress"),
            rs.getString("error_code"),
            rs.getString("error_message"),
            rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime().toString(),
            rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime().toString(),
            rs.getBoolean("retain_forever"));

    public List<AdminViews.AdminTask> findTasks(String status, int limit, int offset) {
        String sql = """
                SELECT t.task_id, t.user_id, u.username, t.file_name, t.status, t.stage, t.progress,
                       t.error_code, t.error_message, t.created_at, t.updated_at, t.retain_forever
                FROM translate_task t
                         LEFT JOIN sys_user u ON u.user_id = t.user_id
                WHERE (:status IS NULL OR t.status = :status)
                ORDER BY t.created_at DESC, t.id DESC
                LIMIT :limit OFFSET :offset
                """;
        return jdbc.query(sql, new MapSqlParameterSource()
                .addValue("status", status)
                .addValue("limit", limit)
                .addValue("offset", offset), TASK_MAPPER);
    }

    public long countTasks(String status) {
        String sql = "SELECT COUNT(*) FROM translate_task WHERE (:status IS NULL OR status = :status)";
        Long count = jdbc.queryForObject(sql, new MapSqlParameterSource("status", status), Long.class);
        return count == null ? 0 : count;
    }

    /** 状态分布，任务页顶部的筛选按钮靠它显示每档条数 */
    public Map<String, Long> countByStatus() {
        Map<String, Long> result = new LinkedHashMap<>();
        jdbc.query("SELECT status, COUNT(*) AS c FROM translate_task GROUP BY status", new MapSqlParameterSource(),
                rs -> {
                    result.put(rs.getString("status"), rs.getLong("c"));
                });
        return result;
    }

    public long countByStatusValue(String status) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM translate_task WHERE status = :status",
                new MapSqlParameterSource("status", status), Long.class);
        return count == null ? 0 : count;
    }

    public List<AdminViews.RunningTask> findRunningTasks() {
        String sql = """
                SELECT t.task_id, t.user_id, u.username, t.file_name, t.stage, t.progress, t.updated_at
                FROM translate_task t
                         LEFT JOIN sys_user u ON u.user_id = t.user_id
                WHERE t.status = 'RUNNING'
                ORDER BY t.updated_at ASC
                """;
        return jdbc.query(sql, new MapSqlParameterSource(), (rs, i) -> new AdminViews.RunningTask(
                rs.getString("task_id"),
                rs.getString("user_id"),
                rs.getString("username") == null ? "（已删除用户）" : rs.getString("username"),
                rs.getString("file_name"),
                rs.getString("stage"),
                rs.getInt("progress"),
                rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime().toString()));
    }

    /** 最近 24 小时成功任务的平均耗时（秒），样本不足返回 null */
    public Double avgSucceededSeconds24h() {
        String sql = """
                SELECT AVG(TIMESTAMPDIFF(SECOND, created_at, updated_at)) AS avg_seconds
                FROM translate_task
                WHERE status = 'SUCCEEDED'
                  AND created_at >= NOW() - INTERVAL 24 HOUR
                """;
        return jdbc.queryForObject(sql, new MapSqlParameterSource(), (rs, i) -> {
            double value = rs.getDouble("avg_seconds");
            return rs.wasNull() ? null : value;
        });
    }

    public long countSucceeded24h() {
        String sql = """
                SELECT COUNT(*) FROM translate_task
                WHERE status = 'SUCCEEDED' AND created_at >= NOW() - INTERVAL 24 HOUR
                """;
        Long count = jdbc.queryForObject(sql, new MapSqlParameterSource(), Long.class);
        return count == null ? 0 : count;
    }

    public Optional<String> findFilePath(String taskId) {
        String sql = "SELECT file_path FROM translate_task WHERE task_id = :task_id";
        return jdbc.query(sql, new MapSqlParameterSource("task_id", taskId),
                (rs, i) -> rs.getString("file_path")).stream().findFirst();
    }

    public Optional<String> findUserId(String taskId) {
        String sql = "SELECT user_id FROM translate_task WHERE task_id = :task_id";
        return jdbc.query(sql, new MapSqlParameterSource("task_id", taskId),
                (rs, i) -> rs.getString("user_id")).stream().findFirst();
    }
}
