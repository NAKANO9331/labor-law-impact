package tw.lawflow.law;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 法規新增的內容裡，哪些才需要寫進工作規則。
 * 補助、保險、租稅、授權訂定辦法、組織設置與純粹的條次引用，員工不會因為規則沒寫就少了權利，先由程式排除，不交給模型猜。
 */
public final class Substance {
    /** 出現在子句裡，就只排除那個子句。 */
    private static final Pattern CLAUSE = Pattern.compile("補助|津貼|保險年資|租稅|所得額|適用(?:本|前|第).{0,8}規定$|依.{0,12}相關法[令規].{0,4}(?:辦理|規定)$");
    /** 整句都是主管機關、業者或組織的事。 */
    private static final Pattern SENTENCE = Pattern.compile("^(?:事業單位|中央主管機關|製造者|直轄市)|^本法所稱|^指|主管機關.{0,12}(?:定之|公告之)|罰鍰|罰金|徒刑|按次處罰|處罰$|^(?:故意)?違反(?:第|本法)|^自.{0,40}止$|(?:公布|發布)之條文|修正(?:公布|發布)之|應置|設置安全衛生|標準及規則|合格人員充任|認可之(?:機關|機構|訓練)|不適用之$");
    private static final String FILLER = "[雇主公司應給予並由之的將者員工]";
    private static final String PERSON = "受僱者|從業人員|員工|勞工|同仁|夥伴";
    private static final Pattern REFERENCE = Pattern.compile("適用(?:本|前|第).{0,8}規定$");
    private static final Pattern LEAVE = Pattern.compile("(陪產|產檢|育兒|育嬰|\\p{IsHan})假[^。；假]{0,16}?(?<![第逾0-9])([0-9]+)(日|星期)(?![前內起以])");
    /** 「有七日陪產檢及陪產假」：天數寫在假別前面。 */
    private static final Pattern LEAVE_AFTER = Pattern.compile("(?<![第逾0-9])([0-9]+)(日|星期)(?:的|之|有薪)?(陪產|產檢|育兒|育嬰|[婚喪產事])假");
    private static final Pattern DELEGATES = Pattern.compile("(?:依|按|比照)[^。；]{0,20}(?:法|法令|規則|準則|規定)[^。；]{0,10}辦理");

    private static final Pattern GENERAL = Pattern.compile("(?:本規則|其他)?(?:未規定|未盡|未訂)[^。；]{0,12}依[^。；]{0,60}(?:法令|規定)[^。；]{0,4}辦理");

    private Substance() {}

    /** 附則常見的「本規則未規定事項，依相關法令辦理」。 */
    public static boolean generalClause(String rule) { return GENERAL.matcher(rule).find(); }

    /** 這次新增、而且可能需要寫進工作規則的句子。每一句都是新條文的原文。 */
    public static List<String> of(String before, String after) {
        var items = administrativeItems(after);
        return Diff.newContent(before, after).stream().filter(s -> items.stream().noneMatch(i -> i.contains(s)) && !SENTENCE.matcher(s).find()).map(Substance::trim).filter(s -> s.length() >= 4).toList();
    }

    /** 「得申請補助：一、…二、…」：標題是行政作業，底下的各款也是。 */
    private static List<String> administrativeItems(String text) {
        var out = new ArrayList<String>();
        boolean inside = false;
        for (String line : Objects.requireNonNullElse(text, "").split("\\R")) {
            String l = line.strip();
            if (!l.matches("^[（(]?[一二三四五六七八九十]+[、）)].*")) inside = l.endsWith("：") && Arrays.stream(l.split("[，：]")).anyMatch(Substance::administrative);
            else if (inside) out.add(l);
        }
        return out;
    }

