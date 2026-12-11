package com.zeqi.worker.manager;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.options.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PlaywrightManagerZhilianLoginTest {

    private static Locator emptyLocator() {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(0);
        when(loc.isVisible(any(Locator.IsVisibleOptions.class))).thenReturn(false);
        return loc;
    }

    private static Locator visibleLocator(String text) {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(1);
        when(loc.isVisible(any(Locator.IsVisibleOptions.class))).thenReturn(true);
        when(loc.textContent()).thenReturn(text);
        when(loc.textContent(any(Locator.TextContentOptions.class))).thenReturn(text);
        return loc;
    }

    private static Locator hiddenLocator(String text) {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(1);
        when(loc.isVisible(any(Locator.IsVisibleOptions.class))).thenReturn(false);
        when(loc.textContent()).thenReturn(text);
        when(loc.textContent(any(Locator.TextContentOptions.class))).thenReturn(text);
        return loc;
    }

    private static Cookie cookie(String name, String value, String domain, double expires) {
        Cookie c = new Cookie(name, value);
        c.domain = domain;
        c.path = "/";
        c.expires = expires;
        return c;
    }

    @Test
    void identifiesPassportAndLoginUrlsAsNotLoggedIn() {
        assertFalse(PlaywrightManager.isZhilianLoginUrl(null));
        assertFalse(PlaywrightManager.isZhilianLoginUrl(""));
        assertFalse(PlaywrightManager.isZhilianLoginUrl("about:blank"));
        assertTrue(PlaywrightManager.isZhilianLoginUrl("https://passport.zhaopin.com/login"));
        assertTrue(PlaywrightManager.isZhilianLoginUrl("https://passport.zhaopin.com/login?bkurl=https%3A%2F%2Fwww.zhaopin.com"));
        assertTrue(PlaywrightManager.isZhilianLoginUrl("https://www.zhaopin.com/login"));

        assertFalse(PlaywrightManager.isZhilianLoginUrl("https://www.zhaopin.com/"));
        assertFalse(PlaywrightManager.isZhilianLoginUrl("https://i.zhaopin.com/"));
        assertFalse(PlaywrightManager.isZhilianLoginUrl("https://www.zhaopin.com/?from=https%3A%2F%2Fpassport.zhaopin.com%2Flogin"),
                "业务页 query 参数包含登录回跳地址时绝不能误判为登录页");
        assertFalse(PlaywrightManager.isZhilianLoginUrl("https://i.zhaopin.com/resume?redirect=/login"),
                "个人中心 query 参数包含 /login 时绝不能误判为登录页");
        assertFalse(PlaywrightManager.isZhilianLoginUrl("https://example.test/login?next=https://passport.zhaopin.com/login"));
        assertFalse(PlaywrightManager.isZhilianLoginUrl("https://passport.zhaopin.com.example.test/login"));
        assertTrue(PlaywrightManager.isZhilianLoginUrl("https://passport.zhaopin.com/login?bkurl=https://www.zhaopin.com/jobs/?kw=Java 开发&filter={\"a\":1}"),
                "登录回调参数含未转义空格或花括号时仍应准确识别为智联登录页");
        assertFalse(PlaywrightManager.isZhilianLoginUrl("https://i.zhaopin.com/#/?filter={\"tab\":1}"),
                "个人中心 hash 含花括号时不应误判或抛异常");
    }

    @Test
    void doesNotTreatPassportQrCodePageAsLoggedInEvenWithStaleAuthCookie() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        when(ctx.cookies()).thenReturn(List.of(cookie("at", "stale-token", ".zhaopin.com", future)));
        when(ctx.pages()).thenReturn(List.of());

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://passport.zhaopin.com/login");

        pm.setContextForTest(ctx);
        pm.setZhilianPageForTest(page);

        assertEquals(PlaywrightManager.ZhilianLoginState.SIGNED_OUT, pm.observeZhilianLogin(page));
        assertFalse(pm.checkIfZhilianLoggedIn(), "passport 登录扫码页即使残留旧 Cookie，也绝不能误判为已登录");
        assertFalse(pm.isLoggedIn("zhilian"));
    }

    @Test
    void doesNotTreatVisiblePassportLoginPanelOnZhilianDomainAsLoggedIn() {
        PlaywrightManager pm = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator passportPanel = visibleLocator("");

        when(page.url()).thenReturn("https://www.zhaopin.com/");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator(argThat(s -> s != null && s.contains("div.zppp-panel-normal-bar__img"))))
                .thenReturn(passportPanel);

        pm.setZhilianPageForTest(page);

        assertEquals(PlaywrightManager.ZhilianLoginState.SIGNED_OUT, pm.observeZhilianLogin(page));
        assertFalse(pm.checkIfZhilianLoggedIn(), "页面存在可见 Passport 登录面板时不应判为已登录");
    }

    @Test
    void recognizesLoggedInUserCenterUrlAndHomepageWithAuthCookieEvenWhenAppDownloadQrCodeVisible() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        when(ctx.cookies()).thenReturn(List.of(cookie("at", "valid-token", ".zhaopin.com", future)));
        when(ctx.pages()).thenReturn(List.of());
        pm.setContextForTest(ctx);

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator appQr = visibleLocator("");
        when(page.locator(anyString())).thenReturn(empty);
        // 模拟已登录页面常驻的 APP 下载/小程序二维码（旧实现 div[class*='qrcode'] / img[src*='qrcode'] 会将其误拒）
        when(page.locator(argThat(s -> s != null && s.contains("qrcode") && !s.contains("zppp-panel"))))
                .thenReturn(appQr);
        pm.setZhilianPageForTest(page);

        when(page.url()).thenReturn("https://i.zhaopin.com/");
        assertTrue(pm.checkIfZhilianLoggedIn(), "扫码跳转至 i.zhaopin.com 且无登录面板时应判为已登录");

        when(page.url()).thenReturn("https://www.zhaopin.com/");
        assertTrue(pm.checkIfZhilianLoggedIn(), "业务首页存在有效 at Cookie 且无登录面板时应判为已登录");
    }

    @Test
    void ignoresHiddenNoLoginButtonWhenAuthCookiePresent() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        when(ctx.cookies()).thenReturn(List.of(cookie("rt", "valid-refresh", ".zhaopin.com", future)));
        when(ctx.pages()).thenReturn(List.of());
        pm.setContextForTest(ctx);

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator hiddenLoginBtn = hiddenLocator("登录/注册");
        when(page.url()).thenReturn("https://www.zhaopin.com/");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("a.home-header__c-no-login")).thenReturn(hiddenLoginBtn);
        pm.setZhilianPageForTest(page);

        assertEquals(PlaywrightManager.ZhilianLoginState.SIGNED_IN, pm.observeZhilianLogin(page));
        assertTrue(pm.checkIfZhilianLoggedIn(), "DOM 中隐藏的未登录按钮不应覆盖已登录态");
    }

    @Test
    void rejectsTrackingOnlyAndExpiredCookiesWithoutPositiveLoggedInSignal() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        long past = (System.currentTimeMillis() / 1000L) - 3600L;
        when(ctx.cookies()).thenReturn(List.of(
                cookie("x-zp-client-id", "anon-1", ".zhaopin.com", future),
                cookie("Hm_lvt_123", "track", ".zhaopin.com", future),
                cookie("at", "expired-token", ".zhaopin.com", past)
        ));
        when(ctx.pages()).thenReturn(List.of());
        pm.setContextForTest(ctx);

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.zhaopin.com/");
        when(page.locator(anyString())).thenReturn(empty);
        pm.setZhilianPageForTest(page);

        assertEquals(PlaywrightManager.ZhilianLoginState.UNKNOWN, pm.observeZhilianLogin(page));
        assertFalse(pm.checkIfZhilianLoggedIn(), "无有效登录 Cookie 且无正向登录 DOM 时应保守返回未登录");
        verify(page, never()).navigate(anyString());
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void detectsLoginCompletedInAnotherZhilianTabAndSyncsStatus() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        when(ctx.cookies()).thenReturn(List.of(cookie("at", "fresh-token", ".zhaopin.com", future)));

        // 原 zhilianPage 停留在未刷新首页，仍展示「登录/注册」
        Page staleHomePage = mock(Page.class);
        Locator staleEmpty = emptyLocator();
        Locator staleLoginBtn = visibleLocator("登录/注册");
        when(staleHomePage.url()).thenReturn("https://www.zhaopin.com/");
        when(staleHomePage.isClosed()).thenReturn(false);
        when(staleHomePage.locator(anyString())).thenReturn(staleEmpty);
        when(staleHomePage.locator("a.home-header__c-no-login")).thenReturn(staleLoginBtn);

        // 用户手动点登录新开的标签页已扫码跳转至个人中心
        Page loggedInTab = mock(Page.class);
        Locator tabEmpty = emptyLocator();
        when(loggedInTab.url()).thenReturn("https://i.zhaopin.com/");
        when(loggedInTab.isClosed()).thenReturn(false);
        when(loggedInTab.locator(anyString())).thenReturn(tabEmpty);

        when(ctx.pages()).thenReturn(List.of(staleHomePage, loggedInTab));
        pm.setContextForTest(ctx);
        pm.setZhilianPageForTest(staleHomePage);

        pm.checkZhilianLoginStatus(staleHomePage);

        assertTrue(pm.isLoggedIn("zhilian"), "新开智联标签页完成扫码登录后应立即同步登录状态");
        assertTrue(pm.triggerZhilianLoginOnPage(staleHomePage));
        verify(loggedInTab).bringToFront();
        verify(staleHomePage, never()).bringToFront();
        verify(staleHomePage, never()).navigate(anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void explicitLogoutIgnoresStaleUserCenterUntilAuthCookieChanges(boolean clearFails) {
        PlaywrightManager pm = spy(new PlaywrightManager());
        doReturn(true).when(pm).isInitialized();
        doAnswer(inv -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        }).when(pm).runOnPlaywright(any());

        BrowserContext ctx = mock(BrowserContext.class);
        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        when(ctx.cookies()).thenReturn(List.of(cookie("at", "old-fixture", ".zhaopin.com", future)));
        if (clearFails) {
            doThrow(new PlaywrightException("mock clear failure"))
                    .when(ctx).clearCookies(any(BrowserContext.ClearCookiesOptions.class));
        }
        Page primary = mock(Page.class);
        when(primary.url()).thenReturn("https://passport.zhaopin.com/login");
        Page center = mock(Page.class);
        Locator empty = emptyLocator();
        when(center.url()).thenReturn("https://i.zhaopin.com/");
        when(center.locator(anyString())).thenReturn(empty);
        when(ctx.pages()).thenReturn(List.of(primary, center));
        pm.setContextForTest(ctx);
        pm.setZhilianPageForTest(primary);

        if (clearFails) assertThrows(RuntimeException.class, () -> pm.logout("zhilian"));
        else pm.logout("zhilian");
        // 模拟清理失败或旧标签页重新带回原值。
        pm.checkZhilianLoginStatus(primary);
        assertFalse(pm.isLoggedIn("zhilian"));

        if (clearFails) {
            when(ctx.cookies()).thenReturn(List.of(cookie("at", "fresh-fixture", ".zhaopin.com", future)));
            pm.checkZhilianLoginStatus(primary);
            assertFalse(pm.isLoggedIn("zhilian"), "清理尚未确认完成时不能被页面被动恢复登录");
            doNothing().when(ctx).clearCookies(any(BrowserContext.ClearCookiesOptions.class));
            assertTrue(Boolean.TRUE.equals(org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                    pm, "prepareExpiredSessionLogin", "zhilian")));
        }
        when(ctx.cookies()).thenReturn(List.of(cookie("at", "fresh-fixture", ".zhaopin.com", future)));
        pm.checkZhilianLoginStatus(primary);
        assertTrue(pm.isLoggedIn("zhilian"));
    }

    @Test
    void foreignLoginPageDoesNotClearZhilianStateOrGetAdopted() {
        PlaywrightManager pm = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        Page external = mock(Page.class);
        when(external.url()).thenReturn("https://example.test/signin?from=https://www.zhaopin.com/");
        when(ctx.pages()).thenReturn(List.of(external));
        pm.setContextForTest(ctx);

        assertNull(org.springframework.test.util.ReflectionTestUtils.invokeMethod(pm, "adoptOpenZhilianPageIfClosed"));
        pm.setLoginStatus("zhilian", true);
        pm.checkZhilianLoginStatus(external);
        assertTrue(pm.isLoggedIn("zhilian"));
        verify(external, never()).onFrameNavigated(any());
    }

    @Test
    void blankTabNavigatesToPassportAndQrCrashPropagates() {
        PlaywrightManager pm = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator toggle = visibleLocator("");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("div.zppp-panel-normal-bar__img")).thenReturn(toggle);
        final String[] currentUrl = {"about:blank"};
        when(page.url()).thenAnswer(inv -> currentUrl[0]);
        when(page.navigate(eq("https://passport.zhaopin.com/login"), any(Page.NavigateOptions.class)))
                .thenAnswer(inv -> {
                    currentUrl[0] = "https://passport.zhaopin.com/login";
                    return null;
                });
        var crash = new PlaywrightException("TargetClosedError: Page crashed");
        doThrow(crash).when(toggle).click(any(Locator.ClickOptions.class));

        assertSame(crash, assertThrows(PlaywrightException.class, () -> pm.triggerZhilianLoginOnPage(page)));
        verify(page).navigate(eq("https://passport.zhaopin.com/login"), any(Page.NavigateOptions.class));
    }

    @Test
    void clearsCachedLoginStateWhenSessionExpiresWithoutSideEffects() {
        PlaywrightManager pm = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        pm.setZhilianPageForTest(page);
        pm.setLoginStatus("zhilian", true);

        // 导航短暂空白页期间保持已登录不抖动
        when(page.url()).thenReturn("about:blank");
        pm.checkZhilianLoginStatus(page);
        assertTrue(pm.isLoggedIn("zhilian"));

        // 真正跳回 passport 登录页时应回写未登录态，且不触发额外导航
        when(page.url()).thenReturn("https://passport.zhaopin.com/login");
        pm.checkZhilianLoginStatus(page);
        assertFalse(pm.isLoggedIn("zhilian"));
        verify(page, never()).navigate(anyString());
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void triggerZhilianLoginDirectlyNavigatesToPassportEveryTimeAndClicksQrToggle() {
        PlaywrightManager pm = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator loginBtn = visibleLocator("登录/注册");
        Locator qrToggle = visibleLocator("");

        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("a.home-header__c-no-login")).thenReturn(loginBtn);
        when(page.locator("div.zppp-panel-normal-bar__img")).thenReturn(qrToggle);

        final String[] currentUrl = {"https://www.zhaopin.com/"};
        when(page.url()).thenAnswer(inv -> currentUrl[0]);
        when(page.navigate(eq("https://passport.zhaopin.com/login"), any(Page.NavigateOptions.class)))
                .thenAnswer(inv -> {
                    currentUrl[0] = "https://passport.zhaopin.com/login";
                    return null;
                });

        pm.setZhilianPageForTest(page);

        // 第一次触发：从首页直达 passport 登录页并切二维码
        assertFalse(pm.triggerZhilianLoginOnPage(page));
        verify(page, times(1)).navigate(eq("https://passport.zhaopin.com/login"), any(Page.NavigateOptions.class));
        verify(qrToggle, times(1)).click(any(Locator.ClickOptions.class));

        // 模拟浏览器关闭重开后再次落在首页并第二次触发登录：绝不应因旧引导标记而卡死在首页
        currentUrl[0] = "https://www.zhaopin.com/";
        assertFalse(pm.triggerZhilianLoginOnPage(page));
        verify(page, times(2)).navigate(eq("https://passport.zhaopin.com/login"), any(Page.NavigateOptions.class));
        verify(qrToggle, times(2)).click(any(Locator.ClickOptions.class));
    }
}
