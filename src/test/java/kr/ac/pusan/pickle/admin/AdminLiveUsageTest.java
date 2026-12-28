package kr.ac.pusan.pickle.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import kr.ac.pusan.pickle.orgs.Org;
import kr.ac.pusan.pickle.orgs.OrgRepository;
import kr.ac.pusan.pickle.proxmox.ProxmoxClient;
import kr.ac.pusan.pickle.proxmox.RrdTimeframe;
import kr.ac.pusan.pickle.proxmox.dto.ClusterResource;
import kr.ac.pusan.pickle.proxmox.dto.VmRrdSample;
import kr.ac.pusan.pickle.security.JwtService;
import kr.ac.pusan.pickle.support.EmbeddedPostgresConfig;
import kr.ac.pusan.pickle.support.SeedFixtures;
import kr.ac.pusan.pickle.user.User;
import kr.ac.pusan.pickle.user.UserRepository;
import kr.ac.pusan.pickle.user.UserRole;
import kr.ac.pusan.pickle.user.UserStatus;
import kr.ac.pusan.pickle.vm.usage.VmUsageHistoryJob;
import kr.ac.pusan.pickle.workspace.Workspace;
import kr.ac.pusan.pickle.workspace.WorkspaceKind;
import kr.ac.pusan.pickle.workspace.WorkspaceRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresConfig.class)
class AdminLiveUsageTest {
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private OrgRepository orgs;
    @Autowired private WorkspaceRepository workspaces;
    @Autowired private JwtService jwt;
    @Autowired private AdminLiveUsageService service;
    @Autowired private VmUsageHistoryJob usageJob;

    @MockitoBean
    private ProxmoxClient proxmoxClient;

    private final Instant now = Instant.now();
    private Org orgA;
    private User admin;
    private User heavy;
    private User light;
    private Workspace course;
    private Workspace otherCourse;
    private String nodeName;
    private int busyVmid;
    private int unseenVmid;
    private UUID busyVm;
    private UUID foreignVm;
    private UUID unseenVm;
    private List<Map<String, Object>> savedGateway;

    @BeforeEach
    void setUp() {
        service.forgetResources();
        savedGateway = jdbc.queryForList("select * from llm_gateway_state");
        String tag = UUID.randomUUID().toString().substring(0, 8);
        orgA = orgs.save(new Org("Live A " + tag, null));
        Org orgB = orgs.save(new Org("Live B " + tag, null));
        admin = user("Live admin", UserRole.ORG_ADMIN, orgA);
        heavy = user("Live heavy", UserRole.USER, null);
        light = user("Live light", UserRole.USER, null);
        course = workspaces.save(new Workspace(WorkspaceKind.COURSE, "Live course " + tag, null));
        otherCourse = workspaces.save(new Workspace(WorkspaceKind.COURSE, "Live foreign " + tag, null));

        long heavyKey = key(orgA, course, heavy);
        long lightKey = key(orgA, course, light);
        long foreignKey = key(orgB, otherCourse, heavy);
        event(heavyKey, 2, "OK", 1000, 200, 1500);
        event(heavyKey, 10, "RATE_LIMITED", 0, 0, 5);
        event(lightKey, 30, "UPSTREAM_ERROR", 50, 0, 60000);
        event(lightKey, 90, "OK", 999, 999, 10);
        event(foreignKey, 1, "OK", 7, 7, 7);

        nodeName = jdbc.queryForObject("select name from nodes order by id limit 1", String.class);
        busyVmid = 900000 + ThreadLocalRandom.current().nextInt(90000);
        unseenVmid = busyVmid + 1;
        busyVm = vm(orgA, course, heavy, "busy-" + tag, "RUNNING", busyVmid);
        unseenVm = vm(orgA, course, light, "unseen-" + tag, "RUNNING", unseenVmid);
        vm(orgA, course, light, "stopped-" + tag, "STOPPED", null);
        foreignVm = vm(orgB, otherCourse, heavy, "foreign-" + tag, "RUNNING", unseenVmid + 1);
    }

