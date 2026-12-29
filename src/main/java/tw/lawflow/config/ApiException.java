package tw.lawflow.config;

import java.util.Map;
import org.springframework.http.HttpStatus;

public class ApiException extends RuntimeException {
    public final HttpStatus status;
    public final Map<String, Object> detail;

    public ApiException(HttpStatus status, String message, Map<String, Object> detail) {
        super(message);
        this.status = status;
        this.detail = detail;
    }

    public static ApiException conflict(String m) { return new ApiException(HttpStatus.CONFLICT, m, Map.of()); }
    public static ApiException notFound() { return new ApiException(HttpStatus.NOT_FOUND, "找不到資料", Map.of()); }
}
