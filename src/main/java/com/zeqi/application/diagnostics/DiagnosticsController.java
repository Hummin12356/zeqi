package com.zeqi.application.diagnostics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.WaitUntilState;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.ConfigService.BrowserSettingsSnapshot;
import com.zeqi.worker.manager.BrowserLauncherResolver;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserEngineMode;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserProxyMode;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserSource;
import com.zeqi.worker.manager.BrowserLauncherResolver.DetectedBrowser;
import com.zeqi.worker.manager.BrowserLauncherResolver.ResolvedBrowser;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 本地诊断、一键环境与风控体检、脱敏摘要与诊断包导出接口（全部强制本机回环访问）。
 */
@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/diagnostics")
public class DiagnosticsController {

    static final int LOG_TAIL_MAX_LINES = 1000;
    private static final URI BOSS_PROBE = URI.create("https://www.zhipin.com");
    private static final List<String> MONITORED_PLATFORMS = List.of("boss", "zhilian", "liepin", "51job", "wpin");
    private static final List<String> ECHO_HEADER_ALLOWLIST = List.of(
            "User-Agent",
            "Sec-CH-UA",
            "Sec-CH-UA-Mobile",
            "Sec-CH-UA-Platform",
            "Sec-CH-UA-Full-Version-List",
            "Accept-Language",
            "Accept-Encoding"
    );
    private static final Pattern CHROME_MAJOR_PATTERN = Pattern.compile("(?:Chrome|Edg)/(\\d+)\\.");
    private static final Pattern SEC_CH_UA_MAJOR_PATTERN = Pattern.compile("\"(?:Google Chrome|Microsoft Edge|Chromium)\";v=\"(\\d+)\"");
    private static final DateTimeFormatter BUNDLE_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final DateTimeFormatter DISPLAY_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final BrowserDiagnosticsService diagnosticsService;
    private final DiagnosticLogSanitizer sanitizer;
    private final PlaywrightManager playwrightManager;
    private final ConfigService configService;
    private final ZeQiRuntimeProperties runtimeProperties;
    private final PlatformMonitorCoordinator monitorCoordinator;
    private final ObjectProvider<BuildProperties> buildPropertiesProvider;
    private final String fallbackVersion;
    private final ObjectMapper prettyMapper;

    private volatile Map<String, Object> lastSelfCheckReport;

    @Autowired
    public DiagnosticsController(
            BrowserDiagnosticsService diagnosticsService,
            DiagnosticLogSanitizer sanitizer,
            PlaywrightManager playwrightManager,
            ConfigService configService,
            @Autowired(required = false) ZeQiRuntimeProperties runtimeProperties,
            @Autowired(required = false) PlatformMonitorCoordinator monitorCoordinator,
            @Autowired(required = false) ObjectProvider<BuildProperties> buildPropertiesProvider,
            @Value("${spring.info.app.version:1.1.8}") String fallbackVersion
    ) {
        this.diagnosticsService = diagnosticsService;
        this.sanitizer = sanitizer;
        this.playwrightManager = playwrightManager;
        this.configService = configService;
        this.runtimeProperties = runtimeProperties != null ? runtimeProperties : new ZeQiRuntimeProperties();
        this.monitorCoordinator = monitorCoordinator;
        this.buildPropertiesProvider = buildPropertiesProvider;
        this.fallbackVersion = fallbackVersion;
        this.prettyMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    /**
     * 本机回环请求头回显（严格白名单放行，绝不回显 Cookie / Authorization 等敏感头）。
     */
    @GetMapping("/echo-headers")
    public ResponseEntity<Map<String, Object>> echoHeaders(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "请求头回显仅允许本机回环调用");
        Map<String, String> echoed = new LinkedHashMap<>();
        for (String name : ECHO_HEADER_ALLOWLIST) {
            String value = request.getHeader(name);
            if (value != null && !value.isBlank()) {
                echoed.put(name, value);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("headers", echoed);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    /**
     * 执行 5 项本地一键环境与风控体检（耗时约 3-8 秒；采集任务运行中自动跳过主动探针，不抢浏览器）。
     */
    @PostMapping("/self-check")
    public ResponseEntity<Map<String, Object>> runSelfCheck(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "一键体检仅允许本机运行");
        int localPort = request != null && request.getLocalPort() > 0 ? request.getLocalPort() : 9527;
        Map<String, Object> report = buildSelfCheckReport(localPort, true);
        lastSelfCheckReport = report;
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(report);
    }

    /**
     * 返回脱敏后的精简 Markdown 诊断摘要，供「复制诊断信息」一键粘贴反馈。
     */
    @GetMapping("/summary")
    public ResponseEntity<Map<String, Object>> getDiagnosticSummary(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "诊断摘要仅允许本机读取");
        Map<String, Object> report = lastSelfCheckReport != null
                ? lastSelfCheckReport
                : buildSelfCheckReport(request != null ? request.getLocalPort() : 9527, false);
        String markdown = sanitizer.sanitizeText(renderSummaryMarkdown(report));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("generatedAt", LocalDateTime.now().format(DISPLAY_TS_FMT));
        resp.put("markdown", markdown);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(resp);
    }

    /**
     * 脱敏诊断包导出前预览：返回白名单文件列表、脱敏分类命中统计与示例片段，零敏感明文。
     */
    @GetMapping("/bundle-preview")
    public ResponseEntity<Map<String, Object>> previewDiagnosticBundle(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "诊断包预览仅允许本机访问");
        PreparedBundle bundle = prepareBundleContents(request != null ? request.getLocalPort() : 9527);
        List<Map<String, Object>> fileMeta = new ArrayList<>();
        for (BundleFile file : bundle.files()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", file.name());
            m.put("description", file.description());
            m.put("lineCount", file.lineCount());
            m.put("sizeBytes", file.bytes().length);
            m.put("redactionCount", file.redactionCount());
            fileMeta.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("files", fileMeta);
        resp.put("redactionCounts", bundle.redactionCounts());
        resp.put("totalRedactions", bundle.totalRedactions());
        resp.put("sampleSnippet", bundle.sampleSnippet());
        resp.put("excludedGuarantees", List.of(
                "不包含本地数据库文件（zeqi.db）及任何岗位、简历与笔记记录",
                "不包含 Cookie 明文、browser-data 目录或平台登录令牌",
                "不包含大模型 API Key、Webhook 密钥、高德 Key 与本机用户名路径",
                "日志仅截取最近 1000 行并经全链路强脱敏（URL 参数、公司/岗位名、手机号/邮箱/微信均已抹除）"
        ));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(resp);
    }

    /**
     * 导出强脱敏诊断包（仅含白名单 3-4 个脱敏文本/JSON 文件，使用 JDK 原生 ZipOutputStream）。
     */
    @GetMapping("/bundle.zip")
    public ResponseEntity<byte[]> downloadDiagnosticBundle(HttpServletRequest request) throws IOException {
        LocalAccessGuard.requireLocalAccess(request, "诊断包导出仅允许本机访问");
        PreparedBundle bundle = prepareBundleContents(request != null ? request.getLocalPort() : 9527);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (BundleFile file : bundle.files()) {
                ZipEntry entry = new ZipEntry(file.name());
                zos.putNextEntry(entry);
                zos.write(file.bytes());
                zos.closeEntry();
            }
        }

        String fileName = "zeqi-diagnostics-" + LocalDateTime.now().format(BUNDLE_TS_FMT) + ".zip";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/zip"));
        headers.setContentDisposition(ContentDisposition.attachment().filename(fileName).build());
        headers.setCacheControl(CacheControl.noStore());
        return ResponseEntity.ok().headers(headers).body(baos.toByteArray());
    }

