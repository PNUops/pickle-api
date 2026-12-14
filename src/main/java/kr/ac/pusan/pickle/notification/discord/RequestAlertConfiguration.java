package kr.ac.pusan.pickle.notification.discord;

import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** No default activation, credentials, schema setup or recurring task. */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration"})
@ConditionalOnProperty(name = "pickle.discord.request-alerts.enabled", havingValue = "true")
@ConditionalOnBean({RequestAlertDestinationProvider.class, RequestAlertSettings.class})
public class RequestAlertConfiguration {
    @Bean @ConditionalOnMissingBean
    RequestAlertStore requestAlertStore(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        return new RequestAlertStore(jdbc, manager);
    }

    @Bean @ConditionalOnMissingBean
    RequestAlertRenderer requestAlertRenderer(RequestAlertSettings settings) {
        return new RequestAlertRenderer(settings.consoleOrigin());
    }

    @Bean @ConditionalOnMissingBean
    RequestAlertTransport requestAlertTransport(RequestAlertDestinationProvider provider, RequestAlertRenderer renderer) {
        return new RequestAlertHttpTransport(provider, renderer);
    }

    @Bean @ConditionalOnMissingBean
    RequestAlertCandidate requestAlertCandidate(RequestAlertStore store, RequestAlertSettings settings, Clock clock) {
        return new RequestAlertCandidate(true, store, settings.binding(), clock::instant);
    }

    @Bean @ConditionalOnMissingBean
    RequestAlertDispatcher requestAlertDispatcher(RequestAlertStore store, RequestAlertSettings settings,
            RequestAlertRenderer renderer, RequestAlertTransport transport, Clock clock) {
        return new RequestAlertDispatcher(true, store, settings.binding(), renderer, transport, clock::instant);
    }
}
