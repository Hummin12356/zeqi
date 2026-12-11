package com.zeqi.worker.manager;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 51job 3 态只读登录检测与会话过期回写回归测试。
 */
class PlaywrightManagerJob51LoginTest {

    @Test
    void cookieDomainPatternWorksInTheNodeDriverAndKeepsUnrelatedDomains() {
        Pattern pattern = PlaywrightManager.platformCookieDomainPattern("liepin.com");
        assertEquals("(^|\\.)liepin\\.com$", pattern.pattern());
        assertEquals(Pattern.CASE_INSENSITIVE, pattern.flags());
        assertFalse(pattern.pattern().contains("\\Q"));
        assertFalse(pattern.pattern().contains("\\E"));
        assertTrue(pattern.matcher("liepin.com").find());
        assertTrue(pattern.matcher(".liepin.com").find());
        assertTrue(pattern.matcher("passport.LIEPIN.com").find());
        assertFalse(pattern.matcher("evil-liepin.com").find());
        assertFalse(pattern.matcher("liepin.com.example.test").find());
        assertFalse(pattern.matcher("liepinXcom").find());
        assertFalse(pattern.matcher("51job.com").find());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void detectsBrowserNavigationWhileTheJavaPageUrlIsStillCached() throws InterruptedException {
        try (var playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                     .setHeadless(true).setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))));
             var page = browser.newPage()) {
            String loginUrl = "https://www.51job.com/login";
            page.route("**/*", route -> {
                if (loginUrl.equals(route.request().url())) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                            .setBody("<html><body>登录页</body></html>"));
                } else {
                    route.abort();
                }
            });
            page.navigate(loginUrl);
            PlaywrightManager manager = new PlaywrightManager();
            assertEquals(PlaywrightManager.Job51LoginState.SIGNED_OUT, manager.observe51jobLogin(page));
            page.evaluate("""
                    () => { setTimeout(() => {
                      history.replaceState(null, '', '/');
                      document.body.innerHTML = '<div class="user-info">测试用户</div>';
                    }, 100); }
                    """);
            // 轮询期间没有其他平台任务与浏览器通信，模拟扫码后只等待择栖更新。
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            var observed = PlaywrightManager.Job51LoginState.SIGNED_OUT;
            while (observed != PlaywrightManager.Job51LoginState.SIGNED_IN && System.nanoTime() < deadline) {
                Thread.sleep(50);
                observed = manager.observe51jobLogin(page);
            }
            assertEquals(PlaywrightManager.Job51LoginState.SIGNED_IN, observed);
        }
    }

    private static Locator emptyLocator() {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(0);
        when(loc.isVisible(any())).thenReturn(false);
        return loc;
    }

    private static Page mockLoginPage() {
        Page page = mock(Page.class);
        when(page.evaluate("() => window.location.href")).thenAnswer(invocation -> page.url());
        return page;
    }

    private static Locator visibleLocator(String text) {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(1);
        when(loc.isVisible(any())).thenReturn(true);
        when(loc.textContent()).thenReturn(text);
        when(loc.textContent(any())).thenReturn(text);
        return loc;
    }

    @Test
    void loginPageBlankAndUnknownPagesAreNeverReportedAsLoggedIn() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        mgr.setJob51PageForTest(page);

        when(page.url()).thenReturn("https://login.51job.com/login.php");
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_OUT, mgr.observe51jobLogin(page));
        assertFalse(mgr.checkIf51jobLoggedIn());

        when(page.url()).thenReturn("about:blank");
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_OUT, mgr.observe51jobLogin(page));
        assertFalse(mgr.checkIf51jobLoggedIn());

        when(page.url()).thenReturn("https://we.51job.com/pc/search");
        assertEquals(PlaywrightManager.Job51LoginState.UNKNOWN, mgr.observe51jobLogin(page));
        assertFalse(mgr.checkIf51jobLoggedIn());
        verify(page, never()).navigate(anyString());
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void sessionExpirationClearsCachedLoggedInStateWithoutSideEffects() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        Locator userEl = visibleLocator("张三");
        Locator loginBtn = visibleLocator("登录 / 注册");
        mgr.setJob51PageForTest(page);

        // 已登录态
        when(page.url()).thenReturn("https://we.51job.com/pc/search?keyword=Java");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("a.uname.e_icon.at")).thenReturn(userEl);
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_IN, mgr.observe51jobLogin(page));
        mgr.setLoginStatus("51job", true);
        assertTrue(mgr.isLoggedIn("51job"));

        // 会话过期：出现登录按钮 -> 后台轮询必须把登录状态退回 false
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator(argThat(s -> s != null && s.contains("span.login.loginBtnClick")))).thenReturn(loginBtn);
        mgr.check51jobLoginStatus(page);
        assertFalse(mgr.isLoggedIn("51job"), "检测到 51job 掉线后必须将缓存登录状态退回未登录");
        verify(page, never()).navigate(anyString());
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void triggerLoginThrowsWhenNavigationFailsAndStaysOnSearchPage() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://we.51job.com/pc/search?keyword=Java");
        when(page.navigate(anyString(), any())).thenThrow(new RuntimeException("net::ERR_CONNECTION_TIMED_OUT"));
        mgr.setJob51PageForTest(page);

        RuntimeException ex = assertThrows(RuntimeException.class, () -> mgr.trigger51jobLoginOnPage(page));
        assertTrue(ex.getMessage().contains("打开 51job 登录页失败"));

        // 即使 navigate 未抛异常但仍停留在非登录页且无登录控件，也不得误报已打开登录页
        Page stuckPage = mockLoginPage();
        when(stuckPage.locator(anyString())).thenReturn(empty);
        when(stuckPage.url()).thenReturn("https://we.51job.com/pc/search?keyword=Java");
        RuntimeException stuckEx = assertThrows(RuntimeException.class, () -> mgr.trigger51jobLoginOnPage(stuckPage));
        assertTrue(stuckEx.getMessage().contains("未能到达 51job 登录页"));

        // 真正到达 login.51job.com 登录页时返回 false（等待用户扫码）而不抛异常
        Page loginPage = mockLoginPage();
        when(loginPage.locator(anyString())).thenReturn(empty);
        when(loginPage.url()).thenReturn("https://login.51job.com/login.php");
        assertFalse(mgr.trigger51jobLoginOnPage(loginPage));
    }

    @Test
    void detectsLoggedInHomepageWhenHiddenIeFallbackPrecedesVisibleUserInfo() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.51job.com/");
        when(page.locator(anyString())).thenReturn(empty);

        // 模拟新版 51job 首页：第 1 个 .user-info 是隐藏的 IE 兼容节点，第 2 个才是 Chrome 可见的用户名容器
        Locator hiddenIeNode = mock(Locator.class);
        when(hiddenIeNode.isVisible(any())).thenReturn(false);
        Locator visibleChromeNode = mock(Locator.class);
        when(visibleChromeNode.isVisible(any())).thenReturn(true);
        when(visibleChromeNode.textContent()).thenReturn("测试用户");
        when(visibleChromeNode.textContent(any())).thenReturn("测试用户");

        Locator dualUserInfo = mock(Locator.class);
        when(dualUserInfo.count()).thenReturn(2);
        when(dualUserInfo.first()).thenReturn(hiddenIeNode);
        when(dualUserInfo.nth(1)).thenReturn(visibleChromeNode);
        when(page.locator(".user-info, .username")).thenReturn(dualUserInfo);

        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_IN, mgr.observe51jobLogin(page));
    }

    @Test
    void queryStringContainingLoginDoesNotTriggerSignedOutAndOAuthReturnsUnknown() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        mgr.setJob51PageForTest(page);

        when(page.url()).thenReturn("https://we.51job.com/pc/my/myjob?from=login.51job.com");
        assertFalse(PlaywrightManager.is51jobLoginUrl(page.url()));
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_IN, mgr.observe51jobLogin(page));

        when(page.url()).thenReturn("https://open.weixin.qq.com/connect/qrconnect?appid=wx51");
        assertEquals(PlaywrightManager.Job51LoginState.UNKNOWN, mgr.observe51jobLogin(page));
    }

    @Test
    void triggerLoginRespectsExistingLoginUiAndDoesNotAutoClickWechatScan() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page modalPage = mockLoginPage();
        Locator empty = emptyLocator();
        Locator loginForm = visibleLocator("");
        when(modalPage.url()).thenReturn("https://www.51job.com/");
        when(modalPage.locator(anyString())).thenReturn(empty);
        when(modalPage.locator(argThat(s -> s != null && s.contains("input#loginname")))).thenReturn(loginForm);

        assertFalse(mgr.trigger51jobLoginOnPage(modalPage));
        verify(modalPage, never()).navigate(anyString(), any());

        Page loginPage = mockLoginPage();
        Locator wechatBtn = visibleLocator("微信扫码");
        when(loginPage.url()).thenReturn("https://login.51job.com/login.php");
        when(loginPage.locator(anyString())).thenReturn(empty);
        when(loginPage.locator(argThat(s -> s != null && s.contains("sensor_login_wechatScan")))).thenReturn(wechatBtn);

        assertFalse(mgr.trigger51jobLoginOnPage(loginPage));
        verify(loginPage, never()).navigate(anyString(), any());
        verify(wechatBtn, never()).click(any());

        Page wechatPage = mockLoginPage();
        when(wechatPage.url()).thenReturn("https://open.weixin.qq.com/connect/qrconnect?appid=wx51");
        when(wechatPage.locator(anyString())).thenReturn(empty);
        assertFalse(mgr.trigger51jobLoginOnPage(wechatPage));
        verify(wechatPage, never()).navigate(anyString(), any());
    }

    @Test
    void clear51jobCookiesOnlyTargets51jobDomain() {
        PlaywrightManager pm = spy(new PlaywrightManager());
        doReturn(true).when(pm).isInitialized();
        doAnswer(inv -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        }).when(pm).runOnPlaywright(any());

        BrowserContext ctx = mock(BrowserContext.class);
        pm.setContextForTest(ctx);
        pm.logout("51job");

        ArgumentCaptor<BrowserContext.ClearCookiesOptions> captor =
                ArgumentCaptor.forClass(BrowserContext.ClearCookiesOptions.class);
        verify(ctx).clearCookies(captor.capture());
        verify(ctx, never()).clearCookies();
        Pattern pattern = (Pattern) captor.getValue().domain;
        assertNotNull(pattern);
        assertTrue(pattern.matcher("51job.com").find());
        assertTrue(pattern.matcher(".51job.com").find());
        assertTrue(pattern.matcher("we.51job.com").find());
        assertFalse(pattern.matcher("liepin.com").find());
        assertFalse(pattern.matcher("zhaopin.com").find());
    }
}
