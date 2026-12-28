package com.stock.crawler.util;

import com.stock.crawler.exception.ProviderCircuitOpenException;
import com.stock.crawler.exception.ProviderRateLimitException;
import java.io.IOException;
import java.io.InterruptedIOException;
import com.stock.crawler.exception.RequestBudgetExceededException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Call;
import okhttp3.Callback;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** HTTP utility with per-operation deadlines, restricted retries, and provider cooldowns. */
public final class HttpUtils {

    private static final Logger log = LoggerFactory.getLogger(HttpUtils.class);

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build();

    private static final String DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";

    /** GBK charset used by Tencent Finance responses. */
    public static final Charset GBK = Charset.forName("GBK");

    private static final long RETRY_DELAY_MS = 250L;
    private static final long RISK_CONTROL_BODY_PEEK_BYTES = 4096L;
    private static final Duration DEFAULT_RATE_LIMIT_COOLDOWN = Duration.ofMinutes(5);
    private static final Duration RISK_CONTROL_COOLDOWN = Duration.ofMinutes(30);
    private static final Duration CIRCUIT_OPEN_DURATION = Duration.ofSeconds(60);
    private static final int CIRCUIT_FAILURE_THRESHOLD = 3;
    private static final long EASTMONEY_MIN_INTERVAL_MS =
            Long.getLong("stockcrawler.eastmoney.minIntervalMs", 2000L);
    private static final boolean SEPARATE_PUSH2_THROTTLE =
            Boolean.getBoolean("stockcrawler.eastmoney.separatePush2Throttle");
    private static final boolean SEPARATE_DATACENTER_THROTTLE =
            Boolean.getBoolean("stockcrawler.eastmoney.separateDatacenterThrottle");
    private static final Map<String, Long> COOLDOWN_UNTIL_MS = new ConcurrentHashMap<>();
    private static final Map<String, CircuitState> CIRCUIT_STATES = new ConcurrentHashMap<>();
    private static volatile LongSupplier currentTimeMs = System::currentTimeMillis;

    private HttpUtils() {}

    /** Executes a GET request with the compatibility policy. */
    public static String get(String url) throws IOException {
        return get(url, null, CrawlerRequestPolicy.legacyDefault());
    }

    /** Executes a GET request with headers and the compatibility policy. */
    public static String get(String url, Map<String, String> headers) throws IOException {
        return get(url, headers, CrawlerRequestPolicy.legacyDefault());
    }

    /** Executes a GET request with explicit timeout and attempt bounds. */
    public static String get(
            String url,
            Map<String, String> headers,
            CrawlerRequestPolicy policy) throws IOException {
        Request.Builder builder = defaultGetBuilder(url);
        addHeaders(builder, headers);
        return new String(executeBytes(builder.build(), url, policy), StandardCharsets.UTF_8);
    }

    /** Executes an EastMoney GET through the shared EastMoney throttle. */
    public static String getEastMoney(String url, Map<String, String> headers) throws IOException {
        return getEastMoney(url, headers, CrawlerRequestPolicy.legacyDefault());
    }

    /** Executes an EastMoney GET with explicit timeout and attempt bounds. */
    public static String getEastMoney(
            String url,
            Map<String, String> headers,
            CrawlerRequestPolicy policy) throws IOException {
        Request request = eastMoneyRequest(url, headers);
        var route = EastMoneyProfileRoute.forRequest(request.url(), headers, policy);
        if (route != null) {
            return route.fetch(request, selected -> new String(
                    executeBytes(selected, selected.url().toString(), policy), StandardCharsets.UTF_8));
        }
        return new String(executeBytes(request, url, policy), StandardCharsets.UTF_8);
    }

    private static Request eastMoneyRequest(String url, Map<String, String> headers) {
        Request.Builder builder = defaultGetBuilder(url)
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", "https://quote.eastmoney.com/");
        addHeaders(builder, headers);
        return builder.build();
    }

