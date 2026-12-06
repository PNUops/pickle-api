package kr.ac.pusan.pickle.networkpolicy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import kr.ac.pusan.pickle.config.VmFirewallPolicyProperties;
import kr.ac.pusan.pickle.networkpolicy.VmNodeHandoffStore.Guest;
import kr.ac.pusan.pickle.networkpolicy.VmNodeHandoffStore.Node;
import kr.ac.pusan.pickle.networkpolicy.VmNodeHandoffStore.Operation;
import kr.ac.pusan.pickle.networkpolicy.VmNodeHandoffStore.Phase;
import kr.ac.pusan.pickle.proxmox.ProxmoxClient;

import static kr.ac.pusan.pickle.networkpolicy.VmNodeHandoffStore.need;

/** Operator-owned handoff. The command reads native task results; it never sends a migration. */
public class VmNodeHandoffCommand {

    private static final Set<String> NODE_WIDE_TASKS = Set.of(
            "vzdump", "vzdumpstop", "migrateall", "startall", "stopall", "reboot", "shutdown", "srvrestart");
    private static final Pattern DISK_SIZE = Pattern.compile("^([1-9][0-9]*)([KMGT]?)$");
    private final VmNodeHandoffStore store;
    private final VmNetworkPolicyAdvisoryLock policyLock;
    private final VmNetworkPolicyStore policies;
    private final VmNetworkPublishedPathStore paths;
    private final VmFirewallBarrierReconciler firewall;
    private final VmFirewallPolicyProperties properties;
    private final ProxmoxClient proxmox;

    public VmNodeHandoffCommand(VmNodeHandoffStore store, VmNetworkPolicyAdvisoryLock policyLock,
            VmNetworkPolicyStore policies, VmNetworkPublishedPathStore paths,
            VmFirewallBarrierReconciler firewall, VmFirewallPolicyProperties properties,
            ProxmoxClient proxmox) {
        this.store = store;
        this.policyLock = policyLock;
        this.policies = policies;
        this.paths = paths;
        this.firewall = firewall;
        this.properties = properties;
        this.proxmox = proxmox;
    }

    public void prepare(UUID operationId, UUID guestId, UUID destinationId) {
        long vmId = store.guest(guestId).id();
        locked(vmId, () -> {
            Guest guest = store.guest(guestId);
            Node source = store.node(guest.nodeId());
            Node destination = store.node(destinationId);
            need(guest.pending() == null && guest.owner() == null && "RUNNING".equals(guest.status())
                    && !guest.deletePending() && !guest.expired(), "VM 상태가 이동 준비 조건과 달라요.");
            need(source.id() != destination.id() && !"OFFLINE".equals(source.status())
                    && "MAINTENANCE".equals(destination.status()) && source.mtu() > 0
                    && source.mtu() == destination.mtu() && source.bridge().equals(destination.bridge())
                    && source.storage().equals(destination.storage()),
                    "대상 노드의 VM 네트워크, 스토리지 또는 유지보수 상태가 달라요.");
            store.requireNoWork(vmId);
            String identity = providerIdentity(guest, source, destination).canonical();
            verifyPolicy(guest, source);
            store.prepare(operationId, guest, source, destination, identity,
                    () -> need(identity.equals(providerIdentity(guest, source, destination).canonical()),
                            "이동 준비 중 VM 신원이나 Proxmox 실행 상태가 변경됐어요."));
        });
    }

    public void begin(UUID id) {
        withOperation(id, Phase.PREPARED, (operation, guest, source, target) -> {
            need(!guest.expired() && "MAINTENANCE".equals(target.status()), "대상 유지보수 상태 또는 VM 사용 기간이 달라요.");
            verifyIdentity(operation, guest, source, target);
            verifyPolicy(guest, source);
            store.advance(operation, guest, Phase.DISPATCHING, null, null);
        });
    }

    public void record(UUID id, String upid) {
        withOperation(id, Phase.DISPATCHING, (operation, guest, source, target) -> {
            requireTask(upid, source, guest.vmid(), operation.updatedAt(), false);
            store.advance(operation, guest, Phase.MIGRATING, upid, null);
        });
    }

