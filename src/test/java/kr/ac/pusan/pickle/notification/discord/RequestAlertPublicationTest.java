package kr.ac.pusan.pickle.notification.discord;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import kr.ac.pusan.pickle.access.ResourceType;
import kr.ac.pusan.pickle.admin.dto.ApproveRequestRequest;
import kr.ac.pusan.pickle.publishing.dto.CreateDomainRequestSpec;
import kr.ac.pusan.pickle.request.RequestService;
import kr.ac.pusan.pickle.request.RequestStatus;
import kr.ac.pusan.pickle.request.dto.CreateRequestRequest;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.security.institution.InstitutionActorProvider;
import kr.ac.pusan.pickle.support.EmbeddedPostgresConfig;
import kr.ac.pusan.pickle.support.SeedFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = "jobrunr.background-job-server.enabled=false")
@ActiveProfiles("test")
@Import({EmbeddedPostgresConfig.class, RequestAlertPublicationTest.CandidateConfiguration.class})
class RequestAlertPublicationTest {
    @TestConfiguration static class CandidateConfiguration {
        @Bean RequestAlertCandidate syntheticCandidate(JdbcTemplate jdbc, PlatformTransactionManager manager) {
            return new RequestAlertCandidate(true, new RequestAlertStore(jdbc, manager),
                    new RequestAlertBinding("synthetic-operations", 1), Instant::now);
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager manager;
    @Autowired RequestService requests;
    @Autowired InstitutionActorProvider actors;
    private long org;
    private UUID orgId;
    private long workspace;
    private UUID workspaceId;
    private AuthenticatedUser applicant;

    @BeforeEach void setup() {
        jdbc.update("delete from discord_request_alert_outbox");
        jdbc.update("delete from discord_request_alert_destinations");
        jdbc.update("insert into discord_request_alert_destinations(alias,revision,enabled) values('synthetic-operations',1,true)");
        org = SeedFixtures.seedOrgId(jdbc);
        orgId = pub("orgs", org);
        jdbc.update("update orgs set request_mail_mode='DESIGNATED' where id=?", org);
        jdbc.update("update user_org_roles set request_mail=false where org_id=?", org);
        jdbc.update("delete from domain_roots");
        jdbc.update("insert into domain_roots(root_domain,org_id,auto_approve) values('pusan.dev',?,false)", org);
        workspace = jdbc.queryForObject("insert into workspaces(kind,name) values('PROJECT',?) returning id",
                Long.class, "합성 비공개 이름 " + UUID.randomUUID());
        workspaceId = pub("workspaces", workspace);
        long user = user("USER");
        jdbc.update("insert into workspace_members(workspace_id,user_id,role) values(?,?,'OWNER')", workspace, user);
        applicant = actor(user);
    }

    @Test void severalApproverInboxRowsAndZeroSelectedMailStillProduceOneBusinessEvent() {
        for (int i = 0; i < 2; i++) {
            long admin = user("ORG_ADMIN");
            jdbc.update("""
                    insert into user_org_roles(user_id,org_id,role,request_mail,permission_mode,permission_payload,permission_revision)
                    values(?,?,'ORG_ADMIN',false,'FULL','{"work":[],"scopes":{}}',1)
                    """, admin, org);
        }
        var created = requests.create(applicant, form("review"), "127.0.0.1");
        assertThat(created.status()).isEqualTo(RequestStatus.SUBMITTED);
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("""
                select count(*) from notifications where payload->>'requestId'=?
                  and link_path like '/admin/requests/%'
                """, Integer.class, created.id().toString())).isGreaterThanOrEqualTo(2);
        assertThat(jdbc.queryForObject("""
                select count(*) from notifications where payload->>'requestId'=?
                  and link_path like '/admin/requests/%' and status='PENDING'
                """, Integer.class, created.id().toString())).isZero();
        // Email retry/status changes cannot enqueue another channel's event.
        jdbc.update("update notifications set status='FAILED' where payload->>'requestId'=?", created.id().toString());
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isOne();
    }

    @Test void businessRollbackRemovesTheRequestAndItsChannelEventTogether() {
        var id = new java.util.concurrent.atomic.AtomicReference<UUID>();
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            id.set(requests.create(applicant, form("rollback"), "127.0.0.1").id());
            assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isOne();
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("select count(*) from requests where public_id=?", Integer.class, id.get())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isZero();
    }

    @Test void automaticAndSameStepApprovalsDoNotPublishReviewWaitingEvents() {
        jdbc.update("update domain_roots set auto_approve=true where root_domain='pusan.dev'");
        var automatic = requests.create(applicant, form("automatic"), "127.0.0.1");
        assertThat(automatic.status()).isEqualTo(RequestStatus.APPROVED);
        jdbc.update("update domain_roots set auto_approve=false where root_domain='pusan.dev'");
        var ordinary = form("samestep");
        var simultaneous = new CreateRequestRequest(ordinary.type(), ordinary.workspaceId(), ordinary.orgId(),
                ordinary.purpose(), ordinary.extraNote(), ordinary.periodPresetId(), ordinary.reqEndDate(),
                ordinary.reqIndefinite(), ordinary.displayName(), ordinary.vm(), ordinary.llmKey(), ordinary.gpu(),
                ordinary.domain(), null, new ApproveRequestRequest(null, null, null, null, null, null));
        long approver = SeedFixtures.sysadminId(jdbc);
        jdbc.update("insert into workspace_members(workspace_id,user_id,role) values(?,?,'MEMBER')", workspace, approver);
        var created = requests.create(actor(approver), simultaneous, "127.0.0.1");
        assertThat(created.status()).isEqualTo(RequestStatus.APPROVED);
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isZero();
    }

    @Test void activatingAnEmptyCandidateDoesNotBackfillExistingRequests() {
        jdbc.update("insert into requests(resource_type,workspace_id,org_id,requester_id,purpose,display_name) values('DOMAIN',?,?,?,'합성 목적','합성 이름')",
                workspace, org, applicant.id());
        assertThat(jdbc.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isZero();
    }

    private CreateRequestRequest form(String prefix) {
        String label = prefix + UUID.randomUUID().toString().substring(0, 8);
        return new CreateRequestRequest(ResourceType.DOMAIN, workspaceId, orgId,
                "합성 목적 @everyone 비공개 의견", null, null, null, true, "합성 이름",
                null, null, null, new CreateDomainRequestSpec(label, "pusan.dev"));
    }

    private long user(String role) {
        return jdbc.queryForObject("""
                insert into users(email,name,role,status,password_hash,email_verified_at)
                values(?, '합성 학생 개인정보', ?::user_role, 'ACTIVE', 'x', now()) returning id
                """, Long.class, "request-alert-" + UUID.randomUUID() + "@pusan.ac.kr", role);
    }

    private AuthenticatedUser actor(long id) {
        return actors.authenticate(pub("users", id), jdbc.queryForObject("select token_version from users where id=?", Integer.class, id))
                .orElseThrow();
    }

    private UUID pub(String table, long id) {
        return jdbc.queryForObject("select public_id from " + table + " where id=?", UUID.class, id);
    }
}