    /** Only the standalone basic-info lookup opts into an alternate attempt within its original budget. */
    public static String getEastMoneyStockInfo(String url, CrawlerRequestPolicy policy) throws IOException {
        var headers = EastMoneyProfileRoute.PROFILE_HEADERS;
        Request primary = eastMoneyRequest(url, headers);
        var route = EastMoneyProfileRoute.forRequest(primary.url(), headers, policy);
        if (route == null || !"/api/qt/stock/get".equals(primary.url().encodedPath())) {
            return new String(executeBytes(primary, url, policy), StandardCharsets.UTF_8);
        }
        return getStockInfo(primary, route, policy, SEPARATE_PUSH2_THROTTLE);
    }

    static String getStockInfo(Request primary, EastMoneyProfileRoute route, CrawlerRequestPolicy policy,
                               boolean separatePush2)
            throws IOException {
        if (policy.maxAttempts() != 1) throw new IllegalArgumentException("One attempt per profile node");
        var deadline = policy.deadline() == null ? RequestDeadline.after(policy.callDeadline())
                : policy.deadline().limit(policy.callDeadline());
        var bounded = policy.withDeadline(deadline);
        return withCircuit(primary.url().toString(), permit -> {
            EastMoneyProfileRoute.Fetcher fetcher = selected -> new String(
                    executeBytesWithRetries(selected, selected.url().toString(), bounded, permit, null),
                    StandardCharsets.UTF_8);
            // Two 2–2.5s throttle waits can consume the entire interactive budget. With a shared
            // throttle, reserve the second slot for company data and switch quote hosts next time.
            return separatePush2 ? route.fetchWithFallback(primary, fetcher) : route.fetch(primary, fetcher);
        });
    }

    /** Market total retries accept no caller-provided headers. */
    public static String getEastMoneyMarketTotal(String url, CrawlerRequestPolicy policy) throws IOException {
        Request primary = marketTotalRequest(url);
        HttpUrl target = primary.url();
        if (!target.isHttps() || !target.host().equals("push2delay.eastmoney.com") || target.port() != 443
                || !target.encodedPath().equals("/api/qt/clist/get") || !"1".equals(target.queryParameter("pz"))
                || !target.username().isEmpty() || !target.password().isEmpty()) {
            throw new IllegalArgumentException("Unexpected EastMoney market total URL");
        }
        return getMarketTotal(primary, "push2.eastmoney.com", policy);
    }

    static Request marketTotalRequest(String url) {
        return defaultGetBuilder(url)
                .header("Accept", "application/json, text/plain, */*")
                .header("Referer", "https://quote.eastmoney.com/center/gridlist.html")
                .build();
    }

    static String getMarketTotal(Request primary, String retryHost, CrawlerRequestPolicy policy) throws IOException {
        return new String(executeBytes(primary, primary.url().toString(), policy, retryHost), StandardCharsets.UTF_8);
    }

    /** Executes a GET and decodes the response with the requested charset. */
    public static String getWithCharset(String url, Charset charset) throws IOException {
        return getWithCharset(url, charset, CrawlerRequestPolicy.legacyDefault());
    }

    /** Executes a charset-aware GET with explicit timeout and attempt bounds. */
    public static String getWithCharset(
            String url,
            Charset charset,
            CrawlerRequestPolicy policy) throws IOException {
        return getWithCharset(url, null, charset, policy);
    }

    /** Executes a charset-aware GET with headers and explicit timeout and attempt bounds. */
    public static String getWithCharset(
            String url,
            Map<String, String> headers,
            Charset charset,
            CrawlerRequestPolicy policy) throws IOException {
        Request.Builder builder = defaultGetBuilder(url);
        addHeaders(builder, headers);
        return new String(executeBytes(builder.build(), url, policy), charset);
    }

    /** Downloads bytes with the compatibility policy. */
    public static byte[] getBytes(String url) throws IOException {
        return getBytes(url, CrawlerRequestPolicy.legacyDefault());
    }

