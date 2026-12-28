package kr.ac.pusan.pickle.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import kr.ac.pusan.pickle.support.EmbeddedPostgresConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Guards the API contract surface and operation identifiers.
 *
 * <p><b>1. Published spec snapshot</b> — {@code contract/openapi.yaml} (the
 * committed, generated as-built spec) must equal the springdoc runtime spec.
 * Regenerate it after any endpoint change with
 * {@code mvn test -Dtest=ContractDriftTest -Dcontract.update=true}.</p>
 *
 * <p><b>2. Implemented set</b> — the runtime must expose exactly
 * {@link #IMPLEMENTED}, nothing more, nothing less. Both directions are named
 * explicitly so a drift failure points at the exact endpoint.</p>
 *
 * <p><b>3. Operation identifiers</b> — every runtime HTTP operation must have
 * a nonblank {@code operationId}, unique across the spec.</p>
 *
 * <p>The implemented-set check compares METHOD+path pairs. The published
 * snapshot also catches changes to parameters, schemas, descriptions, and
 * error responses because it compares the entire generated YAML.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(EmbeddedPostgresConfig.class)
class ContractDriftTest {

    /** Published generated spec, relative to the module root (surefire cwd). */
    private static final Path PUBLISHED = Path.of("contract", "openapi.yaml");

    /** Contract server prefix stripped from runtime paths before comparison. */
    private static final String SERVER_PREFIX = "/api/v1";

    /** The implemented surface ("METHOD path") — runtime must expose exactly this. */
    private static final Set<String> IMPLEMENTED = Set.of(
            "GET /me/course-guidance",
            "GET /me/institution-authority",
            "GET /admin/llm/roster-account-references",
            "PUT /admin/orgs/{orgId}/operations/request-mail",
            "POST /admin/orgs/{orgId}/operations/request-mail/preview",
            "GET /requests/{requestId}/recipients/{recipientId}/cancellation-impact",
            "POST /requests/{requestId}/recipients/{recipientId}/cancel",
            "GET /admin/requests/{requestId}/recipients/{recipientId}/cancellation-impact",
            "POST /admin/requests/{requestId}/recipients/{recipientId}/cancel",
            "GET /workspaces/{workspaceId}/termination-impact",
            "GET /admin/workspaces/{workspaceId}/termination-impact",
            "GET /workspaces/{workspaceId}/invitations/{invitationId}/termination-impact",
            "GET /admin/workspaces/{workspaceId}/invitations/{invitationId}/termination-impact",
            "GET /admin/bulk-changes/previews/{previewId}",
            "GET /admin/bulk-changes/operations/{operationId}",
            "GET /admin/bulk-changes/operations",
            "GET /admin/resource-access/{resourceType}/{resourceId}",
            "POST /admin/resource-access/{resourceType}/{resourceId}",
            "POST /admin/resource-access/{resourceType}/{resourceId}/preview",
            "PATCH /admin/resource-access/{resourceType}/{resourceId}/{grantId}",
            "DELETE /admin/resource-access/{resourceType}/{resourceId}/{grantId}",
            "PATCH /admin/workspaces/{workspaceId}",
            "DELETE /admin/workspaces/{workspaceId}",
            "POST /admin/workspaces/{workspaceId}/invitations",
            "POST /admin/workspaces/{workspaceId}/invitations/preview",
            "DELETE /admin/workspaces/{workspaceId}/invitations/{invitationId}",
            "PATCH /admin/workspaces/{workspaceId}/members/{userId}",
            "DELETE /admin/workspaces/{workspaceId}/members/{userId}",
            "POST /admin/workspaces/{workspaceId}/members/{userId}/preview",
            "POST /vms/{vmId}/access/preview",
            "POST /llm-keys/{keyId}/access/preview",
            "POST /dns-domains/{domainId}/access/preview",
            "POST /gpu-allocations/{allocationId}/access/preview",
            "GET /gpus",
            "GET /gpu-allocations",
            "GET /gpu-allocations/{allocationId}",
            "GET /gpu-allocations/{allocationId}/attachment-options",
            "POST /gpu-allocations/{allocationId}/attach",
            "POST /gpu-allocations/{allocationId}/detach",
            "POST /gpu-allocations/{allocationId}/release",
            "POST /gpu-allocations/{allocationId}/extend",
            "GET /gpu-allocations/{allocationId}/access",
            "POST /gpu-allocations/{allocationId}/access",
            "PATCH /gpu-allocations/{allocationId}/access/{grantId}",
            "DELETE /gpu-allocations/{allocationId}/access/{grantId}",
            "GET /admin/gpus",
            "PATCH /admin/gpus/{gpuId}",
            "GET /admin/gpu-allocations",
            "GET /admin/gpu-allocations/{allocationId}",
            "POST /admin/gpu-allocations/{allocationId}/priority",
            "POST /admin/gpu-allocations/{allocationId}/reclaim",
            "POST /admin/gpu-allocations/{allocationId}/extend",
            "POST /admin/gpu-allocations/{allocationId}/reconcile",
            "GET /admin/gpu-reclaim-reviews",
            "POST /admin/gpu-reclaim-reviews/{reviewId}/decision",

            "POST /auth/signup",
            "POST /auth/verify-email",
            "POST /auth/resend-verification",
            "POST /auth/login",
            "POST /auth/refresh",
            "POST /auth/logout",
            "POST /auth/oauth/google/start",
            "POST /auth/oauth/google/callback",
            "POST /auth/oauth/google/complete",
            "GET /me",
            "PUT /me/profile",
            "GET /me/notification-preferences",
            "PUT /me/notification-preferences",
            "DELETE /me/identities/{provider}",
            "GET /orgs",
            "GET /os-images",
            "GET /meta/request-options",
            "GET /meta/profile-options",
            "GET /workspaces",
            "POST /workspaces",
            "GET /workspaces/{workspaceId}",
            "PATCH /workspaces/{workspaceId}",
            "DELETE /workspaces/{workspaceId}",
            "POST /workspaces/{workspaceId}/invitations",
            "GET /workspaces/{workspaceId}/invitations",
            "DELETE /workspaces/{workspaceId}/invitations/{invitationId}",
            "POST /workspaces/{workspaceId}/roster/resolve",
            "PATCH /workspaces/{workspaceId}/members/{userId}",
            "DELETE /workspaces/{workspaceId}/members/{userId}",
            "GET /resources",
            "POST /requests",
            "GET /requests",
            "GET /requests/{requestId}",
            "POST /requests/{requestId}/cancel",
            "GET /vms",
            "GET /vms/{vmId}",
            "GET /vms/{vmId}/network-policy",
            "PUT /vms/{vmId}/network-policy",
            "DELETE /vms/{vmId}",
            "GET /vms/{vmId}/access",
            "POST /vms/{vmId}/access",
            "PATCH /vms/{vmId}/access/{grantId}",
            "DELETE /vms/{vmId}/access/{grantId}",
            "POST /admin/vms/{vmId}/schedule-delete",
            "POST /admin/vms/{vmId}/cancel-scheduled-delete",
            "POST /admin/vms/{vmId}/force-delete",
            "POST /vms/{vmId}/start",
            "POST /vms/{vmId}/shutdown",
            "POST /vms/{vmId}/reboot",
            "POST /vms/{vmId}/force-stop",
            "GET /vms/{vmId}/password",
            "GET /vms/{vmId}/events",
            "GET /admin/requests",
            "GET /admin/requests/{requestId}",
            "GET /admin/requests/{requestId}/context",
            "POST /admin/vm-placement/preview",
            "GET /admin/vms/{vmId}/network-policy",
            "PUT /admin/vms/{vmId}/network-policy",
            "POST /admin/requests/{requestId}/approve",
            "POST /admin/requests/{requestId}/reject",
            "POST /admin/requests/{requestId}/recipients/{recipientId}/retry",
            "GET /admin/llm/keys",
            "GET /admin/llm/keys/{keyId}",
            "GET /admin/llm/keys/{keyId}/models",
            "GET /admin/llm/keys/{keyId}/usage",
            "PUT /admin/llm/keys/{keyId}/limits",
            "POST /admin/llm/keys/{keyId}/suspend",
            "POST /admin/llm/keys/{keyId}/resume",
            "PATCH /admin/llm/keys/{keyId}/expiry",
            "POST /admin/bulk-changes/preview",
            "POST /admin/bulk-changes",
            "GET /admin/llm/status",
            "GET /admin/llm/metrics",
            "GET /admin/llm/usage",
            "GET /admin/llm/usage/export",
            "GET /admin/llm/usage/performance",
            "GET /admin/course-reports",
            "GET /admin/course-reports/{workspaceId}",
            "GET /admin/live-usage",
            "GET /admin/live-usage/requests",
            "GET /admin/live-usage/vms/{vmId}/metrics",
            "GET /admin/performance/overview",
            "GET /admin/llm/capacity",
            "GET /admin/llm/openrouter-models",
            "GET /admin/llm/accounts",
            "POST /admin/llm/accounts",
            "GET /admin/llm/accounts/{accountId}",
            "GET /admin/llm/accounts/{accountId}/usage",
            "PATCH /admin/llm/accounts/{accountId}",
            "POST /admin/llm/accounts/{accountId}/credentials",
            "POST /admin/llm/accounts/{accountId}/credentials/staged",
            "POST /admin/llm/accounts/{accountId}/credentials/staged/activate",
            "POST /admin/llm/accounts/{accountId}/credentials/staged/cancel",
            "POST /admin/llm/accounts/{accountId}/credentials/retiring/rollback",
            "POST /admin/llm/accounts/{accountId}/credentials/retiring/finalize",
            "POST /admin/llm/accounts/{accountId}/credentials/active/delete",
            "GET /admin/orgs",
            "GET /admin/orgs/{orgId}/operations",
            "POST /admin/orgs/{orgId}/operations/preview",
            "PUT /admin/orgs/{orgId}/operations",
            "POST /admin/orgs",
            "PATCH /admin/orgs/{orgId}",
            "PATCH /admin/users/{userId}",
            "PUT /admin/users/{userId}/org-roles/{orgId}",
            "PUT /admin/users/{userId}/org-roles/{orgId}/request-mail",
            "DELETE /admin/users/{userId}/org-roles/{orgId}",
            "GET /admin/nodes",
            "PATCH /admin/nodes/{nodeId}",
            "GET /admin/os-images",
            "PATCH /admin/os-images/{imageId}",
            "GET /admin/resource-deadlines",
            "GET /admin/vms",
            // HTTP publishing (multi-domain since contract v0.29.0).
            "POST /vms/{vmId}/domains",
            "GET /domains",
            "GET /domains/{domainId}",
            "PATCH /domains/{domainId}",
            "DELETE /domains/{domainId}",
            "POST /domains/{domainId}/verify",
            "GET /admin/routes",
            "GET /admin/domains",
            "GET /admin/domains/{domainId}",
            "GET /admin/domains/{domainId}/records",
            "PATCH /admin/domains/{domainId}/renewal",
            "GET /admin/domain-roots",
            "PATCH /admin/domain-roots/{rootDomain}",
            "GET /admin/certificates",
            "POST /admin/routes/resync",
            "POST /admin/routes/{routeId}/apply",
            "POST /admin/domains/{domainId}/force-release",
            "POST /admin/domains/{domainId}/verify",
            // Notifications, announcements, audit views (contract v0.5.0).
            "GET /admin/settings",
            "PUT /admin/settings/{key}",
            "GET /notifications",
            "GET /notifications/unread-count",
            "POST /notifications/{notificationId}/read",
            "POST /notifications/read-all",
            "POST /admin/announcements",
            "GET /admin/announcements",
            "POST /admin/announcements/preview",
            "GET /admin/announcements/{announcementId}",
            "GET /admin/support-orgs",
            "GET /admin/workspaces",
            "GET /admin/workspaces/{workspaceId}",
            "GET /admin/workspaces/{workspaceId}/invitations",
            "GET /me/activity",
            "GET /admin/audit",
            "GET /admin/audit/cursor",
            // Ops dashboards, drift, tasks, expiry (contract v0.5.0).
            "GET /admin/drift-findings",
            "POST /admin/drift-findings/{findingId}/resolve",
            "GET /admin/tasks",
            "POST /admin/tasks/{taskId}/retry",
            "GET /admin/ip-allocations",
            "GET /admin/summary",
            "GET /admin/system-summary",
            "PATCH /admin/vms/{vmId}/period",
            "PATCH /admin/vms/{vmId}/gateway-block",
            "GET /admin/vms/{vmId}",
            "GET /admin/vms/{vmId}/events",
            "POST /admin/vms/{vmId}/start",
            "POST /admin/vms/{vmId}/shutdown",
            "POST /admin/vms/{vmId}/reboot",
            "POST /admin/vms/{vmId}/force-stop",
            "GET /admin/mail-deliveries",
            "GET /admin/mail-deliveries/{deliveryId}",
            "POST /admin/mail-deliveries/{deliveryId}/resend",
            "GET /admin/requests/{requestId}/notification-selection",
            "GET /admin/notifications",
            "POST /admin/notifications/{notificationId}/resend",
            // Per-VM SSH keys (contract v0.42.0) and VM settings.
            "GET /vms/{vmId}/ssh-key",
            "POST /vms/{vmId}/ssh-key",
            "POST /vms/{vmId}/ssh-key/reissue",
            "GET /vms/{vmId}/ssh-key/private-key",
            "DELETE /vms/{vmId}/ssh-key",
            "GET /vms/{vmId}/settings",
            "PATCH /vms/{vmId}/settings",
            "POST /vms/{vmId}/password/regenerate",
            // Account self-service (contract v0.9.0).
            "POST /auth/password-reset",
            "POST /auth/password-reset/confirm",
            "POST /me/withdraw",
            "PUT /me/password",
            // Admin user surface (contract v0.9.0).
            "GET /admin/users",
            "GET /admin/users/{userId}",
            "GET /admin/users/{userId}/support",
            "GET /admin/users/{userId}/support/access",
            "POST /admin/users/{userId}/profile-impact",
            "POST /admin/users/{userId}/disable",
            "POST /admin/users/{userId}/enable",
            // 2FA enrollment (contract v0.9.0).
            "POST /me/mfa/totp",
            "POST /me/mfa/totp/activate",
            "POST /me/mfa/disable",
            "POST /me/mfa/recovery-codes",
            "POST /auth/mfa",
            "POST /admin/users/{userId}/mfa-reset",
            "PATCH /admin/users/{userId}/profile",
            // Terms and consent (contract v0.9.0).
            "GET /meta/terms",
            "GET /meta/terms/{docType}",
            "GET /me/consents",
            "POST /me/consents",
            // Maintenance and contact (contract v0.9.0).
            "GET /meta/status",
            // Web terminal (contract v0.10.0).
            "POST /vms/{vmId}/terminal-sessions",
            "GET /admin/terminal-sessions",
            "POST /admin/terminal-sessions/{sessionId}/terminate",
            // Spec presets, the second request axis (contract v0.23.0).
            "GET /vm-flavors",
            "GET /admin/vm-flavors",
            "POST /admin/vm-flavors",
            "PATCH /admin/vm-flavors/{flavorId}",
            "GET /request-periods",
            "GET /admin/request-periods",
            "POST /admin/request-periods",
            "PATCH /admin/request-periods/{periodId}",
            // Relay port forwarding + 교내 IP (contract v0.27.0).
            "GET /vms/{vmId}/port-forwardings",
            "POST /vms/{vmId}/port-forwardings",
            "DELETE /vms/{vmId}/port-forwardings/{portForwardingId}",
            "GET /admin/relays",
            "POST /admin/relays/{relayId}/token",
            "GET /admin/port-mappings",
            "POST /admin/port-mappings/{mappingId}/suspend",
            "POST /admin/port-mappings/{mappingId}/unsuspend",
            "DELETE /admin/port-mappings/{mappingId}",
            "PATCH /admin/port-mappings/{mappingId}/guards",
            "GET /vms/{vmId}/campus-ip-requests",
            "POST /vms/{vmId}/campus-ip-requests",
            "DELETE /vms/{vmId}/campus-ip-requests/{requestId}",
            "GET /admin/campus-ip-requests",
            "POST /admin/campus-ip-requests/{requestId}/status",
            // Usage monitoring, read live from the hypervisor (contract v0.35.0).
            "GET /vms/{vmId}/metrics",
            "GET /admin/nodes/{nodeId}/metrics",
            "GET /admin/capacity-trend",
            // LLM API keys: the read surface and the access list.
            "GET /llm-keys",
            "GET /llm-keys/{keyId}",
            "GET /llm-keys/{keyId}/models",
            "GET /llm-keys/{keyId}/usage",
            "GET /llm-keys/{keyId}/bodies",
            "GET /llm-keys/{keyId}/bodies/{bodyId}",
            "PATCH /llm-keys/{keyId}",
            "POST /llm-keys/{keyId}/token",
            "POST /llm-keys/{keyId}/revoke",
            "GET /llm-keys/{keyId}/access",
            "POST /llm-keys/{keyId}/access",
            "PATCH /llm-keys/{keyId}/access/{grantId}",
            "DELETE /llm-keys/{keyId}/access/{grantId}",

            // Names issued on their own, with no VM. A separate root from
            // /domains because those are scoped through the VM they publish and
            // one operationId cannot be scoped to two access lists.
            "GET /dns-domains",
            "POST /dns-domains/{domainId}/revive",
            "GET /dns-domains/{domainId}",
            "DELETE /dns-domains/{domainId}",
            "POST /dns-domains/{domainId}/renew",
            "GET /dns-domains/{domainId}/records",
            "PUT /dns-domains/{domainId}/records",
            "GET /dns-domains/{domainId}/access",
            "POST /dns-domains/{domainId}/access",
            "PATCH /dns-domains/{domainId}/access/{grantId}",
            "DELETE /dns-domains/{domainId}/access/{grantId}",
            // 공지사항: the public board and its management surface.
            "GET /notices",
            "GET /notices/{noticeId}",
            "GET /notices/{noticeId}/images/{imageId}",
            "GET /admin/notices",
            "GET /admin/notices/{noticeId}",
            "POST /admin/notices",
            "PATCH /admin/notices/{noticeId}",
            "DELETE /admin/notices/{noticeId}",
            "POST /admin/notices/{noticeId}/images",
            "DELETE /admin/notices/{noticeId}/images/{imageId}",

            "GET /source-policy-presets/campus",
            "GET /domains/{domainId}/source-policy",
            "PUT /domains/{domainId}/source-policy",
            "GET /vms/{vmId}/port-forwardings/{portForwardingId}/source-policy",
            "PUT /vms/{vmId}/port-forwardings/{portForwardingId}/source-policy",
            "GET /admin/routes/{routeId}/source-policy",
            "PUT /admin/routes/{routeId}/source-policy",
            "GET /admin/port-mappings/{mappingId}/source-policy",
            "PUT /admin/port-mappings/{mappingId}/source-policy");

    private static final Set<String> HTTP_METHODS =
            Set.of("get", "put", "post", "delete", "options", "head", "patch", "trace");

    @Autowired
    private MockMvc mockMvc;

    @Test
    void publishedSpecMatchesRuntime() throws Exception {
        JsonNode runtime = fetchRuntimeSpec();
        String canonical = toCanonicalYaml(toPublishedSpec(runtime));

        if (Boolean.getBoolean("contract.update")) {
            Files.createDirectories(PUBLISHED.getParent());
            Files.writeString(PUBLISHED, canonical);
        }

        assertThat(PUBLISHED)
                .as("published spec contract/openapi.yaml — regenerate with -Dcontract.update=true")
                .exists();
        assertThat(Files.readString(PUBLISHED))
                .as("contract/openapi.yaml is stale — regenerate with -Dcontract.update=true")
                .isEqualTo(canonical);
    }

    @Test
    void capacityWindowBoundsRemainRequiredDateTimeQueryParameters() throws Exception {
        JsonNode parameters = fetchRuntimeSpec().path("paths").path("/api/v1/admin/llm/capacity")
                .path("get").path("parameters");
        Map<String, JsonNode> byName = new TreeMap<>();
        parameters.forEach(parameter -> byName.put(parameter.path("name").asText(), parameter));
        assertThat(byName).containsKeys("from", "to");
        for (String name : List.of("from", "to")) {
            JsonNode parameter = byName.get(name);
            assertThat(parameter.path("in").asText()).isEqualTo("query");
            assertThat(parameter.path("required").asBoolean()).isTrue();
            assertThat(parameter.path("schema").path("type").asText()).isEqualTo("string");
            assertThat(parameter.path("schema").path("format").asText()).isEqualTo("date-time");
        }
    }

    @Test
    void presenceAwareFinancialAndChatChangesAllowOmissionButRejectNullInTheirPublishedTypes() throws Exception {
        JsonNode schemas=fetchRuntimeSpec().path("components").path("schemas");
        JsonNode limits=schemas.path("AdminLlmKeyLimitsRequest");
        assertThat(limits.path("required").toString()).doesNotContain("creditLimit","chatEnabled");
        assertThat(limits.path("properties").path("creditLimit").path("type").toString()).doesNotContain("null");
        assertThat(limits.path("properties").path("chatEnabled").path("type").toString()).doesNotContain("null");
        assertThat(schemas.path("AdminBulkLlmKeyLimitsChange").path("properties").path("creditLimit").path("type").toString()).doesNotContain("null");
        assertThat(limits.path("properties").path("rpm").path("type").toString()).contains("null");
        assertThat(limits.path("properties").path("passthroughEndpoints").path("type").toString()).contains("null");
    }

    @Test
    void accountFinanceProjectionIsOptionalButAvailableCreditsKeepRequiredFreshness() throws Exception {
        JsonNode schemas = fetchRuntimeSpec().path("components").path("schemas");
        JsonNode account = schemas.path("OpenRouterAccountResponse");
        assertThat(account.path("required").toString()).contains("financeVisible").doesNotContain("credits");
        assertThat(account.path("properties").path("credits").toString()).contains("OpenRouterAccountCreditsResponse","null");
        JsonNode credits = schemas.path("OpenRouterAccountCreditsResponse");
        assertThat(credits.path("required").toString())
                .contains("freshness", "keysFreshness");
        assertThat(credits.path("properties").path("totalCredits").path("type").toString())
                .contains("number", "null");
        assertThat(credits.path("properties").path("balance").path("type").toString())
                .contains("number", "null");
        assertThat(credits.path("properties").has("managementKey")).isFalse();
        assertThat(credits.path("properties").has("credentialEnc")).isFalse();
    }

    @Test
    void llmLimitPressureReasonPublishesTheExactGatewayVocabulary() throws Exception {
        JsonNode reason = fetchRuntimeSpec().path("components").path("schemas")
                .path("LlmLimitPressureResponse").path("properties").path("reason");
        List<String> values = new ArrayList<>();
        reason.path("enum").forEach(value -> values.add(value.asText()));
        assertThat(values).containsExactly("quota_exhausted", "credit_exhausted",
                "rate_limit_requests", "rate_limit_tokens", "rate_limit_concurrency");
    }

    @Test
    void savedBulkLimitsKeepCreditOptionalAndNonNullableWithoutLosingClearableFields() throws Exception {
        JsonNode schemas = fetchRuntimeSpec().path("components").path("schemas");
        JsonNode limits = schemas.path("AdminBulkLlmKeyLimitsChange");
        JsonNode credit = limits.path("properties").path("creditLimit");
        assertThat(credit.path("type").toString()).contains("number").doesNotContain("null");
        assertThat(limits.path("required").toString()).doesNotContain("creditLimit");
        for (String field : List.of("rpm", "tpm", "concurrency", "dailyTokens")) {
            assertThat(limits.path("properties").path(field).path("type").toString()).contains("null");
        }
        assertThat(limits.path("properties").path("creditLimitReset").path("anyOf").toString()).contains("null");
        for (String hidden : List.of("rpmSet", "tpmSet", "creditLimitSet", "empty")) {
            assertThat(limits.path("properties").has(hidden)).isFalse();
        }
        JsonNode preview = schemas.path("AdminBulkChangePreviewResponse");
        assertThat(preview.path("required").toString()).contains("previewId", "createdAt", "expiresAt", "items");
        assertThat(preview.path("properties").path("consumedOperationId").path("type").toString()).contains("null");
        assertThat(schemas.path("AdminBulkChangeOperationResponse").path("required").toString())
                .contains("operationId", "previewId", "committedAt", "result", "effects", "observations");
    }

    @Test
    void runtimeExposesExactlyTheImplementedSet() throws Exception {
        assertThat(endpointsOf(fetchRuntimeSpec(), SERVER_PREFIX))
                .as("springdoc runtime spec path+method set vs the implemented set")
                .isEqualTo(new TreeSet<>(IMPLEMENTED));
    }

    @Test
    void accessChangeActionPublishesItsOwnExactMutationVocabulary() throws Exception {
        JsonNode schemas = fetchRuntimeSpec().path("components").path("schemas");
        assertThat(schemas.path("ResourceAccessChangePreviewRequest").path("properties").path("action")
                .path("$ref").asText()).isEqualTo("#/components/schemas/ResourceAccessChangeAction");
        List<String> values = new ArrayList<>();
        schemas.path("ResourceAccessChangeAction").path("enum").forEach(value -> values.add(value.asText()));
        assertThat(values).containsExactly("ADD", "UPDATE", "REMOVE");
    }

    @Test
    void runtimeOperationsHaveDistinctNonblankIds() throws Exception {
        assertThat(operationIdIssues(fetchRuntimeSpec()))
                .as("runtime OpenAPI operationIds")
                .isEmpty();
    }

    @Test
    void userSupportSchemasDoNotReplaceExistingActionsOrMemberships() throws Exception {
        JsonNode schemas = fetchRuntimeSpec().path("components").path("schemas");
        assertThat(schemas.path("Action").path("enum").toString()).isEqualTo("[\"ACCEPT\",\"DROP\"]");
        assertThat(schemas.path("AdminUserProfileImpactAction").path("enum").toString())
                .isEqualTo("[\"PROFILE\",\"ENABLE\"]");
        assertThat(schemas.path("Membership").path("properties").has("workspaceKind")).isTrue();
        assertThat(schemas.path("Membership").path("properties").has("resourceCounts")).isFalse();
        assertThat(schemas.path("AdminUserSupportMembership").path("properties").has("resourceCounts")).isTrue();
    }

    @Test
    void operationIdValidationRejectsMissingBlankAndDuplicateIds() {
        assertThat(operationIdIssues(operationIdFixture("getThing", "createThing"))).isEmpty();
        assertThat(operationIdIssues(operationIdFixture(null, "createThing")))
                .containsExactly("GET /things has no operationId");
        assertThat(operationIdIssues(operationIdFixture("getThing", "  ")))
                .containsExactly("POST /things has no operationId");
        assertThat(operationIdIssues(operationIdFixture("getThing", "getThing")))
                .containsExactly("POST /things duplicates operationId getThing from GET /things");
    }

    private static JsonNode operationIdFixture(String getId, String postId) {
        ObjectNode spec = new ObjectMapper().createObjectNode();
        ObjectNode route = spec.putObject("paths").putObject("/things");
        ObjectNode get = route.putObject("get");
        if (getId != null) {
            get.put("operationId", getId);
        }
        route.putObject("post").put("operationId", postId);
        return spec;
    }

    private static List<String> operationIdIssues(JsonNode spec) {
        Map<String, String> firstOperationById = new TreeMap<>();
        List<String> issues = new ArrayList<>();
        for (Iterator<Map.Entry<String, JsonNode>> paths = spec.path("paths").properties().iterator();
                paths.hasNext(); ) {
            Map.Entry<String, JsonNode> path = paths.next();
            for (Iterator<Map.Entry<String, JsonNode>> operations =
                    path.getValue().properties().iterator(); operations.hasNext(); ) {
                Map.Entry<String, JsonNode> operation = operations.next();
                if (!HTTP_METHODS.contains(operation.getKey().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                String location = operation.getKey().toUpperCase(Locale.ROOT) + " " + path.getKey();
                JsonNode idNode = operation.getValue().path("operationId");
                if (!idNode.isTextual() || idNode.asText().isBlank()) {
                    issues.add(location + " has no operationId");
                    continue;
                }
                String id = idNode.asText();
                String first = firstOperationById.putIfAbsent(id, location);
                if (first != null) {
                    issues.add(location + " duplicates operationId " + id + " from " + first);
                }
            }
        }
        return issues;
    }

    /**
     * Published-spec convention: path keys are server-relative and the prefix
     * lives in {@code servers[0].url} — matching how typed clients (the console
     * openapi-fetch client) key operations on unprefixed literals and prepend
     * the base URL themselves.
     */
    private static JsonNode toPublishedSpec(JsonNode runtime) {
        com.fasterxml.jackson.databind.node.ObjectNode spec = runtime.deepCopy();
        com.fasterxml.jackson.databind.node.ObjectNode strippedPaths =
                spec.objectNode();
        JsonNode paths = spec.path("paths");
        for (Iterator<Map.Entry<String, JsonNode>> it = paths.properties().iterator(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            String path = entry.getKey();
            if (path.startsWith(SERVER_PREFIX)) {
                path = path.substring(SERVER_PREFIX.length());
            }
            strippedPaths.set(path, entry.getValue());
        }
        spec.set("paths", strippedPaths);
        com.fasterxml.jackson.databind.node.ArrayNode servers = spec.arrayNode();
        servers.add(spec.objectNode().put("url", SERVER_PREFIX));
        spec.set("servers", servers);
        return spec;
    }

    private JsonNode fetchRuntimeSpec() throws Exception {
        String runtimeJson = mockMvc.perform(get("/api/v1/openapi"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return new ObjectMapper().readTree(runtimeJson);
    }

    /**
     * Serializes the spec as YAML with alphabetically ordered keys so the
     * published file is byte-stable across regenerations (array order — e.g.
     * parameter lists — is preserved as emitted by springdoc).
     */
    private static String toCanonicalYaml(JsonNode spec) throws Exception {
        YAMLMapper yaml = new YAMLMapper();
        yaml.configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        Object tree = new ObjectMapper().convertValue(spec, Object.class);
        return yaml.writeValueAsString(tree);
    }

    /** Extracts "METHOD path" pairs, normalizing away {@code stripPrefix}. */
    private static Set<String> endpointsOf(JsonNode spec, String stripPrefix) {
        Set<String> endpoints = new TreeSet<>();
        JsonNode paths = spec.path("paths");
        for (Iterator<Map.Entry<String, JsonNode>> it = paths.properties().iterator(); it.hasNext(); ) {
            Map.Entry<String, JsonNode> entry = it.next();
            String path = entry.getKey();
            if (!stripPrefix.isEmpty() && path.startsWith(stripPrefix)) {
                path = path.substring(stripPrefix.length());
            }
            for (Iterator<String> methods = entry.getValue().fieldNames(); methods.hasNext(); ) {
                String method = methods.next();
                if (HTTP_METHODS.contains(method.toLowerCase(Locale.ROOT))) {
                    endpoints.add(method.toUpperCase(Locale.ROOT) + " " + path);
                }
            }
        }
        return endpoints;
    }
}
