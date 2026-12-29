package tw.lawflow;

import java.nio.file.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import tw.lawflow.law.*;
import tw.lawflow.rule.*;

/** 真實法規：mojLawSplitJSON 於各次更新前後的內容（原始來源為全國法規資料庫）。 */
final class Fixtures {
    static final JsonMapper JSON = JsonMapper.builder().build();

    static byte[] bytes(String name) {
        try { return Files.readAllBytes(Path.of("src/test/resources/laws", name + ".json")); } catch (Exception e) { throw new IllegalStateException(e); }
    }
    static LawDocument law(String name) { return LawDocument.from(JSON.readTree(bytes(name))); }
    static List<Diff.Change> changes(String law) { return Diff.articles(law(law + "-before").articles(), law(law + (law.equals("osh") ? "-pending" : "-after")).articles()); }
    static List<RuleArticle> rules() {
        try { return RuleParser.parse(Files.readAllBytes(Path.of("samples/work-rules-sample.txt"))); } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
