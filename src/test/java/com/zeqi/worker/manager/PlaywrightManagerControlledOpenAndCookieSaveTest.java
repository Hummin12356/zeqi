package com.zeqi.worker.manager;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.options.Cookie;
import com.zeqi.application.controller.CookieController;
import com.zeqi.application.controller.PlaywrightController;
import com.zeqi.application.entity.CookieEntity;
import com.zeqi.application.service.CookieService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 回归测试：
 * 1. 受控浏览器打开职位原页的域名白名单与协议安全校验；
 * 2. 扫描运行期间保存 Cookie 非阻塞立即返回，避免阻塞前端配置保存与耗尽连接池；
 * 3. PlaywrightController / CookieController 路由边界校验。
 */
class PlaywrightManagerControlledOpenAndCookieSaveTest {

    @Test
    void validatePlatformJobUrlAllowsFourRecruitmentDomainsAndRejectsUnsafeUrls() {
        var boss = PlaywrightManager.validatePlatformJobUrl("https://www.zhipin.com/job_detail/abc123.html?ka=search");
        assertEquals("boss", boss.platform());
        assertTrue(boss.normalizedUrl().startsWith("https://www.zhipin.com/job_detail/abc123.html"));

        assertEquals("zhilian", PlaywrightManager.validatePlatformJobUrl("https://jobs.zhaopin.com/CC123.htm").platform());
        assertEquals("liepin", PlaywrightManager.validatePlatformJobUrl("https://www.liepin.com/job/1968.shtml").platform());
        assertEquals("51job", PlaywrightManager.validatePlatformJobUrl("https://we.51job.com/pc/search?keyword=test").platform());

        for (String bad : new String[]{
                null,
                "",
                "   ",
                "file:///C:/Windows/System32/calc.exe",
                "javascript:alert(1)",
                "http://127.0.0.1:9527/api/health",
                "https://evil-zhipin.com/job/1",
                "https://zhipin.com.evil.com/job/1",
                "https://user:pass@www.zhipin.com/job/1",
                "https://www.zhipin.com/job/1\r\nInjected: true",
                "https://example.com/job/1"
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> PlaywrightManager.validatePlatformJobUrl(bad),
                    "非法链接应被拒绝: " + bad);
        }
    }

