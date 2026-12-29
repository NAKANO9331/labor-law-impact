package tw.lawflow.law;

import java.time.LocalDate;
import java.util.*;
import java.util.regex.*;

/**
 * 判斷每一條修正何時施行。依據是官方沿革文字，不使用模型；看不懂的寫法回傳 UNKNOWN，由人確認。
 * 「自公布／發布日施行」依中央法規標準法第 13 條，自公布或發布當日起算第三日生效。
 */
public record Effective(Status status, LocalDate on, String basis) {
    public enum Status { DATED, PENDING, UNKNOWN }

    private static final String CN = "[〇零一二三四五六七八九十百]+";
    private static final String DATE = "(?:中華民國)?(" + CN + "|[0-9]+)年(" + CN + "|[0-9]+)月(" + CN + "|[0-9]+)日";
    private static final String LIST = "第([0-9、～~\\-]+)條";
    private static final String GO = "(?:起)?(?:施行|生效)";
    private static final Pattern EXCEPT_DATED = Pattern.compile("(?<!刪)除" + LIST + "(?:條文)?(?:定?自|於)" + DATE + GO + "外[，,]?(?:其餘)?(?:修正)?(?:條文)?(?:均)?自(?:公布|發布)日" + GO);
    private static final Pattern EXCEPTION = Pattern.compile("(?:(?<!刪)除(?:第|附|本)|但第)");
    private static final Pattern DECREED = Pattern.compile("定自" + DATE + GO);
    private static final Pattern DATED = Pattern.compile("(?:(?<!定)自|之日[（(])" + DATE + "[）)]?" + GO);
    private static final Pattern AFTER = Pattern.compile("自(?:公布|發布)(?:日)?後(" + CN + "|[0-9]+)(個月|年|日)" + GO);
    private static final Pattern DELEGATED = Pattern.compile("施行日期[，,]?(?:另)?(?:由[^，。；]{2,20}?(?:以命令|另)?定之|另定之)");
    private static final Pattern IMMEDIATE = Pattern.compile("自(?:公布|發布)日" + GO);

    /** 回傳條號 → 施行資訊；只包含傳入的條號。 */
    public static Map<String, Effective> resolve(LawDocument d, Collection<String> changed) {
        String h = d.latestHistory();
        var out = new LinkedHashMap<String, Effective>();
        var immediate = new Effective(Status.DATED, d.modifiedOn().plusDays(2), "公布或發布日起算第三日生效（中央法規標準法第 13 條）");
        var except = EXCEPT_DATED.matcher(h);
        if (except.find() && EXCEPTION.matcher(h).results().count() == 1) {
            var special = expand(except.group(1));
            var later = date(except.toMatchResult(), 2);
            changed.forEach(a -> out.put(a, special.contains(a) ? later : immediate));
            // 特別條號沒有出現在本次修正裡，代表文字與比對結果對不上
            if (!special.stream().allMatch(changed::contains)) changed.forEach(a -> out.put(a, unknown(h)));
        } else {
            var all = whole(d, h, immediate);
            changed.forEach(a -> out.put(a, all));
        }
        if (contradicts(d, out.values())) changed.forEach(a -> out.put(a, unknown(h)));
        return out;
    }

    /** 整次修正同一天施行的情形；帶有例外條款而上面沒能解析的，一律不猜。 */
    private static Effective whole(LawDocument d, String h, Effective immediate) {
        if (EXCEPTION.matcher(h).find()) return unknown(h);
        var decreed = DECREED.matcher(h).results().toList();
        var dated = DATED.matcher(h).results().toList();
        var after = AFTER.matcher(h).results().toList();
        if (decreed.size() + dated.size() + after.size() > 1) return unknown(h);
        if (decreed.size() == 1) return date(decreed.getFirst(), 1);
        if (dated.size() == 1) return date(dated.getFirst(), 1);
        if (after.size() == 1) {
            var m = after.getFirst();
            int n = Numerals.parse(m.group(1));
            var on = switch (m.group(2)) { case "個月" -> d.modifiedOn().plusMonths(n); case "年" -> d.modifiedOn().plusYears(n); default -> d.modifiedOn().plusDays(n); };
            return new Effective(Status.DATED, on, m.group());
        }
        if (DELEGATED.matcher(h).find()) return new Effective(Status.PENDING, null, "已公布，但施行日期尚未確定");
        return !h.contains("施行") && !h.contains("生效") || IMMEDIATE.matcher(h).find() ? immediate : unknown(h);
    }

    /** 官方「生效日期」欄位若屬於同一次修正，卻與解析結果不同，就交給人確認。 */
    private static boolean contradicts(LawDocument d, Collection<Effective> found) {
        if (!d.effectiveDate().matches("[0-9]{8}")) return false;
        var note = Pattern.compile(DATE).matcher(d.effectiveNote());
        if (note.find() && !roc(note.toMatchResult(), 1).equals(d.modifiedOn())) return false; // 前一次修正留下的說明
        if (d.effectiveDate().equals("99991231")) return found.stream().noneMatch(e -> e.status() == Status.PENDING);
        if (d.effectiveDate().compareTo(d.modifiedOn().toString().replace("-", "")) < 0) return false;
        return found.stream().noneMatch(e -> e.on() != null && e.on().toString().replace("-", "").equals(d.effectiveDate()));
    }

    private static Effective unknown(String h) { return new Effective(Status.UNKNOWN, null, "無法自動判斷施行日，請人工確認：" + (h.length() > 300 ? h.substring(h.length() - 300) : h)); }

    private static Effective date(MatchResult m, int group) { return new Effective(Status.DATED, roc(m, group), m.group()); }

    private static LocalDate roc(MatchResult m, int g) {
        return LocalDate.of(Numerals.parse(m.group(g)) + 1911, Numerals.parse(m.group(g + 1)), Numerals.parse(m.group(g + 2)));
    }

    /** 「2、15～17、22-1～22-3」展開成條號集合。 */
    static Set<String> expand(String list) {
        var out = new LinkedHashSet<String>();
        for (String part : list.split("、")) {
            var ends = part.split("[～~]");
            if (ends.length == 1) out.add(ends[0]);
            else if (ends[0].contains("-") && ends[1].contains("-")) {
                String base = ends[0].substring(0, ends[0].indexOf('-'));
                for (int i = Integer.parseInt(ends[0].substring(base.length() + 1)); i <= Integer.parseInt(ends[1].substring(ends[1].indexOf('-') + 1)); i++) out.add(base + "-" + i);
            } else for (int i = Integer.parseInt(ends[0]); i <= Integer.parseInt(ends[1]); i++) out.add(String.valueOf(i));
        }
        return out;
    }
}
