package kr.ac.pusan.pickle.networkpolicy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import com.github.tomakehurst.wiremock.client.WireMock;
import kr.ac.pusan.pickle.networkpolicy.VmNodeHandoffStore.Phase;
import kr.ac.pusan.pickle.config.VmFirewallPolicyProperties;
import kr.ac.pusan.pickle.proxmox.ProxmoxApiException;
import kr.ac.pusan.pickle.proxmox.ProxmoxClient;
import kr.ac.pusan.pickle.proxmox.ProxmoxProperties;
import kr.ac.pusan.pickle.proxmox.VmNodeHandoffFence;
import kr.ac.pusan.pickle.proxmox.dto.ClusterResource;
import kr.ac.pusan.pickle.proxmox.dto.TaskStatus;
import kr.ac.pusan.pickle.support.EmbeddedPostgresConfig;
import kr.ac.pusan.pickle.support.ProxmoxWireMockSupport;
import kr.ac.pusan.pickle.support.RequestFixtures;
import kr.ac.pusan.pickle.support.SeedFixtures;
import kr.ac.pusan.vmnodehandoff.VmNodeHandoffApplication;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "jobrunr.background-job-server.enabled=false")
@ActiveProfiles("test")
@Import(EmbeddedPostgresConfig.class)
class VmNodeHandoffIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired EmbeddedPostgres postgres;

    @Test
    void keepsTheClaimUntilPlacementAndPolicyCommitTogether() throws Exception {
        VmNodeHandoffStore store = new VmNodeHandoffStore(dataSource);
        UUID op = UUID.randomUUID();
        long sourceId = addNode("ACTIVE");
        long targetId = addNode("MAINTENANCE");
        long vmId = addVm(sourceId, "192.0.2.79");
        UUID vmPublic = SeedFixtures.publicId(jdbc, "vms", vmId);
        var source = store.node(sourceId);
        var target = store.node(targetId);
        int vmid = store.guest(vmPublic).vmid();

        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            assertThat(VmNodeHandoffFence.tryLockForHandoff(connection, vmid)).isTrue();
            assertThatThrownBy(() -> store.prepare(op, store.guest(vmPublic), source, target, "a".repeat(64), () -> { }))
                    .isInstanceOf(IllegalStateException.class);
            connection.rollback();
        }

        assertThatThrownBy(() -> store.prepare(op, store.guest(vmPublic), source, target, "a".repeat(64),
                () -> { throw new IllegalStateException("Native task just admitted"); }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.guest(vmPublic).pending()).isNull();
        store.prepare(op, store.guest(vmPublic), source, target, "a".repeat(64), () -> { });
        assertThat(store.operation(op).phase()).isEqualTo(Phase.PREPARED);
        assertThatThrownBy(store::requireIdle).isInstanceOf(IllegalStateException.class);
        var client = new ProxmoxClient(new ProxmoxProperties("fixture@pve!token", "fixture-only", null,
                null, null, null, null), new VmNodeHandoffFence(dataSource));
        assertThatThrownBy(() -> client.start("http://localhost:1", source.name(), vmid))
                .isInstanceOfSatisfying(ProxmoxApiException.class,
                        failure -> assertThat(failure.statusCode()).isEqualTo(409));
        assertThatThrownBy(() -> jdbc.update("update vms set pending_power_action=null where id=?", vmId))
                .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class);
        assertThatThrownBy(() -> jdbc.update("update vms set status='DELETING', delete_kind='FORCE' where id=?", vmId))
                .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class);
        assertThatThrownBy(() -> jdbc.update("update vms set proxmox_vmid=null where id=?", vmId))
                .hasRootCauseInstanceOf(org.postgresql.util.PSQLException.class);
        assertThat(jdbc.update("update vms set status='RUNNING' where id=?", vmId)).isEqualTo(1);
        store.advance(store.operation(op), store.guest(vmPublic), Phase.DISPATCHING, null, null);
        store.advance(store.operation(op), store.guest(vmPublic), Phase.MIGRATING, "migration-task-fixture", null);

        var policies = new VmNetworkPolicyStore(jdbc);
        var oldPolicy = policies.find(vmId).orElseThrow();
        jdbc.update("update vm_network_policies set revision=revision+1 where vm_id=?", vmId);
        assertThatThrownBy(() -> store.close(store.operation(op), store.guest(vmPublic), source,
                target, Phase.COMPLETED, oldPolicy)).isInstanceOf(IllegalStateException.class);
        assertThat(store.guest(vmPublic).nodeId()).isEqualTo(sourceId);
        assertThat(store.guest(vmPublic).owner()).isEqualTo(op);
        assertThat(store.operation(op).phase()).isEqualTo(Phase.MIGRATING);

        store.close(store.operation(op), store.guest(vmPublic), source,
                target, Phase.COMPLETED, policies.find(vmId).orElseThrow());
        assertThat(store.guest(vmPublic).nodeId()).isEqualTo(targetId);
        assertThat(store.guest(vmPublic).vmid()).isEqualTo(vmid);
        assertThat(store.guest(vmPublic).pending()).isNull();
        assertThat(store.operation(op).phase()).isEqualTo(Phase.COMPLETED);
        store.requireIdle();
        var policy = policies.find(vmId).orElseThrow();
        assertThat(policy.desiredGeneration()).isEqualTo(oldPolicy.desiredGeneration() + 1);
        assertThat(policy.appliedGeneration()).isEqualTo(policy.desiredGeneration());
        assertThat(jdbc.queryForObject("select target_id from audit_logs where action = 'vm.node_handoff_closed'"
                        + " and detail ->> 'operationId' = ?", String.class, op.toString()))
                .isEqualTo(vmPublic.toString());

        jdbc.update("update vms set status='DELETED', deleted_at=now() where id=?", vmId);
        long replacement = addVm(sourceId, "192.0.2.80");
        jdbc.update("update vms set proxmox_vmid=? where id=?", vmid, replacement);
        try (var provider = ProxmoxWireMockSupport.start()) {
            provider.server().stubFor(WireMock.post(WireMock.urlEqualTo(
                    "/api2/json/nodes/" + source.name() + "/qemu/" + vmid + "/status/start"))
                    .willReturn(WireMock.okJson("{\"data\":\"replacement-task\"}")));
            assertThat(client.start(provider.apiHost(), source.name(), vmid)).isEqualTo("replacement-task");
        }
    }

    @Test
    void acceptsOnlyTheExpectedNativeTaskKindNodeIdAndWindow() {
        Instant now = Instant.now();
        String upid = "UPID:node-a:00000123:00001111:%08X:qmigrate:123456:root@pam:"
                .formatted(now.getEpochSecond());
        VmNodeHandoffCommand.requireMigrationUpid(upid, "node-a", 123456, now);
        assertThatThrownBy(() -> VmNodeHandoffCommand.requireMigrationUpid(upid, "node-b", 123456, now))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> VmNodeHandoffCommand.requireMigrationUpid(upid, "node-a", 123457, now))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> VmNodeHandoffCommand.requireMigrationUpid(upid, "node-a", 123456,
                now.plusSeconds(5))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> VmNodeHandoffCommand.requireMigrationUpid(upid.replace("qmigrate", "qmstop"),
                "node-a", 123456, now)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void nativeTasksAreScopedToTheVmAndNodeWideOperations() {
        assertThat(VmNodeHandoffCommand.conflictsWithMigration(java.util.Map.of("type", "qmstop", "id", "102"), 101))
                .isFalse();
        assertThat(VmNodeHandoffCommand.conflictsWithMigration(java.util.Map.of("type", "qmsnapshot", "id", 101), 101))
                .isTrue();
        assertThat(VmNodeHandoffCommand.conflictsWithMigration(java.util.Map.of("type", "vzdump", "id", ""), 101))
                .isTrue();
        assertThat(VmNodeHandoffCommand.conflictsWithMigration(java.util.Map.of("type", "stopall", "id", "1"), 101))
                .isTrue();
    }

    @Test
    void reconcilesNativeOutcomesWithoutDroppingAmbiguousOwnership() {
        VmNodeHandoffStore store = new VmNodeHandoffStore(dataSource);
        var source = store.node(addNode("ACTIVE"));
        var target = store.node(addNode("MAINTENANCE"));
        long vmId = addVm(source.id(), "192.0.2.81");
        UUID publicId = SeedFixtures.publicId(jdbc, "vms", vmId);
        var guest = store.guest(publicId);
        var properties = new VmFirewallPolicyProperties(true, "fixture-guard", List.of("192.0.2.1"),
                List.of("192.0.2.2"), List.of("192.0.2.3"), List.of("192.0.2.4"));
        String hash = VmNetworkPolicyHashes.desired(properties, List.of(), List.of());
        jdbc.update("update vm_network_policies set desired_hash = ?, applied_hash = ? where vm_id = ?",
                hash, hash, vmId);
        ProxmoxClient proxmox = mock(ProxmoxClient.class);
        AtomicReference<String> nativeOwner = new AtomicReference<>(source.name());
        when(proxmox.clusterResources(anyString(), anyString())).thenAnswer(invocation -> List.of(
                new ClusterResource(guest.vmid(), guest.hostname(), "running", "qemu", nativeOwner.get(),
                        null, null, null, "pickle", null, null, null)));
        when(proxmox.currentVmStatus(anyString(), anyString(), anyInt())).thenReturn(Map.of("status", "running"));
        String volume = source.storage() + ":vm-" + guest.vmid() + "-disk-0";
        var drive = new AtomicReference<>(volume + ",size=10G");
        when(proxmox.currentVmConfig(anyString(), anyString(), anyInt())).thenAnswer(invocation -> Map.of(
                "name", guest.hostname(), "tags", "pickle", "protection", true,
                "net0", "virtio=02:00:00:00:00:01,bridge=" + source.bridge() + ",firewall=1,mtu=1370",
                "ipconfig0", "ip=" + guest.ip() + "/24,gw=192.0.2.1", "scsi0", drive.get()));
        when(proxmox.agentFileRead(anyString(), anyString(), anyInt(), anyString())).thenReturn("ssh-ed25519 AAAA");
        when(proxmox.vmMigrationTaskHistory(anyString(), anyString(), anyInt(), anyLong()))
                .thenReturn(List.of(Map.of("upid", "unrecorded-native-task")), List.of());
        var command = new VmNodeHandoffCommand(store, new VmNetworkPolicyAdvisoryLock(dataSource),
                new VmNetworkPolicyStore(jdbc), new VmNetworkPublishedPathStore(jdbc, properties),
                mock(VmFirewallBarrierReconciler.class), properties, proxmox);

        UUID abandoned = UUID.randomUUID();
        command.prepare(abandoned, publicId, target.publicId());
        command.begin(abandoned);
        assertThatThrownBy(() -> command.resolveNoDispatch(abandoned)).isInstanceOf(IllegalStateException.class);
        assertThat(store.operation(abandoned).phase()).isEqualTo(Phase.DISPATCHING);
        command.resolveNoDispatch(abandoned);
        assertThat(store.operation(abandoned).phase()).isEqualTo(Phase.CANCELED);

        UUID op = UUID.randomUUID();
        command.prepare(op, publicId, target.publicId());
        command.begin(op);
        String forward = task(source.name(), guest.vmid(), 1);
        when(proxmox.taskStatus(source.apiHost(), source.name(), forward))
                .thenReturn(new TaskStatus("stopped", "OK", forward));
        command.record(op, forward);
        nativeOwner.set(target.name());
        command.beginRollback(op);
        command.resolveNoDispatch(op);
        assertThat(store.operation(op).phase()).isEqualTo(Phase.MIGRATING);
        assertThat(store.guest(publicId).owner()).isEqualTo(op);

        command.beginRollback(op);
        String failedReverse = task(target.name(), guest.vmid(), 2);
        when(proxmox.taskStatus(target.apiHost(), target.name(), failedReverse))
                .thenReturn(new TaskStatus("stopped", "ERROR", failedReverse));
        command.recordRollback(op, failedReverse);
        command.resolveFailedRollback(op);
        assertThat(store.operation(op).phase()).isEqualTo(Phase.MIGRATING);
        assertThat(store.operation(op).rollbackUpid()).isNull();
        assertThat(jdbc.queryForObject("select count(*) from audit_logs where detail ->> 'rollbackUpid' = ?",
                Long.class, failedReverse)).isEqualTo(2);

        command.beginRollback(op);
        String lateFailedReverse = task(target.name(), guest.vmid(), 3);
        when(proxmox.taskStatus(target.apiHost(), target.name(), lateFailedReverse))
                .thenReturn(new TaskStatus("stopped", "ERROR", lateFailedReverse));
        command.recordRollback(op, lateFailedReverse);
        nativeOwner.set(source.name());
        assertThatThrownBy(() -> command.resolveLateRollbackFailure(op)).isInstanceOf(IllegalStateException.class);
        assertThat(store.operation(op).phase()).isEqualTo(Phase.ROLLING_BACK);
        assertThat(store.guest(publicId).owner()).isEqualTo(op);
        when(proxmox.vmStorageContents(source.apiHost(), source.name(), source.storage(), guest.vmid()))
                .thenReturn(List.of(Map.of("volid", volume, "size", 10L << 30, "vmid", guest.vmid())));
        command.resolveLateRollbackFailure(op);
        assertThat(store.operation(op).phase()).isEqualTo(Phase.ROLLED_BACK);
        assertThat(store.guest(publicId).nodeId()).isEqualTo(source.id());

        UUID completed = UUID.randomUUID();
        command.prepare(completed, publicId, target.publicId());
        command.begin(completed);
        String copied = task(source.name(), guest.vmid(), 4);
        when(proxmox.taskStatus(source.apiHost(), source.name(), copied)).thenReturn(new TaskStatus("stopped", "OK", copied));
        command.record(completed, copied);
        nativeOwner.set(target.name());
        drive.set(volume + ",format=raw,size=10G");
        assertThatThrownBy(() -> command.finish(completed)).isInstanceOf(IllegalStateException.class);
        when(proxmox.isLocalLvmThinStorage(target.apiHost(), target.name(), target.storage())).thenReturn(true);
        when(proxmox.vmStorageContents(target.apiHost(), target.name(), target.storage(), guest.vmid()))
                .thenReturn(List.of(Map.of("volid", volume, "size", 10L << 30, "vmid", guest.vmid(), "format", "qcow2")));
        assertThatThrownBy(() -> command.finish(completed)).isInstanceOf(IllegalStateException.class);
        when(proxmox.vmStorageContents(target.apiHost(), target.name(), target.storage(), guest.vmid()))
                .thenReturn(List.of(Map.of("volid", volume, "size", 10L << 30, "vmid", guest.vmid(), "format", "raw")));
        drive.set(volume + ",discard=on,format=raw,size=10G");
        assertThatThrownBy(() -> command.finish(completed)).isInstanceOf(IllegalStateException.class);
        assertThat(store.operation(completed).phase()).isEqualTo(Phase.MIGRATING);
        assertThat(store.guest(publicId).owner()).isEqualTo(completed);
        drive.set(volume + ",format=raw,size=10G");
        command.finish(completed);
        assertThat(store.guest(publicId).nodeId()).isEqualTo(target.id());
        assertThat(store.operation(completed).phase()).isEqualTo(Phase.COMPLETED);

        jdbc.update("update nodes set status = 'MAINTENANCE' where id = ?", source.id());
        UUID returned = UUID.randomUUID();
        command.prepare(returned, publicId, source.publicId());
        command.begin(returned);
        String reverse = task(target.name(), guest.vmid(), 5);
        when(proxmox.taskStatus(target.apiHost(), target.name(), reverse)).thenReturn(new TaskStatus("stopped", "OK", reverse));
        command.record(returned, reverse);
        nativeOwner.set(source.name());
        drive.set(volume + ",size=10G");
        command.finish(returned);
        assertThat(store.guest(publicId).nodeId()).isEqualTo(source.id());
        assertThat(store.operation(returned).phase()).isEqualTo(Phase.COMPLETED);
        store.requireIdle();
    }

    private static String task(String node, int vmid, int pid) {
        return "UPID:%s:%08X:00001111:%08X:qmigrate:%d:root@pam:"
                .formatted(node, pid, Instant.now().getEpochSecond(), vmid);
    }

    @Test
    void operatorContextUsesExistingSchemaWithoutStartingApplicationWorkers() {
        String identifier = jdbc.queryForObject("select system_identifier::text from pg_control_system()", String.class);
        try (var context = new SpringApplicationBuilder(VmNodeHandoffApplication.class)
                .web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + postgres.getJdbcUrl("postgres", "postgres"),
                        "--spring.datasource.username=postgres", "--spring.datasource.password=fixture-only")) {
            assertThat(context).isNotInstanceOf(org.springframework.web.context.WebApplicationContext.class);
            assertThat(context.getBeanNamesForType(org.flywaydb.core.Flyway.class)).isEmpty();
            assertThat(context.getBeanNamesForType(org.jobrunr.server.BackgroundJobServer.class)).isEmpty();
            assertThat(context.getBeanNamesForType(kr.ac.pusan.pickle.seed.DevDataSeeder.class)).isEmpty();
            context.getBean(VmNodeHandoffStore.class).requireDatabase("postgres", identifier);
        }
    }

    @Test
    void priorFlywayResourcesValidateWithAdditiveHandoffSchema(@TempDir Path migrations) throws Exception {
        try (var originals = Files.list(Path.of("src/main/resources/db/migration"))) {
            // The jar before the handoff schema carries every migration below V148, and none at or after it.
            for (Path file : originals.filter(p -> migrationVersion(p) < 148).toList()) {
                Files.copy(file, migrations.resolve(file.getFileName()));
            }
        }
        org.flywaydb.core.Flyway.configure().dataSource(dataSource)
                .locations("filesystem:" + migrations).load().validate();
    }

    private static int migrationVersion(Path file) {
        String name = file.getFileName().toString();
        return Integer.parseInt(name.substring(1, name.indexOf("__")));
    }

    private long addNode(String status) {
        return jdbc.queryForObject("""
                insert into nodes(name, api_host, status, cpu_threads, memory_mb, vm_bridge, storage, ip_pool_id, labels)
                select ?, ?, ?::node_status, cpu_threads, memory_mb, vm_bridge, storage, ip_pool_id,
                       '{"vm_firewall_policy":{"schema_version":1},
                         "vm_nic_requirements":{"schema_version":1,"mtu":1370,"firewall":true},
                         "placement_capacity":{"allocatable":{"cpu_threads":32,"memory_mb":16384,"disk_gb":100}}}'::jsonb
                  from nodes order by id limit 1 returning id
                """, Long.class, "handoff-" + UUID.randomUUID(), "https://node.example.test:8006", status);
    }

    private long addVm(long node, String ip) {
        long org = SeedFixtures.seedOrgId(jdbc);
        long actor = SeedFixtures.sysadminId(jdbc);
        long workspace = jdbc.queryForObject("insert into workspaces(kind,name) values ('PROJECT',?) returning id",
                Long.class, "handoff-" + UUID.randomUUID());
        long request = RequestFixtures.insertVmRequest(jdbc, workspace, org, actor, "Node handoff fixture",
                null, 1, 1024, 10);
        String hostname = "handoff-" + UUID.randomUUID().toString().substring(0, 8);
        long vmId = jdbc.queryForObject("""
                insert into vms(node_id, workspace_id, org_id, request_id, name, hostname, image_id,
                                vcpu, memory_mb, disk_gb, proxmox_vmid, status, ssh_host_key)
                values (?, ?, ?, ?, ?, ?, (select min(id) from os_images), 1, 1024, 10,
                        nextval('vmid_seq'), 'RUNNING', 'ssh-ed25519 AAAA') returning id
                """, Long.class, node, workspace, org, request, hostname, hostname);
        long allocation = jdbc.queryForObject("""
                insert into ip_allocations(pool_id, ip, vm_id, status, allocated_at)
                select ip_pool_id, ?::inet, ?, 'ALLOCATED', now() from nodes where id=? returning id
                """, Long.class, ip, vmId, node);
        jdbc.update("update vms set ip_allocation_id=? where id=?", allocation, vmId);
        jdbc.update("""
                insert into vm_network_policies(vm_id,revision,desired_generation,applied_generation,
                    desired_hash,applied_hash,apply_state) values (?, 2, 5, 5, ?, ?, 'APPLIED')
                """, vmId, "a".repeat(64), "a".repeat(64));
        return vmId;
    }
}
