package com.zeqi.worker.manager;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.Cookie;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.entity.CookieEntity;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.CookieService;
import com.zeqi.worker.boss.Boss;
import com.zeqi.worker.job51.Job51;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.liepin.Liepin;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.zhilian.ZhiLian;
import com.zeqi.worker.zhilian.ZhilianConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 全 5 平台（Boss / 猎聘 / 51job / 智联 / 外聘网）会话稳定性回归测试：
 * 1. 持久化 Profile 已有有效鉴权 Cookie 时绝不被数据库旧快照覆盖，缺失时才补注；
 * 2. 关键鉴权 Cookie 轮换变化时按节流回写数据库，无变化或无有效凭证时不写库；
 * 3. Boss 与外聘网三态只读登录探测、掉线双向回写且不触发后台强制跳页副作用；
 * 4. 商业平台采集遇到登录跳转时区分「登录失效」与「安全验证」，不误触发风控冷却。
 */
class PlaywrightManagerSessionStabilityTest {

    private static Cookie cookie(String name, String value, String domain, double expires) {
        Cookie c = new Cookie(name, value);
        c.domain = domain;
        c.path = "/";
        c.expires = expires;
        return c;
    }

    private static Locator emptyLocator() {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(0);
        when(loc.isVisible(any())).thenReturn(false);
        return loc;
    }

    private static Page mockBossPage(String url) {
        Page page = mock(Page.class);
        Locator absent = mock(Locator.class);
        when(absent.first()).thenReturn(absent);
        doThrow(new TimeoutError("fixture: locator not visible"))
                .when(absent).waitFor(any(Locator.WaitForOptions.class));
        when(page.url()).thenReturn(url);
        when(page.locator(anyString())).thenReturn(absent);
        return page;
    }

    private static Page mockPageWithLiveUrl(String url) {
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn(url);
        when(page.evaluate("() => window.location.href")).thenAnswer(inv -> page.url());
        when(page.locator(anyString())).thenReturn(empty);
        return page;
    }

    @ParameterizedTest
    @CsvSource({
            "boss, wt2, .zhipin.com",
            "liepin, lt_auth, .liepin.com",
            "51job, ps, .51job.com",
            "zhilian, at, .zhaopin.com",
            "wpin, PHPSESSID, .wpinjobs.com"
    })
    void skipsDbCookieOverwriteWhenPersistentProfileAlreadyHasValidAuthCookie(
            String platform, String authCookieName, String domain
    ) {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(pm, "cookieService", cookieService);
        pm.setContextForTest(ctx);

        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        when(ctx.cookies()).thenReturn(List.of(cookie(authCookieName, "fresh-profile-token", domain, future)));

        assertFalse(pm.injectSavedCookiesIfMissingAuth(platform),
                platform + " Profile 已有有效登录态 Cookie 时不应从数据库回灌覆盖");
        verify(ctx, never()).addCookies(any());
        verify(cookieService, never()).getCookieByPlatform(anyString());
    }