    public void finish(UUID id) {
        withOperation(id, Phase.MIGRATING, (operation, guest, source, target) -> {
            requireTask(operation.migrationUpid(), source, guest.vmid(), operation.createdAt(), true);
            verifyIdentity(operation, guest, target, source);
            store.close(operation, guest, source, target, Phase.COMPLETED, verifyPolicy(guest, target));
        });
    }

    public void cancel(UUID id) {
        withOperation(id, Phase.PREPARED, (operation, guest, source, target) -> {
            verifyIdentity(operation, guest, source, target);
            verifyPolicy(guest, source);
            store.close(operation, guest, source, source, Phase.CANCELED, null);
        });
    }

    public void cancelFailed(UUID id) {
        withOperation(id, Phase.MIGRATING, (operation, guest, source, target) -> {
            var status = proxmox.taskStatus(source.apiHost(), source.name(), operation.migrationUpid());
            need(status != null && operation.migrationUpid().equals(status.upid()) && status.isStopped()
                    && status.exitstatus() != null && !status.exitstatus().isBlank() && !status.isOk(),
                    "종료에 실패한 원본 이전 작업이 확인되지 않았어요.");
            verifyIdentity(operation, guest, source, target);
            verifyPolicy(guest, source);
            store.close(operation, guest, source, source, Phase.CANCELED, null);
        });
    }

    public void beginRollback(UUID id) {
        withOperation(id, Phase.MIGRATING, (operation, guest, source, target) -> {
            requireTask(operation.migrationUpid(), source, guest.vmid(), operation.createdAt(), true);
            verifyIdentity(operation, guest, target, source);
            store.advance(operation, guest, Phase.ROLLBACK_DISPATCHING, operation.migrationUpid(), null);
        });
    }

    public void recordRollback(UUID id, String upid) {
        withOperation(id, Phase.ROLLBACK_DISPATCHING, (operation, guest, source, target) -> {
            requireTask(upid, target, guest.vmid(), operation.updatedAt(), false);
            store.advance(operation, guest, Phase.ROLLING_BACK, operation.migrationUpid(), upid);
        });
    }

    public void finishRollback(UUID id) {
        withOperation(id, Phase.ROLLING_BACK, (operation, guest, source, target) -> {
            requireTask(operation.rollbackUpid(), target, guest.vmid(), operation.createdAt(), true);
            verifyIdentity(operation, guest, source, target);
            store.close(operation, guest, source, source, Phase.ROLLED_BACK, verifyPolicy(guest, source));
        });
    }

    public void resolveNoDispatch(UUID id) {
        Operation operation = store.operation(id);
        Phase phase = operation.phase();
        need(phase == Phase.DISPATCHING || phase == Phase.ROLLBACK_DISPATCHING,
                "원격 작업 ID가 기록되지 않은 이동 단계에서만 확인할 수 있어요.");
        withOperation(id, phase, (current, guest, source, target) -> {
            boolean rollingBack = phase == Phase.ROLLBACK_DISPATCHING;
            Node expectedOwner = rollingBack ? target : source;
            Node peer = rollingBack ? source : target;
            verifyIdentity(current, guest, expectedOwner, peer);
            need(proxmox.vmMigrationTaskHistory(expectedOwner.apiHost(), expectedOwner.name(), guest.vmid(),
                    current.updatedAt().getEpochSecond() - 1).isEmpty(),
                    "기록되지 않은 네이티브 이전 작업이 있어요. 작업 ID를 먼저 확인해 주세요.");
            if (rollingBack) {
                store.advance(current, guest, Phase.MIGRATING, current.migrationUpid(), null);
            } else {
                verifyPolicy(guest, source);
                store.close(current, guest, source, source, Phase.CANCELED, null);
            }
        });
    }

