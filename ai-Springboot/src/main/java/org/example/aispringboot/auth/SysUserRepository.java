/*
 * SysUserRepository 用户表访问。
 * 只做三件事：按用户名查、插入、统计用户数（用来判断是不是第一个注册的人）。
 */
package org.example.aispringboot.auth;

import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SysUserRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public SysUserRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<SysUser> ROW_MAPPER = (rs, i) -> new SysUser(
            rs.getString("user_id"),
            rs.getString("username"),
            rs.getString("password_hash"),
            rs.getString("role"),
            rs.getTimestamp("created_at").toLocalDateTime());

    private static final String SELECT_COLUMNS =
            "SELECT user_id, username, password_hash, role, created_at FROM sys_user";

    public Optional<SysUser> findByUsername(String username) {
        String sql = SELECT_COLUMNS + " WHERE username = :username";
        List<SysUser> rows = jdbc.query(sql, new MapSqlParameterSource("username", username), ROW_MAPPER);
        return rows.stream().findFirst();
    }

    public Optional<SysUser> findByUserId(String userId) {
        String sql = SELECT_COLUMNS + " WHERE user_id = :user_id";
        List<SysUser> rows = jdbc.query(sql, new MapSqlParameterSource("user_id", userId), ROW_MAPPER);
        return rows.stream().findFirst();
    }

    public boolean existsByUsername(String username) {
        String sql = "SELECT COUNT(*) FROM sys_user WHERE username = :username";
        Long count = jdbc.queryForObject(sql, new MapSqlParameterSource("username", username), Long.class);
        return count != null && count > 0;
    }

    public long count() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", new MapSqlParameterSource(), Long.class);
        return count == null ? 0 : count;
    }

    public void insert(String userId, String username, String passwordHash) {
        insert(userId, username, passwordHash, "USER");
    }

    public void insert(String userId, String username, String passwordHash, String role) {
        String sql = """
                INSERT INTO sys_user (user_id, username, password_hash, role)
                VALUES (:user_id, :username, :password_hash, :role)
                """;
        jdbc.update(sql, new MapSqlParameterSource()
                .addValue("user_id", userId)
                .addValue("username", username)
                .addValue("password_hash", passwordHash)
                .addValue("role", role));
    }

    public record SysUser(String userId, String username, String passwordHash, String role,
                          java.time.LocalDateTime createdAt) {
    }
}
