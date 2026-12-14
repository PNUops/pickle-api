package kr.ac.pusan.pickle.notification.discord;

import java.util.Optional;

/** Supplies an already available binding; no file/env/remote implementation is registered. */
@FunctionalInterface
public interface RequestAlertDestinationProvider {
    Optional<RequestAlertDestination> resolve(RequestAlertBinding expected);
}
