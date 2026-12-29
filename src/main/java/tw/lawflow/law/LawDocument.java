package tw.lawflow.law;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** 一部法規在某次更新時的完整內容，欄位沿用全國法規資料庫。 */
public record LawDocument(String pcode, String name, LocalDate modifiedOn, String effectiveDate, String effectiveNote, String latestHistory,
                          LinkedHashMap<String, String> articles) {

    /** 讀取 mojLawSplitJSON 格式；官方 API 的英文欄位由 tools/import_laws.py 先轉換。 */
    public static LawDocument from(JsonNode n) {
        String url = required(n, "法規網址");
        var code = Pattern.compile("pcode=([A-Z][0-9]{7})", Pattern.CASE_INSENSITIVE).matcher(url);
        if (!code.find()) throw new IllegalArgumentException("法規網址沒有 pcode");
        var articles = new LinkedHashMap<String, String>();
        for (var a : n.path("法規內容"))
            if (a.has("條號") && articles.put(Numerals.articleNo(a.get("條號").asString()), a.path("條文內容").asString("").replace("\r\n", "\n").strip()) != null)
                throw new IllegalArgumentException("條號重複：" + a.get("條號").asString());
        if (articles.isEmpty()) throw new IllegalArgumentException("沒有條文");
        String history = n.path("沿革內容").asString("");
        var entries = history.split("\\r?\\n(?=\\d+\\.)");
        return new LawDocument(code.group(1).toUpperCase(), required(n, "法規名稱"), date(required(n, "最新異動日期")),
                n.path("生效日期").asString(""), compact(n.path("生效內容").asString("")), compact(entries[entries.length - 1]), articles);
    }

    private static String required(JsonNode n, String key) {
        String v = n.path(key).asString("");
        if (v.isBlank()) throw new IllegalArgumentException("缺少欄位：" + key);
        return v;
    }

    private static LocalDate date(String s) {
        try {
            return LocalDate.parse(s, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (java.time.DateTimeException e) { // 少數早期法規的月日為 0
            throw new IllegalArgumentException("最新異動日期無效：" + s);
        }
    }

    static String compact(String s) { return s.replaceAll("\\s+", ""); }
}
