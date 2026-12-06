/*
 * AuthController 认证接口。
 *
 * POST /api/auth/register  { username, password } → { token, user }
 * POST /api/auth/login     { username, password } → { token, user }
 *
 * 这两个路径不需要登录，AuthFilter 只负责解析 token，不做拦截。
 */
package org.example.aispringboot.auth;

import org.example.aispringboot.common.Result;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    public Result<AuthView> register(@RequestBody Credentials body) {
        return Result.ok(authService.register(body.username(), body.password()));
    }

    @PostMapping("/login")
    public Result<AuthView> login(@RequestBody Credentials body) {
        return Result.ok(authService.login(body.username(), body.password()));
    }

    public record Credentials(String username, String password) {
    }
}
