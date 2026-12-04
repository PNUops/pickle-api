package kr.ac.pusan.pickle.admin;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import kr.ac.pusan.pickle.orgs.Org;
import kr.ac.pusan.pickle.orgs.OrgRepository;
import kr.ac.pusan.pickle.security.JwtService;
import kr.ac.pusan.pickle.support.EmbeddedPostgresConfig;
import kr.ac.pusan.pickle.support.SeedFixtures;
import kr.ac.pusan.pickle.user.User;
import kr.ac.pusan.pickle.user.UserRepository;
import kr.ac.pusan.pickle.user.UserRole;
import kr.ac.pusan.pickle.user.UserStatus;
import kr.ac.pusan.pickle.workspace.Workspace;
import kr.ac.pusan.pickle.workspace.WorkspaceKind;
import kr.ac.pusan.pickle.workspace.WorkspaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresConfig.class)
class AdminCourseReportTest {
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private OrgRepository orgs;
    @Autowired private WorkspaceRepository workspaces;
    @Autowired private JwtService jwt;

    private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
    private Org orgA;
    private Org orgB;
    private User admin;
    private User professor;
    private User heavy;
    private User light;
    private User idle;
    private Workspace course;
    private Workspace otherCourse;
    private Workspace project;

    @BeforeEach
    void setUp() {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        orgA = orgs.save(new Org("Course report A " + tag, null));
        orgB = orgs.save(new Org("Course report B " + tag, null));
        admin = user("Report admin", UserRole.ORG_ADMIN, orgA);
        professor = user("Report professor", UserRole.USER, null);
        heavy = user("Heavy student", UserRole.USER, null);
        light = user("Light student", UserRole.USER, null);
        idle = user("Idle student", UserRole.USER, null);
        course = workspaces.save(new Workspace(WorkspaceKind.COURSE, "Agentic project " + tag, null));
        otherCourse = workspaces.save(new Workspace(WorkspaceKind.COURSE, "Other org course " + tag, null));
        project = workspaces.save(new Workspace(WorkspaceKind.PROJECT, "Plain project " + tag, null));
        jdbc.update("insert into workspace_members(workspace_id,user_id,role) values(?,?,'OWNER'::workspace_member_role)",
                course.getId(), professor.getId());

        long heavyKey = key(orgA, course, heavy, "heavy key", 100000L, "20");
        long lightKey = key(orgA, course, light, "light key", null, null);
        key(orgA, course, idle, "idle key", null, null);
        daily(heavyKey, today, 100, 50000, 9000, "0.50");
        daily(heavyKey, today.minusDays(1), 20, 1000, 300, "0.10");
        daily(lightKey, today, 10, 500, 100, "0.01");
        daily(heavyKey, today.minusDays(40), 999, 1, 1, "9.00");
        vm(orgA, course, heavy, "RUNNING");
        vm(orgA, course, idle, "STOPPED");

        long foreignKey = key(orgB, otherCourse, heavy, "foreign key", null, null);
        daily(foreignKey, today, 5, 5, 5, "0.01");
        long projectKey = key(orgA, project, light, "project key", null, null);
        daily(projectKey, today, 7, 7, 7, "0.01");
    }

    @Test
    void listShowsOnlyCoursesInTheCallersScope() throws Exception {
        String path = "$.courses[?(@.workspaceId == '" + course.getPublicId() + "')]";
        list(token(admin), "orgId=" + orgA.getPublicId())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.days").value(7))
                .andExpect(jsonPath("$.financeVisible").value(true))
                .andExpect(jsonPath(path + ".students").value(hasItem(3)))
                .andExpect(jsonPath(path + ".activeStudents").value(hasItem(2)))
                .andExpect(jsonPath(path + ".requests").value(hasItem(130)))
                .andExpect(jsonPath(path + ".costUsd").value(hasItem(0.61)))
                .andExpect(jsonPath(path + ".vmCount").value(hasItem(2)))
                .andExpect(jsonPath(path + ".runningVmCount").value(hasItem(1)))
                .andExpect(jsonPath(path + ".ownerNames[0]").value(hasItem("Report professor")))
                .andExpect(jsonPath("$.courses[*].workspaceId").value(not(hasItem(otherCourse.getPublicId().toString()))))
                .andExpect(jsonPath("$.courses[*].workspaceId").value(not(hasItem(project.getPublicId().toString()))));
    }

