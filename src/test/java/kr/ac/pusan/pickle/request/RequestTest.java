package kr.ac.pusan.pickle.request;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import kr.ac.pusan.pickle.inventory.NodeRepository;
import kr.ac.pusan.pickle.inventory.CatalogStatus;
import kr.ac.pusan.pickle.inventory.VmFlavor;
import kr.ac.pusan.pickle.inventory.VmFlavorRepository;
import kr.ac.pusan.pickle.inventory.OsImage;
import kr.ac.pusan.pickle.inventory.OsImageRepository;
import kr.ac.pusan.pickle.config.ClockConfig;
import kr.ac.pusan.pickle.orgs.Org;
import kr.ac.pusan.pickle.orgs.OrgRepository;
import kr.ac.pusan.pickle.request.period.RequestPeriodPreset;
import kr.ac.pusan.pickle.request.period.RequestPeriodPresetRepository;
import kr.ac.pusan.pickle.security.JwtService;
import kr.ac.pusan.pickle.support.EmbeddedPostgresConfig;
import kr.ac.pusan.pickle.user.User;
import kr.ac.pusan.pickle.user.UserRepository;
import kr.ac.pusan.pickle.user.UserStatus;
import kr.ac.pusan.pickle.vm.Vm;
import kr.ac.pusan.pickle.vm.VmRepository;
import kr.ac.pusan.pickle.support.SeedFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

