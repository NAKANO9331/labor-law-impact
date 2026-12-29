package tw.lawflow;

import static org.assertj.core.api.Assertions.assertThat;
import static tw.lawflow.Fixtures.*;

import java.util.*;
import org.junit.jupiter.api.Test;
import tw.lawflow.impact.*;
import tw.lawflow.impact.CaseFile.Change;
import tw.lawflow.impact.Draft.Issue;
import tw.lawflow.law.*;

class CheckerTest {
    static CaseFile file(String name, String law) {
        var doc = law(law + "-after");
        var out = new ArrayList<Change>();
        for (var c : changes(law)) out.add(new Change("C" + (out.size() + 1), c.articleNo(), c.kind(), c.oldText(), c.newText(), c.removedQuantities(), c.addedQuantities(), Effective.resolve(doc, List.of(c.articleNo())).get(c.articleNo())));
        return new CaseFile(name, "2026", out, rules(), List.of(), true);
    }
    static final CaseFile LEAVE = file("勞工請假規則", "leave"), GENDER = file("性別平等工作法", "gender");
    static Draft marriage(String quote, String text, String note) { return new Draft("7", List.of("C1"), Issue.BELOW_STANDARD, quote, text, note); }
    static final String GOOD = "員工本人結婚者給予婚假十四日，工資照給，應於結婚登記日前十日起三個月內請畢。";

    @Test void groundedDraftIsAccepted() {
        assertThat(Checker.check(marriage("給予婚假八日", GOOD, "由八日提高為十四日"), LEAVE)).isEmpty();
        assertThat(Checker.check(marriage("給予婚假八日", GOOD.replace("十四日", "14 天"), null), LEAVE)).isEmpty(); // 寫法不同仍算同一數量
    }

    @Test void inventedNumberQuoteAndCitationAreRejected() {
        assertThat(Checker.check(marriage("給予婚假八日", GOOD.replace("十四日", "十六日"), null), LEAVE)).contains("proposedText 的數量沒有出處：16日");
        assertThat(Checker.check(marriage("婚假為八日", GOOD, null), LEAVE)).anyMatch(e -> e.contains("逐字摘自"));
        assertThat(Checker.check(marriage("給予婚假八日", GOOD + "依勞工請假規則第五條辦理。", null), LEAVE)).anyMatch(e -> e.contains("無關的條號"));
        assertThat(Checker.check(marriage("給予婚假八日", GOOD, "罰鍰最高 100 萬元"), LEAVE)).anyMatch(e -> e.startsWith("note"));
    }

    @Test void rewordingTheOldStandardIsNotAFix() {
        var c15 = GENDER.changes().stream().filter(c -> c.articleNo().equals("15")).findFirst().orElseThrow();
        assertThat(c15.addedQuantities()).contains("14星期");
        var d = new Draft("11", List.of(c15.no()), Issue.BELOW_STANDARD, "給予產假8週", "女性員工分娩前後，停止工作，給予產假八星期。", null);
        assertThat(Checker.check(d, GENDER)).anyMatch(e -> e.contains("沒有使用任何新條文的數量")).anyMatch(e -> e.contains("修改後仍低於新標準"));
    }

    static Draft more(String basis) { return new Draft("11", List.of(c15().no()), Issue.INCOMPLETE, null, "女性員工分娩前後，停止工作，給予產假十四星期；妊娠二個月以上未滿三個月流產者，給予產假二星期；妊娠未滿二個月流產者，給予產假十日。", null, basis); }
    static Change c15() { return GENDER.changes().stream().filter(c -> c.articleNo().equals("15")).findFirst().orElseThrow(); }

    /** 說「需要補充」必須指出這次新增的文字；拿修正前就有的要求當理由會被退回。 */
    @Test void supplementMustPointToWhatThisAmendmentAdded() {
        assertThat(Checker.check(more("妊娠未滿二個月流產者，應使其停止工作，給予產假十日"), GENDER)).isEmpty();
        assertThat(Checker.check(more(null), GENDER)).anyMatch(e -> e.contains("缺少 basis"));
        assertThat(Checker.check(more("員工得請心理健康假"), GENDER)).anyMatch(e -> e.contains("basis 必須逐字摘自新條文") && e.contains("產假十日"));
        assertThat(Checker.check(more("妊娠三個月以上流產者，應使其停止工作，給予產假四星期"), GENDER)).anyMatch(e -> e.contains("修正前的條文就有"));
    }