    @AfterEach
    void restoreGateway() {
        jdbc.update("delete from llm_gateway_state");
        for (Map<String, Object> row : savedGateway) {
            String columns = String.join(",", row.keySet());
            String marks = String.join(",", java.util.Collections.nCopies(row.size(), "?"));
            jdbc.update("insert into llm_gateway_state(" + columns + ") values (" + marks + ")",
                    row.values().toArray());
        }
    }

    @Test
    void recentRequestsAreCountedPerWindowWithinTheCallersScope() throws Exception {
        live(token(admin), "orgId=" + orgA.getPublicId())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.llm.windows.length()").value(3))
                .andExpect(jsonPath("$.llm.windows[0].minutes").value(5))
                .andExpect(jsonPath("$.llm.windows[0].requests").value(1))
                .andExpect(jsonPath("$.llm.windows[0].avgLatencyMs").value(1500))
                .andExpect(jsonPath("$.llm.windows[1].requests").value(2))
                .andExpect(jsonPath("$.llm.windows[1].rateLimited").value(1))
                .andExpect(jsonPath("$.llm.windows[2].requests").value(3))
                .andExpect(jsonPath("$.llm.windows[2].failed").value(1))
                .andExpect(jsonPath("$.llm.windows[2].succeeded").value(1))
                .andExpect(jsonPath("$.llm.windows[2].inputTokens").value(1050))
                .andExpect(jsonPath("$.llm.windows[2].activeKeys").value(2))
                .andExpect(jsonPath("$.llm.minutes.length()").value(60))
                .andExpect(jsonPath("$.llm.topConsumers.length()").value(1))
                .andExpect(jsonPath("$.llm.topConsumers[0].name").value("Live heavy"))
                .andExpect(jsonPath("$.llm.topConsumers[0].workspaceName").value(course.getName()))
                .andExpect(jsonPath("$.llm.topConsumers[0].requests").value(2))
                .andExpect(jsonPath("$.llm.topConsumers[0].tokens").value(1200))
                .andExpect(jsonPath("$.llm.topConsumers[0].rateLimited").value(1))
                .andExpect(jsonPath("$.llm.lastRequestAt").exists());
    }

    @Test
    void runningVmsCarryLiveUsageAndMissingGuestsMarkTheAnswerIncomplete() throws Exception {
        when(proxmoxClient.clusterVmResourcesForLiveView(anyString())).thenReturn(List.of(
                new ClusterResource(busyVmid, "busy", "running", "qemu", nodeName, 4L * 1024 * 1024 * 1024, 2,
                        32L, null, 0.9, 2L * 1024 * 1024 * 1024, 3600L, null, null)));
        live(token(admin), "")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vms.total").value(3))
                .andExpect(jsonPath("$.vms.running").value(2))
                .andExpect(jsonPath("$.vms.runningVcpu").value(4))
                .andExpect(jsonPath("$.vms.measured").value(1))
                .andExpect(jsonPath("$.vms.busy").value(1))
                .andExpect(jsonPath("$.vms.complete").value(false))
                .andExpect(jsonPath("$.vms.top.length()").value(2))
                .andExpect(jsonPath("$.vms.top[0].ownerName").value("Live heavy"))
                .andExpect(jsonPath("$.vms.top[0].cpuPercent").value(90.0))
                .andExpect(jsonPath("$.vms.top[0].memoryPercent").value(50.0))
                .andExpect(jsonPath("$.vms.top[0].uptimeSeconds").value(3600))
                .andExpect(jsonPath("$.vms.top[1].cpuPercent").doesNotExist())
                .andExpect(jsonPath("$.vms.top[*].name").value(not(hasItem(startsWith("foreign-")))));
    }

    @Test
    void measuredCountsConfirmedRunningVmsEvenWithoutUsageFigures() throws Exception {
        // A confirmed running VM counts even with no CPU or memory figure; one the hypervisor
        // reports as stopped does not.
        when(proxmoxClient.clusterVmResourcesForLiveView(anyString())).thenReturn(List.of(
                new ClusterResource(busyVmid, "busy", "running", "qemu", nodeName, null, 2,
                        32L, null, null, null, 60L, null, null),
                new ClusterResource(unseenVmid, "unseen", "stopped", "qemu", nodeName, 4L * 1024 * 1024 * 1024, 2,
                        32L, null, 0.0, 0L, 0L, null, null)));
        live(token(admin), "")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vms.running").value(2))
                .andExpect(jsonPath("$.vms.measured").value(1))
                .andExpect(jsonPath("$.vms.complete").value(false))
                .andExpect(jsonPath("$.vms.top[*].cpuPercent").value(not(hasItem(notNullValue()))));
    }