    public void resolveFailedRollback(UUID id) {
        withOperation(id, Phase.ROLLING_BACK, (operation, guest, source, target) -> {
            var status = proxmox.taskStatus(target.apiHost(), target.name(), operation.rollbackUpid());
            need(status != null && operation.rollbackUpid().equals(status.upid()) && status.isStopped()
                    && status.exitstatus() != null && !status.exitstatus().isBlank() && !status.isOk(),
                    "실패가 확정된 역방향 이전 작업이 필요해요.");
            verifyIdentity(operation, guest, target, source);
            store.advance(operation, guest, Phase.MIGRATING, operation.migrationUpid(), null);
        });
    }

    public void resolveLateForwardFailure(UUID id) {
        withOperation(id, Phase.MIGRATING, (operation, guest, source, target) -> {
            requireFailedTask(operation.migrationUpid(), source);
            verifyIdentity(operation, guest, target, source);
            verifyDiskInventory(guest, target);
            store.close(operation, guest, source, target, Phase.COMPLETED, verifyPolicy(guest, target));
        });
    }

    public void resolveLateRollbackFailure(UUID id) {
        withOperation(id, Phase.ROLLING_BACK, (operation, guest, source, target) -> {
            requireFailedTask(operation.rollbackUpid(), target);
            verifyIdentity(operation, guest, source, target);
            verifyDiskInventory(guest, source);
            store.close(operation, guest, source, source, Phase.ROLLED_BACK, verifyPolicy(guest, source));
        });
    }

    public void beginLateRollback(UUID id) {
        withOperation(id, Phase.MIGRATING, (operation, guest, source, target) -> {
            requireFailedTask(operation.migrationUpid(), source);
            verifyIdentity(operation, guest, target, source);
            verifyDiskInventory(guest, target);
            store.advance(operation, guest, Phase.ROLLBACK_DISPATCHING, operation.migrationUpid(), null);
        });
    }

    public String status(UUID id) {
        Operation operation = store.operation(id);
        return "%s vmid=%d sourceNodeId=%d targetNodeId=%d migrationUpid=%s rollbackUpid=%s".formatted(
                operation.phase(), operation.vmid(), operation.source(), operation.target(),
                operation.migrationUpid(), operation.rollbackUpid());
    }

    private void withOperation(UUID id, Phase expected, OperationAction action) {
        long vmId = store.operation(id).vmId();
        locked(vmId, () -> {
            Operation operation = store.operation(id);
            need(operation.phase() == expected, "VM 이동 작업 단계가 일치하지 않아요.");
            Guest guest = store.guest(vmId);
            store.requireOwner(operation, guest);
            store.requireNoWork(vmId);
            action.run(operation, guest, store.node(operation.source()), store.node(operation.target()));
        });
    }

    private void locked(long vmId, Runnable action) {
        need(policyLock.run(vmId, action), "이미 VM 통신 정책이나 이동 작업이 진행 중이에요.");
    }

    private void requireTask(String upid, Node node, int vmid, Instant boundary, boolean completed) {
        requireMigrationUpid(upid, node.name(), vmid, boundary);
        var status = proxmox.taskStatus(node.apiHost(), node.name(), upid);
        need(status != null && upid.equals(status.upid()) && (completed ? status.isOk()
                : "running".equals(status.status()) || status.isStopped()), "Proxmox 이전 작업 결과를 확인할 수 없어요.");
    }

    private void requireFailedTask(String upid, Node node) {
        var status = proxmox.taskStatus(node.apiHost(), node.name(), upid);
        need(status != null && upid.equals(status.upid()) && status.isStopped()
                && status.exitstatus() != null && !status.exitstatus().isBlank() && !status.isOk(),
                "실패가 확정된 Proxmox 이전 작업을 확인할 수 없어요.");
    }

