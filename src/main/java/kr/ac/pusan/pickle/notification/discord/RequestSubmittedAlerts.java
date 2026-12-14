package kr.ac.pusan.pickle.notification.discord;

import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** The ordinary application has no candidate bean and performs no additional work. */
@Service
public class RequestSubmittedAlerts {
    private final ObjectProvider<RequestAlertCandidate> candidates;

    public RequestSubmittedAlerts(ObjectProvider<RequestAlertCandidate> candidates) {
        this.candidates = candidates;
    }

    public void submitted(UUID requestId) {
        RequestAlertCandidate candidate = candidates.getIfAvailable();
        if (candidate != null) candidate.submitted(requestId);
    }
}
