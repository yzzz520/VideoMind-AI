/*
 * JwtService 极简 JWT（HS256）。
 *
 * 没有引 jjwt 之类的库：这个项目只需要「签发一个不可伪造的身份串、服务端能验回来」，
 * 一个 HMAC-SHA256 就够了，几十行自己写反而少一个依赖、少一场 Jackson 版本冲突。
 *
 * 注意这不是完整实现：不支持 RS256、不支持 JWE、不处理时钟偏移，
 * 只签发和校验自己发出的 token。以后要做刷新令牌/多端登出，再换库。
 */
package org.example.aispringboot.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class JwtService {

    private static final Pattern SUB_PATTERN = Pattern.compile("\"sub\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern NAME_PATTERN = Pattern.compile("\"name\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern ROLE_PATTERN = Pattern.compile("\"role\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern EXP_PATTERN = Pattern.compile("\"exp\"\\s*:\\s*(\\d+)");

    private final byte[] secret;
    private final long tokenHours;

    public JwtService(
            @Value("${videomind.auth.jwt-secret:videomind-local-dev-secret-please-change-0123456789}") String secret,
            @Value("${videomind.auth.token-hours:168}") long tokenHours) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.tokenHours = tokenHours;
    }

    public String issue(String userId, String username, String role) {
        String header = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
        long exp = Instant.now().plus(tokenHours, ChronoUnit.HOURS).getEpochSecond();
        String payload = encode("{\"sub\":\"" + userId + "\",\"name\":\"" + escape(username)
                + "\",\"role\":\"" + escape(role) + "\",\"exp\":" + exp + "}");
        String signingInput = header + "." + payload;
        return signingInput + "." + encode(sign(signingInput));
    }

    /** 校验失败（签名不对、格式不对、过期）统一返回 null，调用方当作未登录 */
    public JwtPayload parse(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return null;
        }
        String signingInput = parts[0] + "." + parts[1];
        byte[] expected = sign(signingInput);
        byte[] actual;
        try {
            actual = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (!MessageDigest.isEqual(expected, actual)) {
            return null;
        }
        String payload;
        try {
            payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Matcher expMatcher = EXP_PATTERN.matcher(payload);
        if (!expMatcher.find()) {
            return null;
        }
        if (Instant.now().getEpochSecond() > Long.parseLong(expMatcher.group(1))) {
            return null;
        }
        Matcher subMatcher = SUB_PATTERN.matcher(payload);
        if (!subMatcher.find()) {
            return null;
        }
        Matcher nameMatcher = NAME_PATTERN.matcher(payload);
        Matcher roleMatcher = ROLE_PATTERN.matcher(payload);
        // 旧 token 没有 role 字段，按普通用户处理，不会误升权
        String role = roleMatcher.find() ? roleMatcher.group(1) : "USER";
        return new JwtPayload(subMatcher.group(1), nameMatcher.find() ? nameMatcher.group(1) : "", role);
    }

    private byte[] sign(String signingInput) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("JWT 签名失败", e);
        }
    }

    private static String encode(String text) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 用户名只允许字母数字下划线中文，这里再兜一次底，防止拼出坏 JSON */
    private static String escape(String value) {
        return value == null ? "" : value.replace("\\", "").replace("\"", "");
    }

    public record JwtPayload(String userId, String username, String role) {
    }
}
