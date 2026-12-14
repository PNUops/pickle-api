-- Delivery schema only. No environment binding, activation or credential data.
create table discord_request_alert_destinations (
    alias varchar(64) constraint pk_discord_request_alert_destinations primary key,
    revision bigint not null constraint chk_discord_request_alert_destination_revision check (revision > 0),
    enabled boolean not null,
    paused_until timestamptz,
    claim_owner uuid,
    claimed_at timestamptz,
    constraint chk_discord_request_alert_destination_claim check ((claim_owner is null) = (claimed_at is null))
);

create table discord_request_alert_outbox (
    id uuid constraint pk_discord_request_alert_outbox primary key,
    source_event_id uuid not null,
    destination_alias varchar(64) not null constraint fk_discord_request_alert_destination references discord_request_alert_destinations(alias),
    binding_revision bigint not null constraint chk_discord_request_alert_binding_revision check (binding_revision > 0),
    state varchar(16) not null default 'PENDING'
        constraint chk_discord_request_alert_state check (state in ('PENDING', 'CLAIMED', 'SENT', 'FAILED', 'HELD', 'UNCERTAIN')),
    attempts integer not null default 0 constraint chk_discord_request_alert_attempts check (attempts >= 0),
    rate_limit_count integer not null default 0 constraint chk_discord_request_alert_rate_count check (rate_limit_count >= 0),
    claim_owner uuid,
    claimed_at timestamptz,
    next_attempt_at timestamptz not null,
    outcome_code varchar(32),
    message_id varchar(22),
    created_at timestamptz not null,
    completed_at timestamptz,
    constraint uq_discord_request_alert_event_destination unique (source_event_id, destination_alias),
    constraint chk_discord_request_alert_claim check ((claim_owner is null) = (claimed_at is null)),
    constraint chk_discord_request_alert_claim_state check ((state = 'CLAIMED') = (claim_owner is not null)),
    constraint chk_discord_request_alert_completion check ((state in ('PENDING', 'CLAIMED')) = (completed_at is null))
);

create index discord_request_alert_due_idx
    on discord_request_alert_outbox(destination_alias, next_attempt_at, created_at) where state = 'PENDING';

comment on table discord_request_alert_destinations is '신청 접수 알림의 논리 목적지와 revision. 자격증명과 실제 채널 ID는 저장하지 않음';
comment on table discord_request_alert_outbox is '신청 접수 사건의 전달 상태. 원문과 개인정보는 저장하지 않음';
comment on column discord_request_alert_outbox.source_event_id is '신청 접수 중복 방지용 내부 식별자. 메시지에는 출력하지 않음';
