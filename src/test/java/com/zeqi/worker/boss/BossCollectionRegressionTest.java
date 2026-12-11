package com.zeqi.worker.boss;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.utils.Bot;
import com.zeqi.worker.utils.PlaywrightUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static com.zeqi.worker.boss.Boss.CardScanAction.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BossCollectionRegressionTest {

    @Test
    void verificationPauseEscapesBothNavigationRetries() {
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.zhipin.com/web/user/safe/verify-slider");
        Boss boss = new Boss(null, null, null);
        boss.setPage(page);
        boss.setExecutionMode(Boss.ExecutionMode.MONITOR_SCAN);
        String url = "https://www.zhipin.com/web/geek/jobs";
        try (var sleep = mockStatic(PlaywrightUtil.class)) {
            var pause = assertThrows(RuntimeException.class,
                    () -> ReflectionTestUtils.invokeMethod(boss, "openJobListWithRetry", "test", url, ""));
            assertEquals("SecurityVerifyPausedException", pause.getClass().getSimpleName());
            verify(page).navigate(eq(url), any(Page.NavigateOptions.class));
            verify(page, never()).waitForSelector(anyString(), any(Page.WaitForSelectorOptions.class));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void apiExpiryDuringFooterReadStopsBeforeScrollingAndPreservesVerification(boolean onVerificationPage) {
        String jobsUrl = "https://www.zhipin.com/web/geek/jobs";
        String verifyUrl = "https://www.zhipin.com/web/user/safe/verify-slider";
        AtomicReference<String> currentUrl = new AtomicReference<>(jobsUrl);
        Page page = mock(Page.class);
        when(page.url()).thenAnswer(call -> currentUrl.get());

        List<Consumer<Response>> listeners = new ArrayList<>();
        doAnswer(call -> {
            listeners.add(call.getArgument(0));
            return null;
        }).when(page).onResponse(any());
        Response response = mock(Response.class);
        when(response.url()).thenReturn("https://www.zhipin.com/wapi/zpgeek/search/joblist.json");
        when(response.status()).thenReturn(200);
        when(response.text()).thenReturn("{\"code\":1,\"message\":\"请先登录\"}");

        Locator footer = mock(Locator.class);
        when(page.locator("div#footer, #footer")).thenReturn(footer);
        when(footer.count()).thenAnswer(call -> {
            listeners.forEach(listener -> listener.accept(response));
            if (onVerificationPage) currentUrl.set(verifyUrl);
            return 0;
        });

        Boss boss = new Boss(mock(BossService.class), null, null);
        boss.setPage(page);
        boss.setExecutionMode(Boss.ExecutionMode.MONITOR_SCAN);
        try (var sleep = mockStatic(PlaywrightUtil.class); var notifications = mockStatic(Bot.class)) {
            var stop = assertThrows(RuntimeException.class, () -> ReflectionTestUtils.invokeMethod(
                    boss, "scanJobListSession", "fixture", jobsUrl, "", "fixture",
                    "KEYWORD", "fixture", null, null, null));
            assertEquals(onVerificationPage ? "SecurityVerifyPausedException" : "LoginExpiredException",
                    stop.getClass().getSimpleName());
        }
        assertEquals(true, ReflectionTestUtils.getField(boss, "hitLoginExpired"));
        assertEquals(onVerificationPage, ReflectionTestUtils.getField(boss, "hitSecurityVerify"));
        verify(page, never()).evaluate(contains("window.scroll"));
        verify(page, times(2)).offResponse(any());
    }

    @Test
    void expectationSwitchRequiresBothActiveTabAndValidNewList() {
        String valid = """
                {"code":0,"zpData":{"jobList":[{"encryptJobId":"new","encryptBossId":"hr"}]}}
                """;
        assertFalse(switchTab("CLICK", valid, false, false));
        assertFalse(switchTab("ALREADY_ACTIVE", "{\"code\":0,\"zpData\":{\"jobList\":[{}]}}", false, false));
        assertFalse(switchTab("ALREADY_ACTIVE", valid, true, false));
        assertFalse(switchTab("ALREADY_ACTIVE", valid, false, true));
        assertTrue(switchTab("ALREADY_ACTIVE", valid, false, false));
    }

    @Test
    void deliveredJobsCanBeCheckedForReopeningOrConditionChangesInBothModes() {
        BossJobDataEntity delivered = new BossJobDataEntity();
        delivered.setDeliveryStatus("已投递");
        delivered.setSalary("20-30K");
        delivered.setJobDescription("existing JD");
        Boss.ListCardSnapshot changed = new Boss.ListCardSnapshot(
                "job", "hr", "title", "25-35K", null, null, null, null, null);
        for (Boss.ExecutionMode mode : Boss.ExecutionMode.values()) {
            delivered.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
            assertEquals(FETCH_DETAIL_REOPENED, action(mode, delivered, changed, 2, 1));
            delivered.setObservationStatus(BossService.OBS_ACTIVE);
            assertEquals(FETCH_DETAIL_CHANGED, action(mode, delivered, changed, 2, 1));
            assertEquals(LIST_ONLY_REFRESH, action(mode, delivered, null, 2, 1));
        }
    }

    @Test
    void loadedDetailUsesZeroClicksEvenWithExhaustedRunAndDailyBudgets() {
        Response response = mock(Response.class);
        Request request = mock(Request.class);
        when(response.url()).thenReturn("https://www.zhipin.com/wapi/zpgeek/job/detail.json");
        when(response.request()).thenReturn(request);
        when(request.method()).thenReturn("GET");
        when(response.status()).thenReturn(200);
        String detail = """
                {"code":0,"zpData":{"jobInfo":{"encryptId":"first","postDescription":"JD"}}}
                """;
        when(response.text()).thenReturn(detail);
        Map<String, String> cached = new HashMap<>();
        Boss.cacheEntryDetail(response, cached);
        assertEquals(detail, cached.get("first"));
        assertNull(cached.get("other"));
        for (Boss.ExecutionMode mode : Boss.ExecutionMode.values()) {
            assertEquals(FETCH_DETAIL_NEW, action(mode, null, null, 0, 0));
            assertEquals(DEFER_DETAIL, action(mode, null, null, 1, 2));
            assertEquals(FETCH_DETAIL_NEW, action(mode, null, null, 2, 2));
        }
    }

    @Test
    void detailBudgetReportsTheDailyShortfallAndResumesInTheOriginalMode() {
        var run = Boss.DetailBudgetCap.forDeferredAttempt(2, 148, 150);
        var daily = Boss.DetailBudgetCap.forDeferredAttempt(2, 149, 150);

        assertEquals(Boss.DetailBudgetCap.RUN, run);
        assertEquals(Boss.DetailBudgetCap.DAILY, daily);
        assertEquals(daily, run.merge(daily));
        assertEquals(daily, daily.merge(run));
        assertEquals("可再次用「增量快扫」续采", run.resumeHint(Boss.ExecutionMode.MONITOR_SCAN));
        assertEquals("可再次按原深度采集方式续采", run.resumeHint(Boss.ExecutionMode.FULL_DELIVERY));
        assertEquals("明日可用「增量快扫」续采", daily.resumeHint(Boss.ExecutionMode.MONITOR_SCAN));
        assertEquals("明日可按原深度采集方式续采", daily.resumeHint(Boss.ExecutionMode.FULL_DELIVERY));
    }

    private static Boss.CardScanAction action(Boss.ExecutionMode mode, BossJobDataEntity job,
                                              Boss.ListCardSnapshot snapshot, int budget, int clicks) {
        return Boss.decideCardScanAction(mode, job, snapshot, Set.of(), 0, budget, 0, budget,
                24, LocalDateTime.now(), false, clicks);
    }

    private static boolean switchTab(String stateAfterClick, String body, boolean clickFails, boolean oldResponse) {
        Page page = mock(Page.class);
        Locator tab = mock(Locator.class);
        when(page.locator("[data-zeqi-expect-target='1']")).thenReturn(tab);
        when(tab.first()).thenReturn(tab);
        when(page.evaluate(anyString(), anyList())).thenReturn("CLICK", stateAfterClick);
        Response response = mock(Response.class);
        Request request = mock(Request.class);
        String listUrl = "https://www.zhipin.com/wapi/zpgeek/pc/recommend/job/list.json";
        when(request.url()).thenReturn(listUrl);
        when(response.request()).thenReturn(request);
        when(response.url()).thenReturn(listUrl);
        AtomicReference<Consumer<Request>> onRequest = new AtomicReference<>();
        doAnswer(invocation -> {
            onRequest.set(invocation.getArgument(0));
            return null;
        }).when(page).onRequest(any());
        when(response.status()).thenReturn(200);
        when(response.text()).thenReturn(body);
        if (clickFails) doThrow(new IllegalStateException("click failed")).when(tab).click(any(Locator.ClickOptions.class));
        when(page.waitForResponse(ArgumentMatchers.<Predicate<Response>>any(), any(Page.WaitForResponseOptions.class), any(Runnable.class)))
                .thenAnswer(invocation -> {
                    invocation.<Runnable>getArgument(2).run();
                    if (!oldResponse) onRequest.get().accept(request);
                    return invocation.<Predicate<Response>>getArgument(0).test(response) ? response : null;
                });

        Boss boss = new Boss(null, null, null);
        boss.setPage(page);
        var binding = new PlatformExpectationBindingEntity();
        binding.setExpectId("e");
        binding.setPositionName("Engineer");
        Map<String, Map<String, Boss.ListCardSnapshot>> snapshots = new HashMap<>();
        snapshots.put("old", Map.of());
        Map<String, String> entryDetails = new HashMap<>(Map.of("old", "old detail"));
        boolean switched = Boolean.TRUE.equals(
                ReflectionTestUtils.invokeMethod(boss, "trySelectExpectationTab", binding, snapshots, entryDetails));
        verify(tab).click(any(Locator.ClickOptions.class));
        verify(page).offRequest(onRequest.get());
        verify(page).evaluate(contains("forEach(el => el.removeAttribute('data-zeqi-expect-target'))"));
        assertFalse(snapshots.containsKey("old"));
        assertTrue(entryDetails.isEmpty());
        assertEquals(switched, snapshots.containsKey("new"));
        return switched;
    }
}
