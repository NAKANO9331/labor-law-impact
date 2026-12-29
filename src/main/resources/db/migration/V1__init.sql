create table law_version (
  id bigint generated always as identity primary key,
  pcode char(8) not null, name text not null, modified_on date not null,
  content jsonb not null, content_hash char(64) not null, imported_by text not null, imported_at timestamptz not null default now(),
  unique (pcode, content_hash));
create table amendment (
  id uuid primary key, pcode char(8) not null, law_name text not null, modified_on date not null,
  before_version bigint not null references law_version, after_version bigint not null references law_version,
  unique (pcode, modified_on));
create table law_change (
  id bigint generated always as identity primary key,
  amendment_id uuid not null references amendment, seq int not null, article_no text not null,
  kind text not null check (kind in ('ADDED','DELETED','MODIFIED')), old_text text not null, new_text text not null,
  effective_status text not null check (effective_status in ('DATED','PENDING','UNKNOWN')), effective_on date, basis text not null,
  confirmed_by text,                     -- 施行日由人確認時記錄
  unique (amendment_id, article_no), check ((effective_status = 'DATED') = (effective_on is not null)));

create table rulebook (id uuid primary key, name text not null unique);
create table rulebook_version (
  id bigint generated always as identity primary key,
  rulebook_id uuid not null references rulebook, version_no int not null, effective_on date not null,
  source text not null, created_by text not null, created_at timestamptz not null default now(), unique (rulebook_id, version_no));
create table rule_article (
  version_id bigint not null references rulebook_version, ord int not null, no text not null, chapter text, title text, text text not null,
  primary key (version_id, no), unique (version_id, ord));

create table assessment (
  id uuid primary key, amendment_id uuid not null references amendment, rulebook_version_id bigint not null references rulebook_version,
  status text not null default 'RUNNING' check (status in ('RUNNING','REVIEW','PUBLISHED','CANCELLED')),
  engine text, notice text, model text, prompt_version text, llm_calls int, input_tokens int, output_tokens int, duration_ms bigint,
  created_by text not null, created_at timestamptz not null default now(), published_by text, published_version bigint references rulebook_version);
create unique index uq_assessment_active on assessment (amendment_id, rulebook_version_id) where status in ('RUNNING','REVIEW');

create table impact_item (
  id bigint generated always as identity primary key,
  assessment_id uuid not null references assessment, rule_no text,       -- null 代表工作規則缺少對應條文
  change_nos text[] not null, source text not null check (source in ('AGENT','RULE','BOTH')),
  issue text not null, quote text, proposed_text text, note text,
  status text not null default 'OPEN' check (status in ('OPEN','ACCEPTED','DISMISSED')),
  final_no text, final_text text, reason text, decided_by text, decided_at timestamptz);
create unique index uq_item_rule on impact_item (assessment_id, rule_no) where rule_no is not null;

create table job (
  id bigint generated always as identity primary key, assessment_id uuid not null references assessment,
  status text not null default 'QUEUED' check (status in ('QUEUED','RUNNING','SUCCEEDED','FAILED')),
  attempts int not null default 0, available_at timestamptz not null default now(), lease_until timestamptz, lease_token uuid,
  error text, created_by text not null, created_at timestamptz not null default now());
create table run (
  id uuid primary key, job_id bigint not null unique references job, case_file jsonb not null,
  token_hash char(64) unique, token_expires_at timestamptz);
create table agent_tool_call (
  id bigint generated always as identity primary key, run_id uuid not null references run, tool text not null, argument text, at timestamptz not null default now());

create table audit_log (
  id bigint generated always as identity primary key, at timestamptz not null default now(),
  actor text not null, action text not null, subject text not null, detail jsonb not null);
create function audit_is_append_only() returns trigger language plpgsql as
$$ begin raise exception 'audit_log is append-only'; end $$;
create trigger audit_no_change before update or delete on audit_log for each row execute function audit_is_append_only();
create trigger audit_no_truncate before truncate on audit_log for each statement execute function audit_is_append_only();
