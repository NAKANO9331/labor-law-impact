package tw.lawflow.impact;

import java.util.*;
import java.util.regex.Pattern;
import tw.lawflow.impact.Draft.Issue;
import tw.lawflow.law.*;

/** 查核模型草稿：引文必須是原文、數量必須有出處、不得引用無關條號。它不保證法律判斷正確，那是審閱人的責任。 */
public final class Checker {
    private Checker() {}

    public static List<String> check(Draft d, CaseFile c) {
        var errors = new ArrayList<String>();
        if (d == null || d.issue() == null || d.changeNos() == null || d.changeNos().isEmpty()) return List.of("缺少 issue 或 changeNos");
        var changes = d.changeNos().stream().map(n -> c.change(n).orElse(null)).toList();
        if (changes.contains(null)) return List.of("changeNos 含有不存在的編號");
        var rule = d.ruleNo() == null ? null : c.rule(d.ruleNo()).orElse(null);
        if (d.ruleNo() != null && rule == null) return List.of("ruleNo 不存在：" + d.ruleNo());
        if (d.issue() == Issue.MISSING && rule != null) return List.of("第 " + d.ruleNo() + " 條已經存在，不能用 MISSING；需要補充請用 INCOMPLETE，不需要請用 NO_IMPACT");
        if (rule == null && d.issue() != Issue.MISSING && d.issue() != Issue.NO_IMPACT) return List.of("沒有指定 ruleNo 時，issue 只能是 MISSING 或 NO_IMPACT");

        var allowed = new HashSet<String>();
        changes.forEach(x -> allowed.addAll(Numerals.quantities(x.newText())));
        if (rule != null) allowed.addAll(Numerals.quantities(rule.text()));
        var mentioned = new HashSet<>(allowed);
        changes.forEach(x -> mentioned.addAll(Numerals.quantities(x.oldText())));
        c.rules().forEach(r -> mentioned.addAll(Numerals.quantities(r.text()))); // 模型看得到其他條文，說明時可以提到
        if (d.note() != null) {
            if (d.note().length() > 200) errors.add("note 限 200 字");
            numbers(d.note(), mentioned, "note", errors);
        }
        if (d.issue() == Issue.NO_IMPACT || d.issue() == Issue.OUT_OF_SCOPE) {
            // 規則自稱「優於法令」時模型偶爾會信以為真；天數由程式比
            if (rule != null) for (var x : changes) Substance.shortfalls(rule.text(), x.oldText(), x.newText())
                    .forEach(s -> errors.add("不能判定為不受影響，" + s + "。即使條文寫「優於法令」，仍請以數字比較；低於新標準請用 BELOW_STANDARD"));
            if (rule != null) for (var x : changes) Substance.missingTiers(rule.text(), x.oldText(), x.newText())
                    .forEach(s -> errors.add("不能判定為不受影響，現行條文沒有寫到：" + s + "。請用 INCOMPLETE 補上，並保留原本優於法令的天數"));
            return errors;
        }
        if (d.issue() == Issue.INCOMPLETE || d.issue() == Issue.MISSING) basis(d.basis(), changes, errors);

        if (Set.of(Issue.BELOW_STANDARD, Issue.CONFLICT, Issue.OUTDATED_WORDING).contains(d.issue())
                && (blank(d.quote()) || !squash(rule.text()).contains(squash(d.quote())))) errors.add("quote 必須逐字摘自第 " + d.ruleNo() + " 條，只摘一小段連續文字，不要跨款或省略；可摘的句子：" + brief(Arrays.stream(rule.text().split("[。；\\n]+")).filter(x -> x.strip().length() >= 4).toList()));
        if (blank(d.proposedText())) errors.add("缺少 proposedText");
        else {
            if (d.proposedText().length() > 2000) errors.add("proposedText 過長");
            var why = unnecessary(d, c);
            if (why != null) errors.add(why);
            if (rule != null && squash(rule.text()).equals(squash(d.proposedText()))) errors.add("proposedText 與現行條文相同");
            if (Pattern.compile("^\\s*第[^條]{1,8}條").matcher(d.proposedText()).find()) errors.add("proposedText 只寫條文內容，不要包含條號");
            numbers(d.proposedText(), allowed, "proposedText", errors);
            if (d.issue() == Issue.MISSING) {
                var old = c.changes().stream().map(x -> Objects.requireNonNullElse(x.oldText(), "")).toList();
                for (var x : changes) if (x.kind() == Diff.Kind.ADDED) Substance.missingLimit(d.proposedText(), x.newText(), old).ifPresent(s -> errors.add("新增條文漏了日數上限：" + s + "，請一併寫入"));
            }
            if (changes.stream().anyMatch(x -> copied(d.proposedText(), x.newText()))) errors.add("proposedText 大段照抄法條，請改寫成工作規則的口吻，只保留員工適用的內容");
            // 一條列了好幾種假時，常見的錯誤是改了一種、漏了另一種
            for (var x : changes) Substance.shortfalls(d.proposedText(), x.oldText(), x.newText()).forEach(s -> errors.add("修改後仍低於新標準，" + s + "，請一併改正"));
            if (rule != null) for (var x : changes) Substance.missingTiers(d.proposedText(), x.oldText(), x.newText()).forEach(s -> errors.add("修改後仍漏了：" + s + "，請一併補上"));
            // 只換寫法、沒有提高標準的草稿（8 週 → 八星期）在這裡擋下
            var raised = new HashSet<String>();
            changes.forEach(x -> raised.addAll(x.addedQuantities()));
            if (d.issue() == Issue.BELOW_STANDARD && !raised.isEmpty() && Collections.disjoint(raised, Numerals.quantities(d.proposedText())))
                errors.add("判定低於新標準，但 proposedText 沒有使用任何新條文的數量：" + raised);
            var cite = Pattern.compile(Pattern.quote(c.lawName()) + "\\s*(第\\s*[〇零一二三四五六七八九十百0-9]+(?:-[0-9]+)?\\s*條(?:之[一二三四五六七八九十0-9]+)?)").matcher(d.proposedText());
            while (cite.find()) {
                String no = Numerals.articleNo(cite.group(1));
                boolean known = changes.stream().anyMatch(x -> x.articleNo().equals(no)) || rule != null && squash(rule.text()).contains(squash(cite.group()));
                if (!known) errors.add("引用了與本次修正無關的條號：" + cite.group());
            }
        }
        return errors;
    }