    static void requireMigrationUpid(String upid, String node, int vmid, Instant boundary) {
        String[] fields = upid == null ? new String[0] : upid.split(":", -1);
        need(fields.length == 9 && "UPID".equals(fields[0]) && node.equals(fields[1])
                && fields[2].matches("[0-9a-fA-F]{8,16}") && fields[3].matches("[0-9a-fA-F]{8,16}")
                && fields[4].matches("[0-9a-fA-F]{8}") && "qmigrate".equals(fields[5])
                && Integer.toString(vmid).equals(fields[6]) && !fields[7].isBlank() && fields[8].isEmpty(),
                "대상 VM의 네이티브 이전 작업 ID가 아니에요.");
        long started = Long.parseLong(fields[4], 16);
        need(started >= boundary.getEpochSecond() - 1 && started <= Instant.now().getEpochSecond() + 1,
                "현재 이동 작업 창에서 시작된 Proxmox 작업이 아니에요.");
    }

    private void verifyIdentity(Operation operation, Guest guest, Node owner, Node peer) {
        var identity = providerIdentity(guest, owner, peer);
        // An existing claim may have recorded the same representation before canonicalization.
        need(operation.identity().equals(identity.canonical()) || operation.identity().equals(identity.exact()),
                "이전 뒤 VM의 네트워크 또는 SSH 신원이 달라졌어요.");
    }

    private record ProviderIdentity(String canonical, String exact) { }

    private ProviderIdentity providerIdentity(Guest guest, Node owner, Node peer) {
        for (Node node : new Node[]{owner, peer}) {
            var resources = proxmox.clusterResources(node.apiHost(), "vm").stream()
                    .filter(row -> "qemu".equals(row.type()) && Integer.valueOf(guest.vmid()).equals(row.vmid()))
                    .toList();
            need(resources.size() == 1 && owner.name().equals(resources.getFirst().node())
                    && "running".equals(resources.getFirst().status())
                    && guest.hostname().equals(resources.getFirst().name())
                    && managedTag(resources.getFirst().tags()), "클러스터의 유일한 실행 VM 위치를 확인할 수 없어요.");
            var tasks = proxmox.activeNodeTasks(node.apiHost(), node.name());
            need(tasks != null && tasks.size() < 500 && tasks.stream()
                    .noneMatch(task -> conflictsWithMigration(task, guest.vmid())),
                    "해당 VM 또는 노드 전체에 영향을 주는 Proxmox 작업을 먼저 끝내야 해요.");
        }
        String haId = "vm:" + guest.vmid();
        need(proxmox.clusterHaResources(owner.apiHost()).stream()
                .noneMatch(ha -> haId.equals(ha.get("sid")) || haId.equals(ha.get("id"))), "HA로 관리하는 VM은 이동할 수 없어요.");
        Map<String, Object> config = proxmox.currentVmConfig(owner.apiHost(), owner.name(), guest.vmid());
        need("running".equals(proxmox.currentVmStatus(owner.apiHost(), owner.name(), guest.vmid()).get("status"))
                && guest.hostname().equals(config.get("name")) && managedTag(config.get("tags"))
                && String.valueOf(config.get("protection")).matches("1|true")
                && config.keySet().stream().noneMatch(key -> "args".equals(key) || "lock".equals(key)
                        || key.matches("hostpci[0-9]+")), "관리 VM 설정이 안전한 이전 조건과 달라요.");
        need(proxmox.pendingVmConfig(owner.apiHost(), owner.name(), guest.vmid()).stream()
                .noneMatch(row -> row.containsKey("pending") || Boolean.TRUE.equals(row.get("delete"))
                        || "1".equals(String.valueOf(row.get("delete")))), "적용 대기 중인 VM 설정이 있어요.");
        Map<String, String> nic = fields(config.get("net0"));
        Map<String, String> ip = fields(config.get("ipconfig0"));
        need(guest.ip().equals(ip.getOrDefault("ip", "").split("/", 2)[0]) && ip.containsKey("gw")
                && owner.bridge().equals(nic.get("bridge")) && "1".equals(nic.get("firewall"))
                && Integer.toString(owner.mtu()).equals(nic.get("mtu")) && !"1".equals(nic.get("link_down")),
                "VM 네트워크 신원이 현재 할당과 달라요.");
        String hostKeys = verifyHostKeys(guest, owner);
        String prefix = guest.publicId() + "\n" + guest.vmid() + "\n" + guest.hostname() + "\n"
                + guest.allocationId() + "\n" + nic + "\n" + ip + "\n" + hostKeys + "\n";
        var disks = diskLayout(config, guest.vmid(), owner.storage());
        String exact = hash(prefix + disks);
        if (disks.values().stream().noneMatch(disk -> "raw".equals(disk.options().get("format")))
                || !proxmox.isLocalLvmThinStorage(owner.apiHost(), owner.name(), owner.storage())) {
            return new ProviderIdentity(exact, exact);
        }
        var inventory = proxmox.vmStorageContents(owner.apiHost(), owner.name(), owner.storage(), guest.vmid());
        requireMatchingDiskInventory(disks, inventory, guest.vmid());
        var canonical = new TreeMap<>(disks);
        for (var entry : canonical.entrySet()) {
            var disk = entry.getValue();
            if ("raw".equals(disk.options().get("format"))) {
                need(inventory.stream().anyMatch(row -> matchesDisk(disk, row, guest.vmid())
                        && "raw".equals(row.get("format"))), "LVM-thin 볼륨의 raw 포맷을 확인할 수 없어요.");
                var options = new TreeMap<>(disk.options());
                options.remove("format");
                entry.setValue(new Disk(disk.volume(), disk.bytes(), options));
            }
        }
        return new ProviderIdentity(hash(prefix + canonical), exact);
    }