    /** 從頭尾去掉行政作業的子句；夾在中間的保留，否則就不是原文了。 */
    private static String trim(String sentence) {
        var parts = new ArrayList<>(List.of(sentence.split("，")));
        if (parts.stream().anyMatch(p -> p.contains("津貼") || p.contains("申請補助")) && parts.stream().filter(p -> !administrative(p)).noneMatch(p -> p.contains("應"))) return "";
        if (REFERENCE.matcher(sentence).find()) return ""; // 整句只是說明適用哪一條
        while (!parts.isEmpty() && administrative(parts.getLast())) parts.removeLast();
        while (!parts.isEmpty() && administrative(parts.getFirst())) parts.removeFirst();
        return String.join("，", parts);
    }

    private static boolean administrative(String clause) { return CLAUSE.matcher(clause.strip()).find(); }

    /** 草稿比現行條文多寫了什麼。只多了行政作業、條次引用，或「雇主應」之類不影響權利的字，就回傳空清單。 */
    public static List<String> additions(String rule, String proposed) {
        String whole = Numerals.normalize(rule).replaceAll("[，。；、：:,;]", "");
        var old = clauses(rule);
        String kept = Arrays.stream(proposed.split("[。；\n]+")).filter(x -> !REFERENCE.matcher(x.strip()).find()).collect(java.util.stream.Collectors.joining("。"));
        return clauses(kept).stream().filter(p -> !whole.contains(p.replaceAll("[、：:]", "")) && !administrative(p)).filter(p -> old.stream().noneMatch(o -> trivial(o, p))).toList();
    }

    /** 要補的每一個子句，另一條規則都已經寫了。子句太短（例如只有「應予同意」）看不出是不是同一件事，一律不算。 */
    public static boolean covered(List<String> additions, String other) {
        String whole = Numerals.normalize(other);
        var theirs = clauses(other);
        return !additions.isEmpty() && additions.stream().mapToInt(a -> a.replaceAll(FILLER, "").length()).sum() >= 8
                && additions.stream().allMatch(a -> whole.contains(a) || theirs.stream().anyMatch(o -> restates(o, a, whole)));
    }

    /** 草稿有多少比例的文字（連續三字）取自這條規則，0 到 1。 */
    public static double share(String rule, String proposed) {
        String from = plain(rule), to = plain(proposed);
        int all = to.length() - 2;
        return all <= 0 ? 0 : (double) java.util.stream.IntStream.range(0, all).filter(i -> from.contains(to.substring(i, i + 3))).count() / all;
    }

    private static String plain(String text) { return Numerals.normalize(text).replaceAll("[，。；、：:,;（）()]", ""); }

    private static final Map<String, Pattern> CONCEPTS = Map.ofEntries(Map.entry("未請畢", Pattern.compile("[未沒](?:有)?[休請](?:完|畢)")), Map.entry("併計", Pattern.compile("併入|合併|併計")),
            Map.entry("產假", Pattern.compile("(?<!陪)產假")), Map.entry("產檢假", Pattern.compile("產檢假")), Map.entry("陪產假", Pattern.compile("陪產假")), Map.entry("育兒假", Pattern.compile("育兒假")),
            Map.entry("留職停薪", Pattern.compile("留職停薪|留停")), Map.entry("提前復工", Pattern.compile("提[前早](?:銷假|復工|回|返)")), Map.entry("同意", Pattern.compile("同意|不得拒絕")), Map.entry("流產", Pattern.compile("流產")),
            Map.entry("監護", Pattern.compile("監護")), Map.entry("收養", Pattern.compile("收養")), Map.entry("申訴", Pattern.compile("申訴")), Map.entry("調查", Pattern.compile("調查")), Map.entry("霸凌", Pattern.compile("霸凌")), Map.entry("騷擾", Pattern.compile("騷擾")));

