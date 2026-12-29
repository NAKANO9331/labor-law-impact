package tw.lawflow.impact;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tw.lawflow.config.LawflowProperties;

/** 呼叫 Python Agent 服務。回傳內容一律視為不可信。 */
@Component
class AgentClient {
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Usage(String model, String promptVersion, Integer llmCalls, Integer inputTokens, Integer outputTokens, Integer peakInputTokens) {}
    /** triage：每個修正編號 → 可能受影響的工作規則條號；null 值代表模型沒有評估到。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Reply(Map<String, List<String>> triage, List<String> missing, List<Draft> drafts, Usage usage) {}

    private final RestClient http;

    AgentClient(LawflowProperties props, RestClient.Builder builder) {
        var cfg = props.agent();
        if (!cfg.enabled()) {
            http = null;
            return;
        }
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(cfg.timeout());
        http = builder.baseUrl(cfg.url()).requestFactory(factory).defaultHeader("X-Agent-Secret", cfg.secret()).build();
    }

    boolean enabled() { return http != null; }

    Reply assess(UUID run, String token) {
        return AgentUnavailableException.guard(() -> http.post().uri("/assessments").contentType(MediaType.APPLICATION_JSON).body(Map.of("runId", run, "token", token)).retrieve().body(Reply.class));
    }
}