    @Test
    void trySaveCookiesToDbReturnsImmediatelyWhenUninitializedOrBusy() throws Exception {
        PlaywrightManager mgr = new PlaywrightManager();
        assertFalse(mgr.trySaveCookiesToDb("boss", "config save"), "浏览器未初始化时应立即返回 false");

        BrowserContext context = initializeBrowser(mgr);
        try (var requests = Executors.newSingleThreadExecutor()) {
            CountDownLatch scanStarted = new CountDownLatch(1);
            CountDownLatch releaseScan = new CountDownLatch(1);
            assertTrue(mgr.tryRunOnPlaywright(() -> {
                scanStarted.countDown();
                try {
                    assertTrue(releaseScan.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }));
            try {
                assertTrue(scanStarted.await(5, TimeUnit.SECONDS));
                assertTrue(mgr.isInitialized());
                assertTrue(mgr.isPlaywrightBusy());
                assertFalse(requests.submit(() -> mgr.trySaveCookiesToDb("boss", "config save"))
                        .get(5, TimeUnit.SECONDS));
                verify(context, never()).cookies();
            } finally {
                releaseScan.countDown();
            }
        } finally {
            mgr.destroy();
        }
    }

    @Test
    void concurrentCookieSaveRequestsSubmitOnlyOneAndReturnBeforePersistenceFinishes() throws Exception {
        PlaywrightManager mgr = new PlaywrightManager();
        BrowserContext context = initializeBrowser(mgr);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(mgr, "cookieService", cookieService);
        CountDownLatch saveStarted = new CountDownLatch(1);
        CountDownLatch releaseSave = new CountDownLatch(1);
        when(context.cookies()).thenAnswer(invocation -> {
            saveStarted.countDown();
            assertTrue(releaseSave.await(10, TimeUnit.SECONDS));
            return List.of();
        });
        var requests = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier concurrentRequests = new CyclicBarrier(2);
            Callable<Boolean> request = () -> {
                concurrentRequests.await(5, TimeUnit.SECONDS);
                return mgr.trySaveCookiesToDb("boss", "config save");
            };
            var first = requests.submit(request);
            var second = requests.submit(request);
            assertNotEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertTrue(saveStarted.await(5, TimeUnit.SECONDS));
            assertTrue(mgr.isPlaywrightBusy());
            verifyNoInteractions(cookieService);
            releaseSave.countDown();
            mgr.runOnPlaywright(() -> {});
            verify(context, times(1)).cookies();
            verify(cookieService).saveOrUpdateCookie("boss", "[]", "config save");
        } finally {
            releaseSave.countDown();
            requests.shutdownNow();
            mgr.destroy();
        }
    }

    @Test
    void logoutClearsBackupAfterAnInFlightSaveAndBlocksNewSaves() throws Exception {
        PlaywrightManager mgr = spy(new PlaywrightManager());
        BrowserContext context = initializeBrowser(mgr);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(mgr, "cookieService", cookieService);
        CountDownLatch saveStarted = new CountDownLatch(1);
        CountDownLatch releaseSave = new CountDownLatch(1);
        CountDownLatch logoutStarted = new CountDownLatch(1);

        mgr.setLoginStatus("boss", true);
        when(context.cookies()).thenReturn(List.of(
                new Cookie("wt2", "save-fixture").setDomain(".zhipin.com").setPath("/")));
        AtomicReference<String> backup = new AtomicReference<>();
        when(cookieService.saveOrUpdateCookie(eq("boss"), anyString(), eq("config save"))).thenAnswer(call -> {
            saveStarted.countDown();
            assertTrue(releaseSave.await(10, TimeUnit.SECONDS));
            backup.set(call.getArgument(1));
            return true;
        });
        when(cookieService.clearCookieByPlatform("boss", "manual logout")).thenAnswer(call -> {
            backup.set("");
            return true;
        });
        doAnswer(call -> {
            if (!mgr.isLoggedIn("boss")) logoutStarted.countDown();
            return call.callRealMethod();
        }).when(mgr).runOnPlaywright(any());

        var requests = Executors.newSingleThreadExecutor();
        try {
            assertTrue(mgr.trySaveCookiesToDb("boss", "config save"));
            assertTrue(saveStarted.await(5, TimeUnit.SECONDS));
            var logout = requests.submit(() -> mgr.logout("boss"));
            assertTrue(logoutStarted.await(5, TimeUnit.SECONDS));
            assertFalse(mgr.isLoggedIn("boss"));
            assertFalse(mgr.trySaveCookiesToDb("boss", "late save"));
            verify(cookieService, never()).clearCookieByPlatform(anyString(), anyString());

            releaseSave.countDown();
            logout.get(5, TimeUnit.SECONDS);

            var order = inOrder(cookieService, context);
            order.verify(cookieService).saveOrUpdateCookie(eq("boss"), contains("save-fixture"), eq("config save"));
            order.verify(context).clearCookies(any(BrowserContext.ClearCookiesOptions.class));
            order.verify(cookieService).clearCookieByPlatform("boss", "manual logout");
            assertEquals("", backup.get());
            assertFalse(mgr.isLoggedIn("boss"));
        } finally {
            releaseSave.countDown();
            requests.shutdownNow();
            mgr.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void logoutWithoutABrowserDistinguishesFailedClearFromMissingBackup(boolean backupExists) {
        PlaywrightManager mgr = new PlaywrightManager();
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(mgr, "cookieService", cookieService);
        if (backupExists) {
            when(cookieService.getCookieByPlatform("boss")).thenReturn(new CookieEntity());
        }

        try {
            if (backupExists) {
                assertThrows(IllegalStateException.class, () -> mgr.logout("boss"));
            } else {
                assertDoesNotThrow(() -> mgr.logout("boss"));
            }
            verify(cookieService).clearCookieByPlatform("boss", "manual logout");
            verify(cookieService).getCookieByPlatform("boss");
            assertFalse(mgr.hasSavedSession("boss"));
        } finally {
            mgr.destroy();
        }
    }

    @Test
    void cookieControllerReturnsDeferredSuccessWhenPlaywrightIsBusy() {
        CookieService cookieService = mock(CookieService.class);
        PlaywrightManager playwrightManager = mock(PlaywrightManager.class);
        when(playwrightManager.trySaveCookiesToDb("boss", "manual save")).thenReturn(false);

        CookieController controller = new CookieController(cookieService, playwrightManager);
        var resp = controller.saveCookie("boss", "manual save");

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals(Boolean.TRUE, resp.getBody().get("success"));
        assertEquals(Boolean.TRUE, resp.getBody().get("deferred"));
        verify(playwrightManager).trySaveCookiesToDb("boss", "manual save");
    }

    @Test
    void playwrightControllerOpenUrlEnforcesLoopbackAndValidatesUrls() {
        PlaywrightManager playwrightManager = mock(PlaywrightManager.class);
        PlaywrightController controller = new PlaywrightController(playwrightManager);

        // 非本机请求拒绝
        MockHttpServletRequest remoteReq = new MockHttpServletRequest();
        remoteReq.setServerName("192.168.1.20");
        remoteReq.setRemoteAddr("192.168.1.50");
        ResponseStatusException forbidden = assertThrows(ResponseStatusException.class,
                () -> controller.openUrlInControlledBrowser(remoteReq, Map.of("url", "https://www.zhipin.com/job/1")));
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());

        // 本机请求 + 非法域名 -> 400
        MockHttpServletRequest localReq = new MockHttpServletRequest();
        localReq.setServerName("127.0.0.1");
        localReq.setRemoteAddr("127.0.0.1");
        when(playwrightManager.openUrlInControlledBrowser("https://evil.com/x", "boss"))
                .thenThrow(new IllegalArgumentException("仅支持四大招聘平台"));
        var badResp = controller.openUrlInControlledBrowser(localReq, Map.of("url", "https://evil.com/x", "platform", "boss"));
        assertEquals(HttpStatus.BAD_REQUEST, badResp.getStatusCode());

        // 本机请求 + 合法 Boss 链接 -> 200
        when(playwrightManager.openUrlInControlledBrowser("https://www.zhipin.com/job_detail/1.html", "boss"))
                .thenReturn(new PlaywrightManager.OpenUrlResult(true, "boss", "CONTROLLED_HANDOFF", "ok"));
        var okResp = controller.openUrlInControlledBrowser(localReq,
                Map.of("url", "https://www.zhipin.com/job_detail/1.html", "platform", "boss"));
        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        assertEquals(Boolean.TRUE, okResp.getBody().get("success"));
        assertEquals("CONTROLLED_HANDOFF", okResp.getBody().get("mode"));
    }

    @Test
    void navigationFailureClosesControlledTabAndRequestsSystemBrowserFallback() {
        PlaywrightManager mgr = new PlaywrightManager();
        BrowserContext context = initializeBrowser(mgr);
        Page tab = mock(Page.class);
        String url = "https://www.zhipin.com/job_detail/1.html";
        when(context.newPage()).thenReturn(tab);
        when(tab.navigate(eq(url), any(Page.NavigateOptions.class)))
                .thenThrow(new PlaywrightException("模拟导航失败"));
        try {
            var resp = new PlaywrightController(mgr)
                    .openUrlInControlledBrowser(new MockHttpServletRequest(), Map.of("url", url));
            assertNotNull(resp.getBody());
            assertEquals(Boolean.FALSE, resp.getBody().get("success"));
            assertEquals(Boolean.TRUE, resp.getBody().get("fallbackToSystemBrowser"));
            verify(tab).close();
        } finally {
            mgr.destroy();
        }
    }

    private static BrowserContext initializeBrowser(PlaywrightManager manager) {
        BrowserContext context = mock(BrowserContext.class);
        ReflectionTestUtils.setField(manager, "playwright", mock(Playwright.class));
        ReflectionTestUtils.setField(manager, "context", context);
        ReflectionTestUtils.setField(manager, "browserClosed", false);
        return context;
    }
}
