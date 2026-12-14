package kr.ac.pusan.pickle.notification.discord;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.autoconfigure.AutoConfigurations;

class RequestAlertAssemblyTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(RequestSubmittedAlerts.class)
            .withConfiguration(AutoConfigurations.of(RequestAlertConfiguration.class));

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.context.annotation.Profile("request-alert-assembly-unit")
    static class OrdinaryProviderConfiguration {
        @org.springframework.context.annotation.Bean
        RequestAlertDestinationProvider provider() { return expected -> Optional.of(RequestAlertHttpTransportTest.destination()); }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.context.annotation.Profile("request-alert-assembly-unit")
    static class OrdinarySettingsConfiguration {
        @org.springframework.context.annotation.Bean
        RequestAlertSettings settings() {
            return new RequestAlertSettings(RequestAlertHttpTransportTest.BINDING, "https://console.example.com");
        }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.context.annotation.Profile("request-alert-assembly-unit")
    static class OrdinaryDependenciesConfiguration {
        @org.springframework.context.annotation.Bean RequestAlertStore store() { return mock(RequestAlertStore.class); }
        @org.springframework.context.annotation.Bean Clock clock() { return Clock.fixed(Instant.EPOCH, ZoneOffset.UTC); }
    }

    @Test void ordinaryProviderAndSettingsConfigurationsWorkInEitherDeclarationOrder() {
        for (boolean providerFirst : new boolean[]{true, false}) {
            Class<?> first = providerFirst ? OrdinaryProviderConfiguration.class : OrdinarySettingsConfiguration.class;
            Class<?> second = providerFirst ? OrdinarySettingsConfiguration.class : OrdinaryProviderConfiguration.class;
            runner.withInitializer(context -> context.getEnvironment().setActiveProfiles("request-alert-assembly-unit"))
                    .withPropertyValues("pickle.discord.request-alerts.enabled=true")
                    .withUserConfiguration(first, second, OrdinaryDependenciesConfiguration.class)
                    .run(app -> {
                        assertThat(app).hasNotFailed().hasSingleBean(RequestAlertDestinationProvider.class)
                                .hasSingleBean(RequestAlertSettings.class).hasSingleBean(RequestAlertCandidate.class)
                                .hasSingleBean(RequestAlertDispatcher.class).hasSingleBean(RequestAlertTransport.class);
                        assertThat(org.springframework.test.util.ReflectionTestUtils
                                .getField(app.getBean(RequestAlertTransport.class), "client")).isNull();
                        verifyNoInteractions(app.getBean(RequestAlertStore.class));
                    });
        }
    }

    @Test void absentOrFalseFlagRequiresNoStoreSchemaClockProviderClientOrTask() {
        for (String value : new String[]{"false", ""}) {
            var context = value.isEmpty() ? runner : runner.withPropertyValues("pickle.discord.request-alerts.enabled=false");
            context.run(app -> {
                assertThat(app).hasNotFailed();
                app.getBean(RequestSubmittedAlerts.class).submitted(UUID.randomUUID());
                assertThat(app).doesNotHaveBean(RequestAlertStore.class).doesNotHaveBean(RequestAlertCandidate.class)
                        .doesNotHaveBean(RequestAlertTransport.class).doesNotHaveBean(RequestAlertDispatcher.class);
            });
        }
    }

    @Test void enabledFlagWithoutAnExplicitProviderStillDoesNoWork() {
        runner.withPropertyValues("pickle.discord.request-alerts.enabled=true")
                .withBean(RequestAlertSettings.class, () -> new RequestAlertSettings(RequestAlertHttpTransportTest.BINDING,
                        "https://console.example.com"))
                .run(app -> {
                    assertThat(app).hasNotFailed();
                    app.getBean(RequestSubmittedAlerts.class).submitted(UUID.randomUUID());
                    assertThat(app).doesNotHaveBean(RequestAlertStore.class).doesNotHaveBean(RequestAlertDispatcher.class);
                });
    }

    @Test void disabledFlagDoesNotResolveEvenConfiguredLazyCredentialOrClockPorts() {
        AtomicInteger touched = new AtomicInteger();
        runner.withPropertyValues("pickle.discord.request-alerts.enabled=false")
                .withBean(RequestAlertSettings.class, () -> new RequestAlertSettings(RequestAlertHttpTransportTest.BINDING,
                        "https://console.example.com"))
                .withBean(RequestAlertDestinationProvider.class, () -> { touched.incrementAndGet(); throw new AssertionError("Provider constructed"); },
                        definition -> definition.setLazyInit(true))
                .withBean(Clock.class, () -> { touched.incrementAndGet(); throw new AssertionError("Clock constructed"); },
                        definition -> definition.setLazyInit(true))
                .run(app -> {
                    assertThat(app).hasNotFailed();
                    app.getBean(RequestSubmittedAlerts.class).submitted(UUID.randomUUID());
                    assertThat(touched).hasValue(0);
                });
    }

    @Test void explicitlyEnabledAssemblyIsIdleUntilManualDispatchAndUsesInjectedFakeHttp() {
        var store = mock(RequestAlertStore.class);
        var client = new RequestAlertHttpTransportTest.FakeClient()
                .reply(200, RequestAlertHttpTransportTest.metadata()).reply(200, RequestAlertHttpTransportTest.ack());
        Clock clock = Clock.fixed(Instant.parse("2026-12-14T00:00:00Z"), ZoneOffset.UTC);
        UUID event = UUID.randomUUID();
        var claim = new RequestAlertStore.Claim(event, UUID.randomUUID(), RequestAlertHttpTransportTest.BINDING, 1);
        when(store.claim(any(), any())).thenReturn(Optional.of(claim), Optional.empty());
        when(store.permitted(any(), any(), any())).thenReturn(true);
        RequestAlertDestinationProvider provider = expected -> Optional.of(RequestAlertHttpTransportTest.destination());
        runner.withPropertyValues("pickle.discord.request-alerts.enabled=true")
                .withBean(RequestAlertDestinationProvider.class, () -> provider)
                .withBean(RequestAlertSettings.class, () -> new RequestAlertSettings(RequestAlertHttpTransportTest.BINDING,
                        "https://console.example.com"))
                .withBean(RequestAlertStore.class, () -> store)
                .withBean(Clock.class, () -> clock)
                .withBean(RequestAlertTransport.class, () -> new RequestAlertHttpTransport(provider,
                        RequestAlertHttpTransportTest.RENDERER, () -> client, java.time.Duration.ofSeconds(15)))
                .run(app -> {
                    assertThat(app).hasNotFailed().hasSingleBean(RequestAlertCandidate.class)
                            .hasSingleBean(RequestAlertDispatcher.class);
                    verifyNoInteractions(store);
                    assertThat(client.requests).isEmpty();
                    app.getBean(RequestSubmittedAlerts.class).submitted(event);
                    verify(store).enqueue(event, RequestAlertHttpTransportTest.BINDING, clock.instant());
                    assertThat(client.requests).isEmpty();
                    app.getBean(RequestAlertDispatcher.class).dispatchOne();
                    app.getBean(RequestAlertDispatcher.class).dispatchOne();
                    assertThat(client.requests).hasSize(2);
                    verify(store).finish(claim, RequestAlertTransport.Outcome.accepted(RequestAlertHttpTransportTest.MESSAGE), clock.instant());
                });
    }

    @Test void enabledDefaultHttpAdapterDoesNotConstructAClientOrResolveCredentialsWhileIdle() {
        AtomicInteger resolved = new AtomicInteger();
        var store = mock(RequestAlertStore.class);
        runner.withPropertyValues("pickle.discord.request-alerts.enabled=true")
                .withBean(RequestAlertDestinationProvider.class, () -> expected -> {
                    resolved.incrementAndGet(); throw new AssertionError("Idle credential resolution");
                })
                .withBean(RequestAlertSettings.class, () -> new RequestAlertSettings(RequestAlertHttpTransportTest.BINDING,
                        "https://console.example.com"))
                .withBean(RequestAlertStore.class, () -> store)
                .withBean(Clock.class, Clock::systemUTC)
                .run(app -> {
                    assertThat(app).hasNotFailed();
                    var transport = app.getBean(RequestAlertTransport.class);
                    assertThat(transport).isInstanceOf(RequestAlertHttpTransport.class);
                    assertThat(org.springframework.test.util.ReflectionTestUtils.getField(transport, "client")).isNull();
                    assertThat(resolved).hasValue(0);
                    verifyNoInteractions(store);
                });
    }
}
