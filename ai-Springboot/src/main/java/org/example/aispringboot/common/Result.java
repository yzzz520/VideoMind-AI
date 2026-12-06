/*
 * Result 统一响应信封。
 * 所有 JSON 接口都返回 { code, message, data }，与前端 client.ts 的 Envelope 一一对应。
 * code 永远是数字：0 表示成功，非 0 表示失败（见 ErrorCode）。
 */
package org.example.aispringboot.common;

public record Result<T>(int code, String message, T data) {

    public static <T> Result<T> ok(T data) {
        return new Result<>(0, "success", data);
    }

    public static <T> Result<T> ok() {
        return new Result<>(0, "success", null);
    }

    public static <T> Result<T> error(int code, String message) {
        return new Result<>(code, message, null);
    }

    public static <T> Result<T> error(ErrorCode errorCode) {
        return new Result<>(errorCode.getCode(), errorCode.getDefaultMessage(), null);
    }
}