package kr.ac.pusan.pickle.networkpolicy;

import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import javax.sql.DataSource;
import kr.ac.pusan.pickle.proxmox.VmNodeHandoffFence;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Short transactions for the operator command. No transaction spans a native migration. */
public class VmNodeHandoffStore {

    static final String CLAIM = "NODE_HANDOFF";
    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public VmNodeHandoffStore(DataSource dataSource) {
        this.dataSource = dataSource;
        this.jdbc = new JdbcTemplate(dataSource);
        this.transactions = new TransactionTemplate(new JdbcTransactionManager(dataSource));
    }

    record Guest(long id, UUID publicId, int vmid, long nodeId, String hostname,
                 String ip, long allocationId, String hostKeys, String status,
                 String pending, UUID owner, boolean deletePending, boolean expired) { }

    record Node(long id, UUID publicId, String name, String apiHost, String bridge, String storage,
                int mtu, String status) {
        VmFirewallBarrierReconciler.Target providerTarget(int vmid) {
            return new VmFirewallBarrierReconciler.Target(apiHost, name, vmid, bridge, mtu);
        }
    }

    enum Phase { PREPARED, DISPATCHING, MIGRATING, ROLLBACK_DISPATCHING, ROLLING_BACK,
                 COMPLETED, CANCELED, ROLLED_BACK }

    record Operation(UUID id, long vmId, int vmid, long source, long target, Phase phase,
                     String identity, String migrationUpid, String rollbackUpid,
                     Instant createdAt, Instant updatedAt) { }

    Guest guest(UUID publicId) {
        return guest(publicId, false);
    }

    private Guest guest(UUID publicId, boolean lock) {
        return require(jdbc.query("""
                select v.id, v.public_id, v.proxmox_vmid, v.node_id, v.hostname, host(a.ip) ip,
                       a.id allocation_id, v.ssh_host_key, v.status::text, v.pending_power_action,
                       v.power_operation_id, (v.delete_kind is not null or v.deleted_at is not null) delete_pending,
                       coalesce(v.end_date < (now() at time zone 'Asia/Seoul')::date, false) expired
                  from vms v join ip_allocations a on a.id = v.ip_allocation_id
                 where v.public_id = ? and v.proxmox_vmid is not null
                   and a.vm_id = v.id and a.status = 'ALLOCATED'
                """ + (lock ? " for update of v, a" : ""), rs -> {
            if (!rs.next()) { return null; }
            return new Guest(rs.getLong("id"), rs.getObject("public_id", UUID.class),
                    rs.getInt("proxmox_vmid"), rs.getLong("node_id"), rs.getString("hostname"),
                    rs.getString("ip"), rs.getLong("allocation_id"), rs.getString("ssh_host_key"),
                    rs.getString("status"), rs.getString("pending_power_action"),
                    rs.getObject("power_operation_id", UUID.class), rs.getBoolean("delete_pending"),
                    rs.getBoolean("expired"));
        }, publicId), "할당된 IP를 가진 관리 VM을 확인할 수 없어요.");
    }

    Guest guest(long id) {
        UUID publicId = jdbc.queryForObject("select public_id from vms where id = ?", UUID.class, id);
        return guest(publicId);
    }

    Node node(UUID publicId) {
        return readNode("public_id", publicId);
    }

    Node node(long id) {
        return readNode("id", id);
    }

    private Node readNode(String column, Object value) {
        return require(jdbc.query("""
                select id, public_id, name, api_host, vm_bridge, storage,
                       (labels #>> '{vm_nic_requirements,mtu}')::integer mtu, status::text
                  from nodes where %s = ?
                   and labels #>> '{vm_firewall_policy,schema_version}' = '1'
                   and labels #>> '{vm_nic_requirements,schema_version}' = '1'
                   and labels #>> '{vm_nic_requirements,firewall}' = 'true'
                """.formatted(column), rs -> {
            if (!rs.next()) { return null; }
            return new Node(rs.getLong("id"), rs.getObject("public_id", UUID.class),
                    rs.getString("name"), rs.getString("api_host"), rs.getString("vm_bridge"), rs.getString("storage"),
                    rs.getInt("mtu"), rs.getString("status"));
        }, value), "노드의 VM NIC 및 방화벽 준비 상태가 확인되지 않았어요.");
    }

