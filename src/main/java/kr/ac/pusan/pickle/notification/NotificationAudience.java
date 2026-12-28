package kr.ac.pusan.pickle.notification;

import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import kr.ac.pusan.pickle.llm.alert.LlmUsageAlertAccess;
import kr.ac.pusan.pickle.security.AuthenticatedUser;
import kr.ac.pusan.pickle.security.institution.InstitutionAuthorization;
import kr.ac.pusan.pickle.security.institution.InstitutionAuthorizationSource;
import kr.ac.pusan.pickle.security.institution.InstitutionWork;
import org.springframework.stereotype.Component;

/** A user's current authority filters the inbox before totals, ordering and reads. */
@Component
public class NotificationAudience {
    static final String INBOX_ROW = LlmUsageAlertAccess.notificationRead("n") + " and " + """
            (n.event <> '%s' or (
                jsonb_typeof(n.payload) = 'object' and exists (
                    select 1 from openrouter_accounts a join orgs o on o.id = a.org_id
                     where a.public_id::text = n.payload->>'accountId'
                       and o.public_id = any(?::uuid[]))))
            """.formatted(NotificationEvent.LLM_ACCOUNT_ALLOCATION_SHORTAGE.id());

    private final InstitutionAuthorization authorization;

    public NotificationAudience(InstitutionAuthorization authorization) {
        this.authorization = authorization;
    }

    String financeInstitutions(AuthenticatedUser actor) {
        return authorization.sources(actor, InstitutionWork.INSTITUTION_ACCOUNT_FINANCE_READ).stream()
                .map(InstitutionAuthorizationSource::requiredInstitutionId).filter(Objects::nonNull)
                .distinct().map(UUID::toString).collect(Collectors.joining(",", "{", "}"));
    }
}
