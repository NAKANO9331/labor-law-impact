package tw.lawflow.law;

import java.util.*;

/** 逐條、逐字比對，全部由程式計算。 */
public final class Diff {
    public enum Kind { ADDED, DELETED, MODIFIED }
    public record Change(String articleNo, Kind kind, String oldText, String newText) {
        /** 舊條文有、新條文沒有的數量，例如「8日」。 */
        public Set<String> removedQuantities() { return minus(Numerals.quantities(oldText), Numerals.quantities(newText)); }
        public Set<String> addedQuantities() { return minus(Numerals.quantities(newText), Numerals.quantities(oldText)); }
    }
    /** op 為 = 、- 或 +，供畫面標示增刪。 */
    public record Segment(String op, String text) {}

    private Diff() {}

    public static List<Change> articles(Map<String, String> before, Map<String, String> after) {
        var out = new ArrayList<Change>();
        after.forEach((no, text) -> {
            String old = before.get(no);
            boolean deletedNow = text.replaceAll("\\s", "").matches("[（(]刪除[）)]");
            if (old == null) out.add(new Change(no, Kind.ADDED, "", text));
            else if (!old.replaceAll("\\s", "").equals(text.replaceAll("\\s", ""))) // 只有換行不同不算修正
                out.add(new Change(no, deletedNow ? Kind.DELETED : Kind.MODIFIED, old, deletedNow ? "" : text));
        });
        before.forEach((no, text) -> { if (!after.containsKey(no)) out.add(new Change(no, Kind.DELETED, text, "")); });
        return out;
    }

    public static List<Segment> characters(String a, String b) {
        int n = a.length(), m = b.length();
        if ((long) n * m > 25_000_000) return List.of(new Segment("-", a), new Segment("+", b));
        var lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--)
            for (int j = m - 1; j >= 0; j--) lcs[i][j] = a.charAt(i) == b.charAt(j) ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
        var out = new ArrayList<Segment>();
        int i = 0, j = 0;
        while (i < n || j < m) {
            if (i < n && j < m && a.charAt(i) == b.charAt(j)) { push(out, "=", a.charAt(i++)); j++; }
            else if (i < n && (j == m || lcs[i + 1][j] >= lcs[i][j + 1])) push(out, "-", a.charAt(i++));
            else push(out, "+", b.charAt(j++));
        }
        return out;
    }

    /**
     * 新條文中「內容真的不同」的句子；只換用語、換條次的句子不算。
     * 模型自己比對新舊全文時，常把修正前就有的義務當成新增，所以由程式先挑出來。
     */
    public static List<String> newContent(String before, String after) {
        var old = sentences(before);
        return sentences(after).stream().filter(s -> old.stream().noneMatch(o -> sameMeaning(o, s))).toList();
    }

    private static List<String> sentences(String text) {
        return Arrays.stream(Objects.requireNonNullElse(text, "").split("[。；：\\r\\n]+")).map(s -> s.strip().replaceFirst("^[（(]?[一二三四五六七八九十]+[、）)]\\s*", "")).filter(s -> s.length() >= 4).toList();
    }

    /** 八成以上相同、數量相同，而且改動的字不涉及「不、得、應」這類會改變意思的字。寧可多列，不可漏列。 */
    private static boolean sameMeaning(String a, String b) {
        if (a.equals(b)) return true;
        if (!Numerals.quantities(a).equals(Numerals.quantities(b))) return false;
        var parts = characters(a, b);
        int same = parts.stream().filter(p -> p.op().equals("=")).mapToInt(p -> p.text().length()).sum();
        return 2.0 * same / (a.length() + b.length()) >= 0.8 && parts.stream().filter(p -> !p.op().equals("=")).noneMatch(p -> p.text().matches("(?s).*[不得應須可免未無非僅或].*"));
    }

    private static void push(List<Segment> out, String op, char c) {
        if (!out.isEmpty() && out.getLast().op().equals(op)) out.set(out.size() - 1, new Segment(op, out.getLast().text() + c));
        else out.add(new Segment(op, String.valueOf(c)));
    }

    private static Set<String> minus(Set<String> a, Set<String> b) {
        var r = new LinkedHashSet<>(a);
        r.removeAll(b);
        return r;
    }
}