    @Test
    void anUnreachableHypervisorLeavesUsageEmptyInsteadOfFailing() throws Exception {
        when(proxmoxClient.clusterVmResourcesForLiveView(anyString())).thenThrow(new IllegalStateException("down"));
        live(token(admin), "")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vms.running").value(2))
                .andExpect(jsonPath("$.vms.measured").value(0))
                .andExpect(jsonPath("$.vms.complete").value(false))
                .andExpect(jsonPath("$.vms.top.length()").value(2));
    }

    @Test
    void gatewayInFlightIsShownOnlyWhileItsReportIsFresh() throws Exception {
        jdbc.update("delete from llm_gateway_state");
        jdbc.update("insert into llm_gateway_state(id, in_flight, max_in_flight, last_contact_at) values (true, 3, 8, ?)",
                Timestamp.from(now));
        live(token(admin), "")
                .andExpect(jsonPath("$.llm.gateway.inFlight").value(3))
                .andExpect(jsonPath("$.llm.gateway.maxInFlight").value(8));
        jdbc.update("update llm_gateway_state set last_contact_at = ?", Timestamp.from(now.minus(5, ChronoUnit.MINUTES)));
        live(token(admin), "").andExpect(jsonPath("$.llm.gateway").doesNotExist());
    }

    @Test
    void plainUsersAreRefused() throws Exception {
        live(token(heavy), "").andExpect(status().isForbidden());
    }

