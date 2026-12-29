-- 壓測後的正確性檢查：快但算錯沒有意義。每一列的 violations 都必須是 0。
select '任務完成但評估沒有結果' as "check", count(*) violations from job j join assessment a on a.id = j.assessment_id where j.status = 'SUCCEEDED' and a.status = 'RUNNING'
union all select '卡住的任務', count(*) from job where status not in ('SUCCEEDED', 'FAILED')
union all select '同一條規則重複列出', count(*) from (select 1 from impact_item where rule_no is not null group by assessment_id, rule_no having count(*) > 1) x
union all select '同樣的輸入得到不同結果', count(*) from (select 1 from (select a.id, a.amendment_id, coalesce(string_agg(i.rule_no, ',' order by i.rule_no), '') got from assessment a left join impact_item i on i.assessment_id = a.id where a.engine = 'AGENT' group by a.id) t group by amendment_id having count(distinct got) > 1) x
union all select '評估沒有稽核紀錄', count(*) from assessment a where not exists (select 1 from audit_log l where l.subject = a.id::text);