    /**
     * 這項建議加不加，員工的權利都一樣時，回傳原因；否則回傳 null。
     * 工作規則採納前要經過審閱與公告，多報一條就多一次無謂的作業，所以不必要的補充由程式擋下。
     */
    static String unnecessary(Draft d, CaseFile c) {
        if (d.issue() == Issue.NO_IMPACT || d.issue() == Issue.OUT_OF_SCOPE || blank(d.proposedText())) return null;
        var rule = d.ruleNo() == null ? null : c.rule(d.ruleNo()).orElse(null);
        if (rule != null && Substance.share(rule.text(), d.proposedText()) < 0.2) {
            var other = c.rules().stream().filter(r -> !r.no().equals(rule.no()) && Substance.share(r.text(), d.proposedText()) >= 0.5).findFirst();
            if (other.isPresent()) return "proposedText 改的是第 " + other.get().no() + " 條的內容，不是第 " + rule.no() + " 條；第 " + rule.no() + " 條本身沒有缺漏時請用 NO_IMPACT";
        }
        if (d.issue() != Issue.INCOMPLETE && d.issue() != Issue.MISSING) return null;
        var old = c.changes().stream().map(x -> Objects.requireNonNullElse(x.oldText(), "")).toList();
        if (rule != null) {
            if (Substance.restated(rule.text(), d.proposedText(), c.rules().stream().map(tw.lawflow.rule.RuleArticle::text).toList()))
                return "要補的內容現有條文已經用別的說法寫過了，不必重複；沒有其他缺漏時請用 NO_IMPACT";
            if (d.changeNos().stream().map(n -> c.change(n).orElseThrow()).anyMatch(x -> Substance.alreadyInOldLaw(rule.text(), d.proposedText(), x.oldText(), x.newText())))
                return "要補的內容在修正前的法條就有，不是這次修正造成的缺漏；請用 NO_IMPACT";
            var out = d.changeNos().stream().map(n -> c.change(n).orElseThrow()).filter(x -> x.kind() == Diff.Kind.ADDED)
                    .map(x -> Substance.misplaced(rule.text(), d.proposedText(), List.of(x.newText()), old)).flatMap(Optional::stream).findFirst();
            if (out.isPresent()) return "「" + out.get() + "」是全新的制度，不屬於第 " + rule.no() + " 條；要不要另立一條，系統會接著判斷，這一條請用 NO_IMPACT";
        }
        var more = rule == null ? List.<String>of() : Substance.additions(rule.text(), d.proposedText());
        var twin = c.rules().stream().filter(r -> rule != null && !r.no().equals(rule.no()) && Substance.covered(more, r.text())).findFirst();
        if (twin.isPresent()) return "要補的內容第 " + twin.get().no() + " 條已經寫了，不必在這裡重複；沒有其他缺漏時請用 NO_IMPACT";
        if (rule != null && more.isEmpty())
            return "與現行條文相比，只多了補助、條次引用或「雇主應」這類文字，沒有增加員工的權利或義務；沒有其他缺漏時請用 NO_IMPACT";
        var added = d.changeNos().stream().map(n -> c.change(n).orElseThrow()).filter(x -> x.kind() == Diff.Kind.ADDED
                && (rule == null || blank(d.basis()) || squash(x.newText()).contains(squash(d.basis())) || Substance.from(rule.text(), d.proposedText(), x.newText()))).map(CaseFile.Change::newText).toList();
        if (added.isEmpty() || rule != null && !Numerals.quantities(rule.text()).containsAll(Numerals.quantities(d.proposedText()))) return null;
        boolean general = c.rules().stream().anyMatch(r -> Substance.generalClause(r.text()));
        return (rule == null ? c.rules() : List.of(rule)).stream().filter(r -> Substance.delegated(r.text(), general, added, old)).findFirst()
                .map(r -> "第 " + r.no() + " 條已經規定這項制度，工作規則也寫明其餘依法令辦理；事由、對象與程序等細節不必逐項照抄，請用 NO_IMPACT").orElse(null);
    }