    /** Downloads bytes with explicit timeout and attempt bounds. */
    public static byte[] getBytes(String url, CrawlerRequestPolicy policy) throws IOException {
        return executeBytes(defaultGetBuilder(url).build(), url, policy);
    }

    /** Returns the shared base client for legacy integrations. */
    public static OkHttpClient getClient() {
        return CLIENT;
    }

    /** Executes a JSON POST with the compatibility policy. */
    public static String post(String url, String jsonBody) throws IOException {
        return post(url, jsonBody, null, CrawlerRequestPolicy.legacyDefault());
    }

    /** Executes a JSON POST with headers and the compatibility policy. */
    public static String post(
            String url,
            String jsonBody,
            Map<String, String> headers) throws IOException {
        return post(url, jsonBody, headers, CrawlerRequestPolicy.legacyDefault());
    }

    /** Executes a JSON POST with explicit timeout and attempt bounds. */
    public static String post(
            String url,
            String jsonBody,
            Map<String, String> headers,
            CrawlerRequestPolicy policy) throws IOException {
        MediaType json = MediaType.parse("application/json; charset=utf-8");
        RequestBody body = RequestBody.create(jsonBody, json);
        Request.Builder builder = defaultRequestBuilder(url)
                .post(body)
                .header("Accept", "application/json, text/plain, */*");
        addHeaders(builder, headers);
        return new String(executeBytes(builder.build(), url, policy), StandardCharsets.UTF_8);
    }

    /** Executes a form POST with the compatibility policy. */
    public static String postForm(
            String url,
            Map<String, String> form,
            Map<String, String> headers) throws IOException {
        return postForm(url, form, headers, CrawlerRequestPolicy.legacyDefault());
    }

    /** Executes a form POST with explicit timeout and attempt bounds. */
    public static String postForm(
            String url,
            Map<String, String> form,
            Map<String, String> headers,
            CrawlerRequestPolicy policy) throws IOException {
        FormBody.Builder formBuilder = new FormBody.Builder();
        if (form != null) {
            form.forEach((key, value) -> formBuilder.add(key, value == null ? "" : value));
        }
        Request.Builder builder = defaultRequestBuilder(url)
                .post(formBuilder.build())
                .header("Accept", "application/json, text/plain, */*");
        addHeaders(builder, headers);
        return new String(executeBytes(builder.build(), url, policy), StandardCharsets.UTF_8);
    }

    static void clearCooldownsForTest() {
        COOLDOWN_UNTIL_MS.clear();
    }

    static void resetProviderStateForTest(LongSupplier timeSupplier) {
        COOLDOWN_UNTIL_MS.clear();
        CIRCUIT_STATES.clear();
        RateLimiter.resetForTest();
        EastMoneyProfileRoute.resetForTest();
        currentTimeMs = timeSupplier;
    }

    static String providerKeyForTest(String url) {
        return providerKey(url);
    }

