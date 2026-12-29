package tw.lawflow.impact;

import java.util.*;
import tw.lawflow.impact.Draft.Issue;
import tw.lawflow.law.*;

/** 合併模型判斷與程式掃描。原則是寧可多列給人看：任何一方認為有影響，都不會被另一方默默刪掉。 */
final class Merger {
    /** issue 為 CHECK 代表需要人判斷，但沒有可用的草稿。 */
    record Item(String ruleNo, List<String> changeNos, String source, String issue, String quote, String proposedText, String note) {}
    record Result(List<Item> items, List<String> notices) {}

    private Merger() {}

    static Result merge(CaseFile c, Map<String, List<String>> triage, List<String> missingRules, List<Draft> drafts) {
        var items = new LinkedHashMap<String, Item>();
        var missing = new ArrayList<Item>();
        var notices = new ArrayList<String>();
        var noImpact = new HashMap<String, String>();
        var notNeeded = new LinkedHashMap<String, String>(); // 考慮過要不要新增條文，結論是不需要
        for (var original : drafts) {
            var draft = complete(original, c);
            var raised = Checker.check(draft, c);
            // 只有說明文字的數字對不上時，判斷與草稿仍可用；拿掉說明，不必整項轉人工
            boolean noteOnly = !raised.isEmpty() && raised.stream().allMatch(e -> e.startsWith("note"));
            var d = noteOnly ? new Draft(draft.ruleNo(), draft.changeNos(), draft.issue(), draft.quote(), draft.proposedText(), "模型的說明含有無法核對的內容，已省略", draft.basis()) : draft;
            var errors = noteOnly ? List.<String>of() : raised;
            boolean usable = errors.isEmpty();
            var known = d.changeNos() == null ? List.<String>of() : d.changeNos().stream().filter(n -> c.change(n).isPresent()).distinct().toList();
            // 模型堅持要補、但程式確認補了也沒有差別：不列入清單，改成提醒，讓人看得到這個決定
            String unneeded = usable || known.isEmpty() || d.ruleNo() != null && c.rule(d.ruleNo()).isEmpty() ? null : Checker.unnecessary(new Draft(d.ruleNo(), known, d.issue(), d.quote(), d.proposedText(), d.note(), d.basis()), c);
            if (unneeded != null) {
                if (d.ruleNo() == null) known.forEach(n -> notNeeded.put(n, unneeded));
                else {
                    noImpact.put(d.ruleNo(), unneeded);
                    notices.add("模型建議補充第 " + d.ruleNo() + " 條，未採用：" + unneeded);
                }
            }
            else if (usable && d.issue() == Issue.NO_IMPACT && d.ruleNo() == null) known.forEach(n -> notNeeded.put(n, d.note()));
            else if (usable && d.issue() == Issue.NO_IMPACT) noImpact.put(d.ruleNo(), d.note());
            else if (usable && d.issue() == Issue.OUT_OF_SCOPE) {
                noImpact.put(d.ruleNo(), d.note());
                notices.add("第 " + d.ruleNo() + " 條不受這次修正影響，但可能有其他疑慮：" + Objects.toString(d.note(), "未說明"));
            }
            else if (usable && d.issue() == Issue.MISSING) missing.add(new Item(null, known, "AGENT", d.issue().name(), null, d.proposedText(), d.note()));
            else if (d.ruleNo() != null && c.rule(d.ruleNo()).isPresent() && !known.isEmpty())
                items.putIfAbsent(d.ruleNo(), usable ? new Item(d.ruleNo(), known, "AGENT", d.issue().name(), d.quote(), d.proposedText(), d.note())
                        : new Item(d.ruleNo(), known, "AGENT", "CHECK", null, null, "模型草稿未通過查核：" + String.join("；", errors)));
            else if (!usable && d.ruleNo() == null) notices.add("有一項新增條文的建議未通過查核，未採用（" + String.join("、", known) + "）：" + String.join("；", errors));
        }
        // 初篩認為相關、後來卻沒有交出草稿的，也要列出
        triage.forEach((change, rules) -> {
            if (rules != null && c.change(change).isPresent()) for (String no : rules)
                if (c.rule(no).isPresent() && !items.containsKey(no) && !noImpact.containsKey(no)) items.put(no, new Item(no, List.of(change), "AGENT", "CHECK", null, null, "模型認為可能受影響，但沒有提出草稿"));
        });
        // 模型根本沒有看、或看了卻沒交代的條文也要核對；程式只負責法條明列的天數與級別
        for (var r : c.rules()) {
            var old = items.get(r.no());
            if (old != null && old.proposedText() != null) continue;
            var affected = c.changes().stream().filter(x -> !Substance.missingTiers(r.text(), x.oldText(), x.newText()).isEmpty() || !Substance.withStandards(r.text(), x.oldText(), x.newText()).equals(r.text())).toList();
            if (affected.isEmpty()) continue;
            var done = complete(new Draft(r.no(), affected.stream().map(CaseFile.Change::no).toList(), Issue.NO_IMPACT, null, null, null), c);
            if (Checker.check(done, c).isEmpty()) items.put(r.no(), new Item(r.no(), done.changeNos(), old == null ? "RULE" : old.source(), done.issue().name(), done.quote(), done.proposedText(), done.note()));
        }
        // 新設的假別不能沒有人提：模型沒有交出可用的條文時，用新條文寫出最基本的一條
        var texts = new ArrayList<>(c.rules().stream().map(tw.lawflow.rule.RuleArticle::text).toList());
        items.values().stream().map(Item::proposedText).filter(Objects::nonNull).forEach(texts::add);
        missing.stream().map(Item::proposedText).forEach(texts::add);
        var before = c.changes().stream().map(x -> Objects.requireNonNullElse(x.oldText(), "")).toList();
        for (var x : c.changes()) if (x.kind() == Diff.Kind.ADDED) Substance.newLeave(List.of(x.newText()), before, texts).ifPresent(t -> {
            missing.add(new Item(null, List.of(x.no()), "RULE", Issue.MISSING.name(), null, t, "整份規則都沒有提到這次新設的假別，模型也沒有交出可用的條文；這是程式依新條文寫出的基本版本，請補上公司的申請方式"));
            texts.add(t);
        });
        for (var h : c.hits()) {
            var old = items.get(h.ruleNo());
            if (old == null) items.put(h.ruleNo(), new Item(h.ruleNo(), h.changeNos(), "RULE", "CHECK", h.quote(), null,
                    h.reason() + (noImpact.containsKey(h.ruleNo()) ? "；模型判斷不受影響：" + Objects.toString(noImpact.get(h.ruleNo()), "未說明") : "")));
            else {
                var all = new TreeSet<>(Comparator.comparingInt((String s) -> Integer.parseInt(s.substring(1))));
                all.addAll(old.changeNos());
                all.addAll(h.changeNos());
                items.put(h.ruleNo(), new Item(old.ruleNo(), List.copyOf(all), old.source().equals("RULE") ? "RULE" : "BOTH", old.issue(), old.quote(), old.proposedText(), old.note() == null ? h.reason() : old.note()));
            }
        }
        var skipped = c.changes().stream().map(CaseFile.Change::no).filter(n -> triage.get(n) == null).toList();
        if (!skipped.isEmpty() && !triage.isEmpty()) notices.add("模型沒有評估到 " + String.join("、", skipped) + "，請人工檢視");
        // 整條新增的法條若和工作規則有關，一定要有結論；模型沒交代就提醒人，不能悄悄消失
        var expected = new LinkedHashSet<>(missingRules);
        for (var x : c.changes()) if (x.kind() == Diff.Kind.ADDED && !Objects.requireNonNullElse(triage.get(x.no()), List.<String>of()).isEmpty()) expected.add(x.no());
        var undrafted = expected.stream().filter(n -> c.change(n).isPresent() && !notNeeded.containsKey(n) && missing.stream().noneMatch(m -> m.changeNos().contains(n))).toList();
        if (!undrafted.isEmpty()) notices.add("模型認為工作規則缺少 " + String.join("、", undrafted) + " 的對應條文，但沒有可用的草稿，請人工檢視");
        var skippedArticles = c.changes().stream().filter(x -> x.kind() == Diff.Kind.ADDED && notNeeded.containsKey(x.no())).map(x -> "第 " + x.articleNo() + " 條（" + Objects.toString(notNeeded.get(x.no()), "未說明") + "）").toList();
        if (!skippedArticles.isEmpty()) notices.add("以下法條是這次新增的，模型判斷不需要另立工作規則，請確認：" + String.join("、", skippedArticles));
        var out = new ArrayList<Item>();
        c.rules().forEach(r -> { if (items.containsKey(r.no())) out.add(items.get(r.no())); });
        out.addAll(missing);
        return new Result(out, notices);
    }

