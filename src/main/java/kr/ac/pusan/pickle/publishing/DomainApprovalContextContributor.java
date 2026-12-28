package kr.ac.pusan.pickle.publishing;

import java.util.List;
import kr.ac.pusan.pickle.access.ResourceType;
import kr.ac.pusan.pickle.admin.ApprovalContextContributor;
import kr.ac.pusan.pickle.admin.dto.ApprovalContextResponse.DomainContext;
import kr.ac.pusan.pickle.request.Request;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Shows a domain reviewer the requested name and its current availability.
 * {@link DnsDomainService#issue} checks the name again at approval.
 */
@Component
public class DomainApprovalContextContributor implements ApprovalContextContributor {

    private final JdbcTemplate jdbc;
    private final DomainRepository domainRepository;
    private final kr.ac.pusan.pickle.security.institution.ResourceInstitutionPermissions permissions;

    public DomainApprovalContextContributor(JdbcTemplate jdbc, DomainRepository domainRepository,
            kr.ac.pusan.pickle.security.institution.ResourceInstitutionPermissions permissions) {
        this.jdbc = jdbc;
        this.domainRepository = domainRepository; this.permissions = permissions;
    }

    @Override
    public ResourceType type() {
        return ResourceType.DOMAIN;
    }

    @Override
    public Contribution contribute(Request request, List<Long> applicantWorkspaceIds, AuthenticatedUser actor) {
        if (request.getResourceType() != ResourceType.DOMAIN) { return new Contribution(null, null, null, null); }
        boolean reference = java.util.stream.Stream.of(
                kr.ac.pusan.pickle.security.institution.InstitutionWork.DOMAIN_REQUEST_READ,
                kr.ac.pusan.pickle.security.institution.InstitutionWork.DOMAIN_REQUEST_SUPPORT_READ,
                kr.ac.pusan.pickle.security.institution.InstitutionWork.DOMAIN_REQUEST_DECIDE)
                .anyMatch(work -> permissions.resource(actor, work, request.getOrgId(), request.getWorkspaceId(), false,
                        kr.ac.pusan.pickle.user.UserRole.SYS_VIEWER, kr.ac.pusan.pickle.user.UserRole.SYS_MANAGER,
                        kr.ac.pusan.pickle.user.UserRole.SYS_ADMIN));
        if (!reference) { return new Contribution(null, null, null, null); }
        String fqdn = jdbc.queryForObject(
                "select label || '.' || root_domain from domain_request_details where request_id = ?",
                String.class, request.getId());
        boolean available = fqdn != null && domainRepository
                .findFirstByFqdnAndStatusNot(fqdn, DomainStatus.REMOVED).isEmpty();
        return Contribution.domain(new DomainContext(fqdn, available));
    }
}
