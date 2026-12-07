package kr.ac.pusan.pickle.vm.usage;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import kr.ac.pusan.pickle.proxmox.ProxmoxClient;
import kr.ac.pusan.pickle.proxmox.dto.ClusterResource;
import org.jobrunr.jobs.annotations.Job;
import org.jobrunr.jobs.annotations.Recurring;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Keeps the usage history of running VMs for reports.
 *
 * <p>Every five minutes it reads {@code /cluster/resources} once per hypervisor
 * API host and stores one sample per running guest. Every hour it recomputes
 * the daily totals of yesterday and today (Korean time) from the samples and
 * drops samples older than {@link #SAMPLE_RETENTION}. Daily rows are kept.
 *
 * <p>A host that cannot be read is skipped for that round: a missing sample is
 * a gap, never a zero. Network volume is the difference between consecutive
 * cumulative counters; a counter that went down means the guest restarted, and
 * the new counter is counted from zero.
 */
@Component
public class VmUsageHistoryJob {

    static final Duration SAMPLE_RETENTION = Duration.ofDays(30);
    static final ZoneId KOREA = ZoneId.of("Asia/Seoul");

    private static final Logger log = LoggerFactory.getLogger(VmUsageHistoryJob.class);

    private final JdbcTemplate jdbc;
    private final ProxmoxClient proxmox;
    private final Clock clock;

    public VmUsageHistoryJob(JdbcTemplate jdbc, ProxmoxClient proxmox, Clock clock) {
        this.jdbc = jdbc;
        this.proxmox = proxmox;
        this.clock = clock;
    }

    @Recurring(id = "vm-usage-sample", interval = "PT5M")
    @Job(name = "vm-usage-sample", retries = 0)
    public int sample() {
        Instant at = clock.instant().truncatedTo(ChronoUnit.MINUTES);
        Map<String, List<Guest>> byHost = new LinkedHashMap<>();
        jdbc.query("""
                select v.id, v.proxmox_vmid, n.name as node_name, n.api_host
                  from vms v
                  join nodes n on n.id = v.node_id
                 where v.status = 'RUNNING'::vm_status and v.proxmox_vmid is not null and n.api_host is not null
                 order by v.id
                """, rs -> {
            byHost.computeIfAbsent(rs.getString("api_host"), host -> new ArrayList<>())
                    .add(new Guest(rs.getLong("id"), rs.getString("node_name") + "/" + rs.getInt("proxmox_vmid")));
        });
        int stored = 0;
        for (Map.Entry<String, List<Guest>> host : byHost.entrySet()) {
            Map<String, ClusterResource> resources = read(host.getKey());
            if (resources == null) {
                continue;
            }
            for (Guest guest : host.getValue()) {
                ClusterResource resource = resources.get(guest.key());
                if (resource == null || !"running".equals(resource.status()) || resource.cpu() == null) {
                    continue;
                }
                stored += jdbc.update("""
                        insert into vm_usage_samples(vm_id, sampled_at, cpu_percent, memory_percent, netin_total, netout_total)
                        values (?, ?, ?, ?, ?, ?) on conflict do nothing
                        """, guest.id(), Timestamp.from(at), percent(resource.cpu() * 100),
                        memoryPercent(resource), nonNegative(resource.netin()), nonNegative(resource.netout()));
            }
        }
        return stored;
    }

    @Recurring(id = "vm-usage-rollup", cron = "7 * * * *", zoneId = "Asia/Seoul")
    @Job(name = "vm-usage-rollup", retries = 1)
    public void rollup() {
        Instant now = clock.instant();
        LocalDate today = now.atZone(KOREA).toLocalDate();
        rollup(today.minusDays(1), today);
        jdbc.update("delete from vm_usage_samples where sampled_at < ?", Timestamp.from(now.minus(SAMPLE_RETENTION)));
    }

    /** Recomputes the daily rows of {@code from}..{@code to} (inclusive) from the samples. */
    public void rollup(LocalDate from, LocalDate to) {
        Instant start = from.atStartOfDay(KOREA).toInstant();
        Instant end = to.plusDays(1).atStartOfDay(KOREA).toInstant();
        // One earlier sample per VM so the first network difference of the day has a base.
        Instant look = start.minus(Duration.ofHours(1));
        jdbc.update("""
                with s as (
                    select vm_id, sampled_at, cpu_percent, memory_percent, netin_total, netout_total,
                           (sampled_at at time zone 'Asia/Seoul')::date as day,
                           netin_total - lag(netin_total) over w as netin_delta,
                           netout_total - lag(netout_total) over w as netout_delta
                      from vm_usage_samples
                     where sampled_at >= ? and sampled_at < ?
                    window w as (partition by vm_id order by sampled_at)
                )
                insert into vm_usage_daily(vm_id, day, samples, cpu_avg, cpu_p95, cpu_max, memory_avg, memory_max,
                                           netin_bytes, netout_bytes, updated_at)
                select vm_id, day, count(*), avg(cpu_percent),
                       percentile_cont(0.95) within group (order by cpu_percent), max(cpu_percent),
                       avg(memory_percent), max(memory_percent),
                       coalesce(sum(case when netin_delta is null then 0
                                         when netin_delta < 0 then netin_total else netin_delta end), 0),
                       coalesce(sum(case when netout_delta is null then 0
                                         when netout_delta < 0 then netout_total else netout_delta end), 0),
                       now()
                  from s
                 where sampled_at >= ?
                 group by vm_id, day
                on conflict (vm_id, day) do update set
                    samples = excluded.samples, cpu_avg = excluded.cpu_avg, cpu_p95 = excluded.cpu_p95,
                    cpu_max = excluded.cpu_max, memory_avg = excluded.memory_avg, memory_max = excluded.memory_max,
                    netin_bytes = excluded.netin_bytes, netout_bytes = excluded.netout_bytes,
                    updated_at = excluded.updated_at
                """, Timestamp.from(look), Timestamp.from(end), Timestamp.from(start));
    }

    private @Nullable Map<String, ClusterResource> read(String apiHost) {
        try {
            List<ClusterResource> answer = proxmox.clusterVmResourcesForLiveView(apiHost);
            Map<String, ClusterResource> resources = new HashMap<>();
            for (ClusterResource resource : answer == null ? List.<ClusterResource>of() : answer) {
                if (resource.vmid() != null && "qemu".equals(resource.type())) {
                    resources.put(resource.node() + "/" + resource.vmid(), resource);
                }
            }
            return resources;
        } catch (RuntimeException e) {
            log.warn("VM usage sample skipped for {}: {}", apiHost, e.toString());
            return null;
        }
    }

    private static @Nullable Double memoryPercent(ClusterResource resource) {
        if (resource.mem() == null || resource.maxmem() == null || resource.maxmem() <= 0) {
            return null;
        }
        return percent(resource.mem() * 100.0 / resource.maxmem());
    }

    private static double percent(double value) {
        return Math.round(Math.min(100, Math.max(0, value)) * 10) / 10.0;
    }

    private static @Nullable Long nonNegative(@Nullable Long value) {
        return value == null || value < 0 ? null : value;
    }

    private record Guest(long id, String key) {
    }
}
