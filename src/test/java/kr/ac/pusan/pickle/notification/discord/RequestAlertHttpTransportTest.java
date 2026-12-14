package kr.ac.pusan.pickle.notification.discord;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;

/** Every exchange is delivered by a fake client/subscriber, with no sockets or database. */
class RequestAlertHttpTransportTest {
    static final RequestAlertBinding BINDING = new RequestAlertBinding("synthetic-operations", 1);
    static final String CHANNEL = "2".repeat(18);
    static final String GUILD = "3".repeat(18);
    static final String MESSAGE = "4".repeat(18);
    static final String WEBHOOK_ID = "1".repeat(18);
    static final String TOKEN = "synthetic-token-" + "x".repeat(48);
    static final String WEBHOOK = "https://discord.com/api/webhooks/" + WEBHOOK_ID + "/" + TOKEN;
    static final RequestAlertRenderer RENDERER = new RequestAlertRenderer("https://console.example.com");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    static RequestAlertDestination destination() {
        return new RequestAlertDestination(BINDING, WEBHOOK, CHANNEL, GUILD);
    }

    static String metadata() {
        return JSON.writeValueAsString(Map.of("id", WEBHOOK_ID, "type", 1, "channel_id", CHANNEL,
                "guild_id", GUILD, "token", TOKEN));
    }

    static String ack() { return JSON.writeValueAsString(Map.of("id", MESSAGE, "channel_id", CHANNEL)); }

    static RequestAlertHttpTransport adapter(FakeClient client) {
        return new RequestAlertHttpTransport(expected -> Optional.of(destination()), RENDERER,
                () -> client, Duration.ofSeconds(15));
    }

    @Test void constructorIsLazyAndInvalidDestinationsAreRedacted() {
        AtomicInteger created = new AtomicInteger();
        new RequestAlertHttpTransport(expected -> Optional.of(destination()), RENDERER,
                () -> { created.incrementAndGet(); throw new AssertionError("Real client construction"); }, Duration.ofSeconds(15));
        assertThat(created).hasValue(0);
        assertThat(destination().toString()).isEqualTo("RequestAlertDestination[redacted]");
        for (String url : List.of(WEBHOOK + "?wait=true", WEBHOOK + "#x", WEBHOOK.replace("https:", "http:"),
                WEBHOOK.replace("discord.com/", "discord.com:443/"), WEBHOOK.replace("discord.com", "other.example.com"),
                WEBHOOK.replace("discord.com", "user:secret@discord.com"), WEBHOOK + "/", WEBHOOK.replace(TOKEN, "%78".repeat(32)))) {
            assertThatThrownBy(() -> new RequestAlertDestination(BINDING, url, CHANNEL, GUILD))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid request alert destination")
                    .hasNoCause();
        }
    }

    @Test void successRequiresGetThenPostAndOnlyTheFixedPayloadIsSent() {
        var client = new FakeClient().reply(200, metadata()).reply(200, ack());
        AtomicInteger admission = new AtomicInteger();
        var outcome = adapter(client).send(BINDING, RENDERER.content(), () -> {
            assertThat(client.requests).hasSize(1); admission.incrementAndGet(); return true;
        });
        assertThat(outcome.kind()).isEqualTo(RequestAlertTransport.Kind.ACCEPTED);
        assertThat(outcome.messageId()).isEqualTo(MESSAGE);
        assertThat(client.requests).hasSize(2);
        assertThat(client.requests.getFirst().method()).isEqualTo("GET");
        assertThat(client.requests.getFirst().uri().getRawQuery()).isNull();
        HttpRequest post = client.requests.get(1);
        assertThat(post.method()).isEqualTo("POST");
        assertThat(post.uri().getRawQuery()).isEqualTo("wait=true");
        var body = JSON.readTree(requestBody(post));
        assertThat(body.get("content").asString()).isEqualTo(RENDERER.content());
        assertThat(body.get("allowed_mentions").get("parse").size()).isZero();
        assertThat(body.size()).isEqualTo(2);
        assertThat(post.timeout().orElseThrow()).isLessThanOrEqualTo(Duration.ofSeconds(15));
        assertThat(admission).hasValue(1);
    }

