package tw.lawflow.rule;

import java.util.*;
import java.util.stream.*;
import tw.lawflow.law.*;

/**
 * 不靠模型的掃描：工作規則引用了被修正的條文，或照抄了已被改掉的文字。
 * 它是模型的安全網，也是評測基準。search 則在工作規則太長時用來先篩選。
 */
public final class RuleScanner {
    public record Hit(String ruleNo, Set<Integer> changes, String reason, String quote) {}
    private static final int WINDOW = 4;

    private RuleScanner() {}

    public static List<Hit> scan(String lawName, List<Diff.Change> changes, List<RuleArticle> rules) {
        var out = new ArrayList<Hit>();
        for (var r : rules) {
            var matched = new TreeSet<Integer>();
            String reason = null, quote = null;
            String text = Numerals.normalize(r.text());
            for (int i = 0; i < changes.size(); i++) {
                var c = changes.get(i);
                if (cites(r.text(), lawName, c.articleNo())) {
                    matched.add(i);
                    if (reason == null) { reason = "條文引用了" + lawName + "第 " + c.articleNo() + " 條"; }
                }
                String old = overlap(Numerals.normalize(c.oldText()), Numerals.normalize(c.newText()), text);
                if (old != null) {
                    matched.add(i);
                    if (quote == null) { quote = old; reason = "仍使用修正前的文字「" + old + "」"; }
                }
            }
            if (!matched.isEmpty()) out.add(new Hit(r.no(), matched, reason, quote));
        }
        return out;
    }

    /** 舊條文有、新條文沒有，而工作規則照用的最長片段。只看含有中文的片段，且長度至少 4。 */
    static String overlap(String before, String after, String rule) {
        String best = null;
        for (int i = 0; i + WINDOW <= before.length(); i++) {
            String w = before.substring(i, i + WINDOW);
            if (after.contains(w) || !rule.contains(w) || w.matches(".*[，。；、：:,;（）()].*")) continue;
            int end = i + WINDOW;
            while (end < before.length() && rule.contains(before.substring(i, end + 1)) && "，。；、：:,;（）()".indexOf(before.charAt(end)) < 0) end++;
            String s = before.substring(i, end);
            if (best == null || s.length() > best.length()) best = s;
        }
        return best;
    }

    static boolean cites(String text, String lawName, String articleNo) {
        var m = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(lawName) + "\\s*(第\\s*[〇零一二三四五六七八九十百0-9]+(?:-[0-9]+)?\\s*條(?:之[一二三四五六七八九十0-9]+)?)").matcher(text);
        while (m.find()) if (Numerals.articleNo(m.group(1)).equals(articleNo)) return true;
        return false;
    }

    /** 中文雙字 BM25。回傳依相關度排序的條號。 */
    public static List<String> search(String query, List<RuleArticle> rules, int limit) {
        var docs = rules.stream().map(r -> grams((r.title() == null ? "" : r.title() + r.title()) + r.text())).toList();
        double avg = docs.stream().mapToInt(d -> d.values().stream().mapToInt(x -> x).sum()).average().orElse(1);
        var score = new double[rules.size()];
        for (String g : grams(query).keySet()) {
            long df = docs.stream().filter(d -> d.containsKey(g)).count();
            if (df == 0) continue;
            double idf = Math.log(1 + (rules.size() - df + 0.5) / (df + 0.5));
            for (int i = 0; i < score.length; i++) {
                int tf = docs.get(i).getOrDefault(g, 0), len = docs.get(i).values().stream().mapToInt(x -> x).sum();
                score[i] += idf * tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * len / avg));
            }
        }
        return IntStream.range(0, score.length).filter(i -> score[i] > 0).boxed().sorted(Comparator.comparingDouble(i -> -score[i])).limit(limit).map(i -> rules.get(i).no()).toList();
    }

    private static Map<String, Integer> grams(String s) {
        String t = Numerals.normalize(s).replaceAll("[^\\p{L}\\p{N}]", "");
        var out = new HashMap<String, Integer>();
        for (int i = 0; i + 2 <= t.length(); i++) out.merge(t.substring(i, i + 2), 1, Integer::sum);
        return out;
    }
}
