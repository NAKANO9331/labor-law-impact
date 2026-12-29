package tw.lawflow.impact;

import io.micrometer.observation.*;
import java.util.*;
import tw.lawflow.law.*;
import java.util.function.Function;
import org.springframework.ai.mcp.annotation.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import tw.lawflow.rule.*;

/** MCP 工具，全部唯讀，只看得到憑證所屬的那一份快照。 */
@Component
class CaseTools {
    record RuleRef(String no, String chapter, String title) {}
    /** newContent 是程式比對出來、這次內容真的不同、而且可能需要寫進工作規則的句子；空的代表不必處理。 */
    record ChangeView(String no, String articleNo, Diff.Kind kind, String oldText, String newText, List<String> newContent) {}
    record Overview(String lawName, String modifiedOn, List<ChangeView> changes, List<RuleRef> ruleIndex, List<CaseFile.Hit> scannerHits, boolean readAllRules) {}
    record Rules(List<RuleArticle> rules) {}
    record Check(boolean accepted, List<String> errors) {}

    private final RunRepository runs;
    private final ObservationRegistry observations;

    CaseTools(RunRepository runs, ObservationRegistry observations) {
        this.runs = runs;
        this.observations = observations;
    }

    @McpTool(name = "get_overview", description = "取得法規修正的新舊條文、施行狀態、工作規則目錄與程式掃描結果。")
    Overview overview() {
        return with("get_overview", null, c -> new Overview(c.lawName(), c.modifiedOn(), c.changes().stream().map(x -> new ChangeView(x.no(), x.articleNo(), x.kind(), x.oldText(), x.newText(), Substance.of(x.oldText(), x.newText()))).toList(), c.rules().stream().map(r -> new RuleRef(r.no(), r.chapter(), r.title())).toList(), c.hits(), c.fullScan()));
    }

    @McpTool(name = "get_rules", description = "依條號取得工作規則全文；nos 為空清單時回傳全部。")
    Rules rules(@McpToolParam(description = "條號，例如 7 或 9-1", required = true) List<String> nos) {
        return with("get_rules", String.join(",", nos), c -> new Rules(c.rules().stream().filter(r -> nos.isEmpty() || nos.contains(r.no())).toList()));
    }

    @McpTool(name = "search_rules", description = "以關鍵字搜尋工作規則，回傳最相關的條文。")
    Rules search(@McpToolParam(description = "中文關鍵字或短句", required = true) String query) {
        return with("search_rules", query, c -> new Rules(RuleScanner.search(query, c.rules(), 8).stream().map(n -> c.rule(n).orElseThrow()).toList()));
    }

    @McpTool(name = "check_draft", description = "檢查一份草稿的引文、數量與條號是否有依據。")
    Check check(@McpToolParam(description = "草稿", required = true) Draft draft) {
        return with("check_draft", draft.ruleNo(), c -> {
            var errors = Checker.check(draft, c);
            return new Check(errors.isEmpty(), errors);
        });
    }

    private <T> T with(String tool, String argument, Function<CaseFile, T> body) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof UUID run)) throw new IllegalStateException("缺少評估憑證");
        if (!runs.recordCall(run, tool, argument)) throw new IllegalStateException("已達工具呼叫上限");
        return Observation.createNotStarted("mcp.tool", observations).contextualName("tool " + tool).lowCardinalityKeyValue("tool", tool).observe(() -> body.apply(runs.caseFile(run)));
    }
}