    @ParameterizedTest
    @CsvSource({
            "boss, wt2, .zhipin.com",
            "liepin, lt_auth, .liepin.com",
            "51job, ps, .51job.com",
            "zhilian, at, .zhaopin.com",
            "wpin, PHPSESSID, .wpinjobs.com"
    })
    void injectsDbCookiesOnlyWhenPersistentProfileLacksValidAuthCookie(
            String platform, String authCookieName, String domain
    ) {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(pm, "cookieService", cookieService);
        pm.setContextForTest(ctx);

        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        long past = (System.currentTimeMillis() / 1000L) - 3600L;
        // Profile 只有跟踪 Cookie 和已过期 auth Cookie
        when(ctx.cookies()).thenReturn(List.of(
                cookie("Hm_lvt_123", "track", domain, future),
                cookie(authCookieName, "expired-token", domain, past)
        ));
        CookieEntity entity = new CookieEntity();
        entity.setPlatform(platform);
        entity.setCookieValue("[{\"name\":\"" + authCookieName + "\",\"value\":\"saved-db-token\",\"domain\":\"" + domain + "\",\"path\":\"/\",\"expires\":" + future + "}]");
        when(cookieService.getCookieByPlatform(platform)).thenReturn(entity);

        assertTrue(pm.injectSavedCookiesIfMissingAuth(platform),
                platform + " Profile 缺失有效登录态 Cookie 时应从数据库补注");
        verify(ctx, times(1)).addCookies(argThat(list -> list != null && list.size() == 1
                && authCookieName.equals(list.get(0).name)
                && "saved-db-token".equals(list.get(0).value)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncAuthCookiesIfRotatedPersistsOnlyOnChangeAndRespectsThrottle() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(pm, "cookieService", cookieService);
        pm.setContextForTest(ctx);
        when(cookieService.saveOrUpdateCookie(anyString(), anyString(), anyString())).thenReturn(true);

        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        // 1. 首次有效 auth Cookie -> 回写数据库
        when(ctx.cookies()).thenReturn(List.of(cookie("wt2", "token-v1", ".zhipin.com", future)));
        assertTrue(pm.syncAuthCookiesIfRotated("boss", "init", false));
        verify(cookieService, times(1)).saveOrUpdateCookie(eq("boss"), anyString(), eq("init"));

        // 2. Cookie 未变化 -> 跳过写库
        assertFalse(pm.syncAuthCookiesIfRotated("boss", "poll", false));
        verify(cookieService, times(1)).saveOrUpdateCookie(eq("boss"), anyString(), anyString());

        // 3. Cookie 发生轮换但仍在 60 秒节流窗口内 -> 跳过
        when(ctx.cookies()).thenReturn(List.of(cookie("wt2", "token-v2", ".zhipin.com", future)));
        assertFalse(pm.syncAuthCookiesIfRotated("boss", "poll", false));
        verify(cookieService, times(1)).saveOrUpdateCookie(eq("boss"), anyString(), anyString());

        // 4. 越过节流窗口后 -> 自动将轮换后的新 Cookie 写回 SQLite
        Map<String, Long> syncMs = (Map<String, Long>) ReflectionTestUtils.getField(pm, "lastCookieRotationSyncMs");
        assertNotNull(syncMs);
        syncMs.put("boss", System.currentTimeMillis() - 120_000L);
        assertTrue(pm.syncAuthCookiesIfRotated("boss", "rotated", false));
        verify(cookieService, times(1)).saveOrUpdateCookie(eq("boss"), argThat(s -> s.contains("token-v2")), eq("rotated"));

        // 5. 无有效 auth Cookie 时绝不覆写数据库
        when(ctx.cookies()).thenReturn(List.of(cookie("Hm_lvt_1", "anon", ".zhipin.com", future)));
        assertFalse(pm.syncAuthCookiesIfRotated("boss", "empty", true));
        verify(cookieService, times(2)).saveOrUpdateCookie(eq("boss"), anyString(), anyString());
    }

    @Test
    void failedProfileReadDoesNotInjectBackup() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(pm, "cookieService", cookieService);
        pm.setContextForTest(ctx);
        when(ctx.cookies()).thenThrow(new PlaywrightException("fixture: profile unavailable"));

        assertFalse(pm.injectSavedCookiesIfMissingAuth("boss"));
        verify(ctx, never()).addCookies(any());
        verifyNoInteractions(cookieService);
    }

    @Test
    void rotationWritesTheSameSnapshotItValidated() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(pm, "cookieService", cookieService);
        pm.setContextForTest(ctx);
        when(ctx.cookies()).thenReturn(
                List.of(cookie("wt2", "rotation-fixture", ".zhipin.com", -1)), List.of());
        when(cookieService.saveOrUpdateCookie(eq("boss"), anyString(), eq("rotate"))).thenReturn(true);

        assertTrue(pm.syncAuthCookiesIfRotated("boss", "rotate", false));
        verify(ctx).cookies();
        verify(cookieService).saveOrUpdateCookie(eq("boss"), contains("rotation-fixture"), eq("rotate"));
    }

    @Test
    void unsuccessfulRotationWriteCanRetryTheSameSnapshot() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(pm, "cookieService", cookieService);
        pm.setContextForTest(ctx);
        when(ctx.cookies()).thenReturn(List.of(cookie("wt2", "retry-fixture", ".zhipin.com", -1)));
        when(cookieService.saveOrUpdateCookie(eq("boss"), anyString(), eq("rotate"))).thenReturn(false, true);

