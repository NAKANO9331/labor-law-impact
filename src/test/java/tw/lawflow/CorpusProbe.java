package tw.lawflow;

import java.nio.file.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import tw.lawflow.law.*;

/** 用整個法規庫檢查施行日解析，參數為 mojLawSplitJSON 的 FalVMingLing 目錄。DIFF 要逐一人工判讀，官方欄位可能指向較早的修正。 */
public class CorpusProbe {
    public static void main(String[] args) throws Exception {
        var json = JsonMapper.builder().build();
        var count = new TreeMap<String, Integer>();
        int same = 0, different = 0;
        try (var files = Files.list(Path.of(args[0]))) {
            for (var f : (Iterable<Path>) files.sorted()::iterator) {
                LawDocument d;
                try {
                    d = LawDocument.from(json.readTree(Files.readAllBytes(f)));
                } catch (IllegalArgumentException e) {
                    count.merge("REJECTED", 1, Integer::sum);
                    System.out.println("REJECTED " + f.getFileName() + " " + e.getMessage());
                    continue;
                }
                var all = Effective.resolve(d, d.articles().keySet()).values();
                var first = all.iterator().next();
                count.merge(first.status().toString(), 1, Integer::sum);
                String official = d.effectiveDate();
                if (official.isEmpty() || official.compareTo(d.modifiedOn().format(DateTimeFormatter.BASIC_ISO_DATE)) < 0) continue;
                boolean dated = first.status() == Effective.Status.DATED;
                boolean match = official.equals("99991231") ? !dated
                        : dated && all.stream().anyMatch(x -> x.on() != null && x.on().format(DateTimeFormatter.BASIC_ISO_DATE).equals(official));
                if (match) same++; else different++;
                if (!match && dated) System.out.println("DIFF " + d.pcode() + " 官方 " + official + " 解析 " + first.on() + " " + d.effectiveNote());
            }
        }
        System.out.println(count + "\n與官方生效日期欄位：一致 " + same + "，不同 " + different);
    }
}
