package com.zeqi.worker.boss;

import com.zeqi.application.entity.AiEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.utils.Bot;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.Job;
import com.zeqi.worker.utils.JobUtils;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.FilePayload;
import com.microsoft.playwright.options.WaitForSelectorState;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static com.zeqi.worker.boss.Locators.*;


/**
 * Boss直聘自动投递
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Boss {

    public record SingleDeliverResult(boolean success, boolean unconfirmed, DeliveryBlock block, String message) {}

    private static final SingleDeliverResult NOT_SENT = new SingleDeliverResult(false, false, DeliveryBlock.NONE, null);
    private static final Pattern SEND_LIMIT_NOTICE = Pattern.compile(
            "(?:沟通|打招呼|发送消息|发消息)[^\\n]{0,20}(?:上限|次数已用完|次数已用尽|过于频繁|太频繁)"
                    + "|(?:今日|今天)[^\\n]{0,16}(?:已达上限|达到上限|次数用完)");

    @Setter
    private Page page;
    @Setter
    private BossConfig config;
    private final BossService bossService;
    private final AiService aiService;
    private final BossResumeImageService bossResumeImageService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @Setter
    private ResumeResolutionService resumeResolutionService;
    private Set<String> blackCompanies;
    private Set<String> blackRecruiters;
    private Set<String> blackJobs;
    // 记录 encryptId -> encryptUserId 的映射，用于后续更新投递状态
    private final ConcurrentMap<String, String> encryptIdToUserId = new ConcurrentHashMap<>();
    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private final List<Job> resultList = new ArrayList<>();

    public enum ExecutionMode {
        /** 手动全量遍历模式 */
        FULL_DELIVERY,
        /** 定时/手动增量监控模式（只抓靠前岗位、跳过库中已有岗位、按开关决定是否打招呼） */
        MONITOR_SCAN
    }

    public record NewJobDigest(
            String encryptId,
            String companyName,
            String jobName,
            String salary,
            String location,
            String companyScale,
            String financingStage,
            String hrName,
            String hrActiveStatus,
            String jobUrl,
            boolean autoGreeted,
            String note
    ) {}

    public enum DetailBudgetCap {
        NONE, RUN, DAILY;

        public DetailBudgetCap merge(DetailBudgetCap other) {
            return this == NONE || other == DAILY ? other : this;
        }

        static DetailBudgetCap forDeferredAttempt(int clicksNeeded, int todayUsed, int dailyLimit) {
            return todayUsed + clicksNeeded > dailyLimit ? DAILY : RUN;
        }

        public String label() {
            return this == DAILY ? "今日详情保护上限" : "本轮详情保护上限";
        }

        public String resumeHint(ExecutionMode mode) {
            String action = mode == ExecutionMode.MONITOR_SCAN ? "用「增量快扫」续采" : "按原深度采集方式续采";
            return (this == DAILY ? "明日可" : "可再次") + action;
        }
    }

    public record RunSummary(
            ExecutionMode mode,
            int scannedCount,
            int newJobCount,
            int qualifiedNewJobCount,
            int deliveredCount,
            boolean hitSecurityVerify,
            boolean hitDailyLimit,
            List<NewJobDigest> qualifiedNewJobs,
            int listRefreshedCount,
            int detailClickedCount,
            int changeDetectedCount,
            List<Long> newJobIds,
            Map<Long, List<Long>> newJobIdsByTrack,
            boolean stoppedByUser,
            DetailBudgetCap detailBudgetCap,
            boolean hitLoginExpired
    ) {
        public RunSummary(
                ExecutionMode mode,
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                List<NewJobDigest> qualifiedNewJobs,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                List<Long> newJobIds,
                Map<Long, List<Long>> newJobIdsByTrack,
                boolean stoppedByUser,
                DetailBudgetCap detailBudgetCap
        ) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, hitSecurityVerify,
                    hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount, changeDetectedCount,
                    newJobIds, newJobIdsByTrack, stoppedByUser, detailBudgetCap, false);
        }

        public RunSummary(ExecutionMode mode, int scannedCount, int newJobCount, int qualifiedNewJobCount,
                          int deliveredCount, boolean hitSecurityVerify, boolean hitDailyLimit,
                          List<NewJobDigest> qualifiedNewJobs, int listRefreshedCount, int detailClickedCount,
                          int changeDetectedCount, List<Long> newJobIds, Map<Long, List<Long>> newJobIdsByTrack,
                          boolean stoppedByUser) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, hitSecurityVerify,
                    hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount, changeDetectedCount,
                    newJobIds, newJobIdsByTrack, stoppedByUser, DetailBudgetCap.NONE, false);
        }

        public RunSummary(ExecutionMode mode, int scannedCount, int newJobCount, int qualifiedNewJobCount,
                          int deliveredCount, boolean hitSecurityVerify, boolean hitDailyLimit,
                          List<NewJobDigest> qualifiedNewJobs, int listRefreshedCount, int detailClickedCount,
                          int changeDetectedCount, List<Long> newJobIds, Map<Long, List<Long>> newJobIdsByTrack) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, hitSecurityVerify,
                    hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount, changeDetectedCount,
                    newJobIds, newJobIdsByTrack, false, DetailBudgetCap.NONE, false);
        }

        public RunSummary asStoppedByUser() {
            return new RunSummary(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount,
                    changeDetectedCount, newJobIds, newJobIdsByTrack, true, detailBudgetCap, hitLoginExpired);
        }

        public RunSummary withDetailBudgetCap(DetailBudgetCap cap) {
            return new RunSummary(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount,
                    changeDetectedCount, newJobIds, newJobIdsByTrack, stoppedByUser, cap, hitLoginExpired);
        }

        public RunSummary withLoginExpired(boolean loginExpired) {
            return new RunSummary(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount,
                    changeDetectedCount, newJobIds, newJobIdsByTrack, stoppedByUser, detailBudgetCap, loginExpired);
        }

        public RunSummary(
                ExecutionMode mode,
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                List<NewJobDigest> qualifiedNewJobs,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                List<Long> newJobIds
        ) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount, changeDetectedCount, newJobIds, Map.of());
        }

        public RunSummary(
                ExecutionMode mode,
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                List<NewJobDigest> qualifiedNewJobs
        ) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, 0, scannedCount, 0, List.of());
        }
    }

    /** 列表层被动抓包快照（零点击即可观测在招状态、标签与薪资/经验/学历变化） */
    public record ListCardSnapshot(
            String encryptId,
            String encryptUserId,
            String jobName,
            String salaryDesc,
            String experienceName,
            String degreeName,
            String businessDistrict,
            Double longitude,
            Double latitude,
            String jobLabelsJson
    ) {
        public ListCardSnapshot(
                String encryptId,
                String encryptUserId,
                String jobName,
                String salaryDesc,
                String experienceName,
                String degreeName,
                String businessDistrict,
                Double longitude,
                Double latitude
        ) {
            this(encryptId, encryptUserId, jobName, salaryDesc, experienceName, degreeName, businessDistrict, longitude, latitude, null);
        }
    }

    public enum CardScanAction {
        /** 列表层 0 点击刷新在招时间与坐标，跳过点击详情页 */
        LIST_ONLY_REFRESH,
        DEFER_DETAIL,
        /** 纯新岗位，点击拉取完整详情 */
        FETCH_DETAIL_NEW,
        /** 列表层检测到薪资/经验/学历变动，点击核对完整详情并记变更日志 */
        FETCH_DETAIL_CHANGED,
        /** 已确认停招岗位再次出现在搜索列表中，点击核实是否重启招聘 */
        FETCH_DETAIL_REOPENED,
        /** 未投递的 S/A 高优老岗已过 24h 详情冷却期，在预算内抽检 JD 与精确 HR 活跃度 */
        FETCH_DETAIL_COOLDOWN_EXPIRED,
        /** 无法在列表层识别唯一 ID 时的兼容回退点击 */
        FETCH_DETAIL_FALLBACK
    }

    public static final int DEFAULT_MONITOR_MAX_DETAIL_CLICKS = BossConfig.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT;
    public static final int DEFAULT_DAILY_DETAIL_LIMIT = BossConfig.DEFAULT_MONITOR_DAILY_DETAIL_LIMIT;
    public static final int DEFAULT_DETAIL_COOLDOWN_HOURS = BossConfig.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;

    private static class SecurityVerifyPausedException extends RuntimeException {
        SecurityVerifyPausedException(String message) {
            super(message);
        }
    }

    /** 继承自 SecurityVerifyPausedException 以保证全部内层 try/catch 原样穿透，外层 executeWithSummary 优先单独捕获为登录失效 */
    private static class LoginExpiredException extends SecurityVerifyPausedException {
        LoginExpiredException(String message) {
            super(message);
        }
    }

    private record ParsedJobDetail(
            BossJobDataEntity entity,
            boolean isNewRecord,
            boolean preFiltered,
            int changesRecorded
    ) {}

    @Setter
    private ExecutionMode executionMode = ExecutionMode.FULL_DELIVERY;
    @Setter
    private int initialTodayDeliveredCount = 0;
    @Setter
    private int perRunDetailClickLimit = DEFAULT_MONITOR_MAX_DETAIL_CLICKS;
    @Setter
    private int dailyDetailClickLimit = DEFAULT_DAILY_DETAIL_LIMIT;
    @Setter
    private int detailCooldownHours = DEFAULT_DETAIL_COOLDOWN_HOURS;
    @Setter
    private Set<String> highGradeJobKeys = Collections.emptySet();
    @Setter
    private com.zeqi.application.scoring.service.JobChangeLogService jobChangeLogService;
    @Setter
    private Long activeTrackId;
    @Setter
    private String activeTrackName;
    @Setter
    private List<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity> activeExpectations = Collections.emptyList();

    private int scannedCount = 0;
    private int newJobCount = 0;
    private int listRefreshedCount = 0;
    private int detailClickedCount = 0;
    private int changeDetectedCount = 0;
    private AtomicInteger securityVerifyHitsInRun = new AtomicInteger();
    private String activeCursorScope = null;
    private int activeCardCursorIndex = 0;
    private boolean hitSecurityVerify = false;
    private volatile boolean hitLoginExpired = false;
    private boolean hitDailyLimit = false;
    private DetailBudgetCap detailBudgetCap = DetailBudgetCap.NONE;
    private final List<NewJobDigest> qualifiedNewJobs = new ArrayList<>();
    private final Set<Long> newJobIds = new LinkedHashSet<>();

    /** Boss 首页，UI 搜索的入口 */
    private static final String BOSS_HOME_URL = "https://www.zhipin.com";
    /**
     * true=先回首页、在搜索框里做一次真实 UI 搜索再进列表页；false=直接拼 URL 跳转。
     * <p>
     * 默认关掉。实测 Boss 首页在受控标签页里会一直转圈加载不完，navigate 要 60 秒才返回，
     * 期间 evaluate / locator 全部无限期阻塞（这两个 API 没有默认超时）—— 启动慢、投递卡死、
     * 管理页面按钮没反应都出在这。而岗位列表页在同一个浏览器里是秒开的。
     * 想重新试 UI 搜索路径时再打开。
     */
    private static final boolean USE_UI_SEARCH = false;
    /** 等待页面加载状态的超时（毫秒），绝不能不设 —— 见 waitForPageSettled 的说明 */
    private static final double LOAD_STATE_TIMEOUT = 10_000;
    /** 图片选择完成后，等待聊天区出现本人图片消息的最长时间 */
    private static final int IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS = 45;

    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    // 通过 Lombok @RequiredArgsConstructor 使用构造器注入 bossService 与 aiService

    public void prepare() {
        // 调整 boss_data 表结构：将 encrypt_id、encrypt_user_id 前置
        try { bossService.ensureBossDataColumnOrder(); } catch (Throwable ignore) {}
        // 从数据库加载黑名单
        this.blackCompanies = bossService.getBlackCompanies();
        this.blackRecruiters = bossService.getBlackRecruiters();
        this.blackJobs = bossService.getBlackJobs();

        log.info("黑名单加载完成: 公司({}) 招聘者({}) 职位({})",
                blackCompanies != null ? blackCompanies.size() : 0,
                blackRecruiters != null ? blackRecruiters.size() : 0,
                blackJobs != null ? blackJobs.size() : 0);
        // 不在页面初始化阶段入库，仅用于后续点击卡片时按需入库
    }

    /**
     * 执行投递 / 监控扫描
     */
    public int execute() {
        return executeWithSummary().deliveredCount();
    }

    /**
     * 执行一轮扫描（按 executionMode 与 autoGreet 开关决定是否自动打招呼），返回结构化汇总。
     */
    public RunSummary executeWithSummary() {
        return executeWithSummary(new AtomicInteger());
    }

    public RunSummary executeWithSummary(AtomicInteger securityVerifyHitsInRun) {
        scannedCount = 0;
        newJobCount = 0;
        listRefreshedCount = 0;
        detailClickedCount = 0;
        changeDetectedCount = 0;
        this.securityVerifyHitsInRun = securityVerifyHitsInRun;
        activeCursorScope = null;
        activeCardCursorIndex = 0;
        hitSecurityVerify = false;
        hitLoginExpired = false;
        hitDailyLimit = false;
        detailBudgetCap = DetailBudgetCap.NONE;
        qualifiedNewJobs.clear();
        newJobIds.clear();
        resultList.clear();

        if (!isAutoGreetEnabled()) {
            log.info("自动打招呼开关已关闭，本轮将以【只监控入库】模式运行（不会主动发消息）");
            if (progressCallback != null) {
                progressCallback.accept("自动打招呼已关闭：本次仅扫描新岗位并推送提醒", 0, 0);
            }
        }

        boolean runExpectFeed = Boolean.TRUE.equals(config.getEnableExpectFeed())
                && activeExpectations != null && !activeExpectations.isEmpty();
        boolean runKeywordSearch = !Boolean.FALSE.equals(config.getEnableKeywordSearch());
        List<String> validKeywords = config.getKeywords() != null
                ? config.getKeywords().stream().filter(k -> k != null && !k.isBlank()).toList()
                : Collections.emptyList();
        boolean hasKeywordWork = runKeywordSearch && !validKeywords.isEmpty();

        if (!runExpectFeed && !hasKeywordWork) {
            String warnMsg = Boolean.TRUE.equals(config.getEnableExpectFeed()) && (activeExpectations == null || activeExpectations.isEmpty())
                    ? "当前未绑定已启用的 Boss 自选期望，且未启用关键词搜索；请在平台配置中同步/绑定自选期望或开启关键词搜索"
                    : "当前未开启采集通道或搜索关键词为空，已跳过本轮扫描";
            log.warn(warnMsg);
            if (progressCallback != null) progressCallback.accept(warnMsg, 0, 0);
        }

        try {
            // 优先通道 1：平台自选求职期望推荐流（与关键词通道共享本轮与当日详情预算，自然先到先得）
            if (runExpectFeed) {
                for (com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity expect : activeExpectations) {
                    if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                        if (progressCallback != null) progressCallback.accept("用户取消任务", 0, 0);
                        break;
                    }
                    scanExpectationFeed(expect);
                    if (hitSecurityVerify || hitLoginExpired || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                        break;
                    }
                }
            }

            // 辅助通道 2：关键词精准搜索（沿用本轮剩余详情预算，补足平台推荐盲区）
            if (hasKeywordWork && !hitSecurityVerify && !hitLoginExpired
                    && !(shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                List<String> cities = (config.getCityCode() != null && !config.getCityCode().isEmpty())
                        ? config.getCityCode()
                        : List.of(BossService.NATIONWIDE_CITY_CODE);
                for (String cityCode : cities) {
                    if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                        if (progressCallback != null) progressCallback.accept("用户取消任务", 0, 0);
                        break;
                    }
                    postJobByCity(cityCode);
                    if (hitSecurityVerify || hitLoginExpired || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                        break;
                    }
                }
            }
        } catch (LoginExpiredException e) {
            hitLoginExpired = true;
            log.warn("检测到 Boss 登录态失效，提前结束本轮扫描: {}", e.getMessage());
            if (progressCallback != null) {
                progressCallback.accept("Boss 直聘登录态已失效，本轮已暂停，请重新扫码登录", 0, 0);
            }
        } catch (SecurityVerifyPausedException e) {
            hitSecurityVerify = true;
            log.warn("触发安全验证，提前结束本轮扫描: {}", e.getMessage());
            if (progressCallback != null) {
                progressCallback.accept("触发Boss安全验证，本轮已暂停，请在浏览器完成验证", 0, 0);
            }
        }

        return new RunSummary(
                executionMode,
                scannedCount,
                newJobCount,
                qualifiedNewJobs.size(),
                resultList.size(),
                hitSecurityVerify,
                hitDailyLimit,
                new ArrayList<>(qualifiedNewJobs),
                listRefreshedCount,
                detailClickedCount,
                changeDetectedCount,
                List.copyOf(newJobIds)
        ).withDetailBudgetCap(detailBudgetCap).withLoginExpired(hitLoginExpired);
    }

    /**
     * 对已入库的单条岗位执行一键打招呼（由用户在管理后台手动点“打招呼”触发，不受 autoGreet 自动开关限制）
     */
    public boolean deliverSingleJob(BossJobDataEntity entity) {
        return deliverSingleJob(entity, null);
    }

    /**
     * 对已入库的单条岗位执行一键打招呼，传入非空 customGreeting 时直接发送用户审阅后的定制开场白（跳过运行时二次 AI 生成）。
     */
    public boolean deliverSingleJob(BossJobDataEntity entity, String customGreeting) {
        return deliverSingleJob(entity, customGreeting, null, null);
    }

    /**
     * 对已入库的单条岗位执行一键打招呼，支持单次覆盖「附带图片简历」「遇继续沟通仍发送」与「指定简历版本」。
     */
    public boolean deliverSingleJob(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride
    ) {
        return deliverSingleJob(entity, customGreeting, sendImgResumeOverride, allowRepeatChatOverride, null);
    }

    public boolean deliverSingleJob(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride
    ) {
        return deliverSingleJob(entity, customGreeting, sendImgResumeOverride, allowRepeatChatOverride, resumeIdOverride, null);
    }

    public boolean deliverSingleJob(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride,
            Long trackIdOverride
    ) {
        return deliverSingleJob(entity, customGreeting, sendImgResumeOverride, allowRepeatChatOverride,
                resumeIdOverride, trackIdOverride, null);
    }

    public boolean deliverSingleJob(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride,
            Long trackIdOverride,
            PreviewSelection expectedResume
    ) {
        return deliverSingleJobWithResult(entity, customGreeting, sendImgResumeOverride, allowRepeatChatOverride,
                resumeIdOverride, trackIdOverride, expectedResume).success();
    }

    public SingleDeliverResult deliverSingleJobWithResult(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride,
            Long trackIdOverride,
            PreviewSelection expectedResume
    ) {
        if (entity == null) {
            return NOT_SENT;
        }
        String detailUrl = entity.getJobUrl();
        if ((detailUrl == null || detailUrl.isBlank()) && entity.getEncryptId() != null && !entity.getEncryptId().isBlank()) {
            detailUrl = "https://www.zhipin.com/job_detail/" + entity.getEncryptId() + ".html";
        }
        if (detailUrl == null || detailUrl.isBlank()) {
            log.warn("单条投递失败：岗位缺少详情链接，id={}", entity.getId());
            return NOT_SENT;
        }
        if (entity.getEncryptId() != null && entity.getEncryptUserId() != null) {
            encryptIdToUserId.put(entity.getEncryptId(), entity.getEncryptUserId());
        }
        Job job = new Job();
        job.setJobName(entity.getJobName() != null ? entity.getJobName() : "");
        job.setSalary(entity.getSalary() != null ? entity.getSalary() : "");
        job.setJobArea(entity.getLocation() != null ? entity.getLocation() : "");
        job.setCompanyName(entity.getCompanyName() != null ? entity.getCompanyName() : "");
        job.setRecruiter(entity.getHrName() != null ? entity.getHrName() : "");
        job.setJobInfo(entity.getJobDescription() != null ? entity.getJobDescription() : "");

        String keyword = (config != null && config.getKeywords() != null && !config.getKeywords().isEmpty())
                ? config.getKeywords().get(0)
                : job.getJobName();
        return submitByDetailUrl(
                detailUrl,
                keyword,
                job,
                entity.getEncryptId(),
                entity.getEncryptUserId(),
                customGreeting,
                sendImgResumeOverride,
                allowRepeatChatOverride,
                resumeIdOverride,
                entity.getId(),
                trackIdOverride,
                expectedResume
        );
    }

    public static boolean resolveEffectiveFlag(Boolean overrideValue, Boolean configDefault) {
        if (overrideValue != null) {
            return Boolean.TRUE.equals(overrideValue);
        }
        return Boolean.TRUE.equals(configDefault);
    }

    private boolean isAutoGreetEnabled() {
        return config != null
                && Boolean.TRUE.equals(config.getAutoGreet())
                && !Boolean.TRUE.equals(config.getDebugger());
    }

    private int resolveMonitorMaxScan() {
        if (config != null && config.getMonitorMaxScan() != null) {
            return Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorScan(), config.getMonitorMaxScan()));
        }
        return BossConfig.DEFAULT_MONITOR_MAX_SCAN;
    }

    private int resolveFullMaxScan() {
        if (config != null && config.getFullMaxScan() != null) {
            return Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullScan(), config.getFullMaxScan()));
        }
        return BossConfig.DEFAULT_FULL_MAX_SCAN;
    }

    private boolean isFullRefreshExistingEnabled() {
        return config != null && Boolean.TRUE.equals(config.getFullRefreshExisting());
    }

    private int resolveDailyGreetLimit() {
        if (config != null && config.getDailyGreetLimit() != null && config.getDailyGreetLimit() > 0) {
            return config.getDailyGreetLimit();
        }
        return BossConfig.DEFAULT_DAILY_GREET_LIMIT;
    }

    /**
     * 获取结果列表
     */
    public List<Job> getResultList() {
        return new ArrayList<>(resultList);
    }

    /**
     * 更新黑名单（从聊天记录中）
     */
    public Map<String, Set<String>> updateBlacklistFromChats() {
        page.navigate("https://www.zhipin.com/web/geek/chat");
        PlaywrightUtil.sleep(3);

        int newBlacklistCount = 0;
        boolean shouldBreak = false;
        while (!shouldBreak) {
            try {
                Locator bottomLocator = page.locator(FINISHED_TEXT);
                if (bottomLocator.count() > 0 && "没有更多了".equals(bottomLocator.textContent())) {
                    shouldBreak = true;
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception ignore) {
            }

            Locator items = page.locator(CHAT_LIST_ITEM);
            int itemCount = items.count();

            for (int i = 0; i < itemCount; i++) {
                try {
                    Locator companyElements = page.locator(COMPANY_NAME_IN_CHAT);
                    Locator messageElements = page.locator(LAST_MESSAGE);

                    if (i >= companyElements.count() || i >= messageElements.count()) {
                        break;
                    }

                    String companyName = null;
                    String message = null;
                    int retryCount = 0;

                    while (true) {
                        try {
                            companyName = companyElements.nth(i).textContent();
                            message = messageElements.nth(i).textContent();
                            break;
                        } catch (SecurityVerifyPausedException e) {
                            throw e;
                        } catch (Exception e) {
                            retryCount++;
                            if (retryCount >= 2) {
                                log.info("尝试获取元素文本2次失败，放弃本次获取");
                                break;
                            }
                            log.info("页面元素已变更，正在重试第{}次获取元素文本...", retryCount);
                            PlaywrightUtil.sleep(1);
                        }
                    }

                    if (companyName != null && message != null) {
                        boolean match = message.contains("不") || message.contains("感谢") || message.contains("但")
                                || message.contains("遗憾") || message.contains("需要本") || message.contains("对不");
                        boolean nomatch = message.contains("不是") || message.contains("不生");
                        if (match && !nomatch) {
                            if (blackCompanies.stream().anyMatch(companyName::contains)) {
                                continue;
                            }
                            companyName = companyName.replaceAll("\\.{3}", "");
                            if (companyName.matches(".*(\\p{IsHan}{2,}|[a-zA-Z]{4,}).*")) {
                                blackCompanies.add(companyName);
                                // 保存到数据库
                                bossService.addBlacklist("company", companyName);
                                newBlacklistCount++;
                                log.info("黑名单公司：【{}】，信息：【{}】", companyName, message);
                            }
                        }
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Exception e) {
                    log.error("寻找黑名单公司异常...", e);
                }
            }

            try {
                Locator scrollElement = page.locator(SCROLL_LOAD_MORE);
                if (scrollElement.count() > 0) {
                    scrollElement.scrollIntoViewIfNeeded();
                } else {
                    page.evaluate("window.scrollTo(0, document.body.scrollHeight);");
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception e) {
                log.error("滚动元素出错", e);
                break;
            }
        }
        log.info("黑名单公司数量：{}，本次新增：{}", (blackCompanies != null ? blackCompanies.size() : 0), newBlacklistCount);

        Map<String, Set<String>> result = new HashMap<>();
        result.put("blackCompanies", new HashSet<>(blackCompanies != null ? blackCompanies : Collections.emptySet()));
        result.put("blackRecruiters", new HashSet<>(blackRecruiters != null ? blackRecruiters : Collections.emptySet()));
        result.put("blackJobs", new HashSet<>(blackJobs != null ? blackJobs : Collections.emptySet()));
        return result;
    }

    private static boolean isBossJobListApiUrl(String url) {
        if (url == null) return false;
        return url.contains("/wapi/zpgeek/search/joblist.json")
                || url.contains("/wapi/zpgeek/pc/recommend/job/list");
    }

    /**
     * T-18（P2-A）：按平台自选求职期望采集 Boss 推荐职位流，复用列表抓包、零点击老岗刷新、P1 预算上限与熔断保护。
     */
    private void scanExpectationFeed(com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity expect) {
        if (expect == null || expect.getExpectId() == null || expect.getExpectId().isBlank()) return;
        String expectId = expect.getExpectId().trim();
        String expectLabel = (expect.getExpectLabel() != null && !expect.getExpectLabel().isBlank())
                ? expect.getExpectLabel().trim()
                : (expect.getPositionName() != null ? expect.getPositionName().trim() : expectId);
        String sessionLabel = "自选期望·" + expectLabel;
        // 实机校准：Boss PC 端 /web/geek/job-recommend 会 302 跳转至 /web/geek/jobs 且忽略 ?expectId 参数，
        // 需直达 /web/geek/jobs 后在顶部 .expect-list a.expect-item 切换具体自选期望标签
        String targetUrl = BossPlatformFeedProvider.BOSS_JOBS_URL;
        String cityCode = (expect.getCityCode() != null && !expect.getCityCode().isBlank())
                ? expect.getCityCode().trim() : BossService.NATIONWIDE_CITY_CODE;
        scanJobListSession(
                sessionLabel,
                targetUrl,
                cityCode,
                "expect:" + expectId,
                com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED,
                null,
                expectId,
                expectLabel,
                expect
        );
    }

    private void postJobByCity(String cityCode) {
        String searchUrl = getSearchUrl(cityCode);
        if (config.getKeywords() == null) return;
        for (String keyword : config.getKeywords()) {
            if (keyword == null || keyword.isBlank()) continue;
            // 检查是否需要停止
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                if (progressCallback != null) progressCallback.accept("用户取消投递", 0, 0);
                return;
            }
            // 使用 URLEncoder 对关键词进行编码
            String encodedKeyword = URLEncoder.encode(keyword, StandardCharsets.UTF_8);
            String url = searchUrl + (searchUrl.contains("?") ? "&" : "?") + "query=" + encodedKeyword;
            scanJobListSession(
                    keyword,
                    url,
                    cityCode,
                    cityCode + "|" + keyword,
                    com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH,
                    keyword,
                    null,
                    null,
                    null
            );
            if (hitSecurityVerify || hitLoginExpired || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                return;
            }
        }
    }

    /**
     * 在 Boss /web/geek/jobs 顶部切换至对应自选求职期望标签（实机校准 DOM：.expect-list a.expect-item）。
     *
     * @return 是否成功定位并激活目标期望标签（未找到时返回 false，避免将默认混合推荐流错标为该期望）
     */
    private static final String EXPECTATION_TAB_PROBE_SCRIPT = """
            ([targetId, targetName, targetCity]) => {
              for (const old of document.querySelectorAll('[data-zeqi-expect-target]')) {
                old.removeAttribute('data-zeqi-expect-target');
              }
              const selectors = '.expect-list a.expect-item, .expect-list a, .expect-list li, .expect-item, .recommend-expect-list a, .recommend-expect-list li, [data-expect-id]';
              const items = Array.from(document.querySelectorAll(selectors));
              const ACTIVE_RE = /(^|[\\s_-])(active|selected|current|cur|on)($|[\\s_-])/i;
              let matchedById = null;
              let matchedPosAndCity = null;
              let matchedPosOnly = null;
              for (const el of items) {
                const dataId = (el.getAttribute('data-expect-id') || el.getAttribute('data-id') || '').trim();
                const href = el.getAttribute('href');
                const hrefId = href ? new URL(href, location.href).searchParams.get('expectId') : null;
                const text = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim();
                if (el.getClientRects().length === 0 || !text || text === '推荐') continue;
                if (targetId && !targetId.startsWith('dom:') && !targetId.startsWith('pos:')
                    && (dataId === targetId || hrefId === targetId)) {
                  matchedById = el;
                  break;
                }
                const hasRealTargetId = targetId && !targetId.startsWith('dom:') && !targetId.startsWith('pos:');
                if (hasRealTargetId && (dataId || hrefId)) continue;
                if (targetName && text.includes(targetName)) {
                  if (targetCity && text.includes(targetCity)) {
                    matchedPosAndCity ??= el;
                  } else if (!targetCity) {
                    matchedPosOnly ??= el;
                  }
                }
              }
              const matched = matchedById || matchedPosAndCity || matchedPosOnly;
              if (!matched) return 'NOT_FOUND';
              const active = el => el && (ACTIVE_RE.test(el.className || '')
                  || el.getAttribute('aria-selected') === 'true' || el.getAttribute('aria-current') === 'true');
              if (active(matched) || active(matched.closest('li,[role=tab]'))) {
                return 'ALREADY_ACTIVE';
              }
              matched.setAttribute('data-zeqi-expect-target', '1');
              return 'CLICK';
            }
            """;

    private boolean trySelectExpectationTab(
            com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity expect,
            Map<String, Map<String, ListCardSnapshot>> listSnapshotsByEncryptId,
            Map<String, String> entryDetails
    ) {
        if (page == null || expect == null) return false;
        String posName = expect.getPositionName() != null ? expect.getPositionName().trim() : "";
        String cityName = expect.getCityName() != null ? expect.getCityName().trim() : "";
        String expectId = expect.getExpectId() != null ? expect.getExpectId().trim() : "";
        String label = expect.getExpectLabel() != null && !expect.getExpectLabel().isBlank()
                ? expect.getExpectLabel().trim() : posName;
        if (posName.isEmpty() && expectId.isEmpty()) return false;

        List<String> target = List.of(expectId, posName, cityName);
        Set<Request> refreshRequests = Collections.newSetFromMap(new IdentityHashMap<>());
        AtomicBoolean clickStarted = new AtomicBoolean();
        Consumer<Request> refreshListener = request -> {
            if (clickStarted.get() && isBossJobListApiUrl(request.url())) refreshRequests.add(request);
        };
        boolean refreshListenerAttached = false;
        try {
            page.waitForSelector(".expect-list a, .expect-list li, .expect-item, .recommend-expect-list a, "
                    + ".recommend-expect-list li, [data-expect-id]", new Page.WaitForSelectorOptions().setTimeout(4_000));
            Object status = page.evaluate(EXPECTATION_TAB_PROBE_SCRIPT, target);
            if ("ALREADY_ACTIVE".equals(status)) return true;
            if (!"CLICK".equals(status)) return false;

            listSnapshotsByEncryptId.clear();
            entryDetails.clear();
            Map<String, Map<String, ListCardSnapshot>> refreshed = new HashMap<>();
            Locator tab = page.locator("[data-zeqi-expect-target='1']").first();
            page.onRequest(refreshListener);
            refreshListenerAttached = true;
            Response response = page.waitForResponse(
                    r -> isBossJobListApiUrl(r.url()) && refreshRequests.contains(r.request())
                            && isSuccessfulHttpResponse(r) && collectListCardSnapshots(r.text(), refreshed),
                    new Page.WaitForResponseOptions().setTimeout(8_000),
                    () -> {
                        warnIfSecurityCheck(label);
                        clickStarted.set(true);
                        tab.click(new Locator.ClickOptions().setTimeout(4_000));
                    }
            );
            warnIfSecurityCheck(label);
            if (response == null) return false;

            page.waitForCondition(() -> "ALREADY_ACTIVE".equals(page.evaluate(EXPECTATION_TAB_PROBE_SCRIPT, target)),
                    new Page.WaitForConditionOptions().setTimeout(2_000));
            if (!"ALREADY_ACTIVE".equals(page.evaluate(EXPECTATION_TAB_PROBE_SCRIPT, target))) return false;
            listSnapshotsByEncryptId.clear();
            listSnapshotsByEncryptId.putAll(refreshed);
            return true;
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (RuntimeException e) {
            if (page.isClosed()) return false;
            warnIfSecurityCheck(label);
            log.warn("【自选期望·{}】未确认 Boss 期望标签已激活并刷新列表，本轮跳过：{}", label, e.getMessage());
            return false;
        } finally {
            try {
                if (refreshListenerAttached) page.offRequest(refreshListener);
                page.evaluate("() => document.querySelectorAll('[data-zeqi-expect-target]').forEach(el => el.removeAttribute('data-zeqi-expect-target'))");
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (RuntimeException e) {
                log.debug("清理期望标签标记失败：{}", e.getMessage());
            }
        }
    }

    private void scanJobListSession(
            String keyword,
            String url,
            String cityCode,
            String cursorPrefix,
            String sourceType,
            String sourceKeyword,
            String sourceExpectId,
            String sourceExpectLabel,
            com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity expectToActivate
    ) {
            int postCount = 0;
            // 单个关键词/期望失败不该让整个投递任务中止，下面整段都包在 try 里
            Map<String, Map<String, ListCardSnapshot>> listSnapshotsByEncryptId = new ConcurrentHashMap<>();
            Map<String, String> entryDetails = new HashMap<>();
            Consumer<Response> entryDetailListener = response -> cacheEntryDetail(response, entryDetails);
            Consumer<Response> jobListListener = resp -> {
                try {
                    String rUrl = resp.url();
                    if (isBossJobListApiUrl(rUrl)
                            && isSuccessfulHttpResponse(resp)) {
                        String body = resp.text();
                        inspectBossApiResponseAuthStatus(body, rUrl);
                        collectListCardSnapshots(body, listSnapshotsByEncryptId);
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Throwable ignore) {}
            };
            page.onResponse(jobListListener);
            page.onResponse(entryDetailListener);
            try {
            // 预加载库内已有岗位映射，支持列表层零点击识别与 Diff
            Map<String, Map<String, BossJobDataEntity>> existingByEncryptId = new HashMap<>();
            try {
                for (BossJobDataEntity existingJob : bossService.listAllBossJobs()) {
                    if (existingJob != null && existingJob.getEncryptId() != null && !existingJob.getEncryptId().isBlank()) {
                        existingByEncryptId.computeIfAbsent(existingJob.getEncryptId().trim(), key -> new HashMap<>())
                                .putIfAbsent(BossService.buildBossJobKey(existingJob), existingJob);
                    }
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception ignore) {}

            // 进列表页 + 等列表渲染，整段带重试
            openJobListWithRetry(keyword, url, cityCode);
            warnIfSecurityCheck(keyword);
            if (expectToActivate != null) {
                if (!trySelectExpectationTab(expectToActivate, listSnapshotsByEncryptId, entryDetails)) {
                    return;
                }
            }

            // 监控/增量快扫可选：优先尝试切换网页「最新」排序，无入口时平滑回退默认推荐序
            boolean usingLatestSort = false;
            if (executionMode == ExecutionMode.MONITOR_SCAN
                    && config != null
                    && Boolean.TRUE.equals(config.getMonitorPreferLatestSort())) {
                usingLatestSort = trySwitchToLatestSort(keyword, listSnapshotsByEncryptId, entryDetails::clear);
            }

            // 1. 基于 footer 出现滚动到底，确保加载全部岗位
            int lastCount = -1;
            int stableTries = 0;
            int staleHits = 0;
            // 上限 300 轮：原来写的是 5000，而且 stableTries 只触发强制触底、从不退出循环，
            // 一旦 footer 选择器匹配不到就会空转几千轮，每轮一次 evaluate + count，
            // 能把 playwright 线程占死几十分钟 —— 整个应用跟着卡住、投递任务也永远结束不了。
            boolean loadedAll = false;
            for (int i = 0; i < 300; i++) {
                warnIfSecurityCheck(keyword);
                // 停止检查：滚动加载过程中也要及时响应
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", 0, 0);
                    return;
                }
                // 滚动加载期间 Boss 会频繁增删 frame，Playwright 派发这些事件时可能
                // 引用到已销毁的 frame（Object doesn't exist: frame@...），异常会顺着
                // 当时在飞的那个调用抛出来。这类异常和调用本身无关，跳过这一轮继续滚就行。
                try {
                    // footer 可见不能立刻就当作"加载完了"：窗口最大化时首屏很短，
                    // 第一轮 footer 就是可见的，会导致只拿到首屏 15 个岗位就退出
                    // （实测同样的搜索条件，正常滚完是 300 个）。
                    // 必须先滚一段、并且连着几轮没有新增岗位，footer 才算数。
                    boolean footerVisible = false;
                    Locator footer = page.locator("div#footer, #footer");
                    if (footer.count() > 0 && footer.first().isVisible()) {
                        footerVisible = true;
                    }
                    if (footerVisible && stableTries >= 2) {
                        log.info("【{}】已滚动到底部且连续 {} 轮无新增，判定加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                    // 按视口高度渐进滚动，触发懒加载
                    warnIfSecurityCheck(keyword);
                    page.evaluate("() => window.scrollBy(0, Math.floor(window.innerHeight * 1.5))");

                    // 获取卡片数量变化，判断是否需要强制触底
                    Locator cardsProbe = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
                    int currentCount = cardsProbe.count();
                    int targetMaxScan = executionMode == ExecutionMode.MONITOR_SCAN
                            ? resolveMonitorMaxScan() : resolveFullMaxScan();
                    if (currentCount >= targetMaxScan) {
                        log.info("【{}】{}已加载 {} 个岗位（达到单轮每词上限 {}），停止继续滚动",
                                keyword, executionMode == ExecutionMode.MONITOR_SCAN ? "监控模式" : "深度建库模式",
                                currentCount, targetMaxScan);
                        loadedAll = true;
                        break;
                    }
                    if (currentCount == lastCount) {
                        stableTries++;
                    } else {
                        stableTries = 0;
                    }
                    lastCount = currentCount;

                    if (stableTries >= 3) { // 连续多次无新增，则强制触底一次
                        warnIfSecurityCheck(keyword);
                        page.evaluate("() => window.scrollTo(0, document.body.scrollHeight)");
                        // 触底不再等待，继续检测 footer 出现
                    }
                    // 强制触底之后仍然连着好几轮没有新岗位，就认定加载完了。
                    // 不能只靠 footer —— Boss 有些版式根本没有 #footer，只等它就是死循环。
                    if (stableTries >= 8) {
                        log.info("【{}】连续 {} 轮没有新增岗位，判定已加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Exception e) {
                    if (!isStaleObjectError(e)) {
                        throw e;
                    }
                    staleHits++;
                    if (staleHits > 20) {
                        log.warn("【{}】滚动期间反复出现失效对象异常({}次)，停止继续加载", keyword, staleHits);
                        break;
                    }
                    PlaywrightUtil.sleep(1);
                }
            }
            if (!loadedAll) {
                log.warn("【{}】滚动到达 300 轮上限仍未确认加载完毕，按当前已加载的岗位继续", keyword);
            }
            // 统计最终岗位数量
            int loadedCount = countJobCards();
            log.info("【{}】岗位已全部加载，总数:{}", keyword, loadedCount);
            progressCallback.accept("岗位加载完成：" + keyword, 0, loadedCount);

            // 2. 回到页面顶部
            warnIfSecurityCheck(keyword);
            page.evaluate("window.scrollTo(0, 0);");
            PlaywrightUtil.sleep(1);

            // 3. 逐个遍历岗位（快扫与深度建库模式均受对应每词上限保护）
            Locator cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");
            int count = cards.count();
            int targetMaxScan = executionMode == ExecutionMode.MONITOR_SCAN
                    ? resolveMonitorMaxScan() : resolveFullMaxScan();
            int scanLimit = Math.min(count, targetMaxScan);

            // 冷启动基线识别：通过抽样当前列表卡片与已有库内记录的重合率，区分“首次建库/新关键词基线” vs “增量复扫新冒出的岗位”
            int probedCards = 0;
            int matchedExisting = 0;
            if (!existingByEncryptId.isEmpty() && scanLimit > 0) {
                int probeLimit = Math.min(scanLimit, 30);
                for (int p = 0; p < probeLimit; p++) {
                    warnIfSecurityCheck(keyword);
                    String pid = extractCardEncryptId(cards.nth(p));
                    if (pid != null && !pid.isBlank()) {
                        probedCards++;
                        if (existingByEncryptId.containsKey(pid)) {
                            matchedExisting++;
                        }
                    }
                }
            }
            boolean baselineScanForKeyword = isBaselineKeywordScan(existingByEncryptId.size(), probedCards, matchedExisting);
            log.info("【{}】扫描性质判定：{}（库内已有={}，抽样卡片={}，重合={}）",
                    keyword, baselineScanForKeyword ? "首次建库/新词基线" : "增量复扫",
                    existingByEncryptId.size(), probedCards, matchedExisting);

            boolean monitor = executionMode == ExecutionMode.MONITOR_SCAN;
            String modeScopeSuffix = monitor
                    ? (usingLatestSort ? "|latest" : "")
                    : "|full";
            page.offResponse(entryDetailListener);
            String cursorScope = cursorPrefix + modeScopeSuffix
                    + (activeTrackId == null ? "" : "|track=" + activeTrackId);
            int savedCursor = scanLimit > 0 ? bossService.getDetailCursor(cursorScope) : 0;
            int startIndex = scanLimit > 0 ? Math.floorMod(savedCursor, scanLimit) : 0;
            boolean deferred = false;
            for (int step = 0; step < scanLimit; step++) {
                int i = (startIndex + step) % scanLimit;
                activeCursorScope = cursorScope;
                activeCardCursorIndex = i;
                warnIfSecurityCheck(keyword);
                // 检查是否需要停止
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    if (progressCallback != null) progressCallback.accept("用户取消任务", i, scanLimit);
                    return;
                }

                // 重新获取卡片，避免元素过期
                cards = page.locator("//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]");

                // 两级低风控复扫决策：先从列表抓包/卡片链接零点击识别岗位，避免无意义重复点击详情页
                String cardEncryptId = extractCardEncryptId(cards.nth(i));
                Map<String, ListCardSnapshot> snapshots = cardEncryptId != null
                        ? listSnapshotsByEncryptId.getOrDefault(cardEncryptId, Map.of()) : Map.of();
                ListCardSnapshot listSnap = snapshots.size() == 1 ? snapshots.values().iterator().next() : null;
                Map<String, BossJobDataEntity> existing = cardEncryptId != null
                        ? existingByEncryptId.getOrDefault(cardEncryptId, Map.of()) : Map.of();
                BossJobDataEntity existingJob = snapshots.size() > 1 ? null
                        : matchListObservation(cardEncryptId, listSnap, existing);
                LocalDateTime scanNow = LocalDateTime.now();
                String cachedDetail = i == 0 && snapshots.size() <= 1 ? entryDetails.get(cardEncryptId) : null;
                int clicksNeeded = cachedDetail != null ? 0 : (i == 0 && count > 1 ? 2 : 1);

                BossJobDataEntity legacyJob = cardEncryptId != null ? existing.get(cardEncryptId) : null;
                boolean alreadyDelivered = isDelivered(existingJob) || isDelivered(legacyJob);
                boolean effectiveFullRefresh = isFullRefreshExistingEnabled()
                        || (!monitor && isAutoGreetEnabled() && !alreadyDelivered);
                int todayUsed = bossService.countTodayDetailFetches();
                CardScanAction cardAction = decideCardScanAction(
                        executionMode,
                        existingJob,
                        listSnap,
                        highGradeJobKeys,
                        detailClickedCount,
                        perRunDetailClickLimit,
                        todayUsed,
                        dailyDetailClickLimit,
                        detailCooldownHours,
                        scanNow,
                        effectiveFullRefresh,
                        clicksNeeded
                );

                if (cardAction == CardScanAction.LIST_ONLY_REFRESH && existingJob != null) {
                    boolean observed = bossService.recordBossJobListOnlyObservation(
                            existingJob.getId(),
                            listSnap != null ? listSnap.longitude() : null,
                            listSnap != null ? listSnap.latitude() : null,
                            listSnap != null ? listSnap.businessDistrict() : null,
                            scanNow,
                            sourceKeyword,
                            activeTrackId,
                            listSnap != null ? listSnap.jobLabelsJson() : null
                    );
                    if (sourceExpectId != null && !sourceExpectId.isBlank()) {
                        bossService.backfillBossJobSourceExpectIfMissing(existingJob.getId(), sourceExpectId, sourceExpectLabel);
                    }
                    if (observed && activeTrackId != null
                            && !JobTrackService.parseTrackIds(existingJob.getTrackIdsJson()).contains(activeTrackId)) {
                        existingJob.setTrackIdsJson(JobTrackService.mergeTrackIdsJson(existingJob.getTrackIdsJson(), activeTrackId));
                        newJobIds.add(existingJob.getId());
                    }
                    scannedCount++;
                    listRefreshedCount++;
                    if (progressCallback != null) {
                        progressCallback.accept(
                                "零点击刷新在招：" + (existingJob.getJobName() != null ? existingJob.getJobName() : ""),
                                i + 1, scanLimit);
                    }
                    continue;
                }

                if (cardAction == CardScanAction.DEFER_DETAIL) {
                    DetailBudgetCap cap = DetailBudgetCap.forDeferredAttempt(clicksNeeded, todayUsed, dailyDetailClickLimit);
                    detailBudgetCap = detailBudgetCap.merge(cap);
                    if (!deferred) {
                        bossService.setDetailCursor(cursorScope, i);
                        deferred = true;
                        String capNotice = String.format("已达%s（本轮 %d/%d · 今日 %d/%d），已记录断点 #%d，%s",
                                cap.label(), detailClickedCount, perRunDetailClickLimit, todayUsed, dailyDetailClickLimit,
                                i + 1, cap.resumeHint(executionMode));
                        log.info("【{}】{}", keyword, capNotice);
                        if (progressCallback != null) {
                            progressCallback.accept(capNotice, i + 1, scanLimit);
                        }
                    }
                    continue;
                }

                String detailBody = cachedDetail;
                if (detailBody == null) {
                    try {
                        if (clicksNeeded == 2) {
                            // 首卡默认展开时，切到第二张后再返回首卡，两次点击均计入预算。
                            warnIfSecurityCheck(keyword);
                            clickDetailCard(cards.nth(1));
                            PlaywrightUtil.sleep(1);
                            warnIfSecurityCheck(keyword);
                        }
                        Locator card = cards.nth(i);
                        Response response = page.waitForResponse(Boss::isJobDetailResponse, () -> {
                            warnIfSecurityCheck(keyword);
                            clickDetailCard(card);
                        });
                        if (isSuccessfulHttpResponse(response)) detailBody = response.text();
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (RuntimeException e) {
                        log.debug("未读到卡片详情响应：{}", e.getMessage());
                    }
                    warnIfSecurityCheck(keyword);
                    PlaywrightUtil.sleep(1);
                }
                scannedCount++;

                // 统一从请求返回的 JSON 中获取数据并做过滤
                String jobName = null;
                String jobSalary = null;
                java.util.List<String> tags = new java.util.ArrayList<>();
                String jobDesc = null;
                String bossName = null;
                String bossActive = null;
                String bossCompany = null;
                String bossJobTitle = null;
                ParsedJobDetail parsedDetail = null;

                if (detailBody != null) {
                    try {
                        String body = detailBody;
                        // 从 JSON 构建用于投递与过滤的字段
                        org.json.JSONObject root = new org.json.JSONObject(body);
                        org.json.JSONObject zpData = root.optJSONObject("zpData");
                        org.json.JSONObject jobInfo = zpData != null ? zpData.optJSONObject("jobInfo") : null;
                        org.json.JSONObject brand = zpData != null ? zpData.optJSONObject("brandComInfo") : null;
                        org.json.JSONObject boss = zpData != null ? zpData.optJSONObject("bossInfo") : null;
                        String detailId = jobInfo != null ? jobInfo.optString("encryptId", null) : null;
                        if (root.has("code") && root.optInt("code", -1) != 0) {
                            inspectBossApiResponseAuthStatus(body, "/wapi/zpgeek/job/detail.json");
                            if (hitLoginExpired) {
                                warnIfSecurityCheck(keyword);
                            }
                            continue;
                        }
                        if (jobInfo == null
                                || (cardEncryptId != null && (detailId == null || !cardEncryptId.equals(detailId.trim())))) {
                            continue;
                        }
                        appendRawJson(body);
                        parsedDetail = processJobDetailJsonAndInsert(
                                body, baselineScanForKeyword, sourceKeyword, sourceType, sourceExpectId, sourceExpectLabel);

                        if (jobInfo != null) {
                            jobName = jobInfo.optString("jobName", "");
                            jobSalary = jobInfo.optString("salaryDesc", "");
                            String city = jobInfo.optString("locationName", "");
                            String exp = jobInfo.optString("experienceName", "");
                            String deg = jobInfo.optString("degreeName", "");
                            if (!city.isEmpty()) tags.add(city);
                            if (!exp.isEmpty()) tags.add(exp);
                            if (!deg.isEmpty()) tags.add(deg);
                            jobDesc = jobInfo.optString("postDescription", "");
                        }

                        if (boss != null) {
                            bossName = boss.optString("name", "");
                            bossActive = boss.optString("activeTimeDesc", "");
                            bossJobTitle = boss.optString("title", "");
                        }

                        if (brand != null) {
                            bossCompany = brand.optString("brandName", "");
                        }
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (Throwable e) {
                        log.debug("点击卡片后解析岗位详情用于过滤失败：{}", e.getMessage());
                    }
                }

                boolean isNewRecord = parsedDetail != null && parsedDetail.isNewRecord();
                if (isNewRecord) {
                    newJobCount++;
                    if (parsedDetail.entity().getId() != null) {
                        newJobIds.add(parsedDetail.entity().getId());
                    }
                    if (parsedDetail.entity() != null && parsedDetail.entity().getEncryptId() != null) {
                        existingByEncryptId.computeIfAbsent(parsedDetail.entity().getEncryptId().trim(), key -> new HashMap<>())
                                .put(BossService.buildBossJobKey(parsedDetail.entity()), parsedDetail.entity());
                    }
                }
                if (parsedDetail != null && parsedDetail.changesRecorded() > 0) {
                    changeDetectedCount += parsedDetail.changesRecorded();
                }

                // 监控模式增量去重：已入库的老岗位跳过，不再重复调 AI、重复推送或重复打招呼
                if (executionMode == ExecutionMode.MONITOR_SCAN && parsedDetail != null && !isNewRecord) {
                    log.debug("监控增量跳过已记录岗位 | 公司：{} | 岗位：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "");
                    if (progressCallback != null) {
                        progressCallback.accept("跳过已记录岗位：" + (jobName != null ? jobName : ""), i + 1, scanLimit);
                    }
                    pauseBetweenJobsInScan(true);
                    continue;
                }

                // 过滤（全部基于 JSON 字段），并输出过滤原因
                if (jobName != null && blackJobs != null && blackJobs.stream().anyMatch(jobName::contains)) {
                    String term = findMatchedTerm(blackJobs, jobName);
                    log.info("被过滤：职位黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany != null ? bossCompany : "", jobName, term != null ? term : "");
                    pauseBetweenJobsInScan(true);
                    continue;
                }
                // HR活跃状态过滤：当开启过滤开关且活跃描述包含“年”时，视为不活跃
                boolean hrInactiveByYear = bossActive != null && bossActive.contains("年");
                if (Boolean.TRUE.equals(config.getFilterDeadHR()) && hrInactiveByYear) {
                    log.info("被过滤：HR活跃状态包含‘年’ | 公司：{} | 岗位：{} | 活跃：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "", bossActive);
                    pauseBetweenJobsInScan(true);
                    continue;
                }
                if (bossCompany != null && blackCompanies != null && blackCompanies.stream().anyMatch(bossCompany::contains)) {
                    String term = findMatchedTerm(blackCompanies, bossCompany);
                    log.info("被过滤：公司黑名单命中 | 公司：{} | 岗位：{} | 关键词：{}", bossCompany, jobName != null ? jobName : "", term != null ? term : "");
                    pauseBetweenJobsInScan(true);
                    continue;
                }
                if (bossJobTitle != null && blackRecruiters != null && blackRecruiters.stream().anyMatch(bossJobTitle::contains)) {
                    String term = findMatchedTerm(blackRecruiters, bossJobTitle);
                    log.info("被过滤：招聘者黑名单命中 | 公司：{} | 岗位：{} | 招聘者：{} | 关键词：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "", bossJobTitle, term != null ? term : "");
                    pauseBetweenJobsInScan(true);
                    continue;
                }

                // 创建Job对象（全部基于 JSON 字段）
                Job job = new Job();
                job.setJobName(jobName != null ? jobName : "");
                job.setSalary(jobSalary != null ? jobSalary : "");
                job.setJobArea(String.join(", ", tags));
                job.setCompanyName(bossCompany != null ? bossCompany : "");
                job.setRecruiter(bossName != null ? bossName : "");
                job.setJobInfo(jobDesc != null ? jobDesc : "");

                BossJobDataEntity detailEntity = parsedDetail != null ? parsedDetail.entity() : null;
                boolean autoGreetEnabled = isAutoGreetEnabled();
                if (!autoGreetEnabled) {
                    // 纯采集/纯监控模式：严格 0 LLM 调用、不打开聊天窗口、不自动打招呼；
                    // 岗位初筛由本地 0-Token 10 维评分引擎完成，AI 深度评估由用户在工作台按需触发。
                    if (isNewRecord || executionMode == ExecutionMode.FULL_DELIVERY) {
                        recordQualifiedNewJob(detailEntity, job, bossActive, false, "仅采集入库，待手动决定");
                    }
                    if (progressCallback != null) {
                        progressCallback.accept("监控记录：" + (jobName != null ? jobName : ""), i + 1, scanLimit);
                    }
                } else if (detailEntity == null || detailEntity.getId() == null) {
                    log.debug("未能确认岗位详情，跳过自动打招呼");
                } else if (alreadyDelivered || isDeliveredInStore(detailEntity.getId())) {
                    log.debug("已投递岗位仅更新详情 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                } else if (initialTodayDeliveredCount + resultList.size() >= resolveDailyGreetLimit()) {
                    hitDailyLimit = true;
                    log.info("已达到今日自动打招呼上限（{}），本条仅记录不自动打招呼 | 公司：{} | 岗位：{}",
                            resolveDailyGreetLimit(), job.getCompanyName(), job.getJobName());
                    if (isNewRecord) {
                        recordQualifiedNewJob(detailEntity, job, bossActive, false, "已达今日自动上限，待手动投");
                    }
                    if (progressCallback != null) {
                        progressCallback.accept("已达今日自动打招呼上限，跳过打招呼：" + jobName, i + 1, scanLimit);
                    }
                } else {
                    if (progressCallback != null) {
                        progressCallback.accept("正在投递：" + jobName, i + 1, scanLimit);
                    }
                    boolean sent = resumeSubmission(keyword, job, detailEntity);
                    if (sent) {
                        postCount++;
                    }
                    if (isNewRecord) {
                        recordQualifiedNewJob(detailEntity, job, bossActive, sent, sent ? "已自动打招呼" : "未自动打招呼");
                    }
                }

                // 为避免点击下面的卡片触发页面刷新：在点击5个卡片之后，每次点击后适度下滑
                try {
                    if (i >= 5) {
                        warnIfSecurityCheck(keyword);
                        page.evaluate("window.scrollBy(0, 140);");
                        PlaywrightUtil.sleep(1);
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Throwable ignore) {}

                // 按 wait_time 降速，别把风控刷出来
                pauseBetweenJobs();

                // 停顿期间可能已经被弹到安全验证页或登录页，发现了就立刻中止或等人工过验证
                warnIfSecurityCheck(keyword);
            }
            if (savedCursor != 0 && !deferred) {
                bossService.setDetailCursor(cursorScope, 0);
            }
            log.info("【{}】岗位处理完毕！自动打招呼数量:{}", keyword, postCount);
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception e) {
                if (page == null || page.isClosed()) throw e;
                log.error("【{}】处理失败，跳过该入口继续下一个：{}", keyword, e.getMessage(), e);
                String friendly = com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "入口[" + keyword + "]抓取失败");
                if (progressCallback != null) {
                    progressCallback.accept("[" + keyword + "]失败已跳过：" + friendly, 0, 0);
                }
            } finally {
                activeCursorScope = null;
                try {
                    page.offResponse(jobListListener);
                    page.offResponse(entryDetailListener);
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Throwable ignore) {}
            }
    }

    /**
     * 两级低风控复扫核心决策函数（兼容旧 10 参签名，默认深度建库模式跳过已有完整 JD 的老岗）。
     */
    public static CardScanAction decideCardScanAction(
            ExecutionMode mode,
            BossJobDataEntity existing,
            ListCardSnapshot snap,
            Set<String> highGradeKeys,
            int runDetailClicksUsed,
            int runDetailClickLimit,
            int todayDetailClicksUsed,
            int dailyDetailClickLimit,
            int cooldownHours,
            LocalDateTime now
    ) {
        return decideCardScanAction(
                mode, existing, snap, highGradeKeys,
                runDetailClicksUsed, runDetailClickLimit,
                todayDetailClicksUsed, dailyDetailClickLimit,
                cooldownHours, now, false
        );
    }

    /**
     * 两级低风控复扫核心决策函数（纯函数，便于单元测试覆盖全部分支）：
     * - 快扫与深度建库模式均受单轮详情上限与共享每日详情上限保护；
     * - 纯新岗 -> 预算内点详情，超额记断点顺延；
     * - 列表层捕获薪资/经验/学历变动 -> 点详情核对并写 job_change_log；
     * - 已确认停招岗再次出现在搜索列表 -> 点详情核实是否重启招聘；
     * - 已手动归档 / 已忽略老岗 -> 永远 0 点击仅列表刷新；
     * - 深度建库模式（fullRefreshExisting=false 默认）：已有完整 JD 且无变动的老岗走 0 点击刷新，仅对缺 JD 岗/新岗/变动岗/重开岗点详情；
     * - 监控模式：仅对 S/A 高优在招岗在冷却期满（默认 24h）且预算内抽检详情。
     */
    public static CardScanAction decideCardScanAction(
            ExecutionMode mode,
            BossJobDataEntity existing,
            ListCardSnapshot snap,
            Set<String> highGradeKeys,
            int runDetailClicksUsed,
            int runDetailClickLimit,
            int todayDetailClicksUsed,
            int dailyDetailClickLimit,
            int cooldownHours,
            LocalDateTime now,
            boolean fullRefreshExisting
    ) {
        return decideCardScanAction(mode, existing, snap, highGradeKeys, runDetailClicksUsed, runDetailClickLimit,
                todayDetailClicksUsed, dailyDetailClickLimit, cooldownHours, now, fullRefreshExisting, 1);
    }

    static CardScanAction decideCardScanAction(
            ExecutionMode mode,
            BossJobDataEntity existing,
            ListCardSnapshot snap,
            Set<String> highGradeKeys,
            int runDetailClicksUsed,
            int runDetailClickLimit,
            int todayDetailClicksUsed,
            int dailyDetailClickLimit,
            int cooldownHours,
            LocalDateTime now,
            boolean fullRefreshExisting,
            int clicksNeeded
    ) {
        boolean monitor = mode == ExecutionMode.MONITOR_SCAN;
        boolean exhausted = clicksNeeded > 0 && !hasDetailBudget(clicksNeeded, runDetailClicksUsed, runDetailClickLimit,
                todayDetailClicksUsed, dailyDetailClickLimit);
        if (existing == null) {
            return exhausted ? CardScanAction.DEFER_DETAIL : CardScanAction.FETCH_DETAIL_NEW;
        }
        if (BossService.isManuallyArchived(existing) || BossService.isUserIgnored(existing)) {
            return CardScanAction.LIST_ONLY_REFRESH;
        }

        if (BossService.isPlatformClosed(existing)) {
            return exhausted ? CardScanAction.DEFER_DETAIL : CardScanAction.FETCH_DETAIL_REOPENED;
        }
        if (hasListLayerConditionChanged(existing, snap)) {
            return exhausted ? CardScanAction.DEFER_DETAIL : CardScanAction.FETCH_DETAIL_CHANGED;
        }

        if (monitor) {
            if (exhausted || "已投递".equals(existing.getDeliveryStatus())) {
                return CardScanAction.LIST_ONLY_REFRESH;
            }
            // 4. 监控模式：仅对 S/A 高优在招岗在冷却期满（默认 24h）且预算内抽检详情
            String jobKey = BossService.buildBossJobKey(existing);
            boolean isHighGrade = highGradeKeys != null && highGradeKeys.contains(jobKey);
            if (!isHighGrade) {
                return CardScanAction.LIST_ONLY_REFRESH;
            }
            LocalDateTime lastDetail = existing.getLastDetailFetchedAt();
            LocalDateTime refNow = now != null ? now : LocalDateTime.now();
            int safeCooldown = Math.max(1, cooldownHours);
            if (lastDetail == null || lastDetail.isBefore(refNow.minusHours(safeCooldown))) {
                return CardScanAction.FETCH_DETAIL_COOLDOWN_EXPIRED;
            }
            return CardScanAction.LIST_ONLY_REFRESH;
        }

        // 深度建库模式（FULL_DELIVERY）
        if ("已投递".equals(existing.getDeliveryStatus()) && !fullRefreshExisting && hasCompleteDetail(existing)) {
            return CardScanAction.LIST_ONLY_REFRESH;
        }
        if (!hasCompleteDetail(existing) || fullRefreshExisting) {
            return exhausted ? CardScanAction.DEFER_DETAIL : CardScanAction.FETCH_DETAIL_FALLBACK;
        }
        return CardScanAction.LIST_ONLY_REFRESH;
    }

    public static boolean hasCompleteDetail(BossJobDataEntity existing) {
        return existing != null
                && existing.getJobDescription() != null
                && !existing.getJobDescription().isBlank();
    }

    public static boolean hasDetailBudget(int attempts, int used, int runLimit, int today, int dayLimit) {
        return used + attempts <= runLimit && today + attempts <= dayLimit;
    }

    private void clickDetailCard(Locator card) {
        if (detailClickedCount >= perRunDetailClickLimit
                || !bossService.reserveDetailAttempt(java.time.LocalDate.now(), dailyDetailClickLimit)) {
            throw new IllegalStateException("详情点击额度已用完");
        }
        detailClickedCount++;
        card.click();
    }

    private boolean isDeliveredInStore(Long rowId) {
        BossJobDataEntity current = bossService.getBossJobById(rowId);
        return isDelivered(current);
    }

    private static boolean isDelivered(BossJobDataEntity job) {
        return job != null && "已投递".equals(job.getDeliveryStatus());
    }

    private static boolean isJobDetailResponse(Response response) {
        String url = response.url();
        return url != null && url.contains("/wapi/zpgeek/job/detail.json")
                && "GET".equalsIgnoreCase(response.request().method());
    }

    static void cacheEntryDetail(Response response, Map<String, String> entryDetails) {
        try {
            if (!isJobDetailResponse(response) || !isSuccessfulHttpResponse(response)) return;
            String body = response.text();
            JSONObject root = new JSONObject(body);
            if (root.has("code") && root.optInt("code", -1) != 0) return;
            JSONObject data = root.optJSONObject("zpData");
            JSONObject job = data != null ? data.optJSONObject("jobInfo") : null;
            if (job == null || (job.optString("postDescription", "").isBlank()
                    && !BossService.isClosedRecruitmentStatus(job.optString("jobStatusDesc", null)))) return;
            String id = job.optString("encryptId", "").trim();
            if (!id.isEmpty()) entryDetails.put(id, body);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (RuntimeException ignored) {
            // 导航时失效的响应和不可解析的正文不能替代正常详情点击。
        }
    }

    public static BossJobDataEntity matchListObservation(
            String encryptId, ListCardSnapshot snapshot, Map<String, BossJobDataEntity> existing) {
        if (encryptId == null || existing.isEmpty()) return null;
        if (snapshot != null && snapshot.encryptUserId() != null && !snapshot.encryptUserId().isBlank()) {
            return existing.get(BossService.buildBossJobKey(encryptId, snapshot.encryptUserId(), null));
        }
        return existing.size() == 1 ? existing.values().iterator().next() : null;
    }

    /**
     * 判定本轮关键词扫描属于“首次建库/新关键词冷启动基线”还是“已有基线的增量复扫”：
     * - 库为空 -> 基线；
     * - 抽样卡片与库内零重合 -> 新关键词/新城市基线；
     * - 抽样 ≥10 张卡片且重合率 <15% -> 视为新检索条件冷启动基线，避免换个词瞬间冒出几十条虚假“新出热岗”；
     * - 其余 -> 增量复扫，期间首次出现的岗位即为真实增量新岗（is_baseline = 0）。
     */
    public static boolean isBaselineKeywordScan(int dbTotalCount, int probedCardCount, int matchedExistingCount) {
        if (dbTotalCount <= 0) return true;
        if (probedCardCount <= 0) return false;
        if (matchedExistingCount <= 0) return true;
        return probedCardCount >= 10 && ((double) matchedExistingCount / probedCardCount) < 0.15;
    }

    public static boolean hasListLayerConditionChanged(BossJobDataEntity existing, ListCardSnapshot snap) {
        if (existing == null || snap == null) return false;
        if (isMeaningfulDiff(existing.getSalary(), snap.salaryDesc())) return true;
        if (isMeaningfulDiff(existing.getExperience(), snap.experienceName())) return true;
        if (isMeaningfulDiff(existing.getDegree(), snap.degreeName())) return true;
        return false;
    }

    private static boolean isMeaningfulDiff(String a, String b) {
        if (a == null || a.isBlank() || b == null || b.isBlank()) return false;
        return !a.trim().equals(b.trim());
    }

    private boolean collectListCardSnapshots(String body, Map<String, Map<String, ListCardSnapshot>> target) {
        if (body == null || body.isBlank() || target == null) return false;
        try {
            JSONObject root = new JSONObject(body);
            if (root.has("code") && root.optInt("code", -1) != 0) {
                return false;
            }
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return false;
            org.json.JSONArray arr = zpData.optJSONArray("jobList");
            if (arr == null) return false;
            int parsedCards = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String eid = item.optString("encryptJobId", item.optString("encryptId", null));
                if (eid == null || eid.isBlank()) continue;
                String uid = item.optString("encryptBossId", item.optString("encryptUserId", null));
                String biz = item.optString("businessDistrict", null);
                if (biz == null || biz.isBlank()) biz = item.optString("areaDistrict", null);
                JSONObject gps = item.optJSONObject("gps");
                Double lng = readFiniteDouble(gps != null ? gps : item, "longitude", "lon", "lng");
                Double lat = readFiniteDouble(gps != null ? gps : item, "latitude", "lat");
                if (!com.zeqi.application.scoring.service.GeoLocationService.isValidChinaCoord(lng, lat)) {
                    lng = null;
                    lat = null;
                }
                String listCity = item.optString("cityName", null);
                String listExp = item.optString("jobExperience", null);
                String listDeg = item.optString("jobDegree", null);
                LinkedHashSet<String> listLabels = new LinkedHashSet<>();
                collectJsonStringArray(item.optJSONArray("skills"), listLabels);
                collectJsonStringArray(item.optJSONArray("welfareList"), listLabels);
                collectJsonStringArray(item.optJSONArray("jobLabels"), listLabels);
                List<String> cleanedListLabels = cleanBossJobLabels(listLabels, listCity, listExp, listDeg);
                String listLabelsJson = cleanedListLabels.isEmpty() ? null : new org.json.JSONArray(cleanedListLabels).toString();
                parsedCards++;
                target.computeIfAbsent(eid.trim(), key -> new ConcurrentHashMap<>())
                        .put(BossService.buildBossJobKey(eid, uid, null), new ListCardSnapshot(
                        eid.trim(),
                        uid != null ? uid.trim() : null,
                        item.optString("jobName", null),
                        item.optString("salaryDesc", null),
                        listExp,
                        listDeg,
                        biz != null && !biz.isBlank() ? biz.trim() : null,
                        lng,
                        lat,
                        listLabelsJson
                ));
            }
            return arr.isEmpty() || parsedCards > 0;
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static boolean isSuccessfulHttpResponse(Response resp) {
        if (resp == null) return false;
        try {
            int status = resp.status();
            return status >= 200 && status < 300;
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static int safeResponseStatus(Response resp) {
        if (resp == null) return -1;
        try {
            return resp.status();
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {
            return -1;
        }
    }

    private String extractCardEncryptId(Locator card) {
        if (card == null) return null;
        try {
            Locator link = card.locator("a[href*='/job_detail/']").first();
            if (link.count() > 0) {
                String href = link.getAttribute("href");
                if (href != null) {
                    int idx = href.indexOf("/job_detail/");
                    if (idx >= 0) {
                        String tail = href.substring(idx + "/job_detail/".length());
                        int end = tail.indexOf(".html");
                        if (end > 0) {
                            String eid = tail.substring(0, end).trim();
                            if (!eid.isEmpty()) return eid;
                        }
                    }
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {}
        return null;
    }

    private void recordQualifiedNewJob(BossJobDataEntity entity, Job job, String bossActive, boolean autoGreeted, String note) {
        qualifiedNewJobs.add(new NewJobDigest(
                entity != null ? entity.getEncryptId() : null,
                entity != null && entity.getCompanyName() != null ? entity.getCompanyName() : job.getCompanyName(),
                entity != null && entity.getJobName() != null ? entity.getJobName() : job.getJobName(),
                entity != null && entity.getSalary() != null ? entity.getSalary() : job.getSalary(),
                entity != null && entity.getLocation() != null ? entity.getLocation() : job.getJobArea(),
                entity != null ? entity.getCompanyScale() : null,
                entity != null ? entity.getFinancingStage() : null,
                entity != null && entity.getHrName() != null ? entity.getHrName() : job.getRecruiter(),
                entity != null && entity.getHrActiveStatus() != null ? entity.getHrActiveStatus() : bossActive,
                entity != null ? entity.getJobUrl() : null,
                autoGreeted,
                note
        ));
    }

    private void pauseBetweenJobsInScan(boolean lightPause) {
        if (lightPause) {
            // 人类化非均匀随机停顿（3~7 秒），进一步降低 Boss 详情高频点击风控风险
            int seconds = ThreadLocalRandom.current().nextInt(3, 8);
            PlaywrightUtil.sleep(seconds);
        } else {
            pauseBetweenJobs();
        }
    }

    /**
     * 解析岗位详情 JSON 并进行入库与黑名单处理（只在点击卡片时调用）。
     */
    private ParsedJobDetail processJobDetailJsonAndInsert(String body) {
        return processJobDetailJsonAndInsert(body, false, null);
    }

    private ParsedJobDetail processJobDetailJsonAndInsert(String body, boolean baselineScan) {
        return processJobDetailJsonAndInsert(body, baselineScan, null);
    }

    private ParsedJobDetail processJobDetailJsonAndInsert(String body, boolean baselineScan, String sourceKeyword) {
        return processJobDetailJsonAndInsert(body, baselineScan, sourceKeyword,
                com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH, null, null);
    }

    private ParsedJobDetail processJobDetailJsonAndInsert(
            String body,
            boolean baselineScan,
            String sourceKeyword,
            String sourceType,
            String sourceExpectId,
            String sourceExpectLabel
    ) {
        if (body == null || body.isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return null;

            JSONObject jobInfo = zpData.optJSONObject("jobInfo");
            JSONObject brand = zpData.optJSONObject("brandComInfo");
            JSONObject bossInfo = zpData.optJSONObject("bossInfo");
            if (jobInfo == null) return null;

            String encryptId = jobInfo.optString("encryptId", null);
            String encryptUserId = jobInfo.optString("encryptUserId", null);
            if (encryptUserId == null && bossInfo != null) {
                // 兼容部分页面字段落在 bossInfo 内
                encryptUserId = bossInfo.optString("encryptUserId", null);
                if (encryptUserId == null) {
                    // 进一步兼容可能的字段命名
                    encryptUserId = bossInfo.optString("encryptBossId", null);
                }
            }
            if (encryptId != null && encryptUserId != null) {
                encryptIdToUserId.put(encryptId, encryptUserId);
            }

            com.zeqi.application.entity.BossJobDataEntity entity = new com.zeqi.application.entity.BossJobDataEntity();
            entity.setJobName(jobInfo.optString("jobName", null));
            entity.setSalary(jobInfo.optString("salaryDesc", null));
            entity.setLocation(jobInfo.optString("locationName", null));
            entity.setExperience(jobInfo.optString("experienceName", null));
            entity.setDegree(jobInfo.optString("degreeName", null));
            entity.setJobDescription(jobInfo.optString("postDescription", null));
            entity.setRecruitmentStatus(jobInfo.optString("jobStatusDesc", null));
            entity.setCompanyAddress(jobInfo.optString("address", null));
            entity.setEncryptId(encryptId);
            entity.setEncryptUserId(encryptUserId);
            extractAndApplyBossGeo(zpData, jobInfo, entity);

            entity.setCompanyName(brand != null ? brand.optString("brandName", null) : null);
            entity.setIndustry(brand != null ? brand.optString("industryName", null) : null);
            entity.setIntroduce(brand != null ? brand.optString("introduce", null) : null);
            entity.setFinancingStage(brand != null ? brand.optString("stageName", null) : null);
            entity.setCompanyScale(brand != null ? brand.optString("scaleName", null) : null);
            entity.setJobLabels(extractJobLabelsJson(jobInfo, brand));
            if (sourceKeyword != null && !sourceKeyword.isBlank()) {
                entity.setSearchKeywords(BossService.mergeSearchKeywordsJson(null, sourceKeyword));
            }
            if (activeTrackId != null && activeTrackId > 0) {
                entity.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(null, activeTrackId));
            }
            entity.setSourceType(com.zeqi.application.scoring.platform.CanonicalJob.normalizeSourceType(sourceType));
            if (sourceExpectId != null && !sourceExpectId.isBlank()) {
                entity.setSourceExpectId(sourceExpectId.trim());
            }
            if (sourceExpectLabel != null && !sourceExpectLabel.isBlank()) {
                entity.setSourceExpectLabel(sourceExpectLabel.trim());
            }

            entity.setHrName(bossInfo != null ? bossInfo.optString("name", null) : null);
            entity.setHrPosition(bossInfo != null ? bossInfo.optString("title", null) : null);
            entity.setHrActiveStatus(bossInfo != null ? bossInfo.optString("activeTimeDesc", null) : null);

            if (encryptId != null && !encryptId.isEmpty()) {
                entity.setJobUrl("https://www.zhipin.com/job_detail/" + encryptId + ".html");
            }

            // 黑名单处理
            boolean filtered = false;
            String companyName = entity.getCompanyName() != null ? entity.getCompanyName() : "";
            String positionName = entity.getJobName() != null ? entity.getJobName() : "";
            String hrPosition = entity.getHrPosition() != null ? entity.getHrPosition() : "";
            try {
                if (blackCompanies != null && blackCompanies.stream().anyMatch(companyName::contains)) filtered = true;
                if (!filtered && blackJobs != null && blackJobs.stream().anyMatch(positionName::contains)) filtered = true;
                if (!filtered && blackRecruiters != null && blackRecruiters.stream().anyMatch(hrPosition::contains)) filtered = true;
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable ignore) {}

            // HR活跃状态过滤：开启过滤且活跃描述包含“年”，则标记为已过滤，但仍入库
            if (!filtered && Boolean.TRUE.equals(config.getFilterDeadHR())) {
                String hrActive = entity.getHrActiveStatus();
                if (hrActive != null && hrActive.contains("年")) {
                    filtered = true;
                }
            }

            entity.setDeliveryStatus(filtered ? "已过滤" : "未投递");

            // 入库（若不存在），优先以 encrypt_id + encrypt_user_id 去重；若 userId 缺失，则以 encrypt_id 去重
            boolean isNewRecord = false;
            int changesRecorded = 0;
            if (encryptId != null) {
                try {
                    entity.setIsBaseline(baselineScan ? 1 : 0);
                    isNewRecord = bossService.insertBossJob(entity);
                    if (isNewRecord) {
                        log.debug("岗位入库：{} | 公司：{} | HR：{} | 状态：{}", entity.getJobName(), entity.getCompanyName(), entity.getHrName(), entity.getDeliveryStatus());
                    } else {
                        // 老岗位详情复扫：同步最新招聘条件与坐标 + 记录字段 Diff（涨薪/降薪/放宽门槛/JD改写/停招重启），绝不碰 updated_at
                        var observation = bossService.recordBossJobDetailObservation(entity, jobChangeLogService, LocalDateTime.now());
                        entity.setId(observation.jobId());
                        if (observation.jobId() != null && sourceExpectId != null && !sourceExpectId.isBlank()) {
                            bossService.backfillBossJobSourceExpectIfMissing(observation.jobId(), sourceExpectId, sourceExpectLabel);
                        }
                        newJobIds.addAll(observation.newlyMatchedJobIds());
                        changesRecorded = observation.changes().size();
                        if (changesRecorded > 0) {
                            log.info("复扫捕获岗位异动 {} 条 | 公司：{} | 岗位：{}", changesRecorded, entity.getCompanyName(), entity.getJobName());
                        }
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Exception e) {
                    log.warn("岗位入库或刷新观测失败：{}", e.getMessage());
                }
            }
            return new ParsedJobDetail(entity, isNewRecord, filtered, changesRecorded);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable e) {
            log.debug("解析岗位详情 JSON 失败：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 从 Boss 详情 JSON 中防御性提取原生 GCJ-02 经纬度与商圈名（兼容 gps 对象及顶层字段）。
     */
    private void extractAndApplyBossGeo(
            JSONObject zpData,
            JSONObject jobInfo,
            com.zeqi.application.entity.BossJobDataEntity entity
    ) {
        if (jobInfo == null || entity == null) return;
        String biz = jobInfo.optString("businessDistrict", null);
        if (biz == null || biz.isBlank()) {
            biz = jobInfo.optString("areaDistrict", null);
        }
        if (biz != null && !biz.isBlank()) {
            entity.setBusinessDistrict(biz.trim());
        }

        Double lng = null;
        Double lat = null;
        JSONObject[] gpsCandidates = new JSONObject[]{
                jobInfo.optJSONObject("gps"),
                zpData != null ? zpData.optJSONObject("gps") : null,
                jobInfo
        };
        for (JSONObject obj : gpsCandidates) {
            if (obj == null) continue;
            Double cLng = readFiniteDouble(obj, "longitude", "lon", "lng");
            Double cLat = readFiniteDouble(obj, "latitude", "lat");
            if (com.zeqi.application.scoring.service.GeoLocationService.isValidChinaCoord(cLng, cLat)) {
                lng = cLng;
                lat = cLat;
                break;
            }
        }
        if (lng != null && lat != null) {
            entity.setLongitude(lng);
            entity.setLatitude(lat);
            entity.setGeoSource(com.zeqi.application.scoring.service.GeoLocationService.SOURCE_BOSS_RAW);
        }
    }

    private Double readFiniteDouble(JSONObject obj, String... keys) {
        if (obj == null || keys == null) return null;
        for (String k : keys) {
            if (!obj.has(k) || obj.isNull(k)) continue;
            Object raw = obj.opt(k);
            if (raw == null) continue;
            try {
                double v = (raw instanceof Number n) ? n.doubleValue() : Double.parseDouble(String.valueOf(raw).trim());
                if (Double.isFinite(v) && v != 0.0) {
                    return v;
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception ignore) {}
        }
        return null;
    }

    /**
     * 提取 Boss 岗位详情中的职位标签与公司福利标签，去除与地点/经验/学历字段重复的纯基础项，存为去重 JSON 数组。
     */
    public static String extractJobLabelsJson(JSONObject jobInfo, JSONObject brand) {
        LinkedHashSet<String> raw = new LinkedHashSet<>();
        collectJsonStringArrayStatic(jobInfo != null ? jobInfo.optJSONArray("showSkills") : null, raw);
        collectJsonStringArrayStatic(jobInfo != null ? jobInfo.optJSONArray("skills") : null, raw);
        collectJsonStringArrayStatic(jobInfo != null ? jobInfo.optJSONArray("welfareList") : null, raw);
        collectJsonStringArrayStatic(brand != null ? brand.optJSONArray("welfareList") : null, raw);
        collectJsonStringArrayStatic(jobInfo != null ? jobInfo.optJSONArray("jobLabels") : null, raw);
        String loc = jobInfo != null ? jobInfo.optString("locationName", null) : null;
        String exp = jobInfo != null ? jobInfo.optString("experienceName", null) : null;
        String deg = jobInfo != null ? jobInfo.optString("degreeName", null) : null;
        List<String> cleaned = cleanBossJobLabels(raw, loc, exp, deg);
        if (cleaned.isEmpty()) {
            return null;
        }
        return new org.json.JSONArray(cleaned).toString();
    }

    /**
     * 过滤 Boss 列表卡 jobLabels 中常见的纯基础字段冗余项（如 ["南宁","1-3年","本科"] / "南宁 良庆区 青山路"），
     * 保留技能、福利、作息（周末单休/双休）与办公模式（不接受居家办公/现场办公）等有效标签。
     */
    public static List<String> cleanBossJobLabels(
            Collection<String> rawLabels,
            String location,
            String experience,
            String degree
    ) {
        if (rawLabels == null || rawLabels.isEmpty()) return List.of();
        String normLoc = location != null ? location.trim() : "";
        String normExp = experience != null ? experience.trim() : "";
        String normDeg = degree != null ? degree.trim() : "";
        List<String> out = new ArrayList<>();
        for (String item : rawLabels) {
            if (item == null || item.isBlank()) continue;
            String t = item.trim();
            if (!normLoc.isEmpty() && (t.equals(normLoc) || t.startsWith(normLoc + " ") || t.startsWith(normLoc + "·"))) continue;
            if (!normExp.isEmpty() && (t.equals(normExp)
                    || t.matches("^(?:经验不限|不限经验|无需经验|在校/应届|应届生|1年以内|1年以下|\\d+-\\d+年|\\d+年以上|\\d+年及以上)$"))) continue;
            if (!normDeg.isEmpty() && (t.equals(normDeg)
                    || t.matches("^(?:学历不限|不限学历|初中及以下|中专/中技|高中|大专|专科|本科|统招本科|硕士|博士)$"))) continue;
            if (!out.contains(t)) out.add(t);
        }
        return out;
    }

    private void collectJsonStringArray(org.json.JSONArray arr, Set<String> target) {
        collectJsonStringArrayStatic(arr, target);
    }

    private static void collectJsonStringArrayStatic(org.json.JSONArray arr, Set<String> target) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            String v = arr.optString(i, null);
            if (v != null && !v.isBlank()) {
                target.add(v.trim());
            }
        }
    }

    public String decodeSalary(String text) {
        Map<Character, Character> fontMap = new HashMap<>();
        fontMap.put('\uE8F0', '0');
        fontMap.put('\uE8F1', '1');
        fontMap.put('\uE8F2', '2');
        fontMap.put('\uE8F3', '3');
        fontMap.put('\uE8F4', '4');
        fontMap.put('\uE8F5', '5');
        fontMap.put('\uE8F6', '6');
        fontMap.put('\uE8F7', '7');
        fontMap.put('\uE8F8', '8');
        fontMap.put('\uE8F9', '9');
        StringBuilder result = new StringBuilder();
        for (char c : text.toCharArray()) {
            result.append(fontMap.getOrDefault(c, c));
        }
        return result.toString();
    }

    // 安全获取单个文本内容
    public String safeText(Locator root, String selector) {
        Locator node = root.locator(selector);
        try {
            if (node.count() > 0 && node.innerText() != null) {
                return node.innerText().trim();
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            // ignore
        }
        return "";
    }

    // 安全获取多个文本内容
    public List<String> safeAllText(Locator root, String selector) {
        try {
            return root.locator(selector).allInnerTexts();
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    // Boss姓名+活跃状态拆分
    public String[] splitBossName(String raw) {
        String[] bossParts = raw.trim().split("\\s+");
        String bossName = bossParts[0];
        String bossActive = bossParts.length > 1 ? String.join(" ", Arrays.copyOfRange(bossParts, 1, bossParts.length)) : "";
        return new String[]{bossName, bossActive};
    }

    // Boss公司+职位拆分
    public String[] splitBossTitle(String raw) {
        String[] parts = raw.trim().split(" · ");
        String company = parts[0];
        String job = parts.length > 1 ? parts[1] : "";
        return new String[]{company, job};
    }

    // 匹配命中词条（用于日志输出过滤原因）
    private String findMatchedTerm(java.util.Collection<String> patterns, String text) {
        if (patterns == null || text == null) return null;
        try {
            for (String p : patterns) {
                if (p != null && !p.isEmpty() && text.contains(p)) {
                    return p;
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception ignore) {
        }
        return null;
    }

    public static String buildSearchUrl(BossConfig config, String cityCode) {
        String baseUrl = "https://www.zhipin.com/web/geek/jobs";
        if (config == null) {
            return baseUrl;
        }
        List<String> params = new ArrayList<>();
        addParam(params, JobUtils.appendParam("city", cityCode));
        addParam(params, JobUtils.appendParam("jobType", config.getJobType()));
        addParam(params, JobUtils.appendListParam("salary", config.getSalary()));
        addParam(params, JobUtils.appendListParam("experience", config.getExperience()));
        addParam(params, JobUtils.appendListParam("degree", config.getDegree()));
        addParam(params, JobUtils.appendListParam("scale", config.getScale()));
        addParam(params, JobUtils.appendListParam("industry", config.getIndustry()));
        addParam(params, JobUtils.appendListParam("stage", config.getStage()));
        if (params.isEmpty()) {
            return baseUrl;
        }
        return baseUrl + "?" + String.join("&", params);
    }

    private static void addParam(List<String> params, String param) {
        if (param == null || param.isEmpty()) {
            return;
        }
        params.add(param.startsWith("&") ? param.substring(1) : param);
    }

    private String getSearchUrl(String cityCode) {
        return buildSearchUrl(config, cityCode);
    }

    /**
     * 进入岗位列表页。
     * <p>
     * 优先模拟真人路径：回首页 -> 在搜索框里逐字输入关键词 -> 点搜索按钮，
     * 而不是冷启动直接把拼好的列表页 URL 丢给浏览器。
     * <p>
     * UI 搜索只能带上关键词和首页当前城市，config 里的城市/薪资/经验等筛选项仍然只能靠 URL，
     * 所以落地之后如果条件对不上，会再做一次同标签页跳转 —— 此时已经是热会话 + 同源 referer，
     * 和冷启动直闯不是一回事。UI 搜索任何一步失败都会退回原来的直接跳转，不影响主流程。
     */
    private void openJobList(String keyword, String targetUrl, String cityCode) {
        boolean uiSearchDone = USE_UI_SEARCH && searchFromHomePage(keyword);
        if (!uiSearchDone) {
            navigateToJobList(targetUrl);
        } else if (needsUrlFilters(targetUrl, cityCode)) {
            log.info("【{}】UI搜索已落地，补充筛选条件跳转：{}", keyword, targetUrl);
            navigateToJobList(targetUrl);
        }
        warnIfSecurityCheck(keyword);
    }

    /** 探测并标记列表页「最新」排序控件的脚本（严格排除列表卡片与顶/底导航，避免误点岗位标签）。 */
    static final String LATEST_SORT_PROBE_SCRIPT = """
            () => {
              document.querySelectorAll('[data-zeqi-latest-sort-target]').forEach(el => {
                el.removeAttribute('data-zeqi-latest-sort-target');
              });
              const firstCard = document.querySelector(
                'ul.rec-job-list li.job-card-box, ul.job-list-box li.job-card-box, li.job-card-box, li.job-card-wrapper'
              );
              const firstCardTop = firstCard ? firstCard.getBoundingClientRect().top : Infinity;

              const EXCLUDE_ANCESTOR = 'ul.rec-job-list, ul.job-list-box, li.job-card-box, li.job-card-wrapper, .job-detail-box, .job-detail-body, #header, #footer, header, footer, nav, .site-nav';
              const LATEST_LABELS = new Set(['最新', '最新发布']);
              const SIBLING_SORT_LABELS = new Set(['推荐', '综合', '默认', '最热', '智能推荐', '综合排序', '默认排序']);
              const SORT_ATTR_RE = /sort|order|latest|newest/i;
              const ACTIVE_CLASS_RE = /(^|[\\s_-])(active|selected|current|cur|on|checked)($|[\\s_-])/i;

              const normText = (el) => ((el.innerText || el.textContent || '').replace(/\\s+/g, '').trim());
              const isVisible = (el) => {
                if (!el) return false;
                const style = window.getComputedStyle(el);
                if (!style || style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') {
                  return false;
                }
                const rect = el.getBoundingClientRect();
                return rect.width > 0 && rect.height > 0;
              };
              const hasSortHint = (el) => {
                let cur = el;
                for (let depth = 0; depth < 3 && cur && cur !== document.body; depth++, cur = cur.parentElement) {
                  const cls = typeof cur.className === 'string' ? cur.className : '';
                  const id = cur.id || '';
                  const ka = cur.getAttribute ? (cur.getAttribute('ka') || '') : '';
                  if (SORT_ATTR_RE.test(cls) || SORT_ATTR_RE.test(id) || SORT_ATTR_RE.test(ka)) {
                    return true;
                  }
                }
                return false;
              };
              const hasSortSibling = (el) => {
                let cur = el.parentElement;
                for (let depth = 0; depth < 3 && cur && cur !== document.body; depth++, cur = cur.parentElement) {
                  if (cur.querySelector('ul.rec-job-list, ul.job-list-box, li.job-card-box, li.job-card-wrapper')) {
                    break;
                  }
                  const peers = cur.querySelectorAll('a, button, li, span, div');
                  for (const peer of peers) {
                    if (peer === el || peer.contains(el) || el.contains(peer)) continue;
                    if (!isVisible(peer)) continue;
                    if (SIBLING_SORT_LABELS.has(normText(peer))) {
                      return true;
                    }
                  }
                }
                return false;
              };
              const isMarkedActive = (el) => {
                let cur = el;
                for (let depth = 0; depth < 3 && cur && cur !== document.body; depth++, cur = cur.parentElement) {
                  if (cur.getAttribute && (cur.getAttribute('aria-selected') === 'true' || cur.getAttribute('aria-pressed') === 'true')) {
                    return true;
                  }
                  const cls = typeof cur.className === 'string' ? cur.className : '';
                  if (ACTIVE_CLASS_RE.test(cls)) {
                    return true;
                  }
                  if (cur.tagName && !['SPAN', 'A', 'BUTTON', 'LI'].includes(cur.tagName.toUpperCase())) {
                    break;
                  }
                }
                return false;
              };

              const nodes = Array.from(document.querySelectorAll('a, button, li, span, div'));
              const candidates = [];
              for (const el of nodes) {
                if (!isVisible(el)) continue;
                if (el.closest(EXCLUDE_ANCESTOR)) continue;
                const text = normText(el);
                if (!LATEST_LABELS.has(text)) continue;
                const hasSameChild = Array.from(el.children).some(ch => isVisible(ch) && normText(ch) === text);
                if (hasSameChild) continue;
                const rect = el.getBoundingClientRect();
                if (Number.isFinite(firstCardTop) && rect.bottom > firstCardTop + 40) continue;
                const siblingOk = hasSortSibling(el);
                const attrOk = hasSortHint(el);
                if (!siblingOk && !attrOk) continue;
                const score = (siblingOk ? 10 : 0) + (attrOk ? 5 : 0)
                  + (['A', 'BUTTON', 'LI'].includes(el.tagName.toUpperCase()) ? 2 : 0);
                candidates.push({ el, text, score, top: rect.top });
              }
              if (candidates.length === 0) {
                return JSON.stringify({ status: 'NOT_FOUND' });
              }
              candidates.sort((a, b) => (b.score - a.score) || (a.top - b.top));
              const chosen = candidates[0];
              if (isMarkedActive(chosen.el)) {
                return JSON.stringify({ status: 'ALREADY_ACTIVE', label: chosen.text });
              }
              chosen.el.setAttribute('data-zeqi-latest-sort-target', '1');
              return JSON.stringify({ status: 'FOUND', label: chosen.text });
            }
            """;

    /**
     * 尝试在 Boss 岗位列表页切换为「最新」排序；若当前账号/网页版式无该排序入口，平滑回退默认推荐序。
     */
    boolean trySwitchToLatestSort(String keyword, Map<String, Map<String, ListCardSnapshot>> listSnapshotsByEncryptId) {
        return trySwitchToLatestSort(keyword, listSnapshotsByEncryptId, () -> {});
    }

    private boolean trySwitchToLatestSort(String keyword,
                                          Map<String, Map<String, ListCardSnapshot>> listSnapshotsByEncryptId,
                                          Runnable clearEntryDetails) {
        if (page == null) return false;
        try {
            Object raw = page.evaluate(LATEST_SORT_PROBE_SCRIPT);
            JSONObject probe = new JSONObject(String.valueOf(raw));
            String status = probe.optString("status", "NOT_FOUND");
            String label = probe.optString("label", "最新");

            if ("ALREADY_ACTIVE".equals(status)) {
                log.info("【{}】列表已处于「{}」排序，直接开始扫描", keyword, label);
                if (progressCallback != null) {
                    progressCallback.accept("【" + keyword + "】已处于「" + label + "」排序", null, null);
                }
                return true;
            }
            if (!"FOUND".equals(status)) {
                log.info("【{}】当前 Boss 网页未发现「最新」排序入口，已自动回退默认推荐排序", keyword);
                if (progressCallback != null) {
                    progressCallback.accept("【" + keyword + "】网页未发现「最新」排序入口，已回退默认推荐排序", null, null);
                }
                return false;
            }

            Map<String, Map<String, ListCardSnapshot>> backupSnapshots =
                    listSnapshotsByEncryptId != null ? new HashMap<>(listSnapshotsByEncryptId) : Map.of();
            if (listSnapshotsByEncryptId != null) {
                listSnapshotsByEncryptId.clear();
            }

            clearEntryDetails.run();
            Locator target = page.locator("[data-zeqi-latest-sort-target='1']").first();
            Response sortResp = null;
            try {
                sortResp = page.waitForResponse(
                        r -> {
                            try {
                                return isBossJobListApiUrl(r.url());
                            } catch (SecurityVerifyPausedException e) {
                                throw e;
                            } catch (Throwable ignore) {
                                return false;
                            }
                        },
                        new Page.WaitForResponseOptions().setTimeout(8_000),
                        () -> {
                            warnIfSecurityCheck(keyword);
                            target.click(new Locator.ClickOptions().setTimeout(5_000));
                        }
                );
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable clickErr) {
                log.info("【{}】点击「{}」排序后未在 8 秒内收到新列表响应（{}），检查页面状态",
                        keyword, label, clickErr.getMessage());
            }

            if (sortResp != null) {
                boolean httpOk = isSuccessfulHttpResponse(sortResp);
                boolean payloadOk = false;
                if (httpOk) {
                    try {
                        payloadOk = collectListCardSnapshots(sortResp.text(), listSnapshotsByEncryptId);
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (Throwable ignore) {}
                }
                if (httpOk && payloadOk) {
                    PlaywrightUtil.sleep(1);
                    warnIfSecurityCheck(keyword);
                    log.info("【{}】已切换为「{}」排序并完成列表刷新", keyword, label);
                    if (progressCallback != null) {
                        progressCallback.accept("【" + keyword + "】已切换为「" + label + "」排序", null, null);
                    }
                    return true;
                }
                if (listSnapshotsByEncryptId != null && listSnapshotsByEncryptId.isEmpty() && !backupSnapshots.isEmpty()) {
                    listSnapshotsByEncryptId.putAll(backupSnapshots);
                }
                warnIfSecurityCheck(keyword);
                log.warn("【{}】点击「{}」排序后列表接口刷新失败（status={}），已恢复旧快照并回退默认推荐排序",
                        keyword, label, safeResponseStatus(sortResp));
                if (progressCallback != null) {
                    progressCallback.accept("【" + keyword + "】切换「最新」排序刷新失败，已回退默认推荐排序", null, null);
                }
                return false;
            }

            if (listSnapshotsByEncryptId != null && listSnapshotsByEncryptId.isEmpty() && !backupSnapshots.isEmpty()) {
                listSnapshotsByEncryptId.putAll(backupSnapshots);
            }
            warnIfSecurityCheck(keyword);
            // 若接口路径不同但按钮已切换为激活态，也视为成功
            try {
                Object afterRaw = page.evaluate(LATEST_SORT_PROBE_SCRIPT);
                JSONObject afterProbe = new JSONObject(String.valueOf(afterRaw));
                if ("ALREADY_ACTIVE".equals(afterProbe.optString("status"))) {
                    PlaywrightUtil.sleep(1);
                    warnIfSecurityCheck(keyword);
                    log.info("【{}】「{}」排序按钮已激活，按最新排序继续扫描", keyword, label);
                    if (progressCallback != null) {
                        progressCallback.accept("【" + keyword + "】已切换为「" + label + "」排序", null, null);
                    }
                    return true;
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable ignore) {}

            log.info("【{}】未能确认切换到「{}」排序，已自动回退默认推荐排序", keyword, label);
            if (progressCallback != null) {
                progressCallback.accept("【" + keyword + "】未能确认切换「最新」排序，已回退默认推荐排序", null, null);
            }
            return false;
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable e) {
            log.warn("【{}】尝试切换「最新」排序异常，已自动回退默认推荐排序：{}", keyword, e.getMessage());
            return false;
        } finally {
            try {
                page.evaluate("() => document.querySelectorAll('[data-zeqi-latest-sort-target]').forEach(el => el.removeAttribute('data-zeqi-latest-sort-target'))");
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable ignore) {}
        }
    }

    /**
     * 在 Boss 首页搜索框里做一次真实的 UI 搜索。
     *
     * @return 是否成功落到岗位列表页
     */
    private boolean searchFromHomePage(String keyword) {
        try {
            String current = page.url();
            if (current == null || !current.startsWith(BOSS_HOME_URL) || current.contains("/web/geek/")) {
                navigateTo(BOSS_HOME_URL);
            }
            // 首页落地后还会自己跳一次（/shanghai/?seoRefer=index 之类），
            // 不等它跳完就找搜索框，会卡在 "waiting for navigation to finish" 直到超时
            waitForPageSettled();

            Locator input = page.locator(HOME_SEARCH_INPUT).first();
            input.waitFor(new Locator.WaitForOptions().setTimeout(10_000));
            input.click();
            input.fill("");
            // 逐字输入，模拟真人打字节奏；一次性 fill 在输入行为层面太干净了
            input.pressSequentially(keyword, new Locator.PressSequentiallyOptions().setDelay(140));
            PlaywrightUtil.sleep(1);

            Locator searchBtn = page.locator(HOME_SEARCH_BUTTON).first();
            if (searchBtn.count() > 0) {
                searchBtn.click();
            } else {
                input.press("Enter");
            }
            // 表单提交是当前标签页跳转；若 Boss 改成新开标签页，这里会超时并退回直接跳转
            page.waitForURL("**/web/geek/jobs**", new Page.WaitForURLOptions().setTimeout(15_000));
            log.info("【{}】已通过首页搜索框进入岗位列表：{}", keyword, page.url());
            return true;
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("【{}】首页UI搜索失败，退回直接跳转：{}", keyword, e.getMessage());
            return false;
        }
    }

    /**
     * UI 搜索落地后，判断还需不需要用 URL 把筛选条件补上。
     */
    private boolean needsUrlFilters(String targetUrl, String cityCode) {
        String landed = page.url();
        if (landed == null) {
            return true;
        }
        // 首页搜索用的是首页当前城市，不一定等于配置里的城市
        if (cityCode != null && !cityCode.isEmpty() && !landed.contains("city=" + cityCode)) {
            return true;
        }
        // 除 city/query 外还有别的筛选项（薪资、经验、学历……），UI 搜索带不上
        int queryStart = targetUrl.indexOf('?');
        if (queryStart < 0) {
            return false;
        }
        for (String param : targetUrl.substring(queryStart + 1).split("&")) {
            int eq = param.indexOf('=');
            String name = eq < 0 ? param : param.substring(0, eq);
            String value = eq < 0 ? "" : param.substring(eq + 1);
            if (value.isEmpty() || "city".equals(name) || "query".equals(name)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private void navigateToJobList(String url) {
        navigateTo(url);
    }

    /**
     * 导航并重试一次。
     * <p>
     * Boss 页面自己会做客户端跳转，撞上时 Playwright 报 net::ERR_ABORTED；
     * 这类失败重试一次基本就过了，不该让整个投递任务因此中止。
     */
    private void navigateTo(String url) {
        // Boss 的 SPA 在网络不佳或被限流时，15 秒常常不够，之前实测连着两次都超时
        Page.NavigateOptions options = new Page.NavigateOptions()
                .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED)
                .setTimeout(45_000);
        try {
            page.navigate(url, options);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception first) {
            // 导航期间页面自己又跳了一次时，Playwright 会抛 "Object doesn't exist: request@/frame@"，
            // 但页面其实已经到位了。先看落地 URL，别白白重试一遍。
            if (landedOn(url)) {
                log.debug("导航报了失效对象异常但页面已到位，忽略：{}", first.getMessage());
                settleAfterNavigation();
                return;
            }
            log.warn("导航失败，1秒后重试一次：{} | {}", url, first.getMessage());
            PlaywrightUtil.sleep(1);
            try {
                page.navigate(url, options);
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception second) {
                if (!landedOn(url)) {
                    throw second;
                }
                log.debug("重试同样报失效对象异常但页面已到位，忽略：{}", second.getMessage());
            }
        }
        settleAfterNavigation();
    }

    /**
     * 判断页面是否已经落在目标地址上（只比较路径，查询参数会被 Boss 改写）。
     */
    private boolean landedOn(String targetUrl) {
        try {
            String current = page.url();
            if (current == null) {
                return false;
            }
            String targetPath = targetUrl.split("\\?")[0];
            return current.startsWith(targetPath);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 等页面真正稳定下来再继续。
     * <p>
     * DOMCONTENTLOADED 返回之后 Boss 还会自己做客户端跳转，此时 frame 被替换，
     * 后续任何 locator 调用都会报 "Object doesn't exist: frame@..."。
     */
    private void settleAfterNavigation() {
        waitForPageSettled();
    }

    /**
     * 等页面进入 domcontentloaded，最多等 {@value #LOAD_STATE_TIMEOUT} 毫秒。
     * <p>
     * 两个坑都踩过了：
     * 一是不能等 LOAD/NETWORKIDLE —— Boss 是 SPA + WebSocket 长连接，这两个状态可能永远不到；
     * 二是必须显式给超时 —— 不给超时就是无限期挂起，而"卡住"不是异常，
     * 外面包 try/catch 完全没用（实测把线程挂了两分钟以上还在等）。
     */
    private void waitForPageSettled() {
        try {
            page.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED,
                    new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception ignore) {
            // 等不到就算了，后面的 locator 调用自己有超时
        }
        PlaywrightUtil.sleep(2);
    }

    /**
     * 判断是不是 Playwright 的"对象已失效"异常。
     * <p>
     * 页面频繁增删 frame 时，Playwright Java 在派发事件时会引用到已经销毁的对象，
     * 抛 "Object doesn't exist: frame@..."。这个异常和当时在飞的那个调用没有因果关系，
     * 连接本身仍然可用，重试即可。
     */
    private static boolean isStaleObjectError(Throwable e) {
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        // 两类都是"页面在动"导致的瞬时异常，跟调用本身没有因果关系，重试就好：
        // - Object doesn't exist: frame@/request@  事件派发时引用到已销毁的对象
        // - Execution context was destroyed         求值期间页面发生了导航
        return message.contains("Object doesn't exist")
                || message.contains("Execution context was destroyed");
    }

    /**
     * 进入岗位列表并等列表渲染出来，整段带重试。
     * Boss 首页/列表页在登录态下会连着跳好几次，一次失败很正常。
     */
    private void openJobListWithRetry(String keyword, String targetUrl, String cityCode) {
        // 只重试一次：每次都要走导航(最长45秒×2) + 等列表(15秒×3)，
        // 试三轮的话一个关键词失败要耗掉好几分钟，界面上看着就是"卡住不动"
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                openJobList(keyword, targetUrl, cityCode);
                waitForJobList(keyword);
                return;
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (RuntimeException e) {
                warnIfSecurityCheck(keyword);
                last = e;
                log.warn("【{}】进入岗位列表失败（第{}/2次）：{}", keyword, attempt,
                        e.getMessage() == null ? e.toString() : e.getMessage().split("\n")[0]);
                if (attempt < 2) {
                    PlaywrightUtil.sleep(3);
                }
            }
        }
        throw last;
    }

    /**
     * 统计当前列表里的岗位卡片数量，对失效对象异常做重试。
     */
    private int countJobCards() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return page.locator(JOB_LIST_SELECTOR).count();
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception e) {
                if (!isStaleObjectError(e) || attempt == 3) {
                    if (isStaleObjectError(e)) {
                        log.warn("统计岗位数量始终失败，按 0 处理：{}", e.getMessage());
                        return 0;
                    }
                    throw e;
                }
                PlaywrightUtil.sleep(1);
            }
        }
        return 0;
    }

    /**
     * 等待岗位列表容器出现，带重试。
     * 页面在这期间可能还在跳转，一次失败不代表真的没有列表。
     */
    private void waitForJobList(String keyword) {
        // Boss 改版频繁，推荐页和搜索结果页的容器类名不一样。
        // 用逗号把候选选择器拼成一个，让 Playwright 一次性等"任意一个先出现"，
        // 不要逐个 8 秒串行试 —— 那样一轮就要 48 秒，页面正常时也慢得像卡死。
        String containers = String.join(", ",
                "ul.rec-job-list",
                "ul.job-list-box",
                ".job-list-box",
                ".search-job-result",
                "li.job-card-box",
                "li.job-card-wrapper");

        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                page.waitForSelector(containers,
                        new Page.WaitForSelectorOptions().setTimeout(15_000));
                warnIfSecurityCheck(keyword);
                log.info("岗位列表容器已出现（第{}次尝试）", attempt);
                return;
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception e) {
                warnIfSecurityCheck(keyword);
                log.warn("等待岗位列表失败（第{}/3次），当前页面: {}", attempt, safeUrl());
                settleAfterNavigation();
            }
        }
        dumpListPageStructure();
        throw new IllegalStateException("岗位列表始终未出现，当前页面: " + safeUrl());
    }

    private String safeUrl() {
        try {
            return page.url();
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            return "(取不到URL)";
        }
    }

    /**
     * 列表容器一个都没命中时，把页面上的候选列表结构打出来，方便修选择器。
     */
    private void dumpListPageStructure() {
        try {
            Object info = page.evaluate("""
                    () => {
                      const uls = Array.from(document.querySelectorAll('ul,div'))
                        .filter(el => el.className && typeof el.className === 'string'
                                   && /job|list|rec/i.test(el.className))
                        .slice(0, 15)
                        .map(el => el.tagName.toLowerCase() + '.' + el.className.trim().replace(/\\s+/g, '.')
                                 + ' (children=' + el.childElementCount + ')');
                      return { title: document.title, url: location.href, candidates: uls };
                    }""");
            log.warn("列表页结构快照: {}", info);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("抓取列表页结构失败: {}", e.getMessage());
        }
    }

    /**
     * 落地后检查是否被弹到风控/验证页或登录失效页，区分安全验证与登录过期。
     */
    private void warnIfSecurityCheck(String keyword) {
        String url = safeUrl();
        if (isSecurityVerifyUrl(url)) {
            log.warn("【{}】进入岗位列表时被跳转到验证页：{}", keyword, url);
            if (progressCallback != null) {
                progressCallback.accept("触发Boss安全校验，请手动完成验证", 0, 0);
            }
            waitForSliderVerify(page);
            url = safeUrl();
        }
        if (hitLoginExpired || isBossLoginRedirectUrl(url)) {
            hitLoginExpired = true;
            persistActiveCursorCheckpoint();
            log.warn("【{}】检测到 Boss 登录态失效（当前页={}），中止本轮扫描", keyword, url);
            throw new LoginExpiredException("Boss 直聘登录态已失效，请重新扫码登录");
        }
    }

    public static boolean isBossLoginRedirectUrl(String url) {
        if (url == null || url.isBlank() || isSecurityVerifyUrl(url)) {
            return false;
        }
        String pathOnly = url.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        return pathOnly.contains("zhipin.com")
                && (pathOnly.contains("/web/user/") || pathOnly.contains("/web/passport/zp/login"));
    }

    public static boolean isBossApiLoginExpiredMessage(int code, String message) {
        if (code == 0 || message == null || message.isBlank()) {
            return false;
        }
        String msg = message.trim();
        return msg.contains("请先登录") || msg.contains("未登录")
                || msg.contains("登录失效") || msg.contains("登录已失效")
                || msg.contains("重新登录") || msg.contains("登录过期");
    }

    private void inspectBossApiResponseAuthStatus(String body, String apiPath) {
        if (body == null || body.isBlank() || !body.trim().startsWith("{")) {
            return;
        }
        try {
            org.json.JSONObject root = new org.json.JSONObject(body);
            if (!root.has("code")) return;
            int code = root.optInt("code", 0);
            if (code == 0) return;
            String msg = root.optString("message", root.optString("msg", ""));
            if (isBossApiLoginExpiredMessage(code, msg)) {
                hitLoginExpired = true;
                log.warn("Boss 接口返回登录失效信号: path={}, code={}, message={}",
                        apiPath != null ? apiPath.split("[?#]", 2)[0] : "", code, msg);
            } else {
                log.debug("Boss 接口返回非 0 状态: path={}, code={}, message={}",
                        apiPath != null ? apiPath.split("[?#]", 2)[0] : "", code, msg);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * 备注：目前Boss无法通过新标签页打开立即沟通按钮，所以只能点击更多详情，然后从更多详情里打开聊天按钮
     */
    @SneakyThrows
    private boolean resumeSubmission(String keyword, Job job, BossJobDataEntity observedJob) {
        // 若收到停止指令，直接短路返回
        if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
            log.info("停止指令已触发，跳过投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }
        // 调试模式：仅遍历不投递
        if (Boolean.TRUE.equals(config.getDebugger())) {
            log.info("调试模式：仅遍历岗位，不投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }

        // 1. 查找"查看更多信息"按钮（必须存在且新开页）
        Locator moreInfoBtn = page.locator("a.more-job-btn");
        if (moreInfoBtn.count() == 0) {
            log.warn("未找到\"查看更多信息\"按钮，跳过...");
            return false;
        }
        // 强制用js新开tab
        String href = moreInfoBtn.first().getAttribute("href");
        if (href == null || !href.startsWith("/job_detail/")) {
            log.warn("未获取到岗位详情链接，跳过...");
            return false;
        }
        String detailUrl = "https://www.zhipin.com" + href;
        String encryptId = extractEncryptId(detailUrl);
        if (observedJob != null && !Objects.equals(encryptId, observedJob.getEncryptId())) {
            log.warn("详情链接与采集岗位不一致，跳过打招呼");
            return false;
        }
        String encryptUserId = observedJob != null ? observedJob.getEncryptUserId()
                : encryptId != null ? encryptIdToUserId.get(encryptId) : null;
        warnIfSecurityCheck(keyword);
        SingleDeliverResult delivery = submitByDetailUrl(detailUrl, keyword, job, encryptId, encryptUserId,
                null, null, null, null, observedJob != null ? observedJob.getId() : null, activeTrackId, null);
        if (delivery.block().loginExpired()) {
            hitLoginExpired = true;
            warnIfSecurityCheck(keyword);
        }
        return delivery.success();
    }

    /** 打开岗位详情页并执行一次打招呼、可选配图发送和状态落库。 */
    @SneakyThrows
    private SingleDeliverResult submitByDetailUrl(
            String detailUrl,
            String keyword,
            Job job,
            String encryptId,
            String encryptUserId,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride,
            Long jobId,
            Long trackIdOverride,
            PreviewSelection expectedResume
    ) {
        String trimmedCustomGreeting = (customGreeting != null && !customGreeting.isBlank()) ? customGreeting.trim() : null;
        boolean effectiveAllowRepeatChat = resolveEffectiveFlag(allowRepeatChatOverride, config != null ? config.getAllowRepeatChat() : Boolean.FALSE);
        boolean effectiveSendImgResume = resolveEffectiveFlag(sendImgResumeOverride, config != null ? config.getSendImgResume() : Boolean.FALSE);
        // 统一解析本次投递的不可变简历快照（线程隔离，支持单次显式覆盖、求职岗位绑定与平台默认）
        ResumeResolutionService.ResolvedResumeSnapshot resumeSnapshot =
                resolveDeliveryResumeSnapshot(resumeIdOverride, jobId, activeTrackId != null || jobId == null ? keyword : null,
                        job != null ? job.getJobName() : null, trackIdOverride);
        byte[] confirmedImage = null;
        if (expectedResume != null) {
            if (resumeSnapshot == null) throw new IllegalArgumentException("简历预览已失效，请重新确认");
            confirmedImage = resumeSnapshot.confirmPreview(expectedResume, effectiveSendImgResume);
        }
        if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
            return NOT_SENT;
        }
        // 2. 在新窗口打开详情页
        Page detailPage = page.context().newPage();
        try (BossChatNavigator navigator = new BossChatNavigator(detailPage)) {
            if (hitLoginExpired) return blockedDelivery(DeliveryBlock.LOGIN_REQUIRED, false);
            detailPage.navigate(detailUrl);
            PlaywrightUtil.sleep(1);
            DeliveryBlock block = detectDeliveryBlock(detailPage);
            if (block != DeliveryBlock.NONE) return blockedDelivery(block, false);

            // 3. 根据开关（或本次手动确认覆盖项）决定是否允许对已沟通过的Boss再次发送消息
            Locator chatBtn = detailPage.locator("a.btn-startchat, a.op-btn-chat");
            boolean foundChatBtn = false;
            boolean repeatChat = false;
            String repeatMessage = null;
            for (int i = 0; i < 5; i++) {
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    log.info("停止指令已触发，结束查找聊天按钮 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return NOT_SENT;
                }
                if (chatBtn.count() > 0) {
                    String buttonText = chatBtn.first().textContent();
                    if (buttonText != null && buttonText.contains("继续沟通")
                            && !effectiveAllowRepeatChat) {
                        log.info("已关闭重复沟通，跳过已沟通Boss | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                        try { detailPage.close(); } catch (Exception ignore) {}
                        return NOT_SENT;
                    }
                    if (buttonText != null && (buttonText.contains("立即沟通")
                            || (buttonText.contains("继续沟通") && effectiveAllowRepeatChat))) {
                        foundChatBtn = true;
                        repeatChat = buttonText.contains("继续沟通");
                        break;
                    }
                }
                PlaywrightUtil.sleep(1);
            }
            if (!foundChatBtn) {
                block = detectDeliveryBlock(detailPage);
                if (block != DeliveryBlock.NONE) return blockedDelivery(block, false);
                log.warn("未找到可用的沟通按钮，跳过岗位: {}", job.getJobName());
                try { detailPage.close(); } catch (Exception ignore) {}
                return NOT_SENT;
            }
            if (repeatChat && trimmedCustomGreeting == null) {
                repeatMessage = config.randomRepeatChatMessage();
                if (repeatMessage == null) {
                    log.info("重复沟通消息列表为空，跳过岗位：{}", job.getJobName());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return NOT_SENT;
                }
            }
            BossChatNavigator.Chat chat = navigator.open(chatBtn.first(), repeatChat, effectiveAllowRepeatChat,
                    () -> hitLoginExpired || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())),
                    20_000);
            if (chat == null) {
                block = detectDeliveryBlock(detailPage);
                if (block != DeliveryBlock.NONE) return blockedDelivery(block, false);
                for (Page popup : navigator.openedPopups()) {
                    block = detectDeliveryBlock(popup);
                    if (block != DeliveryBlock.NONE) return blockedDelivery(block, false);
                }
                return NOT_SENT;
            }
            detailPage = chat.page();
            block = detectDeliveryBlock(detailPage);
            if (block != DeliveryBlock.NONE) return blockedDelivery(block, false);
            repeatChat = chat.repeat();
            if (repeatChat && trimmedCustomGreeting == null && repeatMessage == null) {
                repeatMessage = config.randomRepeatChatMessage();
                if (repeatMessage == null) {
                    log.info("重复沟通消息列表为空，跳过岗位：{}", job.getJobName());
                    return NOT_SENT;
                }
            }
            Locator inputLocator = chat.input();

            // 5. 解析最终招呼语：优先使用用户审阅后的定制开场白（跳过二次 AI 生成），否则使用本次解析的简历快照生成
            String effectiveFallbackSayHi = resumeSnapshot != null && resumeSnapshot.directGreetingText() != null
                    ? resumeSnapshot.directGreetingText() : config.getSayHi();
            DeliveryGreetingDecision greetingDecision = resolveDeliveryGreeting(
                    repeatChat,
                    repeatMessage,
                    trimmedCustomGreeting,
                    Boolean.TRUE.equals(config.getEnableAI()) && job.getJobInfo() != null && !job.getJobInfo().isEmpty(),
                    () -> generateAiMessage(keyword, job.getJobName(), job.getJobInfo(), resumeSnapshot, effectiveFallbackSayHi),
                    effectiveFallbackSayHi
            );
            if (greetingDecision.skipCurrentJob()) {
                log.info("AI返回false，跳过当前岗位投递 | 公司：{} | 岗位：{}",
                        job.getCompanyName(), job.getJobName());
                if (progressCallback != null) {
                    progressCallback.accept("AI判断不匹配，跳过当前岗位：" + job.getJobName(), 0, 0);
                }
                try { detailPage.close(); } catch (Exception ignore) {}
                return NOT_SENT;
            }
            String message = greetingDecision.message();

            if (message == null || message.isBlank()
                    || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                return NOT_SENT;
            }
            if (hitLoginExpired) return blockedDelivery(DeliveryBlock.LOGIN_REQUIRED, false);
            // 6. 输入打招呼语
            Locator input = inputLocator.first();
            input.click();
            Object tagObj = input.evaluate("el => el.tagName.toLowerCase()");
            if (hitLoginExpired) return blockedDelivery(DeliveryBlock.LOGIN_REQUIRED, false);
            if (tagObj instanceof String && ((String) tagObj).equals("textarea")) {
                input.fill(message);
            } else {
                input.evaluate("(el, msg) => { el.innerText = msg; el.dispatchEvent(new Event('input')); }", message);
            }

            // 7. 点击发送按钮（div.send-message 或 button.btn-send）
            Locator sendText = detailPage.locator("div.send-message, button[type='send'].btn-send, button.btn-send");
            boolean sendSuccess = false;
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) return NOT_SENT;
            if (sendText.count() > 0) {
                block = detectDeliveryBlock(detailPage);
                if (block != DeliveryBlock.NONE) return blockedDelivery(block, false);
                if (hitLoginExpired) return blockedDelivery(DeliveryBlock.LOGIN_REQUIRED, false);
                try {
                    sendText.first().click();
                    detailPage.waitForTimeout(1_000);
                } catch (PlaywrightException error) {
                    block = detectDeliveryBlock(detailPage);
                    if (block != DeliveryBlock.NONE) return blockedDelivery(block, true);
                    return new SingleDeliverResult(false, true, DeliveryBlock.NONE, "发送后页面未能完成检查，请到 Boss 原页核对");
                }
                block = detectDeliveryBlock(detailPage);
                if (block != DeliveryBlock.NONE) return blockedDelivery(block, true);
                sendSuccess = true;
            } else {
                log.warn("未找到发送按钮，自动跳过！岗位：{}", job.getJobName());
            }

            // 8. 发送图片简历（优先使用本次解析简历包自带图片简历，支持单次覆盖与未来多线程隔离）
            boolean imgResume = false;
            if (sendSuccess && effectiveSendImgResume && !hitLoginExpired
                    && (shouldStopCallback == null || !Boolean.TRUE.equals(shouldStopCallback.get()))) {
                imgResume = sendImageResume(detailPage, resumeSnapshot, confirmedImage);
            }

            log.info("投递完成 | 公司：{} | 岗位：{} | 薪资：{} | 招呼语：{} | 图片简历：{}", job.getCompanyName(), job.getJobName(), job.getSalary(), message, imgResume ? "已发送" : "未发送");

            // 9. 关闭新打开的详情页
            try { detailPage.close(); } catch (Exception ignore) {}
            PlaywrightUtil.sleep(1);

            // 10. 更新数据库投递状态 & 成功投递加入结果
            String finalEncryptId = encryptId != null ? encryptId : extractEncryptId(detailUrl);
            String finalUserId = encryptUserId != null ? encryptUserId
                    : (finalEncryptId != null ? encryptIdToUserId.get(finalEncryptId) : null);
            if (sendSuccess) {
                if (finalEncryptId != null) {
                    try {
                        bossService.updateDeliveryStatus(finalEncryptId, finalUserId, "已投递");
                        log.info("投递成功 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}", job.getCompanyName(), job.getJobName(), finalEncryptId, finalUserId);
                    } catch (Exception e) {
                        log.warn("更新投递状态为已投递失败：{}", e.getMessage());
                    }
                } else {
                    log.debug("未能找到 encryptId 用于更新投递状态，detailUrl: {}", detailUrl);
                }
                resultList.add(job);
            } else if (finalEncryptId != null) {
                try {
                    bossService.updateDeliveryStatus(finalEncryptId, finalUserId, "投递失败");
                    log.warn("投递失败 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}", job.getCompanyName(), job.getJobName(), finalEncryptId, finalUserId);
                } catch (Exception e) {
                    log.warn("更新投递状态为投递失败异常：{}", e.getMessage());
                }
            }
            return sendSuccess ? new SingleDeliverResult(true, false, DeliveryBlock.NONE, null) : NOT_SENT;
        }
    }

    static DeliveryBlock detectDeliveryBlock(Page targetPage) {
        try {
            if (targetPage == null || targetPage.isClosed()) return DeliveryBlock.NONE;
            String url = Objects.toString(targetPage.url(), "").split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            if (isSecurityVerifyUrl(url) || targetPage.locator(
                    ":is(.geetest_panel, .geetest_popup, .nc-container, [class*='verify-dialog'], iframe[src*='captcha']):visible"
            ).count() > 0) {
                return DeliveryBlock.VERIFICATION_REQUIRED;
            }
            if (url.endsWith("/web/user") || url.endsWith("/web/user/") || url.contains("/web/passport/zp/login")
                    || targetPage.locator(":is(.login-dialog, .login-modal, .login-register-dialog):visible").count() > 0) {
                return DeliveryBlock.LOGIN_REQUIRED;
            }
            Locator notices = targetPage.locator(
                    ":is([role='dialog'], [role='alert'], .greet-boss-dialog, .toast, [class*='limit-dialog'], "
                            + "[class*='dialog'], [class*='toast']):visible"
            );
            if (notices.filter(new Locator.FilterOptions().setHasText(SEND_LIMIT_NOTICE)).count() > 0) {
                return DeliveryBlock.LIMIT_REACHED;
            }
        } catch (RuntimeException error) {
            log.debug("检查 Boss 投递页面状态失败：{}", error.getMessage());
        }
        return DeliveryBlock.NONE;
    }

    private static SingleDeliverResult blockedDelivery(DeliveryBlock block, boolean attemptedSend) {
        String message = switch (block) {
            case LOGIN_REQUIRED -> "Boss 要求重新登录，请到受控浏览器核对";
            case VERIFICATION_REQUIRED -> "Boss 要求安全验证，请到受控浏览器核对";
            case LIMIT_REACHED -> "Boss 提示沟通或发送次数已达上限";
            case NONE -> "Boss 投递未成功";
        };
        boolean unconfirmed = attemptedSend && block != DeliveryBlock.LIMIT_REACHED;
        return new SingleDeliverResult(false, unconfirmed, block, message);
    }

    /**
     * 注册页面响应监听：拦截 /wapi/zpgeek/job/detail.json 请求并解析写库
     */
    private void attachJobDetailResponseListener() {
        if (page == null) return;
        page.onResponse(resp -> {
            try {
                String url = resp.url();
                if (url == null) return;
                // 仅处理 Boss 岗位详情接口（GET）
                if (url.contains("/wapi/zpgeek/job/detail.json") &&
                        "GET".equalsIgnoreCase(resp.request().method())) {
                    String body = null;
                    try {
                        body = resp.text();
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (Throwable ignore) {
                        // 某些情况下可能拿不到文本，忽略
                    }
                    if (body == null || body.isEmpty()) return;

                    // 保存原始 JSON 到 target/job.txt
                    appendRawJson(body);

                    // 仅记录映射与原始 JSON；入库逻辑已移动到点击卡片时
                    JSONObject root = new JSONObject(body);
                    JSONObject zpData = root.optJSONObject("zpData");
                    if (zpData == null) return;
                    JSONObject jobInfo = zpData.optJSONObject("jobInfo");
                    if (jobInfo == null) return;
                    String encryptId = jobInfo.optString("encryptId", null);
                    String encryptUserId = jobInfo.optString("encryptUserId", null);
                    if (encryptId != null && encryptUserId != null) {
                        encryptIdToUserId.put(encryptId, encryptUserId);
                    }
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable e) {
                log.debug("监听岗位详情响应处理异常：{}", e.getMessage());
            }
        });
    }


    /**
     * 追加保存原始 JSON 到 target/job.txt
     */
    private void appendRawJson(String body) {
        try {
            java.io.File dir = new java.io.File("target");
            if (!dir.exists()) dir.mkdirs();
            java.io.File file = new java.io.File(dir, "job.txt");
            try (java.io.FileWriter fw = new java.io.FileWriter(file, true)) {
                fw.write(body);
                fw.write(System.lineSeparator());
                fw.write("\n");
            }
        } catch (Exception e) {
            log.debug("写入 target/job.txt 失败：{}", e.getMessage());
        }
    }

    /**
     * 从详情页 URL 中提取 encrypt_id
     */
    private String extractEncryptId(String detailUrl) {
        try {
            if (detailUrl == null) return null;
            String key = "/job_detail/";
            int idx = detailUrl.indexOf(key);
            if (idx < 0) return null;
            int start = idx + key.length();
            int end = detailUrl.indexOf(".html", start);
            if (end < 0) end = detailUrl.length();
            return detailUrl.substring(start, end);
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isValidString(String str) {
        return str != null && !str.isEmpty();
    }

    private ResumeResolutionService.ResolvedResumeSnapshot resolveDeliveryResumeSnapshot(
            Long explicitResumeId,
            Long jobId,
            String keyword,
            String jobName,
            Long trackIdOverride
    ) {
        if (resumeResolutionService == null) {
            if (explicitResumeId != null) throw new ResumeResolutionService.SelectedResumeMissingException();
            return null;
        }
        Long effectiveTrackId = (trackIdOverride != null && trackIdOverride > 0) ? trackIdOverride : activeTrackId;
        return resumeResolutionService.resolve(new ResumeResolutionService.ResumeContext(
                explicitResumeId, "boss", jobId, keyword, jobName,
                effectiveTrackId != null && effectiveTrackId > 0 ? String.valueOf(effectiveTrackId) : null));
    }

    private boolean sendImageResume(Page page, ResumeResolutionService.ResolvedResumeSnapshot snapshot, byte[] confirmedImage) {
        try {
            Optional<java.nio.file.Path> resumeImage;
            if (snapshot != null) {
                resumeImage = Optional.ofNullable(snapshot.imagePath());
            } else {
                resumeImage = bossResumeImageService != null ? bossResumeImageService.getCurrentImagePath() : Optional.empty();
            }
            if (resumeImage.isEmpty()) {
                log.warn("当前所选简历未配置图片简历，跳过图片发送；请先在「简历中心」生成或上传图片简历");
                return false;
            }
            java.nio.file.Path imagePath = resumeImage.get();

            Locator imageInput = prepareImageUploadInput(page);
            if (imageInput == null) {
                log.error("发送图片简历失败：当前聊天层和重新进入的完整聊天页中均未找到图片上传控件，页面：{}",
                        safePageUrl(page));
                return false;
            }

            // 必须在完整聊天页就绪后再记录基线；否则重新进入聊天时加载出的历史图片会被误判为本次发送。
            JSONObject beforeState = readOwnImageMessageState(page);
            int imageMessageCountBefore = beforeState.optInt("imageCount", 0);

            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) return false;
            if (confirmedImage != null) {
                String mimeType = Objects.requireNonNullElse(Files.probeContentType(imagePath), "application/octet-stream");
                imageInput.setInputFiles(new FilePayload(imagePath.getFileName().toString(), mimeType, confirmedImage));
            } else {
                imageInput.setInputFiles(imagePath);
            }
            log.info("已选择图片简历，等待 Boss 确认发送：{}", imagePath.getFileName());

            // 必须等到聊天记录中出现新的本人图片消息，并且上传/发送状态已经结束。
            // 这一步完成前不能关闭详情页，否则大图片或网络较慢时上传会被中断。
            return waitForImageMessageSent(page, imageMessageCountBefore, imagePath.getFileName().toString());
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable e) {
            log.error("发送图片简历失败：{}", e.getMessage(), e);
            return false;
        }
    }

    /**
     * 获取可用的图片上传控件。
     * <p>
     * Boss 第一次“立即沟通”有时只打开简化打招呼层，发完文字后该层不会提供图片按钮。
     * 此时关闭简化层并重新点击“继续沟通”，等待完整聊天 DOM；不等待 URL，避免导航期间
     * Patchright 持有旧 frame 而出现 Object doesn't exist: frame@...。
     */
    private Locator prepareImageUploadInput(Page page) {
        Locator currentInput = waitForImageUploadInput(page, 2);
        if (currentInput != null) {
            log.info("当前聊天层已找到图片上传控件");
            return currentInput;
        }

        log.info("当前打招呼层没有图片上传控件，尝试重新进入完整聊天页面");
        closeLightweightChatPanel(page);

        Locator chatButton = findVisibleChatButton(page);
        if (chatButton == null) {
            log.warn("重新进入完整聊天失败：未找到【继续沟通/立即沟通】按钮，页面：{}", safePageUrl(page));
            return null;
        }

        try {
            String buttonText = Optional.ofNullable(chatButton.textContent()).orElse("").trim();
            chatButton.click(new Locator.ClickOptions().setTimeout(10_000));
            log.info("已点击【{}】，等待完整聊天页面的图片控件", buttonText.isEmpty() ? "继续沟通" : buttonText);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable clickError) {
            // 点击可能已经触发导航，只是旧 frame 在回包时被销毁；继续通过新 Locator 探测 DOM。
            log.debug("点击沟通按钮时页面发生切换，将继续检查新聊天页面：{}", clickError.getMessage());
        }

        Locator reopenedInput = waitForImageUploadInput(page, 15);
        if (reopenedInput != null) {
            log.info("重新进入完整聊天页面后已找到图片上传控件");
        }
        return reopenedInput;
    }

    private void closeLightweightChatPanel(Page page) {
        try {
            Locator closeButtons = page.locator("i.icon-close");
            int count = closeButtons.count();
            for (int i = 0; i < count; i++) {
                Locator closeButton = closeButtons.nth(i);
                if (closeButton.isVisible()) {
                    closeButton.click(new Locator.ClickOptions().setTimeout(5_000));
                    PlaywrightUtil.sleep(1);
                    log.debug("已关闭不含图片控件的简化打招呼层");
                    return;
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable closeError) {
            log.debug("关闭简化打招呼层失败，将直接尝试重新进入聊天：{}", closeError.getMessage());
        }
    }

    private Locator findVisibleChatButton(Page page) {
        try {
            Locator buttons = page.locator("a.btn-startchat, a.op-btn-chat");
            int count = buttons.count();
            for (int i = 0; i < count; i++) {
                Locator button = buttons.nth(i);
                if (button.isVisible()) {
                    return button;
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable findError) {
            log.debug("查找沟通按钮失败：{}", findError.getMessage());
        }
        return null;
    }

    /** 每轮都重新创建 Locator，以适应点击沟通按钮后发生的主 frame 替换。 */
    private Locator waitForImageUploadInput(Page page, int timeoutSeconds) {
        for (int second = 0; second < timeoutSeconds; second++) {
            if (page.isClosed()) {
                return null;
            }
            Locator input = findAttachedImageUploadInput(page);
            if (input != null) {
                return input;
            }
            PlaywrightUtil.sleep(1);
        }
        return null;
    }

    private Locator findAttachedImageUploadInput(Page page) {
        List<String> selectors = List.of(
                "div.btn-sendimg[aria-label='发送图片'] input[type='file']",
                "div[aria-label='发送图片'].btn-sendimg input[type='file']",
                "[aria-label='发送图片'] input[type='file']",
                "input[type='file'][accept*='image/gif'][accept*='image/jpeg']"
        );

        try {
            // 完整聊天页在不同版本中可能位于主 frame 或子 frame，因此逐个检查。
            for (Frame frame : page.frames()) {
                if (frame.isDetached()) {
                    continue;
                }
                for (String selector : selectors) {
                    try {
                        Locator candidate = frame.locator(selector).first();
                        if (candidate.count() > 0) {
                            // 文件输入框通常隐藏，只需确认已挂载，不能要求 visible。
                            candidate.waitFor(new Locator.WaitForOptions()
                                    .setState(WaitForSelectorState.ATTACHED)
                                    .setTimeout(1_000));
                            return candidate;
                        }
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (Throwable staleFrame) {
                        // 页面切换中的旧 frame 会失效，下一轮会重新获取 page.frames()。
                    }
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable frameListError) {
            log.debug("检查图片上传控件时页面正在切换：{}", frameListError.getMessage());
        }
        return null;
    }

    private String safePageUrl(Page page) {
        try {
            return page.url();
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {
            return "无法读取";
        }
    }

    /**
     * 等待图片真正进入本人消息列表，而不是仅确认文件已选择。
     */
    private boolean waitForImageMessageSent(Page page, int imageMessageCountBefore, String filename) {
        JSONObject lastState = null;
        int stableSeconds = 0;
        for (int second = 1; second <= IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS; second++) {
            if (page.isClosed()) {
                log.error("图片简历发送确认失败：聊天页面已关闭，文件：{}", filename);
                return false;
            }

            try {
                lastState = readOwnImageMessageState(page);
                int currentCount = lastState.optInt("imageCount", 0);
                boolean failed = lastState.optBoolean("failed", false);
                boolean sending = lastState.optBoolean("sending", false);
                String status = lastState.optString("status", "");

                if (currentCount > imageMessageCountBefore && failed) {
                    log.error("图片简历发送失败，聊天消息显示失败状态，文件：{}，状态：{}", filename, status);
                    return false;
                }
                if (currentCount > imageMessageCountBefore && !sending) {
                    stableSeconds++;
                    // 新图片消息连续稳定三秒后再关闭页面，避免刚插入的临时消息仍在后台上传。
                    if (stableSeconds >= 3) {
                        log.info("图片简历已出现在本人聊天记录中，确认发送完成，文件：{}，状态：{}",
                                filename, status);
                        return true;
                    }
                } else {
                    stableSeconds = 0;
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable probeError) {
                stableSeconds = 0;
                log.debug("等待图片简历发送确认时读取聊天状态失败（第{}秒）：{}", second, probeError.getMessage());
            }
            PlaywrightUtil.sleep(1);
        }

        log.error("图片简历已选择，但{}秒内没有确认出现在本人聊天记录中，按发送失败处理。文件：{}，最后状态：{}",
                IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS,
                filename,
                lastState != null ? lastState.toString() : "无法读取");
        return false;
    }

    /**
     * 读取 Boss 聊天区本人图片消息的数量及最后一条图片消息状态。
     * item-myself 是本人消息，item-friend 是招聘者消息；只检查 message-content，避免把头像误判为图片消息。
     */
    private JSONObject readOwnImageMessageState(Page page) {
        String probeScript = """
                () => {
                  const root = document.querySelector('.chat-message .im-list')
                    || document.querySelector('.chat-record');
                  if (!root) {
                    return JSON.stringify({ imageCount: 0, sending: false, failed: false, status: '', rootFound: false });
                  }

                  const ownMessages = Array.from(root.querySelectorAll('li.message-item.item-myself'));
                  const imageMessages = ownMessages.filter(item => {
                    const content = item.querySelector('.message-content');
                    if (!content) return false;
                    return Boolean(content.querySelector(
                      'img, [class*="image-content"], [class*="message-image"], [class*="message-img"], ' +
                      '[class*="picture"], [style*="background-image"]'
                    ));
                  });

                  const last = imageMessages.length > 0 ? imageMessages[imageMessages.length - 1] : null;
                  if (!last) {
                    return JSON.stringify({ imageCount: 0, sending: false, failed: false, status: '', rootFound: true });
                  }

                  const statusEl = last.querySelector('.message-status');
                  const status = statusEl ? (statusEl.textContent || '').trim() : '';
                  const classText = [last, ...last.querySelectorAll('*')]
                    .map(el => typeof el.className === 'string' ? el.className : '')
                    .join(' ')
                    .toLowerCase();
                  const messageText = (last.textContent || '').trim();
                  const sending = /uploading|sending|upload-progress|send-progress/.test(classText)
                    || /上传中|发送中/.test(messageText + status);
                  const failed = /upload-fail|upload-error|send-fail|send-error|message-fail/.test(classText)
                    || /上传失败|发送失败|重新发送|点击重试/.test(messageText + status);

                  return JSON.stringify({
                    imageCount: imageMessages.length,
                    sending,
                    failed,
                    status,
                    rootFound: true
                  });
                }
                """;

        try {
            for (Frame frame : page.frames()) {
                if (frame.isDetached()) {
                    continue;
                }
                try {
                    Object stateJson = frame.evaluate(probeScript);
                    JSONObject state = new JSONObject(String.valueOf(stateJson));
                    if (state.optBoolean("rootFound", false)) {
                        return state;
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Throwable staleFrame) {
                    // frame 正在替换时忽略，本轮按未找到聊天记录处理。
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable frameListError) {
            log.debug("读取聊天图片状态时页面正在切换：{}", frameListError.getMessage());
        }
        return new JSONObject()
                .put("imageCount", 0)
                .put("sending", false)
                .put("failed", false)
                .put("status", "")
                .put("rootFound", false);
    }

    /**
     * 检查岗位薪资是否符合预期
     *
     * @return boolean
     * true 不符合预期
     * false 符合预期
     * 期望的最低薪资如果比岗位最高薪资还小，则不符合（薪资给的太少）
     * 期望的最高薪资如果比岗位最低薪资还小，则不符合(要求太高满足不了)
     */
    private boolean isSalaryNotExpected(String salary) {
        try {
            // 1. 如果没有期望薪资范围，直接返回 false，表示"薪资并非不符合预期"
            List<Integer> expectedSalary = config.getExpectedSalary();
            if (!hasExpectedSalary(expectedSalary)) {
                return false;
            }

            // 2. 清理薪资文本（比如去掉 "·15薪"）
            salary = removeYearBonusText(salary);

            // 3. 如果薪资格式不符合预期（如缺少 "K" / "k"），直接返回 true，表示"薪资不符合预期"
            if (!isSalaryInExpectedFormat(salary)) {
                return true;
            }

            // 4. 进一步清理薪资文本，比如去除 "K"、"k"、"·" 等
            salary = cleanSalaryText(salary);

            // 5. 判断是 "月薪" 还是 "日薪"
            String jobType = detectJobType(salary);
            salary = removeDayUnitIfNeeded(salary); // 如果是按天，则去除 "元/天"

            // 6. 解析薪资范围并检查是否超出预期
            Integer[] jobSalaryRange = parseSalaryRange(salary);
            return isSalaryOutOfRange(jobSalaryRange,
                    getMinimumSalary(expectedSalary),
                    getMaximumSalary(expectedSalary),
                    jobType);

        } catch (Exception e) {
            log.error("岗位薪资获取异常！薪资文本【{}】,异常信息【{}】", salary, e.getMessage(), e);
            // 出错时，您可根据业务需求决定返回 true 或 false
            // 这里假设出错时无法判断，视为不满足预期 => 返回 true
            return true;
        }
    }

    /**
     * 是否存在有效的期望薪资范围
     */
    private boolean hasExpectedSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty();
    }

    /**
     * 去掉年终奖信息，如 "·15薪"、"·13薪"。
     */
    private String removeYearBonusText(String salary) {
        if (salary.contains("薪")) {
            // 使用正则去除 "·任意数字薪"
            return salary.replaceAll("·\\d+薪", "");
        }
        return salary;
    }

    /**
     * 判断是否是按天计薪，如发现 "元/天" 则认为是日薪
     */
    private String detectJobType(String salary) {
        if (salary.contains("元/天")) {
            return "day";
        }
        return "mouth";
    }

    /**
     * 如果是日薪，则去除 "元/天"
     */
    private String removeDayUnitIfNeeded(String salary) {
        if (salary.contains("元/天")) {
            return salary.replaceAll("元/天", "");
        }
        return salary;
    }

    private Integer getMinimumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty() ? expectedSalary.get(0) : null;
    }

    private Integer getMaximumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && expectedSalary.size() > 1 ? expectedSalary.get(1) : null;
    }

    private boolean isSalaryInExpectedFormat(String salaryText) {
        return salaryText.contains("K") || salaryText.contains("k") || salaryText.contains("元/天");
    }

    private String cleanSalaryText(String salaryText) {
        salaryText = salaryText.replace("K", "").replace("k", "");
        int dotIndex = salaryText.indexOf('·');
        if (dotIndex != -1) {
            salaryText = salaryText.substring(0, dotIndex);
        }
        return salaryText;
    }

    private boolean isSalaryOutOfRange(Integer[] jobSalary, Integer miniSalary, Integer maxSalary,
                                       String jobType) {
        if (jobSalary == null) {
            return true;
        }
        if (miniSalary == null) {
            return false;
        }
        if (Objects.equals("day", jobType)) {
            // 期望薪资转为平均每日的工资
            maxSalary = BigDecimal.valueOf(maxSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
            miniSalary = BigDecimal.valueOf(miniSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
        }
        // 如果职位薪资下限低于期望的最低薪资，返回不符合
        if (jobSalary[1] < miniSalary) {
            return true;
        }
        // 如果职位薪资上限高于期望的最高薪资，返回不符合
        return maxSalary != null && jobSalary[0] > maxSalary;
    }

    public boolean containsDeadStatus(String activeTimeText, List<String> deadStatus) {
        for (String status : deadStatus) {
            if (activeTimeText.contains(status)) {
                return true;// 一旦找到包含的值，立即返回 true
            }
        }
        return false;// 如果没有找到，返回 false
    }

    /** AI 生成结果：skipCurrentJob=true 表示只跳过当前岗位，不影响同企业的其他岗位。 */
    public record AiMessageDecision(boolean skipCurrentJob, String message) {}

    /** 最终打招呼文案决策结果（供定制开场白直发与常规打招呼共用，公开便于单测断言优先级）。 */
    public record DeliveryGreetingDecision(boolean skipCurrentJob, String message, boolean usedCustomGreeting) {}

    public static DeliveryGreetingDecision resolveDeliveryGreeting(
            boolean repeatChat,
            String repeatMessage,
            String customGreeting,
            boolean shouldInvokeRuntimeAi,
            java.util.function.Supplier<AiMessageDecision> runtimeAiSupplier,
            String defaultSayHi
    ) {
        if (customGreeting != null && !customGreeting.isBlank()) {
            return new DeliveryGreetingDecision(false, customGreeting.trim(), true);
        }
        if (repeatChat) {
            return new DeliveryGreetingDecision(false, repeatMessage, false);
        }
        if (shouldInvokeRuntimeAi && runtimeAiSupplier != null) {
            AiMessageDecision decision = runtimeAiSupplier.get();
            if (decision != null && decision.skipCurrentJob()) {
                return new DeliveryGreetingDecision(true, null, false);
            }
            if (decision != null && decision.message() != null && !decision.message().isBlank()) {
                return new DeliveryGreetingDecision(false, decision.message(), false);
            }
        }
        return new DeliveryGreetingDecision(false, defaultSayHi, false);
    }

    private static final int MAX_GREETING_INTRODUCE_CHARS = 2400;

    /**
     * 构造发送给外部 AI 模型的打招呼提示词（公开便于单测直接断言外发脱敏结果）。
     */
    public static String buildSanitizedAiGreetingPrompt(
            String rawIntroduce,
            String promptTemplate,
            String keyword,
            String jobName,
            String jd,
            String fallbackSayHi
    ) {
        String sanitizedIntroduce = ResumeSanitizer.sanitizeForExternalAi(rawIntroduce);
        if (sanitizedIntroduce.length() > MAX_GREETING_INTRODUCE_CHARS) {
            sanitizedIntroduce = sanitizedIntroduce.substring(0, MAX_GREETING_INTRODUCE_CHARS) + "…";
        }
        String sanitizedFallback = ResumeSanitizer.sanitizeForExternalAi(fallbackSayHi);
        if (promptTemplate != null && !promptTemplate.isBlank()) {
            return String.format(promptTemplate, sanitizedIntroduce, keyword, jobName, jd, sanitizedFallback);
        }
        return buildDefaultPrompt(sanitizedIntroduce, keyword, jobName, jd, sanitizedFallback);
    }

    private AiMessageDecision generateAiMessage(
            String keyword,
            String jobName,
            String jd,
            ResumeResolutionService.ResolvedResumeSnapshot snapshot,
            String fallbackSayHi
    ) {
        try {
            AiEntity aiConfig = aiService.getAiConfig();
            String rawIntroduce = snapshot != null
                    ? snapshot.aiBackgroundIntroduce()
                    : (aiConfig != null ? aiConfig.getIntroduce() : null);
            String prompt = aiConfig != null ? aiConfig.getPrompt() : null;
            String requestMessage = buildSanitizedAiGreetingPrompt(rawIntroduce, prompt, keyword, jobName, jd, fallbackSayHi);
            String result = aiService.sendRequest(requestMessage);
            if (result == null || result.isBlank()) {
                return new AiMessageDecision(false, fallbackSayHi);
            }
            if (isAiRejectResponse(result)) {
                return new AiMessageDecision(true, null);
            }
            return new AiMessageDecision(false, result);
        } catch (Exception e) {
            log.warn("AI请求失败，使用原有打招呼语: {}", e.getMessage());
            return new AiMessageDecision(false, fallbackSayHi);
        }
    }

    /**
     * 只把独立的 false（允许引号、反引号和常见句末标点）识别为拒绝，
     * 避免正常招呼语中偶然出现 false 字样时误跳过企业。
     */
    public static boolean isAiRejectResponse(String result) {
        return result != null
                && result.trim().matches("(?i)^[*`'\"\\s]*false[*`'\"。.!！\\s]*$");
    }

    private static String buildDefaultPrompt(String introduce, String keyword, String jobName, String jd,
                                             String fallbackSayHi) {
        return "请基于以下信息生成简洁友好的中文打招呼语，不超过60字：\n" +
                "个人介绍：" + introduce + "\n" +
                "关键词：" + keyword + "\n" +
                "职位名称：" + jobName + "\n" +
                "职位描述：" + jd + "\n" +
                "参考语：" + fallbackSayHi;
    }

    private Integer[] parseSalaryRange(String salaryText) {
        try {
            return Arrays.stream(salaryText.split("-")).map(s -> s.replaceAll("[^0-9]", "")) // 去除非数字字符
                    .map(Integer::parseInt) // 转换为Integer
                    .toArray(Integer[]::new); // 转换为Integer数组
        } catch (Exception e) {
            log.error("薪资解析异常！{}", e.getMessage(), e);
        }
        return null;
    }

    /** wait_time 没配或配得不合法时用的秒数 */
    private static final int DEFAULT_WAIT_TIME_SECONDS = 10;

    /**
     * 取配置里的 wait_time（秒），非法值一律退回默认值。
     */
    private int resolveWaitTimeSeconds() {
        try {
            String raw = config == null ? null : config.getWaitTime();
            if (raw != null && !raw.isBlank()) {
                int parsed = Integer.parseInt(raw.trim());
                if (parsed > 0) {
                    return parsed;
                }
            }
        } catch (NumberFormatException ignored) {
            // 配置里塞了非数字，用默认值
        }
        return DEFAULT_WAIT_TIME_SECONDS;
    }

    /**
     * 每处理完一个岗位后的停顿。
     * <p>
     * 上一轮实测 7 分钟连刷 297 个岗位详情，直接把 Boss 风控触发了，
     * 后续关键词全部被弹到安全验证页。这里按 wait_time 降速：
     * 正常模式在 [wait_time/2, wait_time] 之间随机，避免固定节奏本身成为特征；
     * 调试模式固定用最大值 wait_time，方便观察。
     */
    private void pauseBetweenJobs() {
        int waitTime = resolveWaitTimeSeconds();
        int seconds;
        if (Boolean.TRUE.equals(config.getDebugger())) {
            seconds = waitTime;
        } else {
            int min = Math.max(1, waitTime / 2);
            seconds = min >= waitTime ? waitTime
                    : ThreadLocalRandom.current().nextInt(min, waitTime + 1);
        }
        log.debug("岗位间停顿 {} 秒（wait_time={}，debugger={}）", seconds, waitTime, config.getDebugger());
        PlaywrightUtil.sleep(seconds);
    }

    /**
     * 判断是不是 Boss 的安全验证页。
     * <p>
     * 实测密集遍历后会被弹到 /web/passport/zp/verify.html（极验滑块，页面上是
     * div.geetest_success_correct 那一套），而原来的判断只认 verify-slider，
     * 导致真正遇到验证时程序把关键词当失败跳过，人也不知道要去过验证。
     */
    private static boolean isSecurityVerifyUrl(String url) {
        if (url == null) {
            return false;
        }
        return url.contains("/web/user/safe/verify-slider")
                || url.contains("/web/passport/zp/verify")
                || url.contains("/web/passport/zp/security")
                || url.contains("security-check");
    }

    /**
     * 判断当前安全验证触发次数是否应立即触发熔断保护：
     * - 增量快扫（MONITOR_SCAN）：第 1 次立即熔断暂停；
     * - 深度建库（FULL_DELIVERY）：第 1 次允许人工过验证，单轮累计第 2 次立即熔断中止以防账号持续撞风控。
     */
    public static boolean shouldTripVerifyCircuitBreaker(ExecutionMode mode, int verifyHitsInRun) {
        if (mode == ExecutionMode.MONITOR_SCAN) {
            return verifyHitsInRun >= 1;
        }
        return verifyHitsInRun >= com.zeqi.worker.utils.CollectionLimitPolicy.FULL_MODE_VERIFY_CIRCUIT_BREAKER_THRESHOLD;
    }

    private void persistActiveCursorCheckpoint() {
        if (activeCursorScope != null && bossService != null) {
            try {
                bossService.setDetailCursor(activeCursorScope, activeCardCursorIndex);
            } catch (Throwable ignore) {}
        }
    }

    private void waitForSliderVerify(Page page) {
        hitSecurityVerify = true;
        int verifyHits = securityVerifyHitsInRun.incrementAndGet();

        if (shouldTripVerifyCircuitBreaker(executionMode, verifyHits)) {
            persistActiveCursorCheckpoint();
            if (executionMode == ExecutionMode.MONITOR_SCAN) {
                Bot.sendBossSecurityAlert("请在本机浏览器完成安全验证。本轮增量快扫/定时监控已暂停，验证后可点击「增量快扫」恢复。");
                throw new SecurityVerifyPausedException("监控模式遇到Boss安全校验，自动暂停");
            }
            String reason = "深度建库模式本轮已累计触发 " + verifyHits + " 次Boss安全校验，已自动熔断暂停并保留断点，请在浏览器完成验证后稍后再续采";
            Bot.sendBossSecurityAlert(reason);
            throw new SecurityVerifyPausedException(reason);
        }

        Bot.sendBossSecurityAlert("请在本机浏览器完成安全验证。深度建库任务最多等待 5 分钟，验证后自动继续（若本轮再次触发将自动熔断保护账号）。");

        // 手动深度模式首次验证：轮询检测页面是否已离开验证页（避免 System.in.read() 阻塞后台 Web 线程）
        long start = System.currentTimeMillis();
        if (progressCallback != null) {
            progressCallback.accept("请手动完成Boss直聘滑块验证，通过后将自动继续（若本轮再次触发将自动熔断）...", 0, 0);
        }
        while (true) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                persistActiveCursorCheckpoint();
                throw new SecurityVerifyPausedException("用户在滑块验证期间取消任务");
            }
            String url = safePageUrl(page);
            if (!isSecurityVerifyUrl(url)) {
                log.info("检测到已离开安全验证页，继续执行任务，当前页面: {}", url);
                hitSecurityVerify = false;
                PlaywrightUtil.sleep(2);
                return;
            }
            if ((System.currentTimeMillis() - start) > 5 * 60 * 1000) {
                persistActiveCursorCheckpoint();
                throw new SecurityVerifyPausedException("滑块验证超时（超过5分钟）");
            }
            page.waitForTimeout(2_000);
        }
    }


    private boolean isLoginRequired() {
        try {
            Locator buttonLocator = page.locator(LOGIN_BTNS);
            if (buttonLocator.count() > 0 && buttonLocator.textContent().contains("登录")) {
                return true;
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception loginProbeError) {
            try {
                page.locator(PAGE_HEADER).waitFor();
                Locator errorLoginLocator = page.locator(ERROR_PAGE_LOGIN);
                if (errorLoginLocator.count() > 0) {
                    errorLoginLocator.click();
                }
                return true;
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception ex) {
                log.info("没有出现403访问异常");
            }
            log.info("cookie有效，已登录...");
            return false;
        }
        return false;
    }

}
