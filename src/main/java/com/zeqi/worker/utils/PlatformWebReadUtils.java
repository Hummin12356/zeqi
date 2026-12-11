package com.zeqi.worker.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.zeqi.application.scoring.dto.ScoringModels;

import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 跨平台只读探测（自选期望 / 收藏 / 在线简历）共享工具。
 * <p>
 * 强制约束：
 * 1. 所有页面内兜底 fetch 统一携带 AbortController 6 秒超时（覆盖响应正文读取），严禁卡死共享 Playwright 线程；
 * 2. 统一映射 PlaywrightManager 平台键（51job 映射为 "51job"），防止 isLoggedIn 查错键；
 * 3. 薪资解析兼容 "15-25K" / "1.5-2.5万" / "15000-25000" 等四平台常见格式；
 * 4. DOM 在线简历兜底严格剔除 404 错误页、导航栏/页脚/ICP 版权样板，严禁将空壳页面误落库为简历。
 */
public final class PlatformWebReadUtils {

    private static final Pattern SALARY_WAN_PATTERN =
            Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*[-~—至]\\s*(\\d+(?:\\.\\d+)?)\\s*[万wW]");
    private static final Pattern SALARY_K_PATTERN =
            Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*[-~—至]\\s*(\\d+(?:\\.\\d+)?)\\s*[kK千]");
    private static final Pattern SALARY_RAW_PATTERN =
            Pattern.compile("(\\d{1,6})\\s*[-~—至]\\s*(\\d{1,6})");
    private static final Pattern BOILERPLATE_LINE_PATTERN = Pattern.compile(
            "(ICP备|公网安备|版权所有|违法.{0,4}举报|不良信息举报|电子营业执照|人力资源.?许可证|"
                    + "京ICP|沪ICP|粤ICP|关于我们|公司介绍|联系我们|诚聘英才|隐私条款|法律协议|防骗指南|"
                    + "扫码进公众号|扫码下载|APP下载|微信服务号|网站地图|友情链接|加入我们|意见反馈|"
                    + "400-\\d{3}-\\d{4}|此页面似乎不存在|我们找遍了所有地方|返回首页|即刻下载简历模板|"
                    + "一键更新在线简历|上传新附件|请上传DOC|您的简历有\\d+个优化项|去补充|屏蔽企业|"
                    + "职悟空|简历及联系方式|如果不想让猎头看到|未经.{1,20}同意|不得转载本网站|"
                    + "互联网协议.{0,6}IP.{0,6}地址归属地|监督电话|网络110报警|关爱未成年举报热线|"
                    + "简历完整度|你的简历已隐藏|取消隐藏|立即开放|手机号码保护|简历隐私|简历诊断|金卡服务|升级VIP解锁)"
    );
    private static final Set<String> SKELETON_MENU_LINES = Set.of(
            "在线简历", "中文简历", "英文简历", "基本信息", "个人优势", "求职状态", "求职状态 必填",
            "求职意向", "求职意向 必填", "添加求职意向", "工作经历", "工作／实习经历", "工作/实习经历",
            "教育经历", "项目经历", "培训经历", "语言能力", "专业技能", "添加专业技能", "获得证书",
            "附件", "预览简历", "下载简历", "简历优化", "简历模板", "职场课", "招聘方主动查看权限",
            "当前：", "当前:", "导入简历", "首页", "搜索", "职位", "校园", "校园招聘", "海归",
            "关于猎聘", "我要招人", "产品与服务", "人才招聘", "企业招聘", "使用与帮助", "账号注销",
            "发票制度", "资质公示", "帮助", "帮助中心", "常见问题", "新手引导", "导航", "职位搜索",
            "简历中心", "小程序", "简介", "合作"
    );
    private static final List<Pattern> RESUME_DOM_EVIDENCE = List.of(
            Pattern.compile("\\b(?:19|20)\\d{2}[.年/\\-]\\d{1,2}月?\\s*(?:[-—~至到]\\s*(?:(?:19|20)\\d{2}|至今|现在)|至今)"),
            Pattern.compile("学历\\s*[：:]\\s*\\S|(?:本科|专科|硕士|博士)(?:学历|学位|毕业)|(?:大学|学院).{0,16}(?:本科|硕士|博士)"),
            Pattern.compile("(?:公司|职位|职位名称|工作内容|岗位职责)\\s*[：:]\\s*\\S|任职于|负责.{4,}|主导.{4,}"),
            Pattern.compile("(?:学校|专业|项目名称|项目职责|专业技能|期望职位|求职意向)\\s*[：:]\\s*\\S")
    );

