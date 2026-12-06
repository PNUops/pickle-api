package kr.ac.pusan.vmnodehandoff;

import javax.sql.DataSource;
import kr.ac.pusan.pickle.config.VmFirewallPolicyProperties;
import kr.ac.pusan.pickle.networkpolicy.VmFirewallBarrierReconciler;
import kr.ac.pusan.pickle.networkpolicy.VmNetworkPolicyAdvisoryLock;
import kr.ac.pusan.pickle.networkpolicy.VmNetworkPolicyStore;
import kr.ac.pusan.pickle.networkpolicy.VmNetworkPublishedPathStore;
import kr.ac.pusan.pickle.networkpolicy.VmNodeHandoffCommand;
import kr.ac.pusan.pickle.networkpolicy.VmNodeHandoffStore;
import kr.ac.pusan.pickle.proxmox.ProxmoxClient;
import kr.ac.pusan.pickle.proxmox.ProxmoxProperties;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

/** Explicit command context with no web API, workers, Flyway or bootstrapping. */
@SpringBootConfiguration(proxyBeanMethods = false)
@ImportAutoConfiguration(DataSourceAutoConfiguration.class)
@EnableConfigurationProperties({VmFirewallPolicyProperties.class, ProxmoxProperties.class})
public class VmNodeHandoffApplication {

    @Bean
    VmNodeHandoffStore handoffStore(DataSource dataSource) {
        return new VmNodeHandoffStore(dataSource);
    }

    @Bean
    VmNodeHandoffCommand handoffCommand(DataSource dataSource, VmNodeHandoffStore store,
            VmFirewallPolicyProperties firewallProperties, ProxmoxProperties proxmoxProperties) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        ProxmoxClient proxmox = new ProxmoxClient(proxmoxProperties);
        return new VmNodeHandoffCommand(store, new VmNetworkPolicyAdvisoryLock(dataSource),
                new VmNetworkPolicyStore(jdbc), new VmNetworkPublishedPathStore(jdbc, firewallProperties),
                new VmFirewallBarrierReconciler(proxmox, firewallProperties), firewallProperties, proxmox);
    }
}