    private record Disk(String volume, long bytes, Map<String, String> options) { }

    private static Map<String, Disk> diskLayout(Map<String, Object> config, int vmid, String storage) {
        need(config.keySet().stream().noneMatch(key -> key.matches("(unused|efidisk|tpmstate)[0-9]+")),
                "검증 범위를 벗어난 VM 디스크가 있어요.");
        Map<String, Disk> disks = new TreeMap<>();
        for (var entry : config.entrySet()) {
            if (!entry.getKey().matches("(scsi|sata|virtio|ide)[0-9]+")) { continue; }
            String[] drive = String.valueOf(entry.getValue()).split(",", 2);
            String volume = drive[0];
            need(drive.length == 2 && volume.matches(Pattern.quote(storage + ":vm-" + vmid + "-")
                    + "(disk-[0-9]+|cloudinit)"), "정확한 VM 전용 디스크를 확인할 수 없어요.");
            Map<String, String> options = fields(drive[1]);
            var size = DISK_SIZE.matcher(options.getOrDefault("size", ""));
            need(size.matches(), "VM 디스크 크기 표기를 확인할 수 없어요.");
            int shift = switch (size.group(2)) {
                case "K" -> 10;
                case "M" -> 20;
                case "G" -> 30;
                case "T" -> 40;
                default -> 0;
            };
            disks.put(entry.getKey(), new Disk(volume, Math.multiplyExact(Long.parseLong(size.group(1)), 1L << shift),
                    options));
        }
        need(disks.values().stream().anyMatch(disk -> !disk.volume().endsWith("-cloudinit"))
                && disks.values().stream().map(Disk::volume).distinct().count() == disks.size(),
                "VM의 실제 디스크 배치를 확인할 수 없어요.");
        return disks;
    }

    private void verifyDiskInventory(Guest guest, Node owner) {
        var expected = diskLayout(proxmox.currentVmConfig(owner.apiHost(), owner.name(), guest.vmid()),
                guest.vmid(), owner.storage());
        var inventory = proxmox.vmStorageContents(owner.apiHost(), owner.name(), owner.storage(), guest.vmid());
        requireMatchingDiskInventory(expected, inventory, guest.vmid());
    }

    private static void requireMatchingDiskInventory(Map<String, Disk> expected, List<Map<String, Object>> inventory, int vmid) {
        need(inventory.size() == expected.size() && expected.values().stream().allMatch(disk ->
                inventory.stream().filter(row -> matchesDisk(disk, row, vmid)).count() == 1),
                "현재 VM 소유 노드의 스토리지 목록이 검증한 디스크와 달라요.");
    }