/**
 * User VM request flow per contract: creation validation matrix (workspace role,
 * the OS and spec-preset axes incl. a catalog with no ACTIVE row, spec-reason
 * rule, subdomain/domain rules), list/detail
 * visibility incl. the 403 non-member workspaceId filter, and cancel permissions
 * with the 409 double-decision guard.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresConfig.class)
class RequestTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OrgRepository orgRepository;

    @Autowired
    private OsImageRepository imageRepository;

    @Autowired
    private VmFlavorRepository flavorRepository;

    @Autowired
    private RequestPeriodPresetRepository periodRepository;

    @Autowired
    private NodeRepository nodeRepository;

    @Autowired
    private VmRepository vmRepository;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactions;

    private User requester;
    private User otherMember;
    private User member;
    private User outsider;
    private String requesterToken;
    private String otherMemberToken;
    private String memberToken;
    private String outsiderToken;
    private Org org;
    private OsImage image;
    private VmFlavor memoryFlavor;
    private VmFlavor cpuFlavor;

    @BeforeEach
    void setUp() {
        requester = ensureUser("vmr.requester@pusan.ac.kr", "신청자");
        otherMember = ensureUser("vmr.other@pusan.ac.kr", "다른 구성원");
        member = ensureUser("vmr.member@pusan.ac.kr", "구성원");
        outsider = ensureUser("vmr.outsider@pusan.ac.kr", "외부인");
        requesterToken = jwtService.createAccessToken(requester);
        otherMemberToken = jwtService.createAccessToken(otherMember);
        memberToken = jwtService.createAccessToken(member);
        outsiderToken = jwtService.createAccessToken(outsider);
        org = orgRepository.findFirstByNameOrderByIdAsc(SeedFixtures.ORG_NAME).orElseThrow();
        image = imageRepository.findAll().stream()
                .filter(t -> t.getName().equals("ubuntu-24.04") && t.getStatus() == CatalogStatus.ACTIVE)
                .findFirst().orElseThrow();
        memoryFlavor = flavorByName("highmem");
        cpuFlavor = flavorByName("highcpu");
    }

    private VmFlavor flavorByName(String name) {
        return flavorRepository.findAll().stream()
                .filter(f -> f.getName().equals(name))
                .findFirst().orElseThrow();
    }

    private RequestPeriodPreset presetByName(String name) {
        return periodRepository.findAll().stream()
                .filter(p -> p.getName().equals(name))
                .findFirst().orElseThrow();
    }

    /** Today in the timezone the end date is judged against. */
    private static LocalDate today() {
        return LocalDate.now(ClockConfig.KST);
    }

    @Test
    void defaultDiscordCandidateNeedsNoAdditionalSchemaDuringSubmission() throws Exception {
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbcTemplate.execute("drop table discord_request_alert_outbox");
            jdbcTemplate.execute("drop table discord_request_alert_destinations");
            assertThat(jdbcTemplate.queryForObject("select to_regclass('discord_request_alert_outbox')::text", String.class)).isNull();
            try {
                long workspaceId = createTeam(requesterToken, "discord-default-off-without-schema");
                assertThat(submit(requesterToken, workspaceId)).isPositive();
            } catch (Exception error) { throw new AssertionError(error); }
            assertThat(jdbcTemplate.queryForObject("select to_regclass('discord_request_alert_outbox')::text", String.class)).isNull();
            tx.setRollbackOnly();
        });
        assertThat(jdbcTemplate.queryForObject("select to_regclass('discord_request_alert_outbox')::text", String.class)).isNotNull();
    }

    @Test
    void defaultDiscordCandidateDoesNotEnqueueWithInstalledSchema() throws Exception {
        int before = jdbcTemplate.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class);
        long workspaceId = createTeam(requesterToken, "discord-default-off-with-schema");
        assertThat(submit(requesterToken, workspaceId)).isPositive();
        assertThat(jdbcTemplate.queryForObject("select count(*) from discord_request_alert_outbox", Integer.class)).isEqualTo(before);
    }

    @Test
    void createValidatesRoleImageSpecAndDomains() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-create-x1");
        addMember(requesterToken, workspaceId, member.getEmail(), "MEMBER");

        // OWNER submits with the chosen preset's specs → 201 SUBMITTED, review null
        postJson("/api/v1/requests", requesterToken, validBody(workspaceId))
                .andExpect(status().isCreated())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value("SUBMITTED"))
                .andExpect(jsonPath("$.review").value((Object) null))
                .andExpect(jsonPath("$.workspaceId").value(pub("workspaces", workspaceId).toString()))
                .andExpect(jsonPath("$.workspaceName").isNotEmpty())
                .andExpect(jsonPath("$.orgName").isNotEmpty())
                .andExpect(jsonPath("$.requesterId").value(requester.getPublicId().toString()))
                .andExpect(jsonPath("$.requesterName").value("신청자"))
                .andExpect(jsonPath("$.vm.imageId").value(image.getPublicId().toString()))
                .andExpect(jsonPath("$.vm.flavorId").value(memoryFlavor.getPublicId().toString()));

        // any member may ask — what a request costs is decided at approval,
        // and reaching the resulting VM is the access list's business
        postJson("/api/v1/requests", memberToken, validBody(workspaceId))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.requesterId").value(member.getPublicId().toString()));

        // a non-member still cannot submit, and the refusal names the remedy:
        // joining the workspace, not a rung they are missing
        postJson("/api/v1/requests", outsiderToken, validBody(workspaceId))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("WORKSPACE_MEMBERSHIP_REQUIRED"))
                .andExpect(jsonPath("$.detail").value(
                        containsString("구성원")));

        // unknown workspace / org / image → 404
        postJson("/api/v1/requests", requesterToken, with(validBody(workspaceId), "workspaceId", SeedFixtures.UNKNOWN_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        postJson("/api/v1/requests", requesterToken, with(validBody(workspaceId), "orgId", SeedFixtures.UNKNOWN_ID))
                .andExpect(status().isNotFound());
        postJson("/api/v1/requests", requesterToken, with(validBody(workspaceId), "vm.imageId", SeedFixtures.UNKNOWN_ID))
                .andExpect(status().isNotFound());
        postJson("/api/v1/requests", requesterToken, with(validBody(workspaceId), "vm.flavorId", SeedFixtures.UNKNOWN_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("해당 사양을 찾을 수 없어요."));

        // DISABLED image → 422
        OsImage disabled = imageRepository.save(new OsImage("vmr-disabled", "비활성 OS 이미지",
                "ubuntu", "24.04", "ubuntu", 1002,
                nodeRepository.findAll().getFirst().getId(), 1, 10,
                CatalogStatus.DISABLED, null));
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "vm.imageId", disabled.getPublicId()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.imageId"));

        // below the OS image's minimum disk → 422, whatever the preset offers
        postJson("/api/v1/requests", requesterToken, with(validBody(workspaceId), "vm.reqDiskGb", 5))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.reqDiskGb"))
                .andExpect(jsonPath("$.errors[0].message").value("이 OS의 최소 디스크 크기는 10GiB예요."));

        // spec above the chosen preset requires specReason (contract prose rule)
        postJson("/api/v1/requests", requesterToken, with(validBody(workspaceId), "vm.reqMemoryMb", 4096))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.specReason"));
        Map<String, Object> bigWithReason = with(
                with(validBody(workspaceId), "vm.reqMemoryMb", 4096),
                "vm.specReason", "동시 접속 부하 테스트를 위해 메모리 증설이 필요합니다.");
        postJson("/api/v1/requests", requesterToken, bigWithReason)
                .andExpect(status().isCreated());

        // the form carries no domain axis: a submitted desiredSubdomain is an
        // unknown field, ignored — nothing is reserved, and the detail no
        // longer carries the two columns the axis used to write
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "desiredSubdomain", "vmr-ignored-x1"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vm.desiredSubdomain").doesNotExist())
                .andExpect(jsonPath("$.vm.rootDomain").doesNotExist());

        // missing purpose → 422
        Map<String, Object> noPurpose = validBody(workspaceId);
        noPurpose.remove("purpose");
        postJson("/api/v1/requests", requesterToken, noPurpose)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // submissions are audit-logged
        Long audits = jdbcTemplate.queryForObject(
                "select count(*) from audit_logs where action = 'request.create' and actor_id = ?",
                Long.class, requester.getId());
        assertThat(audits).isPositive();

        // unauthenticated → 401
        mockMvc.perform(get("/api/v1/requests")).andExpect(status().isUnauthorized());
    }

    /**
     * Axis split (v0.23.0): the spec-reason baseline is the CHOSEN flavor, not
     * a per-OS default — the same numbers pass or need a reason depending on
     * which spec the body names. The disk floor stays the OS image's.
     *
     * <p>The two seeded specs are shapes rather than sizes ({@code highcpu} is
     * 2 vCPU / 1024MiB, {@code highmem} 1 vCPU / 2048MiB), so neither contains
     * the other — which is exactly what makes "the baseline is the one you
     * chose" observable in both directions.</p>
     */
    @Test
    void specReasonBaselineFollowsTheChosenFlavor() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-flavor-x1");

        // 'highcpu' as-is (2 vCPU / 1024MiB / 32GiB) → 201, no reason needed
        postJson("/api/v1/requests", requesterToken, bodyFor(workspaceId, cpuFlavor))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vm.flavorId").value(cpuFlavor.getPublicId().toString()))
                .andExpect(jsonPath("$.vm.reqVcpu").value(2));

        // each axis independently: over 'highcpu' on any one of them → reason
        postJson("/api/v1/requests", requesterToken,
                with(bodyFor(workspaceId, cpuFlavor), "vm.reqVcpu", 4))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.specReason"))
                .andExpect(jsonPath("$.errors[0].message")
                        .value("선택한 사양을 초과하려면 사유를 입력해 주세요."));
        postJson("/api/v1/requests", requesterToken,
                with(bodyFor(workspaceId, cpuFlavor), "vm.reqMemoryMb", 2048))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.specReason"));
        postJson("/api/v1/requests", requesterToken,
                with(bodyFor(workspaceId, cpuFlavor), "vm.reqDiskGb", 64))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.specReason"));

        // the very same numbers (1 / 2048 / 32) are free against 'highmem' and
        // need a reason against 'highcpu' — only the chosen spec differs
        postJson("/api/v1/requests", requesterToken, bodyFor(workspaceId, memoryFlavor))
                .andExpect(status().isCreated());
        postJson("/api/v1/requests", requesterToken,
                with(bodyFor(workspaceId, memoryFlavor), "vm.flavorId", cpuFlavor.getPublicId()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.specReason"));

        // the disk floor is the OS image's min, not the chosen spec's
        postJson("/api/v1/requests", requesterToken,
                with(bodyFor(workspaceId, cpuFlavor), "vm.reqDiskGb", 5))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.reqDiskGb"));
    }

    /**
     * 직접 적은 사양은 **바닥값을 넘을 때** 사유가 필요하다. 판정 기준이 카탈로그가
     * 아니라 고정 상수이므로, 더 큰 사양이 하나 생겨도 사유 요구가 사라지지 않는다.
     *
     * <p>직접 적었다는 것만으로 사유를 요구하지는 않는다. 바닥값은 어느 프리셋보다도
     * 작아서 프리셋으로는 요청할 수 없는 크기이고, 거기에 사유를 요구하면 작게
     * 쓰겠다는 사람에게만 문턱을 세우는 셈이 된다.</p>
     */
    @Test
    void aHandWrittenSpecNeedsAReasonOnlyAboveTheBase() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-freeform-x1");

        postJson("/api/v1/requests", requesterToken, freeformBody(workspaceId))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("vm.specReason"))
                .andExpect(jsonPath("$.errors[0].message")
                        .value("기본값보다 큰 사양을 직접 입력할 때는 사유를 적어 주세요."));

        // 사유가 있으면 어떤 사양도 가리키지 않은 채로 접수된다
        postJson("/api/v1/requests", requesterToken, with(freeformBody(workspaceId),
                "vm.specReason", "준비된 사양에 없는 3 vCPU 조합이 필요합니다."))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vm.flavorId").value((Object) null))
                .andExpect(jsonPath("$.vm.flavorName").value((Object) null))
                .andExpect(jsonPath("$.vm.specReason").isNotEmpty());

        // 바닥값 그대로면 사유 없이 접수된다
        Map<String, Object> atBase = commonBody(workspaceId);
        with(atBase, "vm.reqVcpu", 1);
        with(atBase, "vm.reqMemoryMb", 1024);
        with(atBase, "vm.reqDiskGb", 32);
        postJson("/api/v1/requests", requesterToken, atBase)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vm.flavorId").value((Object) null))
                .andExpect(jsonPath("$.vm.specReason").value((Object) null));

        // 반 GiB 단위도 바닥값을 넘으면 사유가 필요하다
        Map<String, Object> halfStep = commonBody(workspaceId);
        with(halfStep, "vm.reqVcpu", 1);
        with(halfStep, "vm.reqMemoryMb", 1536);
        with(halfStep, "vm.reqDiskGb", 32);
        postJson("/api/v1/requests", requesterToken, halfStep)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.specReason"));
    }

    /**
     * 배치는 메모리를 경성 필터로 쓴다. 어느 노드도 담을 수 없는 신청은 승인해도 배치에서
     * 멈추므로 신청 시점에 돌려보낸다. 정책 상한이 아니라 물리 상한이라 노드가 늘면 저절로
     * 넓어진다.
     */
    @Test
    void aSpecNoNodeCouldHoldIsRefused() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-capacity-x1");
        long maxNodeMemoryMb = jdbcTemplate.queryForObject(
                "select max(memory_mb) from nodes where status = 'ACTIVE'::node_status", Long.class);

        // 사유까지 붙여도 통과하지 못한다 — 물리적으로 담을 곳이 없다
        Map<String, Object> body = with(with(freeformBody(workspaceId),
                "vm.specReason", "대용량 메모리 실험이 필요합니다."),
                "vm.reqMemoryMb", (int) (maxNodeMemoryMb + 1024));
        postJson("/api/v1/requests", requesterToken, body)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("vm.reqMemoryMb"));
    }

    @Test
    void retiredFlavorIsRejectedAndBothAxesReportIndependently() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-flavor-x2");
        VmFlavor retired = flavorRepository.save(new VmFlavor("vmr-retired", "은퇴 사양", 2, 2048, 20,
                CatalogStatus.DISABLED, null, 90));

        postJson("/api/v1/requests", requesterToken, bodyFor(workspaceId, retired))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("vm.flavorId"))
                .andExpect(jsonPath("$.errors[0].message").value("지금은 선택할 수 없는 사양이에요."));

        // both axes retired → one error per axis, and the spec check is skipped
        OsImage retiredImage = imageRepository.save(new OsImage("vmr-disabled-os",
                "비활성 OS", "ubuntu", "24.04", "ubuntu", 1004,
                nodeRepository.findAll().getFirst().getId(), 1, 10,
                CatalogStatus.DISABLED, null));
        postJson("/api/v1/requests", requesterToken,
                with(bodyFor(workspaceId, retired), "vm.imageId", retiredImage.getPublicId()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors.length()").value(2))
                .andExpect(jsonPath("$.errors[0].field").value("vm.imageId"))
                .andExpect(jsonPath("$.errors[1].field").value("vm.flavorId"));
    }

    /**
     * A catalog with no ACTIVE row — what a freshly installed environment looks
     * like until an operator registers the images that actually exist on the
     * host. The wizard's OS axis must degrade to an empty list rather than an
     * error, and every way of naming an image must be refused with a stated
     * reason, so no request row can be written against an unusable image.
     */
    @Test
    void emptyOsCatalogListsNothingAndRefusesEverySubmission() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-empty-x1");
        List<OsImage> active = imageRepository.findByStatus(CatalogStatus.ACTIVE);
        assertThat(active).isNotEmpty();
        // Catalog rows are shared state across test classes on this context —
        // the ACTIVE set is restored in the finally block below.
        active.forEach(row -> row.setStatus(CatalogStatus.DISABLED));
        imageRepository.saveAll(active);
        try {
            // the OS axis of the request wizard: 200 with an empty array
            mockMvc.perform(get("/api/v1/os-images")
                            .header("Authorization", "Bearer " + requesterToken))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.length()").value(0));

            // an image that exists but is no longer selectable → 422 on the field
            postJson("/api/v1/requests", requesterToken,
                    with(validBody(workspaceId), "vm.imageId", image.getPublicId()))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.errors[0].field").value("vm.imageId"))
                    .andExpect(jsonPath("$.errors[0].message")
                            .value("지금은 선택할 수 없는 OS 이미지예요."));

            // an id that never existed → 404 with a stated reason, not a 500
            postJson("/api/v1/requests", requesterToken,
                    with(validBody(workspaceId), "vm.imageId", SeedFixtures.UNKNOWN_ID))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                    .andExpect(jsonPath("$.detail").value("해당 OS 이미지를 찾을 수 없어요."));

            // nothing to pick ⇒ the field left out entirely → 422, never a null deref
            Map<String, Object> withoutImage = validBody(workspaceId);
            @SuppressWarnings("unchecked")
            Map<String, Object> vmSpec = (Map<String, Object>) withoutImage.get("vm");
            vmSpec.remove("imageId");
            postJson("/api/v1/requests", requesterToken, withoutImage)
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.errors[0].field").value("vm.imageId"));

            // and none of the three attempts left a row behind
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from requests where workspace_id = ?", Long.class, workspaceId))
                    .isZero();
        } finally {
            active.forEach(row -> row.setStatus(CatalogStatus.ACTIVE));
            imageRepository.saveAll(active);
        }
    }

    @Test
    void resourceNameIsRequiredLengthCappedAndEchoed() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-dname-x1");

        // over 100 chars → 422 (bean validation)
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "displayName", "가".repeat(101)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("displayName"));

        // echoed in the detail
        String response = postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "displayName", "데이터분석 실습 서버"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.displayName").value("데이터분석 실습 서버"))
                .andReturn().getResponse().getContentAsString();
        long requestId = SeedFixtures.internalId(jdbcTemplate, "requests", UUID.fromString(objectMapper.readTree(response).get("id").asString()));
        mockMvc.perform(get("/api/v1/requests/" + pub("requests", requestId))
                        .header("Authorization", "Bearer " + requesterToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("데이터분석 실습 서버"));

        // the name is what the resource will be called, so a request cannot be
        // filed without one — omitted and blank are the same field error
        Map<String, Object> nameless = validBody(workspaceId);
        nameless.remove("displayName");
        postJson("/api/v1/requests", requesterToken, nameless)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("displayName"));
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "displayName", "   "))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("displayName"));
    }

    @Test
    void desiredSlugIsValidatedEchoedAndNeverRecycled() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-slug-x1");

        // desiredSlug echoed in the detail; omitted → null
        String mine = postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "vm.desiredSlug", "vmr-slug-mine"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vm.desiredSlug").value("vmr-slug-mine"))
                .andReturn().getResponse().getContentAsString();
        long mineId = SeedFixtures.internalId(jdbcTemplate, "requests", UUID.fromString(objectMapper.readTree(mine).get("id").asString()));
        postJson("/api/v1/requests", requesterToken, validBody(workspaceId))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vm.desiredSlug").value((Object) null));

        // malformed slug → 422 (bean validation pattern)
        postJson("/api/v1/requests", requesterToken, with(validBody(workspaceId), "vm.desiredSlug", "-bad-"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.desiredSlug"));
        postJson("/api/v1/requests", requesterToken, with(validBody(workspaceId), "vm.desiredSlug", "ab"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.desiredSlug"));

        // reserved word (shared with reservedSubdomains) → 422
        postJson("/api/v1/requests", requesterToken, with(validBody(workspaceId), "vm.desiredSlug", "www"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.desiredSlug"));

        // another SUBMITTED request already asks for the slug → 422
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "vm.desiredSlug", "vmr-slug-mine"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.desiredSlug"))
                .andExpect(jsonPath("$.errors[0].message").value("이미 신청 중인 호스트명이에요."));

        // an existing vms.hostname blocks the slug — even soft-deleted (never recycled)
        long vmReqId = submit(requesterToken, workspaceId);
        Vm vm = vmRepository.save(new Vm(nodeRepository.findAll().getFirst().getId(), workspaceId,
                org.getId(), vmReqId, "vmr-slug-taken", "vmr-slug-taken", image.getId(),
                image.getSshUsername(), 1, 1024, 10, null, null));
        jdbcTemplate.update(
                "update vms set deleted_at = now(), status = 'DELETED'::vm_status where id = ?",
                vm.getId());
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "vm.desiredSlug", "vmr-slug-taken"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("vm.desiredSlug"))
                .andExpect(jsonPath("$.errors[0].message").value("이미 등록된 호스트명이에요. 다른 이름을 입력해 주세요."));

        // a rejected request is terminal — its desired slug is submittable again
        User orgAdmin = userRepository.findByEmail(SeedFixtures.ORGADMIN_EMAIL).orElseThrow();
        String orgAdminToken = jwtService.createAccessToken(orgAdmin);
        postJson("/api/v1/admin/requests/" + pub("requests", mineId) + "/reject", orgAdminToken,
                Map.of("comment", "슬러그 재사용 테스트를 위해 반려합니다."))
                .andExpect(status().isOk());
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "vm.desiredSlug", "vmr-slug-mine"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.vm.desiredSlug").value("vmr-slug-mine"));
    }

    /**
     * 사용 기간은 필수다. 관리자가 등록한 기간 항목을 고르거나 종료일을 직접 적거나
     * 둘 중 하나여야 하고, 두 값이 함께 오면 어느 쪽을 기록할지 정할 수 없으므로 거부한다.
     */
    @Test
    void usagePeriodComesFromEitherAPresetOrADate() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-period-x1");
        RequestPeriodPreset term = presetByName("term");

        // 항목을 고르면 종료일은 서버가 그 항목에서 복사하고, 이름이 함께 실린다
        postJson("/api/v1/requests", requesterToken, withPreset(workspaceId, term.getPublicId()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.reqEndDate").value(term.getEndDate().toString()))
                .andExpect(jsonPath("$.periodName").value(term.getDisplayName()));

        // 직접 적었으면 가리키는 항목이 없다
        postJson("/api/v1/requests", requesterToken, validBody(workspaceId))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.periodName").value((Object) null));

        // 아무 기간도 없는 신청 → 422
        Map<String, Object> noPeriod = validBody(workspaceId);
        noPeriod.remove("reqEndDate");
        postJson("/api/v1/requests", requesterToken, noPeriod)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("reqEndDate"))
                .andExpect(jsonPath("$.errors[0].message").value("사용 종료일을 정해 주세요. 기간 제한이 필요 없으면 무기한을 선택해 주세요."));

        // 항목과 날짜를 함께 보내면 → 422
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "periodPresetId", term.getPublicId()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("reqEndDate"));

        // 존재하지 않는 항목 → 404 (워크스페이스·기관·이미지와 같은 취급)
        postJson("/api/v1/requests", requesterToken,
                withPreset(workspaceId, SeedFixtures.UNKNOWN_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("해당 사용 기간을 찾을 수 없어요."));

        // 직접 적는 종료일은 과거일 수 없고 2년을 넘을 수 없다
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "reqEndDate", today().minusDays(1).toString()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("reqEndDate"));
        postJson("/api/v1/requests", requesterToken,
                with(validBody(workspaceId), "reqEndDate", today().plusYears(2).plusDays(1).toString()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("reqEndDate"));
    }

    /**
     * 무기한은 신청 화면에서 직접 요청한다. **비어 있는 종료일이 곧 무기한인 것이
     * 아니라 그 값이 무기한이므로**, 빠뜨린 종료일과 겹치지 않게 나머지 두 필드와
     * 함께 오는 것을 막는다. 그리고 지난 항목은 행이 남아 있어도 고를 수 없다.
     */
    @Test
    void indefiniteIsAskedForDirectlyAndAnExpiredPresetIsRefused() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-period-x2");

        postJson("/api/v1/requests", requesterToken, withIndefinite(workspaceId))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.reqEndDate").value((Object) null))
                .andExpect(jsonPath("$.periodName").value((Object) null));

        // 무기한과 종료일이 함께 오면 어느 쪽을 쓸지 정할 수 없다
        postJson("/api/v1/requests", requesterToken,
                with(withIndefinite(workspaceId), "reqEndDate",
                        today().plusMonths(1).toString()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.errors[0].field").value("reqIndefinite"));

        RequestPeriodPreset expired = periodRepository.save(new RequestPeriodPreset(
                "vmr-expired", "지난 학기", today().minusDays(1), CatalogStatus.ACTIVE, 90));
        try {
            postJson("/api/v1/requests", requesterToken,
                    withPreset(workspaceId, expired.getPublicId()))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                    .andExpect(jsonPath("$.errors[0].field").value("periodPresetId"))
                    .andExpect(jsonPath("$.errors[0].message")
                            .value("지금은 신청할 수 없는 사용 기간이에요."));

            // 신청 화면의 기간 목록에도 나오지 않는다
            mockMvc.perform(get("/api/v1/request-periods")
                            .header("Authorization", "Bearer " + requesterToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[?(@.id == '%s')]".formatted(expired.getPublicId()))
                            .isEmpty());
        } finally {
            periodRepository.delete(expired);
        }
    }

    /**
     * The list answers a different question depending on whether a workspace was
     * named: unscoped it is "what did I ask for", scoped it is the workspace's
     * own record. Detail stays open to every member either way, because the
     * scoped list hands them rows they must be able to open.
     */
    @Test
    void listNarrowsToOwnRequestsUntilAWorkspaceIsNamed() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-visib-x1");
        addMember(requesterToken, workspaceId, member.getEmail(), "MEMBER");
        long first = submit(requesterToken, workspaceId);
        long second = submit(requesterToken, workspaceId);

        // Unscoped, a plain member sees what they filed themselves — nothing here.
        // A fellow member's requests belong to the workspace's own list, asked for
        // below by naming it.
        mockMvc.perform(get("/api/v1/requests").header("Authorization", "Bearer " + memberToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(0))
                .andExpect(jsonPath("$.content").isEmpty());

        // the requester's own unscoped list, newest first. Read on the two rows
        // this test just filed rather than on the total, because the account
        // carries what its sibling tests filed against the same database.
        mockMvc.perform(get("/api/v1/requests").header("Authorization", "Bearer " + requesterToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(pub("requests", second).toString()))
                .andExpect(jsonPath("$.content[1].id").value(pub("requests", first).toString()));

        // paging envelope: size=1 → two pages. Read on the scoped list, where the
        // member has rows: an envelope counted over rows the filter then dropped
        // would promise a second page that does not exist.
        mockMvc.perform(get("/api/v1/requests?size=1&workspaceId=" + pub("workspaces", workspaceId))
                        .header("Authorization", "Bearer " + memberToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.totalPages").value(2));

        // invalid paging → 422
        mockMvc.perform(get("/api/v1/requests?size=101").header("Authorization", "Bearer " + memberToken))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        // outsider sees nothing and cannot filter by this workspace
        mockMvc.perform(get("/api/v1/requests").header("Authorization", "Bearer " + outsiderToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
        mockMvc.perform(get("/api/v1/requests?workspaceId=" + pub("workspaces", workspaceId))
                        .header("Authorization", "Bearer " + outsiderToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));

        // member workspaceId + status filters
        mockMvc.perform(get("/api/v1/requests?workspaceId=" + pub("workspaces", workspaceId) + "&status=SUBMITTED")
                        .header("Authorization", "Bearer " + memberToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2));
        mockMvc.perform(get("/api/v1/requests?workspaceId=" + pub("workspaces", workspaceId) + "&status=CANCELED")
                        .header("Authorization", "Bearer " + memberToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));

        // detail: participant ok, outsider 403, unknown id 404
        mockMvc.perform(get("/api/v1/requests/" + pub("requests", first)).header("Authorization", "Bearer " + memberToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(pub("requests", first).toString()))
                .andExpect(jsonPath("$.review").value((Object) null));
        mockMvc.perform(get("/api/v1/requests/" + pub("requests", first)).header("Authorization", "Bearer " + outsiderToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        mockMvc.perform(get("/api/v1/requests/" + SeedFixtures.UNKNOWN_ID).header("Authorization", "Bearer " + requesterToken))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    @Test
    void cancelIsForRequesterOrWorkspaceManagersAndOnlyOnce() throws Exception {
        long workspaceId = createTeam(requesterToken, "vmr-cancel-x1");
        addMember(requesterToken, workspaceId, otherMember.getEmail(), "MEMBER");
        long first = submit(requesterToken, workspaceId);
        // the workspace's owner is the requester of `first`, so the second request
        // has to come from somebody else for the owner's reach to mean anything
        long second = submit(otherMemberToken, workspaceId);

        // a fellow member who did not ask, and an outsider, cannot cancel → 403
        postJson("/api/v1/requests/" + pub("requests", first) + "/cancel", otherMemberToken, Map.of())
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        postJson("/api/v1/requests/" + pub("requests", first) + "/cancel", outsiderToken, Map.of())
                .andExpect(status().isForbidden());

        // requester cancels own request → 200 CANCELED
        postJson("/api/v1/requests/" + pub("requests", first) + "/cancel", requesterToken, Map.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"));

        // second cancel → 409 REQUEST_ALREADY_DECIDED
        postJson("/api/v1/requests/" + pub("requests", first) + "/cancel", requesterToken, Map.of())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_ALREADY_DECIDED"));

        // the workspace's OWNER may cancel another member's request
        postJson("/api/v1/requests/" + pub("requests", second) + "/cancel", requesterToken, Map.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELED"));

        // unknown request → 404
        postJson("/api/v1/requests/" + SeedFixtures.UNKNOWN_ID + "/cancel", requesterToken, Map.of())
                .andExpect(status().isNotFound());

        // cancellations are audit-logged
        Long audits = jdbcTemplate.queryForObject(
                "select count(*) from audit_logs where action = 'request.cancel' and target_id in (?, ?)",
                Long.class, pub("requests", first).toString(), pub("requests", second).toString());
        assertThat(audits).isEqualTo(2);
    }

    /** A body prefilled from the chosen spec — exactly what the wizard posts. */
    private Map<String, Object> validBody(long workspaceId) {
        return bodyFor(workspaceId, memoryFlavor);
    }

    private Map<String, Object> bodyFor(long workspaceId, VmFlavor flavor) {
        Map<String, Object> body = commonBody(workspaceId);
        with(body, "vm.flavorId", flavor.getPublicId());
        with(body, "vm.reqVcpu", flavor.getVcpu());
        with(body, "vm.reqMemoryMb", flavor.getMemoryMb());
        with(body, "vm.reqDiskGb", flavor.getDiskGb());
        return body;
    }

    /** The same body asking for a period that never ends. */
    private Map<String, Object> withIndefinite(long workspaceId) {
        Map<String, Object> body = validBody(workspaceId);
        body.remove("reqEndDate");
        body.put("reqIndefinite", true);
        return body;
    }

    /** The same body with the period coming from a catalogue row instead of a date. */
    private Map<String, Object> withPreset(long workspaceId, UUID presetId) {
        Map<String, Object> body = validBody(workspaceId);
        body.remove("reqEndDate");
        body.put("periodPresetId", presetId);
        return body;
    }

    /** A body that names no spec — the numbers are written by hand. */
    private Map<String, Object> freeformBody(long workspaceId) {
        Map<String, Object> body = commonBody(workspaceId);
        with(body, "vm.reqVcpu", 3);
        with(body, "vm.reqMemoryMb", 3072);
        with(body, "vm.reqDiskGb", 32);
        return body;
    }

    /**
     * Everything a request carries whatever it asks for. The period is a plain
     * end date inside the two-year ceiling; the tests about the period itself
     * replace it.
     */
    private Map<String, Object> commonBody(long workspaceId) {
        Map<String, Object> vm = new HashMap<>();
        vm.put("imageId", image.getPublicId());
        Map<String, Object> body = new HashMap<>();
        body.put("type", "VM");
        body.put("workspaceId", pub("workspaces", workspaceId));
        body.put("orgId", org.getPublicId());
        body.put("purpose", "수업 실습용 서버");
        body.put("displayName", "실습 서버");
        body.put("reqEndDate", today().plusMonths(4).toString());
        body.put("vm", vm);
        return body;
    }

    /** Dotted keys address the nested per-type member: {@code with(body, "vm.imageId", 1)}. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> with(Map<String, Object> body, String key, Object value) {
        int dot = key.indexOf('.');
        if (dot < 0) {
            body.put(key, value);
            return body;
        }
        ((Map<String, Object>) body.get(key.substring(0, dot))).put(key.substring(dot + 1), value);
        return body;
    }

    private long submit(String token, long workspaceId) throws Exception {
        String response = postJson("/api/v1/requests", token, validBody(workspaceId))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return SeedFixtures.internalId(jdbcTemplate, "requests", UUID.fromString(objectMapper.readTree(response).get("id").asString()));
    }

    private long createTeam(String token, String slug) throws Exception {
        String body = postJson("/api/v1/workspaces", token,
                Map.of("kind", "PROJECT", "name", "테스트 워크스페이스 " + slug))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return SeedFixtures.internalId(jdbcTemplate, "workspaces", UUID.fromString(objectMapper.readTree(body).get("id").asString()));
    }

    private void addMember(String token, long workspaceId, String email, String role) throws Exception {
        jdbcTemplate.update("delete from auth_rate_limits where scope like 'workspace_invite%'");
        mockMvc.perform(post("/api/v1/workspaces/" + pub("workspaces", workspaceId) + "/invitations")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("entries", List.of(Map.of("email", email))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].outcome").value("ADDED"));
    }

    private ResultActions postJson(String uri, String token, Map<String, ?> body) throws Exception {
        return mockMvc.perform(post(uri)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private User ensureUser(String email, String name) {
        return userRepository.findByEmail(email).orElseGet(() -> {
            User user = new User(email, "{test-no-login}", name);
            user.setStatus(UserStatus.ACTIVE);
            user.setEmailVerifiedAt(Instant.now());
            return userRepository.save(user);
        });
    }

    /** The public identifier of a row this test set up through direct SQL. */
    private UUID pub(String table, long id) {
        return SeedFixtures.publicId(jdbcTemplate, table, id);
    }
}
