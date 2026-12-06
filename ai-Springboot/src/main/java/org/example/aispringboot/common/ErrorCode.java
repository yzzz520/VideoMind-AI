/*
 * ErrorCode 错误码枚举。
 * 数字码与「前端接口契约 v2」1.2 错误码表完全一致：
 * 0 成功；4xxxx 请求级错误；5xxxx 任务/系统级错误。
 */
package org.example.aispringboot.common;

public enum ErrorCode {

    SUCCESS(0, "success"),
    INVALID_PARAM(40001, "参数错误"),
    FILE_TOO_LARGE(40002, "文件超过 2GB 上限"),
    UNSUPPORTED_FORMAT(40003, "文件格式不支持"),
    INVALID_LANGUAGE(40004, "语言不支持"),
    FILE_EMPTY(40005, "文件为空"),
    UNAUTHORIZED(40101, "未登录或无权限"),
    FORBIDDEN(40301, "禁止访问"),
    TASK_NOT_FOUND(40401, "任务不存在"),
    TASK_NOT_RETRYABLE(40901, "任务当前状态不可重试"),
    TASK_ALREADY_RUNNING(40902, "任务已在处理中"),
    RATE_LIMITED(42901, "请求过于频繁"),
    INTERNAL_ERROR(50001, "系统内部错误"),
    ASR_FAILED(50002, "语音识别失败"),
    TRANSLATE_FAILED(50003, "翻译失败"),
    WORKER_TIMEOUT(50004, "处理超时"),
    STORAGE_ERROR(50005, "存储错误"),
    MEDIA_ERROR(50006, "媒体文件无法解析"),
    MODEL_UNAVAILABLE(50007, "模型暂不可用");

    private final int code;
    private final String defaultMessage;

    ErrorCode(int code, String defaultMessage) {
        this.code = code;
        this.defaultMessage = defaultMessage;
    }

    public int getCode() {
        return code;
    }

    public String getDefaultMessage() {
        return defaultMessage;
    }
}