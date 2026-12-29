package tw.lawflow.impact;

import io.micrometer.observation.*;
import java.util.*;
import java.util.concurrent.*;
import jakarta.annotation.PreDestroy;
import org.slf4j.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tw.lawflow.config.*;

/** 以 PostgreSQL 當任務佇列。評估一天沒有幾次，不需要另外維運訊息佇列；租約與憑證的做法和發票專案相同。 */
@Component
class JobRunner {
    record Claim(long id, UUID assessment, int attempt, UUID token) {}

    private static final Logger log = LoggerFactory.getLogger(JobRunner.class);
    private final ExecutorService pool;
    private final Semaphore idle;
    private final JdbcClient db;
    private final AssessmentService service;
    private final LawflowProperties.Job cfg;
    private final TransactionTemplate tx;
    private final ObservationRegistry observations;

    JobRunner(JdbcClient db, AssessmentService service, LawflowProperties props, TransactionTemplate tx, ObservationRegistry observations) {
        this.db = db;
        this.service = service;
        this.cfg = props.job();
        this.tx = tx;
        this.observations = observations;
        this.pool = Executors.newFixedThreadPool(cfg.workers());
        this.idle = new Semaphore(cfg.workers());
    }

    @Scheduled(fixedDelayString = "${lawflow.job.poll-interval}")
    void poll() {
        db.sql("update job set status = case when attempts >= ? then 'FAILED' else 'QUEUED' end, error = '執行逾時或中斷', lease_token = null where status = 'RUNNING' and lease_until < now()").param(cfg.maxAttempts()).update();
        while (idle.tryAcquire()) { // 有空閒 worker 才領取，避免租約在排隊時就過期
            var claim = claim();
            if (claim.isEmpty()) {
                idle.release();
                return;
            }
            pool.submit(() -> {
                try { observed(claim.get()); } finally { idle.release(); }
            });
        }
    }

    Optional<Claim> claim() {
        UUID token = UUID.randomUUID();
        return db.sql("""
                update job set status = 'RUNNING', attempts = attempts + 1, lease_token = ?, lease_until = now() + ? * interval '1 millisecond'
                where id = (select id from job where status = 'QUEUED' and available_at <= now() order by id limit 1 for update skip locked) returning id, assessment_id, attempts""")
                .params(token, cfg.lease().toMillis()).query((rs, n) -> new Claim(rs.getLong(1), rs.getObject(2, UUID.class), rs.getInt(3), token)).optional();
    }

    private void observed(Claim c) {
        Observation.createNotStarted("job", observations).contextualName("job ASSESS").highCardinalityKeyValue("job.id", c.assessment().toString()).highCardinalityKeyValue("job.attempt", "" + c.attempt()).observe(() -> run(c));
    }

    void run(Claim c) {
        boolean last = c.attempt() >= cfg.maxAttempts();
        try {
            var save = service.assess(c.id(), c.assessment(), last);
            tx.executeWithoutResult(s -> {
                if (db.sql("update job set status = 'SUCCEEDED', error = null where id = ? and lease_token = ? and status = 'RUNNING'").params(c.id(), c.token()).update() == 1) save.run();
                else log.warn("任務 {} 的執行權已失效，捨棄結果", c.id());
            });
        } catch (AgentUnavailableException e) {
            log.info("任務 {} 等待 Agent 恢復", c.id()); // 請求沒有送達，退回這次的次數；等太久時 AssessmentService 會改用程式掃描
            db.sql("update job set status = 'QUEUED', attempts = attempts - 1, error = ?, available_at = now() + ? * interval '1 millisecond', lease_token = null where id = ? and lease_token = ? and status = 'RUNNING'")
                    .params(e.getMessage(), cfg.retryDelay().toMillis(), c.id(), c.token()).update();
        } catch (RuntimeException e) {
            log.warn("任務 {} 第 {} 次執行失敗", c.id(), c.attempt(), e);
            db.sql("update job set status = ?, error = ?, available_at = now() + ? * interval '1 millisecond', lease_token = null where id = ? and lease_token = ? and status = 'RUNNING'")
                    .params(last ? "FAILED" : "QUEUED", e.getClass().getSimpleName(), cfg.retryDelay().toMillis() * (long) Math.pow(3, c.attempt() - 1), c.id(), c.token()).update();
        }
    }

    @PreDestroy void stop() { pool.shutdownNow(); }
}
