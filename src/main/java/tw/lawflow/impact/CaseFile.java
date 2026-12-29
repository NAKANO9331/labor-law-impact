package tw.lawflow.impact;

import java.util.*;
import tw.lawflow.law.*;
import tw.lawflow.rule.*;

/** 一次評估的固定快照：哪些條文改了、當時的工作規則全文，以及程式掃描結果。 */
public record CaseFile(String lawName, String modifiedOn, List<Change> changes, List<RuleArticle> rules, List<Hit> hits, boolean fullScan) {
    public record Change(String no, String articleNo, Diff.Kind kind, String oldText, String newText, Set<String> removedQuantities, Set<String> addedQuantities, Effective effective) {}
    public record Hit(String ruleNo, List<String> changeNos, String reason, String quote) {}

    public Optional<RuleArticle> rule(String no) { return rules.stream().filter(r -> r.no().equals(no)).findFirst(); }
    public Optional<Change> change(String no) { return changes.stream().filter(c -> c.no().equals(no)).findFirst(); }

    static CaseFile build(String lawName, String modifiedOn, List<LawService.ChangeView> views, List<RuleArticle> rules, int fullScanChars) {
        var raw = views.stream().map(v -> new Diff.Change(v.articleNo(), v.kind(), v.oldText(), v.newText())).toList();
        var changes = new ArrayList<Change>();
        for (int i = 0; i < raw.size(); i++) {
            var v = views.get(i);
            changes.add(new Change(v.seq(), v.articleNo(), v.kind(), v.oldText(), v.newText(), raw.get(i).removedQuantities(), raw.get(i).addedQuantities(), v.effective()));
        }
        var hits = RuleScanner.scan(lawName, raw, rules).stream().map(h -> new Hit(h.ruleNo(), h.changes().stream().map(i -> changes.get(i).no()).toList(), h.reason(), h.quote())).toList();
        return new CaseFile(lawName, modifiedOn, changes, rules, hits, rules.stream().mapToInt(r -> r.text().length()).sum() <= fullScanChars);
    }
}