    private static Request.Builder defaultGetBuilder(String url) {
        return defaultRequestBuilder(url)
                .get()
                .header(
                        "Accept",
                        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
    }

    private static Request.Builder defaultRequestBuilder(String url) {
        return new Request.Builder()
                .url(url)
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
    }

    private static void addHeaders(Request.Builder builder, Map<String, String> headers) {
        if (headers != null) {
            headers.forEach(builder::header);
        }
    }

    private static byte[] executeBytes(
            Request request,
            String url,
            CrawlerRequestPolicy policy) throws IOException {
        return executeBytes(request, url, policy, null);
    }

    private static byte[] executeBytes(
            Request request, String url, CrawlerRequestPolicy policy, String retryHost) throws IOException {
        return withCircuit(url, permit -> executeBytesWithRetries(request, url, policy, permit, retryHost));
    }

    @FunctionalInterface
    private interface ProviderOperation<T> {
        T run(CircuitState permit) throws IOException;
    }

    private static <T> T withCircuit(String url, ProviderOperation<T> operation) throws IOException {
        CircuitState permit = acquireCircuitPermit(providerKey(url));
        CircuitOutcome outcome = CircuitOutcome.CANCELLED;
        try {
            T body = operation.run(permit);
            outcome = CircuitOutcome.SUCCESS;
            return body;
        } catch (ProviderRateLimitException | NonRetryableHttpException exception) {
            outcome = CircuitOutcome.SUCCESS;
            throw exception;
        } catch (ProviderCallFailureException exception) {
            outcome = CircuitOutcome.FAILURE;
            throw exception;
        } finally {
            permit.finish(outcome);
        }
    }

    private static byte[] executeBytesWithRetries(
            Request request,
            String url,
            CrawlerRequestPolicy policy,
            CircuitState permit,
            String retryHost) throws IOException {
        RequestDeadline deadline = policy.deadline() == null
                ? RequestDeadline.after(policy.callDeadline()) : policy.deadline().limit(policy.callDeadline());
        long deadlineNanos = deadline.expiresAtNanos();
        ProviderCallFailureException lastException = null;

        for (int attempt = 1; attempt <= policy.maxAttempts(); attempt++) {
            deadline.remainingNanos();
            permit.checkActive();
            // Only change the host of an already admitted retry. Keep the same deadline and circuit.
            if (attempt == 2 && retryHost != null) {
                request = request.newBuilder().url(request.url().newBuilder().host(retryHost).build()).build();
                url = request.url().toString();
            }
            String eastMoneyKey = "eastmoney".equals(permit.provider)
                    ? eastMoneyThrottleKey(request.url().host(), SEPARATE_PUSH2_THROTTLE,
                            SEPARATE_DATACENTER_THROTTLE) : null;
            throttle(url, eastMoneyKey, deadlineNanos);
            // Another caller may have opened the circuit or started a cooldown while we waited.
            permit.checkActive();
            Duration remaining = remaining(deadlineNanos, url);
            if (attempt == 2 && retryHost != null) {
                log.info("crawler_market_total_retry host={}", retryHost);
            }
            try {
                Call call = clientFor(policy, remaining, deadline, permit).newCall(request);
                HttpReply response = executeAttempt(call, deadline);
                int status = response.status();
                if (status == 429) {
                    Duration cooldown = retryAfter(response.retryAfter());
                    startCooldown(permit.provider, cooldown);
                    throw new ProviderRateLimitException(permit.provider, cooldown);
                }
                if (status == 403 && isRiskControlResponse(response.body())) {
                    startCooldown(permit.provider, RISK_CONTROL_COOLDOWN);
                    throw new ProviderRateLimitException(
                            permit.provider, RISK_CONTROL_COOLDOWN);
                }
                if (status >= 400 && status < 500) {
                    throw new NonRetryableHttpException("HTTP " + status + " from: " + url);
                }
                if (status >= 500) {
                    lastException = new ProviderCallFailureException(
                            "HTTP " + status + " from: " + url);
                    log.warn(
                            "crawler_http_server_error status={} attempt={}/{} url={}",
                            status,
                            attempt,
                            policy.maxAttempts(),
                            url);
                } else if (status == 302) {
                    // Never follow or forward Location. A caller may have an independent data source.
                    throw new RedirectRejectedException();
                } else if (status < 200 || status >= 300) {
                    throw new NonRetryableHttpException("HTTP " + status + " from: " + url);
                } else {
                    if (response.body() == null) {
                        throw new NonRetryableHttpException("Response body is null from: " + url);
                    }
                    if (attempt > 1) {
                        log.info("crawler_http_recovered host={} attempt={}", request.url().host(), attempt);
                    }
                    return response.body();
                }
            } catch (ProviderCircuitOpenException | ProviderRateLimitException | NonRetryableHttpException exception) {
                throw exception;
            } catch (IOException exception) {
                // Cancellation is a caller outcome, not a provider failure or a reason to retry.
                if (Thread.currentThread().isInterrupted() || exception instanceof RequestBudgetExceededException) throw exception;
                if (deadline.expired()) {
                    throw new RequestBudgetExceededException("HTTP attempt deadline exceeded", exception);
                }
                lastException = new ProviderCallFailureException(
                        "Network error [attempt " + attempt + "/" + policy.maxAttempts()
                                + "]: " + url,
                        exception);
                log.warn(
                        "crawler_http_network_error attempt={}/{} url={} message={}",
                        attempt,
                        policy.maxAttempts(),
                        url,
                        exception.getMessage());
            }

            if (attempt < policy.maxAttempts()) {
                waitBeforeRetry(attempt, deadlineNanos, url);
            }
        }

        throw lastException != null
                ? lastException
                : new IOException(
                        "Request failed after " + policy.maxAttempts() + " attempts: " + url);
    }

    private record HttpReply(int status, String retryAfter, byte[] body) {}

    /** Includes dispatcher queue and response-body reads; interruption cancels the actual call. */
    private static HttpReply executeAttempt(Call call, RequestDeadline deadline) throws IOException {
        CompletableFuture<HttpReply> reply = new CompletableFuture<>();
        deadline.remainingNanos();
        call.enqueue(new Callback() {
            @Override public void onFailure(Call ignored, IOException error) {
                reply.completeExceptionally(error);
            }
            @Override public void onResponse(Call ignored, Response response) {
                try (response) {
                    byte[] body = response.body() == null ? null : response.code() == 403
                            ? response.peekBody(RISK_CONTROL_BODY_PEEK_BYTES).bytes()
                            : response.isSuccessful() ? response.body().bytes() : new byte[0];
                    reply.complete(new HttpReply(response.code(), response.header("Retry-After"), body));
                } catch (IOException | RuntimeException error) {
                    reply.completeExceptionally(error);
                }
            }
        });
        try {
            HttpReply result = reply.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
            deadline.remainingNanos();
            return result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Crawler HTTP call interrupted");
        } catch (TimeoutException ex) {
            throw new RequestBudgetExceededException("Crawler HTTP call deadline exceeded");
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof IOException io) throw io;
            throw new IOException("Crawler HTTP response failed", ex.getCause());
        } finally {
            if (!reply.isDone() || Thread.currentThread().isInterrupted() || deadline.expired()) {
                reply.cancel(false);
                call.cancel();
            }
        }
    }

