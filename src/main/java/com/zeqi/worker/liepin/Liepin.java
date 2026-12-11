package com.zeqi.worker.liepin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.service.LiepinService;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.zeqi.worker.liepin.Locators.*;

/**
 * 猎聘采集与快速沟通执行器（Phase 5-B2 加固版）。
 * <p>
 * 默认采用安全纯采集模式（autoDeliver = false，不自动点击「聊一聊」）：
 * - 拦截 PC 搜索接口（com.liepin.searchfront4c.pc-search-job）提取富元数据（含 JSON 数组标签、融资阶段、商圈与招聘者活跃态）；
 * - 接入观测生命周期 Upsert 与复扫异动记录，按 job_id 主键严格去重；
 * - 支持增量快扫（MONITOR_SCAN）与全量采集（FULL_DELIVERY），在独立临时标签页按预算/冷却轻量补抓详情 JD；
 * - 单岗沟通（deliverSingleJob）与批量自动沟通共用精确三态回执核验（CONFIRMED_SUCCESS / EXPLICIT_FAILURE / UNCONFIRMED）与滚动后停止守卫。
 */
@Slf4j
@Component
@Scope("prototype")
public class Liepin {
    static {
        System.setProperty("log.name", "liepin");
    }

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

    public enum ChatState {
        CONFIRMED_SUCCESS,
        EXPLICIT_FAILURE,
        UNCONFIRMED
    }

    public record ChatOutcome(
            ChatState state,
            String message,
            DeliveryBlock block
    ) {
        public ChatOutcome(ChatState state, String message) {
            this(state, message, DeliveryBlock.NONE);
        }
    }

    public record SingleDeliverResult(
            boolean success,
            String deliveryStatus,
            String message,
            DeliveryBlock block
    ) {
        public SingleDeliverResult(boolean success, String deliveryStatus, String message) {
            this(success, deliveryStatus, message, DeliveryBlock.NONE);
        }
    }

    private record PageJob(
            int index,
            Long jobId,
            String jobTitle,
            String companyName,
            String deliveryStatus,
            boolean skipAutoDeliver,
            Long verifiedCardJobId
    ) {}

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Pattern JOB_ID_URL_PATTERN = Pattern.compile("/job/(\\d+)");
    private static final Pattern JOB_ID_SCM_PATTERN = Pattern.compile("jobId=(\\d+)");

    @Setter
    private LiepinConfig config;

    @Getter
    private Date startDate;

    @Setter
    private Page page;

    @Setter
    @Autowired
    private LiepinService liepinService;

    public interface ProgressCallback {
        void onProgress(String message, Integer current, Integer total);
    }

    @Setter
    private ProgressCallback progressCallback;

    @Setter
    private Long activeTrackId;

    @Setter
    private String activeTrackName;

    @Setter
    private List<PlatformExpectationBindingEntity> activeExpectations = Collections.emptyList();

    private String activeSourceExpectId = null;
    private String activeSourceExpectLabel = null;

    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private int maxPage = 50;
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
    private final List<LiepinEntity> lastPageApiEntities = new CopyOnWriteArrayList<>();
    private final Map<Long, LiepinEntity> interceptedJobsById = new ConcurrentHashMap<>();

    public void prepare() {
        this.startDate = new Date();
        this.maxPage = 50;
        this.isLimit = false;
        this.hitSecurityVerify = false;
        this.hitLoginExpired = false;
        this.stoppedByUser = false;
        this.scannedCount = 0;
        this.newJobCount = 0;
        this.deliveredCount = 0;
        this.listRefreshedCount = 0;
        this.detailClickedCount = 0;
        this.changeDetectedCount = 0;
        this.newJobIds.clear();
        this.lastPageApiEntities.clear();
        this.interceptedJobsById.clear();
        this.activeSourceExpectId = null;
        this.activeSourceExpectLabel = null;
        if (liepinService != null) {
            try {
                initialBaselineRun = liepinService.countAllJobs() == 0;
                log.info("猎聘今日已沟通={}，沟通尝试={}，详情尝试={}", liepinService.countTodayDeliveredJobs(),
                        liepinService.countTodayDeliverAttempts(), liepinService.countTodayDetailFetches());
            } catch (Exception e) {
                log.debug("初始化猎聘当日统计失败: {}", e.getMessage());
            }
        }
        log.info("猎聘准备工作完成（autoDeliver={}）", config != null && Boolean.TRUE.equals(config.getAutoDeliver()));
    }

    /** 兼容旧调用，返回本轮确认发起沟通的数量 */
    public int execute() {
        return execute(ExecutionMode.FULL_DELIVERY, null).deliveredCount();
    }

    public RunSummary execute(ExecutionMode mode) {
        return execute(mode, null);
    }

    /**
     * 按指定模式执行猎聘采集/沟通任务并返回完整运行汇总。
     *
     * @param requestedAutoDeliver 可选显式模式覆盖；当为 false 时即使库里开启了自动沟通，也严格执行纯采集（双保险）
     */
    public RunSummary execute(ExecutionMode mode, Boolean requestedAutoDeliver) {
        if (page == null) {
            throw new IllegalStateException("Liepin.page 未设置");
        }
        if (config == null) {
            throw new IllegalStateException("Liepin.config 未设置");
        }

        ExecutionMode effectiveMode = mode != null ? mode : ExecutionMode.FULL_DELIVERY;
        this.activeExecutionMode = effectiveMode;
        boolean effectiveAutoDeliver = resolveEffectiveAutoDeliver(config, requestedAutoDeliver);
        String modeLabel = effectiveMode == ExecutionMode.MONITOR_SCAN
                ? "增量快扫"
                : (effectiveAutoDeliver ? "深度采集并沟通" : "深度建库采集");

        log.info("猎聘 {} 任务开始（configAutoDeliver={}, requested={}, effective={}）...",
                modeLabel, Boolean.TRUE.equals(config.getAutoDeliver()), requestedAutoDeliver, effectiveAutoDeliver);
        long startTime = System.currentTimeMillis();

        List<String> keywords = config.getKeywords() != null
                ? config.getKeywords().stream().filter(k -> k != null && !k.isBlank()).toList()
                : Collections.emptyList();
        List<PlatformExpectationBindingEntity> validExpectations = activeExpectations != null
                ? activeExpectations.stream()
                        .filter(e -> e != null && ((e.getPositionName() != null && !e.getPositionName().isBlank())
                                || (e.getExpectLabel() != null && !e.getExpectLabel().isBlank())))
                        .toList()
                : Collections.emptyList();
        boolean runExpectFeed = Boolean.TRUE.equals(config.getEnableExpectFeed()) && !validExpectations.isEmpty();
        boolean runKeywordSearch = !Boolean.FALSE.equals(config.getEnableKeywordSearch());
        boolean hasKeywordWork = runKeywordSearch && !keywords.isEmpty();

        if (!runExpectFeed && !hasKeywordWork) {
            info("未配置可用的平台自选期望或搜索关键词，请先在猎聘「平台配置」同步自选方向或填写关键词");
            return buildSummary();
        }

        Consumer<Response> responseListener = this::handleSearchApiResponse;
        page.onResponse(responseListener);
        try {
            // 通道 1（优先）：平台自选求职意向推荐流（共享预算与风控熔断）
            if (runExpectFeed) {
                int expIdx = 0;
                for (PlatformExpectationBindingEntity expect : validExpectations) {
                    expIdx++;
                    if (shouldStop()) {
                        stoppedByUser = true;
                        info("任务已手动停止");
                        break;
                    }
                    if (hitLoginExpired) {
                        info("检测到猎聘登录态已失效，已暂停任务，请重新登录后重试");
                        break;
                    }
                    if (hitSecurityVerify) {
                        info("检测到猎聘安全验证，已暂停任务保护账号");
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        info("今日自动沟通已达上限，剩余自选方向转为安全停止");
                        break;
                    }
                    String queryTerm = expect.getPositionName() != null && !expect.getPositionName().isBlank()
                            ? expect.getPositionName().trim() : expect.getExpectLabel().trim();
                    String expectLabel = expect.getExpectLabel() != null && !expect.getExpectLabel().isBlank()
                            ? expect.getExpectLabel().trim() : queryTerm;
                    sendProgress(String.format("正在%s平台自选方向 [%d/%d]：%s", modeLabel, expIdx, validExpectations.size(), expectLabel),
                            expIdx, validExpectations.size());
                    activeSourceExpectId = expect.getExpectId();
                    activeSourceExpectLabel = expectLabel;
                    String origCityCode = config.getCityCode();
                    try {
                        String resolvedCity = resolveExpectCityCode(expect);
                        if (resolvedCity != null && !resolvedCity.isBlank()) {
                            config.setCityCode(resolvedCity);
                        }
                        collectByKeyword(queryTerm, effectiveMode, effectiveAutoDeliver);
                    } finally {
                        config.setCityCode(origCityCode);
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
                        info("任务已手动停止");
                        break;
                    }
                    if (hitLoginExpired) {
                        info("检测到猎聘登录态已失效，已暂停任务，请重新登录后重试");
                        break;
                    }
                    if (hitSecurityVerify) {
                        info("检测到猎聘安全验证，已暂停任务保护账号");
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        info("今日自动沟通已达上限，剩余关键词转为安全停止");
                        break;
                    }

                    sendProgress(String.format("正在%s关键词 [%d/%d]：%s", modeLabel, kwIdx, keywords.size(), keyword),
                            kwIdx, keywords.size());
                    collectByKeyword(keyword, effectiveMode, effectiveAutoDeliver);
                }
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format(
                    "猎聘%s完成：扫描 %d 岗，新入库 %d 岗，刷新老岗 %d 岗，沟通 %d 岗，用时 %s",
                    modeLabel, scannedCount, newJobCount, listRefreshedCount, deliveredCount, formatDuration(duration)
            );
            log.info(message);
            info(message);
        } catch (Exception e) {
            log.error("猎聘任务执行异常", e);
            info(com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "猎聘任务执行失败"));
        } finally {
            try {
                page.offResponse(responseListener);
            } catch (Exception ignored) {}
        }

        return buildSummary();
    }