    /** 模型修正幾次後仍漏掉法條明列的天數或級別時，由程式照新條文補上，並在說明裡講清楚是程式補的。 */
    private static Draft complete(Draft d, CaseFile c) {
        if (d != null && d.ruleNo() == null && d.issue() == Issue.MISSING && d.changeNos() != null && d.proposedText() != null) {
            var old = c.changes().stream().map(x -> Objects.requireNonNullElse(x.oldText(), "")).toList();
            var limit = d.changeNos().stream().map(n -> c.change(n).orElse(null)).filter(x -> x != null && x.kind() == Diff.Kind.ADDED).map(x -> Substance.missingLimit(d.proposedText(), x.newText(), old)).flatMap(Optional::stream).findFirst();
            if (limit.isPresent()) return new Draft(null, d.changeNos(), d.issue(), null, d.proposedText().strip() + limit.get() + "。", "程式核對後，依新條文補上：" + limit.get(), d.basis());
        }
        var rule = d == null || d.ruleNo() == null || d.issue() == null || d.changeNos() == null ? null : c.rule(d.ruleNo()).orElse(null);
        if (rule == null) return d;
        boolean untouched = d.issue() == Issue.NO_IMPACT || d.issue() == Issue.OUT_OF_SCOPE || d.proposedText() == null || d.proposedText().isBlank();
        var changes = d.changeNos().stream().map(n -> c.change(n).orElse(null)).filter(Objects::nonNull).toList();
        String start = untouched ? rule.text() : d.proposedText(), text = start, quote = d.quote();
        var gaps = new ArrayList<String>();
        for (var x : changes) {
            var low = Substance.withStandards(text, x.oldText(), x.newText());
            if (!low.equals(text)) gaps.addAll(Substance.shortfalls(text, x.oldText(), x.newText()));
            var tiers = Substance.missingTiers(low, x.oldText(), x.newText());
            gaps.addAll(tiers);
            text = Substance.withTiers(low, tiers);
            // 引文寫錯，但程式找得到過低的那一段原文時，換成那一段
            if (quote == null || !rule.text().contains(quote)) quote = Substance.outdatedPhrase(rule.text(), x.oldText(), x.newText()).orElse(quote);
        }
        if (gaps.isEmpty()) return Objects.equals(quote, d.quote()) ? d : new Draft(d.ruleNo(), d.changeNos(), d.issue(), quote, d.proposedText(), d.note(), d.basis());
        String note = "程式核對後，依新條文補上：" + String.join("；", gaps);
        boolean raised = !Substance.outdatedPhrase(rule.text(), changes.getFirst().oldText(), changes.getFirst().newText()).isEmpty();
        String basis = changes.stream().flatMap(x -> Substance.of(x.oldText(), x.newText()).stream()).findFirst().orElse(null);
        return new Draft(d.ruleNo(), d.changeNos(), untouched ? raised ? Issue.BELOW_STANDARD : Issue.INCOMPLETE : d.issue(), quote, text, note.length() > 200 ? note.substring(0, 200) : note, basis);
    }
}