    private static boolean isRiskControlResponse(byte[] bytes) {
        String body = bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        return body.contains("hit risk") || body.contains("\"iscaptchaenabled\":true");
    }

    private static OkHttpClient clientFor(
            CrawlerRequestPolicy policy,
            Duration remaining, RequestDeadline deadline, CircuitState permit) {
        Duration connectTimeout = min(policy.connectTimeout(), remaining);
        Duration readTimeout = min(policy.readTimeout(), remaining);
        AtomicInteger networkAttempts = new AtomicInteger();
        return CLIENT.newBuilder()
                .addNetworkInterceptor(chain -> {
                    deadline.remainingNanos();
                    permit.checkActive();
                    if (networkAttempts.incrementAndGet() > 1) {
                        throw new NonRetryableHttpException("Automatic HTTP follow-up exceeds attempt budget");
                    }
                    Response response = chain.proceed(chain.request());
                    // OkHttp retries 503 + Retry-After: 0 even with retryOnConnectionFailure(false).
                    // Let the outer policy handle 503 so every retry is throttled and budgeted.
                    String retryAfter = response.header("Retry-After");
                    if (response.code() == 503 && retryAfter != null && retryAfter.matches("0+")) {
                        return response.newBuilder().removeHeader("Retry-After").build();
                    }
                    return response;
                })
                .connectTimeout(connectTimeout)
                .readTimeout(readTimeout)
                .writeTimeout(readTimeout)
                .callTimeout(remaining)
                .retryOnConnectionFailure(false)
                .build();
    }

