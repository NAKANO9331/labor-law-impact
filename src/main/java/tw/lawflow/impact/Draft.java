package tw.lawflow.impact;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * 模型對一條工作規則的判斷與修改草稿。MISSING 代表工作規則缺少對應條文，此時 ruleNo 為 null。
 * OUT_OF_SCOPE 是「看到別的疑慮，但和這次修正無關」，只提醒，不列入要修改的清單。
 * basis 是新條文中這次才新增的那一句；說「需要補充」就必須指得出來。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Draft(@Nullable String ruleNo, List<String> changeNos, Issue issue, @Nullable String quote, @Nullable String proposedText, @Nullable String note, @Nullable String basis) {
    public Draft(String ruleNo, List<String> changeNos, Issue issue, String quote, String proposedText, String note) { this(ruleNo, changeNos, issue, quote, proposedText, note, null); }

    public enum Issue { BELOW_STANDARD, CONFLICT, OUTDATED_WORDING, INCOMPLETE, MISSING, NO_IMPACT, OUT_OF_SCOPE }
}
