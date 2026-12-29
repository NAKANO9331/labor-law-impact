-- 壓測發現這些查詢會掃描整張表，資料越多越慢
create index ix_assessment_recent on assessment (created_at desc);
create index ix_item_assessment on impact_item (assessment_id);
create index ix_job_assessment on job (assessment_id);
create index ix_job_queued on job (id) where status in ('QUEUED', 'RUNNING');    -- 每 0.5 秒輪詢一次
create index ix_tool_call_run on agent_tool_call (run_id);
create index ix_audit_subject on audit_log (subject, id);
