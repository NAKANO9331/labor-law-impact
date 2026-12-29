package tw.lawflow.rule;

import java.io.*;
import java.nio.charset.*;
import java.util.*;
import java.util.regex.Pattern;
import org.apache.poi.xwpf.usermodel.*;
import tw.lawflow.law.Numerals;

/** 把 .txt / .docx 工作規則切成條文。切不準就拒收，不默默產生錯誤的條文。 */
public final class RuleParser {
    private static final Pattern ARTICLE = Pattern.compile("^第\\s*([〇零一二三四五六七八九十百]+|[0-9]+(?:-[0-9]+)?)\\s*條(?:\\s*之\\s*([〇零一二三四五六七八九十]+|[0-9]+))?(?![第之的、及至規])\\s*(?:[（(【]([^）)】]{1,30})[）)】])?[\\s：:]*(.*)$");
    private static final Pattern CHAPTER = Pattern.compile("^第\\s*[〇零一二三四五六七八九十百0-9]+\\s*章\\s*(.*)$");

    private RuleParser() {}

    public static List<RuleArticle> parse(byte[] file) throws IOException { return parse(isZip(file) ? docx(file) : text(file)); }

    static List<RuleArticle> parse(List<String> lines) {
        var out = new ArrayList<RuleArticle>();
        var seen = new HashSet<String>();
        String chapter = null, no = null, title = null;
        var body = new StringBuilder();
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty()) continue;
            var c = CHAPTER.matcher(line);
            var a = ARTICLE.matcher(line);
            if (c.matches() || a.matches()) {
                if (no != null) add(out, no, chapter, title, body);
                no = null;
                if (c.matches()) { chapter = c.group(1).strip(); continue; }
                no = Numerals.articleNo("第" + a.group(1) + "條" + (a.group(2) == null ? "" : "之" + a.group(2)));
                if (!seen.add(no)) throw new IllegalArgumentException("條號重複：第 " + no + " 條，請確認檔案只含工作規則本文");
                title = a.group(3);
                body.setLength(0);
                body.append(a.group(4));
            } else if (no != null) body.append(body.isEmpty() ? "" : "\n").append(line);
        }
        if (no != null) add(out, no, chapter, title, body);
        if (out.isEmpty()) throw new IllegalArgumentException("找不到「第 N 條」格式的條文");
        return out;
    }

    private static void add(List<RuleArticle> out, String no, String chapter, String title, StringBuilder body) {
        if (body.toString().isBlank()) throw new IllegalArgumentException("第 " + no + " 條沒有內容");
        out.add(new RuleArticle(no, chapter, title, body.toString().strip()));
    }

    private static boolean isZip(byte[] b) { return b.length > 3 && b[0] == 'P' && b[1] == 'K'; }

    private static List<String> text(byte[] file) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(file)).toString().replace("\uFEFF", "").lines().toList();
        } catch (CharacterCodingException e) { throw new IllegalArgumentException("只支援 UTF-8 文字檔或 .docx"); }
    }

    private static List<String> docx(byte[] file) throws IOException {
        try (var doc = new XWPFDocument(new ByteArrayInputStream(file))) {
            if (!doc.getTables().isEmpty()) throw new IllegalArgumentException("檔案含有表格，無法確定是否為條文，請先移除或改成文字");
            return doc.getParagraphs().stream().map(XWPFParagraph::getText).flatMap(String::lines).toList();
        } catch (org.apache.poi.ooxml.POIXMLException | org.apache.poi.openxml4j.exceptions.NotOfficeXmlFileException e) { throw new IllegalArgumentException("無法讀取 .docx"); }
    }
}