    private String resolveExpectCityCode(PlatformExpectationBindingEntity expect) {
        if (expect == null) return null;
        if (expect.getCityCode() != null && expect.getCityCode().matches("\\d+")) {
            return expect.getCityCode();
        }
        if (liepinService != null && expect.getCityName() != null && !expect.getCityName().isBlank()) {
            String raw = expect.getCityName().trim();
            String code = liepinService.getCodeByTypeAndName("city", raw);
            if ((code == null || code.isBlank()) && raw.endsWith("市") && raw.length() > 1) {
                code = liepinService.getCodeByTypeAndName("city", raw.substring(0, raw.length() - 1));
            }
            if (code != null && !code.isBlank()) return code.trim();
        }
        return null;
    }

    private void applyActiveSourceFields(LiepinEntity entity) {
        if (entity == null) return;
        entity.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        if (activeSourceExpectId != null && !activeSourceExpectId.isBlank()) {
            entity.setSourceExpectId(activeSourceExpectId);
        }
        if (activeSourceExpectLabel != null && !activeSourceExpectLabel.isBlank()) {
            entity.setSourceExpectLabel(activeSourceExpectLabel);
        }
    }


    /** 双保险：只有已保存配置允许且调用方未显式要求纯采集时，才允许自动聊一聊 */
    public static boolean resolveEffectiveAutoDeliver(LiepinConfig cfg, Boolean requestedAutoDeliver) {
        boolean saved = cfg != null && Boolean.TRUE.equals(cfg.getAutoDeliver());
        if (Boolean.FALSE.equals(requestedAutoDeliver)) {
            return false;
        }
        return saved;
    }

    /**
     * 对指定已入库猎聘岗位执行单条「聊一聊」（带滚动后停止守卫 + 精确三态回执核验，不盲判成功）。
     */
    public SingleDeliverResult deliverSingleJob(LiepinEntity entity) {
        if (entity == null || entity.getJobId() == null) {
            return new SingleDeliverResult(false, "未投递", "岗位记录不存在");
        }
        if (shouldStop()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已取消本次沟通");
        }
        String url = normalizeJobLink(entity.getJobLink());
        if (url == null || url.isBlank()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "该岗位缺少猎聘详情链接，请先刷新采集或前往官网沟通");
        }
        if ("已投递".equals(entity.getDeliveryStatus()) || Integer.valueOf(1).equals(entity.getDelivered())) {
            return new SingleDeliverResult(true, "已投递", "该岗位已标记为已沟通/已投递");
        }

        try {
            page.bringToFront();
            page.navigate(url, new Page.NavigateOptions()
                    .setTimeout(30_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            PlaywrightUtil.sleep(2);

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消沟通");
            }
            DeliveryBlock block = findDeliveryBlock(page);
            if (block != DeliveryBlock.NONE) {
                return new SingleDeliverResult(false, "未投递", "检测到猎聘登录跳转或安全验证，请在浏览器核对后重试", block);
            }

            // 顺手补抓一次详情 JD
            try {
                enrichDetailFromCurrentPage(page, entity.getJobId());
            } catch (Exception ignored) {}

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消沟通");
            }

            // 1. 点击前仅检查主岗位操作区按钮状态（避开相似岗位推荐区的「继续聊」），且仅同步历史状态不写入今日 delivered_at
            Locator primaryActionScope = resolveDetailPrimaryActionScope(page);
            if (isAlreadyChattedButtonVisible(primaryActionScope)) {
                if (liepinService != null) {
                    liepinService.syncAlreadyDelivered(entity.getJobId());
                }
                return new SingleDeliverResult(true, "已投递", "猎聘详情页沟通按钮显示「继续聊/已沟通」，已同步为已投递");
            }

            // 2. 查找可点击的「聊一聊」按钮（优先主岗位操作区，排除推荐岗位区域）
            Locator chatBtn = findDetailChatButton(page, primaryActionScope);
            if (chatBtn == null) {
                return new SingleDeliverResult(false, "未投递",
                        "未在猎聘详情页找到可点击的「聊一聊」按钮（岗位可能已下线或页面结构变化），建议打开原页手动沟通");
            }

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消沟通");
            }

            // 点击前先清理遗留聊天窗并记录旧窗状态 + 绑定稳定 DOM 句柄（按钮文案变「继续聊」后原 Locator 会失效）
            closeChatOverlayIfPresent(page);
            boolean chatOverlayPreExisting = isChatOverlayVisible(page);
            ElementHandle clickedHandle = safeElementHandle(chatBtn);

