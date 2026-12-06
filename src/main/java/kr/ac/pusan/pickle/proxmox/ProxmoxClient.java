package kr.ac.pusan.pickle.proxmox;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import kr.ac.pusan.pickle.proxmox.dto.AgentInterface;
import kr.ac.pusan.pickle.proxmox.dto.ClusterResource;
import kr.ac.pusan.pickle.proxmox.dto.NodeRrdSample;
import kr.ac.pusan.pickle.proxmox.dto.NodeStatusInfo;
import kr.ac.pusan.pickle.proxmox.dto.NodeStorageStatus;
import kr.ac.pusan.pickle.proxmox.dto.TaskStatus;
import kr.ac.pusan.pickle.proxmox.dto.VmRrdSample;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Thin client for the Proxmox VE REST API ({@code /api2/json}).
 * The API host is a per-call argument ({@code https://<node>:8006}) because it
 * can differ per node — and tests point it at WireMock.
 *
 * <p>Long operations (clone/resize/power/delete) return a UPID immediately;
 * {@link #awaitTask} polls the task status with jitter until {@code stopped}
 * and maps a non-OK {@code exitstatus} to {@link ProxmoxTaskFailedException}.
 * HTTP errors become {@link ProxmoxApiException} preserving the PVE
 * {@code message} field; the token never appears in exceptions or logs (the
 * logback masking additionally scrubs {@code PVEAPIToken=...}).</p>
 *
 * <p>TLS: when {@code pickle.proxmox.ca-cert-path} is set, only that PEM chain
 * is trusted (pinning). There is deliberately no "skip verification" option.</p>
 */
@Component
public class ProxmoxClient {

    private static final Logger log = LoggerFactory.getLogger(ProxmoxClient.class);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final TypeReference<Envelope<String>> UPID_RESPONSE = new TypeReference<>() {
    };
    private static final TypeReference<Envelope<Object>> VOID_RESPONSE = new TypeReference<>() {
    };
    private static final TypeReference<Envelope<TaskStatus>> TASK_STATUS_RESPONSE = new TypeReference<>() {
    };
    private static final TypeReference<Envelope<Map<String, Object>>> CONFIG_RESPONSE =
            new TypeReference<>() {
            };
    private static final TypeReference<Envelope<List<ClusterResource>>> CLUSTER_RESOURCES_RESPONSE =
            new TypeReference<>() {
            };
    private static final TypeReference<Envelope<NodeStatusInfo>> NODE_STATUS_RESPONSE = new TypeReference<>() {
    };
    private static final TypeReference<Envelope<List<VmRrdSample>>> VM_RRD_RESPONSE =
            new TypeReference<>() {
            };
    private static final TypeReference<Envelope<List<NodeRrdSample>>> NODE_RRD_RESPONSE =
            new TypeReference<>() {
            };
    private static final TypeReference<Envelope<List<NodeStorageStatus>>> NODE_STORAGE_RESPONSE =
            new TypeReference<>() {
            };
    private static final TypeReference<Envelope<AgentResult<List<AgentInterface>>>> AGENT_NETIF_RESPONSE =
            new TypeReference<>() {
            };
    private static final TypeReference<Envelope<AgentFileRead>> AGENT_FILE_READ_RESPONSE =
            new TypeReference<>() {
            };

    private final ProxmoxProperties properties;
    private final RestClient restClient;
    private final RestClient placementObservationClient;
    private final VmNodeHandoffFence handoffFence;

    public ProxmoxClient(ProxmoxProperties properties) {
        this(properties, null);
    }

    @Autowired
    public ProxmoxClient(ProxmoxProperties properties, VmNodeHandoffFence handoffFence) {
        this.properties = properties;
        this.handoffFence = handoffFence;
        this.restClient = RestClient.builder()
                .requestFactory(requestFactory(properties))
                .build();
        this.placementObservationClient = RestClient.builder()
                .requestFactory(requestFactory(properties, Duration.ofSeconds(1), Duration.ofSeconds(2)))
                .build();
    }

    // --- inventory -----------------------------------------------------------

    /** {@code GET /cluster/resources[?type=]} — {@code type} nullable (e.g. "vm"). */
    public List<ClusterResource> clusterResources(String apiHost, String type) {
        UriComponentsBuilder builder = baseBuilder(apiHost).pathSegment("cluster", "resources");
        if (type != null && !type.isBlank()) {
            builder.queryParam("type", type);
        }
        return call(HttpMethod.GET, builder.build().encode().toUri(), null, CLUSTER_RESOURCES_RESPONSE);
    }

    /**
     * {@code GET /cluster/resources?type=vm} with the short interactive timeouts.
     * The admin live view polls this; a stalled hypervisor must not hold the page.
     */
    public List<ClusterResource> clusterVmResourcesForLiveView(String apiHost) {
        URI uri = baseBuilder(apiHost).pathSegment("cluster", "resources").queryParam("type", "vm")
                .build().encode().toUri();
        return call(placementObservationClient, HttpMethod.GET, uri, null, CLUSTER_RESOURCES_RESPONSE);
    }

    /** {@code GET /nodes/{n}/status} — live CPU/memory numbers for the admin dashboard. */
    public NodeStatusInfo nodeStatus(String apiHost, String node) {
        return call(HttpMethod.GET, uri(apiHost, "nodes", node, "status"), null, NODE_STATUS_RESPONSE);
    }

    /** A short, read-only status request for an interactive placement observation. */
    public NodeStatusInfo nodeStatusForPlacementPreview(String apiHost, String node) {
        return call(placementObservationClient, HttpMethod.GET, uri(apiHost, "nodes", node, "status"), null,
                NODE_STATUS_RESPONSE);
    }

    /** {@code GET /nodes/{n}/storage} — pool capacity/usage (needs Datastore.Audit). */
    public List<NodeStorageStatus> nodeStorage(String apiHost, String node) {
        List<NodeStorageStatus> data = call(HttpMethod.GET,
                uri(apiHost, "nodes", node, "storage"), null, NODE_STORAGE_RESPONSE);
        return data != null ? data : List.of();
    }

    // --- RRD time series ------------------------------------------------------

    /** {@code GET /nodes/{n}/qemu/{id}/rrddata?timeframe=&cf=AVERAGE}. */
    public List<VmRrdSample> vmRrdData(String apiHost, String node, int vmid,
            RrdTimeframe timeframe) {
        URI uri = baseBuilder(apiHost)
                .pathSegment("nodes", node, "qemu", String.valueOf(vmid), "rrddata")
                .queryParam("timeframe", timeframe.queryValue())
                .queryParam("cf", "AVERAGE")
                .build().encode().toUri();
        List<VmRrdSample> data = call(HttpMethod.GET, uri, null, VM_RRD_RESPONSE);
        return data != null ? data : List.of();
    }

    /** {@code GET /nodes/{n}/rrddata?timeframe=&cf=AVERAGE}. */
    public List<NodeRrdSample> nodeRrdData(String apiHost, String node, RrdTimeframe timeframe) {
        URI uri = baseBuilder(apiHost)
                .pathSegment("nodes", node, "rrddata")
                .queryParam("timeframe", timeframe.queryValue())
                .queryParam("cf", "AVERAGE")
                .build().encode().toUri();
        List<NodeRrdSample> data = call(HttpMethod.GET, uri, null, NODE_RRD_RESPONSE);
        return data != null ? data : List.of();
    }

    // --- VM lifecycle (async: return UPID) -----------------------------------

    /** {@code POST /nodes/{n}/qemu/{tmpl}/clone} — always a full clone. */
    public String clone(String apiHost, String node, int templateVmid, int newVmid, String name) {
        Map<String, String> form = Map.of(
                "newid", String.valueOf(newVmid),
                "name", name,
                "full", "1");
        return call(HttpMethod.POST,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(templateVmid), "clone"),
                form, UPID_RESPONSE);
    }

    /**
     * {@code PUT /nodes/{n}/qemu/{id}/config} (form-urlencoded; synchronous —
     * {@code data} is null). Params: cores, memory, ciuser,
     * cipassword, ipconfig0, nameserver, onboot…
     */
    public void config(String apiHost, String node, int vmid, Map<String, String> params) {
        call(HttpMethod.PUT, uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "config"),
                params, VOID_RESPONSE);
    }

    /**
     * Sets or clears the PVE native {@code protection} flag on the VM config
     * (synchronous, form-urlencoded — mirrors {@link #config}). A protected VM
     * refuses destroy/disk-remove at the hypervisor level, backing the
     * {@code deletion_protection} VM setting.
     */
    public void setProtection(String apiHost, String node, int vmid, boolean protect) {
        config(apiHost, node, vmid, Map.of("protection", protect ? "1" : "0"));
    }

    /**
     * {@code GET /nodes/{n}/qemu/{id}/config} → the live PVE {@code protection}
     * flag (absent/0 = false). Used by the reconciler to detect out-of-band
     * {@code qm set --protection} divergence from the {@code deletion_protection}
     * VM setting.
     */
    public boolean isProtected(String apiHost, String node, int vmid) {
        Map<String, Object> config = call(HttpMethod.GET,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "config"), null,
                CONFIG_RESPONSE);
        return config != null && truthyFlag(config.get("protection"));
    }

    /** Reads applied configuration rather than the merged pending configuration. */
    public Map<String, Object> currentVmConfig(String apiHost, String node, int vmid) {
        return call(HttpMethod.GET, baseBuilder(apiHost).pathSegment("nodes", node, "qemu", String.valueOf(vmid), "config")
                .queryParam("current", "1").build().encode().toUri(), null, CONFIG_RESPONSE);
    }

    /** Each row distinguishes its applied value from any pending change. */
    public List<Map<String, Object>> pendingVmConfig(String apiHost, String node, int vmid) {
        return call(HttpMethod.GET, uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "pending"), null,
                new TypeReference<Envelope<List<Map<String, Object>>>>() {});
    }

    /** Current runtime state is separate from task completion and desired configuration. */
    public Map<String, Object> currentVmStatus(String apiHost, String node, int vmid) {
        return call(HttpMethod.GET, uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "status", "current"), null,
                CONFIG_RESPONSE);
    }

    /** Current cluster HA registrations; recovery refuses any owner for either guest. */
    public List<Map<String, Object>> clusterHaResources(String apiHost) {
        return call(HttpMethod.GET, uri(apiHost, "cluster", "ha", "resources"), null,
                new TypeReference<Envelope<List<Map<String, Object>>>>() {});
    }

    /** Recovery refuses an active task on either guest's node. */
    public List<Map<String, Object>> activeNodeTasks(String apiHost, String node) {
        return call(HttpMethod.GET, baseBuilder(apiHost).pathSegment("nodes", node, "tasks")
                .queryParam("source", "active").queryParam("limit", 500)
                .build().encode().toUri(), null,
                new TypeReference<Envelope<List<Map<String, Object>>>>() {});
    }

    /** Exact VM migration history, used only to help resolve an unrecorded dispatch. */
    public List<Map<String, Object>> vmMigrationTaskHistory(String apiHost, String node, int vmid, long since) {
        URI uri = baseBuilder(apiHost).pathSegment("nodes", node, "tasks")
                .queryParam("source", "all").queryParam("vmid", vmid)
                .queryParam("typefilter", "qmigrate").queryParam("since", since)
                .queryParam("limit", 100).build().encode().toUri();
        List<Map<String, Object>> data = call(HttpMethod.GET, uri, null,
                new TypeReference<Envelope<List<Map<String, Object>>>>() {});
        if (data == null) {
            throw new ProxmoxApiException("Proxmox returned no migration task history", null);
        }
        return data;
    }

    /** Exact node storage inventory for one VM. */
    public List<Map<String, Object>> vmStorageContents(String apiHost, String node, String storage, int vmid) {
        URI uri = baseBuilder(apiHost).pathSegment("nodes", node, "storage", storage, "content")
                .queryParam("vmid", vmid).build().encode().toUri();
        List<Map<String, Object>> data = call(HttpMethod.GET, uri, null,
                new TypeReference<Envelope<List<Map<String, Object>>>>() {});
        if (data == null) {
            throw new ProxmoxApiException("Proxmox returned no VM disk inventory", null);
        }
        return data;
    }

    /** An active, non-shared LVM-thin store exposes raw block volumes only. */
    public boolean isLocalLvmThinStorage(String apiHost, String node, String storage) {
        var status = call(HttpMethod.GET, uri(apiHost, "nodes", node, "storage", storage, "status"), null, CONFIG_RESPONSE);
        return status != null && "lvmthin".equals(status.get("type")) && truthyFlag(status.get("active"))
                && truthyFlag(status.get("enabled")) && String.valueOf(status.get("shared")).matches("0|false");
    }

    /** Reads desired PVE firewall configuration; this is not a kernel enforcement acknowledgment. */
    public Map<String, Object> vmFirewallOptions(String apiHost, String node, int vmid) {
        return call(HttpMethod.GET,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "firewall", "options"),
                null, CONFIG_RESPONSE);
    }

    public List<Map<String, Object>> vmFirewallRules(String apiHost, String node, int vmid) {
        List<Map<String, Object>> rules = call(HttpMethod.GET,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "firewall", "rules"),
                null, new TypeReference<Envelope<List<Map<String, Object>>>>() {});
        return rules == null ? List.of() : rules;
    }

    /** Cluster-global immutable barrier metadata; reads require Sys.Audit. */
    public Map<String, Object> clusterFirewallOptions(String apiHost) {
        return call(HttpMethod.GET, uri(apiHost, "cluster", "firewall", "options"), null,
                CONFIG_RESPONSE);
    }

    /** Node backend selection; VM policy supports the legacy PVE firewall backend only. */
    public Map<String, Object> nodeFirewallOptions(String apiHost, String node) {
        return call(HttpMethod.GET, uri(apiHost, "nodes", node, "firewall", "options"), null,
                CONFIG_RESPONSE);
    }

    /** Cluster-global immutable barrier metadata; reads require Sys.Audit. */
    public List<Map<String, Object>> clusterFirewallGroups(String apiHost) {
        List<Map<String, Object>> groups = call(HttpMethod.GET,
                uri(apiHost, "cluster", "firewall", "groups"), null,
                new TypeReference<Envelope<List<Map<String, Object>>>>() {});
        return groups == null ? List.of() : groups;
    }

    /** Rules of one operator-owned cluster security group. No mutation method is exposed. */
    public List<Map<String, Object>> clusterFirewallGroupRules(String apiHost, String group) {
        List<Map<String, Object>> rules = call(HttpMethod.GET,
                uri(apiHost, "cluster", "firewall", "groups", group), null,
                new TypeReference<Envelope<List<Map<String, Object>>>>() {});
        return rules == null ? List.of() : rules;
    }

    /** Entries of a VM-scoped IPSet such as ipfilter-net0. */
    public List<Map<String, Object>> vmFirewallIpSet(String apiHost, String node, int vmid,
            String name) {
        List<Map<String, Object>> entries = call(HttpMethod.GET,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "firewall", "ipset", name),
                null, new TypeReference<Envelope<List<Map<String, Object>>>>() {});
        return entries == null ? List.of() : entries;
    }

    public List<Map<String, Object>> vmFirewallIpSets(String apiHost, String node, int vmid) {
        List<Map<String, Object>> sets = call(HttpMethod.GET,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "firewall", "ipset"),
                null, new TypeReference<Envelope<List<Map<String, Object>>>>() {});
        return sets == null ? List.of() : sets;
    }

    public void createVmFirewallIpSet(String apiHost, String node, int vmid,
            String name, String comment) {
        call(HttpMethod.POST,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "firewall", "ipset"),
                Map.of("name", name, "comment", comment), VOID_RESPONSE);
    }

    public void createVmFirewallIpSetEntry(String apiHost, String node, int vmid,
            String name, String cidr, String comment) {
        call(HttpMethod.POST,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "firewall", "ipset", name),
                Map.of("cidr", cidr, "comment", comment), VOID_RESPONSE);
    }

    public void setVmFirewallOptions(String apiHost, String node, int vmid,
            Map<String, String> options, String digest) {
        call(HttpMethod.PUT,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "firewall", "options"),
                withDigest(options, digest), VOID_RESPONSE);
    }

    /** PVE inserts a created rule at the front; callers must not assume append order. */
    public void createVmFirewallRule(String apiHost, String node, int vmid, Map<String, String> rule) {
        call(HttpMethod.POST,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "firewall", "rules"),
                rule, VOID_RESPONSE);
    }

    public void updateVmFirewallRule(String apiHost, String node, int vmid, int position,
            Map<String, String> rule, String digest) {
        requireRulePosition(position);
        call(HttpMethod.PUT, uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid),
                "firewall", "rules", String.valueOf(position)), withDigest(rule, digest), VOID_RESPONSE);
    }

    public void deleteVmFirewallRule(String apiHost, String node, int vmid, int position, String digest) {
        requireRulePosition(position);
        requireFirewallDigest(digest);
        URI target = baseBuilder(apiHost).pathSegment("nodes", node, "qemu", String.valueOf(vmid),
                "firewall", "rules", String.valueOf(position)).queryParam("digest", digest)
                .build().encode().toUri();
        call(HttpMethod.DELETE, target, null, VOID_RESPONSE);
    }

    private static Map<String, String> withDigest(Map<String, String> fields, String digest) {
        requireFirewallDigest(digest);
        Map<String, String> guarded = new java.util.LinkedHashMap<>(fields);
        guarded.put("digest", digest);
        return guarded;
    }

    private static void requireFirewallDigest(String digest) {
        if (isBlank(digest)) {
            throw new IllegalArgumentException("방화벽 설정을 다시 조회한 뒤 변경해 주세요.");
        }
    }

    private static void requireRulePosition(int position) {
        if (position < 0) {
            throw new IllegalArgumentException("방화벽 규칙 위치가 올바르지 않아요.");
        }
    }

    /** PVE renders boolean flags as 0/1 int or string across versions. */
    private static boolean truthyFlag(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        if (value instanceof String s) {
            return "1".equals(s) || "true".equalsIgnoreCase(s);
        }
        return false;
    }

    /** {@code PUT /nodes/{n}/qemu/{id}/resize} — e.g. disk "scsi0", size "20G". */
    public String resize(String apiHost, String node, int vmid, String disk, String size) {
        return call(HttpMethod.PUT, uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "resize"),
                Map.of("disk", disk, "size", size), UPID_RESPONSE);
    }

    public String start(String apiHost, String node, int vmid) {
        return power(apiHost, node, vmid, "start", null);
    }

    /** Graceful shutdown with PVE's default guest timeout. */
    public String shutdown(String apiHost, String node, int vmid) {
        return power(apiHost, node, vmid, "shutdown", null);
    }

    /** Graceful shutdown, giving the guest {@code timeoutSeconds} to power down. */
    public String shutdown(String apiHost, String node, int vmid, int timeoutSeconds) {
        return power(apiHost, node, vmid, "shutdown", Map.of("timeout", String.valueOf(timeoutSeconds)));
    }

    public String stop(String apiHost, String node, int vmid) {
        return power(apiHost, node, vmid, "stop", null);
    }

    public String reboot(String apiHost, String node, int vmid) {
        return power(apiHost, node, vmid, "reboot", null);
    }

    /**
     * {@code DELETE /nodes/{n}/qemu/{id}?purge=1&destroy-unreferenced-disks=1}:
     * also drop the VM from backup/HA configs and destroy stray disks so a
     * deleted user VM leaves nothing behind.
     */
    public String delete(String apiHost, String node, int vmid) {
        URI uri = baseBuilder(apiHost)
                .pathSegment("nodes", node, "qemu", String.valueOf(vmid))
                .queryParam("purge", "1")
                .queryParam("destroy-unreferenced-disks", "1")
                .build().encode().toUri();
        return call(HttpMethod.DELETE, uri, null, UPID_RESPONSE);
    }

    // --- Task polling ---------------------------------------------------------

    /** {@code GET /nodes/{n}/tasks/{upid}/status} — single poll. */
    public TaskStatus taskStatus(String apiHost, String node, String upid) {
        return call(HttpMethod.GET, uri(apiHost, "nodes", node, "tasks", upid, "status"),
                null, TASK_STATUS_RESPONSE);
    }

    /** {@link #awaitTask(String, String, String, Duration)} with the configured default timeout. */
    public TaskStatus awaitTask(String apiHost, String node, String upid) {
        return awaitTask(apiHost, node, upid, properties.taskPollTimeout());
    }

    /**
     * Polls the task until {@code stopped} (interval ±20% jitter so concurrent
     * jobs do not thundering-herd pvedaemon).
     *
     * @throws ProxmoxTaskFailedException when the task stopped with a non-OK exitstatus
     * @throws ProxmoxTimeoutException    when {@code timeout} elapses first
     */
    public TaskStatus awaitTask(String apiHost, String node, String upid, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            TaskStatus status = taskStatus(apiHost, node, upid);
            if (status.isStopped()) {
                if (!status.isOk()) {
                    throw new ProxmoxTaskFailedException(upid, status.exitstatus());
                }
                return status;
            }
            if (System.nanoTime() >= deadline) {
                throw new ProxmoxTimeoutException(
                        "Proxmox task did not finish within " + timeout + ": " + upid);
            }
            sleepWithJitter();
        }
    }

    // --- Guest agent ----------------------------------------------------------

    /**
     * {@code POST /nodes/{n}/qemu/{id}/agent/ping} — true when the guest agent
     * answers (2xx). An HTTP error ("guest agent is not running") is the
     * expected not-ready-yet answer → false; transport failures still throw.
     */
    public boolean agentPing(String apiHost, String node, int vmid) {
        try {
            call(HttpMethod.POST, uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "agent", "ping"),
                    null, VOID_RESPONSE);
            return true;
        } catch (ProxmoxApiException e) {
            if (e.statusCode() > 0) {
                log.debug("proxmox agent ping negative for vmid {}: {}", vmid, e.getMessage());
                return false;
            }
            throw e;
        }
    }

    /**
     * {@code POST /nodes/{n}/qemu/{id}/agent/set-user-password} — sets the
     * guest account's password live (no reboot). Returns true on success; an
     * HTTP error ("guest agent is not running") is the expected agent-unavailable
     * answer → false (caller maps to 409). Transport failures still throw (5xx).
     */
    public boolean agentSetUserPassword(String apiHost, String node, int vmid, String username,
            String password) {
        try {
            call(HttpMethod.POST,
                    uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "agent",
                            "set-user-password"),
                    Map.of("username", username, "password", password), VOID_RESPONSE);
            return true;
        } catch (ProxmoxApiException e) {
            if (e.statusCode() > 0) {
                log.debug("proxmox agent set-user-password negative for vmid {}: {}", vmid,
                        e.getMessage());
                return false;
            }
            throw e;
        }
    }

    /**
     * {@code GET /nodes/{n}/qemu/{id}/agent/file-read?file=<path>} — reads a
     * small guest file via the agent (used to collect the SSH host key). A
     * truncated read (file exceeded the agent's size cap) is an error rather
     * than a silently-clipped value.
     */
    public String agentFileRead(String apiHost, String node, int vmid, String path) {
        URI uri = baseBuilder(apiHost)
                .pathSegment("nodes", node, "qemu", String.valueOf(vmid), "agent", "file-read")
                .queryParam("file", path)
                .build().encode().toUri();
        AgentFileRead result = call(HttpMethod.GET, uri, null, AGENT_FILE_READ_RESPONSE);
        if (result == null || result.content() == null) {
            throw new ProxmoxApiException("agent file-read returned no content for " + path, null);
        }
        if (result.isTruncated()) {
            throw new ProxmoxApiException("agent file-read truncated for " + path, null);
        }
        return result.content();
    }

    /** {@code GET /nodes/{n}/qemu/{id}/agent/network-get-interfaces}. */
    public List<AgentInterface> agentNetworkInterfaces(String apiHost, String node, int vmid) {
        AgentResult<List<AgentInterface>> data = call(HttpMethod.GET,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "agent", "network-get-interfaces"),
                null, AGENT_NETIF_RESPONSE);
        return data.result() != null ? data.result() : List.of();
    }

    // --- internals --------------------------------------------------------------

    private String power(String apiHost, String node, int vmid, String action, Map<String, String> form) {
        return call(HttpMethod.POST,
                uri(apiHost, "nodes", node, "qemu", String.valueOf(vmid), "status", action),
                form, UPID_RESPONSE);
    }

    /**
     * Executes the request and unwraps the PVE {@code {"data": ...}} envelope.
     * Error responses ({@code {"message": ..., "data": null}}), transport
     * failures and a 200 whose body is not the envelope the caller asked for
     * all surface as {@link ProxmoxApiException} — an HTML error page from
     * something standing in front of pveproxy, or a changed envelope during a
     * PVE upgrade, must not reach a caller as a parser exception it would have
     * to enumerate on top of this one. An unreadable body counts as transient:
     * the same request against a settled host parses.
     */
    private <T> T call(HttpMethod method, URI uri, Map<String, String> form,
            TypeReference<Envelope<T>> responseType) {
        return call(restClient, method, uri, form, responseType);
    }

    private <T> T call(RestClient client, HttpMethod method, URI uri, Map<String, String> form,
            TypeReference<Envelope<T>> responseType) {
        if (handoffFence != null) {
            return handoffFence.dispatch(method, uri, () -> exchange(client, method, uri, form, responseType));
        }
        return exchange(client, method, uri, form, responseType);
    }

    private <T> T exchange(RestClient client, HttpMethod method, URI uri, Map<String, String> form,
            TypeReference<Envelope<T>> responseType) {
        String description = method + " " + uri.getPath();
        log.debug("proxmox {}", description);
        RestClient.RequestBodySpec spec = client.method(method)
                .uri(uri)
                .header(HttpHeaders.AUTHORIZATION, authorizationHeader())
                .accept(MediaType.APPLICATION_JSON);
        if (form != null && !form.isEmpty()) {
            spec = spec.contentType(MediaType.APPLICATION_FORM_URLENCODED).body(encodeForm(form));
        }
        try {
            return spec.exchange((request, response) -> {
                String body;
                try (InputStream in = response.getBody()) {
                    body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                if (response.getStatusCode().isError()) {
                    throw new ProxmoxApiException(response.getStatusCode().value(),
                            extractErrorMessage(body), description);
                }
                try {
                    return JSON.readValue(body, responseType).data();
                } catch (RuntimeException e) {
                    throw new ProxmoxApiException("Proxmox API returned an unreadable body on "
                            + description + ": " + e.getMessage(), e);
                }
            });
        } catch (ResourceAccessException e) {
            // connect/read timeout, connection refused/reset … — no HTTP response.
            throw new ProxmoxApiException("Proxmox API transport failure on " + description
                    + ": " + e.getMessage(), e);
        }
    }

    private String authorizationHeader() {
        if (isBlank(properties.tokenId()) || isBlank(properties.tokenSecret())) {
            throw new IllegalStateException("Proxmox API token is not configured: set "
                    + "PICKLE_PROXMOX_TOKEN_ID and PICKLE_PROXMOX_TOKEN_SECRET (pickle.proxmox.*)");
        }
        return "PVEAPIToken=" + properties.tokenId() + "=" + properties.tokenSecret();
    }

    private static String extractErrorMessage(String body) {
        try {
            ErrorBody error = JSON.readValue(body, ErrorBody.class);
            return error.message() != null ? error.message() : body;
        } catch (RuntimeException e) {
            return body; // non-JSON error page (proxy, pveproxy hiccup)
        }
    }

    private void sleepWithJitter() {
        long base = properties.taskPollInterval().toMillis();
        double factor = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        try {
            Thread.sleep(Math.max(1L, (long) (base * factor)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProxmoxTimeoutException("Interrupted while polling Proxmox task", e);
        }
    }

    private static URI uri(String apiHost, String... segments) {
        return baseBuilder(apiHost).pathSegment(segments).build().encode().toUri();
    }

    private static UriComponentsBuilder baseBuilder(String apiHost) {
        return UriComponentsBuilder.fromUriString(apiHost).pathSegment("api2", "json");
    }

    private static String encodeForm(Map<String, String> form) {
        return form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                        + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static org.springframework.http.client.JdkClientHttpRequestFactory requestFactory(
            ProxmoxProperties properties) {
        return requestFactory(properties, properties.connectTimeout(), properties.readTimeout());
    }

    private static org.springframework.http.client.JdkClientHttpRequestFactory requestFactory(
            ProxmoxProperties properties, Duration connectTimeout, Duration readTimeout) {
        java.net.http.HttpClient.Builder builder = java.net.http.HttpClient.newBuilder()
                .connectTimeout(connectTimeout);
        if (!isBlank(properties.caCertPath())) {
            builder.sslContext(pinnedSslContext(properties.caCertPath()));
        }
        var factory = new org.springframework.http.client.JdkClientHttpRequestFactory(builder.build());
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    /**
     * SSLContext trusting only the certificate chain in the given PEM file
     * (the pinned PVE root CA). No verification-bypass
     * variant exists on purpose.
     */
    private static SSLContext pinnedSslContext(String pemPath) {
        try (InputStream in = Files.newInputStream(Path.of(pemPath))) {
            CertificateFactory certificateFactory = CertificateFactory.getInstance("X.509");
            KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null, null);
            int index = 0;
            for (Certificate certificate : certificateFactory.generateCertificates(in)) {
                trustStore.setCertificateEntry("proxmox-ca-" + index++, certificate);
            }
            if (index == 0) {
                throw new IllegalStateException("No certificates found in " + pemPath);
            }
            TrustManagerFactory trustManagerFactory =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagerFactory.init(trustStore);
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, trustManagerFactory.getTrustManagers(), null);
            return sslContext;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException(
                    "Failed to load Proxmox CA certificate from " + pemPath, e);
        }
    }

    /** PVE wraps every response in {@code {"data": ...}}. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Envelope<T>(T data) {
    }

    /** Guest-agent responses nest the payload one level deeper: {@code data.result}. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AgentResult<T>(T result) {
    }

    /**
     * {@code agent/file-read} payload ({@code {"content":..., "truncated":...}}).
     * PVE has returned {@code truncated} as both a boolean and a 0/1 int across
     * versions, so it is read leniently.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AgentFileRead(String content, Object truncated) {
        boolean isTruncated() {
            if (truncated instanceof Boolean b) {
                return b;
            }
            if (truncated instanceof Number n) {
                return n.intValue() != 0;
            }
            return false;
        }
    }

    /** PVE error responses: {@code {"message": "...", "data": null}}. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ErrorBody(String message) {
    }
}
