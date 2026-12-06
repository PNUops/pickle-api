create table vm_node_handoffs (
    id uuid primary key,
    vm_id bigint not null references vms(id),
    vmid integer not null check (vmid >= 100),
    source_node_id bigint not null references nodes(id),
    target_node_id bigint not null references nodes(id),
    phase text not null check (phase in ('PREPARED', 'DISPATCHING', 'MIGRATING',
        'ROLLBACK_DISPATCHING', 'ROLLING_BACK', 'COMPLETED', 'CANCELED', 'ROLLED_BACK')),
    identity_sha256 text not null check (identity_sha256 ~ '^[0-9a-f]{64}$'),
    migration_upid text,
    rollback_upid text,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    closed_at timestamptz,
    check (source_node_id <> target_node_id),
    check ((closed_at is not null) = (phase in ('COMPLETED', 'CANCELED', 'ROLLED_BACK'))),
    check (phase not in ('MIGRATING', 'COMPLETED', 'ROLLBACK_DISPATCHING', 'ROLLING_BACK', 'ROLLED_BACK')
           or migration_upid is not null),
    check ((rollback_upid is not null) = (phase in ('ROLLING_BACK', 'ROLLED_BACK')))
);

create unique index vm_node_handoffs_active_vmid_idx on vm_node_handoffs(vmid) where closed_at is null;
create index vm_node_handoffs_vm_id_idx on vm_node_handoffs(vm_id);

-- A handoff can outlive its command process. Protect its ownership and identity
-- even if an older writer cannot recognize the marker.
create function preserve_vm_node_handoff_claim() returns trigger language plpgsql as $$
begin
    if old.pending_power_action = 'NODE_HANDOFF'
            and (new.pending_power_action is distinct from old.pending_power_action
                 or new.power_operation_id is distinct from old.power_operation_id
                 or new.status is distinct from old.status
                 or new.delete_kind is distinct from old.delete_kind
                 or new.delete_scheduled_for is distinct from old.delete_scheduled_for
                 or new.deleted_at is distinct from old.deleted_at
                 or new.node_id is distinct from old.node_id
                 or new.proxmox_vmid is distinct from old.proxmox_vmid
                 or new.ip_allocation_id is distinct from old.ip_allocation_id
                 or new.hostname is distinct from old.hostname
                 or new.ssh_host_key is distinct from old.ssh_host_key)
            and exists (select 1 from vm_node_handoffs h
                         where h.id = old.power_operation_id and h.vm_id = old.id and h.closed_at is null) then
        raise exception 'An active VM node handoff owns this claim' using errcode = '55000';
    end if;
    return new;
end;
$$;

create trigger preserve_vm_node_handoff_claim
    before update of pending_power_action, power_operation_id, status, delete_kind,
        delete_scheduled_for, deleted_at, node_id, proxmox_vmid, ip_allocation_id, hostname, ssh_host_key on vms
    for each row execute function preserve_vm_node_handoff_claim();