    /**
     * 草稿改寫或新增的每一句，規則（這條或別條）是否已經用別的說法寫過。「沒休完的天數併入產假」和「未請畢之產檢假日數，應合併產假給予」是同一件事。
     * 一句至少要有三個概念（或兩個概念加上數量、一個概念加上三個數量）才判斷；概念、數量都要被同一句現有條文涵蓋，含有禁止字眼的一律不算。
     */
    public static boolean restated(String rule, String proposed, List<String> rules) {
        String now = plain(rule);
        var changed = pieces(proposed).stream().filter(p -> !now.contains(plain(p))).toList();
        var have = rules.stream().flatMap(r -> pieces(r).stream()).toList();
        return !changed.isEmpty() && changed.stream().allMatch(p -> {
            var needs = concepts(p);
            // 只有兩個概念時，還要有相同的數量才算同一件事（第九到第十四星期提早回來＋應予同意）
            int numbers = Numerals.quantities(p).size();
            return needs.size() >= (numbers == 0 ? 3 : numbers < 3 ? 2 : 1) && !p.matches("(?s).*(?:不得(?!拒絕|逾|超過|少於)|不予|不可|不能|免予).*")
                    && have.stream().anyMatch(h -> concepts(h).containsAll(needs) && Numerals.quantities(h).containsAll(Numerals.quantities(p)));
        });
    }

    /**
     * 要補的每一句都是修正前就有的規定（例如同時撫育二名子女時合併計算），不是這次修正造成的缺漏。
     * 和舊條文某一句數量相同、文字最接近，而且比任何一句新增內容都接近，才算。
     */
    public static boolean alreadyInOldLaw(String rule, String proposed, String before, String after) {
        String now = plain(rule);
        var changed = pieces(proposed).stream().filter(p -> !now.contains(plain(p))).toList();
        var old = pieces(Objects.requireNonNullElse(before, ""));
        var added = of(before, after);
        return !changed.isEmpty() && changed.stream().allMatch(p -> {
            double was = old.stream().filter(o -> Numerals.quantities(o).equals(Numerals.quantities(p))).mapToDouble(o -> share(o, p)).max().orElse(0);
            return was >= 0.6 && was > added.stream().mapToDouble(a -> share(a, p)).max().orElse(0);
        });
    }

    private static List<String> pieces(String text) { return Arrays.stream(text.split("[。；\\n]+")).map(String::strip).filter(x -> !x.isEmpty()).toList(); }

    private static Set<String> concepts(String text) {
        var out = new TreeSet<String>();
        CONCEPTS.forEach((k, v) -> { if (v.matcher(text).find()) out.add(k); });
        return out;
    }

    private static final Pattern TIER = Pattern.compile("(?:([0-9]+)個月以上)?未滿([0-9]+)個月(\\p{IsHan}{2,4}?)者");

    /**
     * 法條依情形分級給假（未滿二個月流產者十日、二至三個月者二星期），而規則已經談到這種情形、卻漏了其中一級。
     * 模型常因為分娩的天數夠了就判定合規，或只補一級，所以由程式逐級核對。回傳缺少的新條文句子。
     */
    public static List<String> missingTiers(String rule, String before, String after) {
        String text = Numerals.normalize(rule).replaceAll("未達|不足|不滿", "未滿");
        return of(before, after).stream().filter(s -> {
            var m = TIER.matcher(Numerals.normalize(s));
            if (!m.find() || !text.contains(m.group(3)) || Pattern.compile("(?:不論|無論|不分|一律|凡)[^。；]{0,12}" + m.group(3) + "|" + m.group(3) + "[^。；]{0,6}一律").matcher(text).find()) return false;
            String months = m.group(2) + "個月";
            return m.group(1) == null ? !Pattern.compile("(?<!以上)(?<!以上[、，])未滿" + months + "|(?<![0-9])" + months + "(?:以下|以內|內)").matcher(text).find()
                    : !Pattern.compile("(?<![0-9])" + m.group(1) + "個月[^。；0-9]{0,8}" + months).matcher(text).find();
        }).toList();
    }