    /** 程式先挑出真正新增的句子，模型就不必自己逐字比對。 */
    @Test void newContentIgnoresRewordingButKeepsNewDuties() {
        var maternity = Diff.newContent(c15().oldText(), c15().newText());
        assertThat(maternity).anyMatch(s -> s.contains("應予同意")).anyMatch(s -> s.contains("產假二星期")).noneMatch(s -> s.contains("產假四星期"));
        assertThat(Diff.newContent("勞工對於安全衛生教育及訓練，有接受之義務。", "勞工對於安全衛生教育訓練，有接受之義務。")).isEmpty();
        assertThat(Diff.newContent("員工得於產假期間提前復工。", "員工不得於產假期間提前復工。")).as("一字之差但意思相反").hasSize(1);
    }

    @Test void copyingTheStatuteIsNotADraft() {
        var c = c15();
        var d = new Draft(null, List.of(c.no()), Issue.MISSING, null, c.newText().substring(0, 200), null, "給予產假十四星期");
        assertThat(Checker.check(d, GENDER)).anyMatch(e -> e.contains("照抄法條"));
    }

    @Test void shapeRules() {
        assertThat(Checker.check(new Draft(null, List.of("C1"), Issue.BELOW_STANDARD, "x", "y", null), LEAVE)).isNotEmpty();
        assertThat(Checker.check(new Draft("7", List.of("C9"), Issue.NO_IMPACT, null, null, null), LEAVE)).isNotEmpty();
        assertThat(Checker.check(new Draft("7", List.of("C1"), Issue.INCOMPLETE, null, "第七條 " + GOOD, null, "婚假十四日，工資照給"), LEAVE)).anyMatch(e -> e.contains("不要包含條號"));
        assertThat(Checker.check(new Draft("7", List.of("C1"), Issue.MISSING, null, GOOD, null), LEAVE)).singleElement().asString().contains("已經存在");
        assertThat(Checker.check(new Draft(null, List.of("C1"), Issue.NO_IMPACT, null, null, "已有條文處理"), LEAVE)).isEmpty();
        assertThat(Checker.check(new Draft(null, List.of("C1"), Issue.OUT_OF_SCOPE, null, null, "x"), LEAVE)).isNotEmpty();
        assertThat(Checker.check(new Draft("8", List.of("C1"), Issue.NO_IMPACT, null, null, "喪假不受影響"), LEAVE)).isEmpty();
    }

    static Draft on(String ruleNo, Issue issue, String text, String basis) { return new Draft(ruleNo, List.of(c15().no()), issue, null, text, null, basis); }

    /** 真實模型會相信「優於法令規定」這句話；天數由程式比。 */
    @Test void claimedToExceedTheLawIsStillCompared() {
        assertThat(Checker.check(on("12", Issue.NO_IMPACT, null, null), GENDER)).singleElement().asString().contains("陪產假 日：規則寫 10，新標準是 [14]");
        assertThat(Checker.check(on("9", Issue.NO_IMPACT, null, null), GENDER)).as("事假十四日和這次修正無關").isEmpty();
        String before = c15().oldText(), after = c15().newText();
        assertThat(Substance.shortfalls("給予產假十六星期；妊娠三個月以上流產者，給予產假六星期。陪產檢及陪產假共二十日。", before, after)).as("優於法令").isEmpty();
        assertThat(Substance.shortfalls("產假應於七日前提出申請。", before, after)).as("申請期限不是給假天數").isEmpty();
        assertThat(Substance.shortfalls("分娩給予產假十四週；陪產檢及陪產假：七日。", before, after)).singleElement().asString().contains("陪產假");
    }

    @Test void fixingOneLeaveButForgettingAnotherIsRejected() {
        var d = new Draft("11", List.of(c15().no()), Issue.BELOW_STANDARD, "給予產假8週", "一、分娩：給予產假十四星期。二、陪產檢及陪產假：七日。", null);
        assertThat(Checker.check(d, GENDER)).anyMatch(e -> e.contains("修改後仍低於新標準，陪產假 日"));
    }

