package kr.ac.pusan.pickle.user;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import kr.ac.pusan.pickle.access.ResourceAccessGrant;
import kr.ac.pusan.pickle.access.ResourceAccessGrantRepository;
import kr.ac.pusan.pickle.access.ResourceRole;
import kr.ac.pusan.pickle.access.ResourceType;
import kr.ac.pusan.pickle.common.error.ApiException;
import kr.ac.pusan.pickle.llm.LlmApiKey;
import kr.ac.pusan.pickle.llm.LlmApiKeyRepository;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.security.JwtService;
import kr.ac.pusan.pickle.security.institution.InstitutionActorProvider;
import kr.ac.pusan.pickle.support.EmbeddedPostgresConfig;
import kr.ac.pusan.pickle.support.RequestFixtures;
import kr.ac.pusan.pickle.support.SeedFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresConfig.class)
class CourseGuidanceTest {
    private static final String PATH = "/api/v1/me/course-guidance";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private JwtService tokens;
    @Autowired private InstitutionActorProvider actors;
    @Autowired private CourseGuidanceService guidance;
    @Autowired private LlmApiKeyRepository keys;
    @Autowired private ResourceAccessGrantRepository grants;
    @Autowired private EmbeddedPostgres embeddedPostgres;

    private User reader;
    private long course;
    private long org;

    @BeforeEach
    void setup() {
        reader = user();
        org = SeedFixtures.seedOrgId(jdbc);
        course = workspace("COURSE", reader);
    }

    @Test
    void listsEveryCurrentCourseIncludingCoursesWithoutReservations() throws Exception {
        long second = workspace("COURSE", reader);
        workspace("PROJECT", reader);
        workspace("PERSONAL", reader);
        long deleted = workspace("COURSE", reader);
        jdbc.update("update workspaces set deleted_at=now() where id=?", deleted);
        workspace("COURSE", user());
        JsonNode response = read(reader, "?size=1");
        assertThat(response.get("courses").size()).isEqualTo(2);
        assertThat(response.get("courses").get(0).get("id").asString()).isEqualTo(pub("workspaces", second).toString());
        assertThat(response.get("courses").get(1).get("myRole").asString()).isEqualTo("MEMBER");
        assertThat(response.get("reservations").get("content").size()).isZero();
        assertThat(response.get("reservations").get("totalElements").asLong()).isZero();
    }

    @Test
    void pagesOnlyTheReadersRecipientsAcrossEveryRequestDecision() throws Exception {
        List<UUID> expected = new ArrayList<>();
        for (String state : List.of("SUBMITTED", "REJECTED", "CANCELED", "APPROVED")) {
            long request = request(course, "LLM_API_KEY", state);
            expected.add(pub("request_recipients", recipient(request, reader, "QUEUED", null)));
        }
        long peerRequest = request(course, "LLM_API_KEY", "APPROVED");
        recipient(peerRequest, user(), "FAILED", null);
        long project = workspace("PROJECT", reader);
        recipient(request(project, "LLM_API_KEY", "APPROVED"), reader, "QUEUED", null);
        JsonNode first = read(reader, "?page=0&size=2");
        JsonNode last = read(reader, "?page=1&size=2");
        assertThat(first.get("reservations").get("totalElements").asLong()).isEqualTo(4);
        assertThat(first.get("reservations").get("totalPages").asInt()).isEqualTo(2);
        assertThat(first.get("reservations").get("content").get(0).get("id").asString()).isEqualTo(expected.getLast().toString());
        assertThat(last.get("reservations").get("content").get(1).get("id").asString()).isEqualTo(expected.getFirst().toString());
        assertThat(last.get("reservations").get("content").get(1).get("requestStatus").asString()).isEqualTo("SUBMITTED");
        assertThat(last.get("reservations").get("content").get(1).get("recipientStatus").asString()).isEqualTo("QUEUED");
        assertThat(read(reader, "?page=2&size=2").get("reservations").get("content").size()).isZero();
    }