    public static final int MIN_USABLE_RESUME_CHARS = 30;
    public static final int DEFAULT_MAX_CAPTURED_JSON = 40;
    public static final int DEFAULT_MAX_JSON_CHARS = 1_200_000;
    private static final ZoneId SHANGHAI_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter YEAR_MONTH_FMT = DateTimeFormatter.ofPattern("yyyy.MM");
    private static final ObjectMapper LOG_MAPPER = new ObjectMapper();

    private PlatformWebReadUtils() {}

    /**
     * 将平台简历里的起止时间统一格式化为可读年月：
     * 自动识别 13 位毫秒时间戳（如智联 1706716800000）与 10 位秒时间戳，并将 "0" 结束时间识别为「至今」。
     */
    public static String formatResumePeriod(String start, String end) {
        String s = formatResumeDateToken(start, false);
        String e = formatResumeDateToken(end, true);
        if (s.isEmpty() && e.isEmpty()) return "";
        if (e.isEmpty()) return s + " - 至今";
        if (s.isEmpty()) return e;
        return s + " - " + e;
    }

    public static String formatResumeDateToken(String raw, boolean isEndDate) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty() || "null".equalsIgnoreCase(t)) return "";
        if ("0".equals(t) || "-1".equals(t)) return isEndDate ? "至今" : "";
        if (t.matches("\\d{12,13}")) {
            try {
                long ms = Long.parseLong(t);
                if (ms > 0) {
                    return Instant.ofEpochMilli(ms).atZone(SHANGHAI_ZONE).format(YEAR_MONTH_FMT);
                }
                return isEndDate ? "至今" : "";
            } catch (Exception ignored) {}
        }
        if (t.matches("\\d{9,10}")) {
            try {
                long sec = Long.parseLong(t);
                if (sec > 0) {
                    return Instant.ofEpochSecond(sec).atZone(SHANGHAI_ZONE).format(YEAR_MONTH_FMT);
                }
                return isEndDate ? "至今" : "";
            } catch (Exception ignored) {}
        }
        return t;
    }

    /**
     * 严格无 PII 的 JSON 结构摘要（仅输出顶层与一级子对象的键名，绝不输出任何值）。
     */
    public static String summarizeJsonKeysForLog(String json) {
        if (json == null || json.isBlank()) return "{}";
        try {
            JsonNode root = LOG_MAPPER.readTree(json);
            if (root == null || !root.isObject()) return "[]";
            List<String> parts = new ArrayList<>();
            Iterator<String> it = root.fieldNames();
            while (it.hasNext() && parts.size() < 12) {
                String k = it.next();
                JsonNode v = root.get(k);
                if (v != null && v.isObject()) {
                    List<String> sub = new ArrayList<>();
                    Iterator<String> sit = v.fieldNames();
                    while (sit.hasNext() && sub.size() < 10) sub.add(sit.next());
                    parts.add(k + "{" + String.join(",", sub) + "}");
                } else if (v != null && v.isArray()) {
                    parts.add(k + "[" + v.size() + "]");
                } else {
                    parts.add(k);
                }
            }
            return "{" + String.join(", ", parts) + "}";
        } catch (Exception e) {
            return "{invalid}";
        }
    }

    public static String toManagerPlatformKey(String rawPlatform) {
        String p = ScoringModels.normalizePlatform(rawPlatform);
        return ScoringModels.PLATFORM_JOB51.equals(p) ? "51job" : p;
    }

    public static String safePageUrl(Page page) {
        try {
            return page != null && page.url() != null ? page.url() : "";
        } catch (Exception e) {
            return "";
        }
    }

    public static void waitUntil(Page page, BooleanSupplier condition, long maxMs) {
        long deadline = System.currentTimeMillis() + Math.max(250L, maxMs);
        while (System.currentTimeMillis() < deadline) {
            try {
                if (condition.getAsBoolean()) return;
            } catch (Exception ignored) {}
            try {
                page.waitForTimeout(250);
            } catch (Exception e) {
                return;
            }
        }
    }

    public record CapturedJson(String url, String body) {}

    /** 保留响应来源用于校验，日志仅输出去除查询参数的路径。 */
    public static void captureJsonBodySafe(Response resp, List<CapturedJson> bucket) {
        captureJsonBodySafe(resp, bucket, null);
    }

    public static void captureJsonBodySafe(Response resp, List<CapturedJson> bucket, Consumer<CapturedJson> onCaptured) {
        if (resp == null || bucket.size() >= DEFAULT_MAX_CAPTURED_JSON) return;
        try {
            if (resp.status() != 200) return;
            String ct = resp.headers() != null
                    ? resp.headers().getOrDefault("content-type", resp.headers().getOrDefault("Content-Type", ""))
                    : "";
            String lowerCt = ct != null ? ct.toLowerCase(Locale.ROOT) : "";
            if (!lowerCt.isEmpty() && !lowerCt.contains("json") && !lowerCt.contains("text/plain")
                    && !lowerCt.contains("javascript")) {
                return;
            }
            String body = resp.text();
            if (body == null || body.length() > DEFAULT_MAX_JSON_CHARS) return;
            String trimmed = body.trim();
            if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return;
            CapturedJson captured = new CapturedJson(resp.url(), trimmed);
            bucket.add(captured);
            if (onCaptured != null) {
                onCaptured.accept(captured);
            }
        } catch (Exception ignored) {}
    }

    public static String stripQueryForLog(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return "";
        try {
            URI uri = URI.create(rawUrl);
            String host = uri.getHost() != null ? uri.getHost() : "";
            String path = uri.getPath() != null ? uri.getPath() : "";
            return host + path;
        } catch (Exception e) {
            int q = rawUrl.indexOf('?');
            return q >= 0 ? rawUrl.substring(0, q) : rawUrl;
        }
    }

    public static String summarizeApiPaths(List<CapturedJson> captures) {
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (CapturedJson capture : captures) {
            String p = stripQueryForLog(capture.url());
            if (!p.isBlank()) {
                unique.add(p);
                if (unique.size() >= 12) break;
            }
        }
        return unique.toString();
    }

    public static boolean isPageNotFound(Page page) {
        if (page == null) return false;
        try {
            String url = safePageUrl(page).toLowerCase(Locale.ROOT);
            if (url.contains("/404") || url.endsWith("404.html") || url.contains("notfound")) {
                return true;
            }
            Object raw = page.evaluate("""
                    () => {
                      const title = (document.title || '').toLowerCase();
                      const body = (document.body?.innerText || '').slice(0, 600);
                      return title.includes('404')
                        || /此页面似乎不存在|我们找遍了所有地方|您访问的页面不存在|页面不存在|404\\s*not\\s*found/i.test(body);
                    }
                    """);
            return Boolean.TRUE.equals(raw);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 在当前已登录页面导航链接中只读发现目标功能页 URL（例如「我的简历」「收藏职位」），严格限定同平台域名后缀。
     */
    public static String discoverNavUrl(Page page, List<String> keywords, List<String> allowedHostSuffixes) {
        if (page == null || keywords == null || keywords.isEmpty() || allowedHostSuffixes == null || allowedHostSuffixes.isEmpty()) {
            return null;
        }
        try {
            Object raw = page.evaluate("""
                    (kws) => {
                      const out = [];
                      const cur = (window.location.href || '').split('#')[0];
                      const links = document.querySelectorAll('a[href]');
                      for (const a of links) {
                        const rawHref = a.getAttribute('href') || '';
                        if (!rawHref || rawHref.startsWith('javascript:') || rawHref === '#') continue;
                        const href = a.href || '';
                        const text = (a.innerText || a.textContent || a.getAttribute('title') || '').replace(/\\s+/g, ' ').trim();
                        if (!href || !href.startsWith('http') || href.split('#')[0] === cur) continue;
                        const lowerHref = href.toLowerCase();
                        for (const kw of kws) {
                          if (!kw) continue;
                          if (text.includes(kw) || lowerHref.includes(kw.toLowerCase())) {
                            out.push({ href, text });
                            break;
                          }
                        }
                        if (out.length >= 20) break;
                      }
                      return out;
                    }
                    """, keywords);
            if (!(raw instanceof List<?> list)) return null;
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) continue;
                Object hrefObj = m.get("href");
                if (!(hrefObj instanceof String href) || href.isBlank()) continue;
                if (isAllowedHost(href, allowedHostSuffixes)) {
                    return href.trim();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static boolean isAllowedHost(String rawUrl, List<String> allowedHostSuffixes) {
        if (rawUrl == null || rawUrl.isBlank() || allowedHostSuffixes == null) return false;
        try {
            URI uri = URI.create(rawUrl.trim());
            if (uri.getUserInfo() != null) return false;
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
            if (!"https".equals(scheme) && !"http".equals(scheme)) return false;
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            if (host.isEmpty()) return false;
            for (String suffix : allowedHostSuffixes) {
                if (suffix == null || suffix.isBlank()) continue;
                String s = suffix.toLowerCase(Locale.ROOT).trim();
                if (host.equals(s) || host.endsWith("." + s)) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    public static String platformPath(String url, String domain) {
        if (!isAllowedHost(url, List.of(domain))) return "";
        String path = URI.create(url.trim()).normalize().getPath();
        return path == null ? "" : path.toLowerCase(Locale.ROOT);
    }

    public static boolean isResumeApiUrl(String url, String domain) {
        String path = platformPath(url, domain);
        return path.contains("resume") || path.contains("profile") || path.contains("/api-batch/parallel")
                || path.matches(".*(?:/cv(?:[/_.-].*|$)|(?:get|query|load)cv.*)");
    }

    public static Boolean explicitBoolean(JsonNode node) {
        if (node == null || (!node.isTextual() && !node.isIntegralNumber() && !node.isBoolean())) return null;
        return switch (node.asText().toLowerCase(Locale.ROOT)) {
            case "true", "1" -> true;
            case "false", "0" -> false;
            default -> null;
        };
    }

    public static boolean validBusinessEnvelope(JsonNode root, Set<String> codes, String statusField,
                                                Set<String> statuses, boolean requireStatus) {
        if (root == null || !root.isObject()) return false;
        JsonNode success = root.get("success");
        JsonNode code = root.get("code");
        JsonNode status = root.get(statusField);
        return (success == null || Boolean.TRUE.equals(explicitBoolean(success)))
                && (code == null || codes.contains(code.asText()))
                && (status == null || statuses.contains(status.asText().toLowerCase(Locale.ROOT)))
                && (!requireStatus || success != null || code != null || status != null);
    }

    public static JsonNode unwrapDataEnvelope(JsonNode root, Set<String> codes, String statusField, Set<String> statuses) {
        JsonNode data = root.path("data").isMissingNode() ? root : root.path("data");
        if (!data.isObject()) return data;
        if (!validBusinessEnvelope(data, codes, statusField, statuses, false)) return null;
        JsonNode nested = data.path("data");
        if (nested.isObject() && !validBusinessEnvelope(nested, codes, statusField, statuses, false)) return null;
        return nested.isContainerNode() ? nested : data;
    }

    /**
     * 在当前页面同源/凭证上下文中依次探测只读 JSON 接口（每个请求强制 6 秒超时，覆盖正文读取）。
     */
    public static List<CapturedJson> fetchCandidateJsonInPage(Page page, List<String> urls) {
        if (page == null || urls == null || urls.isEmpty()) return List.of();
        List<CapturedJson> out = new ArrayList<>();
        for (String url : urls) {
            if (url == null || url.isBlank()) continue;
            try {
                Object result = page.evaluate("""
                        async (targetUrl) => {
                          const controller = new AbortController();
                          const timer = setTimeout(() => controller.abort(), 6000);
                          try {
                            const res = await fetch(targetUrl, { credentials: 'include', redirect: 'error', signal: controller.signal });
                            if (!res.ok) return null;
                            const text = await res.text();
                            return text && text.trim().startsWith('{') ? { url: res.url, body: text } : null;
                          } catch (e) {
                            return null;
                          } finally {
                            clearTimeout(timer);
                          }
                        }
                        """, url);
                if (result instanceof Map<?, ?> response && response.get("body") instanceof String body
                        && !body.isBlank() && body.length() <= DEFAULT_MAX_JSON_CHARS
                        && response.get("url") instanceof String responseUrl) {
                    out.add(new CapturedJson(responseUrl, body));
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    public static boolean isCommonVerificationUrl(String url) {
        if (url == null || url.isBlank()) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        return lower.contains("/verify")
                || lower.contains("captcha")
                || lower.contains("security-check")
                || lower.contains("/web/passport/zp/security")
                || lower.contains("/waf")
                || lower.contains("safe.liepin.com")
                || lower.contains("sec.liepin.com")
                || lower.contains("antispider");
    }

    public static int[] parseSalaryKRange(String text) {
        if (text == null || text.isBlank()) return null;
        String trimmed = text.trim();
        Matcher mw = SALARY_WAN_PATTERN.matcher(trimmed);
        if (mw.find()) {
            try {
                int lo = Math.max(1, (int) Math.round(Double.parseDouble(mw.group(1)) * 10.0));
                int hi = Math.max(lo, (int) Math.round(Double.parseDouble(mw.group(2)) * 10.0));
                if (lo <= 300 && hi <= 500) return new int[]{lo, hi};
            } catch (NumberFormatException ignored) {}
        }
        Matcher mk = SALARY_K_PATTERN.matcher(trimmed);
        if (mk.find()) {
            try {
                int lo = Math.max(1, (int) Math.round(Double.parseDouble(mk.group(1))));
                int hi = Math.max(lo, (int) Math.round(Double.parseDouble(mk.group(2))));
                if (lo <= 300 && hi <= 500) return new int[]{lo, hi};
            } catch (NumberFormatException ignored) {}
        }
        Matcher mr = SALARY_RAW_PATTERN.matcher(trimmed);
        if (mr.find()) {
            try {
                int rawLo = Integer.parseInt(mr.group(1));
                int rawHi = Integer.parseInt(mr.group(2));
                if (rawLo >= 1000 && rawHi >= rawLo) {
                    int lo = Math.max(1, Math.round(rawLo / 1000f));
                    int hi = Math.max(lo, Math.round(rawHi / 1000f));
                    if (lo <= 300 && hi <= 500) return new int[]{lo, hi};
                } else if (rawLo >= 1 && rawLo <= 300 && rawHi >= rawLo && rawHi <= 500) {
                    return new int[]{rawLo, rawHi};
                }
            } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    public static String buildExpectLabel(String positionName, String cityName, String salaryDesc) {
        List<String> parts = new ArrayList<>();
        if (positionName != null && !positionName.isBlank()) parts.add(positionName.trim());
        if (cityName != null && !cityName.isBlank() && !cityName.matches("\\d+")) parts.add(cityName.trim());
        if (salaryDesc != null && !salaryDesc.isBlank()) parts.add(salaryDesc.trim());
        return String.join(" · ", parts);
    }

    public static int countEffectiveChars(String text) {
        if (text == null) return 0;
        String cleaned = text.replaceAll("[\\s#*\\-|>·•_:`]+", "");
        return cleaned.length();
    }

    public static String firstNonEmptyLine(String raw) {
        if (raw == null || raw.isBlank()) return null;
        for (String line : raw.split("\\r?\\n")) {
            String trimmed = line.replaceAll("\\s+", " ").trim();
            if (!trimmed.isEmpty()) return trimmed;
        }
        return null;
    }

    public static String firstText(JsonNode node, String... keys) {
        if (node == null || !node.isObject() || keys == null) return null;
        for (String key : keys) {
            JsonNode v = getFieldIgnoreCase(node, key);
            if (v != null && !v.isNull()) {
                if (v.isTextual()) {
                    String s = v.asText().trim();
                    if (!s.isEmpty()) return s;
                } else if (v.isNumber()) {
                    return v.asText();
                } else if (v.isObject()) {
                    String nested = firstText(v, "name", "label", "text", "value", "title", "cname", "desc");
                    if (nested != null && !nested.isBlank()) return nested;
                }
            }
        }
        return null;
    }

    public static JsonNode firstObject(JsonNode node, String... keys) {
        if (node == null || !node.isObject() || keys == null) return null;
        for (String key : keys) {
            JsonNode v = getFieldIgnoreCase(node, key);
            if (v != null && v.isObject() && !v.isEmpty()) return v;
        }
        return null;
    }

    public static JsonNode firstArray(JsonNode node, String... keys) {
        if (node == null || !node.isObject() || keys == null) return null;
        for (String key : keys) {
            JsonNode v = getFieldIgnoreCase(node, key);
            if (v != null && v.isArray() && !v.isEmpty()) return v;
        }
        return null;
    }

    public static JsonNode getFieldIgnoreCase(JsonNode node, String key) {
        if (node == null || !node.isObject() || key == null) return null;
        JsonNode exact = node.get(key);
        if (exact != null) return exact;
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String fn = names.next();
            if (fn != null && fn.equalsIgnoreCase(key)) {
                return node.get(fn);
            }
        }
        return null;
    }

    public static Integer parseOptionalPositiveInt(JsonNode node, String... keys) {
        if (node == null || !node.isObject() || keys == null) return null;
        for (String key : keys) {
            JsonNode v = getFieldIgnoreCase(node, key);
            if (v == null || v.isNull()) continue;
            if (v.isIntegralNumber() && v.intValue() > 0) return v.intValue();
            if (v.isFloatingPointNumber() && v.doubleValue() > 0) return (int) Math.round(v.doubleValue());
            if (v.isTextual()) {
                String s = v.asText().trim();
                if (s.matches("\\d{1,7}")) {
                    try {
                        int val = Integer.parseInt(s);
                        if (val > 0) return val;
                    } catch (NumberFormatException ignored) {}
                }
            }
        }
        return null;
    }

    public static List<String> extractStringList(JsonNode array, String... itemKeys) {
        if (array == null || !array.isArray()) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (JsonNode item : array) {
            if (item == null || item.isNull()) continue;
            if (item.isTextual()) {
                String s = item.asText().trim();
                if (!s.isEmpty()) out.add(s);
            } else if (item.isObject() && itemKeys != null) {
                String v = firstText(item, itemKeys);
                if (v != null && !v.isBlank()) out.add(v.trim());
            }
        }
        return new ArrayList<>(out);
    }

    public static String joinLabelsJson(List<String> tags) {
        if (tags == null || tags.isEmpty()) return null;
        List<String> clean = tags.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty() && s.length() <= 32)
                .distinct()
                .limit(12)
                .toList();
        if (clean.isEmpty()) return null;
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < clean.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(clean.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        sb.append(']');
        return sb.toString();
    }

    public static String buildResumeMarkdown(
            String heading,
            String baseSummary,
            String advantage,
            List<String> expectLines,
            List<String> skills,
            List<String> workBlocks,
            List<String> projectBlocks,
            List<String> eduBlocks
    ) {
        StringBuilder md = new StringBuilder();
        md.append("# ").append(heading != null && !heading.isBlank() ? heading.trim() : "平台在线简历").append("\n\n");
        if (baseSummary != null && !baseSummary.isBlank()) {
            md.append("## 基础信息\n").append(baseSummary.trim()).append("\n\n");
        }
        if (advantage != null && !advantage.isBlank()) {
            md.append("## 个人优势\n").append(advantage.trim()).append("\n\n");
        }
        if (expectLines != null && !expectLines.isEmpty()) {
            md.append("## 求职意向\n");
            for (String line : expectLines) {
                if (line != null && !line.isBlank()) md.append(line.trim()).append("\n");
            }
            md.append("\n");
        }
        if (skills != null && !skills.isEmpty()) {
            md.append("## 专业技能\n").append(String.join("、", skills)).append("\n\n");
        }
        if (workBlocks != null && !workBlocks.isEmpty()) {
            md.append("## 工作经历\n");
            for (String block : workBlocks) {
                if (block != null && !block.isBlank()) md.append(block.trim()).append("\n\n");
            }
        }
        if (projectBlocks != null && !projectBlocks.isEmpty()) {
            md.append("## 项目经历\n");
            for (String block : projectBlocks) {
                if (block != null && !block.isBlank()) md.append(block.trim()).append("\n\n");
            }
        }
        if (eduBlocks != null && !eduBlocks.isEmpty()) {
            md.append("## 教育经历\n");
            for (String block : eduBlocks) {
                if (block != null && !block.isBlank()) md.append(block.trim()).append("\n");
            }
            md.append("\n");
        }
        return md.toString().trim();
    }

    /**
     * 过滤掉页面导航/版权/空壳标题后的简历正文清洗器（便于单测直接验证防污染边界）。
     */
    public static String cleanResumeDomLines(List<String> rawLines, String heading) {
        if (rawLines == null || rawLines.isEmpty()) return null;
        List<String> kept = new ArrayList<>();
        int substantiveChars = 0;
        for (String line : rawLines) {
            if (line == null) continue;
            String s = line.replaceAll("\\s+", " ").trim();
            if (s.isEmpty()) continue;
            if (BOILERPLATE_LINE_PATTERN.matcher(s).find()) continue;
            if (SKELETON_MENU_LINES.contains(s)) continue;
            if (s.matches("^(编辑|添加|删除|保存|取消|上传附件简历|附件简历管理|刷新简历|隐私设置|导出|下载|预览|修改|切换城市|消息\\s*\\|.*|欢迎回来.*)$")) {
                continue;
            }
            if (s.contains("[切换城市]") || s.startsWith("消息 |")) continue;
            kept.add(s);
            if (s.length() >= 8) {
                substantiveChars += countEffectiveChars(s);
            }
            if (kept.size() >= 220) break;
        }
        String joined = String.join("\n", kept).trim();
        // 严禁把仅有几个字或空壳目录项的页面当作有效在线简历
        long evidenceCount = RESUME_DOM_EVIDENCE.stream().filter(pattern -> pattern.matcher(joined).find()).count();
        if (substantiveChars < 45 || countEffectiveChars(joined) < 55 || evidenceCount < 2) {
            return null;
        }
        String body = joined.length() > 14_000 ? joined.substring(0, 14_000) : joined;
        return "# " + (heading != null && !heading.isBlank() ? heading.trim() : "平台在线简历") + "\n\n" + body;
    }

    public static String extractResumeDomText(Page page, List<String> containerSelectors, String heading) {
        if (page == null || isPageNotFound(page)) return null;
        try {
            Object raw = page.evaluate("""
                    (selectors) => {
                      const candidates = [];
                      const seen = new Set();
                      const junk = 'header, nav, footer, aside, script, style, noscript, iframe, [hidden], [aria-hidden="true"], [class*="footer"], [class*="copyright"], [class*="qrcode"], [class*="qr-code"], [class*="popup"], [class*="modal"], [class*="optimize"], [class*="banner"], [class*="sidebar"], [class*="nav-"]';
                      for (const selector of selectors) {
                        const target = document.querySelector(selector);
                        if (!target || seen.has(target) || (target.innerText || '').trim().length < 50) continue;
                        seen.add(target);

                        const lines = [];
                        let line = '';
                        const endLine = () => {
                          const cleaned = line.replace(/\\s+/g, ' ').trim();
                          if (cleaned) lines.push(cleaned);
                          line = '';
                        };
                        const visit = (node) => {
                          if (lines.length >= 320) return;
                          if (node.nodeType === Node.TEXT_NODE) {
                            line += node.nodeValue.replace(/\\s+/g, ' ');
                            return;
                          }
                          if (!(node instanceof HTMLElement) || node.matches(junk)) return;
                          const style = getComputedStyle(node);
                          if (style.display === 'none' || style.visibility === 'hidden') return;
                          if (node.tagName === 'BR') {
                            endLine();
                            return;
                          }
                          const block = !['inline', 'inline-block', 'inline-flex', 'inline-grid', 'contents', 'table-cell'].includes(style.display);
                          if (block) endLine();
                          for (const child of node.childNodes) visit(child);
                          if (block) endLine();
                        };
                        visit(target);
                        endLine();
                        candidates.push(lines.slice(0, 320));
                      }
                      return candidates;
                    }
                    """, containerSelectors != null ? containerSelectors : List.of());
            if (raw instanceof List<?> candidates) {
                for (Object candidate : candidates) {
                    if (!(candidate instanceof List<?> list)) continue;
                    List<String> lines = list.stream().filter(String.class::isInstance).map(String.class::cast).toList();
                    String markdown = cleanResumeDomLines(lines, heading);
                    if (markdown != null) return markdown;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static List<String> extractAttachmentNamesFromDom(Page page) {
        if (page == null) return List.of();
        try {
            Object raw = page.evaluate("""
                    () => {
                      const out = [];
                      const seen = new Set();
                      const re = /[^\\s\\\\/]+\\.(?:pdf|docx?|PDF|DOCX?)/g;
                      const nodes = document.querySelectorAll('[class*="attach"], [class*="annex"], [class*="file"], a[href*=".pdf"], a[href*=".doc"]');
                      for (const el of nodes) {
                        const txt = (el.innerText || el.getAttribute('title') || '').trim();
                        const m = txt.match(re);
                        if (m) {
                          for (const name of m) {
                            if (!seen.has(name) && out.length < 5) {
                              seen.add(name);
                              out.push(name);
                            }
                          }
                        }
                      }
                      return out;
                    }
                    """);
            if (raw instanceof List<?> list) {
                List<String> out = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof String s && !s.isBlank()) out.add(s.trim());
                }
                return out;
            }
        } catch (Exception ignored) {}
        return List.of();
    }

    public static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }
}
