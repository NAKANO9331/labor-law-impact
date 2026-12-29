package tw.lawflow.config;

import jakarta.validation.ConstraintViolationException;
import java.util.stream.Collectors;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.http.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class ErrorHandler extends ResponseEntityExceptionHandler {
    /** 指出是哪個欄位有問題，不只回「格式錯誤」。 */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException e, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        String detail = e.getBindingResult().getFieldErrors().stream().map(f -> f.getField() + "：" + f.getDefaultMessage()).sorted().collect(Collectors.joining("；"));
        return ResponseEntity.badRequest().body(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail));
    }

    @ExceptionHandler
    ProblemDetail api(ApiException e) {
        var p = ProblemDetail.forStatusAndDetail(e.status, e.getMessage());
        e.detail.forEach(p::setProperty);
        return p;
    }

    @ExceptionHandler({IllegalArgumentException.class, ConstraintViolationException.class})
    ProblemDetail invalid(RuntimeException e) { return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage()); }

    /** 資料庫連線用完：快速回報忙碌，不讓使用者空等，也避免請求越積越多。 */
    @ExceptionHandler({CannotGetJdbcConnectionException.class, CannotCreateTransactionException.class})
    ResponseEntity<ProblemDetail> busy() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "2").body(ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "系統忙碌中，請稍後再試"));
    }

    @ExceptionHandler
    ProblemDetail duplicate(DuplicateKeyException e) { return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "資料已存在"); }
}
