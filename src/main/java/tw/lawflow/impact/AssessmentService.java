package tw.lawflow.impact;

import java.sql.Date;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import org.slf4j.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tw.lawflow.config.*;
import tw.lawflow.law.*;
import tw.lawflow.rule.*;

@Service
public class AssessmentService {
    public record ItemView(long id, String ruleNo, List<String> changeNos, String source, String issue, String quote, String proposedText, String note, String status,
                           String finalNo, String finalText, String reason, String decidedBy, Timing timing) {}
    /** 何時該改，由施行日推算，不採用模型說法。 */
    public record Timing(String code, String on) {}
    public record View(UUID id, String status, String lawName, String modifiedOn, String rulebook, int rulebookVersion, String engine, List<String> notices, String model, Integer llmCalls,
                       Integer tokens, Integer inputTokens, Integer outputTokens, Integer peakInputTokens, Long durationMs, List<LawService.ChangeView> changes, List<RuleArticle> rules, List<ItemView> items, String jobError) {}
    private record Head(UUID id, UUID amendment, long version, String status, String lawName, String modifiedOn) {}

    private static final Logger log = LoggerFactory.getLogger(AssessmentService.class);
    private static final ZoneId TAIPEI = ZoneId.of("Asia/Taipei");
    private final JdbcClient db;
    private final LawService laws;
    private final RulebookService rulebooks;
    private final RunRepository runs;
    private final AgentClient agent;
    private final LawflowProperties props;
    private final Audit audit;

    AssessmentService(JdbcClient db, LawService laws, RulebookService rulebooks, RunRepository runs, AgentClient agent, LawflowProperties props, Audit audit) {
        this.db = db;
        this.laws = laws;
        this.rulebooks = rulebooks;
        this.runs = runs;
        this.agent = agent;
        this.props = props;
        this.audit = audit;
    }

    @Transactional
    public UUID start(UUID amendment, UUID rulebook, String actor) {
        laws.changes(amendment);
        var version = rulebooks.latest(rulebook);
        UUID id = UUID.randomUUID();
        try {
            db.sql("insert into assessment (id, amendment_id, rulebook_version_id, created_by) values (?,?,?,?)").params(id, amendment, version.id(), actor).update();
        } catch (DuplicateKeyException e) { throw ApiException.conflict("這次修正與工作規則已有進行中的評估"); }
        db.sql("insert into job (assessment_id, created_by) values (?,?)").params(id, actor).update();
        audit.log(actor, "ASSESSMENT_STARTED", id, Map.of("amendment", amendment.toString(), "rulebookVersion", version.no()));
        return id;
    }

    /** 任務建立後的一小段時間內，連不上 Agent 就等它回來；等太久才只用程式掃描。 */
    private boolean waiting(long jobId) {
        return db.sql("select created_at > now() - ? * interval '1 millisecond' from job where id = ?").params(props.job().outageWait().toMillis(), jobId).query(Boolean.class).single();
    }

    /** 慢的部分在交易外執行，回傳寫入動作。 */
    Runnable assess(long jobId, UUID id, boolean lastAttempt) {
        long start = System.nanoTime();
        var head = head(id, false);
        var run = runs.open(jobId, () -> CaseFile.build(head.lawName(), head.modifiedOn(), laws.changes(head.amendment()), rulebooks.articles(head.version()), props.fullScanChars()));
        var c = run.caseFile();
        AgentClient.Reply reply = null;
        var notices = new ArrayList<String>();
        if (!agent.enabled()) notices.add("未啟用 Agent，只有程式掃描結果，可能遺漏換句話說的條文");
        else {
            String token = runs.issueToken(run.id(), props.agent().timeout().plusSeconds(30));
            try {
                reply = agent.assess(run.id(), token);
            } catch (RuntimeException e) {
                if (e instanceof AgentUnavailableException ? waiting(jobId) : !lastAttempt) throw e;
                log.warn("Agent 呼叫失敗，改用程式掃描：{}", id, e);
                notices.add("Agent 呼叫失敗，只有程式掃描結果，可能遺漏換句話說的條文");
            } finally {
                runs.revoke(token);
            }
        }
        var result = Merger.merge(c, reply == null || reply.triage() == null ? Map.of() : reply.triage(),
                reply == null || reply.missing() == null ? List.of() : reply.missing(), reply == null || reply.drafts() == null ? List.of() : reply.drafts());
        notices.addAll(result.notices());
        var u = reply == null || reply.usage() == null ? new AgentClient.Usage(null, null, null, null, null, null) : reply.usage();
        String engine = reply == null ? "RULES" : "AGENT";
        long millis = (System.nanoTime() - start) / 1_000_000;
        return () -> {
            int n = db.sql("update assessment set status = 'REVIEW', engine = ?, notice = ?, model = ?, prompt_version = ?, llm_calls = ?, input_tokens = ?, output_tokens = ?, peak_input_tokens = ?, duration_ms = ? where id = ? and status = 'RUNNING'")
                    .params(Arrays.asList(engine, String.join("\n", notices), u.model(), u.promptVersion(), u.llmCalls(), u.inputTokens(), u.outputTokens(), u.peakInputTokens(), millis, id)).update();
            if (n == 0) return; // 已被取消
            for (var i : result.items())
                db.sql("insert into impact_item (assessment_id, rule_no, change_nos, source, issue, quote, proposed_text, note) values (?,?,?,?,?,?,?,?)")
                        .params(Arrays.asList(id, i.ruleNo(), i.changeNos().toArray(String[]::new), i.source(), i.issue(), i.quote(), i.proposedText(), i.note())).update();
        };
    }

