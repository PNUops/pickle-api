package kr.ac.pusan.pickle.proxmox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.sql.SQLException;
import javax.sql.DataSource;
import kr.ac.pusan.pickle.support.EmbeddedPostgresConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "jobrunr.background-job-server.enabled=false")
@ActiveProfiles("test")
@Import(EmbeddedPostgresConfig.class)
class VmNodeHandoffFenceIntegrationTest {

    private static final int VMID = 909999;
    private static final URI ACTION = URI.create("https://pve.example.test/api2/json/nodes/node-a/qemu/909999/status/start");

    @Autowired DataSource dataSource;
    @Autowired VmNodeHandoffFence fence;

    @Test
    void sharedProviderDispatchBlocksExclusiveAdmissionUntilReceiptReturns() throws SQLException {
        try (var operator = dataSource.getConnection()) {
            operator.setAutoCommit(false);
            assertThat(fence.dispatch(HttpMethod.POST, ACTION, () -> {
                try {
                    assertThat(VmNodeHandoffFence.tryLockForHandoff(operator, VMID)).isFalse();
                } catch (SQLException failure) {
                    throw new AssertionError(failure);
                }
                return "native-task-receipt";
            })).isEqualTo("native-task-receipt");
            assertThat(VmNodeHandoffFence.tryLockForHandoff(operator, VMID)).isTrue();
            assertThat(fence.dispatch(HttpMethod.GET, ACTION, () -> "provider-read")).isEqualTo("provider-read");
            assertThatThrownBy(() -> fence.dispatch(HttpMethod.POST, ACTION, () -> {
                throw new AssertionError("Provider must not receive a request while admission owns the lock");
            })).isInstanceOf(ProxmoxApiException.class);
            operator.rollback();
        }
    }
}
