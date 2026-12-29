package tw.lawflow.config;

import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class Audit {
    private final JdbcClient db;
    private final JsonMapper json;

    public Audit(JdbcClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    public void log(String actor, String action, Object subject, Map<String, ?> detail) {
        db.sql("insert into audit_log (actor, action, subject, detail) values (?,?,?,?::jsonb)").params(actor, action, subject.toString(), json.writeValueAsString(detail)).update();
    }

    public List<Map<String, Object>> of(Object subject) {
        return db.sql("select at, actor, action, detail::text detail from audit_log where subject = ? order by id").param(subject.toString()).query().listOfRows();
    }
}
