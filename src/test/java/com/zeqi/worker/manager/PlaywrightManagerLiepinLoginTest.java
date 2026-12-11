package com.zeqi.worker.manager;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 猎聘登录态检测回归测试：
 * 确保登录页、空白页、无正向登录标志页绝不被误判为已登录，且只读检测绝不触发页面导航/点击副作用。
 */
class PlaywrightManagerLiepinLoginTest {

    private static Locator emptyLocator() {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(0);
        when(loc.isVisible(any())).thenReturn(false);
        return loc;
    }

    private static Locator visibleLocator() {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(1);
        when(loc.isVisible(any())).thenReturn(true);
        return loc;
    }

    @Test
    void loginPageAndBlankUrlAreNeverReportedAsLoggedIn() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        mgr.setLiepinPageForTest(page);

        when(page.url()).thenReturn("https://www.liepin.com/login");
        assertFalse(mgr.checkIfLiepinLoggedIn(), "猎聘登录页绝不能误判为已登录");

        when(page.url()).thenReturn("https://passport.liepin.com/account/v1/login");
        assertFalse(mgr.checkIfLiepinLoggedIn(), "passport 登录域绝不能误判为已登录");

        when(page.url()).thenReturn("about:blank");
        assertFalse(mgr.checkIfLiepinLoggedIn(), "空白页绝不能误判为已登录");

