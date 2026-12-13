package kr.ac.pusan.pickle.mail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/**
 * The real sender is {@code @Profile("staging","prod")}, so no integration test
 * ever constructs it: these assertions are the only thing standing between a
 * mistake here and production mail. They cover the shape of what goes on the
 * wire — multipart when there is HTML, a single text part when there is not,
 * UTF-8 throughout — and the From address the bean refuses to be built
 * without, none of it opening a connection.
 */
class SmtpMailSenderTest {

    /**
     * Captures the MimeMessage instead of connecting to an SMTP server.
     * {@code saveChanges} is what a real send does before writing the message
     * out, and it is what settles the headers being asserted below.
     */
    private static final class CapturingMailSender extends JavaMailSenderImpl {
        private final List<MimeMessage> sent = new ArrayList<>();

        @Override
        public void send(MimeMessage... messages) {
            try {
                for (MimeMessage message : messages) {
                    message.saveChanges();
                }
            } catch (jakarta.mail.MessagingException e) {
                throw new IllegalStateException(e);
            }
            sent.addAll(List.of(messages));
        }
    }

    private final CapturingMailSender javaMailSender = new CapturingMailSender();

    @Test
    void mailWithHtmlGoesOutAsMultipartCarryingBothParts() throws Exception {
        new SmtpMailSender(javaMailSender, "pickle@pusan.ac.kr")
                .send(new MailMessage("a@pusan.ac.kr", "[Pickle] 사용 종료 안내",
                        "평문 본문", "<html><body>본문</body></html>"));

        MimeMessage sent = javaMailSender.sent.getFirst();
        assertThat(sent.getContent()).isInstanceOf(MimeMultipart.class);
        assertThat(partTypes(sent))
                .anyMatch(type -> type.startsWith("text/plain"))
                .anyMatch(type -> type.startsWith("text/html"));
        assertThat(partTypes(sent)).allMatch(type -> type.toUpperCase().contains("UTF-8"));
        // a Korean subject has to survive as RFC 2047, not as raw bytes
        assertThat(sent.getSubject()).isEqualTo("[Pickle] 사용 종료 안내");
        assertThat(sent.getFrom()[0].toString()).isEqualTo("pickle@pusan.ac.kr");
        assertThat(sent.getAllRecipients()[0].toString()).isEqualTo("a@pusan.ac.kr");
    }

    /**
     * Which body landed in which part, read the way a mail client reads it.
     * Asserting the two content types alone cannot see a swapped
     * {@code setText(html, text)}: both parts still exist, both types still
     * match, and every reader gets markup as their plain text. The order
     * matters too — in multipart/alternative a client shows the last part it
     * understands, so the plain part has to come first for the HTML to win.
     */
    @Test
    void thePlainPartCarriesTheTextAndComesBeforeTheHtml() throws Exception {
        new SmtpMailSender(javaMailSender, "pickle@pusan.ac.kr")
                .send(new MailMessage("a@pusan.ac.kr", "제목",
                        "평문 본문", "<html><body>본문</body></html>"));

        List<Part> parts = parts(reparse(javaMailSender.sent.getFirst()));
        assertThat(parts).hasSize(2);
        assertThat(parts.getFirst().type()).startsWith("text/plain");
        assertThat(parts.getFirst().body()).isEqualTo("평문 본문");
        assertThat(parts.get(1).type()).startsWith("text/html");
        assertThat(parts.get(1).body()).isEqualTo("<html><body>본문</body></html>");
    }

    @Test
    void mailWithoutHtmlKeepsASingleTextPart() throws Exception {
        new SmtpMailSender(javaMailSender, "pickle@pusan.ac.kr")
                .send(MailMessage.text("a@pusan.ac.kr", "제목", "평문만"));

        assertThat(partTypes(javaMailSender.sent.getFirst()))
                .singleElement().asString().startsWith("text/plain");
    }

    @Test
    void repeatedSendsShareTenSlotsPerSecond() {
        var sender = new SmtpMailSender(javaMailSender, "sender@example.test");
        var message = MailMessage.text("recipient@example.test", "subject", "body");
        long start = System.nanoTime();

        for (int i = 0; i < 11; i++) {
            sender.send(message);
        }

        assertThat(javaMailSender.sent).hasSize(11);
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(TimeUnit.SECONDS.toNanos(1));
    }

