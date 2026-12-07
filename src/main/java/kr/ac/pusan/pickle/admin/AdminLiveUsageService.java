package kr.ac.pusan.pickle.admin;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import kr.ac.pusan.pickle.admin.dto.AdminLiveRequestsResponse;
import kr.ac.pusan.pickle.admin.dto.AdminLiveRequestsResponse.LiveRequest;
import kr.ac.pusan.pickle.admin.dto.AdminLiveUsageResponse;
import kr.ac.pusan.pickle.admin.dto.AdminLiveUsageResponse.LiveGateway;
import kr.ac.pusan.pickle.admin.dto.AdminLiveUsageResponse.LiveLlm;
import kr.ac.pusan.pickle.admin.dto.AdminLiveUsageResponse.LiveLlmConsumer;
import kr.ac.pusan.pickle.admin.dto.AdminLiveUsageResponse.LiveLlmMinute;
import kr.ac.pusan.pickle.admin.dto.AdminLiveUsageResponse.LiveLlmWindow;
import kr.ac.pusan.pickle.admin.dto.AdminLiveUsageResponse.LiveVm;
import kr.ac.pusan.pickle.admin.dto.AdminLiveUsageResponse.LiveVms;
import kr.ac.pusan.pickle.common.error.ApiException;
import kr.ac.pusan.pickle.common.error.ErrorCodes;
import kr.ac.pusan.pickle.orgs.Org;
import kr.ac.pusan.pickle.orgs.OrgRepository;
import kr.ac.pusan.pickle.orgs.OrgScope;
import kr.ac.pusan.pickle.proxmox.ProxmoxClient;
import kr.ac.pusan.pickle.proxmox.RrdTimeframe;
import kr.ac.pusan.pickle.proxmox.dto.ClusterResource;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.security.institution.InstitutionResourceQueries;
import kr.ac.pusan.pickle.vm.Vm;
import kr.ac.pusan.pickle.vm.VmMetricsService;
import kr.ac.pusan.pickle.vm.VmRepository;
import kr.ac.pusan.pickle.vm.dto.VmMetricsResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Live view for administrators: the last hour of finished LLM requests and the
 * current CPU and memory use of running VMs.
 *
 * <p>LLM rows come straight from {@code llm_usage_events}, not the five-minute
 * daily rollup, and follow the same key scope as the LLM usage page
 * ({@link InstitutionLlmQueryAccess}). A request appears when it finishes.
 * VMs follow the VM metadata read sources; their live numbers come from one
 * {@code /cluster/resources} call per hypervisor API host, cached for a few
 * seconds so many open pages cost one call.
 *
 * <p>Deliberately not {@code @Transactional}: the hypervisor read can wait for
 * its timeout, and a pooled connection must not be held across it. Each
 * database read runs on its own.
 */
@Service
public class AdminLiveUsageService {

    static final List<Integer> WINDOWS = List.of(5, 15, 60);
    static final int CONSUMER_MINUTES = 15;
    static final int TOP_LIMIT = 10;
    static final double BUSY_CPU_PERCENT = 80;
    static final double IDLE_CPU_PERCENT = 2;
    static final double IDLE_MIN_HOURS = 24;
    /** Six five-minute samples: at least half an hour before the hour average decides. */
    static final int BUSY_MIN_SAMPLES = 6;
    static final long GATEWAY_FRESH_SECONDS = 30;
    static final Duration RESOURCE_CACHE = Duration.ofSeconds(10);
    static final int REQUEST_LIMIT = 30;

    private static final Logger log = LoggerFactory.getLogger(AdminLiveUsageService.class);

    private final JdbcTemplate jdbc;
    private final OrgRepository orgRepository;
    private final InstitutionLlmQueryAccess llmQueries;
    private final InstitutionResourceQueries resourceQueries;
    private final ProxmoxClient proxmox;
    private final VmMetricsService vmMetrics;
    private final VmRepository vmRepository;
    private final Clock clock;
    private final Map<String, CachedResources> resourceCache = new ConcurrentHashMap<>();

