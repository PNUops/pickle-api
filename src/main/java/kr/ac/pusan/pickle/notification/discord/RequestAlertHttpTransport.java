package kr.ac.pusan.pickle.notification.discord;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javax.net.ssl.SSLParameters;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** No loader or scheduler: the explicitly enabled assembly supplies a destination provider. */
public final class RequestAlertHttpTransport implements RequestAlertTransport {
    static final int MAX_RESPONSE_BYTES = 65536;
    private static final Duration DEADLINE = Duration.ofSeconds(15);
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16)
                    .maxStringLength(4096).maxNumberLength(64).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private final RequestAlertDestinationProvider provider;
    private final RequestAlertRenderer renderer;
    private final Supplier<HttpClient> clientFactory;
    private final Duration deadline;
    private final LongSupplier nanoTime;
    private HttpClient client;

    public RequestAlertHttpTransport(RequestAlertDestinationProvider provider, RequestAlertRenderer renderer) {
        this(provider, renderer, RequestAlertHttpTransport::newClient, DEADLINE);
    }

    RequestAlertHttpTransport(RequestAlertDestinationProvider provider, RequestAlertRenderer renderer,
            Supplier<HttpClient> clientFactory, Duration deadline) {
        this(provider, renderer, clientFactory, deadline, System::nanoTime);
    }

    RequestAlertHttpTransport(RequestAlertDestinationProvider provider, RequestAlertRenderer renderer,
            Supplier<HttpClient> clientFactory, Duration deadline, LongSupplier nanoTime) {
        this.provider = Objects.requireNonNull(provider);
        this.renderer = Objects.requireNonNull(renderer);
        this.clientFactory = Objects.requireNonNull(clientFactory);
        this.nanoTime = Objects.requireNonNull(nanoTime);
        if (deadline.isNegative() || deadline.isZero() || deadline.compareTo(DEADLINE) > 0) {
            throw new IllegalArgumentException("Invalid request alert HTTP deadline");
        }
        this.deadline = deadline;
    }

    private static HttpClient newClient() {
        SSLParameters tls = new SSLParameters();
        tls.setEndpointIdentificationAlgorithm("HTTPS");
        return HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(3)).sslParameters(tls)
                .proxy(new ProxySelector() {
                    @Override public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
                    @Override public void connectFailed(URI uri, SocketAddress address, IOException error) { }
                }).build();
    }

    private synchronized HttpClient client() {
        if (client == null) client = Objects.requireNonNull(clientFactory.get());
        return client;
    }

    @Override public Outcome send(RequestAlertBinding expected, String content, BooleanSupplier admission) {
        if (!renderer.content().equals(content)) return Outcome.of(Kind.PRECHECK_REJECTED);
        long expires = nanoTime.getAsLong() + deadline.toNanos();
        final RequestAlertDestination destination;
        try {
            var resolved = provider.resolve(expected);
            if (resolved == null || resolved.isEmpty() || !resolved.orElseThrow().binding().equals(expected)) {
                return Outcome.of(Kind.PRECHECK_REJECTED);
            }
            destination = resolved.orElseThrow();
        } catch (RuntimeException unavailable) {
            return Outcome.of(Kind.PRECHECK_UNAVAILABLE);
        }
        final Response checked;
        try {
            checked = exchange(destination.uri(), null, expires);
        } catch (ExchangeFailure unavailable) {
            return Outcome.of(unavailable.status >= 300 && unavailable.status < 500
                    ? Kind.PRECHECK_REJECTED : Kind.PRECHECK_UNAVAILABLE);
        }
        if (checked.status == 429) return rateLimit(checked, true);
        if (checked.status >= 500) return Outcome.of(Kind.PRECHECK_UNAVAILABLE);
        if (checked.status != 200 || !checked.json || !validWebhook(checked.body, destination)) {
            return Outcome.of(Kind.PRECHECK_REJECTED);
        }
        final byte[] body;
        try {
            body = JSON.writeValueAsBytes(Map.of("content", renderer.content(),
                    "allowed_mentions", Map.of("parse", List.of())));
            // Recheck after provider resolution, any transport wait and the remote GET.
            if (!admission.getAsBoolean()) return Outcome.of(Kind.REVOKED);
        } catch (RuntimeException invalid) {
            return Outcome.of(Kind.PRECHECK_UNAVAILABLE);
        }
        if (expires - nanoTime.getAsLong() <= 0) return Outcome.of(Kind.NOT_SENT);
        final Response posted;
        try {
            posted = exchange(URI.create(destination.uri().toASCIIString() + "?wait=true"), body, expires);
        } catch (ExchangeFailure unconfirmed) {
            return Outcome.of(unconfirmed.status >= 400 && unconfirmed.status < 500 && unconfirmed.status != 429
                    ? Kind.REJECTED : Kind.UNCERTAIN);
        }
        if (posted.status == 429) return rateLimit(posted, false);
        if (posted.status >= 400 && posted.status < 500) return Outcome.of(Kind.REJECTED);
        if (posted.status != 200 || !posted.json) return Outcome.of(Kind.UNCERTAIN);
        try {
            JsonNode message = JSON.readTree(posted.body);
            String id = text(message, "id");
            if (!message.isObject() || !RequestAlertDestination.snowflake(id)
                    || !destination.channelId().equals(text(message, "channel_id"))
                    || message.has("webhook_id") && !destination.webhookId().equals(text(message, "webhook_id"))) {
                return Outcome.of(Kind.UNCERTAIN);
            }
            return Outcome.accepted(id);
        } catch (RuntimeException invalid) {
            return Outcome.of(Kind.UNCERTAIN);
        }
    }

    private static boolean validWebhook(byte[] body, RequestAlertDestination destination) {
        try {
            JsonNode value = JSON.readTree(body);
            return value.isObject() && destination.webhookId().equals(text(value, "id"))
                    && value.has("type") && value.get("type").isIntegralNumber()
                    && value.get("type").decimalValue().compareTo(BigDecimal.ONE) == 0
                    && destination.channelId().equals(text(value, "channel_id"))
                    && RequestAlertDestination.snowflake(text(value, "guild_id"))
                    && (destination.guildId() == null || destination.guildId().equals(text(value, "guild_id")));
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static String text(JsonNode value, String field) {
        return value != null && value.isObject() && value.has(field) && value.get(field).isString()
                ? value.get(field).asString() : null;
    }

    private static Outcome rateLimit(Response response, boolean precheck) {
        try {
            if (!response.json) throw new IllegalArgumentException();
            JsonNode value = JSON.readTree(response.body).get("retry_after");
            if (value == null || !value.isNumber()) throw new IllegalArgumentException();
            BigDecimal seconds = value.decimalValue();
            if (seconds.scale() < -18 || seconds.scale() > 18 || seconds.signum() < 0
                    || seconds.compareTo(BigDecimal.valueOf(Duration.ofDays(7).toSeconds())) > 0) {
                throw new IllegalArgumentException();
            }
            long nanos = seconds.movePointRight(9).setScale(0, RoundingMode.CEILING).longValueExact();
            Duration delay = Duration.ofNanos(Math.max(1_000_000L, nanos));
            return precheck ? Outcome.precheckRateLimited(delay) : Outcome.rateLimited(delay);
        } catch (RuntimeException invalid) {
            return Outcome.of(precheck ? Kind.PRECHECK_REJECTED : Kind.UNCERTAIN);
        }
    }

    private record Response(int status, boolean json, byte[] body) { }
    private static final class ExchangeFailure extends Exception {
        private final int status;
        ExchangeFailure() { this(-1); }
        ExchangeFailure(int status) { this.status = status; }
    }

    private Response exchange(URI uri, byte[] body, long expires) throws ExchangeFailure {
        CompletableFuture<HttpResponse<byte[]>> future = null;
        AtomicReference<BoundedBody> subscriber = new AtomicReference<>();
        AtomicBoolean exchangeClosed = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger statusSeen = new java.util.concurrent.atomic.AtomicInteger(-1);
        try {
            long remaining = expires - nanoTime.getAsLong();
            if (remaining <= 0) throw new ExchangeFailure();
            var builder = HttpRequest.newBuilder(uri).timeout(Duration.ofNanos(remaining))
                    .header("Accept", "application/json").header("User-Agent", "PickleRequestAlerts/1");
            if (body == null) builder.GET();
            else builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
            future = client().sendAsync(builder.build(), info -> {
                statusSeen.set(info.statusCode());
                BoundedBody bounded = new BoundedBody();
                subscriber.set(bounded);
                if (exchangeClosed.get()) bounded.cancel();
                return bounded;
            });
            remaining = expires - nanoTime.getAsLong();
            if (remaining <= 0) throw new ExchangeFailure();
            HttpResponse<byte[]> response = future.get(remaining, TimeUnit.NANOSECONDS);
            byte[] received = response.body();
            if (received == null || received.length > MAX_RESPONSE_BYTES) throw new ExchangeFailure();
            boolean json = response.headers().firstValue("Content-Type").orElse("")
                    .split(";", 2)[0].strip().equalsIgnoreCase("application/json");
            return new Response(response.statusCode(), json, received);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ExchangeFailure(statusSeen.get());
        } catch (Exception unconfirmed) {
            // Do not chain transport/parser exceptions: they may quote the credential URI.
            throw new ExchangeFailure(statusSeen.get());
        } finally {
            exchangeClosed.set(true);
            try {
                if (future != null && !future.isDone()) future.cancel(true);
            } catch (RuntimeException ignored) { }
            BoundedBody bounded = subscriber.get();
            try {
                if (bounded != null) bounded.cancel();
            } catch (RuntimeException ignored) { }
        }
    }

    /** Backpressure and a hard byte ceiling; completion waits for the complete body. */
    static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private volatile Flow.Subscription subscription;
        private volatile boolean cancelled;

        @Override public CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription value) {
            if (subscription != null) { value.cancel(); return; }
            subscription = value;
            if (cancelled || body.isDone()) value.cancel(); else value.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if (cancelled || body.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - bytes.size()) {
                    cancel();
                    body.completeExceptionally(new IllegalStateException("Request alert response exceeded its limit"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable ignored) {
            body.completeExceptionally(new IllegalStateException("Request alert response unavailable"));
        }
        @Override public void onComplete() { body.complete(bytes.toByteArray()); }
        void cancel() {
            cancelled = true;
            if (subscription != null) subscription.cancel();
            if (!body.isDone()) body.cancel(false);
        }
    }
}
