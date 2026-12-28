package kr.ac.pusan.pickle.notification.discord;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class RequestAlertUnitTest {
    @Test
    void versionedSchemaHasNoSeedsAndKeepsTerminalCompletionAndClaimConstraints() throws Exception {
        try (var resource = getClass().getResourceAsStream("/db/migration/V151__discord_request_alerts.sql")) {
            assertThat(resource).isNotNull();
            String ddl = new String(resource.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(ddl).doesNotContainPattern("(?im)^\\s*(insert|update|delete|drop|alter|truncate)\\b");
            assertThat(ddl).contains("constraint uq_discord_request_alert_event_destination",
                    "constraint chk_discord_request_alert_completion", "constraint chk_discord_request_alert_claim_state",
                    "(state in ('PENDING', 'CLAIMED')) = (completed_at is null)");
        }
        assertThat(getClass().getResource("/schema/discord-request-alerts.sql")).isNull();
        try (var metadata = getClass().getResourceAsStream("/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports")) {
            assertThat(metadata).isNotNull();
            assertThat(new String(metadata.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip())
                    .isEqualTo(RequestAlertConfiguration.class.getName());
        }
    }

    @Test
    void defaultContextCreatesOnlyTheNoOpFacadeWithoutCandidateDependencies() {
        try (var context = new AnnotationConfigApplicationContext(RequestSubmittedAlerts.class)) {
            context.getBean(RequestSubmittedAlerts.class).submitted(UUID.randomUUID());
            assertThat(context.getBeansOfType(RequestAlertCandidate.class)).isEmpty();
            assertThat(context.getBeansOfType(RequestAlertStore.class)).isEmpty();
            assertThat(context.getBeansOfType(RequestAlertDispatcher.class)).isEmpty();
            assertThat(context.getBeansOfType(RequestAlertTransport.class)).isEmpty();
        }
    }

    @Test
    void disabledCandidateAndDispatcherDoNotReadClockOrStoreOrTransport() {
        var store = mock(RequestAlertStore.class);
        var transport = mock(RequestAlertTransport.class);
        var binding = new RequestAlertBinding("synthetic-operations", 1);
        java.util.function.Supplier<Instant> forbiddenClock = () -> { throw new AssertionError("Clock read"); };
        new RequestAlertCandidate(false, store, binding, forbiddenClock).submitted(UUID.randomUUID());
        new RequestAlertDispatcher(false, store, binding, new RequestAlertRenderer("https://console.example.com"),
                transport, forbiddenClock).dispatchOne();
        verifyNoInteractions(store, transport);
    }

    @Test
    void rendererContainsOnlyTheFixedSentenceAndGeneralListLink() {
        var content = new RequestAlertRenderer("https://console.example.com/").content();
        assertThat(content).isEqualTo("새로운 신청이 있어요. 관리자 화면에서 확인해 주세요.\n"
                + "https://console.example.com/admin/requests");
        assertThat(URI.create(content.split("\n")[1]).getRawQuery()).isNull();
    }

    @Test
    void untrustedConsoleOriginsAreRejectedWithoutTheirValuesOrCauses() {
        for (String origin : new String[]{"http://console.example.com", "https://u:fixture-secret@console.example.com",
                "https://console.example.com/admin/requests", "https://console.example.com/?token=fixture-secret",
                "https://console.example.com/#fragment", "https://console.example.com:443", "https://127.0.0.1"}) {
            assertThatThrownBy(() -> new RequestAlertRenderer(origin)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid request alert console origin").hasNoCause();
        }
    }

    @Test
    void invalidAcknowledgementAndRateLimitMetadataAreNeverAccepted() {
        assertThatThrownBy(() -> RequestAlertTransport.Outcome.accepted("fixture-secret"))
                .isInstanceOf(IllegalArgumentException.class).hasNoCause();
        assertThatThrownBy(() -> RequestAlertTransport.Outcome.rateLimited(java.time.Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RequestAlertBinding("https://fixture.invalid", 1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