    @Test
    void pendingKeysOfferIssuanceOnlyToTheirCurrentPersonalOwner() throws Exception {
        long request = request(course, "LLM_API_KEY", "APPROVED");
        LlmApiKey key = key(course, request, ResourceRole.OWNER);
        recipient(request, reader, "CREATED", key.getId());
        JsonNode owner = first(read(reader, ""));
        assertThat(owner.get("resourceAccessible").asBoolean()).isTrue();
        assertThat(owner.get("nextAction").asString()).isEqualTo("ISSUE_KEY");
        assertThat(owner.get("resource").get("llmStatus").asString()).isEqualTo("PENDING");
        assertThat(owner.get("resource").get("vmStatus").isNull()).isTrue();
        assertThat(owner.get("resource").get("paidProvisioningState").asString()).isEqualTo("NOT_CONNECTED");
        jdbc.update("update resource_access_grants set role='VIEWER' where resource_id=? and resource_type='LLM_API_KEY'", key.getId());
        assertThat(first(read(reader, "")).get("nextAction").asString()).isEqualTo("OPEN_RESOURCE");
    }

    @Test
    void issuedExpiredAndRevokedKeysKeepHistoricalReadsWithoutPromisingUsability() throws Exception {
        long request = request(course, "LLM_API_KEY", "APPROVED");
        LlmApiKey key = key(course, request, ResourceRole.OWNER);
        recipient(request, reader, "CREATED", key.getId());
        key.issue("synthetic-token-hash", "synthetic-prefix", Instant.now());
        keys.saveAndFlush(key);
        assertThat(first(read(reader, "")).get("resource").get("llmStatus").asString()).isEqualTo("ACTIVE");
        assertThat(first(read(reader, "")).get("nextAction").asString()).isEqualTo("OPEN_RESOURCE");
        jdbc.update("update llm_api_keys set expires_at=now()-interval '1 minute' where id=?", key.getId());
        assertThat(first(read(reader, "")).get("resource").get("llmStatus").asString()).isEqualTo("EXPIRED");
        jdbc.update("update llm_api_keys set status='REVOKED' where id=?", key.getId());
        JsonNode revoked = first(read(reader, ""));
        assertThat(revoked.get("resourceAccessible").asBoolean()).isTrue();
        assertThat(revoked.get("resource").get("llmStatus").asString()).isEqualTo("REVOKED");
        assertThat(revoked.get("nextAction").asString()).isEqualTo("OPEN_RESOURCE");
    }

