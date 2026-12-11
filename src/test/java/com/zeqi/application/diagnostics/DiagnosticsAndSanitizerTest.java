package com.zeqi.application.diagnostics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.controller.BrowserSettingsController;
import com.zeqi.application.controller.ConfigController;
import com.zeqi.application.entity.ConfigEntity;
import com.zeqi.application.mapper.ConfigMapper;
import com.zeqi.application.service.ConfigService;
import com.zeqi.worker.manager.BrowserLauncherResolver;
import com.zeqi.worker.manager.PlaywrightManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DiagnosticsAndSanitizerTest {

    @TempDir
    Path tempDir;

    @Test
    void ringBufferEvictsOldestAt200AndIsThreadSafe() throws Exception {
        BrowserDiagnosticsService service = new BrowserDiagnosticsService();
        int threads = 8;
        int perThread = 40; // total 320 > 200
        var pool = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);
        try {
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < perThread; i++) {
                            service.record("boss", BrowserDiagnosticsService.CAT_COOKIE_SYNC, "INFO",
                                    "SYNC_" + tid + "_" + i,
                                    "wt2=secret-val-" + i + " https://www.zhipin.com/wapi/test?token=abc123",
                                    Map.of("cookieValue", "must-be-redacted", "url", "https://www.zhipin.com/x?a=1&b=2"));
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertEquals(BrowserDiagnosticsService.MAX_EVENTS, service.getEventCount());
        List<BrowserDiagnosticsService.DiagnosticEvent> recent = service.getRecentEvents(BrowserDiagnosticsService.MAX_EVENTS);
        assertEquals(BrowserDiagnosticsService.MAX_EVENTS, recent.size());
        // 最新事件序号应为 320，最旧保留序号应为 121
        assertEquals(320L, recent.get(0).seq());
        assertEquals(121L, recent.get(recent.size() - 1).seq());
        // 入队即脱敏
        assertFalse(recent.get(0).summary().contains("secret-val"));
        assertFalse(recent.get(0).summary().contains("abc123"));
        assertEquals("[REDACTED]", recent.get(0).meta().get("cookieValue"));
        assertEquals("https://www.zhipin.com/x", recent.get(0).meta().get("url"));
    }

    @Test
    void sanitizerMasksAllCredentialsTokensUrlsPathsBusinessAndPersonalInfo() {
        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setDataDir(tempDir.resolve("zeqi-user-data").toString());
        DiagnosticLogSanitizer sanitizer = new DiagnosticLogSanitizer(props);

        String dirty = """
                Cookie: wt2=abc123SECRET; bst=bossToken999; zp_at=zpat888; geek_zp_token=geek777; __zp_stoken__=stoken666
                Set-Cookie: lt_auth=liepinSecret; UniqueKey=ukey123; PHPSESSID=phpSess999
                Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig
                X-ZeQi-Shutdown-Token: shutdown-secret-xyz
                apiKey=sk-1234567890abcdef1234567890
                webhook=https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=wecom-secret-key
                url=https://www.zhipin.com/web/geek/jobs?query=Java&city=101020100&ka=abc#top
                winPath=C:\\Users\\AliceSecret\\Documents\\resume.pdf
                macPath=/Users/AliceSecret/Library/Application Support/zeqi
                linuxPath=/home/alicesecret/.config/zeqi
                公司名称：星辰绝密科技有限公司；岗位名称：高级架构师；打招呼：您好我叫张三对贵司很感兴趣
                手机号：13812345678，邮箱：alice.secret@example.com，微信：wxid_secret9988
                """;

        DiagnosticLogSanitizer.SanitizeResult result = sanitizer.sanitizeWithReport(dirty);
        String clean = result.sanitizedText();

        assertTrue(result.totalRedactions() >= 10);
        for (String leaked : List.of(
                "abc123SECRET", "bossToken999", "zpat888", "geek777", "stoken666",
                "liepinSecret", "ukey123", "phpSess999",
                "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9", "shutdown-secret-xyz",
                "sk-1234567890abcdef1234567890", "wecom-secret-key",
                "query=Java", "AliceSecret", "alicesecret",
                "星辰绝密科技有限公司", "高级架构师", "您好我叫张三对贵司很感兴趣",
                "13812345678", "alice.secret@example.com", "wxid_secret9988"
        )) {
            assertFalse(clean.contains(leaked), "脱敏后仍泄露敏感内容: " + leaked + "\n" + clean);
        }
        assertTrue(clean.contains("https://www.zhipin.com/web/geek/jobs?[REDACTED_QUERY]"));
    }

    @Test
    void redactsPathsAndBusinessValuesWithoutDroppingTrailingDiagnostics() {
        String log = """
                抓岗浏览器已启动: Chromium (Q:\\Browser Builds (Private), Lab\\My Chrome\\chrome.exe) (version=151.0.1, proxy=DIRECT, profile=Q:\\User Profiles, Lab (Temporary)\\browser-data, 420ms)
                company=Research, Incorporated (North), job=Private Role, fileName=Q:/Resume Files/Private Name (CV).pdf, status=OK
                title="Project, status=Private Subtitle", version=151.0.1
                (topic=Private Topic) (durationMs=32)
                """;
        String clean = new DiagnosticLogSanitizer().sanitizeText(log);
        for (String value : List.of("Browser Builds", "Lab", "My Chrome", "User Profiles", "Temporary", "Research", "Incorporated",
                "Private Role", "Resume Files", "Private Name", "Private Subtitle", "Private Topic")) {
            assertFalse(clean.contains(value), clean);
        }
        assertTrue(clean.contains("Chromium ([PATH]) (version=151.0.1, proxy=DIRECT, profile=[PATH], 420ms)"), clean);
        assertTrue(clean.contains("fileName=[REDACTED], status=OK"), clean);
        assertTrue(clean.contains("title=[REDACTED], version=151.0.1"), clean);
        assertTrue(clean.contains("(topic=[REDACTED]) (durationMs=32)"), clean);
    }

    @Test
    void diagnosticsEndpointsEnforceLoopbackAndEchoOnlyWhitelistedHeaders() {
        BrowserDiagnosticsService diagService = new BrowserDiagnosticsService();
        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setDataDir(tempDir.resolve("diag-data").toString());
        DiagnosticLogSanitizer sanitizer = new DiagnosticLogSanitizer(props);
        ConfigService configService = mock(ConfigService.class);
        when(configService.getBrowserSettingsSnapshot()).thenReturn(ConfigService.DEFAULT_BROWSER_SETTINGS);
        PlaywrightManager pm = mock(PlaywrightManager.class);

        DiagnosticsController controller = new DiagnosticsController(
                diagService, sanitizer, pm, configService, props, null, null, "1.1.7"
        );

        // 非回环请求一律 403
        MockHttpServletRequest remoteReq = new MockHttpServletRequest("GET", "/api/diagnostics/echo-headers");
        remoteReq.setServerName("192.168.1.20");
        remoteReq.setRemoteAddr("192.168.1.99");
        ResponseStatusException ex1 = assertThrows(ResponseStatusException.class, () -> controller.echoHeaders(remoteReq));
        assertEquals(HttpStatus.FORBIDDEN, ex1.getStatusCode());
        assertThrows(ResponseStatusException.class, () -> controller.getDiagnosticSummary(remoteReq));
        assertThrows(ResponseStatusException.class, () -> controller.previewDiagnosticBundle(remoteReq));
        assertThrows(ResponseStatusException.class, () -> controller.downloadDiagnosticBundle(remoteReq));

        // 本机回环请求仅回显白名单安全头，绝不回显 Cookie / Authorization / Shutdown-Token
        MockHttpServletRequest localReq = loopbackRequest("GET", "/api/diagnostics/echo-headers");
        localReq.addHeader("User-Agent", "Mozilla/5.0 Chrome/136.0.0.0");
        localReq.addHeader("Sec-CH-UA", "\"Google Chrome\";v=\"136\", \"Chromium\";v=\"136\"");
        localReq.addHeader("Accept-Language", "zh-CN,zh;q=0.9");
        localReq.addHeader("Cookie", "wt2=super-secret-cookie");
        localReq.addHeader("Authorization", "Bearer super-secret-jwt");
        localReq.addHeader("X-ZeQi-Shutdown-Token", "secret-token");

        var resp = controller.echoHeaders(localReq);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        @SuppressWarnings("unchecked")
        Map<String, String> headers = (Map<String, String>) resp.getBody().get("headers");
        assertEquals("Mozilla/5.0 Chrome/136.0.0.0", headers.get("User-Agent"));
        assertTrue(headers.get("Sec-CH-UA").contains("Google Chrome"));
        assertFalse(headers.containsKey("Cookie"));
        assertFalse(headers.containsKey("Authorization"));
        assertFalse(headers.containsKey("X-ZeQi-Shutdown-Token"));
    }

    @Test
    void diagnosticBundlePackagesOnlyWhitelistedSanitizedFilesAndNeverLeaksDbOrSecrets() throws Exception {
        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        Path dataRoot = tempDir.resolve("bundle-data");
        props.setDataDir(dataRoot.toString());

        // 模拟存在敏感文件（数据库、简历、Cookie）与日志文件
        Files.createDirectories(dataRoot.resolve("db"));
        Files.writeString(dataRoot.resolve("db/zeqi.db"), "SQLITE_PRIVATE_DB_CONTENT");
        Files.createDirectories(dataRoot.resolve("resumes"));
        Files.writeString(dataRoot.resolve("resumes/my-resume.pdf"), "PRIVATE_RESUME_CONTENT");
        Files.createDirectories(dataRoot.resolve("logs"));
        Files.writeString(dataRoot.resolve("logs/zeqi.log"),
                """
                2026-12-10T09:00:00.000+08:00 INFO 2344 --- [zeqi] [main] c.z.w.m.PlaywrightManager : 浏览器正在运行
                2026-12-10T09:00:01.000+08:00 WARN 2344 --- [zeqi] [main] c.z.w.m.PlaywrightManager : Cookie: wt2=topsecret123; 手机号：13987654321; sk-secretkey999999999999
                2026-12-10T09:00:02.000+08:00 INFO 2344 --- [zeqi] [main] c.z.w.m.PlaywrightManager : company=机密甲方有限公司, job=岗位标记, title=标题标记
                2026-12-10T09:00:03.000+08:00 INFO 2344 --- [zeqi] [main] c.z.a.s.s.UserResumeService : fileName=个人简历标记.pdf
                2026-12-10T09:00:04.000+08:00 INFO 2344 --- [zeqi] [main] c.z.a.s.s.AiDeepAnalysisService : 私密业务整行标记
                  私密多行正文标记
                """,
                StandardCharsets.UTF_8);
        Files.writeString(dataRoot.resolve("logs/launcher.log"),
                """
                [launcher ts=1796852700] 启动路径 C:\\Users\\BobSecret\\ZeQi\\ZeQi.exe X-ZeQi-Shutdown-Token: tok999
                2026-12-10 09:00:02.123 [main] INFO  c.z.w.m.PlaywrightManager - 启动器已收到后端日志
                2026-12-10 09:00:03.123 [main] INFO  c.z.a.s.s.UserResumeService - 私密业务标准输出标记
                """,
                StandardCharsets.UTF_8);

        BrowserDiagnosticsService diagService = new BrowserDiagnosticsService(new DiagnosticLogSanitizer(props));
        diagService.record("boss", BrowserDiagnosticsService.CAT_AUTH_TRANSITION, "WARN",
                "API_AUTH_EXPIRED", "Boss 凭证过期 https://www.zhipin.com/wapi/x?wt2=leaked", Map.of("to", "SIGNED_OUT"));

        ConfigService configService = mock(ConfigService.class);
        when(configService.getBrowserSettingsSnapshot()).thenReturn(ConfigService.DEFAULT_BROWSER_SETTINGS);
        PlaywrightManager pm = mock(PlaywrightManager.class);
        when(pm.getPlatformCookieDiagnosticsSnapshot(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Map.of("platform", "boss", "online", false, "hasSavedDbSession", false));

        DiagnosticsController controller = new DiagnosticsController(
                diagService, new DiagnosticLogSanitizer(props), pm, configService, props, null, null, "1.1.7"
        );

        MockHttpServletRequest req = loopbackRequest("GET", "/api/diagnostics/bundle.zip");
        var previewResp = controller.previewDiagnosticBundle(req);
        assertEquals(HttpStatus.OK, previewResp.getStatusCode());
        assertTrue((Integer) previewResp.getBody().get("totalRedactions") > 0);

        var zipResp = controller.downloadDiagnosticBundle(req);
        assertEquals(HttpStatus.OK, zipResp.getStatusCode());
        byte[] zipBytes = zipResp.getBody();
        assertNotNull(zipBytes);

        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }

        // 严格白名单文件断言
        assertEquals(
                List.of("diagnostics-report.json", "events.json", "zeqi-sanitized-tail.log", "launcher-sanitized-tail.log"),
                new ArrayList<>(entries.keySet())
        );
        String allContent = String.join("\n", entries.values());
        assertTrue(entries.get("zeqi-sanitized-tail.log").contains("浏览器正在运行"));
        assertTrue(entries.get("launcher-sanitized-tail.log").contains("启动器已收到后端日志"));
        assertTrue(new ObjectMapper().readTree(entries.get("diagnostics-report.json")).path("checks").isArray());
        for (String forbidden : List.of(
                "SQLITE_PRIVATE_DB_CONTENT",
                "PRIVATE_RESUME_CONTENT",
                "topsecret123",
                "13987654321",
                "sk-secretkey999999999999",
                "机密甲方有限公司",
                "岗位标记",
                "标题标记",
                "个人简历标记",
                "私密业务整行标记",
                "私密多行正文标记",
                "私密业务标准输出标记",
                "BobSecret",
                "tok999",
                "wt2=leaked"
        )) {
            assertFalse(allContent.contains(forbidden), "诊断包中严禁包含敏感内容: " + forbidden);
        }
    }

    @Test
    void browserSettingsControllerEnforcesLoopbackAndBlocksProtectedGenericConfigWrites() {
        ConfigService configService = mock(ConfigService.class);
        when(configService.getBrowserSettingsSnapshot()).thenReturn(ConfigService.DEFAULT_BROWSER_SETTINGS);
        PlaywrightManager pm = mock(PlaywrightManager.class);

        BrowserSettingsController controller = new BrowserSettingsController(configService, pm, new ZeQiRuntimeProperties());

        MockHttpServletRequest remoteReq = new MockHttpServletRequest("GET", "/api/browser/settings");
        remoteReq.setServerName("10.0.0.5");
        remoteReq.setRemoteAddr("10.0.0.8");
        assertThrows(ResponseStatusException.class, () -> controller.getBrowserSettings(remoteReq));
        assertThrows(ResponseStatusException.class, () -> controller.restartBrowser(remoteReq));

        // 本机请求传非法可执行路径被拒绝（400）
        MockHttpServletRequest localPut = loopbackRequest("PUT", "/api/browser/settings");
        ConfigService realConfigService = new ConfigService(mock(ConfigMapper.class), null, null, null, null);
        var realController = new BrowserSettingsController(realConfigService, pm, new ZeQiRuntimeProperties());
        var badResp = realController.updateBrowserSettings(localPut, Map.of(
                "engineMode", "CUSTOM",
                "proxyMode", "DIRECT",
                "customPath", tempDir.resolve("cmd.exe").toString()
        ));
        assertEquals(HttpStatus.BAD_REQUEST, badResp.getStatusCode());

        // 通用 ConfigService.batchUpdateConfigs 禁止绕过写入受保护的浏览器与代理键
        assertThrows(IllegalArgumentException.class, () ->
                realConfigService.batchUpdateConfigs(Map.of(ConfigService.KEY_BROWSER_CUSTOM_PATH, "C:\\Windows\\System32\\cmd.exe")));
        assertThrows(IllegalArgumentException.class, () ->
                realConfigService.batchUpdateConfigs(Map.of(ConfigService.KEY_BROWSER_ENGINE_MODE, "CUSTOM")));
        assertThrows(IllegalArgumentException.class, () ->
                realConfigService.batchUpdateConfigs(Map.of(ConfigService.KEY_BROWSER_PROXY_MODE, "SYSTEM")));
    }

    @Test
    void proxyRouteUsesPlainHttpEndpointAndNeverExportsProxyValues() {
        var plain = DiagnosticProxySettings.resolve(
                Map.of("HTTPS_PROXY", "http://proxy.invalid:3128"), Map.of(), List.of(), "www.zhipin.com");
        assertEquals("proxy.invalid", plain.address().getHostString());
        assertEquals(3128, plain.address().getPort());
        assertEquals(Map.of("enabled", true, "sources", List.of("ENV:HTTPS_PROXY")), plain.summary());

        var authenticated = DiagnosticProxySettings.resolve(Map.of(), Map.of(
                "ProxyEnable", "0x1", "ProxyServer", "https=fixture-account:fixture-secret@proxy.invalid:3128"),
                List.of(), "www.zhipin.com");
        assertTrue(authenticated.indeterminate());
        assertEquals(Map.of("enabled", true, "sources", List.of("WIN_INET")), authenticated.summary());
        assertNull(authenticated.address());

        var bypassed = DiagnosticProxySettings.resolve(Map.of("HTTPS_PROXY", "proxy.invalid:3128", "NO_PROXY", ".zhipin.com"),
                Map.of(), List.of(), "www.zhipin.com");
        assertNull(bypassed.address());
        assertFalse(bypassed.indeterminate());
    }

    @Test
    void engineOnlyPatchWritesNoProxyOrCustomPathAndPublicReadsHidePath() {
        var proxy = new ConfigEntity();
        proxy.setConfigKey(ConfigService.KEY_BROWSER_PROXY_MODE);
        proxy.setConfigValue("SYSTEM");
        var path = new ConfigEntity();
        path.setConfigKey(ConfigService.KEY_BROWSER_CUSTOM_PATH);
        path.setConfigValue(tempDir.resolve("chrome").toString());
        ConfigMapper mapper = mock(ConfigMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of(proxy, path));
        when(mapper.insert(any(ConfigEntity.class))).thenReturn(1);
        var config = new ConfigService(mapper, null, null, null, null);

        config.updateBrowserSettings(BrowserLauncherResolver.BrowserEngineMode.SYSTEM_FIRST, "", null);
        verify(mapper).insert(argThat((ConfigEntity entry) -> ConfigService.KEY_BROWSER_ENGINE_MODE.equals(entry.getConfigKey())
                && "SYSTEM_FIRST".equals(entry.getConfigValue())));
        verify(mapper, never()).updateById(any(ConfigEntity.class));
        assertEquals(BrowserLauncherResolver.BrowserProxyMode.SYSTEM, config.getBrowserSettingsSnapshot().proxyMode());
        assertEquals(path.getConfigValue(), config.getBrowserSettingsSnapshot().customPath());

        var publicConfigs = new ConfigController();
        ReflectionTestUtils.setField(publicConfigs, "configService", config);
        Map<?, ?> publicBody = (Map<?, ?>) publicConfigs.getAllConfigs().getBody().get("data");
        assertFalse(publicBody.containsKey(ConfigService.KEY_BROWSER_CUSTOM_PATH));
        assertEquals(HttpStatus.NOT_FOUND, publicConfigs.getConfigByKey("browser_custom_path").getStatusCode());
    }

    @Test
    void fallbackIsReportedWithoutAskingToApplySameSettingsAgain() {
        ConfigService config = mock(ConfigService.class);
        when(config.getBrowserSettingsSnapshot()).thenReturn(ConfigService.DEFAULT_BROWSER_SETTINGS);
        PlaywrightManager pm = mock(PlaywrightManager.class);
        var winner = new BrowserLauncherResolver.ResolvedBrowser(
                BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME, tempDir.resolve("chrome.exe"));
        when(pm.getActiveBrowserSession()).thenReturn(new PlaywrightManager.ActiveBrowserSession(
                winner, tempDir.resolve("browser-data-chrome"), BrowserLauncherResolver.BrowserProxyMode.DIRECT,
                "151", ConfigService.DEFAULT_BROWSER_SETTINGS, true));
        var controller = new BrowserSettingsController(config, pm, new ZeQiRuntimeProperties());
        var result = controller.getBrowserSettings(loopbackRequest("GET", "/api/browser/settings"));
        Map<?, ?> runtime = (Map<?, ?>) result.getBody().get("runtime");
        assertEquals(true, runtime.get("fellBack"));
        assertEquals(false, runtime.get("pendingApply"));
    }

    private static MockHttpServletRequest loopbackRequest(String method, String uri) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setServerName("127.0.0.1");
        req.setRemoteAddr("127.0.0.1");
        req.setLocalPort(9527);
        return req;
    }
}
