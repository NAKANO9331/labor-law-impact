package tw.lawflow.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("lawflow")
public record LawflowProperties(@Size(min = 12, message = "請設定 APP_USER_PASSWORD（至少 12 字元）") @NotNull String userPassword,
                                @Positive int fullScanChars, @NotNull @Valid Agent agent, @NotNull @Valid Job job) {
    public record Job(@NotNull Duration pollInterval, @NotNull Duration retryDelay, @NotNull Duration lease, @NotNull Duration outageWait, @Min(1) int maxAttempts, @Min(1) int workers) {}

    /** url 留空代表不用模型，只做規則掃描。 */
    public record Agent(@NotNull String url, @NotNull String secret, @NotNull Duration timeout) {
        public boolean enabled() { return !url.isBlank(); }

        @AssertTrue(message = "設定 AGENT_URL 時，AGENT_SECRET 至少 32 字元")
        public boolean isSecretStrongEnough() { return !enabled() || secret.length() >= 32; }
    }
}
