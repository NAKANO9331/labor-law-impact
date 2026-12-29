package tw.lawflow.impact;

/** 連不上 Agent 服務，或模型供應商限流、暫時故障。不是任務本身做錯，所以不算一次失敗的嘗試，等它恢復就好。 */
public class AgentUnavailableException extends RuntimeException {
    AgentUnavailableException(Throwable cause) { super("模型服務暫時連不上，稍後自動重試", cause); }

    /** 只認「連線被拒絕或逾時」；已經送出才斷線的，可能花過模型費用，仍算一次嘗試。 */
    static <T> T guard(java.util.function.Supplier<T> call) {
        try {
            return call.get();
        } catch (org.springframework.web.client.ResourceAccessException e) {
            for (Throwable t = e; t != null; t = t.getCause())
                if (t instanceof java.net.ConnectException || t instanceof java.net.http.HttpConnectTimeoutException) throw new AgentUnavailableException(e);
            throw e;
        } catch (org.springframework.web.client.RestClientResponseException e) {
            // Agent 只在供應商限流或暫時故障時附上 Retry-After；已完成的步驟在斷點裡，再試不會重複花費
            if (e.getStatusCode().value() == 503 && e.getResponseHeaders() != null && e.getResponseHeaders().getFirst("Retry-After") != null) throw new AgentUnavailableException(e);
            throw e;
        }
    }
}