    private static boolean matchesDisk(Disk disk, Map<String, Object> row, int vmid) {
        return disk.volume().equals(row.get("volid")) && row.get("size") instanceof Number size
                && size.longValue() == disk.bytes() && Integer.toString(vmid).equals(String.valueOf(row.get("vmid")));
    }

    static boolean conflictsWithMigration(Map<String, Object> task, int vmid) {
        String id = String.valueOf(task.getOrDefault("id", ""));
        Object type = task.get("type");
        return Integer.toString(vmid).equals(id) || ("vm:" + vmid).equals(id)
                || !(type instanceof String workerType)
                || (NODE_WIDE_TASKS.contains(workerType)
                    && (!"vzdump".equals(workerType) || !id.matches("[1-9][0-9]*")));
    }

    private String verifyHostKeys(Guest guest, Node owner) {
        need(guest.hostKeys() != null && !guest.hostKeys().isBlank(), "게스트 SSH host key가 등록되지 않았어요.");
        var keys = guest.hostKeys().lines().filter(line -> !line.isBlank()).map(VmNodeHandoffCommand::key)
                .sorted().distinct().toList();
        for (String expected : keys) {
            String type = expected.split(" ", 2)[0];
            String name = switch (type) {
                case "ssh-ed25519" -> "ed25519";
                case "ssh-rsa" -> "rsa";
                case "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521" -> "ecdsa";
                default -> throw new IllegalStateException("지원하지 않는 SSH host key 유형이에요.");
            };
            String actual = proxmox.agentFileRead(owner.apiHost(), owner.name(), guest.vmid(),
                    "/etc/ssh/ssh_host_" + name + "_key.pub");
            need(expected.equals(key(actual)), "게스트 SSH host key가 승인된 신원과 달라요.");
        }
        return String.join("\n", keys);
    }

    private VmNetworkPolicyStore.Snapshot verifyPolicy(Guest guest, Node owner) {
        properties.requireConfigured();
        var snapshot = policies.find(guest.id()).orElseThrow(VmNetworkPolicyStore::unavailable);
        var currentPaths = paths.find(guest.id());
        String hash = VmNetworkPolicyHashes.desired(properties, currentPaths, snapshot.rules());
        need(snapshot.state() == VmNetworkPolicyApplyState.APPLIED
                && Long.valueOf(snapshot.desiredGeneration()).equals(snapshot.appliedGeneration())
                && hash.equals(snapshot.desiredHash()) && hash.equals(snapshot.appliedHash()),
                "VM 통신 정책이 적용된 상태인지 확인할 수 없어요.");
        firewall.verifyApplied(owner.providerTarget(guest.vmid()),
                VmNetworkPolicyCompiler.compile(guest.ip(), properties, currentPaths, snapshot.rules()), "running");
        return snapshot;
    }

    private static boolean managedTag(Object tags) {
        return tags instanceof String value && Arrays.stream(value.split("[;,]"))
                .anyMatch(tag -> "pickle".equalsIgnoreCase(tag.strip()));
    }

    private static String key(String raw) {
        String[] fields = raw.strip().split("\\s+", 3);
        need(fields.length >= 2 && fields[1].matches("[A-Za-z0-9+/]+={0,2}"), "SSH host key 형식이 달라요.");
        return fields[0] + " " + fields[1];
    }

    private static Map<String, String> fields(Object raw) {
        need(raw instanceof String value && !value.isBlank(), "VM 네트워크 필드를 확인할 수 없어요.");
        Map<String, String> result = new TreeMap<>();
        for (String part : ((String) raw).split(",", -1)) {
            String[] pair = part.split("=", 2);
            need(pair.length == 2 && !pair[0].isBlank() && !pair[1].isBlank()
                    && result.putIfAbsent(pair[0], pair[1]) == null, "VM 네트워크 필드 형식이 달라요.");
        }
        return result;
    }

    private static String hash(String identity) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(identity.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @FunctionalInterface
    private interface OperationAction {
        void run(Operation operation, Guest guest, Node source, Node target);
    }
}