    Operation operation(UUID id) {
        return require(jdbc.query("""
                select id, vm_id, vmid, source_node_id, target_node_id, phase,
                       identity_sha256, migration_upid, rollback_upid, created_at, updated_at
                  from vm_node_handoffs where id = ?
                """, rs -> {
            if (!rs.next()) { return null; }
            return new Operation(rs.getObject("id", UUID.class), rs.getLong("vm_id"), rs.getInt("vmid"),
                    rs.getLong("source_node_id"), rs.getLong("target_node_id"),
                    Phase.valueOf(rs.getString("phase")), rs.getString("identity_sha256"),
                    rs.getString("migration_upid"), rs.getString("rollback_upid"),
                    rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
        }, id), "VM 이동 작업을 찾을 수 없어요.");
    }

    void prepare(UUID id, Guest expected, Node source, Node target, String identity, Runnable nativeAdmission) {
        inTransaction(() -> {
            lockProvider(expected.vmid());
            // A provider response may have queued a native task immediately
            // before the exclusive lock was acquired. Check again under it.
            nativeAdmission.run();
            requireCurrentGuest(expected);
            // Placement admissions lock nodes in ID order. The target is in
            // maintenance so later provisioning does not consume its capacity.
            jdbc.queryForList("select id from nodes where id in (?, ?) order by id for update",
                    Long.class, source.id(), target.id());
            need(source.equals(node(source.id())) && target.equals(node(target.id())),
                    "이동 중 노드 준비 상태가 변경됐어요.");
            requireCapacity(expected.id(), target.id());
            requireNoWork(expected.id());
            jdbc.update("""
                    insert into vm_node_handoffs
                        (id, vm_id, vmid, source_node_id, target_node_id, phase, identity_sha256)
                    values (?, ?, ?, ?, ?, 'PREPARED', ?)
                    """, id, expected.id(), expected.vmid(), source.id(), target.id(), identity);
            changed(jdbc.update("""
                    update vms set pending_power_action = 'NODE_HANDOFF', pending_power_action_at = now(),
                                   power_operation_id = ?
                     where id = ? and status = 'RUNNING' and pending_power_action is null
                       and power_operation_id is null and delete_kind is null
                    """, id, expected.id()));
            audit(id, expected.publicId(), "vm.node_handoff_prepared", Phase.PREPARED, null, null);
        });
    }

    void advance(Operation expected, Guest guest, Phase next, String migrationUpid, String rollbackUpid) {
        inTransaction(() -> {
            lockProvider(guest.vmid());
            requireCurrentGuest(guest);
            requireNoWork(guest.id());
            requireOwner(expected, guest);
            changed(jdbc.update("""
                    update vm_node_handoffs set phase = ?, migration_upid = ?, rollback_upid = ?, updated_at = now()
                     where id = ? and phase = ? and closed_at is null
                    """, next.name(), migrationUpid, rollbackUpid, expected.id(), expected.phase().name()));
            audit(expected.id(), guest.publicId(), "vm.node_handoff_phase", next, migrationUpid,
                    rollbackUpid != null ? rollbackUpid : expected.rollbackUpid());
        });
    }

    void close(Operation expected, Guest guest, Node source, Node destination,
            Phase result, VmNetworkPolicyStore.Snapshot policy) {
        inTransaction(() -> {
            lockProvider(guest.vmid());
            requireCurrentGuest(guest);
            requireNoWork(guest.id());
            requireOwner(expected, guest);
            jdbc.queryForList("select id from nodes where id in (?, ?) order by id for update",
                    Long.class, source.id(), destination.id());
            need(source.equals(node(source.id())) && destination.equals(node(destination.id())),
                    "검증한 노드 설정이 변경됐어요.");
            if (result == Phase.COMPLETED) {
                requireCapacity(guest.id(), destination.id());
            }
            if (policy != null) {
                // The destination was already read back against this exact policy.
                // Invalidate its old location generation while acknowledging the proven target.
                changed(jdbc.update("""
                        update vm_network_policies set desired_generation = desired_generation + 1,
                               applied_generation = desired_generation + 1, updated_at = now()
                         where vm_id = ? and revision = ? and desired_generation = ?
                           and applied_generation = desired_generation and apply_state = 'APPLIED'
                           and desired_hash = ? and applied_hash = desired_hash and updated_at = ?
                        """, guest.id(), policy.revision(), policy.desiredGeneration(), policy.desiredHash(),
                        java.sql.Timestamp.from(policy.updatedAt())));
            }
            changed(jdbc.update("""
                    update vm_node_handoffs set phase = ?, updated_at = now(), closed_at = now()
                     where id = ? and phase = ? and closed_at is null
                    """, result.name(), expected.id(), expected.phase().name()));
            changed(jdbc.update("""
                    update vms set node_id = ?, pending_power_action = null,
                           pending_power_action_at = null, power_operation_id = null, updated_at = now()
                     where id = ? and node_id = ? and proxmox_vmid = ? and power_operation_id = ?
                    """, destination.id(), guest.id(), source.id(), guest.vmid(), expected.id()));
            audit(expected.id(), guest.publicId(), "vm.node_handoff_closed", result,
                    expected.migrationUpid(), expected.rollbackUpid());
        });
    }

    private void requireCurrentGuest(Guest expected) {
        need(expected.equals(guest(expected.publicId(), true)), "검증한 VM 정보가 변경됐어요.");
    }

    private void inTransaction(Runnable action) {
        transactions.executeWithoutResult(transaction -> {
            jdbc.execute("set local lock_timeout = '5s'");
            jdbc.execute("set local statement_timeout = '15s'");
            action.run();
        });
    }

    void requireNoWork(long vmId) {
        Boolean busy = jdbc.queryForObject("""
                select exists(select 1 from provisioning_tasks where vm_id = ? and status not in ('DONE','FAILED'))
                    or exists(select 1 from vm_power_dispatches where vm_id = ? and not terminal)
                    or exists(select 1 from gpu_allocations where vm_id = ? and status not in ('RELEASED','CANCELED'))
                    or exists(select 1 from gpu_operations o join gpu_allocations a on a.id = o.allocation_id
                               where a.vm_id = ? and o.phase in ('PENDING','RUNNING'))
                    or exists(select 1 from vm_network_path_operations where vm_id = ? and phase <> 'DONE')
                """, Boolean.class, vmId, vmId, vmId, vmId, vmId);
        need(Boolean.FALSE.equals(busy), "진행 중인 VM 작업을 먼저 끝내야 해요.");
    }

    public void requireDatabase(String expectedDatabase, String expectedSystemIdentifier) {
        String actual = jdbc.queryForObject("""
                select system_identifier::text from pg_control_system()
                 where not pg_is_in_recovery() and current_database() = ?
                """, String.class, expectedDatabase);
        need(expectedSystemIdentifier.equals(actual), "검토한 쓰기 DB와 연결된 DB가 달라요.");
    }

    public void requireIdle() {
        boolean hasJournal = Boolean.TRUE.equals(jdbc.queryForObject(
                "select to_regclass('public.vm_node_handoffs') is not null", Boolean.class));
        boolean openJournal = hasJournal && Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists(select 1 from vm_node_handoffs where closed_at is null)", Boolean.class));
        Boolean openClaim = jdbc.queryForObject(
                "select exists(select 1 from vms where pending_power_action = 'NODE_HANDOFF')", Boolean.class);
        need(!openJournal && Boolean.FALSE.equals(openClaim), "열린 VM 이동 작업을 모두 확정한 뒤 릴리스를 변경해 주세요.");
    }

    private void requireCapacity(long vmId, long targetId) {
        Boolean fits = jdbc.queryForObject("""
                select n.status = 'MAINTENANCE' and
                       v.vcpu + coalesce(u.cpu,0) <= (n.labels #>> '{placement_capacity,allocatable,cpu_threads}')::integer and
                       v.memory_mb + coalesce(u.ram,0) <= (n.labels #>> '{placement_capacity,allocatable,memory_mb}')::integer and
                       v.disk_gb + coalesce(u.disk,0) <= (n.labels #>> '{placement_capacity,allocatable,disk_gb}')::integer
                  from nodes n cross join vms v
                  cross join lateral (select sum(w.vcpu) cpu, sum(w.memory_mb) ram, sum(w.disk_gb) disk
                    from vms w where w.id <> v.id and w.deleted_at is null and w.status <> 'DELETED'
                      and (w.node_id = n.id or exists (select 1 from vm_node_handoffs h
                        where h.vm_id = w.id and h.target_node_id = n.id and h.closed_at is null))) u
                 where n.id = ? and v.id = ?
                """, Boolean.class, targetId, vmId);
        need(Boolean.TRUE.equals(fits), "대상 노드의 유지보수 상태와 예약 가능한 용량을 확인해 주세요.");
    }

    private void lockProvider(int vmid) {
        try {
            need(VmNodeHandoffFence.tryLockForHandoff(DataSourceUtils.getConnection(dataSource), vmid),
                    "VM에 이미 전달 중인 Proxmox 작업이 있어요.");
        } catch (SQLException failure) {
            throw new IllegalStateException("VM provider lock could not be checked", failure);
        }
    }

    void requireOwner(Operation expected, Guest guest) {
        need(expected.equals(operation(expected.id())) && CLAIM.equals(guest.pending())
                && expected.id().equals(guest.owner()) && guest.nodeId() == expected.source()
                && guest.vmid() == expected.vmid() && "RUNNING".equals(guest.status())
                && !guest.deletePending(), "VM 이동 작업이 현재 VM을 소유하지 않아요.");
    }

    private void audit(UUID id, UUID vmId, String action, Phase phase, String migrationUpid, String rollbackUpid) {
        jdbc.update("""
                insert into audit_logs(actor_id, actor_role, action, target_type, target_id, detail)
                values (null, 'ROOT_OPERATOR', ?, 'vm', ?, jsonb_build_object('operationId', ?::text,
                        'phase', ?::text, 'migrationUpid', ?::text, 'rollbackUpid', ?::text))
                """, action, vmId.toString(), id, phase.name(), migrationUpid, rollbackUpid);
    }

    private static <T> T require(T value, String message) {
        if (value == null) { throw new IllegalStateException(message); }
        return value;
    }

    private static void changed(int rows) {
        need(rows == 1, "VM 이동 상태가 검증 이후 변경됐어요.");
    }

    static void need(boolean condition, String message) {
        if (!condition) { throw new IllegalStateException(message); }
    }
}