    public AdminLiveUsageService(JdbcTemplate jdbc, OrgRepository orgRepository,
            InstitutionLlmQueryAccess llmQueries, InstitutionResourceQueries resourceQueries,
            ProxmoxClient proxmox, VmMetricsService vmMetrics, VmRepository vmRepository, Clock clock) {
        this.jdbc = jdbc;
        this.orgRepository = orgRepository;
        this.llmQueries = llmQueries;
        this.resourceQueries = resourceQueries;
        this.proxmox = proxmox;
        this.vmMetrics = vmMetrics;
        this.vmRepository = vmRepository;
        this.clock = clock;
    }

    public AdminLiveUsageResponse get(AuthenticatedUser actor, @Nullable UUID orgId) {
        OrgScope orgs = scope(actor, orgId);
        Instant now = clock.instant();
        return new AdminLiveUsageResponse(now, llm(actor, orgs, now), vms(actor, orgs, now));
    }

    /**
     * The last hour of one VM's usage, for the live view's detail panel. The VM
     * must be in the caller's VM read scope and the chosen org, the same rows
     * the live view lists. The series comes from the hypervisor as in
     * {@link VmMetricsService}, so a hypervisor outage answers 503.
     */
    public VmMetricsResponse vmMetrics(AuthenticatedUser actor, UUID vmId, @Nullable UUID orgId) {
        OrgScope orgs = scope(actor, orgId);
        List<Long> readable = resourceQueries.vmMetadata(actor);
        if (readable.isEmpty()) {
            throw vmNotFound();
        }
        List<Object> args = new ArrayList<>();
        args.add(vmId);
        args.add(longArray(readable));
        StringBuilder sql = new StringBuilder("""
                select v.id from vms v
                 where v.public_id = ? and v.status <> 'DELETED'::vm_status and v.id = any(?::bigint[])
                """);
        if (!orgs.isUnrestricted()) {
            sql.append(" and ").append(orgs.guard("v.org_id"));
            args.add(orgs.arrayParam());
            args.add(orgs.arrayParam());
        }
        List<Long> ids = jdbc.queryForList(sql.toString(), Long.class, args.toArray());
        if (ids.isEmpty()) {
            throw vmNotFound();
        }
        Vm vm = vmRepository.findById(ids.getFirst()).orElseThrow(AdminLiveUsageService::vmNotFound);
        return vmMetrics.read(vm, RrdTimeframe.HOUR);
    }

    /**
     * One person's finished requests in one workspace over the last hour, newest
     * first. A null user means keys with no owner, the same grouping as the top
     * consumers list. Keys follow the LLM usage page scope.
     */
    public AdminLiveRequestsResponse requests(AuthenticatedUser actor, UUID workspaceId, @Nullable UUID userId,
            @Nullable UUID orgId) {
        OrgScope orgs = scope(actor, orgId);
        Instant now = clock.instant();
        List<Object> args = new ArrayList<>();
        StringBuilder keyWhere = new StringBuilder(" where (").append(llmQueries.observationKeyRows(actor))
                .append(") and k.workspace_id = (select w.id from workspaces w where w.public_id = ?)");
        args.add(workspaceId);
        if (!orgs.isUnrestricted()) {
            keyWhere.append(" and ").append(orgs.guard("k.org_id"));
            args.add(orgs.arrayParam());
            args.add(orgs.arrayParam());
        }
        if (userId == null) {
            keyWhere.append(" and ko.user_id is null");
        } else {
            keyWhere.append(" and ko.user_id = (select u.id from users u where u.public_id = ?)");
            args.add(userId);
        }
        args.add(Timestamp.from(now.minus(Duration.ofMinutes(WINDOWS.getLast()))));
        args.add(Timestamp.from(now));
        args.add(REQUEST_LIMIT);
        List<LiveRequest> requests = jdbc.query("""
                with key_owner as (
                    select g.resource_id as key_id, min(g.user_id) as user_id
                      from resource_access_grants g
                     where g.resource_type = 'LLM_API_KEY'::resource_type
                       and g.role = 'OWNER'::resource_role and g.user_id is not null
                     group by g.resource_id
                ), scoped_keys as (
                    select k.id, k.name from llm_api_keys k
                      left join key_owner ko on ko.key_id = k.id
                """ + keyWhere + """
                )
                select e.requested_at, sk.name as key_name, e.public_model_name, e.status, e.error_type,
                       e.input_tokens, e.output_tokens, e.latency_ms
                  from llm_usage_events e
                  join scoped_keys sk on sk.id = e.key_id
                 where e.requested_at > ? and e.requested_at <= ?
                 order by e.requested_at desc, e.id desc
                 limit ?
                """, (rs, rowNum) -> new LiveRequest(rs.getTimestamp("requested_at").toInstant(),
                        rs.getString("key_name"), rs.getString("public_model_name"), rs.getString("status"),
                        rs.getString("error_type"), rs.getLong("input_tokens"), rs.getLong("output_tokens"),
                        rs.getLong("latency_ms")),
                args.toArray());
        return new AdminLiveRequestsResponse(now, List.copyOf(requests));
    }