        assertFalse(pm.syncAuthCookiesIfRotated("boss", "rotate", false));
        assertTrue(pm.syncAuthCookiesIfRotated("boss", "rotate", false));
        assertFalse(pm.syncAuthCookiesIfRotated("boss", "rotate", false));
        verify(cookieService, times(2)).saveOrUpdateCookie(eq("boss"), contains("retry-fixture"), eq("rotate"));
    }

    @Test
    void bossThreeStateObservationHandlesLoginRedirectVerifyPageAndBidirectionalExpiryWithoutAutoNavigate() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        when(ctx.cookies()).thenReturn(List.of(cookie("wt2", "fixture-token", ".zhipin.com", -1)));
        pm.setContextForTest(ctx);

        String jobsUrl = "https://www.zhipin.com/web/geek/jobs?redirect=/web/user/";
        Page page = mockBossPage(jobsUrl);
        pm.setBossPageForTest(page);

        assertFalse(PlaywrightManager.isBossLoginUrl(jobsUrl));
        assertEquals(PlaywrightManager.BossLoginState.SIGNED_IN, pm.observeBossLogin(page));
        pm.checkLoginStatus(page, "boss");
        assertTrue(pm.isLoggedIn("boss"));

        when(page.url()).thenReturn("https://www.zhipin.com/web/user/safe/verify-slider?callbackUrl=...");
        assertEquals(PlaywrightManager.BossLoginState.UNKNOWN, pm.observeBossLogin(page));
        pm.checkLoginStatus(page, "boss");
        assertTrue(pm.isLoggedIn("boss"));

        when(page.url()).thenReturn(jobsUrl);
        doThrow(new PlaywrightException("Execution context was destroyed")).when(page).waitForTimeout(10);
        assertEquals(PlaywrightManager.BossLoginState.UNKNOWN, pm.observeBossLogin(page));
        pm.checkLoginStatus(page, "boss");
        assertTrue(pm.isLoggedIn("boss"));

        doNothing().when(page).waitForTimeout(10);
        when(page.url()).thenReturn("https://www.zhipin.com/web/user/?ka=header-login");
        assertEquals(PlaywrightManager.BossLoginState.SIGNED_OUT, pm.observeBossLogin(page));
        pm.checkLoginStatus(page, "boss");
        assertFalse(pm.isLoggedIn("boss"));

        when(page.url()).thenReturn(jobsUrl);
        Locator loginBtn = mock(Locator.class);
        when(loginBtn.first()).thenReturn(loginBtn);
        when(page.locator(contains("li.nav-sign a"))).thenReturn(loginBtn);
        assertEquals(PlaywrightManager.BossLoginState.SIGNED_OUT, pm.observeBossLogin(page));
        verify(loginBtn).waitFor(argThat(options -> options.timeout != null && options.timeout > 0 && options.timeout < 1000));
        verify(page, never()).evaluate(anyString());
        verify(page, never()).navigate(anyString());
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void boundedBossPollingDetectsBrowserSideLoginNavigation() throws InterruptedException {
        try (var playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))));
             var page = browser.newPage()) {
            String loginUrl = "https://www.zhipin.com/web/user/";
            page.route("**/*", route -> {
                if (loginUrl.equals(route.request().url())) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                            .setBody("<html><body>登录页</body></html>"));
                } else {
                    route.abort();
                }
            });
            page.navigate(loginUrl);
            PlaywrightManager pm = new PlaywrightManager();
            assertEquals(PlaywrightManager.BossLoginState.SIGNED_OUT, pm.observeBossLogin(page));
            page.evaluate("""
                    () => { setTimeout(() => {
                      history.replaceState(null, '', '/web/geek/jobs');
                      document.body.innerHTML = '<ul class="user-nav"><li class="nav-figure">测试用户</li></ul>';
                    }, 100); }
                    """);

            // 模拟扫码后，只有后台只读探测与浏览器通信。
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            var state = PlaywrightManager.BossLoginState.SIGNED_OUT;
            while (state != PlaywrightManager.BossLoginState.SIGNED_IN && System.nanoTime() < deadline) {
                Thread.sleep(50);
                state = pm.observeBossLogin(page);
            }
            assertEquals(PlaywrightManager.BossLoginState.SIGNED_IN, state);
        }
    }

    @Test
    void confirmedExpiryIgnoresExtendedCookieExpiryAndRecoversOnNewCredential() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        pm.setContextForTest(ctx);
        Page page = mockBossPage("https://www.zhipin.com/web/geek/jobs");
        pm.setBossPageForTest(page);
        when(ctx.cookies()).thenReturn(List.of(cookie("wt2", "rejected-fixture", ".zhipin.com", -1)));
        try {
            pm.checkLoginStatus(page, "boss");
            assertTrue(pm.isLoggedIn("boss"));

            assertTrue(pm.callTrackingLoginExpiry("boss", () -> true, Boolean.TRUE::equals));
            long newExpiry = System.currentTimeMillis() / 1000L + 3600;
            when(ctx.cookies()).thenReturn(List.of(cookie("wt2", "rejected-fixture", ".zhipin.com", newExpiry)));
            pm.checkLoginStatus(page, "boss");
            assertFalse(pm.isLoggedIn("boss"));
            assertFalse(pm.hasSavedSession("boss"));
            assertFalse(pm.checkIfLoggedIn());

            when(ctx.cookies()).thenReturn(List.of(cookie("wt2", "new-fixture", ".zhipin.com", newExpiry)));
            pm.checkLoginStatus(page, "boss");
            assertTrue(pm.isLoggedIn("boss"));
        } finally {
            pm.destroy();
        }
    }

    @Test
    void expiryWithClearedBrowserCookiesRecoversAutomaticallyOnDirectScan() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        pm.setContextForTest(ctx);
        Page page = mockBossPage("https://www.zhipin.com/web/user/?ka=header-login");
        pm.setBossPageForTest(page);
        when(ctx.cookies()).thenReturn(List.of());
        try {
            // 站点跳登录页时已自行清空 wt2，markLoginExpired 读取到 0 条旧凭证
            pm.markLoginExpired("boss");
            assertFalse(pm.isLoggedIn("boss"));
            assertFalse(pm.hasSavedSession("boss"));

            // 用户直接在受控浏览器窗口扫码登录并回到业务页，无需再点择栖「去登录」按钮即可自动恢复在线
            when(page.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
            when(ctx.cookies()).thenReturn(List.of(cookie("wt2", "direct-scan-fresh", ".zhipin.com", -1)));
            pm.checkLoginStatus(page, "boss");
            assertTrue(pm.isLoggedIn("boss"), "失效时若已确认浏览器无旧鉴权 Cookie，直接扫码获得新凭证应自动恢复在线");
        } finally {
            pm.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void explicitBossLoginCanReauthorizeTheSameIdAfterExpiry(boolean couldReadRejectedCookie) {
        PlaywrightManager pm = spy(new PlaywrightManager());
        doNothing().when(pm).ensurePlatformReady("boss");
        BrowserContext ctx = mock(BrowserContext.class);
        pm.setContextForTest(ctx);
        Page page = mockBossPage("https://www.zhipin.com/web/geek/jobs");
        pm.setBossPageForTest(page);
        Cookie session = cookie("wt2", "fixture-session-id", ".zhipin.com", -1);
        AtomicBoolean canRead = new AtomicBoolean(couldReadRejectedCookie);
        AtomicBoolean hasSession = new AtomicBoolean(true);
        when(ctx.cookies()).thenAnswer(call -> {
            if (!canRead.get()) throw new PlaywrightException("fixture: profile unavailable");
            return hasSession.get() ? List.of(session) : List.of();
        });
        doAnswer(call -> {
            hasSession.set(false);
            return null;
        }).when(ctx).clearCookies(any(BrowserContext.ClearCookiesOptions.class));
        try {
            pm.markLoginExpired("boss");
            canRead.set(true);
            assertFalse(pm.triggerBossLogin());
            var order = inOrder(ctx, page);
            order.verify(ctx).clearCookies(any(BrowserContext.ClearCookiesOptions.class));
            order.verify(page).navigate(contains("/web/user/"), any(Page.NavigateOptions.class));
            assertFalse(pm.isLoggedIn("boss"));

            hasSession.set(true);
            pm.runOnPlaywright(() -> pm.checkLoginStatus(page, "boss"));
            assertTrue(pm.isLoggedIn("boss"));
        } finally {
            pm.destroy();
        }
    }

    @Test
    void wpinThreeStateObservationPreservesSessionOnTransientErrorAndClearsOnLoginPage() {
        PlaywrightManager pm = new PlaywrightManager();
        Page page = mockPageWithLiveUrl("https://www.wpinjobs.com/personal/index.htm");
        pm.setWpinPageForTest(page);
        pm.setLoginStatus("wpin", true);

        // 页面导航瞬间 waitForTimeout 抛异常 -> UNKNOWN，保留已登录状态且绝不调用无超时 page.evaluate
        doThrow(new RuntimeException("Execution context was destroyed")).when(page).waitForTimeout(10);
        assertEquals(PlaywrightManager.WpinLoginState.UNKNOWN, pm.observeWpinLogin(page));
        pm.checkWpinLoginStatus(page);
        assertTrue(pm.isLoggedIn("wpin"), "外聘网探测瞬时异常时应判 UNKNOWN 而非误报掉线");
        verify(page, never()).evaluate(anyString());

        // 恢复正常探测：/personal/ 页识别为 SIGNED_IN
        doNothing().when(page).waitForTimeout(10);
        assertEquals(PlaywrightManager.WpinLoginState.SIGNED_IN, pm.observeWpinLogin(page));

        // 空白页 -> UNKNOWN，保留原态
        when(page.url()).thenReturn("about:blank");
        assertEquals(PlaywrightManager.WpinLoginState.UNKNOWN, pm.observeWpinLogin(page));
        pm.checkWpinLoginStatus(page);
        assertTrue(pm.isLoggedIn("wpin"));

        // 跳转到外聘网登录页 -> SIGNED_OUT 并回写 false
        when(page.url()).thenReturn("https://www.wpinjobs.com/members/login.htm");
        assertEquals(PlaywrightManager.WpinLoginState.SIGNED_OUT, pm.observeWpinLogin(page));
        pm.checkWpinLoginStatus(page);
        assertFalse(pm.isLoggedIn("wpin"), "外聘网跳转登录页后必须将登录态回写为 false");
    }

    @Test
    void lazyStandbyLogoutPersistsPendingCookieClearAndFlushesOnNextBrowserLaunch(@TempDir Path dataRoot) {
        AtomicReference<String> pendingJson = new AtomicReference<>();
        ConfigService configService = mock(ConfigService.class);
        when(configService.getConfigValue(PlaywrightManager.CONFIG_KEY_PENDING_COOKIE_CLEAR))
                .thenAnswer(inv -> pendingJson.get());
        when(configService.updateConfig(eq(PlaywrightManager.CONFIG_KEY_PENDING_COOKIE_CLEAR), anyString()))
                .thenAnswer(inv -> {
                    pendingJson.set(inv.getArgument(1));
                    return true;
                });
        CookieService cookieService = mock(CookieService.class);
        when(cookieService.clearCookieByPlatform(eq("boss"), anyString())).thenReturn(true);

        PlaywrightManager pmBeforeRestart = new PlaywrightManager();
        var runtime = new ZeQiRuntimeProperties();
        runtime.setDataDir(dataRoot.toString());
        ReflectionTestUtils.setField(pmBeforeRestart, "runtimeProperties", runtime);
        ReflectionTestUtils.setField(pmBeforeRestart, "configService", configService);
        ReflectionTestUtils.setField(pmBeforeRestart, "cookieService", cookieService);
        try {
            // 浏览器尚未拉起（context == null）时点击退出登录
            pmBeforeRestart.logout("boss");
            assertNotNull(pendingJson.get());
            assertTrue(pendingJson.get().contains("boss"), "懒启动待命态退出必须持久化待清理浏览器 Cookie 标记");
            verify(cookieService).clearCookieByPlatform(eq("boss"), anyString());
        } finally {
            pmBeforeRestart.destroy();
        }

        // 模拟应用重启：新 PlaywrightManager 实例启动浏览器上下文后立刻补清磁盘 Profile 残留 Cookie
        PlaywrightManager pmAfterRestart = new PlaywrightManager();
        ReflectionTestUtils.setField(pmAfterRestart, "configService", configService);
        ReflectionTestUtils.setField(pmAfterRestart, "cookieService", cookieService);
        BrowserContext ctx = mock(BrowserContext.class);
        pmAfterRestart.setContextForTest(ctx);
        try {
            pmAfterRestart.flushPendingCookieClearsOnPlaywrightThread();
            var captor = org.mockito.ArgumentCaptor.forClass(BrowserContext.ClearCookiesOptions.class);
            verify(ctx).clearCookies(captor.capture());
            Pattern domainPattern = (Pattern) captor.getValue().domain;
            assertNotNull(domainPattern);
            assertTrue(domainPattern.matcher("www.zhipin.com").find());
            assertFalse(domainPattern.matcher("www.zhaopin.com").find());
            assertEquals("[]", pendingJson.get(), "补清完成后应清空待清理列表");
        } finally {
            pmAfterRestart.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void pendingLogoutRejectsOldSessionUntilProfileAndBackupAreBothCleared(boolean failProfileClear) {
        var pending = new AtomicReference<>("[\"boss\"]");
        var allowCleanup = new AtomicBoolean(false);
        ConfigService config = mock(ConfigService.class);
        when(config.getConfigValue(PlaywrightManager.CONFIG_KEY_PENDING_COOKIE_CLEAR)).thenAnswer(inv -> pending.get());
        when(config.updateConfig(eq(PlaywrightManager.CONFIG_KEY_PENDING_COOKIE_CLEAR), anyString())).thenAnswer(inv -> {
            pending.set(inv.getArgument(1));
            return true;
        });

        var saved = new CookieEntity();
        saved.setCookieValue("""
                [{"name":"wt2","value":"old-fixture","domain":".zhipin.com","path":"/"}]
                """);
        var backup = new AtomicReference<>(saved);
        CookieService cookies = mock(CookieService.class);
        when(cookies.getCookieByPlatform("boss")).thenAnswer(inv -> backup.get());
        when(cookies.clearCookieByPlatform(eq("boss"), anyString())).thenAnswer(inv -> {
            if (!failProfileClear && !allowCleanup.get()) return false;
            backup.set(null);
            return true;
        });
        var profileCookies = new AtomicReference<>(List.of(cookie("wt2", "old-fixture", ".zhipin.com", -1)));
        BrowserContext context = mock(BrowserContext.class);
        when(context.cookies()).thenAnswer(inv -> profileCookies.get());
        doAnswer(inv -> {
            if (failProfileClear && !allowCleanup.get()) throw new PlaywrightException("测试浏览器清理失败");
            profileCookies.set(List.of());
            return null;
        }).when(context).clearCookies(any(BrowserContext.ClearCookiesOptions.class));

        PlaywrightManager pm = new PlaywrightManager();
        ReflectionTestUtils.setField(pm, "configService", config);
        ReflectionTestUtils.setField(pm, "cookieService", cookies);
        pm.setContextForTest(context);
        try {
            assertFalse(pm.hasSavedSession("boss"));
            pm.flushPendingCookieClearsOnPlaywrightThread();
            pm.setLoginStatus("boss", true);
            assertFalse(pm.isLoggedIn("boss"));
            assertFalse(pm.injectSavedCookiesIfMissingAuth("boss"));
            assertEquals("[\"boss\"]", pending.get());
            verify(context, never()).addCookies(any());

            allowCleanup.set(true);
            pm.flushPendingCookieClearsOnPlaywrightThread();
            assertTrue(profileCookies.get().isEmpty());
            assertNull(backup.get());
            assertEquals("[]", pending.get());
            assertFalse(pm.injectSavedCookiesIfMissingAuth("boss"));

            profileCookies.set(List.of(cookie("wt2", "new-fixture", ".zhipin.com", -1)));
            pm.setLoginStatus("boss", true);
            assertTrue(pm.isLoggedIn("boss"));
        } finally {
            pm.destroy();
        }
    }

    @Test
    void bossAndCommercialWorkersDistinguishLoginExpiredFromSecurityVerify() {
        // Boss URL 与接口消息识别边界
        assertTrue(Boss.isBossLoginRedirectUrl("https://www.zhipin.com/web/user/?ka=header-login"));
        assertFalse(Boss.isBossLoginRedirectUrl("https://www.zhipin.com/web/user/safe/verify-slider"));
        assertTrue(Boss.isBossApiLoginExpiredMessage(1, "请先登录后再查看"));
        assertFalse(Boss.isBossApiLoginExpiredMessage(37, "您的访问行为异常，请完成安全验证"));

        // 猎聘登录重定向 -> hitLoginExpired=true, hitSecurityVerify=false
        Page liepinPage = mockPageWithLiveUrl("https://passport.liepin.com/account/v1/login");
        Liepin liepin = new Liepin();
        LiepinConfig lpCfg = new LiepinConfig();
        lpCfg.setKeywords(List.of("Java"));
        liepin.setPage(liepinPage);
        liepin.setConfig(lpCfg);
        liepin.prepare();
        Liepin.RunSummary lpSummary = liepin.execute(Liepin.ExecutionMode.MONITOR_SCAN, false);
        assertTrue(lpSummary.hitLoginExpired(), "猎聘命中登录重定向应标为 hitLoginExpired");
        assertFalse(lpSummary.hitSecurityVerify(), "猎聘普通登录失效不应误记为风控安全验证");

        // 51job 登录重定向 -> hitLoginExpired=true, hitSecurityVerify=false
        Page job51Page = mockPageWithLiveUrl("https://login.51job.com/login.php");
        Job51 job51 = new Job51(null);
        Job51Config j51Cfg = new Job51Config();
        j51Cfg.setKeywords(List.of("Java"));
        job51.setPage(job51Page);
        job51.setConfig(j51Cfg);
        job51.prepare();
        Job51.RunSummary j51Summary = job51.execute(Job51.ExecutionMode.MONITOR_SCAN, false);
        assertTrue(j51Summary.hitLoginExpired(), "51job 命中登录重定向应标为 hitLoginExpired");
        assertFalse(j51Summary.hitSecurityVerify(), "51job 普通登录失效不应误记为风控访问验证");

        // 智联登录重定向 -> hitLoginExpired=true, hitSecurityVerify=false
        Page zhilianPage = mockPageWithLiveUrl("https://passport.zhaopin.com/login");
        ZhiLian zhilian = new ZhiLian(null);
        ZhilianConfig zlCfg = new ZhilianConfig();
        zlCfg.setKeywords(List.of("Java"));
        zhilian.setPage(zhilianPage);
        zhilian.setConfig(zlCfg);
        zhilian.prepare();
        ZhiLian.RunSummary zlSummary = zhilian.execute(ZhiLian.ExecutionMode.MONITOR_SCAN, false);
        assertTrue(zlSummary.hitLoginExpired(), "智联命中登录重定向应标为 hitLoginExpired");
        assertFalse(zlSummary.hitSecurityVerify(), "智联普通登录失效不应误记为风控安全验证");
    }

    @Test
    void proxyLaunchArgsRespectDirectVsSystemMode() {
        List<String> directArgs = PlaywrightManager.buildBrowserLaunchArgs(
                BrowserLauncherResolver.BrowserProxyMode.DIRECT, false);
        assertTrue(directArgs.contains("--no-proxy-server"));
        assertTrue(directArgs.contains("--proxy-bypass-list=*"));
        assertTrue(directArgs.contains("--window-size=1280,820"));

        List<String> systemArgs = PlaywrightManager.buildBrowserLaunchArgs(
                BrowserLauncherResolver.BrowserProxyMode.SYSTEM, true);
        assertFalse(systemArgs.contains("--no-proxy-server"), "SYSTEM 代理模式不能附带 --no-proxy-server");
        assertFalse(systemArgs.contains("--proxy-bypass-list=*"), "SYSTEM 代理模式不能覆写系统代理绕过列表");
        assertFalse(systemArgs.contains("--window-size=1280,820"));
    }

    @Test
    void launchBrowserWithCandidatesAutoFallsBackAndRecordsDiagnosticEvent(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        var diagService = new com.zeqi.application.diagnostics.BrowserDiagnosticsService();
        var props = new com.zeqi.application.config.ZeQiRuntimeProperties();
        props.setDataDir(tempDir.resolve("data").toString());

        BrowserContext mockCtx = mock(BrowserContext.class);
        when(mockCtx.pages()).thenReturn(List.of());
        com.microsoft.playwright.Browser mockBrowser = mock(com.microsoft.playwright.Browser.class);
        when(mockBrowser.version()).thenReturn("136.0.7103.93");
        when(mockCtx.browser()).thenReturn(mockBrowser);

        List<BrowserLauncherResolver.BrowserSource> triedSources = new java.util.ArrayList<>();
        List<java.nio.file.Path> triedProfileDirs = new java.util.ArrayList<>();

        PlaywrightManager pm = new PlaywrightManager() {
            @Override
            BrowserContext openPersistentContextCandidate(
                    BrowserLauncherResolver.ResolvedBrowser candidate,
                    java.nio.file.Path userDataDir,
                    List<String> launchArgs
            ) {
                triedSources.add(candidate.source());
                triedProfileDirs.add(userDataDir);
                if (candidate.source() == BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME) {
                    throw new RuntimeException("simulated CDP incompatible Chrome");
                }
                return mockCtx;
            }
        };
        ReflectionTestUtils.setField(pm, "runtimeProperties", props);
        ReflectionTestUtils.setField(pm, "diagnosticsService", diagService);

        var chromeCandidate = new BrowserLauncherResolver.ResolvedBrowser(
                BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME, tempDir.resolve("chrome.exe"));
        var bundledCandidate = new BrowserLauncherResolver.ResolvedBrowser(
                BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, tempDir.resolve("bundled/chrome.exe"));

        try {
            // SYSTEM_FIRST: 首选 SYSTEM_CHROME 启动失败后自动回退 BUNDLED_CHROME，并各自使用隔离目录
            pm.launchBrowserWithCandidatesOnPlaywrightThread(
                    List.of(chromeCandidate, bundledCandidate),
                    new ConfigService.BrowserSettingsSnapshot(BrowserLauncherResolver.BrowserEngineMode.SYSTEM_FIRST,
                            "", BrowserLauncherResolver.BrowserProxyMode.SYSTEM)
            );
            assertEquals(List.of(
                    BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME,
                    BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME
            ), triedSources);
            assertEquals(props.resolveBrowserDataDir(BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME), triedProfileDirs.get(0));
            assertEquals(props.resolveBrowserDataDir(BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME), triedProfileDirs.get(1));
            assertEquals(BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, pm.getActiveBrowser().source());
            assertEquals(BrowserLauncherResolver.BrowserProxyMode.SYSTEM, pm.getActiveProxyMode());
            assertEquals("136.0.7103.93", pm.getActiveBrowserVersion());

            var events = diagService.getRecentEvents(10);
            assertTrue(events.stream().anyMatch(e ->
                            com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_BROWSER_FALLBACK.equals(e.category())
                                    && "FALLBACK_NEXT".equals(e.code())),
                    "候选内核启动失败回退时必须记录 BROWSER_FALLBACK 事件");
            assertTrue(events.stream().anyMatch(e ->
                            com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_BROWSER_LAUNCH.equals(e.category())
                                    && "LAUNCH_OK".equals(e.code())),
                    "回退内核拉起成功后必须记录 BROWSER_LAUNCH 事件");

            // 锁定模式 SYSTEM_CHROME 失败时不得静默回退到内置内核
            IllegalStateException lockedEx = assertThrows(IllegalStateException.class, () ->
                    pm.launchBrowserWithCandidatesOnPlaywrightThread(
                            List.of(chromeCandidate, bundledCandidate),
                            new ConfigService.BrowserSettingsSnapshot(BrowserLauncherResolver.BrowserEngineMode.SYSTEM_CHROME,
                                    "", BrowserLauncherResolver.BrowserProxyMode.DIRECT)
                    ));
            assertTrue(lockedEx.getMessage().contains("仅使用本机 Google Chrome"));
        } finally {
            pm.destroy();
        }
    }

    @Test
    void otherProfileLogoutMarkerMustBeStoredBeforeClearingCurrentSession(@TempDir Path dataRoot) throws Exception {
        Files.createDirectory(dataRoot.resolve("browser-data-custom-0a0b0c0d0e0f1234"));
        var runtime = new ZeQiRuntimeProperties();
        runtime.setDataDir(dataRoot.toString());
        ConfigService config = mock(ConfigService.class);
        when(config.updateConfig(eq(PlaywrightManager.CONFIG_KEY_PENDING_COOKIE_CLEAR), anyString())).thenReturn(true);
        CookieService cookies = mock(CookieService.class);
        PlaywrightManager pm = new PlaywrightManager();
        ReflectionTestUtils.setField(pm, "configService", config);
        ReflectionTestUtils.setField(pm, "runtimeProperties", runtime);
        ReflectionTestUtils.setField(pm, "cookieService", cookies);
        try {
            assertThrows(IllegalStateException.class, () -> pm.logout("boss"));
            verify(config).updateConfig(eq(PlaywrightManager.CONFIG_KEY_PENDING_PROFILE_COOKIE_CLEARS),
                    contains("browser-data-custom-0a0b0c0d0e0f1234"));
            verify(cookies, never()).clearCookieByPlatform(anyString(), anyString());
        } finally {
            pm.destroy();
        }
    }

    @Test
    void failedOtherProfileCleanupBlocksPlatformPageAndOldCookie(@TempDir Path profile) {
        ConfigService config = mock(ConfigService.class);
        when(config.getConfigValue(PlaywrightManager.CONFIG_KEY_PENDING_PROFILE_COOKIE_CLEARS))
                .thenReturn("{\"" + profile.getFileName() + "\":[\"boss\"]}");
        BrowserContext context = mock(BrowserContext.class);
        when(context.cookies()).thenReturn(List.of(cookie("wt2", "fixture", ".zhipin.com", -1)));
        doThrow(new PlaywrightException("fixture clear failed")).when(context)
                .clearCookies(any(BrowserContext.ClearCookiesOptions.class));
        PlaywrightManager pm = new PlaywrightManager();
        pm.setContextForTest(context);
        setActiveSession(pm, profile);
        ReflectionTestUtils.setField(pm, "configService", config);
        try {
            pm.flushPendingCookieClearsOnPlaywrightThread();
            pm.setLoginStatus("boss", true);
            assertFalse(pm.isLoggedIn("boss"));
            assertThrows(IllegalStateException.class, () -> pm.ensurePlatformReady("boss"));
            verify(context, never()).newPage();
            verify(config, never()).updateConfig(eq(PlaywrightManager.CONFIG_KEY_PENDING_PROFILE_COOKIE_CLEARS), anyString());
        } finally {
            pm.destroy();
        }
    }

    @Test
    void returningToOlderProfileUsesNewerValidSnapshot(@TempDir Path profile) throws Exception {
        BrowserProfileState.recordSyncTimestamp(profile, "boss", 1_700_000_000_000L);
        CookieService cookies = mock(CookieService.class);
        CookieEntity newer = new CookieEntity();
        newer.setUpdatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(1_700_000_080_000L), ZoneId.systemDefault()));
        newer.setCookieValue("""
                [{"name":"wt2","value":"latest-fixture","domain":".zhipin.com","path":"/"}]
                """);
        when(cookies.getCookieByPlatform("boss")).thenReturn(newer);
        BrowserContext context = mock(BrowserContext.class);
        when(context.cookies()).thenReturn(List.of(cookie("wt2", "old-fixture", ".zhipin.com", -1)));
        PlaywrightManager pm = new PlaywrightManager();
        pm.setContextForTest(context);
        setActiveSession(pm, profile);
        ReflectionTestUtils.setField(pm, "cookieService", cookies);
        try {
            assertTrue(pm.injectSavedCookiesIfMissingAuth("boss"));
            verify(context).addCookies(argThat(items -> items.stream().anyMatch(c -> "latest-fixture".equals(c.value))));
            assertEquals(1_700_000_080_000L, BrowserProfileState.syncTimestamp(profile, "boss"));
            assertFalse(pm.injectSavedCookiesIfMissingAuth("boss"));
        } finally {
            pm.destroy();
        }
    }

    @Test
    void restartWaitsForInteractiveLoginAndFlushesRotatedCookiesWithoutWaitingForInterval() {
        CookieService cookies = mock(CookieService.class);
        when(cookies.saveOrUpdateCookie(eq("boss"), anyString(), anyString())).thenReturn(true);
        BrowserContext context = mock(BrowserContext.class);
        when(context.cookies()).thenReturn(List.of(cookie("wt2", "before-fixture", ".zhipin.com", -1)));
        PlaywrightManager pm = new PlaywrightManager();
        pm.setContextForTest(context);
        ReflectionTestUtils.setField(pm, "cookieService", cookies);
        ReflectionTestUtils.setField(pm, "playwright", mock(Playwright.class));
        ReflectionTestUtils.setField(pm, "bossPage", mock(Page.class));
        ReflectionTestUtils.setField(pm, "initializedPlatforms", new java.util.HashSet<>(Set.of("boss")));
        try {
            pm.markLoginInteractionActive("boss");
            assertThrows(IllegalStateException.class, pm::restartBrowserIfIdle);
            verify(context, never()).close();
            pm.setLoginStatus("boss", true);
            assertTrue(pm.syncAuthCookiesIfRotated("boss", "login", true));
            when(context.cookies()).thenReturn(List.of(cookie("wt2", "after-fixture", ".zhipin.com", -1)));
            assertFalse(pm.syncAuthCookiesIfRotated("boss", "monitor", false));
            assertTrue(pm.restartBrowserIfIdle().restarted());
            verify(cookies).saveOrUpdateCookie(eq("boss"), contains("after-fixture"), eq("pre-restart backup"));
        } finally {
            pm.destroy();
        }
    }

    @Test
    void foregroundOperationAndBrowserMaintenanceExcludeEachOther() {
        var coordinator = new PlatformMonitorCoordinator();
        assertTrue(coordinator.tryBeginForegroundBrowserOperation());
        assertFalse(coordinator.tryAcquireBrowserMaintenanceLock());
        coordinator.endForegroundBrowserOperation();
        assertTrue(coordinator.tryAcquireBrowserMaintenanceLock());
        assertFalse(coordinator.tryBeginForegroundBrowserOperation());
        coordinator.releaseBrowserMaintenanceLock();
        assertTrue(coordinator.tryBeginForegroundBrowserOperation());
        coordinator.endForegroundBrowserOperation();
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void responseListenerUsesHeadersAndBusinessSamplingOnlyUsesAlreadyReadText() {
        var diagnostics = new BrowserDiagnosticsService();
        var pm = new PlaywrightManager();
        ReflectionTestUtils.setField(pm, "diagnosticsService", diagnostics);
        Page page = mock(Page.class);
        var listener = org.mockito.ArgumentCaptor.forClass(java.util.function.Consumer.class);
        try {
            ReflectionTestUtils.invokeMethod(pm, "attachDiagnosticResponseListener", "boss", page);
            verify(page).onResponse(listener.capture());
            Response response = mock(Response.class);
            String url = "https://www.zhipin.com/wapi/fixture";
            when(response.url()).thenReturn(url);
            when(response.status()).thenReturn(200, 429);
            listener.getValue().accept(response);
            listener.getValue().accept(response);
            verify(response, never()).text();
            pm.recordConsumedPlatformApiResponse("boss", url, "{\"code\":37}");
            assertEquals(List.of("API_CODE_37", "HTTP_429"), diagnostics.getRecentEvents(10).stream()
                    .map(BrowserDiagnosticsService.DiagnosticEvent::code).toList());
        } finally {
            pm.destroy();
        }
    }

    private static void setActiveSession(PlaywrightManager pm, Path profile) {
        ReflectionTestUtils.setField(pm, "playwright", mock(Playwright.class));
        ReflectionTestUtils.setField(pm, "activeBrowserSession", new PlaywrightManager.ActiveBrowserSession(
                new BrowserLauncherResolver.ResolvedBrowser(BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME,
                        profile.resolve("chrome.exe")), profile, BrowserLauncherResolver.BrowserProxyMode.DIRECT,
                "151", ConfigService.DEFAULT_BROWSER_SETTINGS, false));
    }
}