    @Test void providerBindingAndContentAreVerifiedBeforeAnyHttp() {
        var client = new FakeClient();
        var wrong = new RequestAlertDestination(new RequestAlertBinding("synthetic-other", 2), WEBHOOK, CHANNEL, GUILD);
        var adapter = new RequestAlertHttpTransport(expected -> Optional.of(wrong), RENDERER,
                () -> client, Duration.ofSeconds(15));
        assertThat(adapter.send(BINDING, RENDERER.content(), () -> true).kind())
                .isEqualTo(RequestAlertTransport.Kind.PRECHECK_REJECTED);
        assertThat(adapter(client).send(BINDING, "unapproved private text @everyone", () -> true).kind())
                .isEqualTo(RequestAlertTransport.Kind.PRECHECK_REJECTED);
        assertThat(client.requests).isEmpty();
    }

    @Test void invalidWrongForgedOrForbiddenGetNeverPosts() {
        List<String> bad = List.of("not json", "{}", "[]", metadata().replace(WEBHOOK_ID, "9".repeat(18)),
                metadata().replace(CHANNEL, "9".repeat(18)), metadata().replace(GUILD, "9".repeat(18)),
                metadata().replace("\"type\":1", "\"type\":3"),
                metadata().replace("\"type\":1", "\"type\":4294967297"),
                "{\"id\":\"" + WEBHOOK_ID + "\",\"id\":\"" + WEBHOOK_ID + "\"}");
        for (String body : bad) {
            var client = new FakeClient().reply(200, body);
            assertThat(adapter(client).send(BINDING, RENDERER.content(), () -> true).kind())
                    .isEqualTo(RequestAlertTransport.Kind.PRECHECK_REJECTED);
            assertThat(client.requests).hasSize(1);
        }
        for (int status : new int[]{302, 400, 401, 403, 404}) {
            var client = new FakeClient().reply(status, "{}");
            assertThat(adapter(client).send(BINDING, RENDERER.content(), () -> true).kind())
                    .isEqualTo(RequestAlertTransport.Kind.PRECHECK_REJECTED);
            assertThat(client.requests).hasSize(1);
        }
        var wrongType = new FakeClient().nonJson(metadata());
        assertThat(adapter(wrongType).send(BINDING, RENDERER.content(), () -> true).kind())
                .isEqualTo(RequestAlertTransport.Kind.PRECHECK_REJECTED);
        assertThat(wrongType.requests).hasSize(1);
    }

    @Test void revocationAfterGetPreventsPost() {
        var client = new FakeClient().reply(200, metadata());
        assertThat(adapter(client).send(BINDING, RENDERER.content(), () -> false).kind())
                .isEqualTo(RequestAlertTransport.Kind.REVOKED);
        assertThat(client.requests).hasSize(1);
    }

    @Test void fractionalRateLimitsArePreservedForPrecheckAndPost() {
        var get = new FakeClient().reply(429, "{\"retry_after\":1.25}");
        var getResult = adapter(get).send(BINDING, RENDERER.content(), () -> true);
        assertThat(getResult.kind()).isEqualTo(RequestAlertTransport.Kind.PRECHECK_RATE_LIMITED);
        assertThat(getResult.retryAfter()).isEqualTo(Duration.ofMillis(1250));
        assertThat(get.requests).hasSize(1);
        var post = new FakeClient().reply(200, metadata()).reply(429, "{\"retry_after\":0.1250000001}");
        var postResult = adapter(post).send(BINDING, RENDERER.content(), () -> true);
        assertThat(postResult.kind()).isEqualTo(RequestAlertTransport.Kind.RATE_LIMITED);
        assertThat(postResult.retryAfter()).isEqualTo(Duration.ofNanos(125000001));
        assertThat(adapter(new FakeClient().reply(429, "{\"retry_after\":0}")).send(BINDING, RENDERER.content(), () -> true)
                .retryAfter()).isEqualTo(Duration.ofMillis(1));
        for (String value : List.of("-1", "604801", "\"NaN\"", "1e999999", "null")) {
            assertThat(adapter(new FakeClient().reply(429, "{\"retry_after\":" + value + "}"))
                    .send(BINDING, RENDERER.content(), () -> true).kind()).isEqualTo(RequestAlertTransport.Kind.PRECHECK_REJECTED);
        }
    }

