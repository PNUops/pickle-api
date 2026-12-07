-- Usage history of running VMs. The live view reads the hypervisor and keeps
-- nothing; these tables keep what reports need afterwards.

create table vm_usage_samples (
    vm_id bigint not null references vms(id),
    sampled_at timestamptz not null,
    cpu_percent real not null check (cpu_percent >= 0 and cpu_percent <= 100),
    memory_percent real check (memory_percent >= 0 and memory_percent <= 100),
    netin_total bigint check (netin_total >= 0),
    netout_total bigint check (netout_total >= 0),
    primary key (vm_id, sampled_at)
);

create index vm_usage_samples_time_idx on vm_usage_samples(sampled_at);

comment on table vm_usage_samples is '켜진 VM의 5분 간격 사용량 표본. 하이퍼바이저의 현재 값을 읽어 저장하고 30일 뒤 지웁니다.';
comment on column vm_usage_samples.cpu_percent is '할당한 vCPU 대비 CPU 사용률(%)이에요.';
comment on column vm_usage_samples.memory_percent is '하이퍼바이저가 보고한 메모리 사용률(%)이에요. 게스트의 파일 캐시가 포함될 수 있어요.';
comment on column vm_usage_samples.netin_total is '게스트가 켜진 뒤 받은 누적 바이트예요. 재시작하면 0부터 다시 셉니다.';
comment on column vm_usage_samples.netout_total is '게스트가 켜진 뒤 보낸 누적 바이트예요. 재시작하면 0부터 다시 셉니다.';

create table vm_usage_daily (
    vm_id bigint not null references vms(id),
    day date not null,
    samples integer not null check (samples > 0),
    cpu_avg real not null,
    cpu_p95 real not null,
    cpu_max real not null,
    memory_avg real,
    memory_max real,
    netin_bytes bigint not null default 0 check (netin_bytes >= 0),
    netout_bytes bigint not null default 0 check (netout_bytes >= 0),
    updated_at timestamptz not null default now(),
    primary key (vm_id, day)
);

create index vm_usage_daily_day_idx on vm_usage_daily(day);

comment on table vm_usage_daily is 'VM별 하루(한국 시간) 사용량 합계. 표본에서 매시간 다시 계산하고 지우지 않습니다.';
comment on column vm_usage_daily.samples is '그날 저장한 5분 표본 수예요. 켜져 있던 시간은 대략 표본 수 곱하기 5분이에요.';
comment on column vm_usage_daily.cpu_p95 is '그날 CPU 표본의 95번째 백분위수예요.';