    @Test
    void theDetailPanelReadsTheLastHourOfAVmInScope() throws Exception {
        when(proxmoxClient.vmRrdData(anyString(), anyString(), anyInt(), eq(RrdTimeframe.HOUR))).thenReturn(List.of(
                new VmRrdSample(now.getEpochSecond(), 0.5, 2.0, 1024.0, 2048.0, 4096.0, 10.0, 20.0, 1.0, 2.0)));
        detail(token(admin), "/vms/" + busyVm + "/metrics")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timeframe").value("HOUR"))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.points.length()").value(1));
        detail(token(admin), "/vms/" + foreignVm + "/metrics?orgId=" + orgA.getPublicId())
                .andExpect(status().isNotFound());
        detail(token(heavy), "/vms/" + busyVm + "/metrics").andExpect(status().isForbidden());
    }

    @Test
    void anUnreachableHypervisorAnswers503ForTheDetailChart() throws Exception {
        when(proxmoxClient.vmRrdData(anyString(), anyString(), anyInt(), eq(RrdTimeframe.HOUR)))
                .thenThrow(new IllegalStateException("down"));
        detail(token(admin), "/vms/" + busyVm + "/metrics").andExpect(status().isServiceUnavailable());
    }

    @Test
    void theDetailPanelListsOnePersonsRequestsOfTheLastHourNewestFirst() throws Exception {
        detail(token(admin), "/requests?workspaceId=" + course.getPublicId() + "&userId=" + heavy.getPublicId())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requests.length()").value(2))
                .andExpect(jsonPath("$.requests[0].status").value("OK"))
                .andExpect(jsonPath("$.requests[0].model").value("pickle-general"))
                .andExpect(jsonPath("$.requests[0].keyName").value("live key"))
                .andExpect(jsonPath("$.requests[0].inputTokens").value(1000))
                .andExpect(jsonPath("$.requests[0].latencyMs").value(1500))
                .andExpect(jsonPath("$.requests[1].status").value("RATE_LIMITED"));
        detail(token(admin), "/requests?workspaceId=" + course.getPublicId() + "&userId=" + light.getPublicId())
                .andExpect(jsonPath("$.requests.length()").value(1))
                .andExpect(jsonPath("$.requests[0].status").value("UPSTREAM_ERROR"));
        detail(token(admin), "/requests?workspaceId=" + otherCourse.getPublicId() + "&userId=" + heavy.getPublicId()
                + "&orgId=" + orgA.getPublicId())
                .andExpect(jsonPath("$.requests.length()").value(0));
        detail(token(admin), "/requests?workspaceId=" + course.getPublicId())
                .andExpect(jsonPath("$.requests.length()").value(0));
        detail(token(heavy), "/requests?workspaceId=" + course.getPublicId()).andExpect(status().isForbidden());
    }

    @Test
    void samplesKeepRunningGuestsAndTheDailyRollupSumsCpuAndNetwork() throws Exception {
        when(proxmoxClient.clusterVmResourcesForLiveView(anyString())).thenReturn(List.of(
                new ClusterResource(busyVmid, "busy", "running", "qemu", nodeName, 4L * 1024 * 1024 * 1024, 2,
                        32L, null, 0.9, 2L * 1024 * 1024 * 1024, 3600L, 1000L, 500L)));
        usageJob.sample();
        long busyId = internalVmId(busyVm);
        Map<String, Object> stored = jdbc.queryForMap(
                "select cpu_percent, memory_percent, netin_total from vm_usage_samples where vm_id = ?", busyId);
        assertThat(((Number) stored.get("cpu_percent")).doubleValue()).isEqualTo(90.0);
        assertThat(((Number) stored.get("memory_percent")).doubleValue()).isEqualTo(50.0);
        assertThat(((Number) stored.get("netin_total")).longValue()).isEqualTo(1000L);

        long unseenId = internalVmId(unseenVm);
        LocalDate today = now.atZone(ZoneId.of("Asia/Seoul")).toLocalDate();
        Instant dayStart = today.atStartOfDay(ZoneId.of("Asia/Seoul")).toInstant();
        sample(unseenId, dayStart.plus(1, ChronoUnit.HOURS), 10, 100);
        sample(unseenId, dayStart.plus(2, ChronoUnit.HOURS), 20, 300);
        // The guest restarted: its counter starts again from zero.
        sample(unseenId, dayStart.plus(3, ChronoUnit.HOURS), 30, 50);
        usageJob.rollup(today, today);
        Map<String, Object> daily = jdbc.queryForMap(
                "select samples, cpu_avg, cpu_max, netin_bytes from vm_usage_daily where vm_id = ? and day = ?",
                unseenId, java.sql.Date.valueOf(today));
        assertThat(((Number) daily.get("samples")).intValue()).isEqualTo(3);
        assertThat(((Number) daily.get("cpu_avg")).doubleValue()).isEqualTo(20.0);
        assertThat(((Number) daily.get("cpu_max")).doubleValue()).isEqualTo(30.0);
        assertThat(((Number) daily.get("netin_bytes")).longValue()).isEqualTo(250L);
    }

    @Test
    void busyAndIdleComeFromStoredSamplesRatherThanOneReading() throws Exception {
        when(proxmoxClient.clusterVmResourcesForLiveView(anyString())).thenReturn(List.of(
                new ClusterResource(busyVmid, "busy", "running", "qemu", nodeName, 4L * 1024 * 1024 * 1024, 2,
                        32L, null, 0.9, 2L * 1024 * 1024 * 1024, 3600L, null, null)));
        long busyId = internalVmId(busyVm);
        long unseenId = internalVmId(unseenVm);
        for (int i = 1; i <= 12; i++) {
            sample(busyId, now.minus(i * 5L, ChronoUnit.MINUTES), 10, 0);
        }
        for (int i = 1; i <= 300; i++) {
            sample(unseenId, now.minus(i * 5L, ChronoUnit.MINUTES), 1, 0);
        }
        live(token(admin), "")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vms.busy").value(0))
                .andExpect(jsonPath("$.vms.idle").value(1))
                .andExpect(jsonPath("$.vms.top[?(@.name =~ /busy-.*/)].cpuAvg1h").value(hasItem(10.0)))
                .andExpect(jsonPath("$.vms.top[?(@.name =~ /busy-.*/)].busy").value(hasItem(false)))
                .andExpect(jsonPath("$.vms.top[?(@.name =~ /unseen-.*/)].idle").value(hasItem(true)))
                .andExpect(jsonPath("$.vms.top[?(@.name =~ /unseen-.*/)].cpuAvg7d").value(hasItem(1.0)))
                .andExpect(jsonPath("$.vms.top[?(@.name =~ /unseen-.*/)].observedHours7d").value(hasItem(25.0)));
    }

    private void sample(long vmId, Instant at, double cpu, long netin) {
        jdbc.update("""
                insert into vm_usage_samples(vm_id, sampled_at, cpu_percent, memory_percent, netin_total, netout_total)
                values (?, ?, ?, 40, ?, 0)
                """, vmId, Timestamp.from(at), cpu, netin);
    }

    private long internalVmId(UUID publicId) {
        return jdbc.queryForObject("select id from vms where public_id = ?", Long.class, publicId);
    }

    private ResultActions detail(String token, String path) throws Exception {
        return mvc.perform(get("/api/v1/admin/live-usage" + path).header("Authorization", "Bearer " + token));
    }

    private ResultActions live(String token, String query) throws Exception {
        return mvc.perform(get("/api/v1/admin/live-usage" + (query.isEmpty() ? "" : "?" + query))
                .header("Authorization", "Bearer " + token));
    }

    private long key(Org org, Workspace workspace, User holder) {
        long requestId = jdbc.queryForObject("""
                insert into requests(resource_type,workspace_id,org_id,requester_id,purpose,display_name)
                values('LLM_API_KEY',?,?,?,'live usage test','live key') returning id
                """, Long.class, workspace.getId(), org.getId(), holder.getId());
        String hash = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        UUID publicId = jdbc.queryForObject("""
                insert into llm_api_keys(workspace_id,org_id,request_id,name,token_hash,token_prefix,status,
                                         credit_limit,quota_exhausted,created_by)
                values(?,?,?,'live key',?,'pickle-test','ACTIVE',0,false,?) returning public_id
                """, UUID.class, workspace.getId(), org.getId(), requestId, hash, admin.getId());
        long id = SeedFixtures.internalId(jdbc, "llm_api_keys", publicId);
        grantOwner("LLM_API_KEY", id, holder);
        return id;
    }

    private void event(long keyId, int minutesAgo, String status, int input, int output, long latencyMs) {
        jdbc.update("""
                insert into llm_usage_events(event_id,key_id,public_model_name,status,input_tokens,output_tokens,
                                             latency_ms,requested_at)
                values(?,?,'pickle-general',?,?,?,?,?)
                """, UUID.randomUUID().toString(), keyId, status, input, output, latencyMs,
                Timestamp.from(now.minus(minutesAgo, ChronoUnit.MINUTES)));
    }

    private UUID vm(Org org, Workspace workspace, User holder, String name, String state, Integer vmid) {
        long requestId = jdbc.queryForObject("""
                insert into requests(resource_type,workspace_id,org_id,requester_id,purpose,display_name)
                values('VM',?,?,?,'live usage test','live vm') returning id
                """, Long.class, workspace.getId(), org.getId(), holder.getId());
        long id = jdbc.queryForObject("""
                insert into vms(node_id,workspace_id,org_id,request_id,name,hostname,image_id,vcpu,memory_mb,disk_gb,
                                status,proxmox_vmid)
                values((select id from nodes order by id limit 1),?,?,?,?,?,
                       (select id from os_images order by id limit 1),2,4096,32,?::vm_status,?) returning id
                """, Long.class, workspace.getId(), org.getId(), requestId, name, name, state, vmid);
        grantOwner("VM", id, holder);
        return jdbc.queryForObject("select public_id from vms where id = ?", UUID.class, id);
    }

    private void grantOwner(String type, long resourceId, User holder) {
        jdbc.update("""
                insert into resource_access_grants(resource_type,resource_id,grantee_type,user_id,role)
                values(?::resource_type,?,'USER'::access_grantee_type,?,'OWNER'::resource_role)
                """, type, resourceId, holder.getId());
    }

    private User user(String name, UserRole role, Org org) {
        User user = new User("live-" + UUID.randomUUID() + "@pusan.ac.kr", "{test-no-login}", name);
        user.setRole(role);
        user.setStatus(UserStatus.ACTIVE);
        user.setEmailVerifiedAt(Instant.now());
        User saved = users.save(user);
        if (org != null) {
            SeedFixtures.grantOrgRole(jdbc, saved.getId(), org.getId(), role);
        }
        return saved;
    }

    private String token(User user) {
        return jwt.createAccessToken(user);
    }
}