    @Test void lostPostResponseAndWrongOrMissingAcknowledgementAreUncertain() {
        for (String body : List.of("{}", "not json", ack().replace(CHANNEL, "9".repeat(18)), ack().replace(MESSAGE, "invalid"))) {
            var client = new FakeClient().reply(200, metadata()).reply(200, body);
            assertThat(adapter(client).send(BINDING, RENDERER.content(), () -> true).kind())
                    .isEqualTo(RequestAlertTransport.Kind.UNCERTAIN);
            assertThat(client.requests).hasSize(2);
        }
        for (int status : new int[]{302, 500, 503}) {
            assertThat(adapter(new FakeClient().reply(200, metadata()).reply(status, "{}"))
                    .send(BINDING, RENDERER.content(), () -> true).kind()).isEqualTo(RequestAlertTransport.Kind.UNCERTAIN);
        }
        var lost = new FakeClient().reply(200, metadata()).fail();
        var outcome = adapter(lost).send(BINDING, RENDERER.content(), () -> true);
        assertThat(outcome.kind()).isEqualTo(RequestAlertTransport.Kind.UNCERTAIN);
        assertThat(outcome.toString()).doesNotContain(TOKEN, WEBHOOK, "response secret");
        assertThat(adapter(new FakeClient().fail()).send(BINDING, RENDERER.content(), () -> true).kind())
                .isEqualTo(RequestAlertTransport.Kind.PRECHECK_UNAVAILABLE);
        assertThat(adapter(new FakeClient().reply(200, metadata()).nonJson(ack()))
                .send(BINDING, RENDERER.content(), () -> true).kind()).isEqualTo(RequestAlertTransport.Kind.UNCERTAIN);
    }

    @Test void permanentPostRejectionsDoNotRetryInsideTheAdapter() {
        for (int status : new int[]{400, 401, 403, 404}) {
            var client = new FakeClient().reply(200, metadata()).reply(status, "private response secret");
            assertThat(adapter(client).send(BINDING, RENDERER.content(), () -> true).kind())
                    .isEqualTo(RequestAlertTransport.Kind.REJECTED);
            assertThat(client.requests).hasSize(2);
        }
        for (boolean post : new boolean[]{false, true}) {
            var client = new FakeClient();
            if (post) client.reply(200, metadata());
            client.slow(403);
            var result = new RequestAlertHttpTransport(expected -> Optional.of(destination()), RENDERER,
                    () -> client, Duration.ofMillis(150)).send(BINDING, RENDERER.content(), () -> true);
            assertThat(result.kind()).isEqualTo(post ? RequestAlertTransport.Kind.REJECTED
                    : RequestAlertTransport.Kind.PRECHECK_REJECTED);
        }
    }

