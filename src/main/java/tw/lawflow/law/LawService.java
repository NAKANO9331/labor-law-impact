package tw.lawflow.law;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Date;
import java.time.LocalDate;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import tw.lawflow.config.*;

@Service
public class LawService {
    public enum Outcome { BASELINE, UNCHANGED, AMENDED, UPDATED }
    public record Imported(Outcome outcome, String pcode, String name, UUID amendmentId) {}
    public record ChangeView(String seq, String articleNo, Diff.Kind kind, String oldText, String newText, List<Diff.Segment> diff, Effective effective) {}
    private record Version(long id, LocalDate modifiedOn, String hash, String content) {}

    private final JdbcClient db;
    private final JsonMapper json;
    private final Audit audit;

    public LawService(JdbcClient db, JsonMapper json, Audit audit) {
        this.db = db;
        this.json = json;
        this.audit = audit;
    }

    /** 必須依時間先後匯入。第一次匯入只建立基準，之後每次異動日期前進就產生一筆修正。 */
    @Transactional
    public Imported importLaw(byte[] raw, String actor) {
        String content = new String(raw, StandardCharsets.UTF_8);
        var doc = parse(content);
        String hash = sha256(content);
        db.sql("select pg_advisory_xact_lock(hashtext(?))").param(doc.pcode()).query((rs, n) -> 0).list();
        var latest = db.sql("select id, modified_on, content_hash, content::text from law_version where pcode = ? order by modified_on desc, id desc limit 1").param(doc.pcode())
                .query((rs, n) -> new Version(rs.getLong(1), rs.getObject(2, LocalDate.class), rs.getString(3), rs.getString(4))).optional().orElse(null);
        if (latest != null && latest.hash().equals(hash)) return new Imported(Outcome.UNCHANGED, doc.pcode(), doc.name(), null);
        if (latest != null && doc.modifiedOn().isBefore(latest.modifiedOn())) throw ApiException.conflict("匯入的版本比現有版本舊");
        long id = db.sql("insert into law_version (pcode, name, modified_on, content, content_hash, imported_by) values (?,?,?,?::jsonb,?,?) returning id")
                .params(doc.pcode(), doc.name(), Date.valueOf(doc.modifiedOn()), content, hash, actor).query(Long.class).single();
        if (latest == null) return new Imported(Outcome.BASELINE, doc.pcode(), doc.name(), null);
        if (doc.modifiedOn().equals(latest.modifiedOn())) return refresh(doc, id, actor);

        var changes = Diff.articles(parse(latest.content()).articles(), doc.articles());
        if (changes.isEmpty()) return new Imported(Outcome.UPDATED, doc.pcode(), doc.name(), null);
        UUID amendment = UUID.randomUUID();
        db.sql("insert into amendment (id, pcode, law_name, modified_on, before_version, after_version) values (?,?,?,?,?,?)")
                .params(amendment, doc.pcode(), doc.name(), Date.valueOf(doc.modifiedOn()), latest.id(), id).update();
        var effective = Effective.resolve(doc, changes.stream().map(Diff.Change::articleNo).toList());
        int seq = 0;
        for (var c : changes) {
            var e = effective.get(c.articleNo());
            db.sql("insert into law_change (amendment_id, seq, article_no, kind, old_text, new_text, effective_status, effective_on, basis) values (?,?,?,?,?,?,?,?,?)")
                    .params(Arrays.asList(amendment, ++seq, c.articleNo(), c.kind().name(), c.oldText(), c.newText(), e.status().name(), e.on() == null ? null : Date.valueOf(e.on()), e.basis())).update();
        }
        audit.log(actor, "LAW_AMENDED", amendment, Map.of("law", doc.name(), "modifiedOn", doc.modifiedOn().toString(), "changes", changes.size()));
        return new Imported(Outcome.AMENDED, doc.pcode(), doc.name(), amendment);
    }

    /** 同一次修正之後才公告施行日，是常見情形：條文沒變，只更新施行資訊。人工確認過的不覆蓋。 */
    private Imported refresh(LawDocument doc, long version, String actor) {
        var amendment = db.sql("select id from amendment where pcode = ? and modified_on = ?").params(doc.pcode(), Date.valueOf(doc.modifiedOn())).query(UUID.class).optional();
        if (amendment.isEmpty()) return new Imported(Outcome.UPDATED, doc.pcode(), doc.name(), null);
        var articles = db.sql("select article_no from law_change where amendment_id = ?").param(amendment.get()).query(String.class).list();
        int updated = 0;
        for (var e : Effective.resolve(doc, articles).entrySet()) {
            var v = e.getValue();
            Date on = v.on() == null ? null : Date.valueOf(v.on());
            updated += db.sql("""
                    update law_change set effective_status = ?, effective_on = ?, basis = ? where amendment_id = ? and article_no = ? and confirmed_by is null
                      and (effective_status, effective_on) is distinct from (?::text, ?::date)""")
                    .params(Arrays.asList(v.status().name(), on, v.basis(), amendment.get(), e.getKey(), v.status().name(), on)).update();
        }
        db.sql("update amendment set after_version = ? where id = ?").params(version, amendment.get()).update();
        if (updated > 0) audit.log(actor, "EFFECTIVE_DATE_UPDATED", amendment.get(), Map.of("articles", updated));
        return new Imported(Outcome.UPDATED, doc.pcode(), doc.name(), amendment.get());
    }

    /** 只有系統判斷不出來的，才開放人工填寫。 */
    @Transactional
    public void confirmEffective(UUID amendment, String articleNo, LocalDate on, String basis, String actor) {
        int n = db.sql("""
                update law_change set effective_status = 'DATED', effective_on = ?, basis = ?, confirmed_by = ?
                where amendment_id = ? and article_no = ? and (effective_status = 'UNKNOWN' or confirmed_by is not null)""")
                .params(Date.valueOf(on), "人工確認：" + basis, actor, amendment, articleNo).update();
        if (n == 0) throw new ApiException(HttpStatus.CONFLICT, "這一條不需要或不能人工確認", Map.of());
        audit.log(actor, "EFFECTIVE_DATE_CONFIRMED", amendment, Map.of("article", articleNo, "on", on.toString(), "basis", basis));
    }

    public List<Map<String, Object>> amendments() {
        return db.sql("""
                select a.id, a.pcode, a.law_name "lawName", a.modified_on::text "modifiedOn", count(*) changes, max(c.effective_on)::text "effectiveOn",
                  bool_or(c.effective_status = 'PENDING') pending, bool_or(c.effective_status = 'UNKNOWN') unknown
                from amendment a join law_change c on c.amendment_id = a.id group by a.id order by a.modified_on desc, a.law_name""").query().listOfRows();
    }

    public List<ChangeView> changes(UUID amendment) {
        var out = db.sql("select * from law_change where amendment_id = ? order by seq").param(amendment).query((rs, n) -> new ChangeView("C" + rs.getInt("seq"), rs.getString("article_no"),
                Diff.Kind.valueOf(rs.getString("kind")), rs.getString("old_text"), rs.getString("new_text"), Diff.characters(rs.getString("old_text"), rs.getString("new_text")),
                new Effective(Effective.Status.valueOf(rs.getString("effective_status")), rs.getObject("effective_on", LocalDate.class), rs.getString("basis")))).list();
        if (out.isEmpty()) throw ApiException.notFound();
        return out;
    }

    private LawDocument parse(String s) {
        try {
            return LawDocument.from(json.readTree(s));
        } catch (tools.jackson.core.JacksonException e) { throw new IllegalArgumentException("不是有效的 JSON"); }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