    /** 補助、條次引用、「雇主應」都不影響員工權利；「應予同意」會。 */
    @Test void additionsThatChangeNothingAreNotSuggestions() {
        String rule = "妊娠期間給予產檢假七日；未請畢之日數，合併產假給予。願意提早復工者得申請。";
        assertThat(Substance.additions(rule, rule.replace("合併產假給予", "雇主應合併產假給予，並得依相關法令規定申請補助"))).isEmpty();
        assertThat(Substance.additions(rule, rule + "勞動基準法第五十條第一項關於產假之事項，適用本項規定。")).isEmpty();
        assertThat(Substance.additions(rule, rule.replace("得申請。", "得申請，公司應予同意。"))).isNotEmpty();
        assertThat(Substance.additions(rule, rule.replace("七日", "十日"))).isNotEmpty();
        assertThat(Substance.of(c15().oldText(), c15().newText())).noneMatch(s -> s.contains("補助") || s.contains("適用本項")).anyMatch(s -> s.contains("應予同意")).anyMatch(s -> s.contains("合併第一項產假給予"));
    }

    @Test void detailsMayBeLeftToTheLawButTheRightItselfMayNot() {
        var changes = Fixtures.changes("gender");
        var added = changes.stream().filter(c -> c.articleNo().equals("16-1")).map(Diff.Change::newText).toList();
        var old = changes.stream().map(c -> Objects.requireNonNullElse(c.oldText(), "")).toList();
        String full = "得申請育兒留職停薪；也可以請育兒假，每名子女最多六十日。", law = "其餘依性別平等工作法辦理。";
        assertThat(Substance.delegated(full + law, false, added, old)).isTrue();
        assertThat(Substance.delegated(full, true, added, old)).as("附則有概括條款").isTrue();
        assertThat(Substance.delegated(full, false, added, old)).as("沒有任何概括條款").isFalse();
        assertThat(Substance.delegated("得申請育兒留職停薪。" + law, true, added, old)).as("整個新假別沒寫").isFalse();
        assertThat(Substance.delegated(full.replace("最多六十日", "日數依規定") + law, true, added, old)).as("沒寫天數").isFalse();
        assertThat(Substance.generalClause("本規則未規定事項，依勞動基準法、性別平等工作法及其他相關法令辦理。")).isTrue();
        assertThat(Substance.generalClause("本規則經主管機關核備後公告施行，修正時亦同。")).isFalse();
    }

    /** 真實模型只看第 11 條時，會把第 13 條已經寫好的產檢假權利再補一次。 */
    @Test void rightsAlreadyInAnotherRuleAreNotRepeated() {
        String prenatal = "員工妊娠期間，給予產檢假七日，工資照給；未請畢之日數，合併產假給予。";
        assertThat(Substance.covered(List.of("受僱者未請畢之產檢假日數", "公司應合併產假給予"), prenatal)).isTrue();
        assertThat(Substance.covered(List.of("未請畢之日數", "不得合併產假給予"), prenatal)).as("意思相反").isFalse();
        assertThat(Substance.covered(List.of("公司應予同意"), "加班經主管申請者，公司應予同意。")).as("太短，可能是別件事").isFalse();
        assertThat(Substance.covered(List.of("陪產檢及陪產假十四日", "工資照給"), "陪產檢及陪產假十日，工資照給。")).as("天數不同").isFalse();
    }

    @Test void daysWrittenBeforeTheLeaveNameAreCompared() {
        String rule = "懷孕同仁有七日產檢假。配偶產檢或生產時，同仁有七日陪產檢及陪產假。";
        assertThat(Substance.shortfalls(rule, c15().oldText(), c15().newText())).singleElement().asString().contains("陪產假 日：規則寫 7");
        assertThat(Substance.shortfalls(rule.replace("有七日陪產", "有十四日陪產"), c15().oldText(), c15().newText())).isEmpty();
    }

    /** 看得到其他條文之後，模型會把別條的修改寫進眼前這一條。 */
    @Test void editingTheWrongRuleIsRejected() {
        assertThat(Checker.check(new Draft("8", List.of("C1"), Issue.INCOMPLETE, null, GOOD, null, "給予婚假十四日，工資照給"), LEAVE)).anyMatch(e -> e.contains("改的是第 7 條的內容"));
        assertThat(Checker.check(marriage("給予婚假八日", GOOD, null), LEAVE)).isEmpty();
    }

    static final String BIRTH = "女性同工生產可休產假16週；懷孕3個月以上流產可休產假4週。";

