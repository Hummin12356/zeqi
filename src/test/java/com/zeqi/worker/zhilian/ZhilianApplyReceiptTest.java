package com.zeqi.worker.zhilian;

import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 智联三态投递回执与滚动停止竞态离线回归测试：
 * 1. 页面存在无关「收藏成功」提示时，不误判为已投递；
 * 2. 申请按钮变为「已申请」时，侧栏常驻「完善简历」提示不会反判失败；
 * 3. 弹窗明确提示「简历不完整，无法申请」时返回明确失败，绝不标记已投；
 * 4. 滚动定位按钮期间收到停止请求时，绝不继续执行 click()。
 */
class ZhilianApplyReceiptTest {

    private static Locator emptyLocator() {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(0);
        when(loc.isVisible()).thenReturn(false);
        return loc;
    }

    private static Locator visibleLocator(String text, String cssClass) {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.nth(0)).thenReturn(loc);
        when(loc.count()).thenReturn(1);
        when(loc.isVisible()).thenReturn(true);
        when(loc.textContent()).thenReturn(text);
        when(loc.getAttribute("class")).thenReturn(cssClass);
        return loc;
    }

    @Test
    void modernCardUsesPlatformIdAndRejectsDifferentDetailBeforeApply() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator expectedCard = visibleLocator("测试岗位", "job-card");
        Locator stalePanel = visibleLocator("另一岗位", "job-detail-panel");
        when(expectedCard.locator(anyString())).thenReturn(empty);
        when(expectedCard.getAttribute("data-position-number")).thenReturn("CC101J1");
        when(stalePanel.locator(anyString())).thenReturn(empty);
        when(stalePanel.getAttribute("data-job-id")).thenReturn("CC202J2");
        when(page.url()).thenReturn("https://www.zhaopin.com/jobs/?kw=Java");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator(argThat(s -> s != null && s.contains("data-position-number='CC101J1'"))))
                .thenReturn(expectedCard);
        when(page.locator(".job-detail-panel:visible")).thenReturn(stalePanel);
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(expectedCard.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);

        ZhilianJobDataEntity job = new ZhilianJobDataEntity();
        job.setId(3L);
        job.setJobId("CC101J1");
        job.setJobTitle("测试岗位");
        job.setCompanyName("合成企业");
        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        assertSame(expectedCard, worker.findModernCardForJob(job));
        assertFalse(worker.matchesModernDetail(stalePanel, job));
        ReflectionTestUtils.invokeMethod(worker, "tryDeliverOnModernSplitPane", job);
        verify(cardHandle).click(any(ElementHandle.ClickOptions.class));
        verify(cardHandle).dispose();
        verifyNoInteractions(svc);

        Locator summary = visibleLocator("测试岗位", "job-detail-summary");
        Locator detailsLink = visibleLocator("查看详情", "");
        when(stalePanel.locator(".job-detail-summary")).thenReturn(summary);
        when(summary.locator(anyString())).thenReturn(detailsLink);
        when(detailsLink.getAttribute("href")).thenReturn("/jobdetail/CC101J1.htm");
        assertFalse(worker.matchesModernDetail(stalePanel, job), "详情链接与面板岗位 ID 冲突时必须跳过");

        when(stalePanel.getAttribute("data-job-id")).thenReturn("CC101J1");
        assertTrue(worker.matchesModernDetail(stalePanel, job));
    }

    @Test
    void searchWithoutKeywordResubmitsAndRequiresChangedResultsOrMatchingUrl() {
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator input = visibleLocator("", "");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("input[placeholder*='职位']")).thenReturn(input);
        when(input.inputValue()).thenReturn("Java");
        var currentUrl = new AtomicReference<>("https://www.zhaopin.com/jobs/");
        when(page.url()).thenAnswer(inv -> currentUrl.get());
        ZhiLian worker = new ZhiLian(mock(ZhilianService.class));
        worker.setPage(page);

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            assertFalse(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(worker, "confirmSearchKeyword", "Java")));

            doAnswer(inv -> {
                currentUrl.set("https://www.zhaopin.com/jobs/?kw=Java");
                return null;
            }).when(input).press("Enter");
            assertTrue(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(worker, "confirmSearchKeyword", "Java")));
        }
        verify(input, times(2)).fill("Java");
        verify(input, times(2)).press("Enter");
    }

    @Test
    void unkeyedModernCandidatesUseLocationAndSearchOnlyReadsActualKeywordParameter() {
        var downtown = new ZhilianJobDataEntity();
        downtown.setJobTitle("测试岗位");
        downtown.setCompanyName("合成企业");
        downtown.setLocation("南宁·青秀区");
        var otherDistrict = new ZhilianJobDataEntity();
        otherDistrict.setJobTitle(downtown.getJobTitle());
        otherDistrict.setCompanyName(downtown.getCompanyName());
        otherDistrict.setLocation("南宁·良庆区");
        assertNotEquals(ZhiLian.modernDedupeKey(downtown), ZhiLian.modernDedupeKey(otherDistrict));
        assertEquals("Java 开发", ZhiLian.searchKeywordFromUrl(
                "https://www.zhaopin.com/jobs/?jl=0&kw=Java+%E5%BC%80%E5%8F%91"));
        assertEquals("Java 开发", ZhiLian.searchKeywordFromUrl(
                "https://www.zhaopin.com/jobs/?jl=773&kw=Java 开发&extra={\"a\":1}#list"));
        assertNull(ZhiLian.searchKeywordFromUrl("https://www.zhaopin.com/jobs/?from=%2Fjobs%2F%3Fkw%3DJava"));

        Page ciPage = mock(Page.class);
        when(ciPage.url()).thenReturn("https://www.zhaopin.com/jobs/?jl=773&kw=ai");
        ZhiLian ciWorker = new ZhiLian(mock(ZhilianService.class));
        ciWorker.setPage(ciPage);
        assertTrue(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(ciWorker, "confirmSearchKeyword", "AI")),
                "关键词 URL 大小写归一化不应误判跳过");
    }

    @Test
    void unrelatedFavoriteSuccessToastIsNotMisclassifiedAsApplied() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://jobs.zhaopin.com/CC123.htm");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 模拟存在普通 toast「收藏成功」（不包含「申请成功/投递成功」），且按钮仍为「申请职位」
        Locator favToast = visibleLocator("收藏成功", "zp-toast");
        when(page.locator(argThat(s -> s != null && s.contains("[class*='toast']") && !s.contains("申请成功"))))
                .thenReturn(favToast);
        Locator applyBtn = visibleLocator("申请职位", "summary-plane__action");

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        ZhiLian.ApplyOutcome outcome = worker.evaluateApplyOutcome(page, applyBtn, null, false, null, true);
        assertEquals(ZhiLian.ApplyState.UNCONFIRMED, outcome.state(),
                "无关的「收藏成功」提示绝不能误判为已投递，应返回待核对状态");
    }

    @Test
    void sidebarResumePromptDoesNotOverrideConfirmedAppliedButton() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://jobs.zhaopin.com/CC124.htm");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 申请按钮自身已切换为「已申请」（模拟文本型 Locator 失效 count=0，但稳定 ElementHandle 读到「已申请」）
        Locator staleBtnLocator = emptyLocator();
        ElementHandle appliedHandle = mock(ElementHandle.class);
        when(appliedHandle.textContent()).thenReturn("已申请");

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        ZhiLian.ApplyOutcome outcome = worker.evaluateApplyOutcome(page, staleBtnLocator, appliedHandle, false, null, true);
        assertEquals(ZhiLian.ApplyState.CONFIRMED_SUCCESS, outcome.state(),
                "申请按钮文案从「申请职位」变为「已申请」后，应通过稳定 DOM 句柄准确判为 CONFIRMED_SUCCESS");
    }

    @Test
    void modalIncompleteResumeErrorReturnsExplicitFailure() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://jobs.zhaopin.com/CC125.htm");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        Locator dialogErr = visibleLocator("简历不完整，无法申请该职位", "el-dialog");
        when(page.locator(argThat(s -> s != null && s.contains("[role='dialog']") && s.contains("a-job-apply-workflow"))))
                .thenReturn(dialogErr);
        Locator applyBtn = visibleLocator("申请职位", "summary-plane__action");

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        ZhiLian.ApplyOutcome outcome = worker.evaluateApplyOutcome(page, applyBtn, null, false, null, true);
        assertEquals(ZhiLian.ApplyState.EXPLICIT_FAILURE, outcome.state(),
                "弹窗明确提示「简历不完整，无法申请」必须判定为明确失败");
        assertTrue(outcome.message().contains("简历不完整"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyNewResumeAndGreetingReceiptConfirmsDelivery(boolean visibleBeforeClick) {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        ZhilianJobDataEntity job = applicationJob();
        Locator empty = emptyLocator();
        BrowserContext context = mock(BrowserContext.class);
        when(page.url()).thenReturn(job.getJobLink());
        when(page.locator(anyString())).thenReturn(empty);
        when(page.context()).thenReturn(context);

        AtomicBoolean receiptVisible = new AtomicBoolean(visibleBeforeClick);
        Locator receipt = mock(Locator.class);
        when(page.getByText(eq("已向对方发送简历和打招呼语"), any(Page.GetByTextOptions.class))).thenReturn(receipt);
        when(receipt.filter(any(Locator.FilterOptions.class))).thenReturn(receipt);
        when(receipt.count()).thenAnswer(inv -> receiptVisible.get() ? 1 : 0);

        Locator applyBtn = visibleLocator("申请职位", "summary-plane__action");
        when(page.locator("button.summary-plane__action")).thenReturn(applyBtn);
        doAnswer(inv -> {
            receiptVisible.set(true);
            return null;
        }).when(applyBtn).click(any(Locator.ClickOptions.class));

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult result = worker.deliverSingleJob(job);
            assertEquals(!visibleBeforeClick, result.success());
            assertEquals(visibleBeforeClick ? "待核对" : "已投递", result.deliveryStatus());
            assertFalse(result.alreadyApplied());
        }
        verify(applyBtn).click(any(Locator.ClickOptions.class));
        verify(svc).recordDeliverAttempt();
        verify(svc, times(visibleBeforeClick ? 0 : 1)).markDeliveredById(job.getId());
        verify(svc, never()).syncAlreadyDeliveredById(anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void confirmedHistoricalApplicationIsSkippedWithoutRecordingAnAttempt(boolean alreadySaved) {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        ZhilianJobDataEntity job = applicationJob();
        if (alreadySaved) {
            job.setDeliveryStatus("已投递");
            job.setJobLink(null);
        } else {
            Locator empty = emptyLocator();
            Locator applied = visibleLocator("已申请", "job-detail-summary__apply");
            when(page.url()).thenReturn(job.getJobLink());
            when(page.locator(anyString())).thenReturn(empty);
            when(page.locator(contains("button.job-detail-summary__apply:has-text('已申请')"))).thenReturn(applied);
        }

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult result = worker.deliverSingleJob(job);
            assertTrue(result.success());
            assertTrue(result.alreadyApplied());
            assertEquals("已投递", result.deliveryStatus());
        }
        if (alreadySaved) verifyNoInteractions(page);
        verify(svc, times(alreadySaved ? 0 : 1)).syncAlreadyDeliveredById(job.getId());
        verify(svc, never()).markDeliveredById(anyLong());
        verify(svc, never()).recordDeliverAttempt();
    }

    private static ZhilianJobDataEntity applicationJob() {
        ZhilianJobDataEntity job = new ZhilianJobDataEntity();
        job.setId(99L);
        job.setJobId("CC126");
        job.setJobTitle("Java开发");
        job.setCompanyName("测试科技");
        job.setJobLink("https://jobs.zhaopin.com/CC126.htm");
        job.setDeliveryStatus("未投递");
        return job;
    }

    @Test
    void stopFlagRaisedDuringScrollPreventsApplyClick() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        BrowserContext ctx = mock(BrowserContext.class);
        when(page.context()).thenReturn(ctx);
        when(page.url()).thenReturn("https://jobs.zhaopin.com/CC126.htm");

        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        AtomicBoolean stop = new AtomicBoolean(false);
        Locator applyBtn = visibleLocator("申请职位", "summary-plane__action");
        doAnswer(inv -> {
            // 模拟在 scrollIntoViewIfNeeded() 执行期间收到用户停止信号
            stop.set(true);
            return null;
        }).when(applyBtn).scrollIntoViewIfNeeded();
        when(page.locator("button.summary-plane__action")).thenReturn(applyBtn);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        worker.setShouldStopCallback(stop::get);

        ZhilianJobDataEntity job = applicationJob();

        ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
        assertFalse(res.success());
        verify(applyBtn, times(1)).scrollIntoViewIfNeeded();
        verify(applyBtn, never()).click(any());
        verify(applyBtn, never()).click();
        verify(svc, never()).markDeliveredById(anyLong());
    }
}