    @Test void oversizedAndSlowBodiesAreBoundedThroughSubscriberCompletion() {
        var oversized = new FakeClient().reply(200, "x".repeat(65537));
        assertThat(adapter(oversized).send(BINDING, RENDERER.content(), () -> true).kind())
                .isEqualTo(RequestAlertTransport.Kind.PRECHECK_UNAVAILABLE);
        assertThat(oversized.subscriptions.getFirst().cancelled).isTrue();
        var postOversized = new FakeClient().reply(200, metadata()).reply(200, "x".repeat(65537));
        assertThat(adapter(postOversized).send(BINDING, RENDERER.content(), () -> true).kind())
                .isEqualTo(RequestAlertTransport.Kind.UNCERTAIN);
        assertThat(postOversized.subscriptions.getLast().cancelled).isTrue();
        String boundary = ack() + " ".repeat(65536 - ack().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        assertThat(adapter(new FakeClient().reply(200, metadata()).reply(200, boundary))
                .send(BINDING, RENDERER.content(), () -> true).kind()).isEqualTo(RequestAlertTransport.Kind.ACCEPTED);
        for (boolean post : new boolean[]{false, true}) {
            var client = new FakeClient();
            if (post) client.reply(200, metadata());
            client.slow();
            long start = System.nanoTime();
            var result = new RequestAlertHttpTransport(expected -> Optional.of(destination()), RENDERER,
                    () -> client, Duration.ofMillis(150)).send(BINDING, RENDERER.content(), () -> true);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
            assertThat(result.kind()).isEqualTo(post ? RequestAlertTransport.Kind.UNCERTAIN : RequestAlertTransport.Kind.PRECHECK_UNAVAILABLE);
            assertThat(client.subscriptions.getLast().cancelled).isTrue();
        }
    }

    @Test void newStoreAndDispatcherDoNotReplayLostPostWrongAckOrInterruptedClaim() {
        for (boolean wrongAck : new boolean[]{false, true}) {
            FixtureState durable = new FixtureState();
            var client = new FakeClient().reply(200, metadata());
            if (wrongAck) client.reply(200, ack().replace(CHANNEL, "9".repeat(18))); else client.fail();
            dispatch(new FixtureStore(durable), adapter(client)).dispatchOne();
            assertThat(durable.state).isEqualTo("UNCERTAIN");
            dispatch(new FixtureStore(durable), adapter(client)).dispatchOne();
            assertThat(client.requests).hasSize(2);
        }
        FixtureState interrupted = new FixtureState();
        interrupted.state = "CLAIMED";
        var client = new FakeClient();
        dispatch(new FixtureStore(interrupted), adapter(client)).dispatchOne();
        assertThat(interrupted.state).isEqualTo("UNCERTAIN");
        assertThat(client.requests).isEmpty();
    }

    @Test void acknowledgedHttpThenFailedResultWriteIsNotReplayedByANewDispatcher() {
        FixtureState durable = new FixtureState(); durable.failAckWrite = true;
        var client = new FakeClient().reply(200, metadata()).reply(200, ack());
        dispatch(new FixtureStore(durable), adapter(client)).dispatchOne();
        assertThat(durable.state).isEqualTo("UNCERTAIN");
        dispatch(new FixtureStore(durable), adapter(client)).dispatchOne();
        assertThat(client.requests).hasSize(2);
    }

    @Test void getAndPostShareOneDeadlineAndExpiredGetCannotStartPost() {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var client = new FakeClient().reply(200, metadata()).reply(200, ack());
        client.onReply = request -> { if ("GET".equals(request.method())) clock.addAndGet(Duration.ofSeconds(6).toNanos()); };
        var adapter = new RequestAlertHttpTransport(expected -> Optional.of(destination()), RENDERER,
                () -> client, Duration.ofSeconds(15), clock::get);
        assertThat(adapter.send(BINDING, RENDERER.content(), () -> true).kind()).isEqualTo(RequestAlertTransport.Kind.ACCEPTED);
        assertThat(client.requests.getFirst().timeout().orElseThrow()).isEqualTo(Duration.ofSeconds(15));
        assertThat(client.requests.get(1).timeout().orElseThrow()).isEqualTo(Duration.ofSeconds(9));

        var expiredClock = new java.util.concurrent.atomic.AtomicLong();
        var expired = new FakeClient().reply(200, metadata());
        expired.onReply = request -> expiredClock.set(Duration.ofSeconds(15).toNanos());
        var expiredAdapter = new RequestAlertHttpTransport(expected -> Optional.of(destination()), RENDERER,
                () -> expired, Duration.ofSeconds(15), expiredClock::get);
        assertThat(expiredAdapter.send(BINDING, RENDERER.content(), () -> true).kind())
                .isEqualTo(RequestAlertTransport.Kind.PRECHECK_UNAVAILABLE);
        assertThat(expired.requests).hasSize(1);

        var waitingClock = new java.util.concurrent.atomic.AtomicLong();
        var waiting = new FakeClient().reply(200, metadata());
        var waitingAdapter = new RequestAlertHttpTransport(expected -> Optional.of(destination()), RENDERER,
                () -> waiting, Duration.ofSeconds(15), waitingClock::get);
        assertThat(waitingAdapter.send(BINDING, RENDERER.content(), () -> {
            waitingClock.set(Duration.ofSeconds(15).toNanos()); return true;
        }).kind()).isEqualTo(RequestAlertTransport.Kind.NOT_SENT);
        assertThat(waiting.requests).hasSize(1);
    }

    @Test void bodyHandlerCreatedAfterExchangeCleanupStillCancelsItsSubscription() {
        for (boolean post : new boolean[]{false, true}) {
            var client = new FakeClient();
            if (post) client.reply(200, metadata());
            client.late();
            assertThat(adapter(client).send(BINDING, RENDERER.content(), () -> true).kind())
                    .isEqualTo(post ? RequestAlertTransport.Kind.UNCERTAIN : RequestAlertTransport.Kind.PRECHECK_UNAVAILABLE);
            assertThat(client.lateBodies).hasSize(1);
            client.lateBodies.getFirst().run();
            assertThat(client.subscriptions.getLast().cancelled).isTrue();
            assertThat(client.subscriptions.getLast().delivered).isFalse();
            assertThat(client.requests).hasSize(post ? 2 : 1);
        }
    }

    private RequestAlertDispatcher dispatch(RequestAlertStore store, RequestAlertTransport transport) {
        return new RequestAlertDispatcher(true, store, BINDING, RENDERER, transport, Instant::now);
    }

    /** Port-level restart fixture; real transaction/claim atomicity has separate PostgreSQL tests. */
    static class FixtureState { String state = "PENDING"; boolean failAckWrite; }
    static class FixtureStore extends RequestAlertStore {
        final FixtureState state;
        FixtureStore(FixtureState state) { super(mock(JdbcTemplate.class), mock(PlatformTransactionManager.class)); this.state = state; }
        @Override public Optional<Claim> claim(RequestAlertBinding binding, Instant now) {
            if ("CLAIMED".equals(state.state)) { state.state = "UNCERTAIN"; return Optional.empty(); }
            if (!"PENDING".equals(state.state)) return Optional.empty();
            state.state = "CLAIMED";
            return Optional.of(new Claim(UUID.randomUUID(), UUID.randomUUID(), binding, 1));
        }
        @Override public boolean permitted(Claim claim, RequestAlertBinding binding, Instant now) { return true; }
        @Override public void finish(Claim claim, RequestAlertTransport.Outcome outcome, Instant now) {
            if (outcome.kind() == RequestAlertTransport.Kind.ACCEPTED && state.failAckWrite) throw new IllegalStateException("synthetic DB failure");
            state.state = outcome.kind() == RequestAlertTransport.Kind.ACCEPTED ? "SENT" : outcome.kind().name();
        }
    }

    static byte[] requestBody(HttpRequest request) {
        var result = new java.io.ByteArrayOutputStream();
        var done = new CompletableFuture<byte[]>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer buffer) {
                byte[] value = new byte[buffer.remaining()]; buffer.get(value); result.writeBytes(value);
            }
            @Override public void onError(Throwable error) { done.completeExceptionally(error); }
            @Override public void onComplete() { done.complete(result.toByteArray()); }
        });
        return done.join();
    }

    static final class Step {
        final int status; final byte[] body; final boolean slow; final boolean fail; final boolean late;
        String contentType = "application/json";
        Step(int status, String body, boolean slow, boolean fail) { this(status, body, slow, fail, false); }
        Step(int status, String body, boolean slow, boolean fail, boolean late) {
            this.status=status; this.body=body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            this.slow=slow; this.fail=fail; this.late=late;
        }
    }
    static final class FakeSubscription implements Flow.Subscription {
        final HttpResponse.BodySubscriber<?> subscriber; final Step step;
        boolean delivered; boolean cancelled;
        FakeSubscription(HttpResponse.BodySubscriber<?> subscriber, Step step) { this.subscriber=subscriber; this.step=step; }
        @Override public void request(long count) {
            if (delivered || cancelled || step.slow) return;
            delivered=true; subscriber.onNext(List.of(ByteBuffer.wrap(step.body)));
            if (!cancelled) subscriber.onComplete();
        }
        @Override public void cancel() { cancelled=true; }
    }

    static final class FakeClient extends HttpClient {
        final Queue<Step> steps = new ArrayDeque<>();
        final List<HttpRequest> requests = new ArrayList<>();
        final List<FakeSubscription> subscriptions = new ArrayList<>();
        final List<Runnable> lateBodies = new ArrayList<>();
        java.util.function.Consumer<HttpRequest> onReply = request -> { };
        FakeClient reply(int status, String body) { steps.add(new Step(status, body, false, false)); return this; }
        FakeClient slow() { steps.add(new Step(200, "", true, false)); return this; }
        FakeClient slow(int status) { steps.add(new Step(status, "", true, false)); return this; }
        FakeClient fail() { steps.add(new Step(0, "", false, true)); return this; }
        FakeClient late() { steps.add(new Step(200, "{}", false, false, true)); return this; }
        FakeClient nonJson(String body) {
            var step = new Step(200, body, false, false); step.contentType = "text/plain"; steps.add(step); return this;
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            requests.add(request); Step step = steps.remove();
            if (step.fail) return CompletableFuture.failedFuture(new IOException("response secret " + WEBHOOK));
            HttpHeaders headers = HttpHeaders.of(Map.of("Content-Type", List.of(step.contentType)), (a,b)->true);
            var info = new HttpResponse.ResponseInfo() {
                @Override public int statusCode() { return step.status; }
                @Override public HttpHeaders headers() { return headers; }
                @Override public Version version() { return Version.HTTP_1_1; }
            };
            if (step.late) {
                lateBodies.add(() -> {
                    var late = handler.apply(info);
                    var subscription = new FakeSubscription(late, step); subscriptions.add(subscription);
                    late.onSubscribe(subscription);
                });
                return new CompletableFuture<>() {
                    @Override public HttpResponse<T> get(long timeout, TimeUnit unit) throws java.util.concurrent.TimeoutException {
                        throw new java.util.concurrent.TimeoutException("synthetic header wait");
                    }
                };
            }
            var subscriber = handler.apply(info);
            var subscription = new FakeSubscription(subscriber, step); subscriptions.add(subscription);
            subscriber.onSubscribe(subscription);
            CompletableFuture<HttpResponse<T>> response = subscriber.getBody().toCompletableFuture().thenApply(body -> new HttpResponse<T>() {
                @Override public int statusCode() { return step.status; }
                @Override public HttpRequest request() { return request; }
                @Override public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
                @Override public HttpHeaders headers() { return headers; }
                @Override public T body() { return body; }
                @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
                @Override public URI uri() { return request.uri(); }
                @Override public Version version() { return Version.HTTP_1_1; }
            });
            onReply.accept(request);
            return response;
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h, HttpResponse.PushPromiseHandler<T> p) { return sendAsync(r,h); }
        @Override public <T> HttpResponse<T> send(HttpRequest r, HttpResponse.BodyHandler<T> h) { throw new AssertionError("Synchronous HTTP"); }
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.of(Duration.ofSeconds(3)); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { throw new AssertionError("No real SSL context"); }
        @Override public SSLParameters sslParameters() { return new SSLParameters(); }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
    }
}