    @Test void everyTierInTheLawIsChecked() {
        String b = c15().oldText(), a = c15().newText();
        assertThat(Substance.missingTiers(BIRTH, b, a)).hasSize(2);
        String half = BIRTH.replace("4週。", "4週，懷孕2個月以上未滿3個月流產可休產假2週。");
        assertThat(Substance.missingTiers(half, b, a)).singleElement().asString().contains("未滿二個月流產者");
        assertThat(Substance.missingTiers(half + "懷孕未滿2個月流產可休產假10天。", b, a)).isEmpty();
        assertThat(Substance.missingTiers("懷孕二個月至未滿三個月流產者二星期，不滿二個月流產者十日。", b, a)).isEmpty();
        assertThat(Substance.missingTiers("生產給產假十六週；流產者一律給產假四週。", b, a)).as("一體適用且較優").isEmpty();
        assertThat(Substance.missingTiers("同仁生產得休養十四週。", b, a)).as("這條沒有談流產").isEmpty();
        String full = Substance.withTiers(BIRTH, Substance.missingTiers(BIRTH, b, a));
        assertThat(full).startsWith("女性同工生產可休產假16週").contains("給予產假二星期", "給予產假十日");
        assertThat(Substance.missingTiers(full, b, a)).isEmpty();
    }

    @Test void sameRightInOtherWordsIsNotAGap() {
        String nine = "懷孕同工有7天產檢假，沒休完的天數併入產假；另一半產檢或生產前後，同工有10天陪產檢及陪產假。", eight = "女性同工生產可休產假14週。產假第9週到第14週想提早回來上班的同工可以申請。";
        for (String more : List.of("受僱者未請畢之產檢假日數，應合併產假給予。", "產檢假未請畢的日數，應合併產假給予。", "未請畢的產檢假日數併入產假。"))
            assertThat(Substance.restated(eight, eight + more, List.of(eight, nine))).as(more).isTrue();
        assertThat(Substance.restated(eight, eight + "未請畢之產檢假日數，不得併入產假。", List.of(eight, nine))).isFalse();
        assertThat(Substance.restated(eight, eight + "未請畢之產檢假日數，應合併產假給予。", List.of(eight))).as("沒有任何一條寫過").isFalse();
        assertThat(Substance.restated(eight, eight.replace("可以申請。", "可以申請，本中心應予同意。"), List.of(eight, nine))).as("應予同意是新的保障").isFalse();
        assertThat(Substance.restated(nine, nine.replace("10天", "14天"), List.of(eight, nine))).isFalse();
    }

    @Test void newLeaveDoesNotBelongInAnUnrelatedRule() {
        var changes = Fixtures.changes("gender");
        var added = changes.stream().filter(c -> c.articleNo().equals("16-1")).map(Diff.Change::newText).toList();
        var old = changes.stream().map(c -> Objects.requireNonNullElse(c.oldText(), "")).toList();
        assertThat(Substance.misplaced("員工因事得請事假。", "員工因事得請事假。有八歲以下子女者得請育兒假。", added, old)).contains("育兒假");
        assertThat(Substance.misplaced("員工得申請育嬰留職停薪。", "員工得申請育兒留職停薪及育兒假。", added, old)).isEmpty();
    }

    @Test void basisMaySkipWordsButNotInventThem() {
        assertThat(Checker.check(more("妊娠二個月以上未滿三個月流產者，給予產假二星期；妊娠未滿二個月流產者，給予產假十日"), GENDER)).noneMatch(e -> e.contains("basis"));
        assertThat(Checker.check(more("妊娠未滿二個月流產者，給予產假三十日"), GENDER)).anyMatch(e -> e.contains("basis"));
    }

    /** 模型怎麼都改不對時的最後一道：只動數字，其餘一字不改；優於法令與對不上的都不碰。 */
    @Test void outdatedDaysCanBeRaisedByTheProgram() {
        String b = c15().oldText(), a = c15().newText();
        assertThat(Substance.withStandards("（三）產假：分娩前後八星期；流產者四星期。\n（五）陪產檢及陪產假：七日。", b, a)).isEqualTo("（三）產假：分娩前後十四星期；流產者四星期。\n（五）陪產檢及陪產假：十四日。");
        assertThat(Substance.withStandards("給予產假八週；二至三個月給予產假一週；未滿二個月給予產假五日。", b, a)).isEqualTo("給予產假十四週；二至三個月給予產假二週；未滿二個月給予產假十日。");
        assertThat(Substance.withStandards("同工有7天陪產檢及陪產假，事假一年14天。", b, a)).isEqualTo("同工有14天陪產檢及陪產假，事假一年14天。");
        for (String fine : List.of("產假十六週，陪產檢及陪產假二十日。", "產假應於七日前提出。", "喪假八日，婚假八日。")) assertThat(Substance.withStandards(fine, b, a)).isEqualTo(fine);
    }