            chatBtn.scrollIntoViewIfNeeded();
            // 滚动定位后、点击前再次检查停止标志，堵住滚动期间停止仍触发点击的竞态窗口
            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在滚动后取消点击");
            }
            block = findDeliveryBlock(page);
            if (block != DeliveryBlock.NONE) {
                return new SingleDeliverResult(false, "未投递", "猎聘要求登录或安全验证，本次未沟通", block);
            }

            if (liepinService != null) {
                liepinService.recordDeliverAttempt();
            }
            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消沟通");
            }
            chatBtn.click(new Locator.ClickOptions().setTimeout(10_000));
            waitForChatOverlayBriefly(page);

            // 3. 单岗与批量共用精确三态回执核验
            ChatOutcome outcome = evaluateChatOutcome(page, chatBtn, clickedHandle, primaryActionScope, chatOverlayPreExisting);
            if (outcome.state() == ChatState.CONFIRMED_SUCCESS) {
                closeChatOverlayIfPresent(page);
                if (liepinService != null) {
                    liepinService.markDelivered(entity.getJobId());
                }
                return new SingleDeliverResult(true, "已投递",
                        "已向猎聘岗位【" + safeStr(entity.getCompName()) + " - " + safeStr(entity.getJobTitle()) + "】发起聊一聊");
            }
            if (outcome.state() == ChatState.EXPLICIT_FAILURE) {
                return new SingleDeliverResult(false, "投递失败", outcome.message(), outcome.block());
            }
            return new SingleDeliverResult(false, "待核对", outcome.message());
        } catch (Exception e) {
            log.error("猎聘单岗聊一聊失败 (jobId={}): {}", entity.getJobId(), e.getMessage());
            return new SingleDeliverResult(false, "投递失败",
                    com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "猎聘单岗沟通失败"),
                    findDeliveryBlock(page));
        }
    }

    /**
     * 兼容 2 参调用（默认无预存聊天窗、无独立句柄）。
     */
    ChatOutcome evaluateChatOutcome(Page targetPage, Locator clickedBtn) {
        return evaluateChatOutcome(targetPage, clickedBtn, null, null, false);
    }

    /**
     * 单岗与批量共用的精确三态回执判定：
     * 1. 先检查登录/风控跳转；
     * 2. 再检查本次点击的按钮自身（通过点击前绑定的稳定 DOM 句柄或作用域）是否已变为「继续聊 / 已沟通」；
     * 3. 再仅在弹窗/toast/alert 容器内检查明确失败（防止页面上已打开的旧聊天窗盖过本次失败提示）；
     * 4. 再检查本次新弹出的 IM 聊天窗（非预存旧窗）或明确「沟通成功 / 打招呼成功」回执；
     * 5. 其余归为 UNCONFIRMED，绝不盲判已投。
     */
    ChatOutcome evaluateChatOutcome(
            Page targetPage,
            Locator clickedBtn,
            ElementHandle clickedHandle,
            Locator actionScope,
            boolean chatOverlayPreExisting
    ) {
        DeliveryBlock block = findDeliveryBlock(targetPage);
        if (block != DeliveryBlock.NONE) {
            recordBlock(block);
            return new ChatOutcome(ChatState.EXPLICIT_FAILURE,
                    block.loginExpired() ? "猎聘登录态已失效，请重新登录后重试" : "点击聊一聊后触发猎聘安全验证，未完成沟通", block);
        }

        // 优先检查本次目标按钮自身状态变化（即使按钮文案从「聊一聊」变成「继续聊」也能通过稳定句柄准确捕获）
        if (hasButtonTransitionedToChatted(clickedBtn, clickedHandle, actionScope)) {
            return new ChatOutcome(ChatState.CONFIRMED_SUCCESS, "猎聘沟通按钮已切换为「继续聊/已沟通」");
        }

        // 在检查全局聊天窗前先检测明确失败弹窗/toast，避免旧聊天窗掩盖本次「上限/简历不完整」失败
        String explicitFailure = detectScopedChatFailure(targetPage);
        if (explicitFailure != null) {
            return new ChatOutcome(ChatState.EXPLICIT_FAILURE, explicitFailure,
                    isLimit ? DeliveryBlock.LIMIT_REACHED : DeliveryBlock.NONE);
        }

        if ((!chatOverlayPreExisting && isChatOverlayVisible(targetPage)) || hasExplicitChatSuccessToast(targetPage)) {
            return new ChatOutcome(ChatState.CONFIRMED_SUCCESS, "已确认猎聘聊一聊发起成功");
        }

        return new ChatOutcome(
                ChatState.UNCONFIRMED,
                "已点击猎聘「聊一聊」按钮，但未检测到聊天窗口或「继续聊」状态回执，为防误判暂未标记已投；请前往猎聘原页核对"
        );
    }

    private Locator resolveDetailPrimaryActionScope(Page targetPage) {
        String[] scopeSelectors = {
                "section.job-apply-container",
                ".job-apply-container",
                "[class*='job-apply-content']",
                "[class*='job-detail-header']",
                ".name-job-box",
                ".job-header-box"
        };
        for (String sel : scopeSelectors) {
            try {
                Locator scope = targetPage.locator(sel).first();
                if (scope.count() > 0 && !isInsideRecommendationSection(scope)) {
                    return scope;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean isAlreadyChattedButtonVisible(Locator primaryActionScope) {
        if (primaryActionScope == null) return false;
        String sel = "button:has-text('继续聊'), a:has-text('继续聊'), " +
                "button:has-text('已沟通'), a:has-text('已沟通'), " +
                "button:has-text('已投递'), a:has-text('已投递')";
        try {
            Locator scoped = primaryActionScope.locator(sel).first();
            return scoped.count() > 0 && isVisibleSafe(scoped);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isInsideRecommendationSection(Locator el) {
        try {
            Locator recAncestor = el.locator(
                    "xpath=ancestor::*[self::aside or @role='complementary' or contains(@class,'recommend') " +
                            "or contains(@class,'similar') or contains(@class,'related') or contains(@class,'other-job')]"
            );
            return recAncestor.count() > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private Locator findDetailChatButton(Page targetPage, Locator primaryActionScope) {
        String[] selectors = {
                "button:has-text('聊一聊')",
                "a:has-text('聊一聊')",
                "button:has-text('立即沟通')",
                "a:has-text('立即沟通')",
                "[class*='chat-btn']:has-text('聊')",
                "[class*='apply-btn']:has-text('聊')",
                "button.ant-btn-primary:has-text('聊')"
        };
        // 1. 优先在主岗位操作区内查找
        if (primaryActionScope != null) {
            for (String sel : selectors) {
                try {
                    Locator btn = primaryActionScope.locator(sel).first();
                    if (btn.count() > 0 && isVisibleSafe(btn)) {
                        String txt = btn.textContent();
                        if (txt != null && (txt.contains("继续聊") || txt.contains("已沟通") || txt.contains("已投递"))) {
                            continue;
                        }
                        return btn;
                    }
                } catch (Exception ignored) {}
            }
        }
        // 2. 退回全页查找，但排除相似岗位/推荐岗位区域
        for (String sel : selectors) {
            try {
                Locator btns = targetPage.locator(sel);
                int n = Math.min(btns.count(), 10);
                for (int i = 0; i < n; i++) {
                    Locator btn = btns.nth(i);
                    if (isVisibleSafe(btn) && !isInsideRecommendationSection(btn)) {
                        String txt = btn.textContent();
                        if (txt != null && (txt.contains("继续聊") || txt.contains("已沟通") || txt.contains("已投递"))) {
                            continue;
                        }
                        return btn;
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean hasButtonTransitionedToChatted(Locator clickedBtn, ElementHandle clickedHandle, Locator actionScope) {
        // 1. 稳定 DOM 句柄优先：即使原按钮文案从「聊一聊」切换成「继续聊」，节点引用仍然有效
        if (clickedHandle != null) {
            try {
                String txt = clickedHandle.textContent();
                if (txt != null && (txt.contains("继续聊") || txt.contains("已沟通") || txt.contains("已投递"))) {
                    return true;
                }
                String cls = clickedHandle.getAttribute("class");
                if (cls != null && (cls.contains("chatted") || cls.contains("is-applied") || cls.contains("delivered"))) {
                    return true;
                }
            } catch (Exception ignored) {}
        }
        // 2. 兼容原 Locator 检查（单测 Mock 或稳定选择器场景）
        if (clickedBtn != null) {
            try {
                if (clickedBtn.count() > 0) {
                    String txt = clickedBtn.textContent();
                    if (txt != null && (txt.contains("继续聊") || txt.contains("已沟通") || txt.contains("已投递"))) {
                        return true;
                    }
                    String cls = clickedBtn.getAttribute("class");
                    if (cls != null && (cls.contains("chatted") || cls.contains("is-applied") || cls.contains("delivered"))) {
                        return true;
                    }
                }
            } catch (Exception ignored) {}
        }
        // 3. 若按钮节点被框架重渲染替换，在当前主操作区或当前卡片作用域内核验「继续聊/已沟通」
        if (actionScope != null) {
            try {
                Locator scopedChatted = actionScope.locator(
                        "button:has-text('继续聊'), a:has-text('继续聊'), button:has-text('已沟通'), a:has-text('已沟通')"
                ).first();
                if (scopedChatted.count() > 0 && isVisibleSafe(scopedChatted)) {
                    return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    private boolean isChatOverlayVisible(Page targetPage) {
        try {
            Locator chatHeader = targetPage.locator(
                    CHAT_HEADER + ", [class*='__im_basic__'][class*='chat'], [class*='im-chat-window'], [class*='im_basic__contacts']"
            ).first();
            return chatHeader.count() > 0 && isVisibleSafe(chatHeader);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean hasExplicitChatSuccessToast(Page targetPage) {
        try {
            Locator receipt = targetPage.locator(
                    "[role='dialog']:has-text('沟通成功'), [role='dialog']:has-text('打招呼成功'), [role='dialog']:has-text('投递成功'), " +
                    ".ant-modal:has-text('沟通成功'), .ant-modal:has-text('打招呼成功'), .ant-modal:has-text('投递成功'), " +
                    ".ant-message:has-text('沟通成功'), .ant-message:has-text('打招呼成功'), .ant-message:has-text('投递成功'), " +
                    "[class*='toast']:has-text('沟通成功'), [class*='toast']:has-text('打招呼成功'), [class*='toast']:has-text('投递成功')"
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

    private String detectScopedChatFailure(Page targetPage) {
        try {
            // 严格限定在弹窗 / alert / AntD modal / message / notification / toast 容器内检测失败，绝不扫整页普通 div
            String containerSel = "[role='dialog'], [role='alert'], .ant-modal, .ant-modal-content, " +
                    ".ant-message, .ant-notification, [class*='modal'], [class*='dialog'], [class*='toast']";
            Locator containers = targetPage.locator(containerSel);
            int n = Math.min(containers.count(), 20);
            for (int i = 0; i < n; i++) {
                Locator el = containers.nth(i);
                if (!isVisibleSafe(el)) continue;
                String txt = el.textContent();
                if (txt == null || txt.isBlank()) continue;
                String compact = txt.trim().replaceAll("\\s+", " ");
                if (compact.contains("达到上限") || compact.contains("沟通次数已用完") || compact.contains("今日已达上限")) {
                    isLimit = true;
                    return "猎聘今日沟通次数已达上限";
                }
                if (compact.contains("简历不完整") || compact.contains("完善简历") || compact.contains("创建简历")
                        || compact.contains("无法沟通") || compact.contains("暂无法沟通")
                        || compact.contains("停止招聘") || compact.contains("职位已下线") || compact.contains("职位已关闭")
                        || compact.contains("已暂停招聘") || compact.contains("沟通失败") || compact.contains("投递失败")) {
                    return "猎聘提示未能发起沟通：" + (compact.length() > 60 ? compact.substring(0, 60) : compact);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void waitForChatOverlayBriefly(Page targetPage) {
        try {
            targetPage.waitForSelector(CHAT_HEADER, new Page.WaitForSelectorOptions().setTimeout(3000));
        } catch (Exception ignored) {
            PlaywrightUtil.sleep(1);
        }
    }

    private void closeChatOverlayIfPresent(Page targetPage) {
        try {
            Locator close = targetPage.locator(CHAT_CLOSE).first();
            if (close.count() > 0 && isVisibleSafe(close)) {
                PlaywrightUtil.sleep(1);
                close.click(new Locator.ClickOptions().setTimeout(3000));
            }
        } catch (Exception e) {
            log.debug("关闭猎聘聊天窗口时出现轻微异常（不影响沟通结果）: {}", e.getMessage());
        }
    }

    private void handleSearchApiResponse(Response response) {
        try {
            String url = response.url();
            if (url != null && response.status() == 200
                    && url.contains("com.liepin.searchfront4c.pc-search-job")
                    && !url.contains("com.liepin.searchfront4c.pc-search-job-cond-init")) {
                String contentType = null;
                try { contentType = response.headers().get("content-type"); } catch (Exception ignored) {}
                if (contentType == null || contentType.contains("application/json")) {
                    String text = response.text();
                    if (text != null && !text.isEmpty()) {
                        List<LiepinEntity> parsed = parseSearchApiJson(text);
                        if (!parsed.isEmpty()) {
                            lastPageApiEntities.clear();
                            lastPageApiEntities.addAll(parsed);
                            for (LiepinEntity e : parsed) {
                                if (e.getJobId() != null) {
                                    interceptedJobsById.put(e.getJobId(), e);
                                }
                            }
                            log.debug("拦截到猎聘搜索接口 {} 条岗位数据", parsed.size());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("解析猎聘搜索接口响应异常: {}", e.getMessage());
        }
    }

    /**
     * 纯静态解析猎聘 PC 搜索 JSON（支持 data.data.jobCardList 与 data.jobCardList），
     * 补齐 JSON 数组标签、融资阶段、商圈与招聘者活跃态，便于单测直接覆盖。
     */
    public static List<LiepinEntity> parseSearchApiJson(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        List<LiepinEntity> results = new ArrayList<>();
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json);
            JsonNode cardList = root.path("data").path("data").path("jobCardList");
            if (!cardList.isArray()) {
                cardList = root.path("data").path("jobCardList");
            }
            if (!cardList.isArray()) {
                return results;
            }
            for (JsonNode item : cardList) {
                JsonNode job = item.path("job");
                JsonNode comp = item.path("comp");
                JsonNode recruiter = item.path("recruiter");

                Long jobId = readLong(job.path("jobId"));
                if (jobId == null) continue;

                LiepinEntity entity = new LiepinEntity();
                entity.setJobId(jobId);
                entity.setJobTitle(readText(job.path("title")));
                entity.setJobLink(normalizeJobLink(readText(job.path("link"))));
                entity.setJobSalaryText(readText(job.path("salary")));
                String dq = readText(job.path("dq"));
                entity.setJobArea(dq);
                entity.setBusinessDistrict(extractDistrictFromDq(dq));
                entity.setJobEduReq(readText(job.path("requireEduLevel")));
                entity.setJobExpReq(readText(job.path("requireWorkYears")));
                entity.setJobPublishTime(readText(job.path("refreshTime")));

                // 岗位标签统一序列化为 JSON 数组字符串
                List<String> labelList = new ArrayList<>();
                JsonNode labelsNode = job.path("labels");
                if (labelsNode.isArray()) {
                    for (JsonNode lbl : labelsNode) {
                        String t = readText(lbl);
                        if (t != null && !labelList.contains(t)) {
                            labelList.add(t);
                        }
                    }
                }
                if (!labelList.isEmpty()) {
                    try {
                        entity.setJobLabels(OBJECT_MAPPER.writeValueAsString(labelList));
                    } catch (Exception ignored) {}
                }

                entity.setCompId(readLong(comp.path("compId")));
                entity.setCompName(readText(comp.path("compName")));
                entity.setCompIndustry(readText(comp.path("compIndustry")));
                entity.setCompScale(readText(comp.path("compScale")));
                entity.setFinancingStage(readText(comp.path("compStage")));

                entity.setHrId(readText(recruiter.path("recruiterId")));
                entity.setHrName(readText(recruiter.path("recruiterName")));
                entity.setHrTitle(readText(recruiter.path("recruiterTitle")));
                entity.setHrImId(readText(recruiter.path("imId")));
                String activeText = firstNonBlank(
                        readText(recruiter.path("imShowText")),
                        readText(recruiter.path("activeText")),
                        readText(recruiter.path("activeStatus")),
                        readText(recruiter.path("recruiterActiveText"))
                );
                if (activeText == null && recruiter.path("imStatus").asBoolean(false)) {
                    activeText = "在线";
                }
                if (activeText != null) {
                    entity.setHrActiveStatus(activeText);
                }
                if (recruiter.path("chatted").asBoolean(false)) {
                    entity.setDeliveryStatus("已投递");
                }

                results.add(entity);
            }
        } catch (Exception e) {
            log.debug("解析猎聘搜索 JSON 失败: {}", e.getMessage());
        }
        return results;
    }

    private void collectByKeyword(String keyword, ExecutionMode mode, boolean effectiveAutoDeliver) {
        String cleanKeyword = keyword == null ? "" : keyword.replace("\"", "").trim();
        if (cleanKeyword.isEmpty()) return;

        int maxScanForKeyword = mode == ExecutionMode.MONITOR_SCAN
                ? Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorScan(),
                        config.getMonitorMaxScan() != null ? config.getMonitorMaxScan() : LiepinConfig.DEFAULT_MONITOR_MAX_SCAN))
                : Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullScan(),
                        config.getFullMaxScan() != null ? config.getFullMaxScan() : LiepinConfig.DEFAULT_FULL_MAX_SCAN));
        int baseModeMaxPages = mode == ExecutionMode.MONITOR_SCAN ? 5 : 20;
        int modeMaxPages = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                ? Math.max(baseModeMaxPages, Math.min(500, (maxScanForKeyword + 19) / 20 + 2))
                : baseModeMaxPages;
        int scannedForKeyword = 0;
        int consecutiveEmptyPages = 0;

        try {
            lastPageApiEntities.clear();
            maxPage = modeMaxPages;
            String encodedKw = URLEncoder.encode(cleanKeyword, StandardCharsets.UTF_8);
            String targetUrl = getSearchUrl() + "&key=" + encodedKw;
            log.info("开始采集猎聘关键词: {} (mode={}, maxScan={}, autoDeliver={})",
                    cleanKeyword, mode, maxScanForKeyword, effectiveAutoDeliver);
            page.navigate(targetUrl, new Page.NavigateOptions()
                    .setTimeout(30_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            PlaywrightUtil.sleep(2);

            if (checkAndRecordBlock(page)) {
                log.warn("猎聘导航搜索页命中{}: {}", hitLoginExpired ? "登录失效" : "安全验证", safeUrl(page));
                return;
            }

            try {
                page.waitForSelector(PAGINATION_BOX, new Page.WaitForSelectorOptions().setTimeout(8000));
                Locator lis = page.locator(PAGINATION_BOX).locator("li");
                setMaxPage(lis, modeMaxPages);
            } catch (Exception ignored) {
                maxPage = Math.min(maxPage, modeMaxPages);
            }

            int pageLimit = Math.min(maxPage, modeMaxPages);
            for (int pageIdx = 0; pageIdx < pageLimit && scannedForKeyword < maxScanForKeyword; pageIdx++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                if (isBlocked()) {
                    return;
                }

                closeSubscribePopupIfPresent();

                sendProgress(String.format("正在采集「%s」第 %d 页（已扫 %d 岗）", cleanKeyword, pageIdx + 1, scannedCount),
                        pageIdx + 1, pageLimit);

                int remainingBudget = maxScanForKeyword == Integer.MAX_VALUE
                        ? Integer.MAX_VALUE
                        : Math.max(0, maxScanForKeyword - scannedForKeyword);
                int processed = collectCurrentPage(cleanKeyword, remainingBudget, effectiveAutoDeliver);
                if (processed < 0 || isBlocked() || stoppedByUser) {
                    break;
                }
                consecutiveEmptyPages = processed == 0 ? consecutiveEmptyPages + 1 : 0;
                if (consecutiveEmptyPages >= 2) {
                    log.warn("猎聘关键词【{}】连续两页未采到岗位，停止翻页", cleanKeyword);
                    break;
                }
                scannedForKeyword += processed;
                if (scannedForKeyword >= maxScanForKeyword) {
                    log.info("猎聘关键词【{}】已达本轮上限 {} 岗，结束翻页", cleanKeyword, maxScanForKeyword);
                    break;
                }

                PlaywrightUtil.sleep(2);
                if (checkAndRecordBlock(page)) {
                    break;
                }

                if (!clickNextPageIfAvailable()) {
                    break;
                }
                PlaywrightUtil.sleep(2);
                if (checkAndRecordBlock(page)) {
                    log.warn("猎聘翻页后命中{}: {}", hitLoginExpired ? "登录失效" : "安全验证", safeUrl(page));
                    break;
                }
            }
        } catch (Exception e) {
            log.error("采集猎聘关键词【{}】出现异常", cleanKeyword, e);
        }
    }

    private int collectCurrentPage(String keyword, int remainingBudget, boolean effectiveAutoDeliver) {
        try {
            // 先检测风控/登录页，再等待卡片挂载
            if (checkAndRecordBlock(page)) {
                return -1;
            }

            boolean cardsMounted = false;
            try {
                page.waitForSelector(
                        JOB_CARDS,
                        new Page.WaitForSelectorOptions()
                                .setState(WaitForSelectorState.ATTACHED)
                                .setTimeout(12_000)
                );
                cardsMounted = true;
            } catch (Exception waitEx) {
                if (checkAndRecordBlock(page)) {
                    return -1;
                }
                if (lastPageApiEntities.isEmpty()) {
                    log.warn("等待猎聘岗位卡片超时且未拦截到搜索接口数据: {}", waitEx.getMessage());
                    return 0;
                }
            }

            // 若接口数据尚未到达，短暂等待最多 3 秒
            if (lastPageApiEntities.isEmpty()) {
                try {
                    page.waitForResponse(r -> {
                        try {
                            String u = r.url();
                            return u != null && u.contains("com.liepin.searchfront4c.pc-search-job")
                                    && !u.contains("pc-search-job-cond-init") && r.status() == 200;
                        } catch (Exception ignored) { return false; }
                    }, new Page.WaitForResponseOptions().setTimeout(3000), () -> {});
                } catch (Exception ignored) {}
            }

            if (checkAndRecordBlock(page)) {
                return -1;
            }

            int cooldownHours = config.getMonitorDetailCooldownHours() != null
                    ? config.getMonitorDetailCooldownHours() : LiepinConfig.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
            LocalDateTime cooldownCutoff = LocalDateTime.now().minusHours(Math.max(1, cooldownHours));

            List<PageJob> pageJobs = new ArrayList<>();
            List<LiepinEntity> detailCandidates = new ArrayList<>();
            int processedCount = 0;

            Locator cards = page.locator(JOB_CARDS);
            int cardCount = cardsMounted ? cards.count() : 0;
            List<LiepinEntity> apiSnapshot = new ArrayList<>(lastPageApiEntities);

            if (cardCount > 0) {
                int limitCount = Math.min(cardCount, remainingBudget);
                log.info("猎聘当前页检测到 {} 卡片（接口 {} 条），本轮处理 {} 岗", cardCount, apiSnapshot.size(), limitCount);

                for (int i = 0; i < limitCount; i++) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }

                    Locator card = cards.nth(i);
                    Long cardJobId = extractJobIdFromCard(card);
                    LiepinEntity incoming = cardJobId != null ? interceptedJobsById.get(cardJobId) : null;
                    if (incoming == null && i < apiSnapshot.size()) {
                        LiepinEntity posCandidate = apiSnapshot.get(i);
                        if (cardJobId == null || cardJobId.equals(posCandidate.getJobId())) {
                            incoming = posCandidate;
                        }
                    }
                    if (incoming == null && cardJobId != null) {
                        incoming = extractFallbackCardEntity(card, cardJobId);
                    }
                    if (incoming == null || incoming.getJobId() == null) {
                        continue;
                    }

                    if (activeTrackId != null && activeTrackId > 0) {
                        incoming.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                                incoming.getTrackIdsJson(), activeTrackId));
                    }
                    applyActiveSourceFields(incoming);
                    LiepinService.UpsertObservationResult res =
                            liepinService.upsertObservedJob(incoming, keyword, initialBaselineRun);
                    if (res == null || res.entity() == null) continue;

                    processedCount++;
                    scannedCount++;
                    LiepinEntity saved = res.entity();
                    boolean ignoredOrClosed = Integer.valueOf(1).equals(saved.getUserIgnored())
                            || Integer.valueOf(1).equals(saved.getUserArchived())
                            || "CLOSED_CONFIRMED".equalsIgnoreCase(saved.getObservationStatus());

                    if (res.isNew()) {
                        newJobCount++;
                        if (saved.getJobId() != null) {
                            newJobIds.add(saved.getJobId());
                        }
                    } else {
                        listRefreshedCount++;
                        if (res.changed()) {
                            changeDetectedCount++;
                        }
                    }

                    boolean missingJd = isBlank(saved.getJobDescription()) && !isBlank(saved.getJobLink());
                    boolean eligibleForDetail = missingJd && !ignoredOrClosed
                            && (res.isNew() || saved.getLastDetailFetchedAt() == null || saved.getLastDetailFetchedAt().isBefore(cooldownCutoff));
                    if (eligibleForDetail) {
                        detailCandidates.add(saved);
                    }

                    String effStatus = Integer.valueOf(1).equals(saved.getDelivered())
                            ? "已投递" : (saved.getDeliveryStatus() != null ? saved.getDeliveryStatus() : "未投递");
                    Long verifiedCardJobId = cardJobId != null && cardJobId.equals(incoming.getJobId()) ? cardJobId : null;
                    pageJobs.add(new PageJob(
                            i,
                            saved.getJobId(),
                            saved.getJobTitle(),
                            saved.getCompName(),
                            effStatus,
                            ignoredOrClosed,
                            verifiedCardJobId
                    ));
                }
            } else if (!apiSnapshot.isEmpty()) {
                int limitCount = Math.min(apiSnapshot.size(), remainingBudget);
                log.info("猎聘卡片未挂载但接口返回 {} 条，直接按接口入库 {} 岗", apiSnapshot.size(), limitCount);
                for (int i = 0; i < limitCount; i++) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    LiepinEntity incoming = apiSnapshot.get(i);
                    if (activeTrackId != null && activeTrackId > 0) {
                        incoming.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                                incoming.getTrackIdsJson(), activeTrackId));
                    }
                    applyActiveSourceFields(incoming);
                    LiepinService.UpsertObservationResult res =
                            liepinService.upsertObservedJob(incoming, keyword, initialBaselineRun);
                    if (res == null || res.entity() == null) continue;
                    processedCount++;
                    scannedCount++;
                    LiepinEntity saved = res.entity();
                    boolean ignoredOrClosed = Integer.valueOf(1).equals(saved.getUserIgnored())
                            || Integer.valueOf(1).equals(saved.getUserArchived())
                            || "CLOSED_CONFIRMED".equalsIgnoreCase(saved.getObservationStatus());
                    if (res.isNew()) {
                        newJobCount++;
                        if (saved.getJobId() != null) newJobIds.add(saved.getJobId());
                    } else {
                        listRefreshedCount++;
                        if (res.changed()) changeDetectedCount++;
                    }
                    boolean missingJd = isBlank(saved.getJobDescription()) && !isBlank(saved.getJobLink());
                    if (missingJd && !ignoredOrClosed
                            && (res.isNew() || saved.getLastDetailFetchedAt() == null || saved.getLastDetailFetchedAt().isBefore(cooldownCutoff))) {
                        detailCandidates.add(saved);
                    }
                }
            }

            // 低风控受控详情补抓（在独立临时标签页执行）
            fetchDetailsWithinBudget(detailCandidates);

            // 若详情补抓期间触发安全验证、登录失效或手动停止，绝不进入当页自动沟通
            if (isBlocked() || stoppedByUser) {
                return -1;
            }

            // 仅当双保险确认开启「自动沟通」时，才执行列表「聊一聊」（跳过已投 / 已忽略 / 已归档 / 已停招 / 无法核实 ID 的卡片）
            if (effectiveAutoDeliver && !pageJobs.isEmpty()) {
                int dailyCap = config.getDailyDeliverLimit() != null
                        ? config.getDailyDeliverLimit()
                        : LiepinConfig.DEFAULT_DAILY_DELIVER_LIMIT;

                for (PageJob pj : pageJobs) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    if (isBlocked() || checkAndRecordBlock(page)) {
                        return -1;
                    }
                    if ("已投递".equals(pj.deliveryStatus()) || pj.skipAutoDeliver() || pj.verifiedCardJobId() == null) {
                        continue;
                    }

                    ElementHandle card = safeElementHandle(resolveVerifiedCardForJob(pj.index(), pj.verifiedCardJobId()));
                    if (card == null) {
                        log.debug("猎聘自动沟通前未核对到与 jobId={} 一致的卡片，安全跳过", pj.jobId());
                        continue;
                    }

                    ElementHandle clickedHandle = null;
                    try {
                        // 卡片可能在悬停时重排。标记具体节点，让后续查找始终限于这张卡片。
                        String cardToken = UUID.randomUUID().toString();
                        card.evaluate("(element, token) => element.dataset.zeqiChatCard = token", cardToken);
                        Locator currentJobCard = page.locator("[data-zeqi-chat-card='" + cardToken + "']");
                        if (!pj.verifiedCardJobId().equals(extractJobIdFromCard(currentJobCard))) continue;
                        scrollAndHoverCard(currentJobCard);
                        if (shouldStop()) {
                            stoppedByUser = true;
                            return -1;
                        }
                        if (!pj.verifiedCardJobId().equals(extractJobIdFromCard(currentJobCard))) continue;

                        Locator button = findCardChatButton(currentJobCard);
                        if (button == null) continue;
                        String btnText = safeStr(button.textContent()).trim();

                        if (btnText.contains("继续聊") || btnText.contains("已沟通")) {
                            // 仅同步官网已有历史沟通状态，绝不写入今天 delivered_at 以免占用今日新沟通额度
                            if (pj.jobId() != null) {
                                liepinService.syncAlreadyDelivered(pj.jobId());
                            }
                            continue;
                        }
                        if (!btnText.contains("聊一聊")) {
                            continue;
                        }

                        closeChatOverlayIfPresent(page);
                        boolean chatOverlayPreExisting = isChatOverlayVisible(page);
                        clickedHandle = safeElementHandle(button);
                        if (clickedHandle == null) continue;
                        clickedHandle.scrollIntoViewIfNeeded();
                        if (shouldStop()) {
                            stoppedByUser = true;
                            return -1;
                        }
                        if (!pj.verifiedCardJobId().equals(extractJobIdFromCard(currentJobCard))) continue;
                        if (!liepinService.reserveDeliverAttempt(dailyCap)) {
                            isLimit = true;
                            log.info("猎聘自动沟通尝试已达今日自定义上限 {}", dailyCap);
                            return -1;
                        }
                        if (shouldStop()) {
                            stoppedByUser = true;
                            return -1;
                        }
                        if (!pj.verifiedCardJobId().equals(extractJobIdFromCard(currentJobCard))) continue;

                        clickedHandle.click(new ElementHandle.ClickOptions().setTimeout(8000));
                        waitForChatOverlayBriefly(page);

                        Locator receiptScope = pj.verifiedCardJobId().equals(extractJobIdFromCard(currentJobCard)) ? currentJobCard : null;
                        ChatOutcome outcome = evaluateChatOutcome(page, null, clickedHandle, receiptScope, chatOverlayPreExisting);
                        if (isBlocked() || isLimit) {
                            return -1;
                        }
                        if (outcome.state() == ChatState.CONFIRMED_SUCCESS) {
                            closeChatOverlayIfPresent(page);
                            if (pj.jobId() != null) {
                                liepinService.markDelivered(pj.jobId());
                            }
                            deliveredCount++;
                        } else {
                            log.info("猎聘批量沟通未确认成功（state={}，跳过标记已投但已计入当日安全尝试上限）：{} - {}，原因：{}",
                                    outcome.state(), pj.companyName(), pj.jobTitle(), outcome.message());
                        }
                    } catch (Exception clickEx) {
                        log.warn("猎聘自动沟通点击失败，跳过岗位 {}: {}", pj.jobTitle(), clickEx.getMessage());
                    } finally {
                        if (clickedHandle != null) {
                            try { clickedHandle.dispose(); } catch (Exception ignored) {}
                        }
                        try { card.evaluate("element => delete element.dataset.zeqiChatCard"); } catch (Exception ignored) {}
                        try { card.dispose(); } catch (Exception ignored) {}
                    }
                }
            }

            return processedCount;
        } catch (Exception e) {
            log.error("采集猎聘当前页失败", e);
            return -1;
        }
    }

    private void fetchDetailsWithinBudget(List<LiepinEntity> candidates) {
        if (candidates == null || candidates.isEmpty() || page == null) return;
        int dailyCap = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config.getMonitorDailyDetailLimit(), true);
        int rawRoundCap = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? (config.getMonitorDetailClickLimit() != null ? config.getMonitorDetailClickLimit() : LiepinConfig.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT)
                : (config.getFullDetailClickLimit() != null ? config.getFullDetailClickLimit() : LiepinConfig.DEFAULT_FULL_DETAIL_CLICK_LIMIT);
        int maxAllowedRound = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorDetailClickLimit()
                : com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullDetailClickLimit();
        int roundCap = Math.max(0, Math.min(rawRoundCap, Math.min(maxAllowedRound, dailyCap)));
        if (roundCap <= 0 || dailyCap <= 0) return;

        for (LiepinEntity job : candidates) {
            if (shouldStop() || isBlocked()) break;
            if (detailClickedCount >= roundCap) break;
            String link = normalizeJobLink(job.getJobLink());
            if (job.getJobId() == null || isBlank(link)) continue;

            if (detailClickedCount > 0) {
                // 详情页补抓保留拟人间隔（2.5~4.0s），避免连续高频新开标签页触发猎聘滑块验证
                PlaywrightUtil.sleepMs(2500L + java.util.concurrent.ThreadLocalRandom.current().nextInt(1500));
                if (shouldStop() || isBlocked()) break;
            }
            if (!liepinService.reserveDetailAttempt(dailyCap)) break;
            detailClickedCount++;
            boolean updated = false;
            Page detailPage = null;
            try {
                detailPage = page.context().newPage();
                detailPage.navigate(link, new Page.NavigateOptions()
                        .setTimeout(20_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                try {
                    detailPage.waitForSelector(
                            "dd[data-selector='job-intro-content'], .job-intro-container dd, .job-description",
                            new Page.WaitForSelectorOptions().setTimeout(5_000));
                } catch (Exception ignored) {
                    PlaywrightUtil.sleep(1);
                }

                if (checkAndRecordBlock(detailPage)) {
                    log.warn("猎聘详情页触发{}，停止本轮详情补抓与自动沟通", hitLoginExpired ? "登录失效" : "安全验证");
                    break;
                }

                updated = enrichDetailFromCurrentPage(detailPage, job.getJobId());
                if (!updated) {
                    log.warn("猎聘详情页已打开但未提取到有效 JD/简介 (jobId={}, url={})", job.getJobId(), safeUrl(detailPage));
                }
            } catch (Exception e) {
                log.warn("补抓猎聘岗位详情失败 (jobId={}): {}", job.getJobId(), e.getMessage());
            } finally {
                if (!updated && !isBlocked()) {
                    try { liepinService.touchDetailAttempted(job.getJobId()); } catch (Exception ex) {
                        log.warn("标记猎聘详情补抓尝试时间失败 (jobId={}): {}", job.getJobId(), ex.getMessage());
                    }
                }
                if (detailPage != null) {
                    try { detailPage.close(); } catch (Exception ignored) {}
                }
            }
        }
    }

    public record ParsedLiepinDetail(
            String jobDescription,
            String companyAddress,
            String introduce,
            String welfareLabelsJson,
            String compIndustry,
            String compScale,
            String financingStage
    ) {}

    private static final Pattern LIEPIN_LABEL_BOX_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*\\blabel-box\\b[^\"']*[\"'][^>]*>\\s*<span[^>]*class=[\"'][^\"']*\\blabel\\b[^\"']*[\"'][^>]*>(.*?)</span>\\s*<span[^>]*class=[\"'][^\"']*\\btext\\b[^\"']*[\"'][^>]*>(.*?)</span>"
    );
    private static final Pattern LIEPIN_DESC_DD_PATTERN = Pattern.compile(
            "(?is)<dd[^>]*data-selector=[\"']job-intro-content[\"'][^>]*>(.*?)</dd>"
    );
    private static final Pattern LIEPIN_WELFARE_BLOCK_PATTERN = Pattern.compile(
            "(?is)<section[^>]*class=[\"'][^\"']*\\bjob-apply-container-desc\\b[^\"']*[\"'][^>]*>(.*?)</section>"
    );
    private static final Pattern LIEPIN_SPAN_PATTERN = Pattern.compile(
            "(?is)<span[^>]*>(.*?)</span>"
    );
    private static final Pattern LIEPIN_COMP_INTRO_PATTERN = Pattern.compile(
            "(?is)<(?:section|div)[^>]*class=[\"'][^\"']*\\bcompany-intro-container\\b[^\"']*[\"'][^>]*>.*?<div[^>]*class=[\"'][^\"']*\\binner-box\\b[^\"']*[\"'][^>]*>(.*?)</div>"
    );

    /**
     * 纯静态解析猎聘 2026 新版详情页 HTML（提取 JD、.company-other 精确职位地址/行业/规模/融资、.register-info 注册信息与福利标签）。
     */
    public static ParsedLiepinDetail parseDetailHtml(String html) {
        if (isBlank(html)) {
            return new ParsedLiepinDetail(null, null, null, null, null, null, null);
        }
        String jd = null;
        Matcher jdMatcher = LIEPIN_DESC_DD_PATTERN.matcher(html);
        if (jdMatcher.find()) {
            jd = cleanJobDescription(stripHtmlTags(jdMatcher.group(1)));
        }

        String address = null;
        String industry = null;
        String scale = null;
        String financing = null;
        String regTime = null;
        String regCapital = null;

        Matcher boxMatcher = LIEPIN_LABEL_BOX_PATTERN.matcher(html);
        while (boxMatcher.find()) {
            String key = stripHtmlTags(boxMatcher.group(1)).replaceAll("[：:\\s]+", "");
            String val = stripHtmlTags(boxMatcher.group(2));
            if (isBlank(key) || isBlank(val)) continue;
            if ((key.contains("职位地址") || key.contains("办公地址") || key.contains("工作地址") || key.contains("公司地址")) && address == null) {
                address = val;
            } else if (key.contains("企业行业") && industry == null) {
                industry = val;
            } else if ((key.contains("人数规模") || key.contains("企业规模") || key.contains("公司规模")) && scale == null) {
                scale = val;
            } else if (key.contains("融资阶段") && financing == null) {
                financing = val;
            } else if (key.contains("注册时间") && regTime == null) {
                regTime = val;
            } else if (key.contains("注册资本") && regCapital == null) {
                regCapital = val;
            }
        }

        String introduce = null;
        Matcher introMatcher = LIEPIN_COMP_INTRO_PATTERN.matcher(html);
        if (introMatcher.find()) {
            introduce = cleanCompanyIntroduce(stripHtmlTags(introMatcher.group(1)));
        }
        introduce = appendRegisterSummary(introduce, regTime, regCapital);

        LinkedHashSet<String> tags = new LinkedHashSet<>();
        Matcher wfBlock = LIEPIN_WELFARE_BLOCK_PATTERN.matcher(html);
        if (wfBlock.find()) {
            Matcher sp = LIEPIN_SPAN_PATTERN.matcher(wfBlock.group(1));
            while (sp.find() && tags.size() < 20) {
                String t = stripHtmlTags(sp.group(1));
                if (!isBlank(t) && t.length() <= 20) {
                    tags.add(t);
                }
            }
        }
        String welfareJson = null;
        if (!tags.isEmpty()) {
            try {
                welfareJson = OBJECT_MAPPER.writeValueAsString(new ArrayList<>(tags));
            } catch (Exception ignored) {}
        }
        return new ParsedLiepinDetail(jd, address, introduce, welfareJson, industry, scale, financing);
    }

    private static String appendRegisterSummary(String introduce, String regTime, String regCapital) {
        List<String> parts = new ArrayList<>();
        if (!isBlank(regTime) && (introduce == null || !introduce.contains(regTime))) {
            parts.add("注册时间：" + regTime.trim());
        }
        if (!isBlank(regCapital) && (introduce == null || !introduce.contains(regCapital))) {
            parts.add("注册资本：" + regCapital.trim());
        }
        if (parts.isEmpty()) return introduce;
        String meta = String.join("｜", parts);
        return isBlank(introduce) ? meta : (introduce + "\n" + meta);
    }

    private static String stripHtmlTags(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("(?is)<br\\s*/?>", "\n")
                .replaceAll("(?is)<[^>]+>", " ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replaceAll("[ \\t\\r\\f]+", " ")
                .replaceAll("\\n\\s*\\n+", "\n")
                .trim();
    }

    private boolean enrichDetailFromCurrentPage(Page detailPage, Long jobId) {
        if (detailPage == null || jobId == null || liepinService == null) return false;
        ParsedLiepinDetail htmlParsed = new ParsedLiepinDetail(null, null, null, null, null, null, null);
        try {
            htmlParsed = parseDetailHtml(detailPage.content());
        } catch (Exception ignored) {}

        String jd = null;
        for (String selector : new String[] {
                "dd[data-selector='job-intro-content']",
                ".job-intro-container dd",
                "[class*='job-intro-content']",
                ".job-description",
                ".paragraph-box",
                "section.job-intro-container"}) {
            jd = cleanJobDescription(extractFirstText(detailPage, selector));
            if (jd != null) break;
        }
        if (isBlank(jd)) jd = htmlParsed.jobDescription();

        String address = htmlParsed.companyAddress();
        if (isBlank(address)) {
            address = extractCompanyOtherValue(detailPage, "职位地址", "办公地址", "工作地址", "公司地址");
        }
        if (isBlank(address)) {
            address = extractFirstText(detailPage,
                    "[class*='company-address']",
                    "[class*='work-addr']",
                    ".company-info-container [class*='address']",
                    "section.company-info-container [class*='address']");
        }

        String introduce = cleanCompanyIntroduce(extractFirstText(detailPage,
                ".company-intro-container .inner-box",
                "section.company-intro-container .inner-box",
                "[class*='company-intro'] [class*='desc']",
                ".company-introduction",
                "section.company-intro-container"));
        if (isBlank(introduce)) {
            introduce = htmlParsed.introduce();
        } else {
            String regTime = extractCompanyOtherValue(detailPage, "注册时间");
            String regCapital = extractCompanyOtherValue(detailPage, "注册资本");
            introduce = appendRegisterSummary(introduce, regTime, regCapital);
        }

        String welfareLabelsJson = extractWelfareLabelsJson(detailPage);
        if (isBlank(welfareLabelsJson)) welfareLabelsJson = htmlParsed.welfareLabelsJson();

        String industry = firstNonBlank(htmlParsed.compIndustry(), extractCompanyOtherValue(detailPage, "企业行业"));
        String scale = firstNonBlank(htmlParsed.compScale(), extractCompanyOtherValue(detailPage, "人数规模", "公司规模"));
        String financing = firstNonBlank(htmlParsed.financingStage(), extractCompanyOtherValue(detailPage, "融资阶段"));

        if (isBlank(jd) && isBlank(address) && isBlank(introduce) && isBlank(welfareLabelsJson)
                && isBlank(industry) && isBlank(scale) && isBlank(financing)) {
            return false;
        }
        if (isBlank(industry) && isBlank(scale) && isBlank(financing)) {
            liepinService.updateDetailFields(jobId, jd, address, introduce, welfareLabelsJson);
        } else {
            liepinService.updateDetailFields(jobId, jd, address, introduce, welfareLabelsJson, industry, scale, financing);
        }
        return true;
    }

    private String extractCompanyOtherValue(Page detailPage, String... labelKeywords) {
        if (detailPage == null || labelKeywords == null || labelKeywords.length == 0) return null;
        try {
            Locator boxes = detailPage.locator(".company-other .label-box, .register-info .label-box");
            int n = Math.min(boxes.count(), 20);
            for (int i = 0; i < n; i++) {
                Locator box = boxes.nth(i);
                String label = box.locator(".label").count() > 0 ? box.locator(".label").first().textContent() : "";
                if (isBlank(label)) continue;
                String cleanLabel = label.replaceAll("[：:\\s]+", "");
                for (String kw : labelKeywords) {
                    if (cleanLabel.contains(kw)) {
                        String text = box.locator(".text").count() > 0 ? box.locator(".text").first().textContent() : null;
                        if (!isBlank(text)) return text.trim();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static String cleanJobDescription(String raw) {
        if (isBlank(raw)) return null;
        String cleaned = raw.trim().replaceFirst("^(?:(?:职位描述|岗位职责)[\\s：:]*)+", "").trim();
        return cleaned.length() >= 15 ? cleaned : null;
    }

    public static String cleanCompanyIntroduce(String raw) {
        if (isBlank(raw)) return null;
        String cleaned = raw.trim()
                .replaceFirst("^公司简介\\s*", "")
                .replaceFirst("\\s*(查看全部|收起)\\s*$", "")
                .trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    private String extractWelfareLabelsJson(Page detailPage) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        try {
            Locator items = detailPage.locator("section.job-apply-container-desc span, section.job-apply-container-desc li, .job-apply-container-desc span");
            int count = Math.min(items.count(), 20);
            for (int i = 0; i < count; i++) {
                String t = items.nth(i).textContent();
                if (!isBlank(t) && t.trim().length() <= 20) {
                    tags.add(t.trim());
                }
            }
            if (tags.isEmpty()) {
                String raw = extractFirstText(detailPage, "section.job-apply-container-desc", ".job-apply-container-desc");
                if (!isBlank(raw)) {
                    for (String part : raw.split("[\\s,，、/|]+")) {
                        String trimmed = part.trim();
                        if (!trimmed.isEmpty() && trimmed.length() <= 20) {
                            tags.add(trimmed);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        if (tags.isEmpty()) return null;
        try {
            return OBJECT_MAPPER.writeValueAsString(new ArrayList<>(tags));
        } catch (Exception ignored) {
            return null;
        }
    }

    private String extractFirstText(Page targetPage, String... selectors) {
        for (String sel : selectors) {
            try {
                Locator loc = targetPage.locator(sel).first();
                if (loc.count() > 0) {
                    String txt = loc.textContent();
                    if (txt != null && !txt.trim().isEmpty()) {
                        return txt.trim();
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private void scrollAndHoverCard(Locator currentJobCard) {
        try {
            currentJobCard.scrollIntoViewIfNeeded();
        } catch (Exception ignored) {}
        String[] hrSelectors = {
                ".recruiter-info-box",
                ".recruiter-info, .hr-info, .contact-info",
                "[class*='recruiter'], [class*='hr-'], [class*='contact']",
                ".job-card-footer, .card-footer"
        };
        Locator hrArea = null;
        for (String selector : hrSelectors) {
            try {
                Locator temp = currentJobCard.locator(selector);
                if (temp.count() > 0 && isVisibleSafe(temp.first())) {
                    hrArea = temp.first();
                    break;
                }
            } catch (Exception ignored) {}
        }
        if (hrArea == null) hrArea = currentJobCard;
        try {
            if (isVisibleSafe(hrArea)) {
                hrArea.hover(new Locator.HoverOptions().setTimeout(4000));
            }
        } catch (Exception ignored) {}
    }

    private Locator findCardChatButton(Locator currentJobCard) {
        String[] buttonSelectors = {
                "button:has-text('聊一聊')",
                "button:has-text('继续聊')",
                "button.ant-btn.ant-btn-primary.ant-btn-round",
                "button[class*='ant-btn'][class*='primary']",
                "button[class*='chat'], button[class*='talk']",
                "button"
        };
        Locator fallback = null;
        for (String selector : buttonSelectors) {
            try {
                Locator btns = currentJobCard.locator(selector);
                int n = Math.min(btns.count(), 6);
                for (int j = 0; j < n; j++) {
                    Locator btn = btns.nth(j);
                    if (!isVisibleSafe(btn)) continue;
                    String text = btn.textContent();
                    if (text == null || text.trim().isEmpty()) continue;
                    if (text.contains("聊一聊")) return btn;
                    if ((text.contains("继续聊") || text.contains("已沟通")) && fallback == null) {
                        fallback = btn;
                    }
                }
            } catch (Exception ignored) {}
        }
        return fallback;
    }

    private LiepinEntity extractFallbackCardEntity(Locator card, Long jobId) {
        LiepinEntity e = new LiepinEntity();
        e.setJobId(jobId);
        try {
            Locator link = card.locator("a[href*='/job/']").first();
            if (link.count() > 0) {
                e.setJobLink(normalizeJobLink(link.getAttribute("href")));
                String t = link.textContent();
                if (t != null && !t.isBlank()) e.setJobTitle(t.trim());
            }
        } catch (Exception ignored) {}
        return e;
    }

    private boolean clickNextPageIfAvailable() {
        try {
            Locator paginationBox = page.locator(PAGINATION_BOX);
            Locator nextLi = paginationBox.locator(NEXT_PAGE);
            if (nextLi.count() > 0) {
                String cls = nextLi.first().getAttribute("class");
                boolean disabled = cls != null && cls.contains("ant-pagination-disabled");
                if (!disabled) {
                    lastPageApiEntities.clear();
                    Locator btn = nextLi.first().locator("button.ant-pagination-item-link");
                    if (btn.count() > 0) {
                        btn.first().click();
                    } else {
                        nextLi.first().click();
                    }
                    return true;
                }
            }
        } catch (Exception e) {
            log.debug("猎聘翻页失败或已到末页: {}", e.getMessage());
        }
        return false;
    }

    private void closeSubscribePopupIfPresent() {
        try {
            Locator closeBtn = page.locator(SUBSCRIBE_CLOSE_BTN).first();
            if (closeBtn.count() > 0 && isVisibleSafe(closeBtn)) {
                closeBtn.click();
            }
        } catch (Exception ignored) {}
    }

    private String getSearchUrl() {
        StringBuilder sb = new StringBuilder("https://www.liepin.com/zhaopin/?");
        if (config.getCityCode() != null && !config.getCityCode().isBlank()) {
            sb.append("city=").append(config.getCityCode().trim()).append("&");
            sb.append("dq=").append(config.getCityCode().trim()).append("&");
        }
        if (config.getSalary() != null && !config.getSalary().isBlank()) {
            sb.append("salary=").append(URLEncoder.encode(config.getSalary().trim(), StandardCharsets.UTF_8)).append("&");
        }
        sb.append("currentPage=0");
        return sb.toString();
    }

    private void setMaxPage(Locator lis, int cap) {
        try {
            int count = lis.count();
            if (count >= 2) {
                String pageText = lis.nth(count - 2).textContent();
                int parsed = Integer.parseInt(pageText.trim());
                if (parsed >= 1) {
                    maxPage = Math.min(parsed, cap);
                }
            }
        } catch (Exception ignored) {}
    }

    /**
     * 按预期 jobId 核验并定位当前页对应 DOM 卡片：先验原下标，若 DOM 重排则按 ID 扫描整页，绝不对未核实卡片发起沟通。
     */
    Locator resolveVerifiedCardForJob(int expectedIndex, Long expectedJobId) {
        if (page == null || expectedJobId == null) return null;
        try {
            Locator cards = page.locator(JOB_CARDS);
            int total = cards.count();
            if (expectedIndex >= 0 && expectedIndex < total) {
                Locator direct = cards.nth(expectedIndex);
                Long actualId = extractJobIdFromCard(direct);
                if (expectedJobId.equals(actualId)) {
                    return direct;
                }
            }
            for (int i = 0; i < total; i++) {
                if (i == expectedIndex) continue;
                Locator candidate = cards.nth(i);
                Long actualId = extractJobIdFromCard(candidate);
                if (expectedJobId.equals(actualId)) {
                    return candidate;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    boolean isSecurityOrLoginPage(Page targetPage) {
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
        // 仅检查 host + path，剔除 query 参数（避免搜索关键词包含 verify/login 等词误判为风控）
        String hostAndPath = stripQueryAndFragment(safeUrl(targetPage)).toLowerCase(Locale.ROOT);
        if (hostAndPath.contains("captcha")
                || hostAndPath.contains("sec.liepin.com")
                || hostAndPath.contains("antispider")
                || hostAndPath.contains("verify")) {
            return DeliveryBlock.VERIFICATION_REQUIRED;
        }
        boolean loginUrl = hostAndPath.contains("passport.liepin.com")
                || hostAndPath.contains("/login")
                || hostAndPath.contains("/signin");
        try {
            Locator block = targetPage.locator(
                    ".geetest_panel, .nc-container, [class*='captcha-modal'], [class*='verify-dialog'], " +
                    "iframe[src*='captcha'], iframe[src*='turing']"
            ).first();
            if (block.count() > 0 && isVisibleSafe(block)) {
                return DeliveryBlock.VERIFICATION_REQUIRED;
            }
            Locator login = targetPage.locator("[class*='login-modal']").first();
            if (login.count() > 0 && isVisibleSafe(login)) {
                return DeliveryBlock.LOGIN_REQUIRED;
            }
        } catch (Exception ignored) {}
        return loginUrl ? DeliveryBlock.LOGIN_REQUIRED : DeliveryBlock.NONE;
    }

    static String stripQueryAndFragment(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        int cut = url.length();
        if (q >= 0 && q < cut) cut = q;
        if (h >= 0 && h < cut) cut = h;
        return url.substring(0, cut);
    }

    private Long extractJobIdFromCard(Locator card) {
        try {
            Locator chatBox = card.locator("[data-tlg-elem-id='c_pc_search_job_listcard_chat_btn']");
            if (chatBox.count() > 0) {
                String chatExt = chatBox.first().getAttribute("data-tlg-ext");
                if (chatExt != null && !chatExt.isEmpty()) {
                    String decoded = URLDecoder.decode(chatExt, StandardCharsets.UTF_8);
                    Long id = readLong(OBJECT_MAPPER.readTree(decoded).path("jobId"));
                    if (id != null) return id;
                }
            }
        } catch (Exception ignored) {}
        try {
            String ext = card.getAttribute("data-tlg-ext");
            if (ext != null && !ext.isEmpty()) {
                try {
                    String decoded = URLDecoder.decode(ext, StandardCharsets.UTF_8);
                    Long id = readLong(OBJECT_MAPPER.readTree(decoded).path("jobId"));
                    if (id != null) return id;
                } catch (Exception ignored) {}
            }
            String scm = card.getAttribute("data-tlg-scm");
            if (scm != null) {
                Matcher m = JOB_ID_SCM_PATTERN.matcher(scm);
                if (m.find()) return Long.parseLong(m.group(1));
            }
            Locator jobAnchor = card.locator("a[href*='/job/']").first();
            if (jobAnchor.count() > 0) {
                String href = jobAnchor.getAttribute("href");
                if (href != null) {
                    Matcher m = JOB_ID_URL_PATTERN.matcher(href);
                    if (m.find()) return Long.parseLong(m.group(1));
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private RunSummary buildSummary() {
        return new RunSummary(
                scannedCount,
                newJobCount,
                0,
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

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private void info(String msg) {
        sendProgress(msg, null, null);
    }

    private void sendProgress(String msg, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.onProgress(msg, current, total);
        } else {
            log.info(msg);
        }
    }

    private static boolean isVisibleSafe(Locator loc) {
        try {
            return loc != null && loc.isVisible();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String safeUrl(Page p) {
        try {
            return p != null && p.url() != null ? p.url() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String safeDeliveryStatus(LiepinEntity entity) {
        if (entity == null) return "未投递";
        if (Integer.valueOf(1).equals(entity.getDelivered())) return "已投递";
        return isBlank(entity.getDeliveryStatus()) ? "未投递" : entity.getDeliveryStatus();
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (!isBlank(v)) return v.trim();
        }
        return null;
    }

    public static String normalizeJobLink(String raw) {
        if (isBlank(raw)) return null;
        String trimmed = raw.trim();
        if (trimmed.startsWith("//")) return "https:" + trimmed;
        if (trimmed.startsWith("/")) return "https://www.liepin.com" + trimmed;
        return trimmed;
    }

    public static String extractDistrictFromDq(String dq) {
        if (isBlank(dq)) return null;
        String[] parts = dq.trim().split("[-·\\s]+");
        if (parts.length >= 2 && !parts[1].isBlank()) {
            return parts[1].trim();
        }
        return null;
    }

    private static String readText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String v = node.asText();
        return (v == null || v.trim().isEmpty()) ? null : v.trim();
    }

    private static Long readLong(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        try {
            if (node.isNumber()) {
                long v = node.asLong();
                return v == 0 ? null : v;
            }
            if (node.isTextual()) {
                String t = node.asText();
                if (t == null || t.isBlank()) return null;
                long v = Long.parseLong(t.trim());
                return v == 0 ? null : v;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String formatDuration(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        long min = sec / 60L;
        long rem = sec % 60L;
        return min > 0 ? String.format("%d分%d秒", min, rem) : String.format("%d秒", rem);
    }
}