    public View view(UUID id) {
        var h = head(id, false);
        var changes = laws.changes(h.amendment());
        return db.sql("""
                select s.*, r.name, v.version_no, (select j.error from job j where j.assessment_id = s.id and j.status = 'FAILED' limit 1) job_error
                from assessment s join rulebook_version v on v.id = s.rulebook_version_id join rulebook r on r.id = v.rulebook_id where s.id = ?""").param(id).query((rs, n) -> new View(id, h.status(),
                h.lawName(), h.modifiedOn(), rs.getString("name"), rs.getInt("version_no"), rs.getString("engine"), Objects.toString(rs.getString("notice"), "").lines().filter(x -> !x.isBlank()).toList(),
                rs.getString("model"), rs.getObject("llm_calls", Integer.class), rs.getObject("input_tokens", Integer.class) == null ? null : rs.getInt("input_tokens") + rs.getInt("output_tokens"),
                rs.getObject("input_tokens", Integer.class), rs.getObject("output_tokens", Integer.class), rs.getObject("peak_input_tokens", Integer.class),
                rs.getObject("duration_ms", Long.class), changes, rulebooks.articles(h.version()), items(id, changes), rs.getString("job_error"))).single();
    }

    public List<Map<String, Object>> list() {
        return db.sql("""
                select s.id, a.law_name "lawName", a.modified_on::text "modifiedOn", r.name rulebook, v.version_no "versionNo", s.status, count(i.id) filter (where i.status = 'OPEN') open, count(i.id) items
                from assessment s join amendment a on a.id = s.amendment_id join rulebook_version v on v.id = s.rulebook_version_id join rulebook r on r.id = v.rulebook_id
                left join impact_item i on i.assessment_id = s.id group by s.id, a.id, r.id, v.id order by s.created_at desc limit 100""").query().listOfRows();
    }

    @Transactional
    public View decide(UUID id, long itemId, boolean accept, String text, String articleNo, String reason, String actor) {
        var h = review(id);
        var changes = laws.changes(h.amendment());
        var item = items(id, changes).stream().filter(i -> i.id() == itemId).findFirst().orElseThrow(ApiException::notFound);
        String no = null;
        if (accept) {
            if (text == null || text.isBlank()) throw bad("採用時必須填寫修正後條文");
            var rules = rulebooks.articles(h.version());
            if (item.ruleNo() == null) {
                if (articleNo == null || !articleNo.matches("[0-9]{1,3}(-[0-9]{1,2})?")) throw bad("新增條文必須指定條號，例如 11-1");
                no = articleNo;
                String wanted = no;
                if (rules.stream().anyMatch(r -> r.no().equals(wanted)) || items(id, changes).stream().anyMatch(i -> i.id() != itemId && wanted.equals(i.finalNo()))) throw bad("條號已存在：" + no);
            } else if (rules.stream().anyMatch(r -> r.no().equals(item.ruleNo()) && r.text().equals(text.strip()))) throw bad("內容與現行條文相同；若不需修改，請選擇不修改");
        } else if (reason == null || reason.isBlank()) throw bad("不修改時必須填寫理由");
        db.sql("update impact_item set status = ?, final_no = ?, final_text = ?, reason = ?, decided_by = ?, decided_at = now() where id = ?")
                .params(Arrays.asList(accept ? "ACCEPTED" : "DISMISSED", no, accept ? text.strip() : null, reason, actor, itemId)).update();
        audit.log(actor, accept ? "ITEM_ACCEPTED" : "ITEM_DISMISSED", id, Map.of("item", itemId, "rule", Objects.toString(item.ruleNo(), "新增 " + no), "source", item.source(),
                "draftUsed", accept && item.proposedText() != null && item.proposedText().strip().equals(text.strip()), "reason", Objects.toString(reason, "")));
        return view(id);
    }

