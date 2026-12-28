-- The administrator audit listings order every page by (created_at desc, id desc).
-- Only the institution-filtered form had an index in that order
-- (audit_logs_target_org_created_idx); an unfiltered system-tier read sorted the
-- whole table for each page, and the keyset listing resumes from a
-- (created_at, id) tuple that only an index in this order can seek to.
create index audit_logs_created_id_idx on audit_logs (created_at desc, id desc);

comment on index audit_logs_created_id_idx is '관리자 감사 로그 목록의 기록 시각과 행 순서 정렬, 커서 조회용';