        // 即使处于业务域，若既无登录按钮也无正向已登录特征（如加载中/风控页），仍应保守判未登录
        when(page.url()).thenReturn("https://www.liepin.com/zhaopin/");
        assertFalse(mgr.checkIfLiepinLoggedIn(), "无正向已登录特征时应保守返回未登录");
        verify(page, never()).navigate(anyString());
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void visibleLoginEntryReturnsFalseWithoutTriggeringNavigation() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator visible = visibleLocator();
        when(page.url()).thenReturn("https://www.liepin.com/");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator(argThat(s -> s != null && s.contains("#header-quick-menu-login")))).thenReturn(visible);
        mgr.setLiepinPageForTest(page);

        assertFalse(mgr.checkIfLiepinLoggedIn());
        // 纯只读检测，不能在 3 秒后台轮询中反复跳转或点击
        verify(page, never()).navigate(anyString());
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void authenticatedBusinessPageWithUserInfoReturnsTrue() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator visible = visibleLocator();
        when(page.url()).thenReturn("https://www.liepin.com/zhaopin/?key=Java");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("#header-quick-menu-user-info")).thenReturn(visible);
        mgr.setLiepinPageForTest(page);

        assertTrue(mgr.checkIfLiepinLoggedIn());
    }

    @Test
    void monitoringKeepsSessionDuringNavigationAndClearsItOnLoginRedirect() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mock(Page.class);
        mgr.setLiepinPageForTest(page);
        mgr.setLoginStatus("liepin", true);

        when(page.url()).thenReturn("about:blank");
        ReflectionTestUtils.invokeMethod(mgr, "checkLiepinLoginStatus", page);
        assertTrue(mgr.isLoggedIn("liepin"));

        when(page.url()).thenReturn("https://passport.liepin.com/account/v1/login");
        ReflectionTestUtils.invokeMethod(mgr, "checkLiepinLoginStatus", page);
        assertFalse(mgr.isLoggedIn("liepin"));
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void detectsLiveNavigationWhenCachedPageUrlStaysOnLoginPageAndIgnoresEvaluateErrors() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        mgr.setLiepinPageForTest(page);

        // 等待事件派发（waitForTimeout(10)）后实时 URL 已进入个人中心域 -> 识别为已登录且绝不调用无超时 page.evaluate
        java.util.concurrent.atomic.AtomicReference<String> liveUrl =
                new java.util.concurrent.atomic.AtomicReference<>("https://passport.liepin.com/account/v1/login");
        when(page.url()).thenAnswer(inv -> liveUrl.get());
        doAnswer(inv -> {
            liveUrl.set("https://c.liepin.com/");
            return null;
        }).when(page).waitForTimeout(10);
        assertTrue(mgr.checkIfLiepinLoggedIn(), "事件派发后已进入个人中心域时应识别为已登录");
        verify(page, never()).evaluate(anyString());

        // 已登录态下页面导航切换瞬间 waitForTimeout 抛异常 -> 判 UNKNOWN，绝不误判掉线
        mgr.setLoginStatus("liepin", true);
        doThrow(new RuntimeException("Execution context was destroyed")).when(page).waitForTimeout(10);
        ReflectionTestUtils.invokeMethod(mgr, "checkLiepinLoginStatus", page);
        assertTrue(mgr.isLoggedIn("liepin"), "导航中探测失败应判 UNKNOWN 并保留已登录状态");
    }

    @Test
    void hiddenUserInfoDoesNotReportSignedInAndHiddenLoginNodeDoesNotMaskVisibleLogin() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.liepin.com/");
        when(page.locator(anyString())).thenReturn(empty);

        Locator hiddenUser = mock(Locator.class);
        when(hiddenUser.first()).thenReturn(hiddenUser);
        when(hiddenUser.count()).thenReturn(1);
        when(hiddenUser.isVisible(any())).thenReturn(false);
        when(page.locator("#header-quick-menu-user-info")).thenReturn(hiddenUser);
        mgr.setLiepinPageForTest(page);

        assertFalse(mgr.checkIfLiepinLoggedIn(), "隐藏的用户信息占位节点绝不能误判为已登录");

        // 第 1 个登录入口隐藏、第 2 个登录入口可见 -> 应判为未登录
        Locator hiddenLogin = mock(Locator.class);
        when(hiddenLogin.isVisible(any())).thenReturn(false);
        Locator visibleLogin = mock(Locator.class);
        when(visibleLogin.isVisible(any())).thenReturn(true);
        Locator dualLogin = mock(Locator.class);
        when(dualLogin.count()).thenReturn(2);
        when(dualLogin.first()).thenReturn(hiddenLogin);
        when(dualLogin.nth(1)).thenReturn(visibleLogin);
        when(page.locator(argThat(s -> s != null && s.contains("#header-quick-menu-login")))).thenReturn(dualLogin);
        Locator visibleUser = visibleLocator();
        when(page.locator("#header-quick-menu-user-info")).thenReturn(visibleUser);

        assertFalse(mgr.checkIfLiepinLoggedIn(), "存在可见登录按钮时即使前部有隐藏节点也应判未登录");

        // 第三方微信扫码页不属于猎聘业务域 -> 保持 UNKNOWN，不误报已登录
        when(page.url()).thenReturn("https://open.weixin.qq.com/connect/qrconnect?appid=wx123");
        when(page.locator(anyString())).thenReturn(empty);
        assertFalse(mgr.checkIfLiepinLoggedIn());
    }

    @Test
    void triggerLoginOnPassportOrOAuthOnlyBringsToFrontWithoutNavigatingOrRetogglingQr() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator qrToggle = visibleLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator(".switch-type-mask-img-box")).thenReturn(qrToggle);
        mgr.setLiepinPageForTest(page);

        // 已经在 passport.liepin.com（路径不含 /login） -> 仅置前，不重复导航也不重复点击切换键
        when(page.url()).thenReturn("https://passport.liepin.com/account/v1/eaccount");
        assertFalse(mgr.triggerLiepinLoginOnPage(page));
        verify(page, atLeastOnce()).bringToFront();
        verify(page, never()).navigate(anyString(), any());
        verify(qrToggle, never()).click(any());

        // 已经在第三方微信扫码页 -> 同样仅置前不拉回
        when(page.url()).thenReturn("https://open.weixin.qq.com/connect/qrconnect?appid=wx123");
        assertFalse(mgr.triggerLiepinLoginOnPage(page));
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void clearLiepinCookiesOnlyTargetsLiepinDomain() {
        PlaywrightManager pm = spy(new PlaywrightManager());
        doReturn(true).when(pm).isInitialized();
        doAnswer(inv -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        }).when(pm).runOnPlaywright(any());

        BrowserContext ctx = mock(BrowserContext.class);
        pm.setContextForTest(ctx);
        pm.logout("liepin");

        ArgumentCaptor<BrowserContext.ClearCookiesOptions> captor =
                ArgumentCaptor.forClass(BrowserContext.ClearCookiesOptions.class);
        verify(ctx).clearCookies(captor.capture());
        verify(ctx, never()).clearCookies();
        Pattern pattern = (Pattern) captor.getValue().domain;
        assertNotNull(pattern);
        assertTrue(pattern.matcher("liepin.com").find());
        assertTrue(pattern.matcher(".liepin.com").find());
        assertTrue(pattern.matcher("c.liepin.com").find());
        assertFalse(pattern.matcher("zhipin.com").find());
        assertFalse(pattern.matcher("51job.com").find());
        assertFalse(pattern.matcher("evilliepin.com").find());
    }
}