    private static Duration remaining(long deadlineNanos, String url) throws IOException {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Crawler request interrupted");
        if (remainingNanos < 1_000_000L) {
            throw new RequestBudgetExceededException("Request deadline exceeded: " + url);
        }
        return Duration.ofNanos(remainingNanos);
    }

    private static Duration min(Duration first, Duration second) {
        return first.compareTo(second) <= 0 ? first : second;
    }

    private static void waitBeforeRetry(int attempt, long deadlineNanos, String url)
            throws IOException {
        long baseDelayMs = RETRY_DELAY_MS * (1L << (attempt - 1));
        long jitterMs = ThreadLocalRandom.current().nextLong(0L, 101L);
        long delayMs = baseDelayMs + jitterMs;
        long remainingMs = Duration.ofNanos(Math.max(0L, deadlineNanos - System.nanoTime()))
                .toMillis();
        if (delayMs >= remainingMs) {
            throw new RequestBudgetExceededException("Request deadline exceeded before retry: " + url);
        }
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Request interrupted before retry: " + url, exception);
        }
    }

    static String eastMoneyThrottleKey(String host, boolean separatePush2, boolean separateDatacenter) {
        if (separatePush2 && (EastMoneyProfileRoute.PRIMARY.equals(host)
                || EastMoneyProfileRoute.BACKUP.equals(host))) return EastMoneyProfileRoute.PRIMARY;
        if (separateDatacenter && "datacenter.eastmoney.com".equals(host)) return host;
        return "eastmoney.com";
    }

    private static void throttle(String url, String eastMoneyKey, long deadlineNanos) throws IOException {
        if (eastMoneyKey == null) {
            RateLimiter.throttleUntil(url, deadlineNanos);
            return;
        }
        long intervalMs = Math.max(0L, Math.min(60_000L, EASTMONEY_MIN_INTERVAL_MS))
                + ThreadLocalRandom.current().nextLong(100L, 501L);
        long startedAt = System.nanoTime();
        RateLimiter.acquire(eastMoneyKey, TimeUnit.MILLISECONDS.toNanos(intervalMs), deadlineNanos);
        log.debug("crawler_eastmoney_throttle group={} waitMs={}", eastMoneyKey,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
    }

    private static void checkCooldown(String provider) throws ProviderRateLimitException {
        Long cooldownUntil = COOLDOWN_UNTIL_MS.get(provider);
        if (cooldownUntil == null) {
            return;
        }
        long remainingMs = cooldownUntil - currentTimeMs.getAsLong();
        if (remainingMs <= 0L) {
            COOLDOWN_UNTIL_MS.remove(provider, cooldownUntil);
            return;
        }
        throw new ProviderRateLimitException(provider, Duration.ofMillis(remainingMs));
    }

    private static void startCooldown(String provider, Duration cooldown) {
        long until = currentTimeMs.getAsLong() + Math.max(0L, cooldown.toMillis());
        COOLDOWN_UNTIL_MS.merge(provider, until, Math::max);
    }

    private static Duration retryAfter(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_RATE_LIMIT_COOLDOWN;
        }
        try {
            return Duration.ofSeconds(Math.min(86_400L, Math.max(0L, Long.parseLong(value.trim()))));
        } catch (NumberFormatException ignored) {
            try {
                Instant retryAt = ZonedDateTime.parse(
                                value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant();
                Duration duration = Duration.between(
                        Instant.ofEpochMilli(currentTimeMs.getAsLong()), retryAt);
                return duration.isNegative() ? Duration.ZERO : min(duration, Duration.ofDays(1));
            } catch (DateTimeParseException ignoredAgain) {
                return DEFAULT_RATE_LIMIT_COOLDOWN;
            }
        }
    }

    private static String providerKey(String url) {
        try {
            String host = URI.create(url).getHost();
            if (host == null) {
                return "unknown";
            }
            String normalizedHost = host.toLowerCase();
            if (normalizedHost.equals("eastmoney.com")
                    || normalizedHost.endsWith(".eastmoney.com")
                    || normalizedHost.equals("dfcfw.com")
                    || normalizedHost.endsWith(".dfcfw.com")) {
                return "eastmoney";
            }
            return normalizedHost;
        } catch (IllegalArgumentException exception) {
            return "unknown";
        }
    }

    private static CircuitState acquireCircuitPermit(String provider)
            throws ProviderCircuitOpenException {
        while (true) {
            CircuitState state = CIRCUIT_STATES.computeIfAbsent(provider, key -> new CircuitState(key, 0L));
            synchronized (state) {
                if (CIRCUIT_STATES.get(provider) != state) continue;
                long now = currentTimeMs.getAsLong();
                if (state.openUntilMs > now) {
                    throw new ProviderCircuitOpenException(
                            provider, Duration.ofMillis(state.openUntilMs - now));
                }
                if (state.openUntilMs > 0L && state.inFlight > 0) {
                    throw new ProviderCircuitOpenException(provider, Duration.ofSeconds(1));
                }
                state.inFlight++;
                return state;
            }
        }
    }

    private enum CircuitOutcome { SUCCESS, FAILURE, CANCELLED }

    /** Opening a circuit replaces its state, invalidating both queued permits and late results. */
    private static final class CircuitState {
        private final String provider;
        private final long openUntilMs;
        private int inFlight;
        private int consecutiveFailures;

        private CircuitState(String provider, long openUntilMs) {
            this.provider = provider;
            this.openUntilMs = openUntilMs;
            this.consecutiveFailures = openUntilMs > 0 ? CIRCUIT_FAILURE_THRESHOLD : 0;
        }

        private void checkActive() throws ProviderCircuitOpenException, ProviderRateLimitException {
            CircuitState current = CIRCUIT_STATES.get(provider);
            if (current != this) {
                long until = current == null ? 0L : current.openUntilMs;
                throw new ProviderCircuitOpenException(provider,
                        Duration.ofMillis(Math.max(0L, until - currentTimeMs.getAsLong())));
            }
            checkCooldown(provider);
        }

        private synchronized void finish(CircuitOutcome outcome) {
            inFlight--;
            if (CIRCUIT_STATES.get(provider) != this) return;
            if (outcome == CircuitOutcome.SUCCESS) {
                consecutiveFailures = 0;
            } else if (outcome == CircuitOutcome.FAILURE && ++consecutiveFailures >= CIRCUIT_FAILURE_THRESHOLD) {
                long until = currentTimeMs.getAsLong() + CIRCUIT_OPEN_DURATION.toMillis();
                CIRCUIT_STATES.put(provider, new CircuitState(provider, until));
                log.warn("crawler_http_circuit_open provider={} duration={}", provider, CIRCUIT_OPEN_DURATION);
                return;
            }
            if (inFlight == 0 && consecutiveFailures == 0) {
                CIRCUIT_STATES.remove(provider, this);
            }
        }
    }

    public static final class RedirectRejectedException extends NonRetryableHttpException {
        private RedirectRejectedException() {
            super("HTTP 302 redirect rejected");
        }
    }

    private static class NonRetryableHttpException extends IOException {

        private NonRetryableHttpException(String message) {
            super(message);
        }
    }

    /** Only two actual failed stock/get attempts qualify for a profile cooldown. */
    public static final class StockInfoNodesUnavailableException extends ProviderCallFailureException {
        StockInfoNodesUnavailableException(ProviderCallFailureException first, ProviderCallFailureException second) {
            super("Both EastMoney stock profile nodes failed", second);
            addSuppressed(first);
        }
    }

    /** Transport or 5xx failure, distinct from cancellation, cooldown or rejection. */
    public static class ProviderCallFailureException extends IOException {

        private ProviderCallFailureException(String message) {
            super(message);
        }

        private ProviderCallFailureException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