    @Test void brandNewLeaveIsNeverLost() {
        var changes = Fixtures.changes("gender");
        var added = changes.stream().filter(c -> c.articleNo().equals("16-1")).map(Diff.Change::newText).toList();
        var old = changes.stream().map(c -> Objects.requireNonNullElse(c.oldText(), "")).toList();
        assertThat(Substance.newLeave(added, old, List.of("員工得申請育嬰留職停薪。")).orElseThrow()).contains("得請育兒假", "不得超過六十日").doesNotContain("前項", "津貼");
        assertThat(Substance.newLeave(added, old, List.of("也可以請育兒假。"))).isEmpty();
    }

    @Test void requirementsOlderThanTheAmendmentAreNotGaps() {
        var c16 = Fixtures.changes("gender").stream().filter(c -> c.articleNo().equals("16")).findFirst().orElseThrow();
        String rule = "為撫育八歲以下子女，得申請育兒留職停薪，至該子女滿九歲止，以二年為限。";
        assertThat(Substance.alreadyInOldLaw(rule, rule + "同時撫育子女二人以上者，其育兒留職停薪期間應合併計算，最長以最幼子女受撫育二年為限。", c16.oldText(), c16.newText())).isTrue();
        assertThat(Substance.alreadyInOldLaw("滿三歲前得申請育嬰留職停薪。", rule, c16.oldText(), c16.newText())).as("八歲、九歲是這次新增的").isFalse();
        for (String s : List.of("妊娠二個月以上未滿三個月流產者，給予產假二星期。", "妊娠未滿二個月流產者，給予產假十日。", "陪產檢及陪產假十四日。", "未請畢之產檢假日數，應合併產假給予。", "提前銷假除有正當事由外，雇主應予同意。"))
            assertThat(Substance.alreadyInOldLaw("產假十四星期。", "產假十四星期。" + s, c15().oldText(), c15().newText())).as(s).isFalse();
    }

    @Test void rewritingACompliantSentenceIsNotAChange() {
        String six = "女性同仁生產，停止工作十六星期，第九星期到第十四星期願意提早回來上班者可以提出申請，除有正當事由而無法安排復工外，公司應予同意；懷孕三個月以上流產者，停止工作四星期。";
        String now = "女性同仁生產，停止工作十六星期；第九星期至第十四星期有工作意願者，得申請提前銷假，除有正當事由而無法安排復工外，公司應予同意；懷孕三個月以上流產者，停止工作四星期。";
        assertThat(Substance.restated(six, now, List.of(six))).isTrue();
        assertThat(Substance.restated(six.replace("，除有正當事由而無法安排復工外，公司應予同意", ""), now, List.of(six.replace("，除有正當事由而無法安排復工外，公司應予同意", "")))).isFalse();
    }

    @Test void newLeaveMustStateItsLimit() {
        var changes = Fixtures.changes("gender");
        String added = changes.stream().filter(c -> c.articleNo().equals("16-1")).findFirst().orElseThrow().newText();
        var old = changes.stream().map(c -> Objects.requireNonNullElse(c.oldText(), "")).toList();
        assertThat(Substance.missingLimit("任職滿六個月，有八歲以下子女須親自照顧者，得申請育兒假。", added, old).orElseThrow()).contains("六十日");
        assertThat(Substance.missingLimit("得申請育兒假，每名子女最多60天。", added, old)).isEmpty();
    }

    @Test void rewordingWithTheSameNumbersIsNotAGap() {
        String nine = "任職滿六個月者，為撫育八歲以下子女，得申請育兒留職停薪，至該子女滿九歲止，以二年為限。";
        String now = "任職滿六個月者，為撫育八歲以下子女，得申請育兒留職停薪，期間至該子女滿九歲止，但不得逾二年。";
        assertThat(Substance.restated(nine, now, List.of(nine))).isTrue();
        assertThat(Substance.restated(nine.replace("九歲", "三歲"), now, List.of(nine.replace("九歲", "三歲")))).isFalse();
    }
}
