package com.zeqi.worker.zhilian;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.JobUtils;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 智联招聘采集与投递执行器（Phase 5-B1 加固版）。
 * <p>
 * 默认采用安全纯采集模式（autoDeliver = false，不自动点击投递按钮）：
 * - 拦截搜索 JSON API + DOM 卡片双路提取，标签以 JSON 数组存储供 10 维评分直接消费；
 * - 接入观测生命周期与复扫异动记录；
 * - 支持增量快扫（MONITOR_SCAN）与全量采集（FULL_DELIVERY），对新岗及冷却期外缺 JD 老岗按预算轻量回补；
 * - 支持严格停止检查、安全验证前置检测与三态回执核验的单岗申请（deliverSingleJob）。
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class ZhiLian {

    public enum ExecutionMode {
        FULL_DELIVERY,
        MONITOR_SCAN
    }

    public record RunSummary(
            int scannedCount,
            int newJobCount,
            int qualifiedNewJobCount,
            int deliveredCount,
            int listRefreshedCount,
            int detailClickedCount,
            int changeDetectedCount,
            boolean hitSecurityVerify,
            boolean hitDailyLimit,
            boolean stoppedByUser,
            List<Long> newJobIds,
            Map<Long, List<Long>> newJobIdsByTrack,
            boolean hitLoginExpired
    ) {
        public RunSummary(
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                boolean stoppedByUser,
                List<Long> newJobIds,
                Map<Long, List<Long>> newJobIdsByTrack
        ) {
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, listRefreshedCount, detailClickedCount, changeDetectedCount, hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, newJobIdsByTrack, false);
        }

        public RunSummary(
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                boolean stoppedByUser,
                List<Long> newJobIds
        ) {
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, listRefreshedCount, detailClickedCount, changeDetectedCount, hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, Map.of(), false);
        }
    }

    public enum ApplyState {
        CONFIRMED_SUCCESS,
        EXPLICIT_FAILURE,
        UNCONFIRMED
    }

    public record ApplyOutcome(
            ApplyState state,
            String message,
            DeliveryBlock block
    ) {
        public ApplyOutcome(ApplyState state, String message) {
            this(state, message, DeliveryBlock.NONE);
        }
    }

    public record SingleDeliverResult(
            boolean success,
            String deliveryStatus,
            String message,
            DeliveryBlock block,
            boolean alreadyApplied
    ) {
        public SingleDeliverResult(boolean success, String deliveryStatus, String message) {
            this(success, deliveryStatus, message, DeliveryBlock.NONE);
        }

        public SingleDeliverResult(boolean success, String deliveryStatus, String message, DeliveryBlock block) {
            this(success, deliveryStatus, message, block, false);
        }
    }

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String HOME_URL = "https://www.zhaopin.com/sou/";
    private static final String JOBS_SPLIT_URL = "https://www.zhaopin.com/jobs/";
    private static final String RESUME_SENT_RECEIPT = "已向对方发送简历和打招呼语";
    private static final String MODERN_CARD_SELECTOR = ".job-list-panel > .job-card";
    private static final String MODERN_CARD_TITLE = ".job-card__title-clamp, .job-card__title-main";
    private static final String MODERN_CARD_COMPANY = "a.job-card__company-name, .job-card__company-name";
    private static final String MODERN_DETAIL_TITLE =
            ".job-detail-summary__title, .job-detail-summary__job-title, .job-detail-summary__job-name, "
                    + ".job-detail-summary__position-name, .job-detail-title, h1";
    private static final String MODERN_DETAIL_COMPANY =
            ".job-detail-summary__company, .job-detail-summary__company-name, .company-info__name, "
                    + ".company-info__company-name, a[href*='/company/']";
    private static final String[] MODERN_JOB_ID_ATTRIBUTES = {"data-job-id", "data-jobid", "data-position-number"};
    private static final String LEGACY_CARD_SELECTOR = "div.joblist-box__item";

    @Setter
    private Page page;

    @Setter
    private ZhilianConfig config;

    @Setter
    private ProgressCallback progressCallback;

    @Setter
    private Supplier<Boolean> shouldStopCallback;

    @Setter
    private Long activeTrackId;

    @Setter
    private String activeTrackName;

    @Setter
    private List<PlatformExpectationBindingEntity> activeExpectations = Collections.emptyList();

    private String activeSourceExpectId = null;
    private String activeSourceExpectLabel = null;

    private final ZhilianService zhilianService;

    private boolean isLimit = false;
    private boolean hitSecurityVerify = false;
    private boolean hitLoginExpired = false;
    private boolean stoppedByUser = false;
    private int scannedCount = 0;
    private int newJobCount = 0;
    private int deliveredCount = 0;
    private int listRefreshedCount = 0;
    private int detailClickedCount = 0;
    private ExecutionMode activeExecutionMode = ExecutionMode.FULL_DELIVERY;
    private int changeDetectedCount = 0;
    private boolean initialBaselineRun = false;
    private final List<Long> newJobIds = new ArrayList<>();
    private final Map<String, ZhilianJobDataEntity> interceptedJobsById = new ConcurrentHashMap<>();
    private final List<ZhilianJobDataEntity> keywordApiBatch = new CopyOnWriteArrayList<>();
    private volatile boolean keywordApiEndPage = false;
    private volatile int keywordApiTotalCount = -1;

    private record PageJob(
            int index,
            Long rowId,
            String jobId,
            String jobTitle,
            String companyName,
            String deliveryStatus,
            boolean skipAutoDeliver
    ) {}

    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    public void prepare() {
        log.info("智联招聘准备工作开始...");
        isLimit = false;
        hitSecurityVerify = false;
        hitLoginExpired = false;
        stoppedByUser = false;
        scannedCount = 0;
        newJobCount = 0;
        deliveredCount = 0;
        listRefreshedCount = 0;
        detailClickedCount = 0;
        changeDetectedCount = 0;
        newJobIds.clear();
        interceptedJobsById.clear();
        keywordApiBatch.clear();
        keywordApiEndPage = false;
        keywordApiTotalCount = -1;
        activeSourceExpectId = null;
        activeSourceExpectLabel = null;
        try {
            initialBaselineRun = zhilianService.countAllJobs() == 0;
            log.info("智联今日已投={}，投递尝试={}，详情尝试={}", zhilianService.countTodayDeliveredJobs(),
                    zhilianService.countTodayDeliverAttempts(), zhilianService.countTodayDetailFetches());
        } catch (Exception e) {
            log.debug("初始化智联当日统计失败: {}", e.getMessage());
        }
        log.info("智联招聘准备工作完成（autoDeliver={}）", isConfigAutoDeliverEnabled());
    }

    /** 兼容旧调用，返回投递数量 */
    public int execute() {
        return execute(ExecutionMode.FULL_DELIVERY, null).deliveredCount();
    }

    public RunSummary execute(ExecutionMode mode) {
        return execute(mode, null);
    }

    /**
     * 按指定模式执行智联采集/投递任务并返回完整运行汇总。
     *
     * @param requestedAutoDeliver 可选显式模式覆盖；当为 false 时即使库里开启了自动投递，也严格执行纯采集（双保险）
     */
    public RunSummary execute(ExecutionMode mode, Boolean requestedAutoDeliver) {
        ExecutionMode effectiveMode = mode != null ? mode : ExecutionMode.FULL_DELIVERY;
        this.activeExecutionMode = effectiveMode;
        boolean effectiveAutoDeliver = resolveEffectiveAutoDeliver(config, requestedAutoDeliver);
        String modeLabel = effectiveMode == ExecutionMode.MONITOR_SCAN
                ? "增量快扫"
                : (effectiveAutoDeliver ? "深度采集并投递" : "深度建库采集");

        log.info("智联招聘 {} 任务开始（configAutoDeliver={}, requested={}, effective={}）...",
                modeLabel, isConfigAutoDeliverEnabled(), requestedAutoDeliver, effectiveAutoDeliver);
        long startTime = System.currentTimeMillis();

        List<String> keywords = (config != null && config.getKeywords() != null)
                ? config.getKeywords().stream().filter(k -> k != null && !k.isBlank()).toList()
                : Collections.emptyList();
        List<PlatformExpectationBindingEntity> validExpectations = activeExpectations != null
                ? activeExpectations.stream()
                        .filter(e -> e != null && ((e.getPositionName() != null && !e.getPositionName().isBlank())
                                || (e.getExpectLabel() != null && !e.getExpectLabel().isBlank())))
                        .toList()
                : Collections.emptyList();
        boolean runExpectFeed = config != null && Boolean.TRUE.equals(config.getEnableExpectFeed()) && !validExpectations.isEmpty();
        boolean runKeywordSearch = config == null || !Boolean.FALSE.equals(config.getEnableKeywordSearch());
        boolean hasKeywordWork = runKeywordSearch && !keywords.isEmpty();

        if (!runExpectFeed && !hasKeywordWork) {
            sendProgress("未配置可用的平台自选期望或搜索关键词，请先在智联「平台配置」同步自选方向或填写关键词", null, null);
            return buildSummary();
        }

        Consumer<Response> responseListener = this::handleSearchApiResponse;
        if (page != null) {
            page.onResponse(responseListener);
        }

        try {
            // 通道 1（优先）：平台自选求职意向推荐流（共享预算与风控熔断）
            if (runExpectFeed) {
                int expIdx = 0;
                for (PlatformExpectationBindingEntity expect : validExpectations) {
                    expIdx++;
                    if (shouldStop()) {
                        stoppedByUser = true;
                        sendProgress("任务已手动停止", null, null);
                        break;
                    }
                    if (hitLoginExpired) {
                        sendProgress("检测到智联登录态已失效，已暂停任务，请重新登录后重试", null, null);
                        break;
                    }
                    if (hitSecurityVerify) {
                        sendProgress("检测到智联安全验证，已暂停任务保护账号", null, null);
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        sendProgress("今日自动投递已达上限，剩余自选方向转为安全停止", null, null);
                        break;
                    }
                    String queryTerm = expect.getPositionName() != null && !expect.getPositionName().isBlank()
                            ? expect.getPositionName().trim()
                            : expect.getExpectLabel().trim();
                    String expectLabel = expect.getExpectLabel() != null && !expect.getExpectLabel().isBlank()
                            ? expect.getExpectLabel().trim() : queryTerm;
                    sendProgress(String.format("正在%s平台自选方向 [%d/%d]：%s", modeLabel, expIdx, validExpectations.size(), expectLabel),
                            expIdx, validExpectations.size());
                    activeSourceExpectId = expect.getExpectId();
                    activeSourceExpectLabel = expectLabel;
                    try {
                        String cityCode = resolveExpectCityCode(expect);
                        String searchUrl = buildSearchUrl(cityCode, config.getSalary(), queryTerm);
                        collectByKeyword(queryTerm, searchUrl, effectiveMode, effectiveAutoDeliver);
                    } finally {
                        activeSourceExpectId = null;
                        activeSourceExpectLabel = null;
                    }
                }
            }

            // 通道 2（辅助）：关键词搜索
            if (hasKeywordWork && !stoppedByUser && !isBlocked() && !(effectiveAutoDeliver && isLimit)) {
                int kwIdx = 0;
                for (String keyword : keywords) {
                    kwIdx++;
                    if (shouldStop()) {
                        stoppedByUser = true;
                        sendProgress("任务已手动停止", null, null);
                        break;
                    }
                    if (hitLoginExpired) {
                        sendProgress("检测到智联登录态已失效，已暂停任务，请重新登录后重试", null, null);
                        break;
                    }
                    if (hitSecurityVerify) {
                        sendProgress("检测到智联安全验证，已暂停任务保护账号", null, null);
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        sendProgress("今日自动投递已达上限，剩余关键词转为安全停止", null, null);
                        break;
                    }

                    sendProgress(String.format("正在%s关键词 [%d/%d]：%s", modeLabel, kwIdx, keywords.size(), keyword),
                            kwIdx, keywords.size());
                    String searchUrl = buildSearchUrl(keyword);
                    collectByKeyword(keyword, searchUrl, effectiveMode, effectiveAutoDeliver);
                }
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format(
                    "智联招聘%s完成：扫描 %d 岗，新入库 %d 岗，刷新老岗 %d 岗，投递 %d 岗，用时 %s",
                    modeLabel, scannedCount, newJobCount, listRefreshedCount, deliveredCount, formatDuration(duration)
            );
            log.info(message);
            sendProgress(message, null, null);
        } catch (Exception e) {
            log.error("智联招聘任务执行异常", e);
            sendProgress(com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "智联招聘任务执行失败"), null, null);
        } finally {
            if (page != null) {
                try {
                    page.offResponse(responseListener);
                } catch (Exception ignored) {}
            }
        }

        return buildSummary();
    }

    private String resolveExpectCityCode(PlatformExpectationBindingEntity expect) {
        if (expect != null) {
            if (expect.getCityCode() != null && expect.getCityCode().matches("\\d+")) {
                return expect.getCityCode();
            }
            if (zhilianService != null && expect.getCityName() != null && !expect.getCityName().isBlank()) {
                String raw = expect.getCityName().trim();
                String code = zhilianService.getCodeByTypeAndName("city", raw);
                if ((code == null || code.isBlank()) && raw.endsWith("市") && raw.length() > 1) {
                    code = zhilianService.getCodeByTypeAndName("city", raw.substring(0, raw.length() - 1));
                }
                if (code != null && !code.isBlank()) return code.trim();
            }
        }
        return config.getCityCode() != null ? config.getCityCode() : "489";
    }

    private void applyActiveSourceFields(ZhilianJobDataEntity entity) {
        if (entity == null) return;
        entity.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        if (activeSourceExpectId != null && !activeSourceExpectId.isBlank()) {
            entity.setSourceExpectId(activeSourceExpectId);
        }
        if (activeSourceExpectLabel != null && !activeSourceExpectLabel.isBlank()) {
            entity.setSourceExpectLabel(activeSourceExpectLabel);
        }
    }


    /** 双保险：只有已保存配置允许且调用方未显式要求纯采集时，才允许自动投递 */
    public static boolean resolveEffectiveAutoDeliver(ZhilianConfig cfg, Boolean requestedAutoDeliver) {
        boolean saved = cfg != null && Boolean.TRUE.equals(cfg.getAutoDeliver());
        if (Boolean.FALSE.equals(requestedAutoDeliver)) {
            return false;
        }
        return saved;
    }

    /**
     * 对指定已入库智联岗位执行单条申请（带停止检查 + 温和三态回执核验，不盲判成功）。
     */
    public SingleDeliverResult deliverSingleJob(ZhilianJobDataEntity entity) {
        if (entity == null) {
            return new SingleDeliverResult(false, "未投递", "岗位记录不存在");
        }
        if (shouldStop()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已取消本次投递");
        }
        if ("已投递".equals(entity.getDeliveryStatus())) {
            return new SingleDeliverResult(true, "已投递", "该岗位已标记为已投递", DeliveryBlock.NONE, true);
        }
        String url = entity.getJobLink();
        if (url == null || url.isBlank()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "该岗位缺少智联详情链接，请先刷新采集或前往官网投递");
        }

        try {
            page.bringToFront();
            page.navigate(url, new Page.NavigateOptions()
                    .setTimeout(30_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            PlaywrightUtil.sleep(2);

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }
            DeliveryBlock block = findDeliveryBlock(page);
            if (block != DeliveryBlock.NONE) {
                return new SingleDeliverResult(false, "未投递", "检测到智联登录跳转或安全验证，请在浏览器核对后重试", block);
            }
            dismissOverlayGuides(page);

            // 顺手补抓一次详情 JD
            try {
                enrichDetailFromCurrentPage(page, entity.getId());
            } catch (Exception ignored) {}

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }

            // 1. 点击前仅检查目标申请按钮自身状态（绝不扫整页无关「收藏成功」等 toast），且仅同步已有状态不写入今天 delivered_at
            if (isAlreadyAppliedButtonVisible(page::locator)) {
                zhilianService.syncAlreadyDeliveredById(entity.getId());
                return new SingleDeliverResult(true, "已投递",
                        "智联页面申请按钮显示「已申请/已投递」，已同步为已投递", DeliveryBlock.NONE, true);
            }

            // 2. 查找申请按钮
            Locator applyBtn = findDetailApplyButton(page::locator);
            if (applyBtn == null) {
                return new SingleDeliverResult(false, "未投递", "未在智联详情页找到可点击的「申请职位」按钮（岗位可能已下线或页面结构变化），建议点原页手动投递");
            }

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }

            // 点击前绑定稳定 DOM 句柄，防止按钮文案从「申请职位」变为「已申请」后原文本定位器失效
            ElementHandle clickedHandle = safeElementHandle(applyBtn);

            AtomicBoolean popupSawSuccess = new AtomicBoolean(false);
            AtomicReference<ApplyOutcome> popupFailure = new AtomicReference<>();
            Consumer<Page> popupHandler = createApplyPopupHandler(popupSawSuccess, popupFailure);
            page.context().onPage(popupHandler);
            boolean receiptAbsentBeforeClick;
            try {
                applyBtn.scrollIntoViewIfNeeded();
                // 滚动定位后、点击前再次检查停止标志，彻底堵住滚动期间停止仍触发点击的竞态窗口
                if (shouldStop()) {
                    return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在滚动后取消点击申请");
                }
                block = findDeliveryBlock(page);
                if (block != DeliveryBlock.NONE) {
                    return new SingleDeliverResult(false, "未投递", "智联要求登录或安全验证，本次未投递", block);
                }
                receiptAbsentBeforeClick = resumeSentReceiptMatches(page, false);
                zhilianService.recordDeliverAttempt();
                if (shouldStop()) {
                    return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
                }
                applyBtn.click(new Locator.ClickOptions().setTimeout(10_000));
                PlaywrightUtil.sleep(2);
            } finally {
                try { page.context().offPage(popupHandler); } catch (Exception ignored) {}
            }

            // 3. 单岗与批量共用精确三态回执核验
            ApplyOutcome outcome = evaluateApplyOutcome(page, applyBtn, clickedHandle,
                    popupSawSuccess.get(), popupFailure.get(), receiptAbsentBeforeClick);
            if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                zhilianService.markDeliveredById(entity.getId());
                return new SingleDeliverResult(true, "已投递",
                        "已向智联岗位【" + safeStr(entity.getCompanyName()) + " - " + safeStr(entity.getJobTitle()) + "】提交申请");
            }
            if (outcome.state() == ApplyState.EXPLICIT_FAILURE) {
                return new SingleDeliverResult(false, "投递失败", outcome.message(), outcome.block());
            }
            return new SingleDeliverResult(false, "待核对", outcome.message());
        } catch (Exception e) {
            log.error("智联单岗投递失败 (id={}): {}", entity.getId(), e.getMessage());
            return new SingleDeliverResult(false, "投递失败",
                    com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "智联单岗申请失败"), findDeliveryBlock(page));
        }
    }

    private static boolean resumeSentReceiptMatches(Page page, boolean expectedVisible) {
        try {
            boolean visible = page.getByText(RESUME_SENT_RECEIPT, new Page.GetByTextOptions().setExact(true))
                    .filter(new Locator.FilterOptions().setVisible(true)).count() > 0;
            return visible == expectedVisible;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private Consumer<Page> createApplyPopupHandler(AtomicBoolean popupSawSuccess, AtomicReference<ApplyOutcome> popupFailure) {
        return (Page newPage) -> {
            try {
                if (newPage.opener() == page) {
                    PlaywrightUtil.sleep(1);
                    try {
                        DeliveryBlock block = findDeliveryBlock(newPage);
                        String popText = "";
                        try {
                            String bodyTxt = newPage.locator("body").textContent();
                            if (bodyTxt != null) popText = bodyTxt;
                        } catch (Exception ignored) {}
                        if (block != DeliveryBlock.NONE) {
                            recordBlock(block);
                            popupFailure.set(new ApplyOutcome(ApplyState.EXPLICIT_FAILURE,
                                    block.loginExpired() ? "智联弹出页要求重新登录" : "智联弹出页要求安全验证", block));
                        } else if (popText.contains("达到上限")) {
                            isLimit = true;
                            popupFailure.set(new ApplyOutcome(ApplyState.EXPLICIT_FAILURE,
                                    "智联今日投递次数已达上限", DeliveryBlock.LIMIT_REACHED));
                        } else if (popText.contains("完善简历") || popText.contains("简历不完整") || popText.contains("无法申请")) {
                            popupFailure.set(new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "智联弹出页提示简历不完整或无法申请"));
                        } else if (popText.contains("申请成功") || popText.contains("投递成功")) {
                            popupSawSuccess.set(true);
                        }
                    } catch (Exception ignored) {}
                    try { newPage.close(); } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        };
    }

    /**
     * 单岗与批量共用的精确三态回执判定：
     * 1. 先检查弹出页失败、登录/风控跳转、每日上限；
     * 2. 再检查本次申请按钮自身变为「已申请/已投递」或明确的投递成功回执弹窗（不扫无关「收藏成功」）；
     * 3. 再仅在弹窗/toast/错误容器中检查失败提示（绝不扫整页普通 div 避开侧栏常驻「完善简历」引导）；
     * 4. 其余归为 UNCONFIRMED，绝不盲判已投。
     */
    ApplyOutcome evaluateApplyOutcome(
            Page targetPage,
            Locator clickedBtn,
            ElementHandle clickedHandle,
            boolean popupSawSuccess,
            ApplyOutcome popupFailure,
            boolean receiptAbsentBeforeClick
    ) {
        if (popupFailure != null) {
            return popupFailure;
        }
        DeliveryBlock block = findDeliveryBlock(targetPage);
        if (block != DeliveryBlock.NONE) {
            recordBlock(block);
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE,
                    block.loginExpired() ? "智联登录态已失效，请重新登录后重试" : "点击申请后触发智联安全验证，未完成投递", block);
        }
        if (checkIsLimit()) {
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "智联今日投递次数已达上限", DeliveryBlock.LIMIT_REACHED);
        }

        // 先判目标按钮自身状态变化（支持稳定 DOM 句柄跨文案变化捕获）+ 明确的投递成功回执
        if (popupSawSuccess || (receiptAbsentBeforeClick && resumeSentReceiptMatches(targetPage, true))
                || hasScopedApplySuccessReceipt(targetPage, clickedBtn, clickedHandle)) {
            return new ApplyOutcome(ApplyState.CONFIRMED_SUCCESS, "已确认智联申请成功");
        }

        // 仅检查弹窗/toast/错误容器内的失败原因
        String explicitFailure = detectScopedApplyFailure(targetPage);
        if (explicitFailure != null) {
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, explicitFailure,
                    isLimit ? DeliveryBlock.LIMIT_REACHED : DeliveryBlock.NONE);
        }

        return new ApplyOutcome(
                ApplyState.UNCONFIRMED,
                "已点击智联申请按钮但未检测到「已申请 / 申请成功」回执，为防误判暂未标记已投；请前往智联原页确认（避免重复点击）"
        );
    }

    private boolean isAlreadyAppliedButtonVisible(Function<String, Locator> locator) {
        try {
            Locator appliedBtn = locator.apply(
                    "button.job-detail-summary__apply:has-text('已申请'), button.job-detail-summary__apply:has-text('已投递'), " +
                    ".job-detail-summary__apply--applied, " +
                    "button.summary-plane__action:has-text('已申请'), button.summary-plane__action:has-text('已投递'), " +
                    "a.a-job-apply-button:has-text('已申请'), a.a-job-apply-button:has-text('已投递'), " +
                    "button.collect-and-apply__btn:has-text('已申请'), button.collect-and-apply__btn:has-text('已投递'), " +
                    ".summary-plane__action--applied, " +
                    "button:text-is('已申请'), button:text-is('已投递')"
            ).first();
            return appliedBtn.count() > 0 && isVisibleSafe(appliedBtn);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean hasScopedApplySuccessReceipt(Page targetPage, Locator clickedBtn, ElementHandle clickedHandle) {
        try {
            // 1. 最可靠信号：通过稳定 DOM 句柄读取本次被点击按钮（即使文案从「申请职位」变为「已申请」句柄仍有效）
            if (clickedHandle != null) {
                try {
                    String txt = clickedHandle.textContent();
                    if (txt != null && (txt.contains("已申请") || txt.contains("已投递"))) {
                        return true;
                    }
                    String cls = clickedHandle.getAttribute("class");
                    if (cls != null && (cls.contains("--applied") || cls.contains("is-applied") || cls.contains("delivered"))) {
                        return true;
                    }
                } catch (Exception ignored) {}
            }
            // 2. 兼容原 Locator 检查
            if (clickedBtn != null && clickedBtn.count() > 0) {
                String txt = clickedBtn.textContent();
                if (txt != null && (txt.contains("已申请") || txt.contains("已投递"))) {
                    return true;
                }
                String cls = clickedBtn.getAttribute("class");
                if (cls != null && (cls.contains("--applied") || cls.contains("is-applied") || cls.contains("delivered"))) {
                    return true;
                }
            }
            // 3. 详情页申请按钮状态类或明确「申请成功 / 投递成功」回执弹窗（绝不匹配泛「成功」避免「收藏成功」误判）
            Locator receipt = targetPage.locator(
                    ".summary-plane__action--applied, " +
                    "button.summary-plane__action:has-text('已申请'), button.summary-plane__action:has-text('已投递'), " +
                    "a.a-job-apply-button:has-text('已申请'), a.a-job-apply-button:has-text('已投递'), " +
                    "div.deliver-dialog:has-text('申请成功'), div.deliver-dialog:has-text('投递成功'), " +
                    "[role='dialog']:has-text('申请成功'), [role='dialog']:has-text('投递成功'), " +
                    "[class*='dialog']:has-text('申请成功'), [class*='dialog']:has-text('投递成功'), " +
                    "[class*='toast']:has-text('申请成功'), [class*='toast']:has-text('投递成功'), " +
                    "[class*='message']:has-text('申请成功'), [class*='message']:has-text('投递成功')"
            ).first();
            return receipt.count() > 0 && isVisibleSafe(receipt);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static ElementHandle safeElementHandle(Locator loc) {
        if (loc == null) return null;
        try {
            return loc.elementHandle(new Locator.ElementHandleOptions().setTimeout(1500));
        } catch (Exception ignored) {
            return null;
        }
    }

    private String detectScopedApplyFailure(Page targetPage) {
        try {
            // 严格限定在弹窗 / toast / message / 申请工作流容器中检测失败提示，绝不扫描整页普通 div（避开侧栏常驻「完善简历」提示）
            String containerSel = "[role='dialog'], [role='alert'], [class*='modal'], [class*='dialog'], " +
                    "[class*='toast'], [class*='message'], [class*='notice'], div.a-job-apply-workflow";
            Locator containers = targetPage.locator(containerSel);
            int n = Math.min(containers.count(), 20);
            for (int i = 0; i < n; i++) {
                Locator el = containers.nth(i);
                if (!isVisibleSafe(el)) continue;
                String txt = el.textContent();
                if (txt == null || txt.isBlank()) continue;
                String compact = txt.trim().replaceAll("\\s+", " ");
                if (compact.contains("达到上限")) {
                    isLimit = true;
                    return "智联今日投递次数已达上限";
                }
                if (compact.contains("简历不完整") || compact.contains("完善简历") || compact.contains("无法申请")
                        || compact.contains("该职位已下线") || compact.contains("停止招聘")
                        || compact.contains("暂无法申请") || compact.contains("投递失败") || compact.contains("申请失败")) {
                    return "智联提示未能完成申请：" + (compact.length() > 60 ? compact.substring(0, 60) : compact);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void collectByKeyword(String keyword, String searchUrl, ExecutionMode mode, boolean effectiveAutoDeliver) {
        int maxScanForKeyword = mode == ExecutionMode.MONITOR_SCAN
                ? Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorScan(),
                        config.getMonitorMaxScan() != null ? config.getMonitorMaxScan() : ZhilianConfig.DEFAULT_MONITOR_MAX_SCAN))
                : Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullScan(),
                        config.getFullMaxScan() != null ? config.getFullMaxScan() : ZhilianConfig.DEFAULT_FULL_MAX_SCAN));
        int baseMaxPages = mode == ExecutionMode.MONITOR_SCAN ? 5 : 20;
        int maxPages = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                ? Math.max(baseMaxPages, Math.min(500, (maxScanForKeyword + 19) / 20 + 2))
                : baseMaxPages;
        int scannedForKeyword = 0;

        keywordApiBatch.clear();
        keywordApiEndPage = false;
        keywordApiTotalCount = -1;

        try {
            log.info("开始采集智联关键词: {} (mode={}, maxScan={}, autoDeliver={}, url={})",
                    keyword, mode, maxScanForKeyword, effectiveAutoDeliver, searchUrl);
            page.navigate(searchUrl, new Page.NavigateOptions()
                    .setTimeout(30_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            PlaywrightUtil.sleep(2);

            if (checkAndRecordBlock(page)) {
                log.warn("智联导航搜索页命中{}: {}", hitLoginExpired ? "登录失效" : "安全验证", safeUrl(page));
                return;
            }

            // 清理智联新版首次访问遮罩（im-message-entry-guide__mask），避免拦截点击/滚动
            dismissOverlayGuides(page);

            boolean keywordConfirmed = confirmSearchKeyword(keyword);
            if (checkAndRecordBlock(page)) {
                log.warn("智联关键词搜索命中{}", hitLoginExpired ? "登录失效" : "安全验证");
                return;
            }
            if (!keywordConfirmed) {
                log.warn("未确认智联页面已搜索关键词【{}】，跳过本词", keyword);
                sendProgress("智联未确认已搜索「" + keyword + "」，已跳过", null, null);
                return;
            }
            boolean landedOnModernSplit = safeUrl(page).contains("/jobs/");

            // 等待新版左右分栏卡片（.job-list-panel > .job-card）或旧版卡片（div.joblist-box__item）或空结果态
            String layoutKind = waitForSearchLayoutOrEmpty(12_000);
            if (checkAndRecordBlock(page)) {
                log.warn("智联等待岗位列表期间命中{}: {}", hitLoginExpired ? "登录失效" : "安全验证", safeUrl(page));
                return;
            }
            if ("EMPTY".equals(layoutKind)) {
                log.info("智联关键词【{}】暂无匹配在招岗位", keyword);
                sendProgress("关键词「" + keyword + "」当前无在招岗位", null, null);
                return;
            }
            if ("TIMEOUT".equals(layoutKind)) {
                log.warn("等待智联岗位列表超时（url={}），跳过关键词: {}", safeUrl(page), keyword);
                sendProgress("关键词「" + keyword + "」无岗位列表或加载超时", null, null);
                return;
            }

            if ("MODERN".equals(layoutKind) || landedOnModernSplit) {
                if (isGuestMaskedSearchPage(page)) {
                    hitLoginExpired = true;
                    log.warn("检测到智联搜索页处于未登录脱敏态（薪资隐藏为 **-** 或出现登录门禁），暂停采集以防写入脱敏脏数据");
                    sendProgress("检测到智联登录态已失效，请重新扫码登录后再采集", null, null);
                    return;
                }
                collectModernSplitKeyword(keyword, mode, maxScanForKeyword, effectiveAutoDeliver);
                return;
            }

            // 兼容旧版 /sou/ 翻页布局
            int pageNum = 1;
            while (pageNum <= maxPages && scannedForKeyword < maxScanForKeyword) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                if (isBlocked()) {
                    return;
                }

                sendProgress(String.format("正在采集「%s」第 %d 页（已扫 %d 岗）", keyword, pageNum, scannedCount),
                        pageNum, maxPages);

                int remainingBudget = maxScanForKeyword == Integer.MAX_VALUE
                        ? Integer.MAX_VALUE
                        : Math.max(0, maxScanForKeyword - scannedForKeyword);
                int processed = collectCurrentPage(keyword, remainingBudget, effectiveAutoDeliver);
                if (processed < 0 || isBlocked() || stoppedByUser) {
                    break;
                }
                scannedForKeyword += processed;
                if (scannedForKeyword >= maxScanForKeyword) {
                    log.info("关键词【{}】已达本轮上限 {} 岗，结束翻页", keyword, maxScanForKeyword);
                    break;
                }

                PlaywrightUtil.sleep(2);
                if (checkAndRecordBlock(page)) {
                    break;
                }
                if (isNextDisabled()) {
                    log.info("关键词【{}】已到末页，结束翻页", keyword);
                    break;
                }

                Locator nextBtn = page.locator("a.soupager__btn:has-text(\"下一页\")");
                if (nextBtn.count() > 0) {
                    try { nextBtn.first().scrollIntoViewIfNeeded(); } catch (Exception ignored) {}
                    nextBtn.first().click();
                    PlaywrightUtil.sleep(2);
                    // 翻页后先检测是否被弹到登录/风控验证页，避免白等卡片超时漏记风控状态
                    if (checkAndRecordBlock(page)) {
                        log.warn("智联翻页后命中{}: {}", hitLoginExpired ? "登录失效" : "安全验证", safeUrl(page));
                        break;
                    }
                    pageNum++;
                } else {
                    break;
                }
            }
        } catch (Exception e) {
            log.error("采集智联关键词【{}】出现异常", keyword, e);
        }
    }

    static String searchKeywordFromUrl(String url) {
        if (url == null || url.isBlank()) return null;
        int qIdx = url.indexOf('?');
        if (qIdx < 0 || qIdx + 1 >= url.length()) return null;
        int hashIdx = url.indexOf('#', qIdx + 1);
        String query = hashIdx >= 0 ? url.substring(qIdx + 1, hashIdx) : url.substring(qIdx + 1);
        if (query.isEmpty()) return null;
        for (String param : query.split("&")) {
            if (param.startsWith("kw=")) {
                String rawVal = param.substring(3);
                try {
                    return URLDecoder.decode(rawVal, StandardCharsets.UTF_8).trim();
                } catch (IllegalArgumentException ignored) {
                    return rawVal.trim();
                }
            }
        }
        return null;
    }

    private boolean confirmSearchKeyword(String keyword) {
        String expected = keyword.trim();
        if (expected.equalsIgnoreCase(searchKeywordFromUrl(safeUrl(page)))) return true;
        Locator input = findKeywordInput();
        if (input == null) return false;
        String previousCard = firstSearchCardText();
        try {
            input.fill(expected);
            keywordApiBatch.clear();
            keywordApiEndPage = false;
            keywordApiTotalCount = -1;
            input.press("Enter");
            PlaywrightUtil.sleep(2);
            String actual = searchKeywordFromUrl(safeUrl(page));
            if (actual != null) return expected.equalsIgnoreCase(actual);
            Locator currentInput = findKeywordInput();
            String currentCard = firstSearchCardText();
            return currentInput != null && expected.equalsIgnoreCase(currentInput.inputValue().trim())
                    && !currentCard.isBlank() && !currentCard.equals(previousCard);
        } catch (Exception e) {
            log.debug("智联搜索框提交失败: {}", e.getMessage());
            return false;
        }
    }

    private String firstSearchCardText() {
        try {
            Locator card = page.locator(MODERN_CARD_SELECTOR + ", " + LEGACY_CARD_SELECTOR).first();
            return card.count() > 0 ? safeStr(card.textContent(new Locator.TextContentOptions().setTimeout(500))).trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    /**
     * 采集智联 2026 新版左右分栏搜索页（/jobs/）：
     * - 第 1 页优先提取 SSR 注入的 window.__INITIAL_STATE__.positionList（天然内嵌完整 jobDetailData，零点击拿全 JD 与经纬度）；
     * - 后续页通过窗口平滑滚动触发 POST /c/i/search/positions 拦截流式增量入库；
     * - 仅对少数缺失内嵌 JD 的记录按预算轻量回补详情页。
     */
    private void collectModernSplitKeyword(
            String keyword,
            ExecutionMode mode,
            int maxScanForKeyword,
            boolean effectiveAutoDeliver
    ) {
        int baseScrollRounds = mode == ExecutionMode.MONITOR_SCAN ? 5 : 25;
        int maxScrollRounds = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                ? Math.max(baseScrollRounds, Math.min(500, (maxScanForKeyword + 14) / 15 + 3))
                : baseScrollRounds;
        int cooldownHours = config.getMonitorDetailCooldownHours() != null
                ? config.getMonitorDetailCooldownHours() : ZhilianConfig.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
        LocalDateTime cooldownCutoff = LocalDateTime.now().minusHours(Math.max(1, cooldownHours));

        // 1. 提取第 1 页 SSR 完整岗位列表（内嵌 jobDetailData）
        List<ZhilianJobDataEntity> ssrBatch = extractSsrPositionList(page);
        if (!ssrBatch.isEmpty()) {
            log.info("智联新版搜索页 SSR 提取到 {} 条岗位元数据（关键词={}）", ssrBatch.size(), keyword);
            for (ZhilianJobDataEntity item : ssrBatch) {
                if (item.getJobId() != null && !item.getJobId().isBlank()) {
                    interceptedJobsById.put(item.getJobId(), item);
                }
            }
        }

        Set<String> processedKeys = new LinkedHashSet<>();
        List<ZhilianJobDataEntity> detailCandidates = new ArrayList<>();
        int scannedForKeyword = 0;
        int scrollRound = 0;
        int noGrowthStreak = 0;
        int domSupplementFrom = -1;

        while (scannedForKeyword < maxScanForKeyword) {
            if (shouldStop()) {
                stoppedByUser = true;
                return;
            }
            if (isBlocked() || checkAndRecordBlock(page)) {
                return;
            }

            // 汇总当前可用候选（SSR 首屏 + 滚动拦截的 search/positions；若两者都为空则兜底读 DOM .job-card）
            List<ZhilianJobDataEntity> pool = new ArrayList<>();
            if (!ssrBatch.isEmpty()) {
                pool.addAll(ssrBatch);
            }
            if (!keywordApiBatch.isEmpty()) {
                pool.addAll(keywordApiBatch);
            }
            if (pool.isEmpty()) {
                pool.addAll(extractModernCardEntitiesFromDom(page, 0));
            } else if (domSupplementFrom >= 0) {
                pool.addAll(extractModernCardEntitiesFromDom(page, domSupplementFrom));
            }
            domSupplementFrom = -1;

            int newlyProcessedInPass = 0;
            for (int idx = 0; idx < pool.size() && scannedForKeyword < maxScanForKeyword; idx++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                ZhilianJobDataEntity entity = pool.get(idx);
                if (entity == null) continue;
                String dedupeKey = modernDedupeKey(entity);
                if (dedupeKey.isBlank() || !processedKeys.add(dedupeKey)) {
                    continue;
                }

                if (entity.getJobId() != null) {
                    ZhilianJobDataEntity apiInfo = interceptedJobsById.get(entity.getJobId());
                    if (apiInfo != null && apiInfo != entity) {
                        mergeEnrichedFields(entity, apiInfo);
                    }
                }
                if (activeTrackId != null && activeTrackId > 0) {
                    entity.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                            entity.getTrackIdsJson(), activeTrackId));
                }
                applyActiveSourceFields(entity);

                ZhilianService.UpsertObservationResult res =
                        zhilianService.upsertObservedJob(entity, keyword, initialBaselineRun);
                if (res == null || res.entity() == null) continue;

                scannedCount++;
                scannedForKeyword++;
                newlyProcessedInPass++;

                ZhilianJobDataEntity saved = res.entity();
                boolean ignoredOrClosed = Integer.valueOf(1).equals(saved.getUserIgnored())
                        || Integer.valueOf(1).equals(saved.getUserArchived())
                        || "CLOSED_CONFIRMED".equalsIgnoreCase(saved.getObservationStatus());

                if (res.isNew()) {
                    newJobCount++;
                    if (saved.getId() != null) {
                        newJobIds.add(saved.getId());
                    }
                } else {
                    listRefreshedCount++;
                    if (res.salaryChanged()) {
                        changeDetectedCount++;
                    }
                }

                // 仅当内嵌 jobDetailData 未提供 JD 时才加入独立详情页回补队列
                boolean missingJd = isBlank(saved.getJobDescription()) && !isBlank(saved.getJobLink());
                boolean eligibleForDetail = missingJd && !ignoredOrClosed
                        && (res.isNew() || saved.getLastDetailFetchedAt() == null || saved.getLastDetailFetchedAt().isBefore(cooldownCutoff));
                if (eligibleForDetail) {
                    detailCandidates.add(saved);
                }

                // 仅当双保险明确允许自动投递时，才在右侧详情面板执行投递
                if (effectiveAutoDeliver && !ignoredOrClosed && !"已投递".equals(saved.getDeliveryStatus()) && !isLimit) {
                    tryDeliverOnModernSplitPane(saved);
                    if (isBlocked() || stoppedByUser || isLimit) {
                        return;
                    }
                }
            }

            sendProgress(String.format("正在采集「%s」第 %d 批（本词 %d/%d，总扫 %d 岗）",
                    keyword, scrollRound + 1, scannedForKeyword,
                    maxScanForKeyword == Integer.MAX_VALUE ? Math.max(scannedForKeyword, pool.size()) : maxScanForKeyword,
                    scannedCount),
                    scrollRound + 1, Math.max(1, maxScrollRounds));

            if (scannedForKeyword >= maxScanForKeyword) {
                log.info("智联关键词【{}】已达本轮上限 {} 岗，结束滚动", keyword, maxScanForKeyword);
                break;
            }
            if (keywordApiEndPage) {
                log.info("智联关键词【{}】已到达末页（isEndPage=1），共扫 {} 岗", keyword, scannedForKeyword);
                break;
            }
            if (scrollRound >= maxScrollRounds) {
                log.info("智联关键词【{}】已达最大滚动轮次 {}，结束本词采集", keyword, maxScrollRounds);
                break;
            }

            // 触发下一批无限滚动加载
            int prevApiSize = keywordApiBatch.size();
            int prevCardCount = safeLocatorCount(page, MODERN_CARD_SELECTOR);
            dismissOverlayGuides(page);
            try {
                page.evaluate("() => window.scrollTo(0, document.documentElement.scrollHeight)");
            } catch (Exception ignored) {}

            boolean grew = false;
            for (int w = 0; w < 9; w++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                PlaywrightUtil.sleepMs(500);
                if (keywordApiBatch.size() > prevApiSize
                        || safeLocatorCount(page, MODERN_CARD_SELECTOR) > prevCardCount
                        || keywordApiEndPage) {
                    grew = true;
                    break;
                }
            }
            scrollRound++;
            if (keywordApiBatch.size() == prevApiSize && safeLocatorCount(page, MODERN_CARD_SELECTOR) > prevCardCount) {
                domSupplementFrom = prevCardCount;
            }

            if (checkAndRecordBlock(page)) {
                log.warn("智联滚动加载期间触发{}: {}", hitLoginExpired ? "登录态失效" : "安全验证", safeUrl(page));
                return;
            }
            if (isGuestMaskedSearchPage(page)) {
                hitLoginExpired = true;
                log.warn("智联滚动加载期间进入未登录脱敏态: {}", safeUrl(page));
                return;
            }
            if (!grew && newlyProcessedInPass == 0) {
                noGrowthStreak++;
                if (noGrowthStreak >= 2) {
                    log.info("智联关键词【{}】连续 {} 轮滚动无新增岗位，判定已加载完毕（本词共扫 {} 岗）",
                            keyword, noGrowthStreak, scannedForKeyword);
                    break;
                }
            } else {
                noGrowthStreak = 0;
            }
        }

        // 仅回补少数缺失内嵌 JD 的记录
        if (!detailCandidates.isEmpty() && !isBlocked() && !stoppedByUser) {
            fetchDetailsWithinBudget(detailCandidates);
        }
    }

    private void tryDeliverOnModernSplitPane(ZhilianJobDataEntity saved) {
        if (saved == null || page == null) return;
        int dailyCap = config.getDailyDeliverLimit() != null
                ? config.getDailyDeliverLimit()
                : ZhilianConfig.DEFAULT_DAILY_DELIVER_LIMIT;
        ElementHandle cardHandle = null;
        ElementHandle clickedHandle = null;
        try {
            dismissOverlayGuides(page);
            Locator card = findModernCardForJob(saved);
            cardHandle = card != null ? safeElementHandle(card) : null;
            if (cardHandle == null) return;
            cardHandle.scrollIntoViewIfNeeded(new ElementHandle.ScrollIntoViewIfNeededOptions().setTimeout(8_000));
            if (shouldStop()) { stoppedByUser = true; return; }
            cardHandle.click(new ElementHandle.ClickOptions().setTimeout(8_000));
            PlaywrightUtil.sleep(1);

            if (shouldStop()) { stoppedByUser = true; return; }
            if (checkAndRecordBlock(page)) { return; }
            Locator panel = page.locator(".job-detail-panel:visible");
            if (panel.count() != 1 || !matchesModernDetail(panel, saved)) return;
            if (isAlreadyAppliedButtonVisible(panel::locator)) {
                if (saved.getId() != null) zhilianService.syncAlreadyDeliveredById(saved.getId());
                return;
            }
            Locator applyBtn = findDetailApplyButton(panel::locator);
            if (applyBtn == null) return;

            clickedHandle = safeElementHandle(applyBtn);
            if (clickedHandle == null) return;
            AtomicBoolean popupSawSuccess = new AtomicBoolean(false);
            AtomicReference<ApplyOutcome> popupFailure = new AtomicReference<>();
            Consumer<Page> closer = createApplyPopupHandler(popupSawSuccess, popupFailure);
            page.context().onPage(closer);
            boolean receiptAbsentBeforeClick;
            try {
                clickedHandle.scrollIntoViewIfNeeded(new ElementHandle.ScrollIntoViewIfNeededOptions().setTimeout(8_000));
                if (shouldStop()) { stoppedByUser = true; return; }
                if (!matchesModernDetail(panel, saved)) return;
                receiptAbsentBeforeClick = resumeSentReceiptMatches(page, false);
                if (!zhilianService.reserveDeliverAttempt(dailyCap)) {
                    isLimit = true;
                    log.info("智联自动投递尝试已达今日自定义上限 {}", dailyCap);
                    return;
                }
                if (shouldStop()) { stoppedByUser = true; return; }
                clickedHandle.click(new ElementHandle.ClickOptions().setTimeout(10_000));
                PlaywrightUtil.sleep(1);
            } finally {
                try { page.context().offPage(closer); } catch (Exception ignored) {}
            }

            ApplyOutcome outcome = evaluateApplyOutcome(page, applyBtn, clickedHandle,
                    popupSawSuccess.get(), popupFailure.get(), receiptAbsentBeforeClick);
            if (isBlocked() || isLimit || !matchesModernDetail(panel, saved)) return;
            if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                if (saved.getId() != null) zhilianService.markDeliveredById(saved.getId());
                else if (!isBlank(saved.getJobId())) zhilianService.markDeliveredByJobId(saved.getJobId());
                deliveredCount++;
            } else {
                log.info("智联新版分栏自动投递未确认成功（state={}，跳过标记已投）：{} - {}，原因：{}",
                        outcome.state(), saved.getCompanyName(), saved.getJobTitle(), outcome.message());
            }
        } catch (Exception e) {
            log.warn("智联新版分栏自动投递点击失败，跳过岗位 {}: {}", saved.getJobTitle(), e.getMessage());
        } finally {
            if (clickedHandle != null) {
                try { clickedHandle.dispose(); } catch (Exception ignored) {}
            }
            if (cardHandle != null) {
                try { cardHandle.dispose(); } catch (Exception ignored) {}
            }
        }
    }

    Locator findModernCardForJob(ZhilianJobDataEntity saved) {
        String expectedId = safeStr(saved.getJobId()).trim();
        if (expectedId.matches("[A-Za-z0-9_-]+")) {
            List<String> selectors = new ArrayList<>();
            for (String attr : MODERN_JOB_ID_ATTRIBUTES) {
                selectors.add(MODERN_CARD_SELECTOR + "[" + attr + "='" + expectedId + "']:visible");
            }
            selectors.add(MODERN_CARD_SELECTOR + ":visible:has(a[href*='/" + expectedId + ".htm'])");
            Locator keyed = page.locator(String.join(", ", selectors)).first();
            if (keyed.count() > 0) {
                ModernJobIdentity identity = readModernJobIdentity(keyed, keyed);
                return expectedId.equalsIgnoreCase(identity.id()) ? keyed : null;
            }
        }

        Locator matched = findUniqueModernCardByText(saved);
        if (matched == null || !isVisibleSafe(matched)) return null;
        ModernJobIdentity identity = readModernJobIdentity(matched, matched);
        return !identity.conflicting() && identity.id() == null ? matched : null;
    }

    private Locator findUniqueModernCardByText(ZhilianJobDataEntity saved) {
        if (isBlank(saved.getJobTitle()) || isBlank(saved.getCompanyName())) return null;
        Locator cards = page.locator(MODERN_CARD_SELECTOR);
        Locator matched = null;
        for (int i = 0, count = cards.count(); i < count; i++) {
            Locator card = cards.nth(i);
            if (!matchesModernJobText(card, saved, MODERN_CARD_TITLE, MODERN_CARD_COMPANY)) continue;
            if (matched != null) return null;
            matched = card;
        }
        return matched;
    }

    boolean matchesModernDetail(Locator panel, ZhilianJobDataEntity saved) {
        if (panel.count() != 1 || "true".equalsIgnoreCase(panel.getAttribute("aria-busy"))) return false;
        String expectedId = safeStr(saved.getJobId()).trim();
        Locator summary = panel.locator(".job-detail-summary").first();
        Locator details = summary.count() > 0 ? summary : panel;
        ModernJobIdentity identity = readModernJobIdentity(panel, details);
        if (identity.conflicting()) return false;
        if (identity.id() != null && !expectedId.isEmpty()) return expectedId.equalsIgnoreCase(identity.id());
        return matchesModernJobText(panel, saved, MODERN_DETAIL_TITLE, MODERN_DETAIL_COMPANY)
                && findUniqueModernCardByText(saved) != null;
    }

    private boolean matchesModernJobText(Locator parent, ZhilianJobDataEntity job, String titleSelector, String companySelector) {
        return !isBlank(job.getJobTitle()) && !isBlank(job.getCompanyName())
                && job.getJobTitle().trim().equals(safeGetText(parent, titleSelector).trim())
                && job.getCompanyName().trim().equals(safeGetText(parent, companySelector).trim());
    }

    private record ModernJobIdentity(String id, String link, boolean conflicting) {}

    private ModernJobIdentity readModernJobIdentity(Locator container, Locator details) {
        String id = null;
        String link = null;
        for (Locator source : container == details ? List.of(container) : List.of(container, details)) {
            for (String attr : MODERN_JOB_ID_ATTRIBUTES) {
                String candidate = safeStr(source.getAttribute(attr)).trim();
                if (!candidate.matches("[A-Za-z0-9_-]+")) continue;
                if (id != null && !id.equalsIgnoreCase(candidate)) return new ModernJobIdentity(null, null, true);
                id = candidate;
            }
        }
        Locator links = details.locator("a[href*='/jobdetail/'], a[href*='jobs.zhaopin.com/']");
        for (int i = 0, count = links.count(); i < count; i++) {
            String href = links.nth(i).getAttribute("href");
            if (isBlank(href)) continue;
            try {
                URI uri = URI.create(JOBS_SPLIT_URL).resolve(href);
                String host = safeStr(uri.getHost()).toLowerCase(Locale.ROOT);
                if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) continue;
                if (!(host.equals("zhaopin.com") || host.endsWith(".zhaopin.com"))) continue;
                String linkedId = extractJobIdFromLinkStatic(uri.getPath());
                if (linkedId == null || !linkedId.matches("[A-Za-z0-9_-]+")) continue;
                if (id != null && !id.equalsIgnoreCase(linkedId)) return new ModernJobIdentity(null, null, true);
                id = linkedId;
                if (link == null) link = uri.toString();
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (link == null && id != null) {
            link = "https://www.zhaopin.com/jobdetail/" + id + ".htm";
        }
        return new ModernJobIdentity(id, link, false);
    }

    private String waitForSearchLayoutOrEmpty(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(2_000L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (shouldStop()) {
                stoppedByUser = true;
                return "EMPTY";
            }
            if (isSecurityOrLoginPage(page)) {
                return "TIMEOUT";
            }
            if (safeLocatorCount(page, MODERN_CARD_SELECTOR) > 0) {
                return "MODERN";
            }
            if (safeLocatorCount(page, LEGACY_CARD_SELECTOR) > 0) {
                return "LEGACY";
            }
            // 检查新版 SSR 状态是否明确返回空列表
            try {
                Object state = page.evaluate("""
                    () => {
                      const st = window.__INITIAL_STATE__;
                      if (st && Array.isArray(st.positionList)) {
                        if (st.positionList.length > 0) return 'SSR_HAS_ITEMS';
                        if (st.loadingStatus === 'loaded' || st.loadingStatus === 'empty' || st.listEmptyReason) return 'SSR_EMPTY';
                      }
                      const body = document.body?.innerText || '';
                      if (body.includes('暂未找到符合你要求的职位') || body.includes('换个关键词试试')) return 'DOM_EMPTY';
                      return '';
                    }
                """);
                String s = state != null ? String.valueOf(state) : "";
                if ("SSR_HAS_ITEMS".equals(s)) return "MODERN";
                if ("SSR_EMPTY".equals(s) || "DOM_EMPTY".equals(s)) return "EMPTY";
            } catch (Exception ignored) {}
            PlaywrightUtil.sleepMs(400);
        }
        return "TIMEOUT";
    }

    private List<ZhilianJobDataEntity> extractSsrPositionList(Page targetPage) {
        if (targetPage == null) return Collections.emptyList();
        try {
            Object raw = targetPage.evaluate("""
                () => {
                  try {
                    const st = window.__INITIAL_STATE__;
                    if (!st || !Array.isArray(st.positionList) || st.positionList.length === 0) return '';
                    return JSON.stringify({
                      data: {
                        list: st.positionList,
                        count: st.positionCount || st.positionList.length,
                        isEndPage: st.hasMore === false ? 1 : 0
                      }
                    });
                  } catch (e) {
                    return '';
                  }
                }
            """);
            String json = raw != null ? String.valueOf(raw) : "";
            if (json.isBlank()) return Collections.emptyList();
            JsonNode root = OBJECT_MAPPER.readTree(json);
            JsonNode data = root.path("data");
            if (data.path("isEndPage").asInt(0) == 1) {
                keywordApiEndPage = true;
            }
            if (data.path("count").isNumber()) {
                keywordApiTotalCount = data.path("count").asInt(-1);
            }
            return new ArrayList<>(parseSearchApiJson(json).values());
        } catch (Exception e) {
            log.debug("读取智联 SSR __INITIAL_STATE__ 失败: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    static String modernDedupeKey(ZhilianJobDataEntity entity) {
        if (!isBlank(entity.getJobId())) return entity.getJobId().trim();
        return safeStr(entity.getCompanyName()).trim() + "|" + safeStr(entity.getJobTitle()).trim()
                + "|" + safeStr(entity.getLocation()).trim();
    }

    private List<ZhilianJobDataEntity> extractModernCardEntitiesFromDom(Page targetPage, int startIndex) {
        List<ZhilianJobDataEntity> out = new ArrayList<>();
        if (targetPage == null) return out;
        try {
            Locator cards = targetPage.locator(MODERN_CARD_SELECTOR);
            int n = cards.count();
            for (int i = startIndex; i < n; i++) {
                Locator card = cards.nth(i);
                String title = safeGetText(card, MODERN_CARD_TITLE).trim();
                if (title.isEmpty()) continue;
                String salary = safeGetText(card, ".job-card__salary").trim();
                String location = safeGetText(card, ".job-card__location").trim().replaceAll("\\s+", "·");
                String companyName = safeGetText(card, MODERN_CARD_COMPANY).trim();
                List<String> tags = collectTexts(card, ".job-card__skill-tags .job-card__skill-tag");
                String degree = null;
                String experience = null;
                List<String> skillLabels = new ArrayList<>();
                for (String t : tags) {
                    if (degree == null && (t.contains("学历") || t.contains("本科") || t.contains("大专")
                            || t.contains("硕士") || t.contains("博士") || t.contains("高中") || t.contains("中专"))) {
                        degree = t;
                    } else if (experience == null && (t.contains("经验") || t.contains("年") || t.contains("应届") || t.contains("在校"))) {
                        experience = t;
                    } else {
                        skillLabels.add(t);
                    }
                }
                ZhilianJobDataEntity entity = new ZhilianJobDataEntity();
                ModernJobIdentity identity = readModernJobIdentity(card, card);
                if (identity.conflicting()) continue;
                entity.setJobId(identity.id());
                entity.setJobLink(identity.link());
                entity.setJobTitle(title);
                entity.setSalary(salary);
                entity.setLocation(location);
                entity.setBusinessDistrict(extractDistrictFromLocation(location));
                entity.setCompanyName(companyName);
                entity.setDegree(degree);
                entity.setExperience(experience);
                String labelsJson = toJsonArray(skillLabels);
                if (!isBlank(labelsJson)) entity.setJobLabels(labelsJson);
                entity.setDeliveryStatus("未投递");
                out.add(entity);
            }
        } catch (Exception e) {
            log.debug("DOM 兜底提取智联新版卡片失败: {}", e.getMessage());
        }
        return out;
    }

    private void dismissOverlayGuides(Page targetPage) {
        if (targetPage == null) return;
        try {
            targetPage.evaluate("""
                () => {
                  document.querySelectorAll('.im-message-entry-guide, .im-message-entry-guide__mask').forEach(el => {
                    try { el.remove(); } catch (e) {}
                  });
                }
            """);
        } catch (Exception ignored) {}
    }

    private boolean isGuestMaskedSearchPage(Page targetPage) {
        if (targetPage == null) return false;
        try {
            Object res = targetPage.evaluate("""
                () => {
                  if (document.querySelector('.job-list-login-gate__card, .job-detail-login-gate')) return true;
                  const allMasked = (values) => {
                    const salaries = values.filter(s => typeof s === 'string' && s.trim());
                    return salaries.length > 0 && salaries.every(s => s.includes('**') || s.includes('登录'));
                  };
                  const cardSalaries = [...document.querySelectorAll('.job-card__salary')].slice(0, 5).map(e => e.textContent);
                  const ssr = window.__INITIAL_STATE__?.positionList;
                  const ssrSalaries = Array.isArray(ssr) ? ssr.slice(0, 5).map(item => [
                    item?.salary60, item?.salaryReal, item?.salary,
                    item?.jobDetailData?.position?.base?.salary,
                    item?.jobDetailData?.position?.base?.salaryReal,
                  ].find(s => typeof s === 'string' && s.trim())) : [];
                  return allMasked(cardSalaries) || allMasked(ssrSalaries);
                }
            """);
            return Boolean.TRUE.equals(res);
        } catch (Exception ignored) {
            return false;
        }
    }

    private int safeLocatorCount(Page targetPage, String selector) {
        try {
            return targetPage != null ? targetPage.locator(selector).count() : 0;
        } catch (Exception ignored) {
            return 0;
        }
    }

    /**
     * 采集当前页岗位；仅在双保险确认开启自动投递且未触发风控时，才在每日限额内触发投递。
     */
    private int collectCurrentPage(String keyword, int remainingBudget, boolean effectiveAutoDeliver) {
        try {
            // 先检测风控/登录页，再等待卡片渲染
            if (checkAndRecordBlock(page)) {
                return -1;
            }
            try {
                page.waitForSelector("div.joblist-box__item",
                        new Page.WaitForSelectorOptions().setTimeout(12_000));
            } catch (Exception waitEx) {
                checkAndRecordBlock(page);
                throw waitEx;
            }

            if (checkAndRecordBlock(page)) {
                return -1;
            }

            Locator cards = page.locator("div.joblist-box__item");
            int count = cards.count();
            int limitCount = Math.min(count, remainingBudget);
            log.info("智联当前页检测到 {} 岗，本轮处理 {} 岗", count, limitCount);

            int cooldownHours = config.getMonitorDetailCooldownHours() != null
                    ? config.getMonitorDetailCooldownHours() : ZhilianConfig.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
            LocalDateTime cooldownCutoff = LocalDateTime.now().minusHours(Math.max(1, cooldownHours));

            List<PageJob> pageJobs = new ArrayList<>();
            List<ZhilianJobDataEntity> detailCandidates = new ArrayList<>();

            for (int i = 0; i < limitCount; i++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return -1;
                }

                Locator card = cards.nth(i);
                ZhilianJobDataEntity entity = extractCardEntity(card);
                if (entity == null) continue;

                if (entity.getJobId() != null) {
                    ZhilianJobDataEntity apiInfo = interceptedJobsById.get(entity.getJobId());
                    if (apiInfo != null) {
                        mergeEnrichedFields(entity, apiInfo);
                    }
                }

                if (activeTrackId != null && activeTrackId > 0) {
                    entity.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                            entity.getTrackIdsJson(), activeTrackId));
                }
                applyActiveSourceFields(entity);
                ZhilianService.UpsertObservationResult res =
                        zhilianService.upsertObservedJob(entity, keyword, initialBaselineRun);
                if (res == null || res.entity() == null) continue;

                scannedCount++;
                ZhilianJobDataEntity saved = res.entity();
                boolean ignoredOrClosed = Integer.valueOf(1).equals(saved.getUserIgnored())
                        || Integer.valueOf(1).equals(saved.getUserArchived())
                        || "CLOSED_CONFIRMED".equalsIgnoreCase(saved.getObservationStatus());

                if (res.isNew()) {
                    newJobCount++;
                    if (saved.getId() != null) {
                        newJobIds.add(saved.getId());
                    }
                } else {
                    listRefreshedCount++;
                    if (res.salaryChanged()) {
                        changeDetectedCount++;
                    }
                }

                // 新岗以及冷却期外仍缺 JD 的活跃老岗，在预算内统一轻量回补详情
                boolean missingJd = isBlank(saved.getJobDescription()) && !isBlank(saved.getJobLink());
                boolean eligibleForDetail = missingJd && !ignoredOrClosed
                        && (res.isNew() || saved.getLastDetailFetchedAt() == null || saved.getLastDetailFetchedAt().isBefore(cooldownCutoff));
                if (eligibleForDetail) {
                    detailCandidates.add(saved);
                }

                pageJobs.add(new PageJob(
                        i,
                        saved.getId(),
                        saved.getJobId(),
                        saved.getJobTitle(),
                        saved.getCompanyName(),
                        saved.getDeliveryStatus(),
                        ignoredOrClosed
                ));
            }

            // 低风控受控详情补抓（在独立临时标签页执行）
            fetchDetailsWithinBudget(detailCandidates);

            // 若详情补抓期间触发安全验证、登录失效或手动停止，绝不进入当页自动投递
            if (isBlocked() || stoppedByUser) {
                return -1;
            }

            // 仅当双保险确认开启「自动投递」时，才执行列表投递（跳过已投 / 已忽略 / 已归档 / 已停招）
            if (effectiveAutoDeliver) {
                int dailyCap = config.getDailyDeliverLimit() != null
                        ? config.getDailyDeliverLimit()
                        : ZhilianConfig.DEFAULT_DAILY_DELIVER_LIMIT;

                for (PageJob pj : pageJobs) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    if (isBlocked() || checkAndRecordBlock(page)) {
                        return -1;
                    }
                    if ("已投递".equals(pj.deliveryStatus()) || pj.skipAutoDeliver()) {
                        continue;
                    }

                    Locator card = page.locator("div.joblist-box__item").nth(pj.index());
                    Locator applyBtn = card.locator("button.collect-and-apply__btn").first();
                    if (applyBtn.count() == 0) {
                        continue;
                    }
                    try {
                        ElementHandle clickedHandle = safeElementHandle(applyBtn);
                        AtomicBoolean popupSawSuccess = new AtomicBoolean(false);
                        AtomicReference<ApplyOutcome> popupFailure = new AtomicReference<>();
                        Consumer<Page> closer = createApplyPopupHandler(popupSawSuccess, popupFailure);
                        page.context().onPage(closer);
                        boolean receiptAbsentBeforeClick;
                        try {
                            applyBtn.scrollIntoViewIfNeeded();
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            receiptAbsentBeforeClick = resumeSentReceiptMatches(page, false);
                            if (!zhilianService.reserveDeliverAttempt(dailyCap)) {
                                isLimit = true;
                                log.info("智联自动投递尝试已达今日自定义上限 {}", dailyCap);
                                return -1;
                            }
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            applyBtn.click();
                            PlaywrightUtil.sleep(1);
                        } finally {
                            try { page.context().offPage(closer); } catch (Exception ignored) {}
                        }

                        // 与单岗共用同一三态回执判定：仅在明确确认成功时写入已投并进入漏斗
                        ApplyOutcome outcome = evaluateApplyOutcome(page, applyBtn, clickedHandle,
                                popupSawSuccess.get(), popupFailure.get(), receiptAbsentBeforeClick);
                        if (isBlocked() || isLimit) {
                            return -1;
                        }
                        if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                            if (pj.rowId() != null) {
                                zhilianService.markDeliveredById(pj.rowId());
                            } else if (pj.jobId() != null && !pj.jobId().isEmpty()) {
                                zhilianService.markDeliveredByJobId(pj.jobId());
                            }
                            deliveredCount++;
                        } else {
                            log.info("智联批量投递未确认成功（state={}，跳过标记已投）：{} - {}，原因：{}",
                                    outcome.state(), pj.companyName(), pj.jobTitle(), outcome.message());
                        }
                    } catch (Exception clickEx) {
                        log.warn("智联自动投递点击失败，跳过岗位 {}: {}", pj.jobTitle(), clickEx.getMessage());
                    }
                }
            }

            return limitCount;
        } catch (Exception e) {
            log.error("采集智联当前页失败", e);
            return -1;
        }
    }

    private void fetchDetailsWithinBudget(List<ZhilianJobDataEntity> candidates) {
        if (candidates == null || candidates.isEmpty() || page == null) return;
        int dailyCap = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config.getMonitorDailyDetailLimit(), true);
        int rawRoundCap = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? (config.getMonitorDetailClickLimit() != null ? config.getMonitorDetailClickLimit() : ZhilianConfig.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT)
                : (config.getFullDetailClickLimit() != null ? config.getFullDetailClickLimit() : ZhilianConfig.DEFAULT_FULL_DETAIL_CLICK_LIMIT);
        int maxAllowedRound = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorDetailClickLimit()
                : com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullDetailClickLimit();
        int roundCap = Math.max(0, Math.min(rawRoundCap, Math.min(maxAllowedRound, dailyCap)));
        if (roundCap <= 0 || dailyCap <= 0) return;

        for (ZhilianJobDataEntity job : candidates) {
            if (shouldStop() || isBlocked()) break;
            if (detailClickedCount >= roundCap) break;
            if (job.getId() == null || job.getJobLink() == null || job.getJobLink().isBlank()) continue;

            if (!zhilianService.reserveDetailAttempt(dailyCap)) break;
            detailClickedCount++;
            boolean updated = false;
            Page detailPage = null;
            try {
                detailPage = page.context().newPage();
                detailPage.navigate(job.getJobLink(), new Page.NavigateOptions()
                        .setTimeout(20_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                PlaywrightUtil.sleep(2);

                if (checkAndRecordBlock(detailPage)) {
                    log.warn("智联详情页触发{}，停止本轮详情补抓与自动投递", hitLoginExpired ? "登录失效" : "安全验证");
                    break;
                }

                updated = enrichDetailFromCurrentPage(detailPage, job.getId());
            } catch (Exception e) {
                log.debug("补抓智联岗位详情失败 (id={}): {}", job.getId(), e.getMessage());
            } finally {
                if (!updated && !isBlocked()) {
                    try { zhilianService.touchDetailAttempted(job.getId()); } catch (Exception ignored) {}
                }
                if (detailPage != null) {
                    try { detailPage.close(); } catch (Exception ignored) {}
                }
            }
        }
    }

    private boolean enrichDetailFromCurrentPage(Page targetPage, Long rowId) {
        if (targetPage == null || rowId == null) return false;
        ZhilianDetailDraft stateDraft = extractDetailInitialState(targetPage);

        String jd = firstNonBlankText(targetPage,
                ".describtion-card__detail-content",
                ".job-detail-panel .job-detail-desc__content",
                "div.describtion__detail-content",
                "div.job-detail__content",
                "div.pos-ul",
                "div[class*='describtion']");
        if (isBlank(jd) && stateDraft != null) jd = stateDraft.jobDescription();
        String addr = firstNonBlankText(targetPage,
                ".address-info__bubble",
                ".address-info__content",
                "span.job-address__content-text",
                "div.job-address__content",
                "p.work-addres");
        if (isBlank(addr) && stateDraft != null) addr = stateDraft.companyAddress();
        String intro = firstNonBlankText(targetPage,
                ".company-info__intro",
                "div.company__description",
                "div.company-desc",
                "div[class*='company__intro']");
        if (isBlank(intro) && stateDraft != null) intro = stateDraft.introduce();
        String hrName = firstNonBlankText(targetPage,
                ".publisher-seo__name",
                ".job-detail-publisher__name",
                "h3.manager__detail-name",
                "div.manager__detail-name",
                "span.manager-name");
        String hrTitle = firstNonBlankText(targetPage,
                ".publisher-seo__job-title",
                ".job-detail-publisher__job-title",
                "div.manager__detail-info",
                "span.manager-title");
        LinkedHashSet<String> mergedLabels = new LinkedHashSet<>(collectPageTexts(targetPage,
                ".describtion-card__skills-item, div.describtion__skills-item, span.describtion__skills-item, div.highlights__content-item"));
        if (stateDraft != null && stateDraft.labels() != null) {
            mergedLabels.addAll(stateDraft.labels());
        }
        String labelsJson = toJsonArray(new ArrayList<>(mergedLabels));
        String financingStage = stateDraft != null ? stateDraft.financingStage() : null;
        String industry = stateDraft != null ? stateDraft.industry() : null;
        String companyScale = stateDraft != null ? stateDraft.companyScale() : null;

        if (isBlank(jd) && isBlank(addr) && isBlank(intro) && isBlank(hrName) && isBlank(hrTitle)
                && isBlank(labelsJson) && isBlank(financingStage) && isBlank(industry) && isBlank(companyScale)) {
            return false;
        }
        zhilianService.updateDetailFields(rowId, jd, addr, intro, hrName, hrTitle, labelsJson, financingStage, industry, companyScale);
        return true;
    }

    public record ZhilianDetailDraft(
            String jobDescription,
            String companyAddress,
            String introduce,
            String financingStage,
            String companyScale,
            String industry,
            List<String> labels
    ) {}

    private static final Pattern ZHILIAN_INITIAL_STATE_PATTERN = Pattern.compile(
            "__INITIAL_STATE__\\s*=\\s*(\\{.*?\\})\\s*;?\\s*</script>",
            Pattern.DOTALL
    );

    /**
     * 纯静态解析智联详情页 HTML 或 __INITIAL_STATE__ JSON（提取 detailedPosition 职位分类/福利标签与 detailedCompany 融资阶段）。
     */
    public static ZhilianDetailDraft parseDetailInitialState(String htmlOrJson) {
        if (isBlank(htmlOrJson)) return null;
        String json = htmlOrJson.trim();
        if (!json.startsWith("{")) {
            Matcher m = ZHILIAN_INITIAL_STATE_PATTERN.matcher(htmlOrJson);
            if (!m.find()) return null;
            json = m.group(1);
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json);
            JsonNode jobDetail = root.has("jobDetail") ? root.path("jobDetail") : root;
            JsonNode dp = jobDetail.path("detailedPosition");
            JsonNode dc = jobDetail.path("detailedCompany");
            if (!dp.isObject() && !dc.isObject()) return null;

            String jd = firstText(dp, "description");
            String addr = firstText(dp, "workAddress", "address");
            String intro = firstText(dc, "companyDescription");
            String financing = firstText(dc, "financingStageName", "property", "propertyName");
            String scale = firstText(dc, "companySize");
            String industry = firstText(dc, "industryNameLevel");

            LinkedHashSet<String> labels = new LinkedHashSet<>();
            collectStringArray(dp.path("welfareTags"), labels);
            collectStringArray(dp.path("labels"), labels);
            String workType = firstText(dp, "workType");
            if (!isBlank(workType) && !workType.contains("全职")) labels.add(workType.trim());
            for (String cat : new String[]{ firstText(dp, "subJobTypeLevelName"), firstText(dp, "jobTypeLevelName") }) {
                if (!isBlank(cat) && cat.trim().length() <= 20) labels.add(cat.trim());
            }
            return new ZhilianDetailDraft(jd, addr, intro, financing, scale, industry, new ArrayList<>(labels));
        } catch (Exception e) {
            log.debug("解析智联详情 __INITIAL_STATE__ 失败: {}", e.getMessage());
            return null;
        }
    }

    private ZhilianDetailDraft extractDetailInitialState(Page targetPage) {
        if (targetPage == null) return null;
        try {
            Object raw = targetPage.evaluate("""
                () => {
                  const jd = window.__INITIAL_STATE__?.jobDetail;
                  if (!jd) return '';
                  return JSON.stringify({ detailedPosition: jd.detailedPosition || {}, detailedCompany: jd.detailedCompany || {} });
                }
                """);
            if (raw instanceof String s && !s.isBlank()) {
                return parseDetailInitialState(s);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private ZhilianJobDataEntity extractCardEntity(Locator card) {
        String jobTitle = safeGetText(card, "a.jobinfo__name").trim();
        String jobLink = null;
        try {
            jobLink = card.locator("a.jobinfo__name").first().getAttribute("href");
        } catch (Exception ignored) {}
        if (jobLink != null && jobLink.startsWith("//")) {
            jobLink = "https:" + jobLink;
        }
        String jobId = extractJobIdFromLink(jobLink);
        if (isBlank(jobId) && isBlank(jobTitle)) {
            return null;
        }

        String salary = safeGetText(card, "p.jobinfo__salary").trim();
        String location = safeGetText(card, "div.jobinfo__other-info div.jobinfo__other-info-item > span").trim();
        if (location.isEmpty()) {
            location = safeGetText(card, "div.jobinfo__other-info-item:nth-child(1)").trim();
        }
        String experience = safeGetText(card, "div.jobinfo__other-info-item:nth-child(2)").trim();
        String degree = safeGetText(card, "div.jobinfo__other-info-item:nth-child(3)").trim();
        String companyName = safeGetText(card, "a.companyinfo__name, div.companyinfo__name").trim();

        List<String> companyTags = collectTexts(card, "div.companyinfo__tag > div, div.companyinfo__tag > span");
        String financingStage = null;
        String companyScale = null;
        String industry = null;
        for (String tag : companyTags) {
            if (tag.contains("人") || tag.matches(".*\\d+.*人.*")) {
                if (companyScale == null) companyScale = tag;
            } else if (tag.contains("上市") || tag.contains("国企") || tag.contains("民营") || tag.contains("外商")
                    || tag.contains("股份") || tag.contains("合资") || tag.contains("融资") || tag.contains("轮")) {
                if (financingStage == null) financingStage = tag;
            } else if (industry == null) {
                industry = tag;
            }
        }
        List<String> jobLabelList = collectTexts(card, "div.jobinfo__tag > div, div.jobinfo__tag > span");
        String jobLabelsJson = toJsonArray(jobLabelList);
        String hrText = safeGetText(card, "div.companyinfo__staff, div.jobinfo__hr").trim();

        ZhilianJobDataEntity entity = new ZhilianJobDataEntity();
        entity.setJobId(jobId);
        entity.setJobTitle(jobTitle);
        entity.setJobLink(jobLink);
        entity.setSalary(salary);
        entity.setLocation(location);
        entity.setExperience(experience);
        entity.setDegree(degree);
        entity.setCompanyName(companyName);
        entity.setIndustry(industry);
        entity.setCompanyScale(companyScale);
        entity.setFinancingStage(financingStage);
        if (!isBlank(jobLabelsJson)) entity.setJobLabels(jobLabelsJson);
        if (!hrText.isEmpty()) entity.setHrName(hrText);
        entity.setBusinessDistrict(extractDistrictFromLocation(location));
        entity.setDeliveryStatus("未投递");
        return entity;
    }

    private void handleSearchApiResponse(Response response) {
        if (response == null) return;
        try {
            String url = response.url();
            if (url == null) return;
            String lower = url.toLowerCase(Locale.ROOT);
            if (!lower.contains("zhaopin.com")) return;
            if (!lower.contains("search/positions") && !lower.contains("search") && !lower.contains("position")) return;
            if (response.status() != 200) return;

            String contentType = response.headers().getOrDefault("content-type", "");
            if (!contentType.toLowerCase(Locale.ROOT).contains("json")) return;

            String body = response.text();
            Map<String, ZhilianJobDataEntity> parsed = parseSearchApiJson(body);
            if (!parsed.isEmpty()) {
                interceptedJobsById.putAll(parsed);
                if (lower.contains("search/positions") || lower.contains("search")) {
                    keywordApiBatch.addAll(parsed.values());
                    try {
                        JsonNode root = OBJECT_MAPPER.readTree(body);
                        JsonNode data = root.path("data");
                        if (data.path("isEndPage").asInt(0) == 1) {
                            keywordApiEndPage = true;
                        }
                        if (data.path("count").isNumber()) {
                            keywordApiTotalCount = data.path("count").asInt(-1);
                        }
                    } catch (Exception ignored) {}
                }
                log.debug("拦截到智联搜索 JSON：解析 {} 条岗位元数据（isEndPage={}）", parsed.size(), keywordApiEndPage);
            }
        } catch (Exception e) {
            log.debug("忽略非目标智联响应: {}", e.getMessage());
        }
    }

    /**
     * 解析智联搜索接口（含 2026 新版 /c/i/search/positions 与 SSR __INITIAL_STATE__.positionList）返回的 JSON 岗位列表，
     * 提取内嵌完整 jobDetailData（JD、工作地址、原生经纬度、福利与作息标签、HR 活跃度、历史已投态），供 10 维评分直接消费。
     */
    public static Map<String, ZhilianJobDataEntity> parseSearchApiJson(String json) {
        Map<String, ZhilianJobDataEntity> out = new LinkedHashMap<>();
        if (json == null || json.isBlank()) return out;
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json);
            JsonNode data = root.path("data");
            JsonNode list = data.path("list");
            if (!list.isArray()) list = data.path("positions");
            if (!list.isArray()) list = root.path("list");
            if (!list.isArray()) list = root.path("positionList");
            if (!list.isArray() && root.isArray()) list = root;
            if (!list.isArray()) return out;

            for (JsonNode item : list) {
                if (item == null || !item.isObject()) continue;
                JsonNode detailData = item.path("jobDetailData");
                JsonNode detailPos = detailData.path("position");
                JsonNode detailBase = detailPos.path("base");
                JsonNode detailDesc = detailPos.path("desc");
                JsonNode detailLoc = detailPos.path("workLocation");
                JsonNode detailStaff = detailData.path("staff");
                JsonNode detailCustom = detailData.path("customAttributeInfo");
                JsonNode detailCompanyProxy = detailData.path("companyProxy");

                String jobId = firstText(item, "number", "positionNumber", "jobId");
                if (isBlank(jobId) && detailBase.isObject()) {
                    jobId = firstText(detailBase, "positionNumber", "positionId");
                }
                String jobLink = firstText(item, "positionURL", "positionUrl", "url");
                if (isBlank(jobLink) && detailBase.isObject()) {
                    jobLink = firstText(detailBase, "positionUrl");
                }
                if (isBlank(jobId) && !isBlank(jobLink)) {
                    jobId = extractJobIdFromLinkStatic(jobLink);
                }
                String title = firstText(item, "name", "jobTitle", "positionName");
                if (isBlank(title) && detailBase.isObject()) {
                    title = firstText(detailBase, "positionName");
                }
                if (isBlank(jobId) || isBlank(title)) continue;

                ZhilianJobDataEntity e = new ZhilianJobDataEntity();
                e.setJobId(jobId.trim());
                e.setJobTitle(title.trim());
                if (!isBlank(jobLink)) {
                    String normalizedLink = jobLink.trim();
                    if (normalizedLink.startsWith("//")) {
                        normalizedLink = "https:" + normalizedLink;
                    } else if (normalizedLink.startsWith("http://")) {
                        normalizedLink = "https://" + normalizedLink.substring("http://".length());
                    }
                    e.setJobLink(normalizedLink);
                } else {
                    e.setJobLink("https://www.zhaopin.com/jobdetail/" + jobId.trim() + ".htm");
                }

                String salary = firstText(item, "salary60", "salaryReal", "salary");
                if (isBlank(salary) && detailBase.isObject()) {
                    salary = firstText(detailBase, "salary", "salaryReal");
                }
                e.setSalary(salary);

                String workCity = firstText(item, "workCity", "cityName");
                String district = firstText(item, "cityDistrict", "districtName");
                String street = firstText(item, "streetName", "businessArea");
                String loc = joinNonBlank("·", workCity, district, street);
                if (!loc.isEmpty()) e.setLocation(loc);
                if (!isBlank(district)) e.setBusinessDistrict(district.trim());

                e.setExperience(extractNamedOrText(item, "workingExp", "workExperience"));
                e.setDegree(extractNamedOrText(item, "education", "eduLevel"));
                e.setCompanyName(firstText(item, "companyName", "company.name"));
                e.setIndustry(firstText(item, "industryName", "industry"));
                e.setCompanyScale(extractNamedOrText(item, "companySize", "companyScale"));
                String financing = extractNamedOrText(item, "financingStage", "financingStageName", "property", "propertyName");
                if (isBlank(financing) || "其他".equals(financing.trim())) {
                    String detailFin = firstText(detailCompanyProxy, "financingStageName", "property", "propertyName");
                    if (isBlank(detailFin)) detailFin = firstText(detailData.path("company"), "financingStageName", "property");
                    if (!isBlank(detailFin)) financing = detailFin;
                }
                e.setFinancingStage(financing);

                // 优先取 2026 新版内嵌完整 JD（jobDetailData.position.desc.description），回退顶层 jobSummary
                String fullDesc = detailDesc.isObject() ? firstText(detailDesc, "description") : null;
                String summaryDesc = firstText(item, "jobSummary", "positionDesc", "jobDescription");
                if (!isBlank(fullDesc) && (isBlank(summaryDesc) || fullDesc.length() >= summaryDesc.length())) {
                    e.setJobDescription(fullDesc);
                } else if (!isBlank(summaryDesc)) {
                    e.setJobDescription(summaryDesc);
                }

                // 2026 新版内嵌详细办公地址与原生经纬度
                if (detailLoc.isObject()) {
                    String workAddr = firstText(detailLoc, "workAddress", "address");
                    if (!isBlank(workAddr)) {
                        e.setCompanyAddress(workAddr.replaceFirst("^工作地点[：:]\\s*", "").trim());
                    }
                    Double lng = parseCoord(detailLoc.path("longitude"));
                    Double lat = parseCoord(detailLoc.path("latitude"));
                    if (lng != null && lat != null) {
                        e.setLongitude(lng);
                        e.setLatitude(lat);
                        e.setGeoSource("NATIVE");
                    }
                }
                if (isBlank(e.getCompanyAddress()) && detailCompanyProxy.isObject()) {
                    String proxyAddr = firstText(detailCompanyProxy, "companyAddress");
                    if (!isBlank(proxyAddr)) e.setCompanyAddress(proxyAddr);
                }

                LinkedHashSet<String> labels = new LinkedHashSet<>();
                collectStringArray(item.path("welfareTagList"), labels);
                collectStringArray(item.path("welfareLabel"), labels);
                collectStringArray(item.path("jobSkillTags"), labels);
                collectStringArray(item.path("skillLabel"), labels);
                collectStringArray(item.path("searchTagList"), labels);
                if (detailDesc.isObject()) {
                    collectStringArray(detailDesc.path("labels"), labels);
                    collectStringArray(detailDesc.path("welfareTags"), labels);
                    collectStringArray(detailDesc.path("welfareLabel"), labels);
                }
                if (detailCustom.isObject()) {
                    collectStringArray(detailCustom.path("welfareItems"), labels);
                    collectStringArray(detailCustom.path("workTimeItems"), labels);
                }
                String workType = firstText(item, "workType");
                if (!isBlank(workType) && !workType.contains("全职")) {
                    labels.add(workType);
                }
                for (String cat : new String[]{
                        firstText(item, "subJobTypeLevelName", "jobTypeLevelName"),
                        detailBase.isObject() ? firstText(detailBase, "subJobTypeLevelName", "jobTypeLevelName") : null,
                        detailPos.isObject() ? firstText(detailPos, "subJobTypeLevelName", "jobTypeLevelName") : null
                }) {
                    if (!isBlank(cat) && cat.trim().length() <= 20) {
                        labels.add(cat.trim());
                    }
                }
                if (!labels.isEmpty()) {
                    e.setJobLabels(toJsonArray(labels));
                }

                // HR 姓名、职级与活跃/回复率状态（合并 staffCard 与 jobDetailData.staff）
                JsonNode staff = item.path("staffCard");
                if (staff.isObject()) {
                    e.setHrName(firstText(staff, "staffName", "name"));
                    e.setHrTitle(firstText(staff, "hrJob", "title"));
                    String active = firstText(staff, "hrOnlineState", "lastOnlineTimeText", "hrStateInfo", "activeStatus");
                    if (!isBlank(active)) e.setHrActiveStatus(active);
                }
                if (detailStaff.isObject()) {
                    if (isBlank(e.getHrName())) e.setHrName(firstText(detailStaff, "staffName", "name"));
                    if (isBlank(e.getHrTitle())) e.setHrTitle(firstText(detailStaff, "hrJob", "title"));
                    if (isBlank(e.getHrActiveStatus())) {
                        String active = firstText(detailStaff, "hrOnlineState", "lastOnlineTimeText", "hrStateInfo");
                        if (isBlank(active)) {
                            LinkedHashSet<String> actLevels = new LinkedHashSet<>();
                            collectStringArray(detailStaff.path("activityLevel"), actLevels);
                            if (!actLevels.isEmpty()) active = actLevels.iterator().next();
                        }
                        if (!isBlank(active)) e.setHrActiveStatus(active);
                    }
                }

                int newPosition = item.path("isNewPosition").asInt(-1);
                if (newPosition == 1) {
                    e.setRecruitmentStatus("最新");
                } else if (newPosition == 0) {
                    e.setRecruitmentStatus("招聘中");
                }
                if (item.path("hasAppliedPosition").asBoolean(false)) {
                    e.setDeliveryStatus("已投递");
                } else {
                    e.setDeliveryStatus("未投递");
                }

                out.put(e.getJobId(), e);
            }
        } catch (Exception e) {
            log.debug("解析智联搜索 JSON 失败: {}", e.getMessage());
        }
        return out;
    }

    private static Double parseCoord(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        try {
            double v = node.isNumber() ? node.asDouble() : Double.parseDouble(node.asText("").trim());
            return (Double.isFinite(v) && Math.abs(v) > 0.0001) ? v : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void mergeEnrichedFields(ZhilianJobDataEntity target, ZhilianJobDataEntity source) {
        if (target == null || source == null) return;
        if (isBlank(target.getSalary()) && !isBlank(source.getSalary())) target.setSalary(source.getSalary());
        if (isBlank(target.getJobLink()) && !isBlank(source.getJobLink())) target.setJobLink(source.getJobLink());
        if (isBlank(target.getLocation()) && !isBlank(source.getLocation())) target.setLocation(source.getLocation());
        if (isBlank(target.getBusinessDistrict()) && !isBlank(source.getBusinessDistrict())) target.setBusinessDistrict(source.getBusinessDistrict());
        if (isBlank(target.getCompanyAddress()) && !isBlank(source.getCompanyAddress())) target.setCompanyAddress(source.getCompanyAddress());
        if (isBlank(target.getExperience()) && !isBlank(source.getExperience())) target.setExperience(source.getExperience());
        if (isBlank(target.getDegree()) && !isBlank(source.getDegree())) target.setDegree(source.getDegree());
        if (isBlank(target.getCompanyName()) && !isBlank(source.getCompanyName())) target.setCompanyName(source.getCompanyName());
        if (!isBlank(source.getIndustry())) target.setIndustry(source.getIndustry());
        if (!isBlank(source.getCompanyScale())) target.setCompanyScale(source.getCompanyScale());
        if (!isBlank(source.getFinancingStage())) target.setFinancingStage(source.getFinancingStage());
        if (!isBlank(source.getJobDescription()) && (isBlank(target.getJobDescription())
                || source.getJobDescription().length() > target.getJobDescription().length())) {
            target.setJobDescription(source.getJobDescription());
        }
        if (!isBlank(source.getJobLabels())) {
            LinkedHashSet<String> merged = new LinkedHashSet<>();
            merged.addAll(com.zeqi.application.scoring.service.PreScreenScoringService.parseStringList(target.getJobLabels()));
            merged.addAll(com.zeqi.application.scoring.service.PreScreenScoringService.parseStringList(source.getJobLabels()));
            if (!merged.isEmpty()) {
                target.setJobLabels(toJsonArray(merged));
            }
        }
        if (!isBlank(source.getHrName())) target.setHrName(source.getHrName());
        if (!isBlank(source.getHrTitle())) target.setHrTitle(source.getHrTitle());
        if (!isBlank(source.getHrActiveStatus())) target.setHrActiveStatus(source.getHrActiveStatus());
        if (!isBlank(source.getRecruitmentStatus()) && isBlank(target.getRecruitmentStatus())) {
            target.setRecruitmentStatus(source.getRecruitmentStatus());
        }
        if (source.getLongitude() != null && source.getLatitude() != null
                && (target.getLongitude() == null || target.getLatitude() == null)) {
            target.setLongitude(source.getLongitude());
            target.setLatitude(source.getLatitude());
            target.setGeoSource(source.getGeoSource() != null ? source.getGeoSource() : "NATIVE");
        }
        if ("已投递".equals(source.getDeliveryStatus()) && !"已投递".equals(target.getDeliveryStatus())) {
            target.setDeliveryStatus("已投递");
        }
    }

    public static String toJsonArray(Collection<String> items) {
        if (items == null || items.isEmpty()) return null;
        LinkedHashSet<String> clean = new LinkedHashSet<>();
        for (String it : items) {
            if (it != null && !it.trim().isEmpty()) clean.add(it.trim());
        }
        if (clean.isEmpty()) return null;
        try {
            return OBJECT_MAPPER.writeValueAsString(new ArrayList<>(clean));
        } catch (Exception e) {
            return null;
        }
    }

    private Locator findDetailApplyButton(Function<String, Locator> locator) {
        String[] selectors = new String[] {
                "button.job-detail-summary__apply",
                "button.summary-plane__action",
                "a.a-job-apply-button",
                "button.collect-and-apply__btn",
                "button:has-text('立即投递')",
                "button:has-text('申请职位')",
                "a:has-text('立即投递')",
                "a:has-text('申请职位')"
        };
        for (String sel : selectors) {
            try {
                Locator loc = locator.apply(sel).first();
                if (loc.count() > 0 && isVisibleSafe(loc)) {
                    return loc;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean isSecurityOrLoginPage(Page targetPage) {
        return findDeliveryBlock(targetPage) != DeliveryBlock.NONE;
    }

    private boolean isBlocked() {
        return hitSecurityVerify || hitLoginExpired;
    }

    private boolean checkAndRecordBlock(Page targetPage) {
        return recordBlock(findDeliveryBlock(targetPage));
    }

    private boolean recordBlock(DeliveryBlock block) {
        if (block == DeliveryBlock.LOGIN_REQUIRED) {
            hitLoginExpired = true;
            return true;
        }
        if (block == DeliveryBlock.VERIFICATION_REQUIRED) {
            hitSecurityVerify = true;
            return true;
        }
        return false;
    }

    private DeliveryBlock findDeliveryBlock(Page targetPage) {
        if (targetPage == null) return DeliveryBlock.NONE;
        String rawUrl = safeUrl(targetPage);
        int question = rawUrl.indexOf('?');
        int fragment = rawUrl.indexOf('#');
        int cut = rawUrl.length();
        if (question >= 0) cut = Math.min(cut, question);
        if (fragment >= 0) cut = Math.min(cut, fragment);
        String hostAndPath = rawUrl.substring(0, cut).toLowerCase(Locale.ROOT);
        if (hostAndPath.contains("verify")) return DeliveryBlock.VERIFICATION_REQUIRED;
        try {
            Locator captcha = targetPage.locator("div[class*='captcha'], div[class*='nc_wrapper'], iframe[src*='captcha']").first();
            if (captcha.count() > 0 && isVisibleSafe(captcha)) return DeliveryBlock.VERIFICATION_REQUIRED;
        } catch (Exception ignored) {}
        if (hostAndPath.contains("passport.zhaopin.com") || hostAndPath.contains("login.zhaopin.com")
                || hostAndPath.contains("/login")) {
            return DeliveryBlock.LOGIN_REQUIRED;
        }
        return DeliveryBlock.NONE;
    }

    private boolean checkIsLimit() {
        try {
            Locator result = page.locator("//div[@class='a-job-apply-workflow']");
            if (result.count() > 0) {
                String text = result.textContent();
                if (text != null && text.contains("达到上限")) {
                    log.info("智联今日投递已达上限！");
                    isLimit = true;
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private String buildSearchUrl(String keyword) {
        String cityCode = (config != null && !isBlank(config.getCityCode())) ? config.getCityCode().trim() : "0";
        String salary = (config != null && !isBlank(config.getSalary())) ? config.getSalary().trim() : "0";
        return buildSearchUrl(cityCode, salary, keyword);
    }

    /**
     * 构造智联 2026 新版左右分栏搜索直达链接（跳过旧版 /sou/ 重定向与脆弱输入框回车）。
     */
    public static String buildSearchUrl(String cityCode, String salary, String keyword) {
        List<String> params = new ArrayList<>();
        if (!isBlank(cityCode) && !"0".equals(cityCode.trim())) {
            params.add("jl=" + URLEncoder.encode(cityCode.trim(), StandardCharsets.UTF_8));
        }
        if (!isBlank(salary) && !"0".equals(salary.trim())) {
            params.add("sl=" + URLEncoder.encode(salary.trim(), StandardCharsets.UTF_8));
        }
        if (!isBlank(keyword)) {
            params.add("kw=" + URLEncoder.encode(keyword.trim(), StandardCharsets.UTF_8));
        }
        return params.isEmpty() ? JOBS_SPLIT_URL : JOBS_SPLIT_URL + "?" + String.join("&", params);
    }

    private String buildBaseUrl(int pageNum) {
        String cityCode = (config != null && !isBlank(config.getCityCode())) ? config.getCityCode().trim() : "0";
        String salary = (config != null && !isBlank(config.getSalary())) ? config.getSalary().trim() : "0";
        StringBuilder url = new StringBuilder(HOME_URL);
        url.append("jl").append(cityCode).append("/");
        url.append("p").append(pageNum).append("?");
        url.append(JobUtils.appendParam("sl", salary));
        return url.toString();
    }

    private Locator findKeywordInput() {
        String[] candidates = new String[] {
                "input[placeholder*='职位']",
                "input[placeholder*='公司']",
                "input[name='kw']",
                "input[type='text']",
                "input[class*='search'], input[class*='sou'], input[class*='input']"
        };
        for (String sel : candidates) {
            try {
                Locator lc = page.locator(sel);
                if (lc != null && lc.count() > 0) {
                    return lc.first();
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean isNextDisabled() {
        try {
            Locator nextBtn = page.locator("a.soupager__btn:has-text(\"下一页\")");
            if (nextBtn.count() == 0) return true;
            String cls = nextBtn.first().getAttribute("class");
            String disabledAttr = nextBtn.first().getAttribute("disabled");
            if (cls != null && cls.contains("soupager__btn--disable")) return true;
            return disabledAttr != null && ("disabled".equalsIgnoreCase(disabledAttr) || "true".equalsIgnoreCase(disabledAttr));
        } catch (Exception e) {
            return false;
        }
    }

    private String extractJobIdFromLink(String link) {
        return extractJobIdFromLinkStatic(link);
    }

    public static String extractJobIdFromLinkStatic(String link) {
        if (link == null || link.isBlank()) return null;
        try {
            int i = link.indexOf("jobdetail/");
            int j = link.lastIndexOf(".htm");
            if (i >= 0 && j > i) {
                return link.substring(i + "jobdetail/".length(), j).trim();
            }
            int slash = link.lastIndexOf('/');
            int dot = link.lastIndexOf(".htm");
            if (slash >= 0 && dot > slash) {
                return link.substring(slash + 1, dot).trim();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String extractDistrictFromLocation(String location) {
        if (isBlank(location)) return null;
        String[] parts = location.split("[·•・\\-\\s/]+");
        return parts.length >= 2 ? parts[1].trim() : null;
    }

    private static String firstText(JsonNode node, String... paths) {
        for (String p : paths) {
            JsonNode cur = node;
            for (String seg : p.split("\\.")) {
                if (cur == null) break;
                cur = cur.path(seg);
            }
            if (cur != null && cur.isValueNode()) {
                String v = cur.asText("").trim();
                if (!v.isEmpty() && !"null".equalsIgnoreCase(v)) return v;
            }
        }
        return null;
    }

    private static String extractNamedOrText(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode child = node.path(key);
            if (child.isObject()) {
                String name = child.path("name").asText("").trim();
                if (!name.isEmpty()) return name;
            } else if (child.isValueNode()) {
                String v = child.asText("").trim();
                if (!v.isEmpty() && !"null".equalsIgnoreCase(v)) return v;
            }
        }
        return null;
    }

    private static void collectStringArray(JsonNode arr, Set<String> out) {
        if (arr == null || !arr.isArray()) return;
        for (JsonNode n : arr) {
            String v = n.isObject() ? n.path("value").asText(n.path("name").asText("")).trim() : n.asText("").trim();
            if (!v.isEmpty() && !"null".equalsIgnoreCase(v)) out.add(v);
        }
    }

    private static String joinNonBlank(String sep, String... parts) {
        List<String> valid = new ArrayList<>();
        for (String p : parts) {
            if (!isBlank(p)) valid.add(p.trim());
        }
        return String.join(sep, valid);
    }

    private String safeGetText(Locator parent, String selector) {
        try {
            Locator element = parent.locator(selector);
            if (element.count() > 0) {
                String t = element.first().textContent();
                return t == null ? "" : t;
            }
        } catch (Exception ignored) {}
        return "";
    }

    private List<String> collectTexts(Locator parent, String selector) {
        List<String> out = new ArrayList<>();
        try {
            Locator els = parent.locator(selector);
            int n = Math.min(els.count(), 12);
            for (int i = 0; i < n; i++) {
                String t = els.nth(i).textContent();
                if (t != null && !t.trim().isEmpty()) out.add(t.trim());
            }
        } catch (Exception ignored) {}
        return out;
    }

    private List<String> collectPageTexts(Page targetPage, String selector) {
        List<String> out = new ArrayList<>();
        try {
            Locator els = targetPage.locator(selector);
            int n = Math.min(els.count(), 15);
            for (int i = 0; i < n; i++) {
                String t = els.nth(i).textContent();
                if (t != null && !t.trim().isEmpty()) out.add(t.trim());
            }
        } catch (Exception ignored) {}
        return out;
    }

    private String firstNonBlankText(Page targetPage, String... selectors) {
        for (String sel : selectors) {
            try {
                Locator el = targetPage.locator(sel).first();
                if (el.count() > 0) {
                    String txt = el.textContent();
                    if (txt != null && !txt.trim().isEmpty()) {
                        return txt.trim();
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean isVisibleSafe(Locator loc) {
        try {
            return loc.isVisible();
        } catch (Exception e) {
            return false;
        }
    }

    private String safeUrl(Page p) {
        try {
            return p.url() != null ? p.url() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private boolean isConfigAutoDeliverEnabled() {
        return config != null && Boolean.TRUE.equals(config.getAutoDeliver());
    }

    private static String safeDeliveryStatus(ZhilianJobDataEntity e) {
        return (e != null && e.getDeliveryStatus() != null && !e.getDeliveryStatus().isBlank())
                ? e.getDeliveryStatus() : "未投递";
    }

    private RunSummary buildSummary() {
        return new RunSummary(
                scannedCount,
                newJobCount,
                newJobCount,
                deliveredCount,
                listRefreshedCount,
                detailClickedCount,
                changeDetectedCount,
                hitSecurityVerify,
                isLimit,
                stoppedByUser,
                new ArrayList<>(newJobIds),
                Map.of(),
                hitLoginExpired
        );
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private String formatDuration(long millis) {
        long seconds = millis / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;
        if (hours > 0) return String.format("%d小时%d分钟", hours, minutes % 60);
        if (minutes > 0) return String.format("%d分钟%d秒", minutes, seconds % 60);
        return String.format("%d秒", seconds);
    }

    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        }
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }
}
