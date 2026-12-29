package tw.lawflow.config;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Basic 驗證沒有 session，每個請求都會重算一次 bcrypt（約 60 毫秒 CPU），壓測時是最早的瓶頸。
 * 這裡只記住「剛驗證成功」的結果；失敗不記，暴力破解的成本不變。記憶體內只有帶隨機金鑰的 HMAC，沒有密碼。
 */
class RememberingPasswordEncoder implements PasswordEncoder {
    private static final int MAX = 1000;
    private final PasswordEncoder slow;
    private final Duration ttl;
    private final Clock clock;
    private final SecretKeySpec key;
    private final Map<String, Instant> verified = new ConcurrentHashMap<>();

    RememberingPasswordEncoder(PasswordEncoder slow, Duration ttl, Clock clock) {
        this.slow = slow;
        this.ttl = ttl;
        this.clock = clock;
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        this.key = new SecretKeySpec(k, "HmacSHA256");
    }

    @Override public String encode(CharSequence raw) { return slow.encode(raw); }

    @Override public boolean matches(CharSequence raw, String encoded) {
        if (raw == null || encoded == null) return false;
        String id = mac(encoded.length() + ":" + encoded + raw); // 雜湊值也算進去，改密碼後舊結果自然失效
        var until = verified.get(id);
        if (until != null && clock.instant().isBefore(until)) return true;
        if (!slow.matches(raw, encoded)) return false;
        if (verified.size() >= MAX) verified.clear();
        verified.put(id, clock.instant().plus(ttl));
        return true;
    }

    private String mac(String s) {
        try {
            var m = Mac.getInstance("HmacSHA256");
            m.init(key);
            return HexFormat.of().formatHex(m.doFinal(s.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
}
