package tw.lawflow;

import static org.assertj.core.api.Assertions.*;
import static tw.lawflow.Fixtures.*;

import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tw.lawflow.law.*;
import tw.lawflow.law.Effective.Status;

class LawTest {
    static LawDocument doc(String history, String effectiveDate, String note) {
        return new LawDocument("N0000001", "測試法", LocalDate.of(2026, 9, 30), effectiveDate, note, history, new LinkedHashMap<>(Map.of("1", "x")));
    }
    static Effective one(String history) { return Effective.resolve(doc(history, "", ""), List.of("2")).get("2"); }

    @Test void marriageLeaveDateHiddenInAnotherArticleIsFound() {
        var c = changes("leave");
        assertThat(c).extracting(Diff.Change::articleNo).containsExactly("2", "12");
        assertThat(c.getFirst().removedQuantities()).containsExactly("8日");
        assertThat(c.getFirst().addedQuantities()).containsExactly("14日");
        assertThat(Effective.resolve(law("leave-after"), List.of("2")).get("2")).extracting(Effective::status, Effective::on).containsExactly(Status.DATED, LocalDate.of(2026, 10, 1));
    }

    @Test void maternityLeaveInTheStatuteBookIsNotYetInForce() {
        var c = changes("gender");
        assertThat(c).extracting(Diff.Change::articleNo).containsExactly("2", "3", "15", "16", "16-1", "17", "21", "23-1", "40");
        assertThat(law("gender-after").articles().get("15")).contains("產假十四星期"); // 條文已改
        assertThat(Effective.resolve(law("gender-after"), List.of("15")).get("15").status()).isEqualTo(Status.PENDING); // 但還沒施行
    }

    @Test void sameAmendmentLaterReceivesItsDate() {
        assertThat(Effective.resolve(law("osh-pending"), List.of("6")).get("6").status()).isEqualTo(Status.PENDING);
        assertThat(Effective.resolve(law("osh-dated"), List.of("6")).get("6").on()).isEqualTo(LocalDate.of(2026, 7, 1));
    }

    @Test void onlyTheNamedArticleStartsLater() {
        var e = Effective.resolve(doc("令修正發布第2、29、46條條文；依第46條規定：除第2條自一百十六年一月一日施行外，自發布日施行", "", ""), List.of("2", "29", "46"));
        assertThat(e.get("2").on()).isEqualTo(LocalDate.of(2027, 1, 1));
        assertThat(e.get("29").on()).isEqualTo(LocalDate.of(2026, 10, 2));
    }

    @ParameterizedTest
    @CsvSource({
            "令修正發布第2條條文, DATED, 2026-10-02",
            "令修正發布；並自一百十五年十月二十日生效, DATED, 2026-10-20",
            "令修正發布第2條條文；刪除第3條條文；並自發布日施行, DATED, 2026-10-02",
            "令修正公布第2條條文；自公布後六個月施行, DATED, 2027-03-30",
            "令修正公布第2條條文；施行日期，由行政院定之, PENDING,",
            "令修正發布第2條條文，除第2條第3款第4目自一百十六年七月一日施行外，自發布日施行, UNKNOWN,",
            "令修正發布第2條條文；並自發布日後三個月施行。但第5條之施行日期由主管機關定之, UNKNOWN,",
            "令修正發布第2條條文；自某條例施行之日施行, UNKNOWN,"})
    void wording(String history, Status status, LocalDate on) { assertThat(one(history)).extracting(Effective::status, Effective::on).containsExactly(status, on); }

    @Test void conflictWithOfficialFieldGoesToHuman() {
        var e = Effective.resolve(doc("令修正發布第2條條文；並自一百十五年十月三十一日施行", "20261030", "一百十五年九月三十日修正之條文"), List.of("2")).get("2");
        assertThat(e.status()).isEqualTo(Status.UNKNOWN);
        var older = Effective.resolve(doc("令修正發布第2條條文", "20270101", "一百十三年六月二十四日修正之第9條條文"), List.of("2")).get("2");
        assertThat(older.status()).isEqualTo(Status.DATED); // 欄位說的是更早一次修正，不受影響
    }

    @Test void numerals() {
        assertThat(Numerals.parse("一百十五")).isEqualTo(115);
        assertThat(Numerals.parse("二十")).isEqualTo(20);
        assertThat(Numerals.quantities("給予產假８週，一年內不得超過三十天；一律適用")).containsExactly("8星期", "1年", "30日");
        assertThat(List.of("第 9-1 條", "第九條之一", "第9條之1").stream().map(Numerals::articleNo)).containsOnly("9-1");
    }
}
