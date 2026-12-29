package tw.lawflow.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;

class RememberingPasswordEncoderTest {
    int slowCalls;
    Instant now = Instant.EPOCH;
    final PasswordEncoder slow = new PasswordEncoder() {
        @Override public String encode(CharSequence raw) { return "h:" + raw; }
        @Override public boolean matches(CharSequence raw, String encoded) { slowCalls++; return encoded.equals("h:" + raw); }
    };
    final RememberingPasswordEncoder it = new RememberingPasswordEncoder(slow, Duration.ofMinutes(5), new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    });

    @Test void successIsRememberedUntilItExpires() {
        for (int i = 0; i < 5; i++) assertThat(it.matches("right", "h:right")).isTrue();
        assertThat(slowCalls).isEqualTo(1);
        now = now.plus(Duration.ofMinutes(5));
        assertThat(it.matches("right", "h:right")).isTrue();
        assertThat(slowCalls).isEqualTo(2);
    }

    @Test void failureIsNeverRememberedAndNeverBenefitsFromASuccess() {
        assertThat(it.matches("right", "h:right")).isTrue();
        for (int i = 0; i < 3; i++) assertThat(it.matches("wrong", "h:right")).isFalse();
        assertThat(slowCalls).isEqualTo(4);
        assertThat(it.matches("right", "h:changed")).isFalse(); // 改過密碼
    }
}
