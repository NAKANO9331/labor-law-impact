package tw.lawflow.impact;

import java.io.*;
import java.math.BigInteger;
import java.util.*;
import org.apache.poi.xwpf.usermodel.*;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.*;

/** 匯出「修正條文對照表」，格式為修正條文、現行條文、說明三欄。 */
final class ComparisonExport {
    private ComparisonExport() {}

    static byte[] docx(AssessmentService.View v) throws IOException {
        try (var doc = new XWPFDocument(); var out = new ByteArrayOutputStream()) {
            var page = doc.getDocument().getBody().addNewSectPr().addNewPgSz();
            page.setOrient(STPageOrientation.LANDSCAPE);
            page.setW(BigInteger.valueOf(16838));
            page.setH(BigInteger.valueOf(11906));
            var title = doc.createParagraph();
            title.setAlignment(ParagraphAlignment.CENTER);
            run(title, v.rulebook() + "修正條文對照表", true, 16);
            if (!v.status().equals("PUBLISHED")) run(doc.createParagraph(), "草案，尚未核准發布。", true, 12);
            var table = doc.createTable(1, 3);
            table.setWidth("100%");
            var head = List.of("修正條文", "現行條文", "說明");
            for (int i = 0; i < 3; i++) cell(table.getRow(0).getCell(i), head.get(i), true);
            table.getRow(0).setRepeatHeader(true);
            var changes = new HashMap<String, tw.lawflow.law.LawService.ChangeView>();
            v.changes().forEach(c -> changes.put(c.seq(), c));
            for (var i : v.items()) {
                if (!i.status().equals("ACCEPTED")) continue;
                var row = table.createRow();
                var old = v.rules().stream().filter(r -> r.no().equals(i.ruleNo())).findFirst().orElse(null);
                cell(row.getCell(0), "第 " + (old == null ? i.finalNo() : i.ruleNo()) + " 條\n" + i.finalText(), false);
                cell(row.getCell(1), old == null ? "（新增）" : "第 " + old.no() + " 條\n" + old.text(), false);
                var why = new StringBuilder("配合" + v.lawName() + "修正：");
                for (String no : i.changeNos()) {
                    var c = changes.get(no);
                    why.append("\n第 ").append(c.articleNo()).append(" 條，").append(switch (c.effective().status()) {
                        case DATED -> "自 " + c.effective().on() + " 施行";
                        case PENDING -> "施行日尚未確定";
                        case UNKNOWN -> "施行日待確認"; });
                }
                cell(row.getCell(2), why + (i.reason() == null || i.reason().isBlank() ? "" : "\n" + i.reason()), false);
            }
            doc.write(out);
            return out.toByteArray();
        }
    }

    private static void cell(XWPFTableCell cell, String text, boolean bold) {
        var p = cell.getParagraphs().getFirst();
        var lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) run(i == 0 ? p : cell.addParagraph(), lines[i], bold, 11);
    }

    private static void run(XWPFParagraph p, String text, boolean bold, int size) {
        var r = p.createRun();
        r.setText(text);
        r.setBold(bold);
        r.setFontSize(size);
        r.setFontFamily("Microsoft JhengHei", XWPFRun.FontCharRange.eastAsia);
    }
}
