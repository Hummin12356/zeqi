package com.zeqi.worker.job51;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.service.Job51Service;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.JobUtils;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.Getter;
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
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 51job（前程无忧）采集与投递执行器（Phase 5-B3 加固版）。
 * <p>
 * 默认采用安全纯采集模式（autoDeliver = false，不自动点击申请按钮）：
 * - 拦截 /api/job/search-pc JSON 提取富元数据（JSON 数组标签、公司性质/融资、商圈、经纬度与 HR 信息）；
 * - 接入观测生命周期 Upsert、复扫异动日志与 PlatformAttemptBudget 持久化日预算；
 * - 支持增量快扫（MONITOR_SCAN）与全量采集（FULL_DELIVERY），在独立临时标签页按预算/冷却轻量补抓详情 JD；
 * - 单岗申请（deliverSingleJob）与批量自动申请共用精确三态回执核验、卡片节点身份绑定与滚动后停止守卫。
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Job51 {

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
            int failedKeywordCount,
            String lastError,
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
                int failedKeywordCount,
                String lastError,
                Map<Long, List<Long>> newJobIdsByTrack
        ) {
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, listRefreshedCount, detailClickedCount, changeDetectedCount, hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, failedKeywordCount, lastError, newJobIdsByTrack, false);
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
                List<Long> newJobIds,
                int failedKeywordCount,
                String lastError
        ) {
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, listRefreshedCount, detailClickedCount, changeDetectedCount, hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, failedKeywordCount, lastError, Map.of(), false);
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
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    listRefreshedCount, detailClickedCount, changeDetectedCount,
                    hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, 0, null);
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
            boolean cardIdVerified
    ) {}

    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String BASE_URL = "https://we.51job.com/pc/search?";
    private static final String CARD_SELECTORS = "div.joblist-item, div.j_joblist > div.e, div.sensors_exposure";
    private static final String[] CARD_SELECTOR_PRIORITY = {
            "div.joblist-item",
            "div.j_joblist > div.e",
            "div.sensors_exposure"
    };
    private static final Pattern JOB_ID_PARAM_PATTERN = Pattern.compile("[?&]jobId=(\\d+)");
    private static final Pattern JOB_ID_HTML_PATTERN = Pattern.compile("/(\\d+)\\.html");
    private static final String APPLY_SUCCESS_TEXT = "(?<!未)(?<!不)(?<!没有)(?<!未能)(?<!无法)(?:投递成功|申请成功)";
    private static final Pattern APPLY_SUCCESS_PATTERN = Pattern.compile(APPLY_SUCCESS_TEXT);
    private static final Pattern SUCCESS_COUNT_PATTERN = Pattern.compile(
            "(\\d+)\\s*[个份条]?\\s*" + APPLY_SUCCESS_TEXT
                    + "|" + APPLY_SUCCESS_TEXT
                    + "[\\s:：]*(?:了[\\s:：]*)?(?:(?:共计|共|计|岗位数|职位数|数量)[\\s:：]*)?(\\d+)");
    private static final Pattern APPLY_CONFIRMATION_TEXT = Pattern.compile(
            "(?:确认|确定|是否|继续)[^，。！？；\\r\\n]{0,18}"
                    + "(?:(?:投递|申请)(?!设置|记录|历史|偏好)|提交简历|发送简历)"
                    + "|(?:投递|申请)(?:确认|(?:该|此|当前|本)?(?:职位|岗位))"
                    + "|(?:投递|提交|发送)\\s*(?:默认|当前|这份|您的)?\\s*简历");

    @Setter
    private Page page;

    @Setter
    private Job51Config config;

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

    private final Job51Service job51Service;

    @Getter
    private int currentPageNum = 0;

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
    private int failedKeywordCount = 0;
    private String lastScanError = null;
    private boolean initialBaselineRun = false;
    private final List<Long> newJobIds = new ArrayList<>();
    private final Set<String> processedRequestIds = ConcurrentHashMap.newKeySet();
    private final List<Job51Entity> lastPageApiEntities = new CopyOnWriteArrayList<>();
    private final Map<Long, Job51Entity> interceptedJobsById = new ConcurrentHashMap<>();

    public void prepare() {
        currentPageNum = 0;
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
        failedKeywordCount = 0;
        lastScanError = null;
        newJobIds.clear();
        processedRequestIds.clear();
        lastPageApiEntities.clear();
        interceptedJobsById.clear();
        activeSourceExpectId = null;
        activeSourceExpectLabel = null;
        long todayDelivered = 0L;
        long todayAttempts = 0L;
        long todayDetails = 0L;
        if (job51Service != null) {
            try {
                todayDelivered = job51Service.countTodayDeliveredJobs();
                todayAttempts = job51Service.countTodayDeliverAttempts();
                todayDetails = job51Service.countTodayDetailFetches();
                initialBaselineRun = job51Service.countAllJobs() == 0;
            } catch (Exception e) {
                log.debug("初始化 51job 当日统计失败: {}", e.getMessage());
            }
        }
        log.info("51job 准备工作完成（autoDeliver={}，今日已投={}，今日尝试={}，今日详情={}）",
                config != null && Boolean.TRUE.equals(config.getAutoDeliver()),
                todayDelivered, todayAttempts, todayDetails);
    }

    /** 兼容旧调用，返回本轮确认投递数量 */
    public int execute() {
        return execute(ExecutionMode.FULL_DELIVERY, null).deliveredCount();
    }

    public RunSummary execute(ExecutionMode mode) {
        return execute(mode, null);
    }

    /**
     * 按指定模式执行 51job 采集/投递任务并返回完整运行汇总。
     *
     * @param requestedAutoDeliver 可选显式模式覆盖；当为 false 时即使库里开启了自动投递，也严格执行纯采集（双保险）
     */
    public RunSummary execute(ExecutionMode mode, Boolean requestedAutoDeliver) {
        if (page == null) {
            throw new IllegalStateException("Job51.page 未设置");
        }
        if (config == null) {
            throw new IllegalStateException("Job51.config 未设置");
        }

        ExecutionMode effectiveMode = mode != null ? mode : ExecutionMode.FULL_DELIVERY;
        this.activeExecutionMode = effectiveMode;
        boolean effectiveAutoDeliver = resolveEffectiveAutoDeliver(config, requestedAutoDeliver);
        String modeLabel = effectiveMode == ExecutionMode.MONITOR_SCAN
                ? "增量快扫"
                : (effectiveAutoDeliver ? "深度采集并投递" : "深度建库采集");

        log.info("51job {} 任务开始（configAutoDeliver={}, requested={}, effective={}）...",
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
            sendProgress("未配置可用的平台自选期望或搜索关键词，请先在 51job「平台配置」同步自选方向或填写关键词", null, null);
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
                        sendProgress("任务已手动停止", null, null);
                        break;
                    }
                    if (hitLoginExpired) {
                        sendProgress("检测到 51job 登录态已失效，已暂停任务，请重新登录后重试", null, null);
                        break;
                    }
                    if (hitSecurityVerify) {
                        sendProgress("检测到 51job 访问验证，已暂停任务保护账号", null, null);
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        sendProgress("今日自动投递已达上限，剩余自选方向转为安全停止", null, null);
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
                    List<String> origJobArea = config.getJobArea();
                    try {
                        String resolvedArea = resolveExpectJobAreaCode(expect);
                        if (resolvedArea != null && !resolvedArea.isBlank()) {
                            config.setJobArea(List.of(resolvedArea));
                        }
                        collectByKeyword(queryTerm, effectiveMode, effectiveAutoDeliver);
                    } finally {
                        config.setJobArea(origJobArea);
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
                        sendProgress("检测到 51job 登录态已失效，已暂停任务，请重新登录后重试", null, null);
                        break;
                    }
                    if (hitSecurityVerify) {
                        sendProgress("检测到 51job 访问验证，已暂停任务保护账号", null, null);
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        sendProgress("今日自动投递已达上限，剩余关键词转为安全停止", null, null);
                        break;
                    }

                    sendProgress(String.format("正在%s关键词 [%d/%d]：%s", modeLabel, kwIdx, keywords.size(), keyword),
                            kwIdx, keywords.size());
                    collectByKeyword(keyword, effectiveMode, effectiveAutoDeliver);
                }
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format(
                    "51job %s完成：扫描 %d 岗，新入库 %d 岗，刷新老岗 %d 岗，投递 %d 岗，用时 %s",
                    modeLabel, scannedCount, newJobCount, listRefreshedCount, deliveredCount, formatDuration(duration)
            );
            log.info(message);
            sendProgress(message, null, null);
        } catch (Exception e) {
            log.error("51job 任务执行异常", e);
            sendProgress(com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "51job 任务执行失败"), null, null);
        } finally {
            try {
                page.offResponse(responseListener);
            } catch (Exception ignored) {}
        }

        return buildSummary();
    }

    private String resolveExpectJobAreaCode(PlatformExpectationBindingEntity expect) {
        if (expect == null) return null;
        if (expect.getCityCode() != null && expect.getCityCode().matches("\\d+")) {
            return expect.getCityCode();
        }
        if (job51Service != null && expect.getCityName() != null && !expect.getCityName().isBlank()) {
            String raw = expect.getCityName().trim();
            String trimmed = raw.endsWith("市") && raw.length() > 1 ? raw.substring(0, raw.length() - 1) : raw;
            List<com.zeqi.application.entity.Job51OptionEntity> options = job51Service.getOptionsByType("jobArea");
            if (options != null) {
                for (com.zeqi.application.entity.Job51OptionEntity opt : options) {
                    if (opt != null && opt.getCode() != null && !opt.getCode().isBlank()
                            && (raw.equals(opt.getName()) || trimmed.equals(opt.getName()))) {
                        return opt.getCode().trim();
                    }
                }
            }
        }
        return null;
    }

    private void applyActiveSourceFields(Job51Entity entity) {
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
    public static boolean resolveEffectiveAutoDeliver(Job51Config cfg, Boolean requestedAutoDeliver) {
        boolean saved = cfg != null && Boolean.TRUE.equals(cfg.getAutoDeliver());
        if (Boolean.FALSE.equals(requestedAutoDeliver)) {
            return false;
        }
        return saved;
    }

    /**
     * 对指定已入库 51job 岗位执行单条申请（带滚动后停止守卫、主操作区隔离与三态回执核验）。
     */
    public SingleDeliverResult deliverSingleJob(Job51Entity entity) {
        if (entity == null || entity.getJobId() == null) {
            return new SingleDeliverResult(false, "未投递", "岗位记录不存在");
        }
        if (shouldStop()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已取消本次投递");
        }
        String url = normalizeJobLink(entity.getJobLink(), entity.getJobId());
        if (url == null || url.isBlank()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "该岗位缺少 51job 详情链接，请先刷新采集或前往官网投递");
        }
        if ("已投递".equals(entity.getDeliveryStatus()) || Integer.valueOf(1).equals(entity.getDelivered())) {
            return new SingleDeliverResult(true, "已投递", "该岗位已标记为已投递");
        }

        ElementHandle clickedHandle = null;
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
                return new SingleDeliverResult(false, "未投递", "检测到 51job 登录跳转或访问验证，请在浏览器完成验证/登录后重试", block);
            }
            if (!verifyDetailPageMatchesJob(page, entity.getJobId())) {
                return new SingleDeliverResult(false, "未投递",
                        "51job 详情页已跳转至其他岗位（目标岗位 ID " + entity.getJobId() + " 与当前页面主岗位不符），已取消投递");
            }

            // 顺手补抓一次详情 JD
            try {
                enrichDetailFromCurrentPage(page, entity.getJobId());
            } catch (Exception ignored) {}

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }
            if (!verifyDetailPageMatchesJob(page, entity.getJobId())) {
                return new SingleDeliverResult(false, "未投递",
                        "51job 详情页主岗位已变化（目标岗位 ID " + entity.getJobId() + "），已取消投递");
            }

            // 1. 点击前仅检查主岗位操作区按钮状态（避开侧栏/相似推荐位），且仅同步历史状态不占今日额度
            Locator primaryActionScope = resolveDetailPrimaryActionScope(page);
            if (isAlreadyAppliedButtonVisible(primaryActionScope)) {
                if (job51Service != null) {
                    job51Service.syncAlreadyDelivered(entity.getJobId());
                }
                return new SingleDeliverResult(true, "已投递", "51job 详情页申请按钮显示「已申请/已投递」，已同步为已投递");
            }

            // 2. 查找可点击的「申请职位 / 立即投递」按钮
            Locator applyBtn = findDetailApplyButton(page, primaryActionScope);
            if (applyBtn == null) {
                return new SingleDeliverResult(false, "未投递",
                        "未在 51job 详情页找到可点击的「申请职位」按钮（岗位可能已下线或需跳转企业官网申请），建议打开原页手动投递");
            }

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }

            clickedHandle = safeElementHandle(applyBtn);
            if (clickedHandle != null) {
                clickedHandle.scrollIntoViewIfNeeded();
            } else {
                applyBtn.scrollIntoViewIfNeeded();
            }
            // 滚动定位后、点击前再次检查停止标志，彻底堵住滚动期间停止仍触发点击的竞态窗口
            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在滚动后取消点击申请");
            }

            if (job51Service != null) {
                job51Service.recordDeliverAttempt();
            }
            block = findDeliveryBlock(page);
            if (block != DeliveryBlock.NONE || !verifyDetailPageMatchesJob(page, entity.getJobId())) {
                return new SingleDeliverResult(false, "未投递", "51job 详情页已变化，已取消投递", block);
            }
            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }
            if (clickedHandle != null) {
                clickedHandle.click(new ElementHandle.ClickOptions().setTimeout(10_000));
            } else {
                applyBtn.click(new Locator.ClickOptions().setTimeout(10_000));
            }
            PlaywrightUtil.sleep(2);

            // 若点击申请后弹出二次确认框，将其纳入正式申请与回执判定流程，严禁留到事后清理误点
            confirmPendingApplyDialogIfNeeded(page);

            ApplyOutcome outcome = evaluateApplyOutcome(page, applyBtn, clickedHandle, primaryActionScope);
            closeAnyModalOverlays();
            if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                if (job51Service != null) {
                    job51Service.markDelivered(entity.getJobId());
                }
                return new SingleDeliverResult(true, "已投递",
                        "已向 51job 岗位【" + safeStr(entity.getCompName()) + " - " + safeStr(entity.getJobTitle()) + "】提交申请");
            }
            if (outcome.state() == ApplyState.EXPLICIT_FAILURE) {
                return new SingleDeliverResult(false, "投递失败", outcome.message(), outcome.block());
            }
            return new SingleDeliverResult(false, "待核对", outcome.message());
        } catch (Exception e) {
            log.error("51job 单岗投递失败 (jobId={}): {}", entity.getJobId(), e.getMessage());
            return new SingleDeliverResult(false, "投递失败",
                    com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "51job 单岗申请失败"),
                    findDeliveryBlock(page));
        } finally {
            if (clickedHandle != null) {
                try { clickedHandle.dispose(); } catch (Exception ignored) {}
            }
        }
    }

    ApplyOutcome evaluateApplyOutcome(Page targetPage, Locator clickedBtn) {
        return evaluateApplyOutcome(targetPage, clickedBtn, null, null);
    }

    /**
     * 单岗与批量共用的精确三态回执判定：
     * 1. 登录跳转 / 访问验证 -> EXPLICIT_FAILURE；
     * 2. 目标按钮自身状态切换为「已申请 / 已投递」（优先读取点击前绑定的稳定 ElementHandle）-> CONFIRMED_SUCCESS；
     * 3. 弹窗 / toast / alert 容器内明确失败提示（今日上限、简历不完整、需企业官网单独申请、职位下线）-> EXPLICIT_FAILURE；
     * 4. 明确投递成功弹窗（如「投递成功 N 个」且 N>0）或明确「申请成功/投递成功」toast（不匹配「收藏成功」）-> CONFIRMED_SUCCESS；
     * 5. 其余归为 UNCONFIRMED，绝不盲判已投。
     */
    ApplyOutcome evaluateApplyOutcome(
            Page targetPage,
            Locator clickedBtn,
            ElementHandle clickedHandle,
            Locator actionScope
    ) {
        DeliveryBlock block = findDeliveryBlock(targetPage);
        if (block != DeliveryBlock.NONE) {
            recordBlock(block);
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE,
                    block.loginExpired() ? "51job 登录态已失效，请重新登录后重试" : "点击申请后触发 51job 访问验证，未完成投递", block);
        }

        if (hasButtonTransitionedToApplied(clickedBtn, clickedHandle, actionScope)) {
            return new ApplyOutcome(ApplyState.CONFIRMED_SUCCESS, "51job 申请按钮已切换为「已申请/已投递」");
        }

        String explicitFailure = detectScopedApplyFailure(targetPage);
        if (explicitFailure != null) {
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, explicitFailure,
                    isLimit ? DeliveryBlock.LIMIT_REACHED : DeliveryBlock.NONE);
        }

        if (hasScopedApplySuccessReceipt(targetPage)) {
            return new ApplyOutcome(ApplyState.CONFIRMED_SUCCESS, "已确认 51job 申请提交成功");
        }

        return new ApplyOutcome(
                ApplyState.UNCONFIRMED,
                "已点击 51job 申请按钮但未检测到「已申请 / 投递成功」回执，为防误判暂未标记已投；请前往 51job 原页核对"
        );
    }

    private Locator resolveDetailPrimaryActionScope(Page targetPage) {
        String[] scopeSelectors = {
                ".tHeader .op",
                ".tHeader .in",
                ".job-apply-bar",
                ".job-header-box",
                "[class*='job-detail-header']",
                ".bmsg.job_msg",
                "div.tHjob"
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

    private boolean isAlreadyAppliedButtonVisible(Locator primaryActionScope) {
        if (primaryActionScope == null) return false;
        String sel = "button:has-text('已申请'), a:has-text('已申请'), " +
                "button:has-text('已投递'), a:has-text('已投递'), " +
                "span.apply-btn:has-text('已申请')";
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

    private Locator findDetailApplyButton(Page targetPage, Locator primaryActionScope) {
        String[] selectors = {
                "a#app_ck",
                "button:has-text('申请职位')",
                "a:has-text('申请职位')",
                "button:has-text('立即申请')",
                "a:has-text('立即申请')",
                "button:has-text('立即投递')",
                "a:has-text('立即投递')",
                "button.apply-btn",
                "a.apply-btn"
        };
        if (primaryActionScope != null) {
            for (String sel : selectors) {
                try {
                    Locator btn = primaryActionScope.locator(sel).first();
                    if (btn.count() > 0 && isVisibleSafe(btn)) {
                        String txt = btn.textContent();
                        if (txt != null && (txt.contains("已申请") || txt.contains("已投递"))) {
                            continue;
                        }
                        return btn;
                    }
                } catch (Exception ignored) {}
            }
        }
        for (String sel : selectors) {
            try {
                Locator btns = targetPage.locator(sel);
                int n = Math.min(btns.count(), 10);
                for (int i = 0; i < n; i++) {
                    Locator btn = btns.nth(i);
                    if (isVisibleSafe(btn) && !isInsideRecommendationSection(btn)) {
                        String txt = btn.textContent();
                        if (txt != null && (txt.contains("已申请") || txt.contains("已投递"))) {
                            continue;
                        }
                        return btn;
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean hasButtonTransitionedToApplied(Locator clickedBtn, ElementHandle clickedHandle, Locator actionScope) {
        if (clickedHandle != null) {
            try {
                String txt = clickedHandle.textContent();
                if (txt != null && (txt.contains("已申请") || txt.contains("已投递"))) {
                    return true;
                }
                String cls = clickedHandle.getAttribute("class");
                if (cls != null && (cls.contains("applied") || cls.contains("delivered"))) {
                    return true;
                }
            } catch (Exception ignored) {}
        }
        if (clickedBtn != null) {
            try {
                if (clickedBtn.count() > 0) {
                    String txt = clickedBtn.textContent();
                    if (txt != null && (txt.contains("已申请") || txt.contains("已投递"))) {
                        return true;
                    }
                    String cls = clickedBtn.getAttribute("class");
                    if (cls != null && (cls.contains("applied") || cls.contains("delivered"))) {
                        return true;
                    }
                }
            } catch (Exception ignored) {}
        }
        if (actionScope != null) {
            try {
                Locator scopedApplied = actionScope.locator(
                        "button:has-text('已申请'), a:has-text('已申请'), button:has-text('已投递'), a:has-text('已投递')"
                ).first();
                if (scopedApplied.count() > 0 && isVisibleSafe(scopedApplied)) {
                    return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    /**
     * 共享成功文案与数量判定（弹窗与 toast 共用）：
     * - 必须包含明确「投递成功 / 申请成功」；
     * - 若带有数量（如「投递成功 0 个」），严格要求数量 > 0，零份绝不误判为已投。
     */
    static boolean isPositiveApplySuccessText(String txt) {
        if (txt == null || txt.isBlank()) return false;
        String compact = txt.trim().replaceAll("\\s+", " ");
        if (!APPLY_SUCCESS_PATTERN.matcher(compact).find()) {
            return false;
        }
        Matcher counts = SUCCESS_COUNT_PATTERN.matcher(compact);
        while (counts.find()) {
            String count = counts.group(1) != null ? counts.group(1) : counts.group(2);
            try {
                if (Integer.parseInt(count) == 0) return false;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return true;
    }

    private boolean hasScopedApplySuccessReceipt(Page targetPage) {
        try {
            // 1. 51job 常见 ElementUI 结果弹窗：「投递成功 N 个」（须确认 N > 0）
            Locator dialogBodies = targetPage.locator(".el-dialog__body, .el-message-box__message, [role='dialog']");
            int dn = Math.min(dialogBodies.count(), 10);
            for (int i = 0; i < dn; i++) {
                Locator body = dialogBodies.nth(i);
                if (!isVisibleSafe(body)) continue;
                if (isPositiveApplySuccessText(body.textContent())) {
                    return true;
                }
            }

            // 2. 明确投递/申请成功 toast（与弹窗共用数量判定，零份如「投递成功 0 个」绝不判成功）
            Locator toasts = targetPage.locator(".el-message, .el-notification, [class*='toast']");
            int tn = Math.min(toasts.count(), 10);
            for (int i = 0; i < tn; i++) {
                Locator toast = toasts.nth(i);
                if (!isVisibleSafe(toast)) continue;
                if (isPositiveApplySuccessText(toast.textContent())) {
                    return true;
                }
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    private String detectScopedApplyFailure(Page targetPage) {
        try {
            String containerSel = "[role='dialog'], [role='alert'], .el-dialog__body, .el-message-box, " +
                    ".el-message, .el-notification, [class*='modal'], [class*='dialog'], [class*='toast']";
            Locator containers = targetPage.locator(containerSel);
            int n = Math.min(containers.count(), 20);
            for (int i = 0; i < n; i++) {
                Locator el = containers.nth(i);
                if (!isVisibleSafe(el)) continue;
                String txt = el.textContent();
                if (txt == null || txt.isBlank()) continue;
                String compact = txt.trim().replaceAll("\\s+", " ");
                if (compact.contains("今日投递太多") || compact.contains("您今日投递太多")
                        || compact.contains("休息一下明天再来") || compact.contains("达到上限") || compact.contains("次数过多")) {
                    isLimit = true;
                    return "51job 今日投递次数已达上限";
                }
                if (compact.contains("需要到企业招聘平台单独申请")) {
                    return "该岗位需要前往企业招聘平台单独申请";
                }
                if (compact.contains("简历不完整") || compact.contains("完善简历") || compact.contains("创建简历")
                        || compact.contains("无法申请") || compact.contains("暂无法申请")
                        || compact.contains("职位已下线") || compact.contains("停止招聘") || compact.contains("已暂停招聘")
                        || compact.contains("投递失败") || compact.contains("申请失败")) {
                    return "51job 提示未能完成申请：" + (compact.length() > 60 ? compact.substring(0, 60) : compact);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void handleSearchApiResponse(Response response) {
        try {
            String url = response.url();
            if (url == null || !url.contains("/api/job/search-pc")
                    || !"GET".equalsIgnoreCase(response.request().method())
                    || response.status() != 200) {
                return;
            }
            String requestId = extractQueryParam(url, "requestId");
            if (requestId != null && !requestId.isBlank() && !processedRequestIds.add(requestId)) {
                return;
            }
            Map<String, String> headers = response.headers();
            String ct = headers != null ? headers.getOrDefault("content-type", headers.get("Content-Type")) : null;
            if (ct != null && !ct.toLowerCase(Locale.ROOT).contains("json")) {
                return;
            }
            String text = response.text();
            if (text == null || text.isBlank() || text.trim().startsWith("<")) {
                return;
            }
            List<Job51Entity> parsed = parseSearchApiJson(text);
            if (!parsed.isEmpty()) {
                lastPageApiEntities.clear();
                lastPageApiEntities.addAll(parsed);
                for (Job51Entity e : parsed) {
                    if (e.getJobId() != null) {
                        interceptedJobsById.put(e.getJobId(), e);
                    }
                }
                log.debug("拦截到 51job 搜索接口 {} 条岗位数据", parsed.size());
            }
        } catch (Exception e) {
            log.debug("解析 51job 搜索接口响应异常: {}", e.getMessage());
        }
    }

    /**
     * 纯静态解析 51job 搜索接口 JSON（兼容 resultbody.job.items / data.items / data.jobList 等结构），
     * 补齐 JSON 数组标签、公司性质/融资、商圈与经纬度坐标，便于单测直接覆盖。
     */
    public static List<Job51Entity> parseSearchApiJson(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        String trimmed = json.trim();
        if (trimmed.startsWith("<")) return Collections.emptyList();
        List<Job51Entity> results = new ArrayList<>();
        try {
            JsonNode root = OBJECT_MAPPER.readTree(trimmed);
            JsonNode list = root.path("resultbody").path("job").path("items");
            if (!list.isArray()) list = root.path("data").path("items");
            if (!list.isArray()) list = root.path("data").path("jobList");
            if (!list.isArray()) list = root.path("data").path("list");
            if (!list.isArray()) list = root.path("data").path("jobs");
            if (!list.isArray()) list = root.path("job").path("items");
            if (!list.isArray()) list = root.path("resultbody").path("items");
            if (!list.isArray()) return results;

            for (JsonNode item : list) {
                Long jobId = readLong(item.path("jobId"));
                if (jobId == null) continue;

                Job51Entity e = new Job51Entity();
                e.setJobId(jobId);
                e.setJobTitle(readText(item, "jobName", "jobTitle", "title"));
                e.setJobSalaryText(readText(item, "provideSalaryString", "salaryDesc", "salary", "salaryText"));
                String area = readText(item, "jobAreaString", "jobArea", "cityName");
                e.setJobArea(area);
                String district = firstNonBlank(
                        readText(item.path("jobAreaLevelDetail"), "districtString", "landMarkString"),
                        extractDistrictFromArea(area)
                );
                e.setBusinessDistrict(district);
                e.setJobEduReq(readText(item, "degreeString", "degree", "requireEduLevel"));
                e.setJobExpReq(readText(item, "workYearString", "workYear", "requireWorkYears"));
                e.setJobPublishTime(readText(item, "issueDateString", "issueDate", "updateDate", "refreshTime"));

                e.setCompId(readLong(item.path("ctmId"), item.path("companyId")));
                e.setCompName(readText(item, "fullCompanyName", "companyName", "ctmName"));
                e.setCompIndustry(readText(item, "industryType1Str", "industry", "compIndustry"));
                e.setCompScale(readText(item, "companySizeString", "companySize", "compScale"));
                e.setFinancingStage(readText(item, "companyTypeString", "companyStage", "financingStage"));

                e.setHrId(readText(item, "hrUid", "recruiterId"));
                e.setHrName(readText(item, "hrName", "recruiterName"));
                e.setHrTitle(readText(item, "hrPosition", "recruiterTitle"));
                String hrActive = firstNonBlank(
                        readText(item, "hrActiveStatusGreen", "hrActiveStatus", "hrActiveText", "activeStatus"),
                        readFirstArrayText(item.path("hrLabels"))
                );
                if (hrActive == null && item.path("hrIsOnline").asBoolean(false)) {
                    hrActive = "在线";
                }
                e.setHrActiveStatus(hrActive);
                e.setJobDescription(readText(item, "jobDescribe", "jobDescription"));

                String detailAddr = composeAddressFromAreaDetail(item);
                if (detailAddr != null) {
                    e.setCompanyAddress(detailAddr);
                }
                if (item.path("isApply").asBoolean(false) || "1".equals(readText(item, "isApply"))) {
                    e.setDeliveryStatus("已投递");
                }

                // 岗位标签统一序列化为 JSON 数组供 10 维评分直接消费
                LinkedHashSet<String> labels = new LinkedHashSet<>();
                collectLabels(item.path("jobTags"), labels);
                collectLabels(item.path("jobTagsForOrder"), labels);
                collectLabels(item.path("welfareList"), labels);
                String termStr = readText(item, "termStr");
                if (termStr != null) labels.add(termStr);
                if (!labels.isEmpty()) {
                    try {
                        e.setJobLabels(OBJECT_MAPPER.writeValueAsString(new ArrayList<>(labels)));
                    } catch (Exception ignored) {}
                }

                // 若搜索接口携带有效经纬度，顺手记录供通勤半径评分直接使用
                Double lon = readDouble(item.path("lon"), item.path("longitude"));
                Double lat = readDouble(item.path("lat"), item.path("latitude"));
                if (lon != null && lat != null && Math.abs(lon) > 1.0 && Math.abs(lat) > 1.0) {
                    e.setLongitude(lon);
                    e.setLatitude(lat);
                    e.setGeoSource("PLATFORM_API");
                }

                String jobHref = readText(item, "jobHref");
                e.setJobLink(normalizeJobLink(jobHref, jobId));
                results.add(e);
            }
        } catch (Exception e) {
            log.debug("解析 51job 搜索 JSON 失败: {}", e.getMessage());
        }
        return results;
    }

    private static void collectLabels(JsonNode arr, Set<String> sink) {
        if (arr == null || !arr.isArray()) return;
        for (JsonNode n : arr) {
            String t = safeNodeText(n);
            if (t != null && !t.isBlank()) sink.add(t.trim());
        }
    }

    private static String readFirstArrayText(JsonNode arr) {
        if (arr == null || !arr.isArray()) return null;
        for (JsonNode n : arr) {
            String t = safeNodeText(n);
            if (t != null && !t.isBlank()) return t.trim();
        }
        return null;
    }

    private static String composeAddressFromAreaDetail(JsonNode item) {
        if (item == null || item.isMissingNode() || item.isNull()) return null;
        String direct = readText(item, "workAddress", "companyAddress", "address");
        if (direct != null) return direct;
        JsonNode detail = item.path("jobAreaLevelDetail");
        LinkedHashSet<String> parts = new LinkedHashSet<>();
        String city = readText(detail, "cityString");
        String district = readText(detail, "districtString");
        String landmark = firstNonBlank(readText(detail, "landMarkString"), readText(item, "landmarkString"));
        if (city != null) parts.add(city);
        if (district != null) parts.add(district);
        if (landmark != null) parts.add(landmark);
        if (parts.isEmpty()) return null;
        return String.join("-", parts);
    }

    private void collectByKeyword(String keyword, ExecutionMode mode, boolean effectiveAutoDeliver) {
        String cleanKeyword = keyword == null ? "" : keyword.replace("\"", "").trim();
        if (cleanKeyword.isEmpty()) return;

        int maxScanForKeyword = mode == ExecutionMode.MONITOR_SCAN
                ? Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorScan(),
                        config.getMonitorMaxScan() != null ? config.getMonitorMaxScan() : Job51Config.DEFAULT_MONITOR_MAX_SCAN))
                : Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullScan(),
                        config.getFullMaxScan() != null ? config.getFullMaxScan() : Job51Config.DEFAULT_FULL_MAX_SCAN));
        int baseMaxPages = mode == ExecutionMode.MONITOR_SCAN ? 5 : 20;
        int maxPages = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                ? Math.max(baseMaxPages, Math.min(500, (maxScanForKeyword + 19) / 20 + 2))
                : baseMaxPages;
        int scannedForKeyword = 0;

        try {
            lastPageApiEntities.clear();
            String searchUrl = buildSearchUrl(cleanKeyword);
            log.info("开始采集 51job 关键词: {} (mode={}, maxScan={}, autoDeliver={})",
                    cleanKeyword, mode, maxScanForKeyword, effectiveAutoDeliver);
            page.navigate(searchUrl, new Page.NavigateOptions()
                    .setTimeout(30_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            PlaywrightUtil.sleep(2);

            if (checkAndRecordBlock(page)) {
                log.warn("51job 导航搜索页命中{}: {}", hitLoginExpired ? "登录失效" : "访问验证", safeUrl(page));
                return;
            }

            // 兼容 51job 默认排序触发一次接口刷新
            try {
                Locator sortOptions = page.locator("div.ss");
                if (sortOptions.count() > 0 && isVisibleSafe(sortOptions.first())) {
                    sortOptions.first().click();
                    PlaywrightUtil.sleep(1);
                }
            } catch (Exception ignored) {}

            for (int pageNum = 1; pageNum <= maxPages && scannedForKeyword < maxScanForKeyword; pageNum++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                if (isBlocked()) {
                    return;
                }

                currentPageNum = pageNum;
                if (pageNum > 1) {
                    Long previousApiFirstId = !lastPageApiEntities.isEmpty()
                            ? lastPageApiEntities.get(0).getJobId() : null;
                    lastPageApiEntities.clear();
                    if (!jumpToPage(pageNum, previousApiFirstId)) {
                        break;
                    }
                    PlaywrightUtil.sleep(2);
                    if (checkAndRecordBlock(page)) {
                        log.warn("51job 翻页后命中{}: {}", hitLoginExpired ? "登录失效" : "访问验证", safeUrl(page));
                        break;
                    }
                }

                if (detectNoJobs51job()) {
                    sendProgress("关键词「" + cleanKeyword + "」暂无更多符合条件的职位", null, null);
                    break;
                }

                sendProgress(String.format("正在采集「%s」第 %d 页（已扫 %d 岗）", cleanKeyword, pageNum, scannedCount),
                        pageNum, maxPages);

                int remainingBudget = maxScanForKeyword == Integer.MAX_VALUE
                        ? Integer.MAX_VALUE
                        : Math.max(0, maxScanForKeyword - scannedForKeyword);
                int processed = collectCurrentPage(cleanKeyword, remainingBudget, effectiveAutoDeliver);
                if (processed < 0 || isBlocked() || stoppedByUser || isLimit) {
                    break;
                }
                if (processed == 0) {
                    break;
                }
                scannedForKeyword += processed;
                if (scannedForKeyword >= maxScanForKeyword) {
                    log.info("51job 关键词【{}】已达本轮上限 {} 岗，结束翻页", cleanKeyword, maxScanForKeyword);
                    break;
                }
                PlaywrightUtil.sleep(2);
            }
        } catch (Exception e) {
            failedKeywordCount++;
            String detail = e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : e.getClass().getSimpleName();
            lastScanError = "关键词「" + cleanKeyword + "」采集失败：" + detail;
            log.error("采集 51job 关键词【{}】出现异常", cleanKeyword, e);
            sendProgress(lastScanError, null, null);
        }
    }

    private int collectCurrentPage(String keyword, int remainingBudget, boolean effectiveAutoDeliver) {
        try {
            if (checkAndRecordBlock(page)) {
                return -1;
            }

            boolean cardsMounted = false;
            try {
                page.waitForSelector(CARD_SELECTORS,
                        new Page.WaitForSelectorOptions().setState(WaitForSelectorState.ATTACHED).setTimeout(10_000));
                cardsMounted = true;
            } catch (Exception waitEx) {
                if (checkAndRecordBlock(page)) {
                    return -1;
                }
                if (lastPageApiEntities.isEmpty()) {
                    log.debug("等待 51job 岗位卡片超时且未拦截到搜索接口数据: {}", waitEx.getMessage());
                    return 0;
                }
            }

            if (lastPageApiEntities.isEmpty()) {
                try {
                    page.waitForResponse(r -> {
                        try {
                            String u = r.url();
                            return u != null && u.contains("/api/job/search-pc") && r.status() == 200;
                        } catch (Exception ignored) { return false; }
                    }, new Page.WaitForResponseOptions().setTimeout(3000), () -> {});
                } catch (Exception ignored) {}
            }

            if (checkAndRecordBlock(page)) {
                return -1;
            }

            int cooldownHours = config.getMonitorDetailCooldownHours() != null
                    ? config.getMonitorDetailCooldownHours() : Job51Config.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
            LocalDateTime cooldownCutoff = LocalDateTime.now().minusHours(Math.max(1, cooldownHours));

            List<PageJob> pageJobs = new ArrayList<>();
            List<Job51Entity> detailCandidates = new ArrayList<>();
            int processedCount = 0;

            Locator cards = cardsMounted ? resolveCardLocator() : page.locator(CARD_SELECTORS);
            int cardCount = cardsMounted ? cards.count() : 0;
            List<Job51Entity> apiSnapshot = new ArrayList<>(lastPageApiEntities);

            if (cardCount > 0) {
                int limitCount = Math.min(cardCount, remainingBudget);
                log.info("51job 当前页检测到 {} 卡片（接口 {} 条），本轮处理 {} 岗", cardCount, apiSnapshot.size(), limitCount);
                for (int i = 0; i < limitCount; i++) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    Locator card = cards.nth(i);
                    Long cardJobId = extractJobIdFromCard(card);
                    Job51Entity incoming = cardJobId != null ? interceptedJobsById.get(cardJobId) : null;
                    if (incoming == null && i < apiSnapshot.size()) {
                        Job51Entity posCandidate = apiSnapshot.get(i);
                        if (cardJobId == null || cardJobId.equals(posCandidate.getJobId())) {
                            incoming = posCandidate;
                        }
                    }
                    if (incoming == null && cardJobId != null) {
                        incoming = extractFallbackCardEntity(card, cardJobId);
                    }
                    if (incoming == null || incoming.getJobId() == null) continue;

                    if (activeTrackId != null && activeTrackId > 0) {
                        incoming.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                                incoming.getTrackIdsJson(), activeTrackId));
                    }
                    applyActiveSourceFields(incoming);
                    Job51Service.UpsertObservationResult res =
                            job51Service.upsertObservedJob(incoming, keyword, initialBaselineRun);
                    if (res == null || res.entity() == null) continue;

                    processedCount++;
                    scannedCount++;
                    Job51Entity saved = res.entity();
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

                    String effStatus = Integer.valueOf(1).equals(saved.getDelivered())
                            ? "已投递" : (saved.getDeliveryStatus() != null ? saved.getDeliveryStatus() : "未投递");
                    boolean cardIdVerified = cardJobId != null && cardJobId.equals(saved.getJobId());
                    pageJobs.add(new PageJob(i, saved.getJobId(), saved.getJobTitle(), saved.getCompName(),
                            effStatus, ignoredOrClosed, cardIdVerified));
                }
            } else if (!apiSnapshot.isEmpty()) {
                int limitCount = Math.min(apiSnapshot.size(), remainingBudget);
                log.info("51job 卡片未挂载但接口返回 {} 条，直接按接口入库 {} 岗", apiSnapshot.size(), limitCount);
                for (int i = 0; i < limitCount; i++) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    Job51Entity incoming = apiSnapshot.get(i);
                    if (activeTrackId != null && activeTrackId > 0) {
                        incoming.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                                incoming.getTrackIdsJson(), activeTrackId));
                    }
                    applyActiveSourceFields(incoming);
                    Job51Service.UpsertObservationResult res =
                            job51Service.upsertObservedJob(incoming, keyword, initialBaselineRun);
                    if (res == null || res.entity() == null) continue;
                    processedCount++;
                    scannedCount++;
                    Job51Entity saved = res.entity();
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

            // 低风控受控详情补抓（独立临时标签页 + 持久化日预算）
            fetchDetailsWithinBudget(detailCandidates);

            if (isBlocked() || stoppedByUser) {
                return -1;
            }

            // 仅当双保险确认开启「自动投递」时，才逐张核验卡片执行受控申请（跳过已投 / 已忽略 / 已归档 / 已停招 / 缺 ID 卡片）
            if (effectiveAutoDeliver && !pageJobs.isEmpty()) {
                int dailyCap = config.getDailyDeliverLimit() != null
                        ? config.getDailyDeliverLimit()
                        : Job51Config.DEFAULT_DAILY_DELIVER_LIMIT;

                for (PageJob pj : pageJobs) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    if (isBlocked() || checkAndRecordBlock(page)) {
                        return -1;
                    }
                    if ("已投递".equals(pj.deliveryStatus()) || pj.skipAutoDeliver() || !pj.cardIdVerified()) {
                        continue;
                    }

                    ElementHandle card = safeElementHandle(resolveVerifiedCardForJob(pj.index(), pj.jobId()));
                    if (card == null) {
                        log.debug("51job 自动投递前未核对到与 jobId={} 一致的卡片，安全跳过", pj.jobId());
                        continue;
                    }

                    ElementHandle clickedHandle = null;
                    try {
                        String cardToken = UUID.randomUUID().toString();
                        card.evaluate("(element, token) => element.dataset.zeqiJob51Card = token", cardToken);
                        Locator currentCard = page.locator("[data-zeqi-job51-card='" + cardToken + "']");
                        if (!pj.jobId().equals(extractJobIdFromCard(currentCard))) continue;

                        Locator cardApplyBtn = findCardApplyButton(currentCard);
                        if (cardApplyBtn != null) {
                            String txt = safeStr(cardApplyBtn.textContent()).trim();
                            if (txt.contains("已申请") || txt.contains("已投递")) {
                                job51Service.syncAlreadyDelivered(pj.jobId());
                                continue;
                            }
                            clickedHandle = safeElementHandle(cardApplyBtn);
                            if (clickedHandle == null) continue;
                            clickedHandle.scrollIntoViewIfNeeded();
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            if (!pj.jobId().equals(extractJobIdFromCard(currentCard))) continue;
                            if (!job51Service.reserveDeliverAttempt(dailyCap)) {
                                isLimit = true;
                                log.info("51job 自动投递尝试已达今日自定义上限 {}", dailyCap);
                                return -1;
                            }
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            if (!pj.jobId().equals(extractJobIdFromCard(currentCard))) continue;

                            clickedHandle.click(new ElementHandle.ClickOptions().setTimeout(8000));
                            PlaywrightUtil.sleep(1);
                            confirmPendingApplyDialogIfNeeded(page);

                            Locator receiptScope = pj.jobId().equals(extractJobIdFromCard(currentCard)) ? currentCard : null;
                            ApplyOutcome outcome = evaluateApplyOutcome(page, null, clickedHandle, receiptScope);
                            closeAnyModalOverlays();
                            if (isBlocked() || isLimit) return -1;
                            if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                                job51Service.markDelivered(pj.jobId());
                                deliveredCount++;
                            } else {
                                log.info("51job 批量投递未确认成功（state={}，跳过标记已投但已计入当日安全尝试上限）：{} - {}，原因：{}",
                                        outcome.state(), pj.companyName(), pj.jobTitle(), outcome.message());
                            }
                        } else {
                            // 卡片无独立申请按钮时：仅勾选当前已核验的单张卡片并提交单条批量投递，杜绝错标其他岗位
                            if (!applySingleVerifiedCheckboxCard(currentCard, pj, dailyCap)) {
                                if (isBlocked() || stoppedByUser || isLimit) return -1;
                            }
                        }
                    } catch (Exception clickEx) {
                        log.warn("51job 自动投递点击失败，跳过岗位 {}: {}", pj.jobTitle(), clickEx.getMessage());
                    } finally {
                        if (clickedHandle != null) {
                            try { clickedHandle.dispose(); } catch (Exception ignored) {}
                        }
                        try { card.evaluate("element => delete element.dataset.zeqiJob51Card"); } catch (Exception ignored) {}
                        try { card.dispose(); } catch (Exception ignored) {}
                    }
                }
            }

            return processedCount;
        } catch (Exception e) {
            log.error("采集 51job 当前页失败", e);
            return -1;
        }
    }

    private boolean applySingleVerifiedCheckboxCard(Locator currentCard, PageJob pj, int dailyCap) {
        Locator checkbox = currentCard.locator("div.ick").first();
        Locator batchBtn = page.locator("div.tabs_in button.p_but").nth(1);
        if (checkbox.count() == 0 || page.locator("div.tabs_in button.p_but").count() <= 1) {
            return false;
        }
        try {
            // 先清空页面上其他已勾选框，确保本次只投当前核验通过的一条岗位
            page.evaluate("() => document.querySelectorAll('div.ick.on').forEach(el => el.click())");
        } catch (Exception ignored) {}

        // 若清空旧勾选失败仍有残留选中，立即中止，绝不带多条岗位一起提交全局批量按钮
        if (countCheckedBoxes(page) != 0) {
            log.warn("51job 清空旧勾选失败（仍残留 {} 项已勾选），为防误投多岗已中止单卡投递: jobId={}",
                    countCheckedBoxes(page), pj.jobId());
            return false;
        }

        if (!pj.jobId().equals(extractJobIdFromCard(currentCard))) return false;
        checkbox.scrollIntoViewIfNeeded();
        if (shouldStop()) {
            stoppedByUser = true;
            return false;
        }
        checkbox.evaluate("el => el.click()");

        // 提交前严格核对：全页恰好只勾选了 1 个复选框，且该复选框正位于已核验的目标卡片内
        if (!isOnlySelectedCard(currentCard, pj.jobId())) {
            log.warn("51job 单卡提交前选中集合核验未通过（totalChecked={}, cardChecked={}, jobId={}），已放弃提交并尝试复位",
                    countCheckedBoxes(page), countCheckedBoxes(currentCard), pj.jobId());
            try {
                if (countCheckedBoxes(currentCard) > 0) checkbox.evaluate("el => el.click()");
            } catch (Exception ignored) {}
            return false;
        }

        if (!job51Service.reserveDeliverAttempt(dailyCap)) {
            isLimit = true;
            log.info("51job 自动投递尝试已达今日自定义上限 {}", dailyCap);
            return false;
        }
        if (!isOnlySelectedCard(currentCard, pj.jobId())) {
            log.info("51job 预留投递额度后选中岗位发生变化，取消单卡投递: jobId={}", pj.jobId());
            return false;
        }
        if (shouldStop()) {
            stoppedByUser = true;
            return false;
        }
        batchBtn.click(new Locator.ClickOptions().setTimeout(8000));
        PlaywrightUtil.sleep(2);
        confirmPendingApplyDialogIfNeeded(page);

        ApplyOutcome outcome = evaluateApplyOutcome(page, null, null, currentCard);
        closeAnyModalOverlays();
        if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
            job51Service.markDelivered(pj.jobId());
            deliveredCount++;
            return true;
        }
        log.info("51job 单卡勾选投递未确认成功（state={}）：{} - {}，原因：{}",
                outcome.state(), pj.companyName(), pj.jobTitle(), outcome.message());
        return false;
    }

    private boolean isOnlySelectedCard(Locator card, Long jobId) {
        return jobId.equals(extractJobIdFromCard(card))
                && countCheckedBoxes(page) == 1 && countCheckedBoxes(card) == 1;
    }

    private static int countCheckedBoxes(Page targetPage) {
        try {
            return targetPage != null ? targetPage.locator("div.ick.on").count() : -1;
        } catch (Exception ignored) {
            return -1;
        }
    }

    private static int countCheckedBoxes(Locator scope) {
        try {
            return scope != null ? scope.locator("div.ick.on").count() : -1;
        } catch (Exception ignored) {
            return -1;
        }
    }

    private Locator findCardApplyButton(Locator card) {
        String[] selectors = {
                "button:has-text('申请职位')",
                "button:has-text('申请')",
                "button:has-text('已申请')",
                "a:has-text('申请职位')",
                "button.apply-btn"
        };
        for (String sel : selectors) {
            try {
                Locator btn = card.locator(sel).first();
                if (btn.count() > 0 && isVisibleSafe(btn)) {
                    return btn;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private void fetchDetailsWithinBudget(List<Job51Entity> candidates) {
        if (candidates == null || candidates.isEmpty() || page == null) return;
        int dailyCap = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config.getMonitorDailyDetailLimit(), true);
        int rawRoundCap = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? (config.getMonitorDetailClickLimit() != null ? config.getMonitorDetailClickLimit() : Job51Config.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT)
                : (config.getFullDetailClickLimit() != null ? config.getFullDetailClickLimit() : Job51Config.DEFAULT_FULL_DETAIL_CLICK_LIMIT);
        int maxAllowedRound = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorDetailClickLimit()
                : com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullDetailClickLimit();
        int roundCap = Math.max(0, Math.min(rawRoundCap, Math.min(maxAllowedRound, dailyCap)));
        if (roundCap <= 0 || dailyCap <= 0) return;

        for (Job51Entity job : candidates) {
            if (shouldStop() || isBlocked()) break;
            if (detailClickedCount >= roundCap) break;
            String link = normalizeJobLink(job.getJobLink(), job.getJobId());
            if (job.getJobId() == null || isBlank(link)) continue;
            if (!job51Service.reserveDetailAttempt(dailyCap)) break;

            detailClickedCount++;
            boolean updated = false;
            Page detailPage = null;
            try {
                detailPage = page.context().newPage();
                detailPage.navigate(link, new Page.NavigateOptions()
                        .setTimeout(20_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                PlaywrightUtil.sleep(2);

                if (checkAndRecordBlock(detailPage)) {
                    log.warn("51job 详情页触发{}，停止本轮详情补抓与自动投递", hitLoginExpired ? "登录失效" : "访问验证");
                    break;
                }
                if (!verifyDetailPageMatchesJob(detailPage, job.getJobId())) {
                    log.warn("51job 详情页已跳转至其他岗位（目标 jobId={}，当前 URL={}），跳过写入 JD 防止串岗",
                            job.getJobId(), safeUrl(detailPage));
                    continue;
                }

                updated = enrichDetailFromCurrentPage(detailPage, job.getJobId());
            } catch (Exception e) {
                log.debug("补抓 51job 岗位详情失败 (jobId={}): {}", job.getJobId(), e.getMessage());
            } finally {
                if (!updated && !isBlocked()) {
                    try { job51Service.touchDetailAttempted(job.getJobId()); } catch (Exception ignored) {}
                }
                if (detailPage != null) {
                    try { detailPage.close(); } catch (Exception ignored) {}
                }
            }
        }
    }

    private boolean enrichDetailFromCurrentPage(Page detailPage, Long jobId) {
        if (detailPage == null || jobId == null || job51Service == null) return false;
        String jd = extractFirstText(detailPage,
                ".bmsg.job_msg.inbox",
                ".job_msg",
                "[class*='job-detail-desc']",
                "[class*='job-desc']",
                ".job-description");
        String address = extractFirstText(detailPage,
                ".bmsg.inbox p.fp",
                "[class*='work-address']",
                "[class*='company-address']");
        String introduce = extractFirstText(detailPage,
                ".tmsg.inbox",
                "[class*='company-intro']",
                ".company-introduction");

        if (isBlank(jd) && isBlank(address) && isBlank(introduce)) {
            return false;
        }
        job51Service.updateDetailFields(jobId, jd, address, introduce, null);
        return true;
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

    private Job51Entity extractFallbackCardEntity(Locator card, Long jobId) {
        Job51Entity e = new Job51Entity();
        e.setJobId(jobId);
        e.setJobLink(normalizeJobLink(null, jobId));
        try {
            Locator titleEl = card.locator("[class*='jname'], a.jname").first();
            if (titleEl.count() > 0) e.setJobTitle(safeStr(titleEl.textContent()).trim());
            Locator compEl = card.locator("[class*='cname'], a.cname").first();
            if (compEl.count() > 0) e.setCompName(safeStr(compEl.textContent()).trim());
        } catch (Exception ignored) {}
        return e;
    }

    Locator resolveCardLocator() {
        Locator firstVisible = null;
        for (String sel : CARD_SELECTOR_PRIORITY) {
            try {
                Locator loc = page.locator(sel + ":visible");
                if (loc.count() > 0) {
                    if (firstListedJobId(loc) != null) return loc;
                    if (firstVisible == null) firstVisible = loc;
                }
            } catch (Exception ignored) {}
        }
        return firstVisible != null ? firstVisible : page.locator(CARD_SELECTOR_PRIORITY[0] + ":visible");
    }

    private Long firstListedJobId(Locator cards) {
        int limit = Math.min(cards.count(), 5);
        for (int i = 0; i < limit; i++) {
            Long id = extractJobIdFromCard(cards.nth(i));
            if (id != null) return id;
        }
        return null;
    }

    Locator resolveVerifiedCardForJob(int expectedIndex, Long expectedJobId) {
        if (page == null || expectedJobId == null) return null;
        try {
            Locator cards = resolveCardLocator();
            int total = cards.count();
            if (expectedIndex >= 0 && expectedIndex < total) {
                Locator direct = cards.nth(expectedIndex);
                if (expectedJobId.equals(extractJobIdFromCard(direct))) {
                    return direct;
                }
            }
            for (int i = 0; i < total; i++) {
                if (i == expectedIndex) continue;
                Locator candidate = cards.nth(i);
                if (expectedJobId.equals(extractJobIdFromCard(candidate))) {
                    return candidate;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private Long extractJobIdFromCard(Locator card) {
        if (card == null) return null;
        try {
            for (String attr : new String[]{"data-jobid", "data-analysis-jobid", "data-job-id"}) {
                String v = card.getAttribute(attr);
                if (v != null && !v.isBlank()) {
                    String digits = v.replaceAll("[^0-9]", "");
                    if (!digits.isEmpty()) return Long.parseLong(digits);
                }
            }
            Locator anchor = card.locator(
                    "a[href*='/pc/jobdetail'], a[href*='jobs.51job.com/'], a.jname[href], a[href*='jobId=']"
            ).first();
            if (anchor.count() > 0) {
                Long id = parseJobIdFromHref(anchor.getAttribute("href"));
                if (id != null) return id;
            }
            Locator innerIdEl = card.locator("[data-jobid], [data-analysis-jobid], [data-job-id]").first();
            if (innerIdEl.count() > 0) {
                for (String attr : new String[]{"data-jobid", "data-analysis-jobid", "data-job-id"}) {
                    String v = innerIdEl.getAttribute(attr);
                    if (v != null && !v.isBlank()) {
                        String digits = v.replaceAll("[^0-9]", "");
                        if (!digits.isEmpty()) return Long.parseLong(digits);
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private boolean jumpToPage(int pageNum) {
        return jumpToPage(pageNum, null);
    }

    private boolean jumpToPage(int pageNum, Long previousApiFirstId) {
        Long previousFirstId = firstListedJobId(resolveCardLocator());
        if (previousFirstId == null) {
            previousFirstId = previousApiFirstId;
        }
        for (int retry = 0; retry < 2; retry++) {
            try {
                if (shouldStop()) return false;
                closeAnyModalOverlays();
                Integer activePage = readActiveSearchPage();
                if (Objects.equals(activePage, pageNum)) {
                    return waitForPageChange(pageNum, previousFirstId, false);
                }
                Runnable clickAction = null;

                // 优先适配新版 Element-UI 分页组件（.el-pagination）
                Locator elPager = page.locator(".el-pagination");
                if (elPager.count() > 0) {
                    try { elPager.first().scrollIntoViewIfNeeded(); } catch (Exception ignored) {}
                    String targetText = String.valueOf(pageNum);
                    Locator pageNums = elPager.first().locator(".el-pager li.number");
                    int numCount = Math.min(pageNums.count(), 15);
                    for (int i = 0; i < numCount; i++) {
                        Locator li = pageNums.nth(i);
                        String txt = safeStr(li.textContent()).trim();
                        if (targetText.equals(txt)) {
                            String cls = safeStr(li.getAttribute("class"));
                            if (!cls.contains("active")) {
                                final Locator targetLi = li;
                                clickAction = targetLi::click;
                            }
                            break;
                        }
                    }
                    if (clickAction == null && (activePage == null || activePage == pageNum - 1)) {
                        Locator nextBtn = elPager.first().locator("button.btn-next").first();
                        if (nextBtn.count() > 0
                                && nextBtn.getAttribute("disabled") == null
                                && !safeStr(nextBtn.getAttribute("class")).contains("disabled")
                                && nextBtn.isEnabled()) {
                            clickAction = nextBtn::click;
                        }
                    }
                    if (clickAction == null) {
                        return false;
                    }
                } else {
                    // 兼容旧版 #jump_page 输入框跳转
                    Locator pageInput = page.locator("#jump_page").first();
                    if (pageInput.count() == 0) return false;
                    clickAction = () -> {
                        pageInput.click();
                        pageInput.fill("");
                        pageInput.fill(String.valueOf(pageNum));
                        Locator jumpBtn = page.locator("span.jumpPage").first();
                        if (jumpBtn.count() > 0) {
                            jumpBtn.click();
                        } else {
                            pageInput.press("Enter");
                        }
                    };
                }

                final Runnable trigger = clickAction;
                boolean[] actionCompleted = {false};
                boolean responseReceived = false;
                try {
                    page.waitForResponse(r -> {
                        try {
                            String u = r.url();
                            return u != null && u.contains("/api/job/search-pc") && r.status() == 200;
                        } catch (Exception ignored) { return false; }
                    }, new Page.WaitForResponseOptions().setTimeout(6_000), () -> {
                        trigger.run();
                        actionCompleted[0] = true;
                    });
                    responseReceived = true;
                } catch (TimeoutError waitEx) {
                    if (!actionCompleted[0]) throw waitEx;
                }
                if (waitForPageChange(pageNum, previousFirstId, responseReceived)) {
                    page.evaluate("window.scrollTo(0, 0)");
                    return true;
                }
            } catch (Exception e) {
                if (checkAndRecordBlock(page)) {
                    return false;
                }
                PlaywrightUtil.sleep(1);
            }
        }
        return false;
    }

    private Integer readActiveSearchPage() {
        try {
            Locator current = page.locator(".el-pager li.number.is-active:visible, .el-pager li.number.active:visible, "
                    + ".el-pagination [aria-current='page']:visible").first();
            return current.count() > 0 ? Integer.valueOf(safeStr(current.textContent()).trim()) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean waitForPageChange(int pageNum, Long previousFirstId, boolean responseReceived) {
        for (int check = 0; check < 5; check++) {
            if (shouldStop()) return false;
            if (checkAndRecordBlock(page)) {
                return false;
            }
            Integer activePage = readActiveSearchPage();
            Long currentFirstId = firstListedJobId(resolveCardLocator());
            if (currentFirstId == null && !lastPageApiEntities.isEmpty()) {
                currentFirstId = lastPageApiEntities.get(0).getJobId();
            }
            if (isConfirmedPageChange(pageNum, activePage, previousFirstId, currentFirstId, responseReceived)) return true;
            if (check < 4) PlaywrightUtil.sleepMs(300);
        }
        return false;
    }

    static boolean isConfirmedPageChange(int targetPage, Integer activePage, Long previousFirstId,
                                         Long currentFirstId, boolean responseReceived) {
        boolean cardChanged = previousFirstId != null && currentFirstId != null && !previousFirstId.equals(currentFirstId);
        if (activePage == null) return cardChanged;
        return activePage == targetPage && (responseReceived || cardChanged || previousFirstId == null);
    }

    /**
     * 核对详情页主岗位身份，防止岗位下线/跳转至其他推荐岗位后错写 JD 或错投目标岗位。
     * 仅在 URL 或主内容区显式携带了与目标不一致的 jobId 时判定为不匹配（兼容无 URL ID 的离线夹具）。
     */
    boolean verifyDetailPageMatchesJob(Page detailPage, Long expectedJobId) {
        if (detailPage == null || expectedJobId == null) return false;
        Long urlJobId = parseJobIdFromHref(safeUrl(detailPage));
        if (urlJobId != null && !expectedJobId.equals(urlJobId)) {
            return false;
        }
        try {
            Locator canonical = detailPage.locator("link[rel='canonical'][href]").first();
            if (canonical.count() > 0) {
                Long canonId = parseJobIdFromHref(canonical.getAttribute("href"));
                if (canonId != null && !expectedJobId.equals(canonId)) {
                    return false;
                }
            }
            Locator primaryIdEls = detailPage.locator(
                    "input[name='jobid'], input[name='jobId'], #hidJobID, " +
                    ".tHeader [data-jobid], .tHeader [data-job-id], .tHjob [data-jobid], .tHjob [data-job-id], " +
                    "[class*='job-detail-header'] [data-jobid], [class*='job-detail-header'] [data-job-id], " +
                    "main [data-jobid], body[data-jobid], [data-main-jobid]"
            );
            int n = Math.min(primaryIdEls.count(), 8);
            for (int i = 0; i < n; i++) {
                Locator el = primaryIdEls.nth(i);
                if (isInsideRecommendationSection(el)) continue;
                for (String attr : new String[]{"data-main-jobid", "data-jobid", "data-job-id", "value"}) {
                    String v = el.getAttribute(attr);
                    if (v != null && !v.isBlank()) {
                        String digits = v.replaceAll("[^0-9]", "");
                        if (!digits.isEmpty()) {
                            long found = Long.parseLong(digits);
                            if (found > 0 && found != expectedJobId) {
                                return false;
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return true;
    }

    /**
     * 若点击申请后页面弹出了二次确认框（而非结果/失败弹窗），在回执判定前完成确认点击，
     * 避免先被判为待核对再由事后清理意外点掉「确定」导致实际发出申请却漏记。
     */
    private void confirmPendingApplyDialogIfNeeded(Page targetPage) {
        if (targetPage == null || shouldStop()) return;
        try {
            // 若已经明确出现成功回执或失败提示，不再尝试点击任何确认按钮
            if (detectScopedApplyFailure(targetPage) != null || hasScopedApplySuccessReceipt(targetPage)) {
                return;
            }
            Locator dialogs = targetPage.locator(".el-dialog, .el-message-box, [role='dialog']");
            int n = Math.min(dialogs.count(), 6);
            for (int i = 0; i < n; i++) {
                Locator dialog = dialogs.nth(i);
                if (!isVisibleSafe(dialog)) continue;
                String txt = safeStr(dialog.textContent()).trim();
                if (txt.isEmpty()) continue;
                // 数量为零的回执同样属于结果弹窗。
                if (APPLY_SUCCESS_PATTERN.matcher(txt).find()) continue;
                Locator confirmBtn = dialog.locator(
                        "button:text-is('确认申请'), button:text-is('确认投递'), " +
                        "button:text-is('继续投递'), button:text-is('立即投递')"
                ).first();
                if ((confirmBtn.count() == 0 || !isVisibleSafe(confirmBtn)) && APPLY_CONFIRMATION_TEXT.matcher(txt).find()) {
                    confirmBtn = dialog.locator(
                            ".el-dialog__footer button:text-is('确定'), .el-message-box__btns button:text-is('确定')"
                    ).first();
                }
                if (confirmBtn.count() > 0 && isVisibleSafe(confirmBtn)) {
                    if (shouldStop()) return;
                    confirmBtn.click(new Locator.ClickOptions().setTimeout(3000));
                    PlaywrightUtil.sleep(2);
                    return;
                }
            }
        } catch (Exception ignored) {}
    }

    private void closeAnyModalOverlays() {
        // 清理遮罩层时只点击安全关闭/取消控件，绝不点击「确定」等可能触发提交的动作按钮
        try {
            for (int t = 0; t < 2; t++) {
                boolean closed = false;
                Locator closeBtn = page.locator(
                        "button.el-dialog__headerbtn, button.el-message-box__headerbtn, " +
                        "button[aria-label='Close'], .van-popup__close-icon, " +
                        ".el-dialog__footer button:has-text('取消'), .el-dialog__footer button:has-text('关闭'), " +
                        ".el-dialog__footer button:has-text('知道了'), .el-message-box__btns button:has-text('取消'), " +
                        ".el-message-box__btns button:has-text('关闭'), .el-message-box__btns button:has-text('知道了')"
                ).first();
                if (closeBtn.count() > 0 && isVisibleSafe(closeBtn)) {
                    try {
                        closeBtn.click(new Locator.ClickOptions().setForce(true).setTimeout(2000));
                        closed = true;
                    } catch (Exception ignored) {}
                }
                if (!closed) break;
                PlaywrightUtil.sleep(1);
            }
        } catch (Exception ignored) {}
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
        // 仅检查 host + path，剔除 query 参数（避免搜索关键词 verify/login 误报风控）
        String hostAndPath = stripQueryAndFragment(safeUrl(targetPage)).toLowerCase(Locale.ROOT);
        if (hostAndPath.contains("captcha") || hostAndPath.contains("waf") || hostAndPath.contains("verify")) {
            return DeliveryBlock.VERIFICATION_REQUIRED;
        }
        boolean loginUrl = hostAndPath.contains("login.51job.com")
                || hostAndPath.contains("passport.51job.com")
                || hostAndPath.contains("/login")
                || hostAndPath.contains("/signin");
        try {
            Locator waf = targetPage.locator(
                    "p.waf-nc-title, script[name^='aliyunwaf_'], #nc_1_n1z, " +
                    "[class*='captcha-modal'], iframe[src*='captcha']"
            ).first();
            if (waf.count() > 0 && isVisibleSafe(waf)) {
                return DeliveryBlock.VERIFICATION_REQUIRED;
            }
            Locator loginLink = targetPage.locator("a.uname:has-text('登录')").first();
            if (loginLink.count() > 0 && isVisibleSafe(loginLink)) {
                return DeliveryBlock.LOGIN_REQUIRED;
            }
        } catch (Exception ignored) {}
        return loginUrl ? DeliveryBlock.LOGIN_REQUIRED : DeliveryBlock.NONE;
    }

    private boolean detectNoJobs51job() {
        try {
            String[] kws = {"暂无职位", "没有符合条件的职位", "暂无符合条件职位", "暂无符合职位", "暂无相关职位"};
            Locator empty = page.locator(".el-empty, .empty, .no-result, .no_res");
            int n = Math.min(empty.count(), 5);
            for (int i = 0; i < n; i++) {
                Locator el = empty.nth(i);
                if (!isVisibleSafe(el)) continue;
                String txt = safeStr(el.textContent());
                for (String kw : kws) {
                    if (txt.contains(kw)) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private String buildSearchUrl(String keyword) {
        StringBuilder url = new StringBuilder(BASE_URL);
        if (config.getJobArea() != null && !config.getJobArea().isEmpty()) {
            url.append(JobUtils.appendListParam("jobArea", config.getJobArea()));
        }
        if (config.getSalary() != null && !config.getSalary().isEmpty()) {
            url.append(JobUtils.appendListParam("salary", config.getSalary()));
        }
        url.append("&keyword=").append(URLEncoder.encode(keyword, StandardCharsets.UTF_8));
        return url.toString();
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
                failedKeywordCount,
                lastScanError,
                Map.of(),
                hitLoginExpired
        );
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        } else {
            log.info(message);
        }
    }

    public static Long parseJobIdFromHref(String href) {
        if (href == null || href.isBlank()) return null;
        try {
            Matcher m = JOB_ID_PARAM_PATTERN.matcher(href);
            if (m.find()) return Long.parseLong(m.group(1));
            Matcher m2 = JOB_ID_HTML_PATTERN.matcher(href);
            if (m2.find()) return Long.parseLong(m2.group(1));
        } catch (Exception ignored) {}
        return null;
    }

    public static String normalizeJobLink(String raw, Long jobId) {
        if (!isBlank(raw)) {
            String t = raw.trim();
            if (t.startsWith("//")) return "https:" + t;
            if (t.startsWith("/")) return "https://we.51job.com" + t;
            return t;
        }
        return jobId != null ? "https://we.51job.com/pc/jobdetail?jobId=" + jobId : null;
    }

    public static String extractDistrictFromArea(String area) {
        if (isBlank(area)) return null;
        String[] parts = area.trim().split("[-·\\s]+");
        if (parts.length >= 2 && !parts[1].isBlank()) {
            return parts[1].trim();
        }
        return null;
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

    private static String extractQueryParam(String url, String key) {
        try {
            String q = new URI(url).getQuery();
            if (q == null) return null;
            for (String part : q.split("&")) {
                int i = part.indexOf('=');
                if (i > 0 && key.equals(part.substring(0, i))) {
                    return URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static ElementHandle safeElementHandle(Locator loc) {
        if (loc == null) return null;
        try {
            return loc.elementHandle(new Locator.ElementHandleOptions().setTimeout(1500));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isVisibleSafe(Locator loc) {
        try { return loc != null && loc.isVisible(); } catch (Exception ignored) { return false; }
    }

    private static String safeUrl(Page p) {
        try { return p != null && p.url() != null ? p.url() : ""; } catch (Exception ignored) { return ""; }
    }

    private static String safeDeliveryStatus(Job51Entity entity) {
        if (entity == null) return "未投递";
        if (Integer.valueOf(1).equals(entity.getDelivered())) return "已投递";
        return isBlank(entity.getDeliveryStatus()) ? "未投递" : entity.getDeliveryStatus();
    }

    private static String safeStr(String s) { return s == null ? "" : s; }
    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (!isBlank(v)) return v.trim();
        }
        return null;
    }

    private static String readText(JsonNode item, String... keys) {
        if (item == null || item.isMissingNode() || item.isNull()) return null;
        for (String k : keys) {
            String v = safeNodeText(item.path(k));
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static String safeNodeText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String v = node.asText(null);
        return (v == null || "null".equalsIgnoreCase(v) || v.isBlank()) ? null : v.trim();
    }

    private static Long readLong(JsonNode... nodes) {
        for (JsonNode n : nodes) {
            if (n == null || n.isMissingNode() || n.isNull()) continue;
            try {
                if (n.isNumber()) {
                    long v = n.asLong();
                    if (v != 0) return v;
                } else {
                    String s = n.asText(null);
                    if (s != null && !s.isBlank() && !"null".equalsIgnoreCase(s)) {
                        long v = Long.parseLong(s.trim());
                        if (v != 0) return v;
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static Double readDouble(JsonNode... nodes) {
        for (JsonNode n : nodes) {
            if (n == null || n.isMissingNode() || n.isNull()) continue;
            try {
                if (n.isNumber()) return n.asDouble();
                String s = n.asText(null);
                if (s != null && !s.isBlank() && !"null".equalsIgnoreCase(s)) {
                    return Double.parseDouble(s.trim());
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static String formatDuration(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        long minutes = seconds / 60L;
        long rem = seconds % 60L;
        return minutes > 0 ? String.format("%d分%d秒", minutes, rem) : String.format("%d秒", rem);
    }
}
