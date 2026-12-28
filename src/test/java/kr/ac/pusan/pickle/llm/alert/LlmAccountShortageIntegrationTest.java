package kr.ac.pusan.pickle.llm.alert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import kr.ac.pusan.pickle.llm.openrouter.OpenRouterClient;
import kr.ac.pusan.pickle.mail.MockMailSender;
import kr.ac.pusan.pickle.notification.NotificationDispatchJob;
import kr.ac.pusan.pickle.notification.NotificationEvent;
import kr.ac.pusan.pickle.orgs.Org;
import kr.ac.pusan.pickle.orgs.OrgRepository;
import kr.ac.pusan.pickle.security.JwtService;
import kr.ac.pusan.pickle.security.institution.InstitutionAssignment;
import kr.ac.pusan.pickle.security.institution.InstitutionAssignmentCodec;
import kr.ac.pusan.pickle.security.institution.InstitutionWork;
import kr.ac.pusan.pickle.support.EmbeddedPostgresConfig;
import kr.ac.pusan.pickle.support.SeedFixtures;
import kr.ac.pusan.pickle.user.User;
import kr.ac.pusan.pickle.user.UserRepository;
import kr.ac.pusan.pickle.user.UserRole;
import kr.ac.pusan.pickle.user.UserStatus;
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

@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(EmbeddedPostgresConfig.class)
class LlmAccountShortageIntegrationTest {
    private static final String EVENT = NotificationEvent.LLM_ACCOUNT_ALLOCATION_SHORTAGE.id();
    private static final Set<InstitutionWork> FINANCE = Set.of(InstitutionWork.INSTITUTION_ACCOUNT_FINANCE_READ);
    private static final Set<InstitutionWork> METADATA = Set.of(InstitutionWork.INSTITUTION_ACCOUNT_READ);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private LlmAccountShortageService service;
    @Autowired private UserRepository users;
    @Autowired private OrgRepository orgs;
    @Autowired private JwtService jwt;
    @Autowired private MockMvc mvc;
    @Autowired private Clock clock;
    @Autowired private NotificationDispatchJob dispatch;
    @Autowired private MockMailSender mail;
    @MockitoBean private OpenRouterClient vendor;

    private Org org;
    private long accountId;
    private User financeReader;

    @BeforeEach
    void createInstitutionAccount() {
        org = institution();
        accountId = jdbc.queryForObject("""
                insert into openrouter_accounts(org_id, name, created_by) values (?, ?, ?) returning id
                """, Long.class, org.getId(), "Private test account", SeedFixtures.sysadminId(jdbc));
        financeReader = member(org, FINANCE);
    }

    @Test
    void publishesOneInAppOnFreshTransitionAndEnforcesCurrentFinanceAccess() throws Exception {
        User metadataReader = member(org, METADATA);
        User otherInstitutionReader = member(institution(), FINANCE);
        User secondReader = member(org, FINANCE);
        String bearer = "Bearer " + jwt.createAccessToken(financeReader);
        key("10", false);
        observe("10", now());
        assertThat(service.evaluateAccount(accountId)).isZero();
        observe("9", now());
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Integer> evaluate = () -> service.evaluateAccount(accountId);
            var results = pool.invokeAll(List.of(evaluate, evaluate));
            assertThat(results.get(0).get() + results.get(1).get()).isEqualTo(2);
        }
        assertThat(service.evaluateAccount(accountId)).isZero();
        assertThat(recipients()).containsExactly(financeReader.getId(), secondReader.getId())
                .doesNotContain(metadataReader.getId(), otherInstitutionReader.getId(), SeedFixtures.sysadminId(jdbc));

