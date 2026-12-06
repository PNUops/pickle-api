package kr.ac.pusan.pickle.proxmox;

import java.net.URI;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;

/** Serializes handoff admission with requests that can change a Proxmox VM. */
@Component
public class VmNodeHandoffFence {

    private static final long NAMESPACE = 0x48414e4400000000L;
    private static final Pattern VM_PATH = Pattern.compile(
            "^/api2/json/nodes/([^/]+)/qemu/([0-9]+)(/.*)?$");

    private final DataSource dataSource;

    public VmNodeHandoffFence(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    <T> T dispatch(HttpMethod method, URI uri, Supplier<T> request) {
        var path = VM_PATH.matcher(uri.getPath());
        if (HttpMethod.GET.equals(method) || !path.matches()
                || "/agent/ping".equals(path.group(3))) {
            return request.get();
        }
        int vmid = Integer.parseInt(path.group(2));
        String node = path.group(1);
        Connection connection = DataSourceUtils.getConnection(dataSource);
        boolean managed = DataSourceUtils.isConnectionTransactional(connection, dataSource);
        try {
            if (!managed) {
                connection.setAutoCommit(false);
            }
            if (connection.getAutoCommit()) {
                throw new IllegalStateException("Proxmox dispatch requires a transaction-scoped handoff lock");
            }
            if (!tryLock(connection, vmid, true) || !mayDispatch(connection, vmid, node)) {
                throw new ProxmoxApiException(409, "VM 이동 중이거나 대상 노드가 변경됐어요.",
                        method + " " + uri.getPath());
            }
            return request.get();
        } catch (SQLException failure) {
            throw new ProxmoxApiException("Could not verify VM handoff ownership", failure);
        } finally {
            try {
                if (!managed && !connection.getAutoCommit()) {
                    // The private transaction holds only an advisory lock.
                    connection.rollback();
                }
            } catch (SQLException failure) {
                throw new ProxmoxApiException("Could not release VM handoff ownership check", failure);
            } finally {
                DataSourceUtils.releaseConnection(connection, dataSource);
            }
        }
    }

    public static boolean tryLockForHandoff(Connection connection, int vmid) throws SQLException {
        return tryLock(connection, vmid, false);
    }

    private static boolean tryLock(Connection connection, int vmid, boolean shared) throws SQLException {
        String sql = shared ? "select pg_try_advisory_xact_lock_shared(?)"
                : "select pg_try_advisory_xact_lock(?)";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setLong(1, NAMESPACE ^ vmid);
            try (var rows = statement.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }

    private static boolean mayDispatch(Connection connection, int vmid, String node) throws SQLException {
        try (var statement = connection.prepareStatement("""
                select not exists (
                         select 1 from vm_node_handoffs h
                          where h.vmid = ? and h.closed_at is null)
                   and not exists (
                         select 1 from vms v join nodes n on n.id = v.node_id
                          where v.proxmox_vmid = ? and n.name <> ?
                            and v.status <> 'DELETED' and v.deleted_at is null
                            and exists (select 1 from vm_node_handoffs h where h.vm_id = v.id))
                """)) {
            statement.setInt(1, vmid);
            statement.setInt(2, vmid);
            statement.setString(3, node);
            try (var rows = statement.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }
}
