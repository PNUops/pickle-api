package kr.ac.pusan.pickle.networkpolicy;

import java.util.UUID;
import kr.ac.pusan.vmnodehandoff.VmNodeHandoffApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** Internal CLI. Never forwards operator arguments to Spring. */
public final class VmNodeHandoffMain {

    private VmNodeHandoffMain() { }

    public static void main(String[] args) {
        try {
            validateArgs(args);
            try (ConfigurableApplicationContext context = new SpringApplicationBuilder(
                    VmNodeHandoffApplication.class).web(WebApplicationType.NONE).run()) {
                VmNodeHandoffStore store = context.getBean(VmNodeHandoffStore.class);
                store.requireDatabase(args[0], args[1]);
                if ("check-idle".equals(args[2])) {
                    store.requireIdle();
                    System.out.println("VM node handoff: no open claims");
                    return;
                }
                VmNodeHandoffCommand command = context.getBean(VmNodeHandoffCommand.class);
                UUID id = UUID.fromString(args[3]);
                switch (args[2]) {
                    case "prepare" -> command.prepare(id, UUID.fromString(args[4]), UUID.fromString(args[5]));
                    case "begin" -> command.begin(id);
                    case "record" -> command.record(id, args[4]);
                    case "finish" -> command.finish(id);
                    case "cancel" -> command.cancel(id);
                    case "cancel-failed" -> command.cancelFailed(id);
                    case "begin-rollback" -> command.beginRollback(id);
                    case "record-rollback" -> command.recordRollback(id, args[4]);
                    case "finish-rollback" -> command.finishRollback(id);
                    case "resolve-no-dispatch" -> command.resolveNoDispatch(id);
                    case "resolve-failed-rollback" -> command.resolveFailedRollback(id);
                    case "resolve-late-forward" -> command.resolveLateForwardFailure(id);
                    case "resolve-late-rollback" -> command.resolveLateRollbackFailure(id);
                    case "begin-late-rollback" -> command.beginLateRollback(id);
                    case "status" -> { }
                    default -> throw new IllegalArgumentException("Unknown VM handoff command");
                }
                System.out.println("VM node handoff: " + command.status(id));
            }
        } catch (IllegalArgumentException invalid) {
            System.err.println("Usage: VmNodeHandoffMain DB_NAME DB_SYSTEM_ID check-idle"
                    + " | DB_NAME DB_SYSTEM_ID COMMAND OP_UUID [VM_UUID TARGET_NODE_UUID | UPID]");
            System.exit(2);
        } catch (RuntimeException failure) {
            System.err.println("VM node handoff stopped (" + failure.getClass().getSimpleName()
                    + "). Read status and the native task before resuming.");
            System.exit(1);
        }
    }

    private static void validateArgs(String[] args) {
        if (args.length < 3 || !args[0].matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,62}")
                || !args[1].matches("[0-9]{1,20}")) {
            throw new IllegalArgumentException("Database identity and command are required");
        }
        if ("check-idle".equals(args[2]) && args.length == 3) {
            return;
        }
        int expected = switch (args[2]) {
            case "prepare" -> 6;
            case "record", "record-rollback", "resolve-no-dispatch", "resolve-late-forward", "resolve-late-rollback",
                    "begin-late-rollback" -> 5;
            case "begin", "finish", "cancel", "cancel-failed", "begin-rollback", "finish-rollback",
                    "resolve-failed-rollback", "status" -> 4;
            default -> throw new IllegalArgumentException("Unknown VM handoff command");
        };
        if (args.length != expected) {
            throw new IllegalArgumentException("Wrong number of handoff arguments");
        }
        UUID.fromString(args[3]);
        if ("prepare".equals(args[2])) {
            UUID.fromString(args[4]);
            UUID.fromString(args[5]);
        }
        if ("resolve-no-dispatch".equals(args[2]) && !"DISPATCH_CALLER_CLOSED".equals(args[4])) {
            throw new IllegalArgumentException("The native dispatch caller must be closed before reconciliation");
        }
        if (("resolve-late-forward".equals(args[2]) || "resolve-late-rollback".equals(args[2])
                    || "begin-late-rollback".equals(args[2]))
                && !"NATIVE_STORAGE_VERIFIED".equals(args[4])) {
            throw new IllegalArgumentException("The operator must verify the native task and VM storage first");
        }
    }
}