    /** 把缺少的級別接在規則談到這種情形的那一句後面。只用新條文的字，不推算。 */
    public static String withTiers(String rule, List<String> missing) {
        String out = rule;
        for (String s : missing) {
            var m = Pattern.compile("月(\\p{IsHan}{2,4}?)者").matcher(s);
            if (!m.find()) continue;
            int at = out.lastIndexOf(m.group(1));
            if (at < 0) continue;
            while (at < out.length() && "。；\n".indexOf(out.charAt(at)) < 0) at++;
            out = out.substring(0, at) + "；" + s.replace("應使其停止工作，", "") + out.substring(at);
        }
        return out;
    }

    private static final String NUM = "[〇零一二三四五六七八九十百兩]+|[0-9]+", UNIT = "日|天|週|周|星期", NAME = "陪產檢及陪產|陪產|產檢|育兒|育嬰|[婚喪產]";
    private static final Pattern RAW = Pattern.compile("(?:(" + NAME + ")假[^。；假\\n]{0,16}?(?<![第逾0-9〇零一二三四五六七八九十百兩])(" + NUM + ")\\s*(" + UNIT + ")(?![前內起以]))"
            + "|(?:(?<![第逾0-9〇零一二三四五六七八九十百兩])(" + NUM + ")\\s*(" + UNIT + ")(?:的|之|有薪)?(" + NAME + ")假)");

