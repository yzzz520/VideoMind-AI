/*
 * 全局异常处理器。
 * 负责把所有异常（业务异常、参数校验、multipart 超限、兜底 500）翻译成统一响应信封。
 */
package org.example.aispringboot.common;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Result<Void>> handleBusiness(BusinessException ex) {
        return ResponseEntity.status(ex.getHttpStatus()).body(Result.error(ex.getCode(), ex.getMessage()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result<Void>> handleMaxUpload(MaxUploadSizeExceededException ex) {
        return ResponseEntity.status(400).body(Result.error(ErrorCode.FILE_TOO_LARGE));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result<Void>> handleValidation(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream().findFirst()
                .map(err -> err.getDefaultMessage())
                .orElse(ErrorCode.INVALID_PARAM.getDefaultMessage());
        return ResponseEntity.status(400).body(Result.error(ErrorCode.INVALID_PARAM.getCode(), detail));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleUnknown(Exception ex) {
        org.slf4j.LoggerFactory.getLogger(getClass()).error("Unhandled exception", ex);
        return ResponseEntity.status(500).body(Result.error(ErrorCode.INTERNAL_ERROR));
    }
}