    @Test
    void detailListsStudentsByUsageWithTheirLimitsAndVms() throws Exception {
        detail(token(admin), course, "orgId=" + orgA.getPublicId())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value(course.getName()))
                .andExpect(jsonPath("$.ownerNames[0]").value("Report professor"))
                .andExpect(jsonPath("$.totals.students").value(3))
                .andExpect(jsonPath("$.totals.requests").value(130))
                .andExpect(jsonPath("$.totals.creditLimit").value(20))
                .andExpect(jsonPath("$.daily.length()").value(7))
                .andExpect(jsonPath("$.daily[6].day").value(today.toString()))
                .andExpect(jsonPath("$.daily[6].requests").value(110))
                .andExpect(jsonPath("$.students.length()").value(3))
                .andExpect(jsonPath("$.students[0].name").value("Heavy student"))
                .andExpect(jsonPath("$.students[0].requests").value(120))
                .andExpect(jsonPath("$.students[0].costUsd").value(0.6))
                .andExpect(jsonPath("$.students[0].dailyTokens").value(100000))
                .andExpect(jsonPath("$.students[0].creditLimit").value(20))
                .andExpect(jsonPath("$.students[0].vmCount").value(1))
                .andExpect(jsonPath("$.students[0].runningVmCount").value(1))
                .andExpect(jsonPath("$.students[0].lastUsedDay").value(today.toString()))
                .andExpect(jsonPath("$.students[1].name").value("Light student"))
                .andExpect(jsonPath("$.students[2].name").value("Idle student"))
                .andExpect(jsonPath("$.students[2].requests").value(0))
                .andExpect(jsonPath("$.students[2].lastUsedDay").doesNotExist())
                .andExpect(jsonPath("$.students[2].vmCount").value(1));
    }

    @Test
    void longerWindowIncludesOlderUsage() throws Exception {
        detail(token(admin), course, "days=90")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.daily.length()").value(90))
                .andExpect(jsonPath("$.totals.requests").value(1129));
    }

    @Test
    void outOfScopeAndNonCourseWorkspacesAreNotFound() throws Exception {
        detail(token(admin), otherCourse, "").andExpect(status().isNotFound());
        detail(token(admin), project, "").andExpect(status().isNotFound());
        list(token(admin), "orgId=" + orgB.getPublicId()).andExpect(status().isNotFound());
    }

    @Test
    void plainUsersAndBadWindowsAreRefused() throws Exception {
        list(token(heavy), "").andExpect(status().isForbidden());
        detail(token(professor), course, "").andExpect(status().isForbidden());
        list(token(admin), "days=365")
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("days"));
    }

    private ResultActions list(String token, String query) throws Exception {
        return mvc.perform(get("/api/v1/admin/course-reports" + (query.isEmpty() ? "" : "?" + query))
                .header("Authorization", "Bearer " + token));
    }

    private ResultActions detail(String token, Workspace workspace, String query) throws Exception {
        return mvc.perform(get("/api/v1/admin/course-reports/" + workspace.getPublicId()
                + (query.isEmpty() ? "" : "?" + query)).header("Authorization", "Bearer " + token));
    }

    private long key(Org org, Workspace workspace, User holder, String name, Long dailyTokens, String creditLimit) {
        long requestId = jdbc.queryForObject("""
                insert into requests(resource_type,workspace_id,org_id,requester_id,purpose,display_name)
                values('LLM_API_KEY',?,?,?,'course report test',?) returning id
                """, Long.class, workspace.getId(), org.getId(), holder.getId(), name);
        String hash = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        // A positive paid limit needs a business account behind it.
        Long accountId = creditLimit == null ? null : jdbc.queryForObject("""
                insert into openrouter_accounts(org_id,name,created_by) values(?,?,?) returning id
                """, Long.class, org.getId(), "report account " + UUID.randomUUID(), admin.getId());
        UUID publicId = jdbc.queryForObject("""
                insert into llm_api_keys(workspace_id,org_id,request_id,name,token_hash,token_prefix,status,
                                         daily_tokens,credit_limit,quota_exhausted,openrouter_account_id,
                                         openrouter_usage,created_by)
                values(?,?,?,?,?,'pickle-test','ACTIVE',?,coalesce(?::numeric,0),false,?,?::numeric,?) returning public_id
                """, UUID.class, workspace.getId(), org.getId(), requestId, name, hash, dailyTokens, creditLimit,
                accountId, creditLimit == null ? null : "4.5", admin.getId());
        long id = SeedFixtures.internalId(jdbc, "llm_api_keys", publicId);
        grantOwner("LLM_API_KEY", id, holder);
        return id;
    }

    private void vm(Org org, Workspace workspace, User holder, String state) {
        long requestId = jdbc.queryForObject("""
                insert into requests(resource_type,workspace_id,org_id,requester_id,purpose,display_name)
                values('VM',?,?,?,'course report test','report vm') returning id
                """, Long.class, workspace.getId(), org.getId(), holder.getId());
        String hostname = "report-" + UUID.randomUUID().toString().substring(0, 12);
        long id = jdbc.queryForObject("""
                insert into vms(node_id,workspace_id,org_id,request_id,name,hostname,image_id,vcpu,memory_mb,disk_gb,status)
                values((select id from nodes order by id limit 1),?,?,?,?,?,
                       (select id from os_images order by id limit 1),2,4096,32,?::vm_status) returning id
                """, Long.class, workspace.getId(), org.getId(), requestId, hostname, hostname, state);
        grantOwner("VM", id, holder);
    }

    private void grantOwner(String type, long resourceId, User holder) {
        jdbc.update("""
                insert into resource_access_grants(resource_type,resource_id,grantee_type,user_id,role)
                values(?::resource_type,?,'USER'::access_grantee_type,?,'OWNER'::resource_role)
                """, type, resourceId, holder.getId());
    }

    private void daily(long keyId, LocalDate day, long requests, long input, long output, String cost) {
        jdbc.update("""
                insert into llm_usage_daily(day,key_id,public_model_name,requests,input_tokens,output_tokens,cost_usd)
                values(?,?,'pickle-general',?,?,?,?::numeric)
                """, day, keyId, requests, input, output, cost);
    }

    private User user(String name, UserRole role, Org org) {
        User user = new User("report-" + UUID.randomUUID() + "@pusan.ac.kr", "{test-no-login}", name);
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