    /**
     * 把停在舊標準的給假天數換成新標準，其餘文字一字不動。只在對得上時才換：新標準只有一種天數，
     * 或舊標準與新標準依大小一一對應（一、八星期 → 二、十四星期）。對不上就保留原文，留給人處理。
     */
    public static String withStandards(String rule, String before, String after) {
        var low = shortfallsByLeave(rule, before, after);
        if (low.isEmpty()) return rule;
        var was = leaves(before);
        var now = leaves(after);
        var m = RAW.matcher(rule);
        var out = new StringBuilder();
        while (m.find()) {
            boolean front = m.group(1) != null;
            String name = front ? m.group(1) : m.group(6), num = front ? m.group(2) : m.group(4), unit = Set.of("日", "天").contains(front ? m.group(3) : m.group(5)) ? "日" : "星期";
            String key = (name.equals("陪產檢及陪產") ? "陪產" : name) + "假|" + unit;
            int value = Numerals.parse(num);
            Integer to = null;
            if (low.getOrDefault(key, Set.of()).contains(value)) {
                var gone = new ArrayList<>(was.getOrDefault(key, new TreeSet<>()));
                gone.removeAll(now.get(key));
                var come = new ArrayList<>(now.get(key));
                come.removeAll(was.getOrDefault(key, new TreeSet<>()));
                if (gone.size() == come.size() && gone.contains(value)) to = come.get(gone.indexOf(value));
                else if (now.get(key).size() == 1) to = now.get(key).first();
            }
            if (to == null || to <= value) continue;
            int start = front ? m.start(2) : m.start(4), end = front ? m.end(2) : m.end(4);
            String hit = m.group();
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(hit.substring(0, start - m.start()) + (num.matches("[0-9]+") ? to.toString() : chinese(to)) + hit.substring(end - m.start())));
        }
        return m.appendTail(out).toString();
    }

    private static String chinese(int n) {
        String d = "〇一二三四五六七八九";
        if (n > 99) return String.valueOf(n);
        return n < 10 ? d.substring(n, n + 1) : (n < 20 ? "" : d.substring(n / 10, n / 10 + 1)) + "十" + (n % 10 == 0 ? "" : d.substring(n % 10, n % 10 + 1));
    }

    /** 條文裡寫著過低天數的那一小段原文，當作引文。 */
    public static Optional<String> outdatedPhrase(String rule, String before, String after) {
        String fixed = withStandards(rule, before, after);
        if (fixed.equals(rule)) return Optional.empty();
        var kept = pieces(fixed);
        return pieces(rule).stream().filter(p -> !kept.contains(p)).findFirst();
    }

    /** 這次新設的假別（例如育兒假），整份規則都沒有提到時，直接用新條文寫出最基本的一條。 */
    public static Optional<String> newLeave(List<String> addedArticles, List<String> oldTexts, List<String> texts) {
        var leave = topics(addedArticles, oldTexts).stream().filter(t -> t.endsWith("假") && texts.stream().noneMatch(x -> x.contains(t))).findFirst();
        return leave.map(t -> addedArticles.stream().flatMap(a -> of("", a).stream()).filter(x -> x.contains(t)).limit(2)
                .map(x -> x.replaceFirst("^前項", "").replace("受僱者", "員工")).collect(java.util.stream.Collectors.joining("。")) + "。").filter(x -> x.length() > 10);
    }

    /** 新增條文寫了新假別，卻漏了法條明列的日數上限：回傳漏掉的那一句。 */
    public static Optional<String> missingLimit(String proposed, String added, List<String> oldTexts) {
        var written = Numerals.quantities(proposed);
        return topics(List.of(added), oldTexts).stream().filter(t -> t.endsWith("假") && proposed.contains(t)).flatMap(t -> of("", added).stream().filter(x -> x.contains(t)))
                .filter(x -> Numerals.quantities(x).stream().anyMatch(q -> q.endsWith("日") && !written.contains(q))).map(x -> x.replaceFirst("^前項", "").replace("受僱者", "員工")).findFirst();
    }

    /** 草稿新增的每一句都取自這條新法條。 */
    public static boolean from(String rule, String proposed, String added) {
        String now = plain(rule);
        var changed = pieces(proposed).stream().filter(p -> !now.contains(plain(p))).toList();
        return !changed.isEmpty() && changed.stream().allMatch(p -> share(added, p) >= 0.6);
    }

    /** 全新的假別被塞進不相干的條文（例如把育兒假寫進事假）。原本就在談同一制度的條文不算。 */
    public static Optional<String> misplaced(String rule, String proposed, List<String> addedArticles, List<String> oldTexts) {
        var topics = topics(addedArticles, oldTexts);
        boolean related = topics.stream().anyMatch(t -> java.util.stream.IntStream.rangeClosed(0, Math.max(0, t.length() - 4)).anyMatch(i -> t.length() < 4 ? rule.contains(t) : rule.contains(t.substring(i, i + 4))));
        return related ? Optional.empty() : topics.stream().filter(t -> t.endsWith("假") && proposed.contains(t)).findFirst();
    }

    /** a 是 o 的複述：沒有少字，多出來的詞在同一條裡本來就有（「未請畢之日數」→「未請畢之產檢假日數」）。 */
    private static boolean restates(String o, String a, String whole) {
        o = o.replaceAll(PERSON, "");
        a = a.replaceAll(PERSON, "");
        if (o.length() < 4 || !Numerals.quantities(o).equals(Numerals.quantities(a))) return false;
        String from = o, to = a;
        return Diff.characters(o, a).stream().filter(p -> !p.op().equals("=")).allMatch(p -> p.text().replaceAll(FILLER, "").isEmpty()
                || to.contains(p.text()) && !from.contains(p.text()) && p.text().length() >= 2 && whole.contains(p.text()));
    }

    private static List<String> clauses(String text) { return Arrays.stream(Numerals.normalize(text).split("[，。；,;]+")).filter(s -> !s.isBlank()).toList(); }

    private static boolean trivial(String old, String now) {
        if (!Numerals.quantities(old).equals(Numerals.quantities(now))) return false;
        var changed = new StringBuilder();
        for (var p : Diff.characters(old, now)) if (!p.op().equals("=")) changed.append(p.text());
        return changed.toString().replaceAll(FILLER, "").isEmpty();
    }

    /**
     * 條文裡已經談到這項新制度、天數也寫了，並載明其餘依法令辦理（寫在同一條，或整份規則有概括條款）：細節由法令補足，不必逐項照抄。
     * 主題詞是新法條反覆出現、舊法條沒有的詞（例如「育兒假」「職場霸凌」），必須全部出現才算。
     */
    public static boolean delegated(String rule, boolean general, List<String> addedArticles, List<String> oldTexts) {
        var topics = topics(addedArticles, oldTexts);
        String text = Numerals.normalize(rule);
        var days = new HashSet<String>();
        addedArticles.forEach(a -> Numerals.quantities(a).stream().filter(q -> q.matches("[0-9]+(日|星期)")).forEach(days::add));
        return !topics.isEmpty() && topics.stream().allMatch(text::contains) && Numerals.quantities(rule).containsAll(days) && (general || DELEGATES.matcher(text).find());
    }

    static Set<String> topics(List<String> added, List<String> oldTexts) {
        String now = String.join("。", added), old = String.join("。", oldTexts);
        var count = new HashMap<String, Integer>();
        for (int n = 3; n <= 6; n++) for (int i = 0; i + n <= now.length(); i++) {
            String w = now.substring(i, i + n);
            if (w.matches("\\p{IsHan}+") && !w.matches(".*[之或者及與於應得為前項].*") && !old.contains(w)) count.merge(w, 1, Integer::sum);
        }
        int max = count.values().stream().mapToInt(x -> x).max().orElse(0);
        if (max < 3) return Set.of();
        var often = count.entrySet().stream().filter(e -> e.getValue() * 10 >= max * 7).map(Map.Entry::getKey).toList();
        return new TreeSet<>(often.stream().filter(w -> often.stream().noneMatch(o -> o.length() > w.length() && o.contains(w))).toList());
    }

    /** 同一種假，規則的天數還停在舊標準，或比新標準的每一種天數都少。回傳說明；看不出來就回傳空清單。 */
    public static List<String> shortfalls(String rule, String before, String after) {
        var now = leaves(after);
        var out = new ArrayList<String>();
        shortfallsByLeave(rule, before, after).forEach((leave, days) -> days.forEach(d -> out.add(leave.replace("|", " ") + "：規則寫 " + d + "，新標準是 " + now.get(leave))));
        return out;
    }

    private static Map<String, Set<Integer>> shortfallsByLeave(String rule, String before, String after) {
        var now = leaves(after);
        var old = leaves(before);
        var changed = new HashSet<String>();
        of(before, after).forEach(s -> changed.addAll(leaves(s).keySet()));
        var out = new LinkedHashMap<String, Set<Integer>>();
        leaves(rule).forEach((leave, days) -> {
            if (!changed.contains(leave)) return;
            var standard = now.get(leave);
            for (int d : days) if (!standard.contains(d) && (old.getOrDefault(leave, new TreeSet<>()).contains(d) || d < standard.first()))
                out.computeIfAbsent(leave, k -> new TreeSet<>()).add(d);
        });
        return out;
    }

    /** 「產假|星期」→ {2, 4, 14} */
    private static Map<String, TreeSet<Integer>> leaves(String text) {
        var out = new LinkedHashMap<String, TreeSet<Integer>>();
        String s = Numerals.normalize(Objects.requireNonNullElse(text, "")).replace("陪產檢及陪產假", "陪產假");
        var before = LEAVE_AFTER.matcher(s);
        var rest = new StringBuilder(); // 已經配對的拿掉，「七日產檢假，十四日陪產假」才不會把十四日算給產檢假
        while (before.find()) {
            out.computeIfAbsent(before.group(3) + "假|" + before.group(2), k -> new TreeSet<>()).add(Integer.parseInt(before.group(1)));
            before.appendReplacement(rest, "。");
        }
        var m = LEAVE.matcher(before.appendTail(rest));
        while (m.find()) out.computeIfAbsent(m.group(1) + "假|" + m.group(3), k -> new TreeSet<>()).add(Integer.parseInt(m.group(2)));
        return out;
    }
}
