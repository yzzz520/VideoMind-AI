/*
 * 认证接口的响应体。
 * 和前端 src/auth/session.ts 里的 AuthPayload 一一对应：{ token, user }。
 */
package org.example.aispringboot.auth;

public record AuthView(String token, UserView user) {

    public record UserView(String userId, String username, String role, String createdAt) {
    }
}
