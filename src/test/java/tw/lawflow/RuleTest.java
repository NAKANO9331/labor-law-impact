package tw.lawflow;

import static org.assertj.core.api.Assertions.*;
import static tw.lawflow.Fixtures.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import tw.lawflow.rule.*;

class RuleTest {
    static List<String> hits(String lawName, String law) { return RuleScanner.scan(lawName, changes(law), rules()).stream().map(RuleScanner.Hit::ruleNo).toList(); }

    @Test void marriageLeaveIsFoundButBereavementLeaveWithTheSameNumberIsNot() {
        assertThat(hits("勞工請假規則", "leave")).contains("7").doesNotContain("8");
    }

    @Test void differentNotationStillMatches() { assertThat(hits("性別平等工作法", "gender")).contains("11", "14"); } // 「8週」對「八星期」、育嬰

    @Test void parsesTextAndDocx() throws IOException {
        assertThat(rules()).hasSize(19);
        assertThat(rules().get(6)).extracting(RuleArticle::no, RuleArticle::chapter, RuleArticle::title).containsExactly("7", "請假", "婚假");
        var out = new ByteArrayOutputStream();
        try (var d = new XWPFDocument()) {
            for (String s : List.of("第一章 總則", "第一條 目的", "依第三條規定辦理。", "第1條之1 補充")) d.createParagraph().createRun().setText(s);
            d.write(out);
        }
        var parsed = RuleParser.parse(out.toByteArray());
        assertThat(parsed).extracting(RuleArticle::no).containsExactly("1", "1-1");
        assertThat(parsed.getFirst().text()).contains("依第三條規定"); // 內文提到的條號不會被切開
    }

    @Test void ambiguousFilesAreRejected() {
        assertThatThrownBy(() -> RuleParser.parse("第一條 a\n第一條 b".getBytes(StandardCharsets.UTF_8))).hasMessageContaining("條號重複");
        assertThatThrownBy(() -> RuleParser.parse("沒有條文".getBytes(StandardCharsets.UTF_8))).hasMessageContaining("找不到");
    }

    @Test void searchRanksTheRightArticleFirst() {
        assertThat(RuleScanner.search("陪產假幾天", rules(), 3).getFirst()).isEqualTo("12");
        assertThat(RuleScanner.search("結婚", rules(), 3)).contains("7");
    }
}
