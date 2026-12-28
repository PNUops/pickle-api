package kr.ac.pusan.pickle.mail;

import java.util.function.BooleanSupplier;

/**
 * Outbound mail port. {@link MockMailSender} (dev/test) logs and records
 * messages; {@link SmtpMailSender} (staging/prod) sends via SMTP; and
 * {@link DisabledMailSender} (isolated) refuses both paths.
 */
public interface MailSender {

    void send(MailMessage message);

    /** Checks admission after any transport wait. A denied message is never sent. */
    default boolean sendIfPermitted(MailMessage message, BooleanSupplier permitted) {
        if (!permitted.getAsBoolean()) return false;
        send(message);
        return true;
    }
}
