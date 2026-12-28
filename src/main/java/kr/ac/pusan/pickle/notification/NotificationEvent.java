package kr.ac.pusan.pickle.notification;

/**
 * The notification event catalog (contract v0.5.0 {@code NotificationView.event}).
 * Each event carries its dot-namespaced id and default importance. The usage
 * threshold publisher selects console-only or parallel mail; legacy kinds
 * retain their existing frozen delivery policy. {@code VM_EXPIRY_NOTICE} renders a per-stage id
 * ({@code vm.expiry.d7} …) in the composer.
 *
 * <p>The two expiry events are published by the expiry job;
 * they are defined here so the catalog is complete from the start.</p>
 */
public enum NotificationEvent {

    LLM_USAGE_THRESHOLD("llm.usage.threshold", NotificationImportance.NORMAL),
    LLM_ACCOUNT_ALLOCATION_SHORTAGE("llm.account.allocation_shortage", NotificationImportance.NORMAL),

    GPU_UPDATE("gpu.update", NotificationImportance.NORMAL),
    GPU_REVIEW("gpu.review", NotificationImportance.HIGH),
    REQUEST_SUBMITTED("request.submitted", NotificationImportance.NORMAL),
    REQUEST_APPROVED("request.approved", NotificationImportance.NORMAL),
    REQUEST_REJECTED("request.rejected", NotificationImportance.NORMAL),
    // A resource made for someone named on another person's request. They did
    // not apply, so "your request was approved" is not true for them.
    RESOURCE_GRANTED("resource.granted", NotificationImportance.NORMAL),
    VM_CREATE_DONE("vm.create.done", NotificationImportance.NORMAL),
    VM_CREATE_FAILED("vm.create.failed", NotificationImportance.HIGH),
    VM_DELETE_ACCEPTED("vm.delete.accepted", NotificationImportance.NORMAL),
    VM_DELETE_SCHEDULED("vm.delete.scheduled", NotificationImportance.HIGH),
    VM_DELETE_CANCELED("vm.delete.canceled", NotificationImportance.NORMAL),
    VM_DELETE_FORCE("vm.delete.force", NotificationImportance.HIGH),
    VM_DELETE_COMPLETED("vm.delete.completed", NotificationImportance.NORMAL),
    DOMAIN_CONNECT_DONE("domain.connect.done", NotificationImportance.NORMAL),
    DOMAIN_CONNECT_FAILED("domain.connect.failed", NotificationImportance.HIGH),
    // Released-name reservation lifecycle (contract v0.29.0): advance notice
    // before the grace runs out, then the reclaim itself.
    DOMAIN_RESERVE_EXPIRING("domain.reserve.expiring", NotificationImportance.NORMAL),
    DOMAIN_RESERVE_RELEASED("domain.reserve.released", NotificationImportance.NORMAL),
    // An external domain has no usage period above it to expire, so its own
    // renewal deadline is what asks whether anyone still wants the name. The
    // lapse is HIGH: the records come down with it and the site stops
    // answering.
    DOMAIN_RENEWAL_DUE("domain.renewal.due", NotificationImportance.NORMAL),
    DOMAIN_RENEWAL_LAPSED("domain.renewal.lapsed", NotificationImportance.HIGH),
    // Admin takedown of a domain: the owning workspace loses its public address
    // with no reservation, and must not learn it from a dead link.
    DOMAIN_ADMIN_RELEASED("domain.admin_released", NotificationImportance.HIGH),
    CERT_FAILURE("cert.failure", NotificationImportance.HIGH),
    VM_EXPIRY_NOTICE("vm.expiry.notice", NotificationImportance.NORMAL),
    VM_EXPIRY_STOPPED("vm.expiry.stopped", NotificationImportance.HIGH),
    ANNOUNCEMENT("announcement", NotificationImportance.NORMAL),

    // Account-lifecycle events (contract v0.9.0) — pre-registered at kickoff so
    // parallel work never edits this enum concurrently.
    ACCOUNT_PASSWORD_CHANGED("account.password.changed", NotificationImportance.HIGH),
    ACCOUNT_DISABLED("account.disabled", NotificationImportance.HIGH),
    ACCOUNT_ENABLED("account.enabled", NotificationImportance.NORMAL),
    ACCOUNT_WITHDRAWN("account.withdrawn", NotificationImportance.NORMAL),
    ACCOUNT_MFA_ENROLLED("account.mfa.enrolled", NotificationImportance.HIGH),
    ACCOUNT_MFA_DISABLED("account.mfa.disabled", NotificationImportance.HIGH),
    ACCOUNT_MFA_RESET("account.mfa.reset", NotificationImportance.HIGH),
    /** An administrator corrected 직책·학번·소속 — values the holder cannot change back. */
    ACCOUNT_PROFILE_UPDATED("account.profile.updated", NotificationImportance.HIGH),
    // HIGH: "a login method was attached to your account" is exactly the
    // event someone has to see if it was not them who attached it.
    ACCOUNT_IDENTITY_LINKED("account.identity.linked", NotificationImportance.HIGH),
    WORKSPACE_DELETED("workspace.deleted", NotificationImportance.NORMAL),

    // Relay port forwarding + 교내 IP (contract v0.27.0).
    RELAY_CONTACT_LOST("relay.contact_lost", NotificationImportance.HIGH),
    RELAY_NEVER_CONTACTED("relay.never_contacted", NotificationImportance.HIGH),
    RELAY_BAND_USAGE_HIGH("relay.band_usage_high", NotificationImportance.HIGH),
    PORT_MAPPING_SUSPENDED("port_mapping.suspended", NotificationImportance.HIGH),
    PORT_MAPPING_DELETED("port_mapping.deleted", NotificationImportance.HIGH),
    CAMPUS_IP_REQUESTED("campus_ip.requested", NotificationImportance.NORMAL),
    CAMPUS_IP_STATUS_CHANGED("campus_ip.status_changed", NotificationImportance.NORMAL);

    private final String id;
    private final NotificationImportance defaultImportance;

    NotificationEvent(String id, NotificationImportance defaultImportance) {
        this.id = id;
        this.defaultImportance = defaultImportance;
    }

    public String id() {
        return id;
    }

    public NotificationImportance defaultImportance() {
        return defaultImportance;
    }

}
