/*
 * TaskRepository 数据访问层。
 * 封装 translate_task 的所有 SQL：新增任务、按 taskId 查详情、分页列表、统计总数、任务状态读取。
 * 使用 Spring Data JDBC 自带的 NamedParameterJdbcTemplate，逻辑集中在这里，Controller 不碰 SQL。
 */
package org.example.aispringboot.task;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class TaskRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public TaskRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<TaskRow> ROW_MAPPER = (rs, i) -> new TaskRow(
            rs.getLong("id"),
            rs.getString("task_id"),
            rs.getString("user_id"),
            rs.getString("client_request_id"),
            rs.getString("file_path"),
            rs.getString("subtitle_path"),
            rs.getString("file_name"),
            rs.getString("source_lang"),
            rs.getString("target_lang"),
            rs.getString("formats"),
            rs.getString("status"),
            rs.getString("stage"),
            rs.getInt("progress"),
            rs.getString("error_code"),
            rs.getString("error_message"),
            rs.getString("result_json"),
            rs.getInt("retry_count"),
            rs.getTimestamp("created_at").toLocalDateTime(),
            rs.getTimestamp("updated_at").toLocalDateTime(),
            timestampOrNull(rs.getTimestamp("expires_at")),
            rs.getBoolean("retain_forever"));

    /** 详情/重试用：取全部列（含 result_json，需要完整的行）。 */
    private static final String COLUMNS = """
            id, task_id, user_id, client_request_id, file_path, subtitle_path, file_name,
            source_lang, target_lang, formats, status, stage, progress,
            error_code, error_message, result_json, retry_count, created_at, updated_at,
            expires_at, retain_forever
            """;

    /** 列表专用：不含 result_json。Worker 跑起来后每条任务挂着几百条字幕，一页 20 条就是几 MB，必须排除。 */
    private static final String LIST_COLUMNS = """
            id, task_id, user_id, client_request_id, file_path, subtitle_path, file_name,
            source_lang, target_lang, formats, status, stage, progress,
            error_code, error_message, retry_count, created_at, updated_at,
            expires_at, retain_forever
            """;

    /**
     * 列表专用 RowMapper（与 LIST_COLUMNS 配套）。
     * 因为 ResultSet 里根本没有 result_json 这一列，不能用 ROW_MAPPER（会 getString 抛错），
     * 这里结果体里也不关心 resultJson，直接置 null。
     */
    private static final RowMapper<TaskRow> LIST_ROW_MAPPER = (rs, i) -> new TaskRow(
            rs.getLong("id"),
            rs.getString("task_id"),
            rs.getString("user_id"),
            rs.getString("client_request_id"),
            rs.getString("file_path"),
            rs.getString("subtitle_path"),
            rs.getString("file_name"),
            rs.getString("source_lang"),
            rs.getString("target_lang"),
            rs.getString("formats"),
            rs.getString("status"),
            rs.getString("stage"),
            rs.getInt("progress"),
            rs.getString("error_code"),
            rs.getString("error_message"),
            null,
            rs.getInt("retry_count"),
            rs.getTimestamp("created_at").toLocalDateTime(),
            rs.getTimestamp("updated_at").toLocalDateTime(),
            timestampOrNull(rs.getTimestamp("expires_at")),
            rs.getBoolean("retain_forever"));

    /** 新增任务，初始状态 QUEUED。userId 为 null 表示匿名提交（未登录或老版本客户端）。 */
    public void insert(String taskId, String filePath, String subtitlePath, String fileName,
                       String sourceLang, String targetLang, String status, int progress,
                       String userId) {
        String sql = """
                INSERT INTO translate_task
                    (task_id, user_id, file_path, subtitle_path, file_name, source_lang, target_lang,
                     status, progress, retry_count, expires_at, retain_forever)
                VALUES (:task_id, :user_id, :file_path, :subtitle_path, :file_name, :source_lang,
                        :target_lang, :status, :progress, 0,
                        DATE_ADD(NOW(), INTERVAL 1 DAY), FALSE)
                """;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("task_id", taskId)
                .addValue("user_id", userId)
                .addValue("file_path", filePath)
                .addValue("subtitle_path", subtitlePath)
                .addValue("file_name", fileName)
                .addValue("source_lang", sourceLang)
                .addValue("target_lang", targetLang)
                .addValue("status", status)
                .addValue("progress", progress);
        jdbc.update(sql, params);
    }

    /**
     * 第一个注册的用户接手历史匿名任务。
     *
     * 加登录之前提交的任务 user_id 全是 NULL，如果列表只查 user_id = 自己，
     * 这些老任务会在所有人的界面里消失，看着像数据丢了。所以让第一个注册的人认领，
     * 之后的用户老老实实只看自己的。
     */
    public int claimAnonymousTasks(String userId) {
        String sql = "UPDATE translate_task SET user_id = :user_id WHERE user_id IS NULL";
        return jdbc.update(sql, new MapSqlParameterSource("user_id", userId));
    }

    /** 按 taskId 查询任务详情。 */
    public Optional<TaskRow> findByTaskId(String taskId) {
        String sql = "SELECT " + COLUMNS + " FROM translate_task WHERE task_id = :task_id";
        List<TaskRow> rows = jdbc.query(sql, new MapSqlParameterSource("task_id", taskId), ROW_MAPPER);
        return rows.stream().findFirst();
    }

    /**
     * 分页查询任务列表（不含 result_json，响应要轻），按创建时间倒序。
     * userId 为 null 时只返回匿名任务，保证未登录访问看不到别人提交的内容。
     */
    public List<TaskRow> findPage(int page, int size, String userId) {
        long offset = (long) (page - 1) * size;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("limit", size)
                .addValue("offset", offset)
                .addValue("user_id", userId);
        String where = userId == null ? " WHERE user_id IS NULL" : " WHERE user_id = :user_id";
        String sql = "SELECT " + LIST_COLUMNS + " FROM translate_task" + where
                + " ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset";
        return jdbc.query(sql, params, LIST_ROW_MAPPER);
    }

    /** 统计当前用户可见的任务总数，供分页返回 total。 */
    public long count(String userId) {
        MapSqlParameterSource params = new MapSqlParameterSource("user_id", userId);
        String where = userId == null ? " WHERE user_id IS NULL" : " WHERE user_id = :user_id";
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM translate_task" + where, params, Long.class);
        return total == null ? 0 : total;
    }

    /** 删除任务记录，返回受影响行数。 */
    public int deleteByTaskId(String taskId) {
        return jdbc.update("DELETE FROM translate_task WHERE task_id = :task_id",
                new MapSqlParameterSource("task_id", taskId));
    }

    /** 用户设置永久保留；取消时按任务状态重新计算默认过期时间。 */
    public void setRetention(String taskId, boolean retainForever) {
        String sql = """
                UPDATE translate_task
                SET retain_forever = :retain_forever,
                    expires_at = CASE
                        WHEN :retain_forever = TRUE THEN NULL
                        WHEN status = 'SUCCEEDED' THEN DATE_ADD(NOW(), INTERVAL 7 DAY)
                        ELSE DATE_ADD(NOW(), INTERVAL 1 DAY)
                    END,
                    updated_at = NOW()
                WHERE task_id = :task_id
                """;
        jdbc.update(sql, new MapSqlParameterSource()
                .addValue("task_id", taskId)
                .addValue("retain_forever", retainForever));
    }

    /** 只选择终态且到期的任务，避免清理正在处理的媒体。 */
    public List<TaskRow> findExpired(int limit) {
        String sql = "SELECT " + LIST_COLUMNS
                + " FROM translate_task"
                + " WHERE retain_forever = FALSE"
                + " AND status NOT IN ('QUEUED', 'RUNNING')"
                + " AND expires_at IS NOT NULL AND expires_at <= NOW()"
                + " ORDER BY expires_at ASC LIMIT :limit";
        return jdbc.query(sql, new MapSqlParameterSource("limit", Math.max(1, limit)), LIST_ROW_MAPPER);
    }

    /**
     * 是否还有其他任务引用同一个物理文件。
     * 重试任务不复制文件，而是复用原任务的 file_path，所以删目录前必须先确认没有别的任务还在用它。
     */
    public boolean existsByFilePath(String filePath, String excludeTaskId) {
        String sql = "SELECT COUNT(*) FROM translate_task WHERE file_path = :file_path AND task_id <> :task_id";
        Long count = jdbc.queryForObject(sql, new MapSqlParameterSource()
                .addValue("file_path", filePath)
                .addValue("task_id", excludeTaskId), Long.class);
        return count != null && count > 0;
    }

    // ==================================================================
    // 以下方法供 Worker 使用：认领任务、写进度、落结果
    // ==================================================================

    /**
     * 取最多 limit 条排队中的任务，先来先做（按 created_at 正序）。
     * 用 LIST_COLUMNS 而不是 COLUMNS：Worker 只需要 task_id / 语言 / 文件路径，
     * 不需要 result_json，取回来也是浪费。
     */
    public List<TaskRow> findQueued(int limit) {
        String sql = "SELECT " + LIST_COLUMNS
                + " FROM translate_task WHERE status = 'QUEUED'"
                + " ORDER BY created_at ASC, id ASC LIMIT :limit";
        return jdbc.query(sql, new MapSqlParameterSource("limit", Math.max(1, limit)), LIST_ROW_MAPPER);
    }

    /**
     * 认领一个任务：只有当前状态还是 QUEUED 才能改成功。
     *
     * 为什么 UPDATE 里还要带 status = 'QUEUED' 这个条件：
     * 两个线程同时查到同一个任务时，第二条 UPDATE 会因为 status 已经变成 RUNNING 而影响 0 行，
     * 于是知道自己没抢到。这就是最轻量的乐观锁，不需要额外的锁表。
     *
     * 顺带把 error_code / error_message 清空，保证重试的任务不会带着上次的错误信息。
     *
     * @return true 表示认领成功，false 表示被别人抢先了
     */
    public boolean claim(String taskId) {
        String sql = """
                UPDATE translate_task
                SET status = 'RUNNING',
                    stage = 'EXTRACT_AUDIO',
                    progress = 1,
                    error_code = NULL,
                    error_message = NULL,
                    updated_at = NOW()
                WHERE task_id = :task_id AND status = 'QUEUED'
                """;
        return jdbc.update(sql, new MapSqlParameterSource("task_id", taskId)) == 1;
    }

    /** 更新进度。Worker 已经做过节流，这里就是一条普通 UPDATE。 */
    public void updateProgress(String taskId, String stage, int progress) {
        String sql = """
                UPDATE translate_task
                SET stage = :stage, progress = :progress, updated_at = NOW()
                WHERE task_id = :task_id
                """;
        jdbc.update(sql, new MapSqlParameterSource()
                .addValue("task_id", taskId)
                .addValue("stage", stage)
                .addValue("progress", Math.max(0, Math.min(100, progress))));
    }

    /**
     * 任务成功：写终态、进度拉满、把流水线产出的 result.json 原样存进 result_json。
     *
     * 为什么要 CAST(:result_json AS JSON)：
     * result_json 列是 MySQL 的 JSON 类型，直接传 String 参数时驱动会当成普通字符串，
     * 遇到长文本或特殊字符可能插入失败。显式 CAST 让 MySQL 自己解析并校验这份 JSON。
     */
    public void markSucceeded(String taskId, String resultJson) {
        String sql = """
                UPDATE translate_task
                SET status = 'SUCCEEDED',
                    stage = 'RENDER',
                    progress = 100,
                    error_code = NULL,
                    error_message = NULL,
                    result_json = CAST(:result_json AS JSON),
                    expires_at = CASE
                        WHEN retain_forever = TRUE THEN NULL
                        ELSE DATE_ADD(NOW(), INTERVAL 7 DAY)
                    END,
                    updated_at = NOW()
                WHERE task_id = :task_id
                """;
        jdbc.update(sql, new MapSqlParameterSource()
                .addValue("task_id", taskId)
                .addValue("result_json", resultJson));
    }

    /**
     * 删除还在排队的任务，只有状态仍是 QUEUED 才删得掉。
     *
     * 用户点删除和 Worker 认领任务可能同时发生：Worker 的 claim 是
     * UPDATE ... WHERE status='QUEUED'，这里用 DELETE ... WHERE status='QUEUED'，
     * 谁先执行谁赢，输的那一方影响 0 行、自己知道没抢到，不会出现“记录删了但 Worker 还在跑”。
     *
     * @return true 表示删掉了，false 表示刚好被 Worker 领走
     */
    public boolean deleteIfQueued(String taskId) {
        return jdbc.update("DELETE FROM translate_task WHERE task_id = :task_id AND status = 'QUEUED'",
                new MapSqlParameterSource("task_id", taskId)) == 1;
    }

    /** 任务失败：写错误码和原因，progress 保留在失败时的位置，前端能看出卡在哪一步。 */
    public void markFailed(String taskId, String errorCode, String errorMessage) {
        String sql = """
                UPDATE translate_task
                SET status = 'FAILED',
                    error_code = :error_code,
                    error_message = :error_message,
                    expires_at = CASE
                        WHEN retain_forever = TRUE THEN NULL
                        ELSE DATE_ADD(NOW(), INTERVAL 1 DAY)
                    END,
                    updated_at = NOW()
                WHERE task_id = :task_id
                """;
        jdbc.update(sql, new MapSqlParameterSource()
                .addValue("task_id", taskId)
                .addValue("error_code", errorCode)
                .addValue("error_message", errorMessage));
    }

    /**
     * 启动时清理上个进程遗留的 RUNNING 任务。
     *
     * 场景：后端正在跑任务时你按了 Ctrl+C，或者电脑重启了。数据库里那条记录会永远停在
     * RUNNING，Worker 也不会再碰它（只找 QUEUED），前端就一直转圈。
     * 这里统一标成失败，用户可以点重试重新排队。
     *
     * 单机部署这样做没问题；以后多实例部署要改成"带心跳超时的回收"，不能一启动就全杀。
     *
     * @return 被标记的任务条数
     */
    public int recoverInterrupted() {
        String sql = """
                UPDATE translate_task
                SET status = 'FAILED',
                    error_code = '50001',
                    error_message = '服务重启导致任务中断，请点重试',
                    expires_at = CASE
                        WHEN retain_forever = TRUE THEN NULL
                        ELSE DATE_ADD(NOW(), INTERVAL 1 DAY)
                    END,
                    updated_at = NOW()
                WHERE status = 'RUNNING'
                """;
        return jdbc.update(sql, Map.of());
    }

    private static java.time.LocalDateTime timestampOrNull(java.sql.Timestamp value) {
        return value == null ? null : value.toLocalDateTime();
    }
}
