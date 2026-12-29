package tw.lawflow.law;

import java.util.*;
import java.util.regex.*;

/** 中文數字與「數量 + 單位」的正規化，讓「八星期」「8 週」「８星期」可以互相比較。 */
public final class Numerals {
    private static final String DIGITS = "〇一二三四五六七八九";
    private static final String CN = "[〇零一二三四五六七八九十百千兩]+";
    private static final Pattern QUANTITY = Pattern.compile("(" + CN + "|[0-9]+(?:\\.[0-9]+)?)\\s*(個月|星期|小時|分鐘|萬元|日|天|週|周|月|年|歲|元|倍|次|人|%|％)");
    private static final Map<String, String> UNIT = Map.of("天", "日", "週", "星期", "周", "星期", "％", "%");

    private Numerals() {}

    /** 只處理一萬以下，足以涵蓋條號、日數與民國年；無法解析時回傳 -1。 */
    public static int parse(String s) {
        if (s.matches("[0-9]+")) return s.length() > 9 ? -1 : Integer.parseInt(s);
        int total = 0, digit = 0;
        for (char c : s.toCharArray()) {
            int unit = c == '十' ? 10 : c == '百' ? 100 : c == '千' ? 1000 : 0;
            if (unit > 0) {
                total += (digit == 0 ? 1 : digit) * unit;
                digit = 0;
            } else {
                int d = c == '零' ? 0 : c == '兩' ? 2 : DIGITS.indexOf(c);
                if (d < 0) return -1;
                digit = d;
            }
        }
        return total + digit;
    }

    public static Set<String> quantities(String text) {
        var out = new LinkedHashSet<String>();
        var m = QUANTITY.matcher(normalize(text));
        while (m.find()) out.add(m.group(1) + m.group(2));
        return out;
    }

    /** 去空白、全形轉半形，並把數量改成阿拉伯數字與統一單位。只供比對，不供顯示。 */
    public static String normalize(String text) {
        String s = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC).replaceAll("\\s+", "");
        return QUANTITY.matcher(s).replaceAll(m -> {
            int n = m.group(1).contains(".") ? -1 : parse(m.group(1));
            return Matcher.quoteReplacement((n < 0 ? m.group(1) : String.valueOf(n)) + UNIT.getOrDefault(m.group(2), m.group(2)));
        });
    }

    /** 「第 9-1 條」「第九條之一」「第9條之1」都轉成 9-1。 */
    public static String articleNo(String raw) {
        var m = Pattern.compile("^第?(" + CN + "|[0-9]+)(?:-([0-9]+))?條?(?:之(" + CN + "|[0-9]+))?$").matcher(raw.replaceAll("\\s+", ""));
        if (!m.find()) throw new IllegalArgumentException("無法解析條號：" + raw);
        String sub = m.group(2) != null ? m.group(2) : m.group(3) != null ? String.valueOf(parse(m.group(3))) : null;
        return parse(m.group(1)) + (sub == null ? "" : "-" + sub);
    }
}
