package tw.lawflow.rule;

import java.io.IOException;
import java.sql.Date;
import java.time.LocalDate;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tw.lawflow.config.*;

@Service
public class RulebookService {
    public record Version(long id, UUID rulebookId, String name, int no) {}

    private final JdbcClient db;
    private final Audit audit;

    public RulebookService(JdbcClient db, Audit audit) {
        this.db = db;
        this.audit = audit;
    }

    @Transactional
    public Version create(String name, byte[] file, LocalDate effectiveOn, String actor) throws IOException {
        var articles = RuleParser.parse(file);
        UUID id = UUID.randomUUID();
        db.sql("insert into rulebook (id, name) values (?,?)").params(id, name).update();
        var v = addVersion(id, articles, effectiveOn, "匯入", actor);
        audit.log(actor, "RULEBOOK_IMPORTED", id, Map.of("name", name, "articles", articles.size()));
        return v;
    }

    /** 呼叫端須在交易內；rulebook 列鎖確保版本號連續。 */
    public Version addVersion(UUID rulebook, List<RuleArticle> articles, LocalDate effectiveOn, String source, String actor) {
        String name = db.sql("select name from rulebook where id = ? for update").param(rulebook).query(String.class).optional().orElseThrow(ApiException::notFound);
        int no = db.sql("select coalesce(max(version_no), 0) + 1 from rulebook_version where rulebook_id = ?").param(rulebook).query(Integer.class).single();
        long id = db.sql("insert into rulebook_version (rulebook_id, version_no, effective_on, source, created_by) values (?,?,?,?,?) returning id")
                .params(rulebook, no, Date.valueOf(effectiveOn), source, actor).query(Long.class).single();
        int ord = 0;
        for (var a : articles)
            db.sql("insert into rule_article (version_id, ord, no, chapter, title, text) values (?,?,?,?,?,?)").params(Arrays.asList(id, ++ord, a.no(), a.chapter(), a.title(), a.text())).update();
        return new Version(id, rulebook, name, no);
    }

    public Version latest(UUID rulebook) {
        return db.sql("select v.id, r.name, v.version_no from rulebook r join rulebook_version v on v.rulebook_id = r.id where r.id = ? order by v.version_no desc limit 1").param(rulebook)
                .query((rs, n) -> new Version(rs.getLong(1), rulebook, rs.getString(2), rs.getInt(3))).optional().orElseThrow(ApiException::notFound);
    }

    public List<RuleArticle> articles(long version) {
        return db.sql("select no, chapter, title, text from rule_article where version_id = ? order by ord").param(version)
                .query((rs, n) -> new RuleArticle(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4))).list();
    }

    public List<Map<String, Object>> list() {
        return db.sql("""
                select distinct on (r.id) r.id, r.name, v.id "versionId", v.version_no "versionNo", v.effective_on::text "effectiveOn", (select count(*) from rule_article a where a.version_id = v.id) articles
                from rulebook r join rulebook_version v on v.rulebook_id = r.id order by r.id, v.version_no desc""").query().listOfRows();
    }
}
