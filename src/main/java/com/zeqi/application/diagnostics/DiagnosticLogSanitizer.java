package com.zeqi.application.diagnostics;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 面向诊断事件与导出日志包的强脱敏管线。
 * <p>
 * 强制抹除：
 * <ul>
 *     <li>HTTP 凭证头与密钥（Cookie / Set-Cookie / Authorization / Bearer / Shutdown Token / API Key / Webhook）</li>
 *     <li>平台鉴权 Cookie 值（wt2 / bst / zp_at / geek_zp_token / __zp_stoken__ / lt_auth / UniqueKey / at / rt / PHPSESSID）</li>
 *     <li>URL 查询串与锚点（仅保留 scheme + host + path）</li>
 *     <li>本机绝对路径与用户名目录（Windows / macOS / Linux）</li>
 *     <li>业务隐私字段（公司名 / 岗位名 / 黑名单 / 打招呼正文 / HR 姓名）与个人联系信息（复用 {@link ResumeSanitizer}）</li>
 * </ul>
 */
@Component
public class DiagnosticLogSanitizer {

    public record SanitizeResult(
            String sanitizedText,
            Map<String, Integer> categoryCounts,
            int totalRedactions
    ) {
    }

    private static final Pattern HTTP_SECRET_HEADER = Pattern.compile(
            "(?im)^(\\s*(?:Cookie|Set-Cookie|Authorization|Proxy-Authorization|X-ZeQi-Shutdown-Token)\\s*[:=]\\s*).+$"
    );
    private static final Pattern INLINE_SECRET_HEADER = Pattern.compile(
            "(?i)\\b(Cookie|Set-Cookie|Authorization|Proxy-Authorization|X-ZeQi-Shutdown-Token)(\\s*[:=]\\s*)([^\\r\\n]+)"
    );
    private static final Pattern BEARER_TOKEN = Pattern.compile(
            "(?i)\\b(Bearer\\s+)[A-Za-z0-9._~+/=-]{8,}"
    );
    private static final Pattern KNOWN_API_KEYS = Pattern.compile(
            "(?i)\\b(?:sk-[A-Za-z0-9_\\-]{10,}|AIza[A-Za-z0-9_\\-]{20,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9\\-]{10,})"
    );
    private static final Pattern PLATFORM_COOKIE_TOKEN = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(wt2|bst|zp_at|geek_zp_token|__zp_stoken__|lt_auth|UniqueKey|PHPSESSID)(\\s*[:=]\\s*\"?)[^\\s;,\"'&}\\]]+"
    );
    private static final Pattern SHORT_AUTH_COOKIE_TOKEN = Pattern.compile(
            "(?i)(^|[;,\\s{\"&'])(at|rt|userid|cusername)(\\s*[:=]\\s*\"?)[^\\s;,\"'&}\\]]{4,}"
    );
    private static final Pattern GENERIC_SECRET_KV = Pattern.compile(
            "(?i)\\b(api[_-]?key|api[_-]?secret|access[_-]?token|refresh[_-]?token|secret[_-]?key|shutdown[_-]?token|password|passwd|smtp[_-]?pass(?:word)?|amap[_-]?key|bark[_-]?key|pushplus[_-]?token|webhook[_-]?url)(\\s*[:=]\\s*\"?)[^\\s,\"'}\\]]+"
    );
    private static final Pattern WEBHOOK_URL = Pattern.compile(
            "(?i)https?://(?:qyapi\\.weixin\\.qq\\.com|oapi\\.dingtalk\\.com|open\\.feishu\\.cn|api\\.day\\.app|sctapi\\.ftqq\\.com|www\\.pushplus\\.plus|api\\.telegram\\.org|hooks\\.slack\\.com)/[^\\s\"'<>]+"
    );
    private static final Pattern URL_WITH_QUERY = Pattern.compile(
            "(https?://[^\\s\"'<>?#]+)[?#][^\\s\"'<>]*"
    );
    private static final String ENGLISH_PRIVATE_FIELDS = "company|job|title|fileName|topic|trackName";
    private static final String LOG_FIELD_START =
            "(?:(?:" + ENGLISH_PRIVATE_FIELDS
            + "|version|proxy|proxyMode|profile|profileDir|driver|elapsedMs|durationMs|status|engineMode|source)\\h*="
            + "|\\d+\\h*ms\\b)";
    // 路径和标题可以包含空格、逗号和括号，只有日志分隔符和后续字段才结束当前值。
    private static final String LOG_VALUE_END =
            "(?:[,;；]\\h*" + LOG_FIELD_START + "|\\)(?=\\h*(?:[,(;；]\\h*" + LOG_FIELD_START + "|\\||$))|\\||$)";
    private static final Pattern WINDOWS_ABSOLUTE_PATH = Pattern.compile(
            "(?im)\\b[A-Z]:[\\\\/][^\\r\\n\"<>]*?(?=[\"<>]|" + LOG_VALUE_END + ")");
    private static final Pattern MAC_USER_PATH = Pattern.compile(
            "/Users/[^/\\s\"'<>:,;)]+(?:/[^\\s\"'<>:,;)]*)*"
    );
    private static final Pattern LINUX_USER_PATH = Pattern.compile(
            "/home/[^/\\s\"'<>:,;)]+(?:/[^\\s\"'<>:,;)]*)*"
    );
    private static final Pattern BUSINESS_LABELED_PRIVACY = Pattern.compile(
            "(?m)((?:黑名单公司|屏蔽公司|公司名|公司名称|企业名称|岗位名称|岗位名|职位名称|职位名|打招呼内容|打招呼|招呼语|求职者姓名|联系人|招聘者|HR姓名|公司|岗位|职位)\\s*[:：=]\\s*)(?!\\[已脱敏|\\[REDACTED)[^\\r\\n,;；|]+"
    );
    private static final Pattern BUSINESS_JSON_PRIVACY = Pattern.compile(
            "(?i)(\"(?:companyName|jobName|bossName|hrName|greeting|sayHi|cookieValue|apiKey|password|secret|token|webhookUrl)\"\\s*:\\s*\")[^\"]*(\")"
    );
    private static final Pattern BUSINESS_ENGLISH_PRIVACY = Pattern.compile(
            "(?im)\\b((?:" + ENGLISH_PRIVATE_FIELDS + ")\\h*=\\h*)"
            + "(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\r\\n]*?)(?=" + LOG_VALUE_END + ")"
    );
    private static final String LOG_TIMESTAMP = "\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}\\S*\\s+";
    private static final String LOG_LEVEL = "(?:TRACE|DEBUG|INFO|WARN|ERROR)\\s+";
    private static final Pattern FILE_LOGGER = Pattern.compile(
            "^" + LOG_TIMESTAMP + LOG_LEVEL + "\\d+\\s+---\\s+(?:\\[[^\\]]*\\]\\s+)+([\\w.$]+)\\s*:\\s");
    private static final Pattern CONSOLE_LOGGER = Pattern.compile(
            "^" + LOG_TIMESTAMP + "\\[[^\\]]*\\]\\s+" + LOG_LEVEL + "([\\w.$]+)\\s+-\\s");
    private static final Pattern LAUNCHER_LINE = Pattern.compile("^\\[launcher ts=\\d+\\]\\s");
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\\x1b\\[[0-9;]*[mK]");
    private static final Set<String> EXPORT_LOGGERS = Set.of(
            "com.zeqi.ZeQiApplication",
            "com.zeqi.worker.manager.BrowserLauncherResolver",
            "com.zeqi.worker.manager.PlaywrightManager",
            "com.zeqi.application.service.CookieService",
            "com.zeqi.application.service.PlatformRiskCooldown",
            "com.zeqi.worker.scheduler.PlatformMonitorCoordinator",
            "com.zeqi.application.config.StartupRunner",
            "com.zeqi.application.controller.SystemLifecycleController",
            "com.zeqi.application.update.UpdateService",
            "org.springframework.boot.SpringApplication",
            "org.springframework.boot.web.embedded.tomcat.TomcatWebServer",
            "org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext",
            "org.apache.catalina.core.StandardService",
            "org.apache.catalina.core.StandardEngine"
    );
    private static final Pattern PII_MASK_MARKER = Pattern.compile("\\[已脱敏[^\\]]*\\]");

    private final ZeQiRuntimeProperties runtimeProperties;

    @Autowired
    public DiagnosticLogSanitizer(@Autowired(required = false) ZeQiRuntimeProperties runtimeProperties) {
        this.runtimeProperties = runtimeProperties;
    }

    public DiagnosticLogSanitizer() {
        this(null);
    }

    public String sanitizeText(String raw) {
        return sanitizeWithReport(raw).sanitizedText();
    }

    /** 启动器日志也可能混有后端 stdout/stderr，因此同样筛掉未经允许的 Java 日志和多行正文。 */
    static String filterExportableLog(String tail, boolean launcher) {
        return tail.lines()
                .map(line -> ANSI_ESCAPE.matcher(line).replaceAll(""))
                .filter(line -> isExportableLogLine(line, launcher))
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    private static boolean isExportableLogLine(String line, boolean launcher) {
        if (launcher && LAUNCHER_LINE.matcher(line).find()) {
            return true;
        }
        Matcher logger = FILE_LOGGER.matcher(line);
        if (!logger.find()) {
            logger = CONSOLE_LOGGER.matcher(line);
            if (!logger.find()) {
                return false;
            }
        }
        String recorded = logger.group(1);
        return EXPORT_LOGGERS.stream().anyMatch(allowed -> matchesLogger(recorded, allowed));
    }

    private static boolean matchesLogger(String recorded, String allowed) {
        String[] actual = recorded.split("\\.");
        String[] full = allowed.split("\\.");
        if (actual.length != full.length || !actual[actual.length - 1].equals(full[full.length - 1])) {
            return false;
        }
        for (int i = 0; i < actual.length - 1; i++) {
            if (!actual[i].equals(full[i]) && !actual[i].equals(full[i].substring(0, 1))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 剥离 URL 查询参数与锚点，仅保留 scheme + host + path。
     */
    public static String stripUrlQuery(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        String trimmed = rawUrl.trim();
        try {
            URI uri = URI.create(trimmed);
            if (uri.getScheme() != null && uri.getHost() != null) {
                StringBuilder sb = new StringBuilder();
                sb.append(uri.getScheme()).append("://").append(uri.getHost());
                if (uri.getPort() > 0) {
                    sb.append(":").append(uri.getPort());
                }
                if (uri.getRawPath() != null) {
                    sb.append(uri.getRawPath());
                }
                return sb.toString();
            }
        } catch (Exception ignored) {
        }
        int q = trimmed.indexOf('?');
        int h = trimmed.indexOf('#');
        int cut = q >= 0 && h >= 0 ? Math.min(q, h) : Math.max(q, h);
        return cut >= 0 ? trimmed.substring(0, cut) : trimmed;
    }

    /**
     * 对日志、诊断文本或事件摘要执行全链路强脱敏并统计各分类命中次数。
     */
    public SanitizeResult sanitizeWithReport(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new SanitizeResult("", Map.of(), 0);
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        String text = raw;

        // 1. 凭证、Cookie、密钥与 Webhook 强抹除
        int credCount = 0;
        ReplaceStep step = replaceAndCount(text, HTTP_SECRET_HEADER, "$1[REDACTED]");
        text = step.text();
        credCount += step.count();

        step = replaceAndCount(text, INLINE_SECRET_HEADER, "$1$2[REDACTED]");
        text = step.text();
        credCount += step.count();

        step = replaceAndCount(text, BEARER_TOKEN, "$1[REDACTED]");
        text = step.text();
        credCount += step.count();

        step = replaceAndCount(text, WEBHOOK_URL, "[REDACTED_WEBHOOK_URL]");
        text = step.text();
        credCount += step.count();

        step = replaceAndCount(text, KNOWN_API_KEYS, "[REDACTED_KEY]");
        text = step.text();
        credCount += step.count();

        step = replaceAndCount(text, PLATFORM_COOKIE_TOKEN, "$1$2[REDACTED]");
        text = step.text();
        credCount += step.count();

        step = replaceAndCount(text, SHORT_AUTH_COOKIE_TOKEN, "$1$2$3[REDACTED]");
        text = step.text();
        credCount += step.count();

        step = replaceAndCount(text, GENERIC_SECRET_KV, "$1$2[REDACTED]");
        text = step.text();
        credCount += step.count();
        addCount(counts, "credentialsAndKeys", credCount);

        // 2. URL 查询串剥离
        step = replaceAndCount(text, URL_WITH_QUERY, "$1?[REDACTED_QUERY]");
        text = step.text();
        addCount(counts, "urlQueries", step.count());

        // 3. 本机绝对路径与用户家目录脱敏
        step = replaceAndCount(text, WINDOWS_ABSOLUTE_PATH, "[PATH]");
        text = step.text();
        int pathCount = step.count();
        String userHome = System.getProperty("user.home", "");
        if (!userHome.isBlank()) {
            step = replaceLiteralIgnoreCase(text, userHome, "[USER_HOME]");
            text = step.text();
            pathCount += step.count();
            String fwdHome = userHome.replace('\\', '/');
            if (!fwdHome.equals(userHome)) {
                step = replaceLiteralIgnoreCase(text, fwdHome, "[USER_HOME]");
                text = step.text();
                pathCount += step.count();
            }
        }
        ZeQiRuntimeProperties props = runtimeProperties != null ? runtimeProperties : new ZeQiRuntimeProperties();
        String dataRoot = safePathString(props.resolveDataRoot());
        if (!dataRoot.isBlank()) {
            step = replaceLiteralIgnoreCase(text, dataRoot, "[DATA_DIR]");
            text = step.text();
            pathCount += step.count();
            String fwd = dataRoot.replace('\\', '/');
            if (!fwd.equals(dataRoot)) {
                step = replaceLiteralIgnoreCase(text, fwd, "[DATA_DIR]");
                text = step.text();
                pathCount += step.count();
            }
        }
        String workDir = safePathString(props.resolveWorkDir());
        if (!workDir.isBlank() && !workDir.equalsIgnoreCase(dataRoot)) {
            step = replaceLiteralIgnoreCase(text, workDir, "[APP_DIR]");
            text = step.text();
            pathCount += step.count();
            String fwd = workDir.replace('\\', '/');
            if (!fwd.equals(workDir)) {
                step = replaceLiteralIgnoreCase(text, fwd, "[APP_DIR]");
                text = step.text();
                pathCount += step.count();
            }
        }
        step = replaceAndCount(text, MAC_USER_PATH, "[USER_HOME]/[PATH]");
        text = step.text();
        pathCount += step.count();

        step = replaceAndCount(text, LINUX_USER_PATH, "[USER_HOME]/[PATH]");
        text = step.text();
        pathCount += step.count();
        addCount(counts, "localPaths", pathCount);

        // 4. 业务隐私字段脱敏（公司/岗位/打招呼/黑名单/JSON 字段）
        int businessCount = 0;
        step = replaceAndCount(text, BUSINESS_JSON_PRIVACY, "$1[REDACTED]$2");
        text = step.text();
        businessCount += step.count();

        step = replaceAndCount(text, BUSINESS_LABELED_PRIVACY, "$1[已脱敏]");
        text = step.text();
        businessCount += step.count();
        step = replaceAndCount(text, BUSINESS_ENGLISH_PRIVACY, "$1[REDACTED]");
        text = step.text();
        businessCount += step.count();
        addCount(counts, "businessPrivacy", businessCount);

        // 5. 复用 ResumeSanitizer 抹除手机号/固话/邮箱/身份证/微信QQ/住址/姓名
        int piiBefore = countPatternMatches(text, PII_MASK_MARKER);
        String afterPii = ResumeSanitizer.sanitizeField(text);
        int piiAfter = countPatternMatches(afterPii, PII_MASK_MARKER);
        text = afterPii;
        addCount(counts, "personalInfo", Math.max(0, piiAfter - piiBefore));

        int total = counts.values().stream().mapToInt(Integer::intValue).sum();
        return new SanitizeResult(text, Map.copyOf(counts), total);
    }

    private static String safePathString(Path path) {
        if (path == null) {
            return "";
        }
        try {
            return path.toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            return "";
        }
    }

    private record ReplaceStep(String text, int count) {
    }

    private static ReplaceStep replaceAndCount(String input, Pattern pattern, String replacement) {
        Matcher matcher = pattern.matcher(input);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        while (matcher.find()) {
            count++;
            matcher.appendReplacement(sb, replacement);
        }
        if (count == 0) {
            return new ReplaceStep(input, 0);
        }
        matcher.appendTail(sb);
        return new ReplaceStep(sb.toString(), count);
    }

    private static ReplaceStep replaceLiteralIgnoreCase(String input, String target, String replacement) {
        if (input == null || target == null || target.isEmpty()) {
            return new ReplaceStep(input == null ? "" : input, 0);
        }
        Pattern literal = Pattern.compile(Pattern.quote(target), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        return replaceAndCount(input, literal, Matcher.quoteReplacement(replacement));
    }

    private static int countPatternMatches(String input, Pattern pattern) {
        if (input == null || input.isEmpty()) {
            return 0;
        }
        Matcher m = pattern.matcher(input);
        int count = 0;
        while (m.find()) {
            count++;
        }
        return count;
    }

    private static void addCount(Map<String, Integer> counts, String key, int delta) {
        if (delta > 0) {
            counts.merge(key, delta, Integer::sum);
        }
    }
}