        UUID notice = jdbc.queryForObject("select public_id from notifications where user_id=? and event=?",
                UUID.class, financeReader.getId(), EVENT);
        UUID account = SeedFixtures.publicId(jdbc, "openrouter_accounts", accountId);
        String link = "/admin/llm/accounts/" + account + "?org=" + org.getPublicId();
        mvc.perform(get("/api/v1/notifications").header("Authorization", bearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].linkPath").value(link));
        assertThat(jdbc.queryForObject("select body from notifications where public_id=?", String.class, notice))
                .doesNotContain("Private test account", "$", "9", "10");
        assertThat(jdbc.queryForObject("select status::text from notifications where public_id=?", String.class, notice))
                .isEqualTo("SKIPPED");
        mail.clear();
        dispatch.dispatch();
        assertThat(mail.getMessages()).isEmpty();
        verifyNoInteractions(vendor);

        grant(financeReader, org, METADATA);
        mvc.perform(get("/api/v1/notifications").header("Authorization", bearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get("/api/v1/notifications/unread-count").header("Authorization", bearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.unreadCount").value(0));
        mvc.perform(post("/api/v1/notifications/" + notice + "/read").header("Authorization", bearer))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/notifications/read-all").header("Authorization", bearer)).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select read_at is null from notifications where public_id=?", Boolean.class, notice)).isTrue();
    }

    @Test
    void genericDeliveryReadersAlreadyHaveAccountFinanceAccess() throws Exception {
        User metadataReader = member(org, METADATA);
        key("10", false);
        observe("10", now());
        assertThat(service.evaluateAccount(accountId)).isZero();
        observe("9", now());
        assertThat(service.evaluateAccount(accountId)).isEqualTo(1);

        UUID account = SeedFixtures.publicId(jdbc, "openrouter_accounts", accountId);
        String accountPath = "/api/v1/admin/llm/accounts/" + account;
        String link = "/admin/llm/accounts/" + account + "?org=" + org.getPublicId();
        UUID notice = jdbc.queryForObject("select public_id from notifications where user_id=? and event=?",
                UUID.class, financeReader.getId(), EVENT);
        String notificationLog = "/api/v1/admin/notifications?event=" + EVENT + "&email=" + financeReader.getEmail();
        String mailLog = "/api/v1/admin/mail-deliveries?event=" + EVENT + "&size=100";
        String matchingDelivery = "$.content[?(@.notificationId == '%s')]".formatted(notice);
        String deliveryId = "select public_id from mail_deliveries where notification_public_id=?";
        UUID initialDelivery = jdbc.queryForObject(deliveryId, UUID.class, notice);
        String metadataBearer = "Bearer " + jwt.createAccessToken(metadataReader);
        mvc.perform(get(accountPath).header("Authorization", metadataBearer)).andExpect(status().isOk())
                .andExpect(jsonPath("$.financeVisible").value(false));
        for (String path : List.of(notificationLog, mailLog, "/api/v1/admin/mail-deliveries/" + initialDelivery)) {
            mvc.perform(get(path).header("Authorization", metadataBearer)).andExpect(status().isForbidden());
        }

        // Deleting the fixture's one journal row makes the next authorized list exercise legacy import.
        jdbc.update("delete from mail_deliveries where public_id=?", initialDelivery);
        for (UserRole role : List.of(UserRole.SYS_VIEWER, UserRole.SYS_MANAGER, UserRole.SYS_ADMIN)) {
            String bearer = "Bearer " + jwt.createAccessToken(user(role));
            mvc.perform(get(accountPath).header("Authorization", bearer)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.financeVisible").value(true))
                    .andExpect(jsonPath("$.credits.balance").value(9));
            mvc.perform(get(notificationLog).header("Authorization", bearer)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalElements").value(1))
                    .andExpect(jsonPath("$.content[0].linkPath").value(link));
            mvc.perform(get(mailLog).header("Authorization", bearer)).andExpect(status().isOk())
                    .andExpect(jsonPath(matchingDelivery + ".linkPath").value(contains(link)))
                    .andExpect(jsonPath(matchingDelivery + ".status").value(contains("SKIPPED")))
                    .andExpect(jsonPath(matchingDelivery + ".canResend").value(contains(false)));
            UUID restored = jdbc.queryForObject(deliveryId, UUID.class, notice);
            mvc.perform(get("/api/v1/admin/mail-deliveries/" + restored).header("Authorization", bearer))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.delivery.linkPath").value(link))
                    .andExpect(jsonPath("$.attemptHistory").isEmpty());
        }
        assertThat(mail.getMessages()).isEmpty();
        verifyNoInteractions(vendor);
    }

    @Test
    void firstShortageIsBaselineAndUnknownDoesNotRearmAnEpisode() {
        key("10", false);
        observe("-1", now());
        assertThat(service.evaluateAccount(accountId)).isZero();
        observe("0", now());
        assertThat(service.evaluateAccount(accountId)).isZero();

        observe("10", now().minus(30, ChronoUnit.MINUTES));
        assertThat(service.evaluateAccount(accountId)).isZero();
        observe("10", now());
        jdbc.update("update openrouter_accounts set credits_observed_at=credits_observed_at+interval '1 second' where id=?", accountId);
        assertThat(service.evaluateAccount(accountId)).isZero();
        observe("5", now());
        assertThat(service.evaluateAccount(accountId)).isZero();
        assertThat(recipients()).isEmpty();

        observe("12", now());
        assertThat(service.evaluateAccount(accountId)).isZero();
        observe("6", now());
        assertThat(service.evaluateAccount(accountId)).isEqualTo(1);
        jdbc.update("delete from notifications where event=? and payload->>'accountId'=?", EVENT,
                SeedFixtures.publicId(jdbc, "openrouter_accounts", accountId).toString());
        assertThat(service.evaluateAccount(accountId)).isZero();
        assertThat(recipients()).isEmpty();

        observe("10", now());
        assertThat(service.evaluateAccount(accountId)).isZero();
        observe("3", now());
        assertThat(service.evaluateAccount(accountId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select episode from llm_account_allocation_shortage_state where account_id=?",
                Long.class, accountId)).isEqualTo(2);
    }

    @Test
    void exhaustionWithoutCommitmentAndUnreportedKeyUsageDoNotCreateShortage() {
        observe("-1", now());
        assertThat(service.evaluateAccount(accountId)).isZero();
        assertThat(jdbc.queryForObject("select shortage from llm_account_allocation_shortage_state where account_id=?",
                Boolean.class, accountId)).isFalse();
        key("10", true);
        observe("1", now());
        assertThat(service.evaluateAccount(accountId)).isZero();
        assertThat(recipients()).isEmpty();
        jdbc.update("update llm_api_keys set openrouter_usage=0,openrouter_usage_at=? where openrouter_account_id=?",
                Timestamp.from(now()), accountId);
        assertThat(service.evaluateAccount(accountId)).isEqualTo(1);
    }

    private Org institution() {
        return orgs.save(new Org("Shortage test " + UUID.randomUUID(), null));
    }

    private User member(Org institution, Set<InstitutionWork> work) {
        User saved = user(UserRole.ORG_VIEWER);
        grant(saved, institution, work);
        return saved;
    }

    private User user(UserRole role) {
        var user = new User("shortage-" + UUID.randomUUID() + "@example.com", "{test-no-login}", "Fixture reader");
        user.setStatus(UserStatus.ACTIVE);
        user.setRole(role);
        user.setEmailVerifiedAt(now());
        return users.save(user);
    }

    private void grant(User user, Org institution, Set<InstitutionWork> work) {
        var assignment = InstitutionAssignment.selected(user.getPublicId(), institution.getPublicId(), work, Map.of(), 0);
        var encoded = new InstitutionAssignmentCodec().encode(assignment);
        jdbc.update("""
                insert into user_org_roles(user_id,org_id,role,permission_mode,permission_payload,permission_revision)
                values(?,?,?::user_role,?,?::jsonb,nextval('institution_permission_revision_seq'))
                on conflict(user_id,org_id) do update set role=excluded.role,permission_mode=excluded.permission_mode,
                    permission_payload=excluded.permission_payload,permission_revision=excluded.permission_revision
                """, user.getId(), institution.getId(), assignment.displayRole().name(), encoded.mode(), encoded.payload());
    }

    private void observe(String balance, Instant time) {
        Timestamp stamp = Timestamp.from(time);
        BigDecimal usage = new BigDecimal("100").subtract(new BigDecimal(balance));
        jdbc.update("""
                update openrouter_accounts set credits_total=100, credits_usage=?, credits_observed_at=?,
                  credits_last_success_at=?, keys_last_success_at=?, paired_credits_observed_at=?,
                  paired_keys_observed_at=?, paired_window_id=?, paired_total_usage=?, paired_managed_usage=0
                 where id=?
                """, usage, stamp, stamp, stamp, stamp, stamp, UUID.randomUUID(), usage, accountId);
    }

    private void key(String limit, boolean provisioned) {
        UUID suffix = UUID.randomUUID();
        long workspace = jdbc.queryForObject("insert into workspaces(kind,name) values('PROJECT',?) returning id",
                Long.class, "Shortage fixture " + suffix);
        long creator = SeedFixtures.sysadminId(jdbc);
        long request = jdbc.queryForObject("""
                insert into requests(resource_type,workspace_id,org_id,requester_id,purpose,display_name)
                values('LLM_API_KEY',?,?,?,'Test fixture',?) returning id
                """, Long.class, workspace, org.getId(), creator, "Shortage fixture " + suffix);
        jdbc.update("""
                insert into llm_api_keys(workspace_id,org_id,request_id,name,token_hash,credit_limit,status,
                    openrouter_account_id,openrouter_key_hash,openrouter_key_enc,created_by)
                values(?,?,?,?,?,?,?::llm_api_key_status,?,?,?,?)
                """, workspace, org.getId(), request, "Shortage fixture " + suffix,
                provisioned ? "fixture-token-" + suffix : null, new BigDecimal(limit),
                provisioned ? "ACTIVE" : "PENDING", accountId, provisioned ? "fixture-key-" + suffix : null,
                provisioned ? "fixture-ciphertext" : null, creator);
    }

    private Instant now() { return clock.instant().truncatedTo(ChronoUnit.SECONDS); }

    private List<Long> recipients() {
        return jdbc.queryForList("""
                select user_id from notifications where event=? and payload->>'accountId'=? order by user_id
                """, Long.class, EVENT, SeedFixtures.publicId(jdbc, "openrouter_accounts", accountId).toString());
    }
}