    private OrgScope scope(AuthenticatedUser actor, @Nullable UUID orgId) {
        if (!llmQueries.observationReader(actor)) {
            throw new ApiException(HttpStatus.FORBIDDEN, ErrorCodes.ACCESS_DENIED,
                    "접근 권한이 없어요", "기관 LLM 관측 업무 권한이 필요해요.");
        }
        Long requested = orgId == null ? null : orgRepository.findByPublicId(orgId).map(Org::getId).orElse(null);
        return llmQueries.queryScope(actor, orgId, requested);
    }

    private static ApiException vmNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, ErrorCodes.RESOURCE_NOT_FOUND,
                "리소스를 찾을 수 없어요", "조회 범위에 있는 VM이 아니에요.");
    }

    // ---------------------------------------------------------------- LLM

    private LiveLlm llm(AuthenticatedUser actor, OrgScope orgs, Instant now) {
        Instant from = now.minus(Duration.ofMinutes(WINDOWS.getLast()));
        StringBuilder keyWhere = new StringBuilder(" where (").append(llmQueries.observationKeyRows(actor))
                .append(")");
        List<Object> keyArgs = new ArrayList<>();
        if (!orgs.isUnrestricted()) {
            keyWhere.append(" and ").append(orgs.guard("k.org_id"));
            keyArgs.add(orgs.arrayParam());
            keyArgs.add(orgs.arrayParam());
        }
        String recent = """
                with scoped_keys as (
                    select k.id, k.workspace_id from llm_api_keys k
                """ + keyWhere + """
                ), recent as (
                    select e.key_id, e.requested_at, e.status, e.input_tokens, e.output_tokens, e.latency_ms
                      from llm_usage_events e
                      join scoped_keys sk on sk.id = e.key_id
                     where e.requested_at > ? and e.requested_at <= ?
                )
                """;

        List<LiveLlmWindow> windows = jdbc.query(recent + """
                select w.minutes,
                       count(r.key_id) as requests,
                       count(r.key_id) filter (where r.status = 'OK') as succeeded,
                       count(r.key_id) filter (where r.status = 'RATE_LIMITED') as rate_limited,
                       count(r.key_id) filter (where r.status not in ('OK', 'RATE_LIMITED')) as failed,
                       coalesce(sum(r.input_tokens), 0) as input_tokens,
                       coalesce(sum(r.output_tokens), 0) as output_tokens,
                       count(distinct r.key_id) as active_keys,
                       round(avg(r.latency_ms) filter (where r.status = 'OK')) as avg_latency
                  from (values (5), (15), (60)) as w(minutes)
                  left join recent r on r.requested_at > ?::timestamptz - make_interval(mins => w.minutes)
                 group by w.minutes
                 order by w.minutes
                """, (rs, rowNum) -> new LiveLlmWindow(rs.getInt("minutes"), rs.getLong("requests"),
                        rs.getLong("succeeded"), rs.getLong("rate_limited"), rs.getLong("failed"),
                        rs.getLong("input_tokens"), rs.getLong("output_tokens"), rs.getLong("active_keys"),
                        nullableLong(rs, "avg_latency")),
                args(keyArgs, from, now, Timestamp.from(now)));

        Instant firstMinute = now.truncatedTo(ChronoUnit.MINUTES).minus(Duration.ofMinutes(WINDOWS.getLast() - 1L));
        Map<Instant, LiveLlmMinute> byMinute = new HashMap<>();
        jdbc.query(recent + """
                select date_trunc('minute', r.requested_at) as minute, count(*) as requests,
                       count(*) filter (where r.status <> 'OK') as problems,
                       coalesce(sum(r.input_tokens + r.output_tokens), 0) as tokens
                  from recent r
                 group by 1
                """, rs -> {
            Instant minute = rs.getTimestamp("minute").toInstant();
            byMinute.put(minute, new LiveLlmMinute(minute, rs.getLong("requests"), rs.getLong("problems"),
                    rs.getLong("tokens")));
        }, args(keyArgs, from, now));
        List<LiveLlmMinute> minutes = new ArrayList<>();
        for (int i = 0; i < WINDOWS.getLast(); i++) {
            Instant minute = firstMinute.plus(Duration.ofMinutes(i));
            minutes.add(byMinute.getOrDefault(minute, new LiveLlmMinute(minute, 0, 0, 0)));
        }

        List<LiveLlmConsumer> consumers = jdbc.query(recent + """
                , key_owner as (
                    select g.resource_id as key_id, min(g.user_id) as user_id
                      from resource_access_grants g
                     where g.resource_type = 'LLM_API_KEY'::resource_type
                       and g.role = 'OWNER'::resource_role and g.user_id is not null
                     group by g.resource_id
                )
                select u.public_id as user_public_id, u.name as user_name,
                       w.public_id as workspace_public_id, w.name as workspace_name,
                       count(*) as requests,
                       coalesce(sum(r.input_tokens + r.output_tokens), 0) as tokens,
                       count(*) filter (where r.status = 'RATE_LIMITED') as rate_limited,
                       count(*) filter (where r.status not in ('OK', 'RATE_LIMITED')) as failed,
                       max(r.requested_at) as last_request_at
                  from recent r
                  join llm_api_keys k on k.id = r.key_id
                  join workspaces w on w.id = k.workspace_id
                  left join key_owner ko on ko.key_id = k.id
                  left join users u on u.id = ko.user_id
                 where r.requested_at > ?
                 group by u.public_id, u.name, w.public_id, w.name
                 order by requests desc, tokens desc, u.name nulls last, w.name
                 limit ?
                """, (rs, rowNum) -> new LiveLlmConsumer(
                        rs.getObject("user_public_id", UUID.class), rs.getString("user_name"),
                        rs.getObject("workspace_public_id", UUID.class), rs.getString("workspace_name"),
                        rs.getLong("requests"), rs.getLong("tokens"), rs.getLong("rate_limited"),
                        rs.getLong("failed"), rs.getTimestamp("last_request_at").toInstant()),
                args(keyArgs, from, now, Timestamp.from(now.minus(Duration.ofMinutes(CONSUMER_MINUTES))),
                        TOP_LIMIT));

        Instant lastRequestAt = jdbc.queryForObject(recent + "select max(r.requested_at) from recent r",
                (rs, rowNum) -> {
                    Timestamp value = rs.getTimestamp(1);
                    return value == null ? null : value.toInstant();
                }, args(keyArgs, from, now));

        return new LiveLlm(List.copyOf(windows), List.copyOf(minutes), List.copyOf(consumers), lastRequestAt,
                gateway(now));
    }

    private @Nullable LiveGateway gateway(Instant now) {
        List<LiveGateway> rows = jdbc.query("""
                select in_flight, max_in_flight, last_contact_at from llm_gateway_state
                 where id and in_flight is not null and last_contact_at is not null
                """, (rs, rowNum) -> new LiveGateway(rs.getInt("in_flight"), nullableInt(rs, "max_in_flight"),
                        rs.getTimestamp("last_contact_at").toInstant()));
        if (rows.isEmpty()) {
            return null;
        }
        LiveGateway gateway = rows.getFirst();
        // An old claim would read as a live number.
        return gateway.reportedAt().isBefore(now.minusSeconds(GATEWAY_FRESH_SECONDS)) ? null : gateway;
    }

    // ---------------------------------------------------------------- VMs

    private LiveVms vms(AuthenticatedUser actor, OrgScope orgs, Instant now) {
        List<VmRow> rows = vmRows(actor, orgs);
        List<VmRow> running = rows.stream().filter(VmRow::running).toList();
        Map<String, Map<String, ClusterResource>> byHost = new LinkedHashMap<>();
        for (VmRow vm : running) {
            if (vm.proxmoxVmid() != null && vm.apiHost() != null) {
                byHost.computeIfAbsent(vm.apiHost(), host -> resources(host, now));
            }
        }
        Map<Long, UsageStats> stats = usageStats(running, now);
        List<LiveVm> live = new ArrayList<>();
        int measured = 0;
        int busy = 0;
        int idle = 0;
        long vcpu = 0;
        long memoryMb = 0;
        for (VmRow vm : running) {
            vcpu += vm.vcpu();
            memoryMb += vm.memoryMb();
            Map<String, ClusterResource> resources = vm.apiHost() == null ? null : byHost.get(vm.apiHost());
            ClusterResource resource = resources == null || vm.proxmoxVmid() == null ? null
                    : resources.get(vm.nodeName() + "/" + vm.proxmoxVmid());
            Double cpu = null;
            Double memory = null;
            Long uptime = null;
            if (resource != null && "running".equals(resource.status())) {
                measured++;
                cpu = resource.cpu() == null ? null : round(resource.cpu() * 100);
                memory = resource.mem() == null || resource.maxmem() == null || resource.maxmem() <= 0 ? null
                        : round(resource.mem() * 100.0 / resource.maxmem());
                uptime = resource.uptime();
            }
            UsageStats usage = stats.getOrDefault(vm.id(), UsageStats.NONE);
            boolean isBusy = usage.samples1h() >= BUSY_MIN_SAMPLES
                    ? usage.cpuAvg1h() != null && usage.cpuAvg1h() >= BUSY_CPU_PERCENT
                    : cpu != null && cpu >= BUSY_CPU_PERCENT;
            boolean isIdle = !isBusy && usage.cpuAvg7d() != null && usage.observedHours7d() >= IDLE_MIN_HOURS
                    && usage.cpuAvg7d() < IDLE_CPU_PERCENT;
            busy += isBusy ? 1 : 0;
            idle += isIdle ? 1 : 0;
            live.add(new LiveVm(vm.publicId(), vm.name(), vm.ownerName(), vm.workspaceName(), vm.vcpu(),
                    vm.memoryMb(), cpu, memory, uptime, usage.cpuAvg1h(), usage.cpuAvg7d(),
                    usage.observedHours7d(), isBusy, isIdle));
        }
        live.sort(Comparator.comparing((LiveVm vm) -> vm.cpuPercent() == null)
                .thenComparing(Comparator.comparing((LiveVm vm) -> vm.cpuPercent() == null ? 0 : vm.cpuPercent())
                        .reversed())
                .thenComparing(LiveVm::name));
        return new LiveVms(rows.size(), running.size(), vcpu, memoryMb, measured, busy, idle,
                measured == running.size(), List.copyOf(live));
    }

    /** Hour and week averages from the stored five-minute samples, keyed by internal VM id. */
    private Map<Long, UsageStats> usageStats(List<VmRow> running, Instant now) {
        if (running.isEmpty()) {
            return Map.of();
        }
        Map<Long, UsageStats> stats = new HashMap<>();
        jdbc.query("""
                select vm_id,
                       avg(cpu_percent) filter (where sampled_at > ?) as cpu_1h,
                       count(*) filter (where sampled_at > ?) as samples_1h,
                       avg(cpu_percent) as cpu_7d,
                       count(*) as samples_7d
                  from vm_usage_samples
                 where vm_id = any(?::bigint[]) and sampled_at > ?
                 group by vm_id
                """, rs -> {
            stats.put(rs.getLong("vm_id"), new UsageStats(roundOrNull(rs, "cpu_1h"), rs.getInt("samples_1h"),
                    roundOrNull(rs, "cpu_7d"), rs.getInt("samples_7d") * 5 / 60.0));
        }, Timestamp.from(now.minus(Duration.ofHours(1))), Timestamp.from(now.minus(Duration.ofHours(1))),
                longArray(running.stream().map(VmRow::id).toList()), Timestamp.from(now.minus(Duration.ofDays(7))));
        return stats;
    }

    private List<VmRow> vmRows(AuthenticatedUser actor, OrgScope orgs) {
        List<Long> readable = resourceQueries.vmMetadata(actor);
        if (readable.isEmpty()) {
            return List.of();
        }
        List<Object> args = new ArrayList<>();
        args.add(longArray(readable));
        StringBuilder where = new StringBuilder("""
                 where v.status <> 'DELETED'::vm_status and v.id = any(?::bigint[])
                """);
        if (!orgs.isUnrestricted()) {
            where.append(" and ").append(orgs.guard("v.org_id"));
            args.add(orgs.arrayParam());
            args.add(orgs.arrayParam());
        }
        return jdbc.query("""
                with vm_owner as (
                    select g.resource_id as vm_id, min(g.user_id) as user_id
                      from resource_access_grants g
                     where g.resource_type = 'VM'::resource_type
                       and g.role = 'OWNER'::resource_role and g.user_id is not null
                     group by g.resource_id
                )
                select v.id, v.public_id, v.name, v.status::text as status, v.vcpu, v.memory_mb, v.proxmox_vmid,
                       n.name as node_name, n.api_host, w.name as workspace_name, u.name as owner_name
                  from vms v
                  join workspaces w on w.id = v.workspace_id
                  left join nodes n on n.id = v.node_id
                  left join vm_owner vo on vo.vm_id = v.id
                  left join users u on u.id = vo.user_id
                """ + where + " order by v.id", (rs, rowNum) -> new VmRow(rs.getLong("id"), rs.getObject("public_id", UUID.class),
                        rs.getString("name"), "RUNNING".equals(rs.getString("status")), rs.getInt("vcpu"),
                        rs.getInt("memory_mb"), nullableInt(rs, "proxmox_vmid"), rs.getString("node_name"),
                        rs.getString("api_host"), rs.getString("workspace_name"), rs.getString("owner_name")),
                args.toArray());
    }

    /** Running guests on one API host, keyed by {@code node/vmid}; null when the host cannot be read. */
    private @Nullable Map<String, ClusterResource> resources(String apiHost, Instant now) {
        CachedResources cached = resourceCache.get(apiHost);
        if (cached != null && cached.readAt().plus(RESOURCE_CACHE).isAfter(now)) {
            return cached.resources();
        }
        Map<String, ClusterResource> resources = null;
        try {
            List<ClusterResource> answer = proxmox.clusterVmResourcesForLiveView(apiHost);
            resources = new HashMap<>();
            for (ClusterResource resource : answer == null ? List.<ClusterResource>of() : answer) {
                if (resource.vmid() != null && "qemu".equals(resource.type())) {
                    resources.put(resource.node() + "/" + resource.vmid(), resource);
                }
            }
        } catch (RuntimeException e) {
            log.warn("live VM resource read failed for {}: {}", apiHost, e.toString());
        }
        resourceCache.put(apiHost, new CachedResources(now, resources));
        return resources;
    }

    /** Drops cached hypervisor answers. Tests use it; production lets entries age out. */
    void forgetResources() {
        resourceCache.clear();
    }

    // ---------------------------------------------------------------- helpers

    private static Object[] args(List<Object> keyArgs, Object... rest) {
        List<Object> all = new ArrayList<>(keyArgs);
        for (int i = 0; i < rest.length; i++) {
            Object value = rest[i];
            all.add(value instanceof Instant instant ? Timestamp.from(instant) : value);
        }
        return all.toArray();
    }

    private static String longArray(List<Long> ids) {
        StringBuilder literal = new StringBuilder("{");
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) {
                literal.append(',');
            }
            literal.append(ids.get(i).longValue());
        }
        return literal.append('}').toString();
    }

    private static double round(double value) {
        return Math.round(value * 10) / 10.0;
    }

    private static @Nullable Double roundOrNull(ResultSet rs, String column) throws SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : round(value);
    }

    private static @Nullable Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static @Nullable Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private record VmRow(long id, UUID publicId, String name, boolean running, int vcpu, int memoryMb,
            @Nullable Integer proxmoxVmid, @Nullable String nodeName, @Nullable String apiHost,
            String workspaceName, @Nullable String ownerName) {
    }

    private record UsageStats(@Nullable Double cpuAvg1h, int samples1h, @Nullable Double cpuAvg7d,
            double observedHours7d) {
        static final UsageStats NONE = new UsageStats(null, 0, null, 0);
    }

    private record CachedResources(Instant readAt, @Nullable Map<String, ClusterResource> resources) {
    }
}
