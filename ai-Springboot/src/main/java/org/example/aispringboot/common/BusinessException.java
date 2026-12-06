/*
 * 业务异常。
 * Controller 中抛出后由 GlobalExceptionHandler 捕获并翻译成统一响应信封，
 * 带对应的 HTTP 状态码（400 / 404 / 409 / 500）。
 */
package org.example.aispringboot.common;

public class BusinessException extends RuntimeException {

    private final int code;
    private final int httpStatus;

    public BusinessException(ErrorCode errorCode) {
        super(errorCode.getDefaultMessage());
        this.code = errorCode.getCode();
        this.httpStatus = defaultHttpStatus(errorCode);
    }

    public BusinessException(ErrorCode errorCode, String message) {
        super(message);
        this.code = errorCode.getCode();
        this.httpStatus = defaultHttpStatus(errorCode);
    }

    public int getCode() {
        return code;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    /** 按契约把业务码映射到语义正确的 HTTP 状态码。 */
    private static int defaultHttpStatus(ErrorCode errorCode) {
        return switch (errorCode) {
            case UNAUTHORIZED -> 401;
            case FORBIDDEN -> 403;
            case TASK_NOT_FOUND -> 404;
            case TASK_NOT_RETRYABLE, TASK_ALREADY_RUNNING -> 409;
            case RATE_LIMITED -> 429;
            case MEDIA_ERROR -> 422;
            case MODEL_UNAVAILABLE -> 503;
            case INTERNAL_ERROR, ASR_FAILED, TRANSLATE_FAILED, WORKER_TIMEOUT, STORAGE_ERROR -> 500;
            default -> 400;
        };
    }
}