    @Test
    void aWaitingWorkerChecksPermissionAgainBeforeEnteringSmtp() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var finishFirst = new CountDownLatch(1);
        var secondWaiting = new CountDownLatch(1);
        var checked = new CountDownLatch(1);
        var allowed = new AtomicBoolean(true);
        var attempts = new AtomicInteger();
        var transport = new JavaMailSenderImpl() {
            @Override
            public void send(MimeMessage... messages) {
                if (attempts.incrementAndGet() == 1) {
                    firstStarted.countDown();
                    try {
                        assertThat(finishFirst.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                }
            }
        };
        var sender = new SmtpMailSender(transport, "sender@example.test");
        var message = MailMessage.text("recipient@example.test", "subject", "body");

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = workers.submit(() -> sender.send(message));
            try {
                assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
                var second = workers.submit(() -> {
                    secondWaiting.countDown();
                    return sender.sendIfPermitted(message, () -> {
                        checked.countDown();
                        return allowed.get();
                    });
                });
                assertThat(secondWaiting.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(checked.await(250, TimeUnit.MILLISECONDS)).isFalse();
                allowed.set(false);
                finishFirst.countDown();
                assertThat(second.get(5, TimeUnit.SECONDS)).isFalse();
            } finally {
                finishFirst.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
        }
        assertThat(attempts).hasValue(1);
    }

    @Test
    void interruptionBeforeSmtpPreservesTheInterruptAndDoesNotSend() {
        var sender = new SmtpMailSender(javaMailSender, "sender@example.test");
        var message = MailMessage.text("recipient@example.test", "subject", "body");

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> sender.send(message)).isInstanceOf(RuntimeException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(javaMailSender.sent).isEmpty();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aBlankFromFailsTheBeanInsteadOfEveryLaterSend() {
        // Letting it through means the session default applies, which a hosted
        // sending service rejects per message: 40 notifications land FAILED and
        // the account mails, which have no retry, are simply lost.
        assertThatThrownBy(() -> new SmtpMailSender(javaMailSender, "  "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PICKLE_MAIL_FROM");
    }

    @Test
    void aBareTokenIsNotAnAddressAndFailsTheBean() {
        // The shape the removed `${spring.mail.username}` fallback produced: a
        // sending service's username is an opaque token with no @domain, not an
        // address. Strict parsing accepts a bare local part, so validation is
        // the only thing that sees it.
        assertThatThrownBy(
                () -> new SmtpMailSender(javaMailSender, "smtp-user-no-domain"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not a mail address")
                // the rejected value never reaches the startup journal
                .hasMessageNotContaining("smtp-user-no-domain")
                .hasNoCause();
    }

    @Test
    void twoAddressesFailTheBean() {
        assertThatThrownBy(() -> new SmtpMailSender(javaMailSender,
                "a@pusan.ac.kr, b@pusan.ac.kr"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("carries 2 addresses");
    }

    @Test
    void aDisplayNameSurvivesAsRfc2047RatherThanRawBytes() throws Exception {
        // The reason the sender keeps the configured string and lets the helper
        // parse it: the helper encodes the display name in its own charset, and
        // an address parsed here first would carry raw bytes into the header.
        new SmtpMailSender(javaMailSender, "피클 <no-reply@pnuops.com>")
                .send(MailMessage.text("a@pusan.ac.kr", "제목", "본문"));

        MimeMessage sent = javaMailSender.sent.getFirst();
        assertThat(sent.getHeader("From")[0]).contains("=?UTF-8?");
        assertThat(((jakarta.mail.internet.InternetAddress) sent.getFrom()[0]).getPersonal())
                .isEqualTo("피클");
    }

    @Test
    void aNormalProviderHandoffReturnsAndClosesItsTransport() {
        var provider = new ControlledProvider(false, false);
        new SmtpMailSender(provider, "sender@example.test")
                .send(MailMessage.text("recipient@example.test", "subject", "body"));

        assertThat(provider.transport.handedOff).isTrue();
        assertThat(provider.transport.closed).isTrue();
    }

    @Test
    void aProviderCloseFailureAfterHandoffIsUnknownInsteadOfRetryable() {
        var provider = new ControlledProvider(true, false);
        RuntimeException failure = catchThrowableOfType(RuntimeException.class,
                () -> new SmtpMailSender(provider, "sender@example.test")
                        .send(MailMessage.text("recipient@example.test", "subject", "body")));

        // Exercise Spring's actual sendMessage-success/close-failure wrapping path.
        assertThat(provider.transport.handedOff).isTrue();
        assertThat(provider.transport.closed).isTrue();
        assertThat(MailDeliveryFailure.classify(failure))
                .isEqualTo(new MailDeliveryFailure("MAIL_DELIVERY_UNKNOWN", false));
        assertThat(failure.getMessage()).doesNotContain("private-provider-response", "token=", "recipient@");
        assertThat(failure.getCause()).isNull();
    }

    @Test
    void aProviderTimeoutWaitingForTheDataResultIsUnknown() {
        var provider = new ControlledProvider(false, true);
        RuntimeException failure = catchThrowableOfType(RuntimeException.class,
                () -> new SmtpMailSender(provider, "sender@example.test")
                        .send(MailMessage.text("recipient@example.test", "subject", "body")));

        assertThat(provider.transport.dataSubmitted).isTrue();
        assertThat(provider.transport.handedOff).isFalse();
        assertThat(MailDeliveryFailure.classify(failure).definiteFailure()).isFalse();
        assertThat(failure.getCause()).isNull();
    }

    @Test
    void recipientPreparationFailureNeverReachesTheProviderOrCopiesTheAddress() {
        var provider = new ControlledProvider(false, false);
        RuntimeException failure = catchThrowableOfType(RuntimeException.class,
                () -> new SmtpMailSender(provider, "sender@example.test")
                        .send(MailMessage.text("private-address<bad", "subject", "body")));

        assertThat(provider.transport).isNull();
        assertThat(MailDeliveryFailure.classify(failure))
                .isEqualTo(new MailDeliveryFailure("MAIL_PREPARATION_FAILED", true));
        assertThat(failure.getMessage()).doesNotContain("private-address", "bad");
        assertThat(failure.getCause()).isNull();
    }

    /** Uses the real Spring wrapping flow with an in-memory transport; no SMTP socket opens. */
    private static final class ControlledProvider extends JavaMailSenderImpl {
        private final boolean closeFails;
        private final boolean dataResultTimesOut;
        private ControlledTransport transport;

        private ControlledProvider(boolean closeFails, boolean dataResultTimesOut) {
            this.closeFails = closeFails;
            this.dataResultTimesOut = dataResultTimesOut;
        }

        @Override
        protected Transport getTransport(Session session) {
            transport = new ControlledTransport(session, closeFails, dataResultTimesOut);
            return transport;
        }
    }

    private static final class ControlledTransport extends Transport {
        private final boolean closeFails;
        private final boolean dataResultTimesOut;
        private boolean dataSubmitted;
        private boolean handedOff;
        private boolean closed;

        private ControlledTransport(Session session, boolean closeFails, boolean dataResultTimesOut) {
            super(session, null);
            this.closeFails = closeFails;
            this.dataResultTimesOut = dataResultTimesOut;
        }

        @Override
        protected boolean protocolConnect(String host, int port, String user, String password) {
            return true;
        }

        @Override
        public void sendMessage(Message message, Address[] addresses) throws MessagingException {
            dataSubmitted = true;
            if (dataResultTimesOut) {
                throw new MessagingException("private-provider-response token=private-value",
                        new SocketTimeoutException("waiting for final DATA response"));
            }
            handedOff = true;
        }

        @Override
        public void close() throws MessagingException {
            closed = true;
            if (closeFails) throw new MessagingException("private-provider-response token=private-value");
            super.close();
        }
    }

    /** One leaf part: its content type and the body that came with it. */
    private record Part(String type, Object body) {
    }

    /**
     * Serializes the message and reads it back. On the in-memory message
     * {@code getContent()} hands back the two alternative bodies in the
     * opposite order to their own {@code Content-Type} headers — the bytes on
     * the wire are correct, the accessor is not — so a test that means to
     * check which body is in which part has to parse the bytes, exactly as a
     * receiving client does.
     */
    private static MimeMessage reparse(MimeMessage message) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        message.writeTo(bytes);
        return new MimeMessage(message.getSession(),
                new java.io.ByteArrayInputStream(bytes.toByteArray()));
    }

    /** Every leaf part in wire order, type and body captured in one walk. */
    private static List<Part> parts(MimeMessage message) throws Exception {
        List<Part> parts = new ArrayList<>();
        collectParts(message.getContent(), message.getContentType(), parts);
        return parts;
    }

    private static void collectParts(Object content, String contentType, List<Part> parts)
            throws Exception {
        if (content instanceof MimeMultipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                var part = multipart.getBodyPart(i);
                collectParts(part.getContent(), part.getContentType(), parts);
            }
        } else {
            parts.add(new Part(contentType, content));
        }
    }

    /** Content types of every leaf part, flattening nested multiparts. */
    private static List<String> partTypes(MimeMessage message) throws Exception {
        List<String> types = new ArrayList<>();
        collect(message.getContent(), message.getContentType(), types);
        return types;
    }

    private static void collect(Object content, String contentType, List<String> types)
            throws Exception {
        if (content instanceof MimeMultipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                var part = multipart.getBodyPart(i);
                collect(part.getContent(), part.getContentType(), types);
            }
        } else {
            types.add(contentType);
        }
    }
}
