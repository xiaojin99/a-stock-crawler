package com.stock.crawler.util;

import okhttp3.HttpUrl;
import okhttp3.Request;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/** Only public A-share profile reads can switch hosts. Real-time enrichment stays single-attempt. */
final class EastMoneyProfileRoute {
    static final String PRIMARY = "push2.eastmoney.com";
    static final String BACKUP = "82.push2.eastmoney.com";
    private static final Logger log = LoggerFactory.getLogger(EastMoneyProfileRoute.class);
    private static final Duration BACKUP_WINDOW = Duration.ofMinutes(5);
    private static final Set<String> PUBLIC_PARAMS = Set.of(
            "secid", "fields", "fltt", "invt", "spt", "pi", "pz", "po");
    private static final Pattern STOCK_ID = Pattern.compile("1\\.6[0-9]{5}|0\\.(?:00|30)[0-9]{4}");
    private static final Pattern FIELD_LIST = Pattern.compile("f[0-9]+(?:,f[0-9]+)*");
    private static final Map<String, String> QUOTE_HEADERS = Map.of("Referer", "https://quote.eastmoney.com/");
    static final Map<String, String> PROFILE_HEADERS = Map.of(
            "Referer", "https://quote.eastmoney.com/", "Origin", "https://quote.eastmoney.com");
    private static final EastMoneyProfileRoute STOCK = new EastMoneyProfileRoute(System::nanoTime);
    private static final EastMoneyProfileRoute CONCEPT = new EastMoneyProfileRoute(System::nanoTime);

    private final LongSupplier clock;
    private final String backupHost;
    private final AtomicReference<Long> backupUntil = new AtomicReference<>();

    EastMoneyProfileRoute(LongSupplier clock) {
        this(clock, BACKUP);
    }

    EastMoneyProfileRoute(LongSupplier clock, String backupHost) {
        this.clock = clock;
        this.backupHost = backupHost;
    }

    static EastMoneyProfileRoute forRequest(HttpUrl url, Map<String, String> headers, CrawlerRequestPolicy policy) {
        if (policy.maxAttempts() != 1 || !PRIMARY.equals(url.host()) || !url.isHttps() || url.port() != 443
                || !url.username().isEmpty() || !url.password().isEmpty()) {
            return null;
        }
        EastMoneyProfileRoute route = switch (url.encodedPath()) {
            case "/api/qt/stock/get" -> STOCK;
            case "/api/qt/slist/get" -> CONCEPT;
            default -> null;
        };
        if (route == null || (!QUOTE_HEADERS.equals(headers) && !PROFILE_HEADERS.equals(headers))
                || url.querySize() > PUBLIC_PARAMS.size()) return null;
        Set<String> keys = url.queryParameterNames();
        if (url.querySize() != keys.size() || !keys.contains("fields") || !keys.contains("secid")
                || !PUBLIC_PARAMS.containsAll(keys)) return null;
        for (int i = 0; i < url.querySize(); i++) {
            String key = url.queryParameterName(i);
            String value = url.queryParameterValue(i);
            if (value == null || value.isEmpty() || value.length() > 128) return null;
            if ("fields".equals(key)) {
                if (!FIELD_LIST.matcher(value).matches()) return null;
            } else if (!"secid".equals(key) && !value.chars().allMatch(Character::isDigit)) {
                return null;
            }
        }
        String secid = url.queryParameter("secid");
        return secid != null && STOCK_ID.matcher(secid).matches() ? route : null;
    }

    static void resetForTest() {
        STOCK.backupUntil.set(null);
        CONCEPT.backupUntil.set(null);
    }

    String fetch(Request primary, Fetcher fetcher) throws IOException {
        return fetch(primary, fetcher, backupUntil.get(), false);
    }

    String fetchWithFallback(Request primary, Fetcher fetcher) throws IOException {
        return fetch(primary, fetcher, backupUntil.get(), true);
    }

    private String fetch(Request primary, Fetcher fetcher, Long until, boolean canRetry) throws IOException {
        boolean useBackup = until != null && clock.getAsLong() - until < 0;
        Request request = useBackup
                ? primary.newBuilder().url(primary.url().newBuilder().host(backupHost).build()).build()
                : primary;
        if (useBackup) log.debug("crawler_profile_backup path={} host={}", request.url().encodedPath(), backupHost);
        try {
            String response = fetcher.get(request);
            if (!useBackup && until != null) backupUntil.compareAndSet(until, null);
            return response;
        } catch (HttpUtils.ProviderCallFailureException failure) {
            // Do not switch on cancellation, budget exhaustion, cooldown, 4xx or business errors.
            if (!Thread.currentThread().isInterrupted()) {
                Long next = useBackup ? null : clock.getAsLong() + BACKUP_WINDOW.toNanos();
                if (backupUntil.compareAndSet(until, next)) {
                    log.info("crawler_profile_next_host path={} host={}",
                            primary.url().encodedPath(), useBackup ? primary.url().host() : backupHost);
                    // Only the caller that changed the route can retry. Reuse its deadline and permit.
                    if (canRetry) {
                        try {
                            String response = fetch(primary, fetcher, next, false);
                            log.info("crawler_profile_recovered path={} host={}",
                                    primary.url().encodedPath(), useBackup ? primary.url().host() : backupHost);
                            return response;
                        } catch (HttpUtils.ProviderCallFailureException second) {
                            throw new HttpUtils.StockInfoNodesUnavailableException(failure, second);
                        }
                    }
                }
            }
            throw failure;
        }
    }

    @FunctionalInterface
    interface Fetcher {
        String get(Request request) throws IOException;
    }
}