    private Map<String, Object> buildSelfCheckReport(int localPort, boolean allowActiveBrowserProbe) {
        long startMs = System.currentTimeMillis();
        List<Map<String, Object>> checks = new ArrayList<>();
        BrowserSettingsSnapshot settings = browserSettings();

        Map<String, Object> quickFixRef = new LinkedHashMap<>();
        Map<String, Object> fpCheck = buildFingerprintCheck(localPort, allowActiveBrowserProbe, quickFixRef, settings.proxyMode());
        // 在主动探针拉起浏览器后再汇总环境卡片，确保卡片 1 如实呈现本次启动的实际内核、版本与隔离目录
        Map<String, Object> envCheck = buildEnvironmentCheck(settings);
        checks.add(envCheck);
        checks.add(fpCheck);

        Map<String, Object> netCheck = buildNetworkCheck(allowActiveBrowserProbe, settings.proxyMode());
        checks.add(netCheck);

        Map<String, Object> sessionCheck = buildSessionsCheck();
        checks.add(sessionCheck);

        Map<String, Object> eventsCheck = buildEventsCheck();
        checks.add(eventsCheck);

        String overallStatus = "OK";
        for (Map<String, Object> check : checks) {
            String st = String.valueOf(check.getOrDefault("status", "OK"));
            if ("ERROR".equals(st)) {
                overallStatus = "ERROR";
                break;
            }
            if ("WARN".equals(st)) {
                overallStatus = "WARN";
            }
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("success", true);
        report.put("generatedAt", LocalDateTime.now().format(DISPLAY_TS_FMT));
        report.put("durationMs", System.currentTimeMillis() - startMs);
        report.put("activeProbeExecuted", allowActiveBrowserProbe);
        report.put("overallStatus", overallStatus);
        report.put("appVersion", resolveAppVersion());
        report.put("runMode", runtimeProperties.getResolvedRunMode().name());
        report.put("osFamily", BrowserLauncherResolver.detectOsFamily());
        if (!quickFixRef.isEmpty()) {
            report.put("quickFix", quickFixRef);
        }
        report.put("checks", checks);
        return report;
    }

    private Map<String, Object> buildEnvironmentCheck(BrowserSettingsSnapshot settings) {
        String osFamily = BrowserLauncherResolver.detectOsFamily();
        BrowserEngineMode engineMode = settings.engineMode();
        List<DetectedBrowser> detected = BrowserLauncherResolver.detectAvailableBrowsers(runtimeProperties);
        boolean driverPresent = BrowserLauncherResolver.resolvePatchrightDriver(runtimeProperties).isPresent();
        boolean nodePresent = BrowserLauncherResolver.resolveNodeExecutable(runtimeProperties).isPresent();
        boolean hasCandidates = !BrowserLauncherResolver.resolveBrowserCandidates(
                runtimeProperties, engineMode, settings.customPath()).isEmpty();

        PlaywrightManager.ActiveBrowserSession session = playwrightManager != null
                ? playwrightManager.getActiveBrowserSession() : null;
        boolean running = session != null;
        ResolvedBrowser active = running ? session.browser() : null;
        String activeVersion = running ? session.version() : null;

        String status = "OK";
        List<String> suggestions = new ArrayList<>();
        if (!hasCandidates) {
            status = running ? "WARN" : "ERROR";
            suggestions.add("当前设置找不到可启动的浏览器，请检查自定义路径或切换浏览器内核");
        } else if (!driverPresent || !nodePresent) {
            status = "WARN";
            if (!driverPresent) {
                suggestions.add("未找到内置 Patchright 驱动目录，将回退普通驱动，反检测能力可能下降");
            }
            if (!nodePresent) {
                suggestions.add("未找到 Node.js 运行时，抓岗浏览器可能无法启动");
            }
        }

        List<Map<String, Object>> browserSummaryList = new ArrayList<>();
        for (DetectedBrowser b : detected) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("source", b.source().name());
            item.put("label", b.label());
            item.put("available", b.available());
            item.put("profileDir", b.profileDirName());
            browserSummaryList.add(item);
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("appVersion", resolveAppVersion());
        details.put("buildTime", resolveBuildTime());
        details.put("runMode", runtimeProperties.getResolvedRunMode().name());
        details.put("osName", System.getProperty("os.name", "unknown"));
        details.put("osFamily", osFamily);
        details.put("osArch", System.getProperty("os.arch", "unknown"));
        details.put("javaVersion", System.getProperty("java.version", "unknown"));
        details.put("patchrightDriverReady", driverPresent);
        details.put("nodeRuntimeReady", nodePresent);
        details.put("configuredEngineMode", engineMode.name());
        details.put("configuredEngineModeLabel", engineMode.getLabel());
        details.put("configuredProxyMode", settings.proxyMode().name());
        details.put("browserRunning", running);
        details.put("activeBrowserSource", active != null ? active.source().name() : null);
        details.put("activeBrowserLabel", active != null ? active.source().getLabel() : null);
        details.put("activeBrowserVersion", activeVersion);
        details.put("activeProfileDir", running ? session.profileDir().getFileName().toString() : null);
        details.put("detectedBrowsers", browserSummaryList);

        String summary = running && active != null
                ? "运行中：" + active.source().getLabel() + (activeVersion != null ? " " + activeVersion : "")
                + " · " + runtimeProperties.getResolvedRunMode().name() + " / " + osFamily
                : hasCandidates ? "浏览器待命中，当前策略有可用的启动候选"
                : "当前浏览器策略无可用的启动候选";

        return checkItem("environment", "运行环境与浏览器引擎", status, summary, details, suggestions);
    }

    private Map<String, Object> buildFingerprintCheck(
            int localPort,
            boolean allowActiveBrowserProbe,
            Map<String, Object> quickFixOut,
            BrowserProxyMode configuredProxyMode
    ) {
        Map<String, Object> details = new LinkedHashMap<>();
        List<String> suggestions = new ArrayList<>();

        if (!allowActiveBrowserProbe) {
            details.put("probeSkipped", true);
            details.put("reason", "STATIC_SNAPSHOT");
            return checkItem("fingerprint", "真实请求头与指纹一致性", "OK",
                    "静态摘要模式（点击「一键运行体检」可触发实时浏览器请求头与指纹校验）", details, suggestions);
        }

        if (playwrightManager == null) {
            return checkItem("fingerprint", "真实请求头与指纹一致性", "WARN",
                    "浏览器管理器未就绪，已跳过主动探针", details, suggestions);
        }

        String busyReason = playwrightManager.getBrowserBusyReason();
        if (busyReason != null) {
            details.put("probeSkipped", true);
            details.put("reason", "BROWSER_BUSY");
            details.put("busyReason", busyReason);
            suggestions.add("待当前采集或同步任务结束后，可再次点击体检获取实时请求头与指纹校验结果");
            return checkItem("fingerprint", "真实请求头与指纹一致性", "WARN",
                    "采集任务运行中，已跳过主动探针，仅返回静态快照", details, suggestions);
        }

        if (runtimeProperties.getResolvedRunMode() == ZeQiRuntimeProperties.RunMode.SERVER
                && !playwrightManager.isInitialized()) {
            details.put("probeSkipped", true);
            details.put("reason", "SERVER_MODE_STANDBY");
            suggestions.add("当前为无头服务端模式（SERVER），为避免弹出图形窗口已跳过主动探针");
            return checkItem("fingerprint", "真实请求头与指纹一致性", "OK",
                    "服务端模式且浏览器待命中，已自动跳过图形窗口探针", details, suggestions);
        }

        boolean locked = false;
        if (monitorCoordinator != null) {
            locked = monitorCoordinator.tryAcquireBrowserMaintenanceLock();
            if (!locked) {
                details.put("probeSkipped", true);
                details.put("reason", "BROWSER_BUSY");
                return checkItem("fingerprint", "真实请求头与指纹一致性", "WARN",
                        "检测到后台采集槽位占用中，已跳过浏览器主动探针", details, suggestions);
            }
        }

        try {
            playwrightManager.ensureBrowserContextReady();
            ResolvedBrowser active = playwrightManager.getActiveBrowser();
            BrowserProxyMode activeProxy = playwrightManager.getActiveProxyMode();
            String echoUrl = "http://127.0.0.1:" + localPort + "/api/diagnostics/echo-headers";

            Map<String, Object> probeData = playwrightManager.callOnPlaywright(() -> {
                Map<String, Object> out = new LinkedHashMap<>();
                Page probe = null;
                try {
                    probe = playwrightManager.getContext().newPage();
                    probe.setDefaultTimeout(7_000);
                    probe.navigate(echoUrl, new Page.NavigateOptions()
                            .setTimeout(7_000)
                            .setWaitUntil(WaitUntilState.LOAD));
                    String bodyText = probe.innerText("body");
                    out.put("echoRaw", bodyText);

                    @SuppressWarnings("unchecked")
                    Map<String, Object> jsProps = (Map<String, Object>) probe.evaluate("""
                            async () => {
                                const uaData = navigator.userAgentData;
                                let highEntropy = null;
                                if (uaData && typeof uaData.getHighEntropyValues === 'function') {
                                    try {
                                        highEntropy = await uaData.getHighEntropyValues([
                                            'brands', 'fullVersionList', 'platform', 'platformVersion'
                                        ]);
                                    } catch (e) {}
                                }
                                let h264 = '';
                                let aac = '';
                                try {
                                    const v = document.createElement('video');
                                    h264 = v.canPlayType('video/mp4; codecs="avc1.42E01E"') || '';
                                    const a = document.createElement('audio');
                                    aac = a.canPlayType('audio/mp4; codecs="mp4a.40.2"') || '';
                                } catch (e) {}
                                let webglRenderer = '';
                                try {
                                    const c = document.createElement('canvas');
                                    const gl = c.getContext('webgl') || c.getContext('experimental-webgl');
                                    if (gl) {
                                        const ext = gl.getExtension('WEBGL_debug_renderer_info');
                                        webglRenderer = ext
                                            ? String(gl.getParameter(ext.UNMASKED_RENDERER_WEBGL) || '')
                                            : String(gl.getParameter(gl.RENDERER) || '');
                                    }
                                } catch (e) {}
                                return {
                                    webdriver: navigator.webdriver === true ? 'true' : (navigator.webdriver === false ? 'false' : String(navigator.webdriver)),
                                    userAgent: navigator.userAgent || '',
                                    platform: navigator.platform || '',
                                    isSecureContext: Boolean(window.isSecureContext),
                                    uaDataBrands: uaData && Array.isArray(uaData.brands)
                                        ? uaData.brands.map(b => b.brand + ' ' + b.version)
                                        : [],
                                    highEntropyFullVersionList: highEntropy && Array.isArray(highEntropy.fullVersionList)
                                        ? highEntropy.fullVersionList.map(b => b.brand + ' ' + b.version)
                                        : [],
                                    h264Supported: h264 !== '',
                                    aacSupported: aac !== '',
                                    webglRenderer: webglRenderer,
                                    cdcKeys: Object.keys(window).filter(k => k.startsWith('cdc_'))
                                };
                            }""");
                    out.put("js", jsProps);
                    return out;
                } finally {
                    if (probe != null) {
                        try {
                            probe.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            });

            Map<String, String> httpHeaders = parseEchoedHeaders(probeData.get("echoRaw"));
            @SuppressWarnings("unchecked")
            Map<String, Object> js = (Map<String, Object>) probeData.getOrDefault("js", Map.of());

            String webdriver = String.valueOf(js.getOrDefault("webdriver", "unknown"));
            String jsUa = String.valueOf(js.getOrDefault("userAgent", ""));
            String httpUa = httpHeaders.getOrDefault("User-Agent", "");
            String secChUa = httpHeaders.getOrDefault("Sec-CH-UA", "");
            @SuppressWarnings("unchecked")
            List<String> uaDataBrands = js.get("uaDataBrands") instanceof List<?> list
                    ? list.stream().map(String::valueOf).toList()
                    : List.of();
            @SuppressWarnings("unchecked")
            List<String> cdcKeys = js.get("cdcKeys") instanceof List<?> list
                    ? list.stream().map(String::valueOf).toList()
                    : List.of();

            details.put("activeSource", active != null ? active.source().name() : null);
            details.put("activeLabel", active != null ? active.source().getLabel() : null);
            details.put("httpHeaders", httpHeaders);
            details.put("webdriver", webdriver);
            details.put("uaDataBrands", uaDataBrands);
            details.put("h264Supported", Boolean.TRUE.equals(js.get("h264Supported")));
            details.put("aacSupported", Boolean.TRUE.equals(js.get("aacSupported")));
            details.put("webglRenderer", sanitizer.sanitizeText(String.valueOf(js.getOrDefault("webglRenderer", ""))));
            details.put("cdcResidueCount", cdcKeys.size());

            String status = "OK";
            List<String> issues = new ArrayList<>();

            if (!"false".equalsIgnoreCase(webdriver)) {
                status = "ERROR";
                issues.add("navigator.webdriver=" + webdriver + "（异常，正常应为 false）");
                suggestions.add("请确认 Patchright 驱动完整，避免使用不支持反检测的旧版驱动");
            }
            if (!cdcKeys.isEmpty()) {
                status = "ERROR";
                issues.add("检测到 " + cdcKeys.size() + " 项自动化 cdc_ 残留特征");
            }

            boolean hasCommercialBrand = containsCommercialBrand(secChUa)
                    || uaDataBrands.stream().anyMatch(DiagnosticsController::containsCommercialBrand);
            if (!hasCommercialBrand) {
                if (!"ERROR".equals(status)) {
                    status = "WARN";
                }
                issues.add("Sec-CH-UA 缺少 Google Chrome / Microsoft Edge 商业品牌标识");
                List<DetectedBrowser> hostCommercial = BrowserLauncherResolver.detectAvailableBrowsers(runtimeProperties)
                        .stream()
                        .filter(b -> b.available()
                                && (b.source() == BrowserSource.SYSTEM_CHROME || b.source() == BrowserSource.SYSTEM_EDGE))
                        .toList();
                if (!hostCommercial.isEmpty()) {
                    suggestions.add("当前使用开源 Chromium，若 Boss 等平台频繁掉线，可点击下方按钮一键切换为「本机 Chrome / Edge 优先」做对照测试");
                    quickFixOut.put("action", "SWITCH_TO_SYSTEM_FIRST");
                    quickFixOut.put("recommendedMode", BrowserEngineMode.SYSTEM_FIRST.name());
                    quickFixOut.put("label", "一键切换为本机 Chrome / Edge 优先");
                    quickFixOut.put("availableTargets", hostCommercial.stream().map(DetectedBrowser::label).toList());
                } else {
                    suggestions.add("当前使用开源 Chromium 且未检测到本机 Chrome/Edge；如遇高频掉线，可安装正式版 Chrome 或 Edge 后在设置页切换");
                }
            }

            String uaMajor = extractMajor(CHROME_MAJOR_PATTERN, httpUa.isBlank() ? jsUa : httpUa);
            String chMajor = extractMajor(SEC_CH_UA_MAJOR_PATTERN, secChUa);
            if (uaMajor != null && chMajor != null && !uaMajor.equals(chMajor)) {
                if (!"ERROR".equals(status)) {
                    status = "WARN";
                }
                issues.add("User-Agent 主版本(" + uaMajor + ") 与 Sec-CH-UA 主版本(" + chMajor + ") 不一致");
            }

            if (httpHeaders.isEmpty()) {
                if (!"ERROR".equals(status)) {
                    status = "WARN";
                }
                issues.add("未能读取本机回环请求头回显");
                if (activeProxy == BrowserProxyMode.SYSTEM) {
                    suggestions.add("检测到浏览器处于「跟随系统代理」模式，请确认代理工具已放行 127.0.0.1 与 localhost 回环地址");
                }
            }

            details.put("issues", issues);
            String summary = issues.isEmpty()
                    ? "请求头与指纹自洽（webdriver=false，含商业浏览器品牌，无 cdc_ 残留）"
                    : String.join("；", issues);
            return checkItem("fingerprint", "真实请求头与指纹一致性", status, summary, details, suggestions);
        } catch (Exception e) {
            String errMsg = sanitizer.sanitizeText(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            details.put("error", errMsg);
            if (configuredProxyMode == BrowserProxyMode.SYSTEM) {
                suggestions.add("若代理工具拦截了本机 127.0.0.1 回环请求，请在代理软件的绕过列表中添加 127.0.0.1 和 localhost");
            } else {
                suggestions.add("可尝试在「设置 → 外观与系统」中切换浏览器内核或检查本机安全软件是否拦截了浏览器进程");
            }
            return checkItem("fingerprint", "真实请求头与指纹一致性", "WARN",
                    "主动指纹探针执行失败：" + errMsg, details, suggestions);
        } finally {
            if (locked && monitorCoordinator != null) {
                monitorCoordinator.releaseBrowserMaintenanceLock();
            }
        }
    }

    private Map<String, Object> buildNetworkCheck(boolean runReachabilityProbe, BrowserProxyMode proxyMode) {
        String osFamily = BrowserLauncherResolver.detectOsFamily();
        DiagnosticProxySettings.Route systemProxy = DiagnosticProxySettings.detect(osFamily, BOSS_PROBE);
        boolean systemProxyEnabled = systemProxy.enabled();

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("configuredProxyMode", proxyMode.name());
        details.put("configuredProxyModeLabel", proxyMode.getLabel());
        details.put("systemProxy", systemProxy.summary());

        List<String> suggestions = new ArrayList<>();
        String status = "OK";
        String summary;

        if (runReachabilityProbe && proxyMode == BrowserProxyMode.SYSTEM && systemProxy.indeterminate()) {
            summary = "已检测到系统代理，可达性请以采集浏览器实际访问为准";
        } else if (runReachabilityProbe) {
            InetSocketAddress address = proxyMode == BrowserProxyMode.SYSTEM ? systemProxy.address() : null;
            Map<String, Object> bossProbe = probeUrlHead(address);
            details.put("bossReachability", bossProbe);
            boolean reachable = Boolean.TRUE.equals(bossProbe.get("reachable"));
            if (!reachable) {
                status = "WARN";
                summary = "访问 Boss 主站超时或失败（" + bossProbe.getOrDefault("error", "网络不可达") + "）";
                suggestions.add("请检查网络连接；若处于企业/校园代理网络，可在「设置 → 外观与系统」中尝试切换「跟随系统代理」");
            } else {
                summary = "Boss 主站基础可达（HTTP " + bossProbe.get("httpStatus") + "，"
                        + bossProbe.get("latencyMs") + "ms）· 当前策略：" + proxyMode.getLabel();
            }
        } else {
            summary = "当前浏览器代理策略：" + proxyMode.getLabel()
                    + (systemProxyEnabled ? "（检测到系统已开启代理）" : "（未检测到系统代理）");
        }

        if (systemProxyEnabled && proxyMode == BrowserProxyMode.DIRECT) {
            suggestions.add("检测到系统当前开启了网络代理，采集浏览器默认直连以避免出口 IP 漂移；如在公司/校园网下直连不通，可切换为「跟随系统代理」");
        } else if (systemProxyEnabled && proxyMode == BrowserProxyMode.SYSTEM) {
            suggestions.add("已开启「跟随系统代理」，请确保代理规则对国内招聘站保持直连，避免出口 IP 跳至境外触发频繁验证");
        }

        return checkItem("network", "网络与代理状态", status, summary, details, suggestions);
    }

    private Map<String, Object> buildSessionsCheck() {
        Map<String, Map<String, Integer>> anomalyStats = diagnosticsService.getLast24hPlatformAnomalyStats();
        Map<String, Integer> disconnects24h = anomalyStats.getOrDefault("disconnects24h", Map.of());
        Map<String, Integer> riskHits24h = anomalyStats.getOrDefault("riskVerifyHits24h", Map.of());
        Map<String, Integer> apiAnomalies24h = anomalyStats.getOrDefault("apiAnomalies24h", Map.of());

        List<Map<String, Object>> platforms = new ArrayList<>();
        int onlineCount = 0;
        int savedCount = 0;
        int totalDisconnects = 0;
        int totalRiskHits = 0;

        for (String p : MONITORED_PLATFORMS) {
            Map<String, Object> snap = playwrightManager != null
                    ? new LinkedHashMap<>(playwrightManager.getPlatformCookieDiagnosticsSnapshot(p))
                    : new LinkedHashMap<>(Map.of("platform", p, "online", false, "hasSavedDbSession", false));
            int disc = disconnects24h.getOrDefault(p, 0);
            int risk = riskHits24h.getOrDefault(p, 0);
            int apiErr = apiAnomalies24h.getOrDefault(p, 0);
            snap.put("disconnects24h", disc);
            snap.put("riskVerifyHits24h", risk);
            snap.put("apiAnomalies24h", apiErr);
            platforms.add(snap);

            if (Boolean.TRUE.equals(snap.get("online"))) {
                onlineCount++;
            }
            if (Boolean.TRUE.equals(snap.get("hasSavedDbSession"))) {
                savedCount++;
            }
            totalDisconnects += disc;
            totalRiskHits += risk;
        }

        String status = (totalDisconnects >= 2 || totalRiskHits >= 1) ? "WARN" : "OK";
        List<String> suggestions = new ArrayList<>();
        if (totalDisconnects >= 2) {
            suggestions.add("近 24 小时检测到多次异常掉线，建议核对是否多设备抢登同一账号，或切换「本机 Chrome / Edge 优先」对照测试");
        }
        if (totalRiskHits >= 1) {
            suggestions.add("近 24 小时曾触发平台安全验证，建议适当降低采集强度档位并拉长定时巡检间隔");
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("platforms", platforms);
        details.put("onlineCount", onlineCount);
        details.put("savedSessionCount", savedCount);
        details.put("totalDisconnects24h", totalDisconnects);
        details.put("totalRiskVerifyHits24h", totalRiskHits);

        String summary = "当前在线 " + onlineCount + " 个平台，本地已存凭证 " + savedCount
                + " 个 · 近 24 小时（最近 " + BrowserDiagnosticsService.MAX_EVENTS + " 条事件内）掉线 "
                + totalDisconnects + " 次 / 安全验证 " + totalRiskHits + " 次";
        return checkItem("sessions", "多平台会话与凭证健康度", status, summary, details, suggestions);
    }

    private Map<String, Object> buildEventsCheck() {
        List<BrowserDiagnosticsService.DiagnosticEvent> recent = diagnosticsService.getRecentEvents(30);
        long warnOrError = recent.stream()
                .filter(e -> "WARN".equals(e.level()) || "ERROR".equals(e.level()))
                .count();
        String status = warnOrError > 0 ? "WARN" : "OK";
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("totalBuffered", diagnosticsService.getEventCount());
        details.put("recentEvents", recent);

        String summary = recent.isEmpty()
                ? "黑匣子尚无会话或浏览器事件记录（服务刚启动或尚未拉起受控浏览器）"
                : "近 " + recent.size() + " 条事件（含 " + warnOrError + " 条告警/异常，总缓存 "
                + diagnosticsService.getEventCount() + "/" + BrowserDiagnosticsService.MAX_EVENTS + "）";
        return checkItem("events", "最近黑匣子事件时间线", status, summary, details, List.of());
    }

    private static Map<String, Object> checkItem(
            String id,
            String title,
            String status,
            String summary,
            Map<String, Object> details,
            List<String> suggestions
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("title", title);
        m.put("status", status);
        m.put("summary", summary);
        m.put("details", details);
        m.put("suggestions", suggestions);
        return m;
    }

    private String renderSummaryMarkdown(Map<String, Object> report) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 择栖 (ZeQi) 脱敏诊断摘要\n");
        sb.append("- 版本与运行形态：`v").append(report.getOrDefault("appVersion", fallbackVersion))
                .append("` · `").append(report.getOrDefault("runMode", "DEV"))
                .append("` · OS `").append(System.getProperty("os.name", "unknown"))
                .append(" (").append(System.getProperty("os.arch", "unknown")).append(")` · Java `")
                .append(System.getProperty("java.version", "unknown")).append("`\n");
        sb.append("- 生成时间：").append(report.getOrDefault("generatedAt", "")).append("\n");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> checks = (List<Map<String, Object>>) report.getOrDefault("checks", List.of());
        for (Map<String, Object> check : checks) {
            sb.append("- **").append(check.get("title")).append("** [")
                    .append(check.get("status")).append("]：")
                    .append(check.get("summary")).append("\n");
            if ("fingerprint".equals(check.get("id"))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> details = (Map<String, Object>) check.getOrDefault("details", Map.of());
                @SuppressWarnings("unchecked")
                Map<String, String> headers = (Map<String, String>) details.get("httpHeaders");
                if (headers != null && !headers.isEmpty()) {
                    if (headers.containsKey("Sec-CH-UA")) {
                        sb.append("  - `Sec-CH-UA`: `").append(headers.get("Sec-CH-UA")).append("`\n");
                    }
                    if (headers.containsKey("User-Agent")) {
                        sb.append("  - `User-Agent`: `").append(headers.get("User-Agent")).append("`\n");
                    }
                }
            }
        }

        List<BrowserDiagnosticsService.DiagnosticEvent> recent = diagnosticsService.getRecentEvents(5);
        if (!recent.isEmpty()) {
            sb.append("\n**最近关键事件（已脱敏）**\n");
            for (BrowserDiagnosticsService.DiagnosticEvent ev : recent) {
                sb.append("- `[").append(ev.timestamp()).append("]` [").append(ev.level()).append("] ")
                        .append(ev.platform()).append(" / ").append(ev.code()).append("：")
                        .append(ev.summary()).append("\n");
            }
        }
        return sb.toString().trim();
    }

    private record BundleFile(String name, String description, byte[] bytes, int lineCount, int redactionCount) {
    }

    private record PreparedBundle(
            List<BundleFile> files,
            Map<String, Integer> redactionCounts,
            int totalRedactions,
            String sampleSnippet
    ) {
    }

    PreparedBundle prepareBundleContents(int localPort) {
        Map<String, Integer> totalCounts = new LinkedHashMap<>();
        List<BundleFile> files = new ArrayList<>();

        Map<String, Object> report = lastSelfCheckReport != null
                ? lastSelfCheckReport
                : buildSelfCheckReport(localPort, false);

        DiagnosticLogSanitizer.SanitizeResult reportSanitized = sanitizeBundleJson(report);
        mergeCounts(totalCounts, reportSanitized.categoryCounts());
        files.add(buildBundleFile("diagnostics-report.json", "环境、内核、代理与会话健康体检报告", reportSanitized));

        DiagnosticLogSanitizer.SanitizeResult eventsSanitized = sanitizeBundleJson(Map.of(
                "exportedAt", LocalDateTime.now().format(DISPLAY_TS_FMT),
                "totalBuffered", diagnosticsService.getEventCount(),
                "events", diagnosticsService.getRecentEvents(BrowserDiagnosticsService.MAX_EVENTS)
        ));
        mergeCounts(totalCounts, eventsSanitized.categoryCounts());
        files.add(buildBundleFile("events.json", "黑匣子最近事件流（最多 200 条）", eventsSanitized));

        Path zeqiLog = runtimeProperties.resolveLogFile();
        if (Files.isRegularFile(zeqiLog)) {
            String tail = DiagnosticLogSanitizer.filterExportableLog(readTailLines(zeqiLog, LOG_TAIL_MAX_LINES), false);
            DiagnosticLogSanitizer.SanitizeResult logSanitized = sanitizer.sanitizeWithReport(tail);
            mergeCounts(totalCounts, logSanitized.categoryCounts());
            files.add(buildBundleFile("zeqi-sanitized-tail.log", "后端运行日志尾部（最多 1000 行，已强脱敏）", logSanitized));
        }

        // launcher.log 仅桌面壳模式下存在，开发态/脚本/Docker 下静默跳过
        Path launcherLog = runtimeProperties.resolveLauncherLogFile();
        if (Files.isRegularFile(launcherLog)) {
            String tail = DiagnosticLogSanitizer.filterExportableLog(readTailLines(launcherLog, LOG_TAIL_MAX_LINES), true);
            DiagnosticLogSanitizer.SanitizeResult launcherSanitized = sanitizer.sanitizeWithReport(tail);
            mergeCounts(totalCounts, launcherSanitized.categoryCounts());
            files.add(buildBundleFile("launcher-sanitized-tail.log", "桌面壳启动日志尾部（最多 1000 行，已强脱敏）", launcherSanitized));
        }

        int totalRedactions = totalCounts.values().stream().mapToInt(Integer::intValue).sum();
        String summaryPreview = sanitizer.sanitizeText(renderSummaryMarkdown(report));
        if (summaryPreview.length() > 900) {
            summaryPreview = summaryPreview.substring(0, 900) + "\n...";
        }
        return new PreparedBundle(files, Map.copyOf(totalCounts), totalRedactions, summaryPreview);
    }

    private static BundleFile buildBundleFile(
            String name,
            String description,
            DiagnosticLogSanitizer.SanitizeResult sanitized
    ) {
        String text = sanitized.sanitizedText();
        int lineCount = text.isEmpty() ? 0 : text.split("\\R", -1).length;
        return new BundleFile(
                name,
                description,
                text.getBytes(StandardCharsets.UTF_8),
                lineCount,
                sanitized.totalRedactions()
        );
    }

    private static void mergeCounts(Map<String, Integer> target, Map<String, Integer> delta) {
        if (delta == null) {
            return;
        }
        delta.forEach((k, v) -> target.merge(k, v, Integer::sum));
    }

    static String readTailLines(Path file, int maxLines) {
        if (file == null || !Files.isRegularFile(file) || maxLines <= 0) {
            return "";
        }
        Deque<String> deque = new ArrayDeque<>(Math.min(maxLines, 1024));
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (deque.size() >= maxLines) {
                    deque.removeFirst();
                }
                deque.addLast(line);
            }
        } catch (Exception e) {
            return "[读取日志失败: " + e.getMessage() + "]";
        }
        return String.join("\n", deque);
    }

    private DiagnosticLogSanitizer.SanitizeResult sanitizeBundleJson(Object obj) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        try {
            JsonNode safe = sanitizeJsonStrings(prettyMapper.valueToTree(obj), counts);
            return new DiagnosticLogSanitizer.SanitizeResult(prettyMapper.writeValueAsString(safe), Map.copyOf(counts),
                    counts.values().stream().mapToInt(Integer::intValue).sum());
        } catch (Exception e) {
            return new DiagnosticLogSanitizer.SanitizeResult("{\"error\":\"serialize failed\"}", Map.of(), 0);
        }
    }

    private JsonNode sanitizeJsonStrings(JsonNode node, Map<String, Integer> counts) {
        if (node.isTextual()) {
            var clean = sanitizer.sanitizeWithReport(node.textValue());
            mergeCounts(counts, clean.categoryCounts());
            return TextNode.valueOf(clean.sanitizedText());
        }
        if (node instanceof ObjectNode object) {
            for (var field : object.properties()) {
                field.setValue(sanitizeJsonStrings(field.getValue(), counts));
            }
        } else if (node instanceof ArrayNode list) {
            for (int i = 0; i < list.size(); i++) {
                list.set(i, sanitizeJsonStrings(list.get(i), counts));
            }
        }
        return node;
    }

    private Map<String, String> parseEchoedHeaders(Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) {
            return out;
        }
        try {
            JsonNode root = prettyMapper.readTree(String.valueOf(raw));
            JsonNode headers = root.path("headers");
            if (headers.isObject()) {
                for (Map.Entry<String, JsonNode> entry : headers.properties()) {
                    if (ECHO_HEADER_ALLOWLIST.stream().anyMatch(h -> h.equalsIgnoreCase(entry.getKey()))
                            && entry.getValue() != null && entry.getValue().isTextual()) {
                        out.put(entry.getKey(), entry.getValue().asText());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static boolean containsCommercialBrand(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("google chrome") || lower.contains("microsoft edge");
    }

    private static String extractMajor(Pattern pattern, String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        Matcher m = pattern.matcher(input);
        return m.find() ? m.group(1) : null;
    }

    private Map<String, Object> probeUrlHead(InetSocketAddress address) {
        Map<String, Object> out = new LinkedHashMap<>();
        long start = System.currentTimeMillis();
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .proxy(ProxySelector.of(address))
                    .build();
            HttpRequest req = HttpRequest.newBuilder(BOSS_PROBE)
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(3))
                    .header("User-Agent", "Mozilla/5.0")
                    .build();
            HttpResponse<Void> resp = client.send(req, HttpResponse.BodyHandlers.discarding());
            out.put("reachable", resp.statusCode() < 500 && resp.statusCode() != 407);
            out.put("httpStatus", resp.statusCode());
            out.put("latencyMs", System.currentTimeMillis() - start);
        } catch (Exception e) {
            out.put("reachable", false);
            out.put("latencyMs", System.currentTimeMillis() - start);
            out.put("error", e instanceof java.net.http.HttpTimeoutException ? "连接超时" : "连接失败");
        }
        return out;
    }

    private BrowserSettingsSnapshot browserSettings() {
        try {
            BrowserSettingsSnapshot snapshot = configService != null ? configService.getBrowserSettingsSnapshot() : null;
            return snapshot != null ? snapshot : ConfigService.DEFAULT_BROWSER_SETTINGS;
        } catch (Exception e) {
            return ConfigService.DEFAULT_BROWSER_SETTINGS;
        }
    }

    private String resolveAppVersion() {
        BuildProperties build = buildPropertiesProvider != null ? buildPropertiesProvider.getIfAvailable() : null;
        if (build != null && build.getVersion() != null && !build.getVersion().isBlank()) {
            return build.getVersion();
        }
        return fallbackVersion;
    }

    private String resolveBuildTime() {
        BuildProperties build = buildPropertiesProvider != null ? buildPropertiesProvider.getIfAvailable() : null;
        Instant time = build != null ? build.getTime() : null;
        return time != null ? time.toString() : null;
    }
}
