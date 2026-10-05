package com.stock.crawler.util;


import java.io.IOException;
import java.io.InterruptedIOException;
import com.stock.crawler.exception.RequestBudgetExceededException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按域名的 HTTP 请求限流器
 * 针对不同数据源设置不同的最小请求间隔 + 随机抖动，防止触发 IP 封禁。
 *
 * <p>参考 a-stock-data 项目的限流阈值（2026-05 社区实测）：</p>
 * <ul>
 *   <li>东方财富：每 2 秒至多发起一次</li>
 *   <li>财联社、百度、微博：每 5 秒至多发起一次</li>
 *   <li>腾讯财经：每 500 毫秒至多发起一次</li>
 * </ul>
 */
public final class RateLimiter {

    /** 各域名的最小请求间隔（毫秒） */
    private static final Map<String, Long> DOMAIN_INTERVALS = Map.of(
            "eastmoney.com", 2000L,
            "cls.cn",         5000L,
            "weibo.com",      5000L,
            "baidu.com",       5000L,
            "szse.cn",         500L,
            "sinajs.cn",       1000L,
            "gtimg.cn",        500L
    );

    /** 未匹配到域名时的默认最小间隔 */
    private static final long DEFAULT_INTERVAL_MS = 800L;

    /** 抖动系数：实际等待 = 最小间隔 × (1 + jitter × random) */
    private static final double JITTER_FACTOR = 0.3;

    /** 每个域名最后一次请求的单调时钟时间 */
    private static final ConcurrentHashMap<String, Long> lastCallTime = new ConcurrentHashMap<>();

    /** 每个域名的锁对象，用于串行化同域名的限速判断 */
    private static final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    static void resetForTest() {
        lastCallTime.clear();
        locks.clear();
    }

    private RateLimiter() {
    }

    /**
     * 对指定 URL 的请求进行限速。
     * 根据域名匹配最小间隔，不足则 sleep 等待。
     *
     * @param url 即将请求的 URL
     */
    public static void throttle(String url) throws IOException {
        throttleUntil(url, System.nanoTime() + Duration.ofDays(1).toNanos());
    }

    static void throttleUntil(String url, long deadlineNanos) throws IOException {
        String domain = extractDomain(url);
        long minInterval = DOMAIN_INTERVALS.getOrDefault(domain, DEFAULT_INTERVAL_MS);
        long jitter = (long) (minInterval * JITTER_FACTOR * Math.random());
        long targetInterval = minInterval + jitter;

        acquire(domain, Duration.ofMillis(targetInterval).toNanos(), deadlineNanos);
    }

    /** Shared by ordinary domains and the EastMoney domain family. Waiting for the lock is bounded too. */
    static void acquire(String domain, long intervalNanos, long deadlineNanos) throws IOException {
        ReentrantLock lock = locks.computeIfAbsent(domain, d -> new ReentrantLock());
        boolean acquired = false;
        try {
            long remaining = remaining(deadlineNanos);
            acquired = lock.tryLock(remaining, TimeUnit.NANOSECONDS);
            if (!acquired) throw new RequestBudgetExceededException("Deadline exhausted waiting for provider throttle");
            long now = System.nanoTime();
            Long last = lastCallTime.get(domain);
            if (last != null) {
                long wait = intervalNanos - (now - last);
                if (wait > 0) {
                    if (wait >= remaining(deadlineNanos)) {
                        throw new RequestBudgetExceededException("Deadline exhausted before provider throttle slot");
                    }
                    TimeUnit.NANOSECONDS.sleep(wait);
                }
            }
            remaining(deadlineNanos);
            lastCallTime.put(domain, System.nanoTime());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Provider throttle interrupted");
        } finally {
            if (acquired) lock.unlock();
        }
    }

    private static long remaining(long deadlineNanos) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Provider throttle interrupted");
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) throw new RequestBudgetExceededException("Provider throttle deadline exceeded");
        return remaining;
    }

    /**
     * 从 URL 中提取域名关键词用于匹配。
     * 例如 https://push2.eastmoney.com/api/... -> eastmoney.com
     */
    private static String extractDomain(String url) {
        if (url == null || url.isEmpty()) {
            return "unknown";
        }
        String host;
        try {
            host = URI.create(url).getHost();
        } catch (Exception e) {
            return "unknown";
        }
        if (host == null) {
            return "unknown";
        }
        host = host.toLowerCase(Locale.ROOT);
        for (String known : DOMAIN_INTERVALS.keySet()) {
            if ((host.equals(known) || host.endsWith("." + known))) {
                return known;
            }
        }
        return host;
    }
}