    /** 說「需要補充」就要指出這次新增的是哪一句；修正前就有的要求，不算這次的影響。 */
    private static void basis(String basis, List<CaseFile.Change> changes, List<String> errors) {
        if (blank(basis) || squash(basis).length() < 6) errors.add("缺少 basis：請逐字摘錄新條文中這次新增、而工作規則沒有涵蓋的那一句（至少 6 個字）");
        else if (changes.stream().noneMatch(x -> squash(x.newText()).contains(squash(basis))) && near(basis, changes)) return; // 指得出是哪一句，只是省略或跨了句子
        else if (changes.stream().noneMatch(x -> squash(x.newText()).contains(squash(basis)))) errors.add("basis 必須逐字摘自新條文，請從這些句子中挑選並照抄：" + brief(changes.stream().flatMap(x -> Substance.of(x.oldText(), x.newText()).stream()).toList()));
        else {
            var added = changes.stream().flatMap(x -> Substance.of(x.oldText(), x.newText()).stream()).toList();
            if (added.stream().map(Checker::squash).noneMatch(a -> a.contains(squash(basis)) || squash(basis).contains(a)))
                errors.add("basis 的內容在修正前的條文就有，或屬於補助、授權、組織與條次引用，不必寫進工作規則。這次需要處理的只有：" + (added.isEmpty() ? "（沒有需要寫進工作規則的內容）" : brief(added)) + "；都與此無關時，請用 NO_IMPACT");
        }
    }

    /** 不是逐字原文，但七成以上取自這次新增的句子，而且沒有多出別的數量。basis 只用來確認模型談的是這次的修正，不會給人看。 */
    private static boolean near(String basis, List<CaseFile.Change> changes) {
        String added = String.join("。", changes.stream().flatMap(x -> Substance.of(x.oldText(), x.newText()).stream()).toList());
        return Substance.share(added, basis) >= 0.7 && Numerals.quantities(added).containsAll(Numerals.quantities(basis));
    }

    private static String brief(List<String> sentences) { return String.join("／", sentences.stream().limit(8).map(s -> s.length() > 80 ? s.substring(0, 80) : s).toList()); }

    /** 連續 120 字以上與法條相同就算照抄。 */
    private static boolean copied(String text, String law) {
        String t = squash(text), l = squash(law);
        for (int i = 0; i + 120 <= t.length(); i += 20) if (l.contains(t.substring(i, i + 120))) return true;
        return false;
    }

    private static void numbers(String text, Set<String> allowed, String field, List<String> errors) {
        Numerals.quantities(text).stream().filter(q -> !allowed.contains(q)).forEach(q -> errors.add(field + " 的數量沒有出處：" + q));
    }

    private static String squash(String s) { return s == null ? "" : s.replaceAll("[\\s，、。；：,;:「」]+", ""); }
    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