    @Test
    void exposesOnlyTheExistingPersonalPaidConnectionState() throws Exception {
        long request = request(course, "LLM_API_KEY", "APPROVED");
        LlmApiKey key = key(course, request, ResourceRole.OWNER);
        recipient(request, reader, "CREATED", key.getId());
        long account = jdbc.queryForObject("insert into openrouter_accounts(org_id,name,created_by) values(?,'합성 사업계정',?) returning id",
                Long.class, org, reader.getId());
        jdbc.update("update llm_api_keys set credit_limit=1,openrouter_account_id=?,openrouter_key_hash='synthetic-provider-hash',openrouter_key_enc='synthetic-encrypted' where id=?", account, key.getId());
        JsonNode row = first(read(reader, ""));
        assertThat(row.get("resource").get("paidProvisioningState").asString()).isEqualTo("CONNECTED");
        assertThat(row.toString()).doesNotContain("synthetic-provider-hash", "synthetic-encrypted", "creditLimit", "accountId");
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATING", "RUNNING", "ERROR", "NEEDS_ADMIN", "DELETED"})
    void keepsVmProvisioningStateSeparateFromTheRecipientRegistration(String state) throws Exception {
        long request = request(course, "VM", "APPROVED");
        long vm = vm(course, request, state);
        grant(ResourceType.VM, vm, ResourceRole.OWNER);
        recipient(request, reader, "CREATED", vm);
        JsonNode row = first(read(reader, ""));
        assertThat(row.get("recipientStatus").asString()).isEqualTo("CREATED");
        assertThat(row.get("resource").get("vmStatus").asString()).isEqualTo(state);
        assertThat(row.get("resource").get("llmStatus").isNull()).isTrue();
        assertThat(row.get("resource").get("paidProvisioningState").isNull()).isTrue();
        assertThat(row.get("nextAction").asString()).isEqualTo("OPEN_RESOURCE");
    }

    @Test
    void masksResourcesAfterGrantRevocationAndNeverSubstitutesWorkspaceOwnership() throws Exception {
        long request = request(course, "LLM_API_KEY", "APPROVED");
        LlmApiKey key = key(course, request, ResourceRole.OWNER);
        recipient(request, reader, "CREATED", key.getId());
        assertThat(first(read(reader, "")).get("resourceAccessible").asBoolean()).isTrue();
        jdbc.update("delete from resource_access_grants where resource_type='LLM_API_KEY' and resource_id=?", key.getId());
        jdbc.update("update workspace_members set role='OWNER' where workspace_id=? and user_id=?", course, reader.getId());
        JsonNode masked = first(read(reader, ""));
        assertThat(masked.get("resourceAccessible").asBoolean()).isFalse();
        assertThat(masked.get("resource").isNull()).isTrue();
        assertThat(masked.get("nextAction").isNull()).isTrue();
        assertThat(masked.get("recipientStatus").asString()).isEqualTo("CREATED");
    }

    @Test
    void refusesResourcePointersToAnotherRequestOrWorkspaceEvenWithAnAclGrant() throws Exception {
        long ownRequest = request(course, "LLM_API_KEY", "APPROVED");
        long otherRequest = request(course, "LLM_API_KEY", "APPROVED");
        LlmApiKey wrongRequest = key(course, otherRequest, ResourceRole.OWNER);
        long row = recipient(ownRequest, reader, "CREATED", wrongRequest.getId());
        assertThat(first(read(reader, "")).get("resourceAccessible").asBoolean()).isFalse();
        long otherCourse = workspace("COURSE", reader);
        LlmApiKey wrongWorkspace = key(otherCourse, ownRequest, ResourceRole.OWNER);
        jdbc.update("update request_recipients set resource_id=? where id=?", wrongWorkspace.getId(), row);
        assertThat(first(read(reader, "")).get("resource").isNull()).isTrue();
        jdbc.update("update request_recipients set resource_id=9223372036854775807 where id=?", row);
        assertThat(first(read(reader, "")).get("resource").isNull()).isTrue();
    }

    @Test
    void currentMembershipRemovalAndWorkspaceDeletionRemoveBothAxes() throws Exception {
        long request = request(course, "LLM_API_KEY", "APPROVED");
        recipient(request, reader, "QUEUED", null);
        assertThat(read(reader, "").get("reservations").get("totalElements").asLong()).isEqualTo(1);
        jdbc.update("delete from workspace_members where workspace_id=? and user_id=?", course, reader.getId());
        assertThat(read(reader, "").get("courses").size()).isZero();
        assertThat(read(reader, "").get("reservations").get("totalElements").asLong()).isZero();
        jdbc.update("insert into workspace_members(workspace_id,user_id,role) values(?,?,'MEMBER')", course, reader.getId());
        jdbc.update("update workspaces set deleted_at=now() where id=?", course);
        assertThat(read(reader, "").get("reservations").get("totalElements").asLong()).isZero();
    }

    @Test
    void systemRolesAndScopeLikeQueryParametersNeverSelectOtherAccounts() throws Exception {
        long request = request(course, "LLM_API_KEY", "APPROVED");
        recipient(request, reader, "FAILED", null);
        User administrator = users.findById(SeedFixtures.sysadminId(jdbc)).orElseThrow();
        JsonNode response = read(administrator, "?userId=" + reader.getPublicId() + "&orgId=" + pub("orgs", org) + "&all=true");
        assertThat(response.get("courses").size()).isZero();
        assertThat(response.get("reservations").get("totalElements").asLong()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISABLED", "WITHDRAWN", "PENDING_VERIFICATION"})
    void serviceReloadRejectsAnInactiveAccountEvenWithAPreviouslyValidActor(String state) {
        AuthenticatedUser actor = actors.authenticate(reader.getPublicId(), reader.getTokenVersion()).orElseThrow();
        jdbc.update("update users set status=cast(? as user_status) where id=?", state, reader.getId());
        assertThatThrownBy(() -> guidance.get(actor, 0, 20)).isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }

    @Test
    void serviceReloadRejectsAnInvalidatedBearerVersion() {
        AuthenticatedUser actor = actors.authenticate(reader.getPublicId(), reader.getTokenVersion()).orElseThrow();
        jdbc.update("update users set token_version=token_version+1 where id=?", reader.getId());
        assertThatThrownBy(() -> guidance.get(actor, 0, 20)).isInstanceOf(ApiException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"?size=0", "?size=-1", "?size=101", "?page=-1"})
    void invalidPageBoundsReturnFieldValidationErrors(String query) throws Exception {
        mvc.perform(get(PATH + query).header("Authorization", bearer(reader))).andExpect(status().isUnprocessableContent());
    }

    @Test
    void repeatedReadsExposeNoOtherRecipientsOrSecretsAndWriteNoProgressOrNotifications() throws Exception {
        long request = request(course, "LLM_API_KEY", "APPROVED");
        LlmApiKey key = key(course, request, ResourceRole.OWNER);
        recipient(request, reader, "CREATED", key.getId());
        User peer = user();
        recipient(request, peer, "FAILED", null);
        jdbc.update("update request_recipients set reason='synthetic private failure' where request_id=?", request);
        Map<String, Object> before = counts();
        String first = read(reader, "").toString();
        assertThat(read(reader, "").toString()).isEqualTo(first);
        assertThat(first).doesNotContain(peer.getPublicId().toString(), peer.getEmail(), "synthetic private failure",
                "tokenPrefix", "password", "studentNo", "email", "reason", "seen", "newlyJoined");
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    void unauthenticatedRequestsRemainProtected() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
    }

    @Test
    void aConfirmedExistingCancellationAppearsOnTheNextPersonalRead() throws Exception {
        long request = request(course, "LLM_API_KEY", "APPROVED");
        long recipient = recipient(request, reader, "QUEUED", null);
        jdbc.update("update workspace_members set role='OWNER' where workspace_id=? and user_id=?", course, reader.getId());
        String path = "/api/v1/requests/" + pub("requests", request) + "/recipients/" + pub("request_recipients", recipient);
        JsonNode impact = json.readTree(mvc.perform(get(path + "/cancellation-impact").header("Authorization", bearer(reader)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        mvc.perform(post(path + "/cancel").header("Authorization", bearer(reader)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("reason", "합성 생성 대기 취소",
                        "confirmation", Map.of("fingerprint", impact.get("fingerprint").asString(), "confirmed", true)))))
                .andExpect(status().isOk());
        JsonNode row = first(read(reader, ""));
        assertThat(row.get("requestStatus").asString()).isEqualTo("APPROVED");
        assertThat(row.get("recipientStatus").asString()).isEqualTo("CANCELED");
        assertThat(row.get("resource").isNull()).isTrue();
        assertThat(row.get("nextAction").isNull()).isTrue();
    }

    @Test
    void anExistingAuthorizedRetryAppearsAsQueuedWithoutRunningTheWorker() throws Exception {
        long request = request(course, "LLM_API_KEY", "APPROVED");
        long recipient = recipient(request, reader, "FAILED", null);
        assertThat(first(read(reader, "")).get("recipientStatus").asString()).isEqualTo("FAILED");
        User administrator = users.findById(SeedFixtures.sysadminId(jdbc)).orElseThrow();
        mvc.perform(post("/api/v1/admin/requests/" + pub("requests", request) + "/recipients/"
                + pub("request_recipients", recipient) + "/retry").header("Authorization", bearer(administrator)))
                .andExpect(status().isOk());
        JsonNode row = first(read(reader, ""));
        assertThat(row.get("recipientStatus").asString()).isEqualTo("QUEUED");
        assertThat(row.get("resourceAccessible").asBoolean()).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from llm_api_keys where request_id=?", Long.class, request)).isZero();
    }

    @Test
    void serializesTheCourseAndReservationAxesWithExplicitUnavailableFields() throws Exception {
        long empty = workspace("COURSE", reader);
        long vmRequest = request(course, "VM", "APPROVED");
        long vm = vm(course, vmRequest, "CREATING");
        grant(ResourceType.VM, vm, ResourceRole.OWNER);
        recipient(vmRequest, reader, "CREATED", vm);
        long keyRequest = request(course, "LLM_API_KEY", "APPROVED");
        LlmApiKey key = key(course, keyRequest, ResourceRole.OWNER);
        recipient(keyRequest, reader, "CREATED", key.getId());
        JsonNode response = read(reader, "");
        assertThat(response.get("courses").size()).isEqualTo(2);
        assertThat(response.get("courses").get(0).get("id").asString()).isEqualTo(pub("workspaces", empty).toString());
        JsonNode keyRow = response.at("/reservations/content/0/resource");
        assertThat(keyRow.get("vmStatus").isNull()).isTrue();
        assertThat(keyRow.get("llmStatus").asString()).isEqualTo("PENDING");
        JsonNode vmRow = response.at("/reservations/content/1/resource");
        assertThat(vmRow.get("llmStatus").isNull()).isTrue();
        assertThat(vmRow.get("paidProvisioningState").isNull()).isTrue();
        assertThat(vmRow.get("vmStatus").asString()).isEqualTo("CREATING");
        System.out.println("Course guidance response: " + response);
    }

    @Test
    void theFixtureUsesOnlyItsEmbeddedDatabaseAndSyntheticSeedRealm() throws Exception {
        String actualUrl = jdbc.execute((ConnectionCallback<String>) connection -> connection.getMetaData().getURL());
        try (var expected = embeddedPostgres.getPostgresDatabase().getConnection()) {
            assertThat(actualUrl).isEqualTo(expected.getMetaData().getURL());
        }
        assertThat(actualUrl).contains("localhost:" + embeddedPostgres.getPort() + "/");
        assertThat(SeedFixtures.SYSADMIN_EMAIL).endsWith("@pickle.local");
        assertThat(users.findById(SeedFixtures.sysadminId(jdbc))).isPresent();
        System.out.println("Course guidance database proof: embedded=true, loopback=true, syntheticSeed=true");
    }

    @Test
    void theRuntimeOpenApiCanDescribeThePersonalCourseResponse() throws Exception {
        JsonNode spec = json.readTree(mvc.perform(get("/api/v1/openapi"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(spec.get("paths").has("/api/v1/me/course-guidance")).isTrue();
        JsonNode schemas = spec.at("/components/schemas");
        for (String name : List.of("CourseGuidanceCourse", "CourseGuidanceReservation", "CourseGuidanceResource")) {
            assertThat(schemas.has(name)).isTrue();
        }
        JsonNode properties = schemas.get("CourseGuidanceResource").get("properties");
        for (String name : List.of("vmStatus", "llmStatus", "paidProvisioningState")) {
            JsonNode choices = properties.get(name).get("anyOf");
            assertThat(choices).isNotNull();
            boolean nullable = false;
            for (JsonNode choice : choices) {
                if ("null".equals(choice.path("type").asString())) { nullable = true; }
            }
            assertThat(nullable).isTrue();
        }
    }

    private Map<String, Object> counts() {
        return jdbc.queryForMap("select (select count(*) from notifications) as notifications, "
                + "(select count(*) from jobrunr_jobs) as jobs, "
                + "(select count(*) from resource_access_grants) as grants, "
                + "(select count(*) from audit_logs) as audits");
    }

    private User user() {
        User user = new User(UUID.randomUUID() + "@pusan.ac.kr", "synthetic-unused", "합성 학생");
        user.setStatus(UserStatus.ACTIVE);
        return users.saveAndFlush(user);
    }

    private long workspace(String kind, User member) {
        long id = jdbc.queryForObject("insert into workspaces(kind,name) values(cast(? as workspace_kind),?) returning id",
                Long.class, kind, "합성 공간 " + UUID.randomUUID());
        jdbc.update("insert into workspace_members(workspace_id,user_id,role) values(?,?,'MEMBER')", id, member.getId());
        return id;
    }

    private long request(long workspace, String type, String state) {
        long id = "VM".equals(type) ? RequestFixtures.insertVmRequest(jdbc, workspace, org, reader.getId(), "합성 예약", null)
                : RequestFixtures.insertLlmKeyRequest(jdbc, workspace, org, reader.getId(), "합성 예약");
        if ("APPROVED".equals(state)) {
            if ("VM".equals(type)) {
                RequestFixtures.approveVmRequest(jdbc, id, reader.getId(), null, 1, 1024, 10);
            } else {
                jdbc.update("update llm_key_request_details set granted_passthrough_endpoints='[\"chat\"]' where request_id=?", id);
                jdbc.update("insert into request_reviews(request_id,reviewer_id,decision) values(?,?,'APPROVE')", id, reader.getId());
            }
        } else if ("REJECTED".equals(state)) {
            jdbc.update("insert into request_reviews(request_id,reviewer_id,decision,comment) values(?,?,'REJECT','합성 반려')", id, reader.getId());
        }
        jdbc.update("update requests set status=cast(? as request_status) where id=?", state, id);
        return id;
    }

    private long recipient(long request, User user, String state, Long resource) {
        return jdbc.queryForObject("insert into request_recipients(public_id,request_id,user_id,status,resource_id) values(?,?,?,?,?) returning id",
                Long.class, UUID.randomUUID(), request, user.getId(), state, resource);
    }

    private LlmApiKey key(long workspace, long request, ResourceRole role) {
        LlmApiKey key = keys.saveAndFlush(new LlmApiKey(workspace, org, request, "합성 키", "합성", null,
                null, null, null, null, null, null, reader.getId()));
        grant(ResourceType.LLM_API_KEY, key.getId(), role);
        return key;
    }

    private long vm(long workspace, long request, String state) {
        return jdbc.queryForObject("insert into vms(node_id,workspace_id,org_id,request_id,name,hostname,image_id,vcpu,memory_mb,disk_gb,status) "
                + "values((select min(id) from nodes),?,?,?,'합성 VM',?,(select min(id) from os_images),1,1024,10,cast(? as vm_status)) returning id",
                Long.class, workspace, org, request, "guide-" + UUID.randomUUID(), state);
    }

    private void grant(ResourceType type, long resource, ResourceRole role) {
        grants.saveAndFlush(ResourceAccessGrant.forUser(type, resource, reader.getId(), role));
    }

    private UUID pub(String table, long id) { return SeedFixtures.publicId(jdbc, table, id); }
    private String bearer(User user) { return "Bearer " + tokens.createAccessToken(user); }
    private static JsonNode first(JsonNode response) { return response.get("reservations").get("content").get(0); }
    private JsonNode read(User user, String query) throws Exception {
        return json.readTree(mvc.perform(get(PATH + query).header("Authorization", bearer(user)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
}