    @Transactional
    public View publish(UUID id, String actor) {
        var h = review(id);
        var changes = laws.changes(h.amendment()).stream().collect(Collectors.toMap(LawService.ChangeView::seq, c -> c));
        var items = items(id, List.copyOf(changes.values()));
        if (items.stream().anyMatch(i -> i.status().equals("OPEN"))) throw ApiException.conflict("還有未決定的項目");
        var accepted = items.stream().filter(i -> i.status().equals("ACCEPTED")).toList();
        if (accepted.isEmpty()) throw ApiException.conflict("沒有採用任何修改，不需要發布");
        if (db.sql("select count(*) from impact_item where assessment_id = ? and decided_by = ?").params(id, actor).query(Long.class).single() > 0)
            throw new ApiException(HttpStatus.FORBIDDEN, "審閱人不能核准自己的修改", Map.of());
        var today = LocalDate.now(TAIPEI);
        var dates = new TreeSet<LocalDate>();
        for (var i : accepted) for (String n : i.changeNos()) {
            var e = changes.get(n).effective();
            if (e.status() == Effective.Status.PENDING) throw ApiException.conflict(h.lawName() + "第 " + changes.get(n).articleNo() + " 條的施行日尚未確定，修改已保存，確定後才能發布");
            if (e.status() == Effective.Status.UNKNOWN) throw ApiException.conflict("第 " + changes.get(n).articleNo() + " 條的施行日需要先人工確認");
            dates.add(e.on().isBefore(today) ? today : e.on());
        }
        if (dates.size() > 1) throw ApiException.conflict("採用的修改有不同施行日（" + dates + "），請分次處理");

        var base = db.sql("select v.rulebook_id from rulebook_version v where v.id = ?").param(h.version()).query(UUID.class).single();
        db.sql("select id from rulebook where id = ? for update").param(base).query(UUID.class).single();
        if (rulebooks.latest(base).id() != h.version()) throw ApiException.conflict("工作規則已有新版本，請重新評估");
        var next = new ArrayList<RuleArticle>();
        var edits = accepted.stream().filter(i -> i.ruleNo() != null).collect(Collectors.toMap(ItemView::ruleNo, ItemView::finalText));
        for (var r : rulebooks.articles(h.version())) next.add(new RuleArticle(r.no(), r.chapter(), r.title(), edits.getOrDefault(r.no(), r.text())));
        accepted.stream().filter(i -> i.ruleNo() == null).sorted(Comparator.comparing(i -> order(i.finalNo()))).forEach(i -> {
            int at = 0;
            while (at < next.size() && order(next.get(at).no()) < order(i.finalNo())) at++;
            next.add(at, new RuleArticle(i.finalNo(), at == 0 ? null : next.get(at - 1).chapter(), null, i.finalText()));
        });
        var v = rulebooks.addVersion(base, next, dates.first(), h.lawName() + " " + h.modifiedOn() + " 修正", actor);
        db.sql("update assessment set status = 'PUBLISHED', published_by = ?, published_version = ? where id = ?").params(actor, v.id(), id).update();
        audit.log(actor, "PUBLISHED", id, Map.of("version", v.no(), "effectiveOn", dates.first().toString()));
        return view(id);
    }

    @Transactional
    public void cancel(UUID id, String actor) {
        if (db.sql("update assessment set status = 'CANCELLED' where id = ? and status in ('RUNNING','REVIEW')").param(id).update() == 0) throw ApiException.conflict("這份評估不能取消");
        audit.log(actor, "CANCELLED", id, Map.of());
    }

    private Head review(UUID id) {
        var h = head(id, true);
        if (!h.status().equals("REVIEW")) throw ApiException.conflict("評估狀態為 " + h.status() + "，不能變更");
        return h;
    }

    private Head head(UUID id, boolean lock) {
        return db.sql("select s.*, a.law_name, a.modified_on::text m from assessment s join amendment a on a.id = s.amendment_id where s.id = ?" + (lock ? " for update of s" : "")).param(id)
                .query((rs, n) -> new Head(id, rs.getObject("amendment_id", UUID.class), rs.getLong("rulebook_version_id"), rs.getString("status"), rs.getString("law_name"), rs.getString("m")))
                .optional().orElseThrow(ApiException::notFound);
    }

    private List<ItemView> items(UUID id, List<LawService.ChangeView> changes) {
        var effective = changes.stream().collect(Collectors.toMap(LawService.ChangeView::seq, LawService.ChangeView::effective));
        return db.sql("select * from impact_item where assessment_id = ? order by id").param(id).query((rs, n) -> {
            var nos = List.of((String[]) rs.getArray("change_nos").getArray());
            return new ItemView(rs.getLong("id"), rs.getString("rule_no"), nos, rs.getString("source"), rs.getString("issue"), rs.getString("quote"), rs.getString("proposed_text"), rs.getString("note"),
                    rs.getString("status"), rs.getString("final_no"), rs.getString("final_text"), rs.getString("reason"), rs.getString("decided_by"), timing(nos.stream().map(effective::get).toList()));
        }).list();
    }

    static Timing timing(List<Effective> es) {
        if (es.stream().anyMatch(e -> e.status() == Effective.Status.UNKNOWN)) return new Timing("CONFIRM_DATE", null);
        var on = es.stream().filter(e -> e.on() != null).map(Effective::on).min(Comparator.naturalOrder()).orElse(null);
        if (on == null) return new Timing("PREPARE", null);
        return new Timing(on.isAfter(LocalDate.now(TAIPEI)) ? "BEFORE" : "NOW", on.toString());
    }

    private static int order(String no) {
        var p = no.split("-");
        return Integer.parseInt(p[0]) * 100 + (p.length > 1 ? Integer.parseInt(p[1]) : 0);
    }

    private static ApiException bad(String m) { return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, m, Map.of()); }
}
