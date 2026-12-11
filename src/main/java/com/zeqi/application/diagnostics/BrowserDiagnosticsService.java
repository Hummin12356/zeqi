package com.zeqi.application.diagnostics;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 内存环形黑匣子事件流服务（上限 200 条，零 SQLite 膨胀，入队即强脱敏）。
 * <p>
 * 覆盖 6 类关键事件：
 * {@code BROWSER_LAUNCH}、{@code BROWSER_FALLBACK}、{@code BROWSER_CLOSED}、
 * {@code COOKIE_SYNC}、{@code AUTH_TRANSITION}、{@code PLATFORM_API_ANOMALY} / {@code RISK_VERIFY_HIT}。
 */
@Slf4j
@Service
public class BrowserDiagnosticsService {

    public static final int MAX_EVENTS = 200;

    public static final String CAT_BROWSER_LAUNCH = "BROWSER_LAUNCH";
    public static final String CAT_BROWSER_FALLBACK = "BROWSER_FALLBACK";
    public static final String CAT_BROWSER_CLOSED = "BROWSER_CLOSED";
    public static final String CAT_COOKIE_SYNC = "COOKIE_SYNC";
    public static final String CAT_AUTH_TRANSITION = "AUTH_TRANSITION";
    public static final String CAT_PLATFORM_API_ANOMALY = "PLATFORM_API_ANOMALY";
    public static final String CAT_RISK_VERIFY_HIT = "RISK_VERIFY_HIT";

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    public record DiagnosticEvent(
            long seq,
            String timestamp,
            long epochMillis,
            String platform,
            String category,
            String level,
            String code,
            String summary,
            Map<String, Object> meta
    ) {
    }

    private final DiagnosticLogSanitizer sanitizer;
    private final Deque<DiagnosticEvent> ringBuffer = new ArrayDeque<>(MAX_EVENTS);
    private final AtomicLong seqGenerator = new AtomicLong(0);
    private final Object bufferLock = new Object();

    @Autowired
    public BrowserDiagnosticsService(@Autowired(required = false) DiagnosticLogSanitizer sanitizer) {
        this.sanitizer = sanitizer != null ? sanitizer : new DiagnosticLogSanitizer();
    }

    public BrowserDiagnosticsService() {
        this(new DiagnosticLogSanitizer());
    }

    public DiagnosticEvent record(
            String platform,
            String category,
            String level,
            String code,
            String summary,
            Map<String, Object> meta
    ) {
        String safePlatform = (platform == null || platform.isBlank()) ? "system" : platform.trim().toLowerCase(Locale.ROOT);
        String safeCategory = (category == null || category.isBlank()) ? "GENERAL" : category.trim().toUpperCase(Locale.ROOT);
        String safeLevel = normalizeLevel(level);
        String safeCode = (code == null || code.isBlank()) ? safeCategory : code.trim().toUpperCase(Locale.ROOT);
        String safeSummary = truncate(sanitizer.sanitizeText(summary == null ? "" : summary), 260);
        Map<String, Object> safeMeta = sanitizeMeta(meta);

        DiagnosticEvent event;
        synchronized (bufferLock) {
            long seq = seqGenerator.incrementAndGet();
            long nowMs = System.currentTimeMillis();
            String ts = TS_FMT.format(Instant.ofEpochMilli(nowMs));
            event = new DiagnosticEvent(
                    seq, ts, nowMs, safePlatform, safeCategory, safeLevel, safeCode, safeSummary, safeMeta
            );
            if (ringBuffer.size() >= MAX_EVENTS) {
                ringBuffer.removeFirst();
            }
            ringBuffer.addLast(event);
        }
        return event;
    }

    /**
     * 返回最近 {@code limit} 条事件（按时间倒序，最新在前）。
     */
    public List<DiagnosticEvent> getRecentEvents(int limit) {
        int effectiveLimit = limit <= 0 ? MAX_EVENTS : Math.min(limit, MAX_EVENTS);
        List<DiagnosticEvent> snapshot;
        synchronized (bufferLock) {
            snapshot = new ArrayList<>(ringBuffer);
        }
        Collections.reverse(snapshot);
        if (snapshot.size() <= effectiveLimit) {
            return snapshot;
        }
        return new ArrayList<>(snapshot.subList(0, effectiveLimit));
    }

    public int getEventCount() {
        synchronized (bufferLock) {
            return ringBuffer.size();
        }
    }

    /**
     * 统计近 24 小时各平台「掉线（signed_in -> signed_out）」与「触发安全验证」次数。
     */
    public Map<String, Map<String, Integer>> getLast24hPlatformAnomalyStats() {
        long cutoff = Instant.now().minus(24, ChronoUnit.HOURS).toEpochMilli();
        Map<String, Integer> disconnects = new LinkedHashMap<>();
        Map<String, Integer> riskHits = new LinkedHashMap<>();
        Map<String, Integer> apiAnomalies = new LinkedHashMap<>();

        List<DiagnosticEvent> snapshot;
        synchronized (bufferLock) {
            snapshot = new ArrayList<>(ringBuffer);
        }
        for (DiagnosticEvent e : snapshot) {
            if (e.epochMillis() < cutoff) {
                continue;
            }
            if (CAT_AUTH_TRANSITION.equals(e.category())) {
                Object to = e.meta().get("to");
                if ("SIGNED_OUT".equalsIgnoreCase(String.valueOf(to))
                        && !"MANUAL_LOGOUT".equalsIgnoreCase(e.code())
                        && !"MANUAL_RESTART".equalsIgnoreCase(e.code())
                        && !"GRACEFUL_SHUTDOWN".equalsIgnoreCase(e.code())) {
                    disconnects.merge(e.platform(), 1, Integer::sum);
                }
            } else if (CAT_RISK_VERIFY_HIT.equals(e.category())) {
                riskHits.merge(e.platform(), 1, Integer::sum);
            } else if (CAT_PLATFORM_API_ANOMALY.equals(e.category())) {
                apiAnomalies.merge(e.platform(), 1, Integer::sum);
            }
        }
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>();
        out.put("disconnects24h", disconnects);
        out.put("riskVerifyHits24h", riskHits);
        out.put("apiAnomalies24h", apiAnomalies);
        return out;
    }

    void clearForTest() {
        synchronized (bufferLock) {
            ringBuffer.clear();
        }
    }

    private Map<String, Object> sanitizeMeta(Map<String, Object> meta) {
        if (meta == null || meta.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : meta.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (key == null || val == null) {
                continue;
            }
            String lowerKey = key.toLowerCase(Locale.ROOT);
            if (lowerKey.contains("cookievalue") || lowerKey.contains("authorization")
                    || lowerKey.contains("apikey") || lowerKey.contains("password")
                    || lowerKey.contains("secret") || lowerKey.equals("cookie")) {
                out.put(key, "[REDACTED]");
                continue;
            }
            if (val instanceof String s) {
                String cleaned = lowerKey.contains("url")
                        ? DiagnosticLogSanitizer.stripUrlQuery(s)
                        : sanitizer.sanitizeText(s);
                out.put(key, truncate(cleaned, 200));
            } else if (val instanceof Number || val instanceof Boolean) {
                out.put(key, val);
            } else {
                out.put(key, truncate(sanitizer.sanitizeText(String.valueOf(val)), 200));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static String normalizeLevel(String level) {
        if (level == null || level.isBlank()) {
            return "INFO";
        }
        return switch (level.trim().toUpperCase(Locale.ROOT)) {
            case "WARN", "WARNING" -> "WARN";
            case "ERROR", "ERR" -> "ERROR";
            default -> "INFO";
        };
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        if (s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen) + "...";
    }
}
