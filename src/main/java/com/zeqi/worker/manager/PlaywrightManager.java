package com.zeqi.worker.manager;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.diagnostics.DiagnosticLogSanitizer;
import com.zeqi.application.entity.CookieEntity;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.ConfigService.BrowserSettingsSnapshot;
import com.zeqi.application.service.CookieService;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserEngineMode;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserProxyMode;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserSource;
import com.zeqi.worker.manager.BrowserLauncherResolver.ResolvedBrowser;
import com.microsoft.playwright.*;
import com.microsoft.playwright.options.Cookie;
import com.microsoft.playwright.options.WaitUntilState;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitForSelectorState;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Playwright管理器
 * Spring管理的单例Bean，采用按需懒启动 + 单平台按需开页：
 * 启动应用时不自动弹抓岗浏览器，仅在用户触发登录/抓取/投递某平台时才拉起浏览器并打开对应平台标签页。
 */
@Slf4j
@Getter
@Component
@Lazy
public class PlaywrightManager {

    // Playwright实例
    private Playwright playwright;

    // 用持久化上下文启动后没有独立的 Browser 对象，context 本身就代表这个浏览器

    // 浏览器是否已经关闭（用户手动关窗口、Chrome 崩溃等）。
    // 不检测的话：字段还都非空，isInitialized() 依旧返回 true，
    // 但任何页面操作都会抛 TargetClosedError，投递任务随即卡死、按钮再点毫无反应。
    private volatile boolean browserClosed = false;

    // 浏览器上下文（所有平台共享，在同一个窗口中打开多个标签页）
    private BrowserContext context;

    // CDP 接管模式下拉起的浏览器子进程（如 Ego Lite）。普通 launchPersistentContext
    // 由 Playwright 自己托管进程，这里为 null；CDP 模式下必须由我们负责收尸，否则会留僵尸。
    private Process cdpLaunchedProcess;

    // CDP 接管模式下 attach 到的 Browser 对象，关闭时优先走它
    private Browser cdpAttachedBrowser;

    // Boss直聘页面
    private Page bossPage;

    // 猎聘页面
    private Page liepinPage;

    // 51job页面（预留）
    private Page job51Page;

    // 智联招聘页面（预留）
    private Page zhilianPage;

    // 外聘网页面（出海/海外招聘，登录后采集）
    private Page wpinPage;

    // 登录状态追踪（平台 -> 是否已登录）
    private final Map<String, Boolean> loginStatus = new ConcurrentHashMap<>();
    private final Object loginStatusLock = new Object();

    // 已初始化的平台标签页集合（按需单平台创建，不再一次性弹 4 个标签页）
    private final Set<String> initializedPlatforms = ConcurrentHashMap.newKeySet();

    // 当前正在初始化中的平台集合（仅在初始化进行中时 isLoginChecked 返回 false）
    private final Set<String> initializingPlatforms = ConcurrentHashMap.newKeySet();

    // 主动退出或开始重新登录后，需要在浏览器里看到新凭证才恢复在线。
    private final Set<String> explicitlyLoggedOutPlatforms = ConcurrentHashMap.newKeySet();
    private final Set<String> loggingOutPlatforms = ConcurrentHashMap.newKeySet();
    // 含 UNKNOWN_REJECTED_AUTH 表示未能读取旧凭证，需通过主动登录清 Cookie 后恢复；
    // 空集合表示读取成功且失效时浏览器已无旧鉴权 Cookie，此后任意新颁发的有效凭证均可自动恢复在线。
    private static final String UNKNOWN_REJECTED_AUTH = "*";
    static final String CONFIG_KEY_PENDING_COOKIE_CLEAR = "PENDING_COOKIE_CLEAR_PLATFORMS_JSON";
    static final String CONFIG_KEY_PENDING_PROFILE_COOKIE_CLEARS = "PENDING_OTHER_PROFILE_COOKIE_CLEARS_JSON";
    private final Map<String, Set<String>> rejectedAuthCookieIds = new ConcurrentHashMap<>();
    private final Object pendingCookieClearLock = new Object();
    private volatile Set<String> pendingCookieClearPlatforms;

    // 正在扫码/验证登录中的平台交互窗口截止时间戳（用于后台自动同步顺延避让，避免 newPage() 抢走登录页焦点）
    private static final long LOGIN_INTERACTION_WINDOW_MS = 90_000L;
    private final Map<String, Long> loginWindowUntilMs = new ConcurrentHashMap<>();

    // 持久化上下文启动时自带的空白页：创建第一个业务页后立即关闭，避免空白页长期挂起 CDP
    private final List<Page> startupBlankPages = new ArrayList<>();

    // 当前拉起浏览器所使用的实际来源、路径、版本、代理模式与隔离 Profile 目录（供设置页与诊断面板展示）
    private volatile ActiveBrowserSession activeBrowserSession;
    private volatile Set<String> activeProfilePendingClears = Set.of();
    private volatile String expectedCloseReason;
    private final Map<String, Long> lastApiAnomalyThrottleMs = new ConcurrentHashMap<>();

    // 登录状态监听器
    private final List<Consumer<LoginStatusChange>> loginStatusListeners = new CopyOnWriteArrayList<>();

    // 控制是否暂停对bossPage的后台监控，避免与任务执行并发访问同一页面
    private volatile boolean bossMonitoringPaused = false;
    // 控制是否暂停对liepinPage的后台监控
    private volatile boolean liepinMonitoringPaused = false;

    // 控制是否暂停对51jobPage的后台监控
  private volatile boolean job51MonitoringPaused = false;

    // 控制是否暂停对zhilianPage的后台监控
    private volatile boolean zhilianMonitoringPaused = false;

    // 控制是否暂停对wpinPage的后台监控
    private volatile boolean wpinMonitoringPaused = false;

    // 智联登录探测诊断日志去重键（仅在页面/探测态变化时记一条无敏感信息的汇总日志）
    private volatile String lastZhilianDiagKey = "";

    // 默认超时时间（毫秒）
  private static final int DEFAULT_TIMEOUT = 30000;

    // Playwright调试端口
    private static final int CDP_PORT = 7866;

    // 登录状态探针的超时（毫秒）。探针失败只代表"没看到"，绝不能拖住主流程
    private static final double LOCATOR_PROBE_TIMEOUT = 5000;
    private static final double BOSS_LOGIN_PROBE_TIMEOUT = 300;

    // waitForLoadState 的超时（毫秒）。
    // Boss / 智联都是 SPA + WebSocket 长连接（cookie 里就有 ws.zhipin.com），
    // NETWORKIDLE 可能永远等不到。不给超时会直接把线程挂死 —— 而且"卡住"不是异常，
    // 外面包多少层 try/catch 都没用，实测把初始化卡了两分钟以上还在等。
    private static final double LOAD_STATE_TIMEOUT = 10_000;

    // 各平台真实登录态 Cookie 白名单（严禁把匿名统计/风控指纹 Cookie 如 Hm_lvt_*、sensorsdata*、guid 误判为已存登录凭证）
    private static final Set<String> BOSS_LOGIN_COOKIES = Set.of("bst", "wt2", "zp_at", "geek_zp_token");
    private static final Set<String> ZHILIAN_LOGIN_COOKIES = Set.of("at", "rt");
    private static final Set<String> LIEPIN_LOGIN_COOKIES = Set.of("lt_auth", "UniqueKey");
    private static final Set<String> JOB51_DIRECT_LOGIN_COOKIES = Set.of("userid", "cusername", "ps");

    // 平台URL常量
    private static final String BOSS_URL = "https://www.zhipin.com";
    // 初始化时打开的落地页。
    // 不要用首页：实测 navigate("https://www.zhipin.com") 要 60 秒才回来，页面标签一直转圈，
    // 期间任何 evaluate / locator 调用都会无限期阻塞（这两个 API 都没有默认超时），
    // 表现就是启动奇慢、投递卡死、管理页面点按钮没反应。
    // 岗位列表页在同一个浏览器里秒开，用它作为落地页。
    private static final String BOSS_ENTRY_URL = "https://www.zhipin.com/web/geek/jobs";
    private static final String LIEPIN_URL = "https://www.liepin.com";
    private static final String LIEPIN_LOGIN_URL = "https://www.liepin.com/login";
    private static final String JOB51_URL = "https://www.51job.com";
    private static final String JOB51_LOGIN_URL = "https://login.51job.com/login.php";
    private static final String ZHILIAN_URL = "https://www.zhaopin.com";
    private static final String ZHILIAN_LOGIN_URL = "https://passport.zhaopin.com/login";
    private static final String WPIN_URL = "https://www.wpinjobs.com/home/jobs/jobs_list.htm";
    private static final String WPIN_LOGIN_URL = "https://www.wpinjobs.com/members/login.htm";
    // 严格限定智联 Passport 登录面板/扫码登录组件，绝不匹配页面常驻的 APP/小程序下载二维码（div[class*='qrcode'] / img[src*='qrcode']）
    private static final String ZHILIAN_LOGIN_PANEL_SELECTOR =
            "div.zppp-panel-normal-bar__img, "
                    + ".zppp-panel-qrcode-bar__triangle, "
                    + ".zppp-panel-qrcode, "
                    + ".zppp-panel-wrapper, "
                    + ".zppp-submit, "
                    + "div.passport-login, "
                    + "#J_loginWrap";
    private static final String ZHILIAN_LOGGED_IN_USER_SELECTOR =
            ".home-header__c-login, [class*='home-header__c-login'], "
                    + ".home-header__user, .home-header__user-name, "
                    + ".zp-welcome__username, .zp-header__user, .header-user-info, "
                    + ".home-header [class*='avatar'], .home-header [class*='user']";
    private static final String BOSS_DOMAIN = "zhipin.com";
    private static final String LIEPIN_DOMAIN = "liepin.com";
    private static final String JOB51_DOMAIN = "51job.com";
    private static final String ZHILIAN_DOMAIN = "zhaopin.com";
    private static final String WPIN_DOMAIN = "wpinjobs.com";
    // 降噪：51job Cookie保存日志节流状态

    // 全平台关键鉴权 Cookie 轮换同步状态（仅存 SHA-256 摘要，绝不记录明文 Cookie）
    private static final long COOKIE_ROTATION_SYNC_MIN_INTERVAL_MS = 60_000L;
    private final Map<String, String> lastSavedAuthCookieHash = new ConcurrentHashMap<>();
    private final Map<String, Long> lastCookieRotationSyncMs = new ConcurrentHashMap<>();

    @Autowired
    private CookieService cookieService;

    @Autowired(required = false)
    private ConfigService configService;

    @Autowired(required = false)
    private ZeQiRuntimeProperties runtimeProperties;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private BrowserDiagnosticsService diagnosticsService;

    private ZeQiRuntimeProperties getRuntimeProperties() {
        return runtimeProperties != null ? runtimeProperties : new ZeQiRuntimeProperties();
    }

    public Path getUserDataDir() {
        ActiveBrowserSession session = activeBrowserSession;
        if (session != null) {
            return session.profileDir();
        }
        return resolveConfiguredBrowserCandidates().stream()
                .findFirst()
                .map(this::previewProfileDirectory)
                .orElseGet(() -> getRuntimeProperties().resolveBrowserDataDir());
    }

    public String previewBrowserProfileDirName(ResolvedBrowser browser) {
        return previewProfileDirectory(browser).getFileName().toString();
    }

    private Path previewProfileDirectory(ResolvedBrowser browser) {
        try {
            return BrowserProfileState.profileDirectory(getRuntimeProperties(), browser, false);
        } catch (IOException e) {
            return getRuntimeProperties().resolveDataRoot().resolve(browser.profileDirName());
        }
    }

    private BrowserSettingsSnapshot getConfiguredBrowserSettings() {
        if (configService == null) {
            return ConfigService.DEFAULT_BROWSER_SETTINGS;
        }
        try {
            return Objects.requireNonNullElse(configService.getBrowserSettingsSnapshot(), ConfigService.DEFAULT_BROWSER_SETTINGS);
        } catch (Exception e) {
            log.debug("读取浏览器配置失败，使用默认策略");
            return ConfigService.DEFAULT_BROWSER_SETTINGS;
        }
    }

    public List<ResolvedBrowser> resolveConfiguredBrowserCandidates() {
        BrowserSettingsSnapshot settings = getConfiguredBrowserSettings();
        return BrowserLauncherResolver.resolveBrowserCandidates(
                getRuntimeProperties(), settings.engineMode(), settings.customPath()
        );
    }

    public record ActiveBrowserSession(
            ResolvedBrowser browser, Path profileDir, BrowserProxyMode proxyMode, String version,
            BrowserSettingsSnapshot launchConfigSnapshot, boolean fellBack
    ) {}

    public ActiveBrowserSession getActiveBrowserSession() {
        return activeBrowserSession;
    }

    public ResolvedBrowser getActiveBrowser() {
        ActiveBrowserSession session = activeBrowserSession;
        return session != null ? session.browser() : null;
    }

    public String getActiveBrowserDescription() {
        ActiveBrowserSession session = activeBrowserSession;
        if (session == null) {
            return null;
        }
        String label = session.browser().source().getLabel();
        return session.version() != null ? label + " " + session.version() : label;
    }

    public String getActiveBrowserSource() {
        ResolvedBrowser resolved = getActiveBrowser();
        return resolved != null ? resolved.source().name() : null;
    }

    public String getActiveBrowserVersion() {
        ActiveBrowserSession session = activeBrowserSession;
        return session != null ? session.version() : null;
    }

    public BrowserLauncherResolver.BrowserProxyMode getActiveProxyMode() {
        ActiveBrowserSession session = activeBrowserSession;
        return session != null ? session.proxyMode() : null;
    }

    public String getActiveProfileDirName() {
        ActiveBrowserSession session = activeBrowserSession;
        return session != null ? session.profileDir().getFileName().toString() : null;
    }

    /**
     * 检查当前是否有采集、同步、登录或退出任务正在占用受控浏览器。
     */
    public String getBrowserBusyReason() {
        if (monitorCoordinator != null) {
            String activePlatform = monitorCoordinator.getActiveBrowserPlatform();
            if (activePlatform != null && !activePlatform.isBlank()) {
                return "当前正在执行「" + com.zeqi.application.scoring.dto.ScoringModels.platformLabel(activePlatform) + "」采集或同步任务";
            }
            if (monitorCoordinator.isMaintenanceFrozen() || monitorCoordinator.isBrowserMaintenanceLocked()) {
                return "当前正在执行系统维护或浏览器重启";
            }
        }
        if (playwrightQueueDepth.get() > 0) {
            return "当前有浏览器操作任务正在排队或执行中";
        }
        if (!initializingPlatforms.isEmpty()) {
            return "正在初始化招聘平台页面";
        }
        if (!loggingOutPlatforms.isEmpty()) {
            return "正在退出招聘平台登录态";
        }
        if (isAnyPlatformLoggingIn()) {
            return "正在等待扫码或完成登录验证";
        }
        return null;
    }

    public record RestartBrowserResult(boolean restarted, boolean wasRunning, String message) {
    }

    /**
     * 安全重启采集浏览器：仅当无采集/投递/同步任务占用时优雅关闭旧上下文，下次操作按新内核与代理配置生效。
     */
    public RestartBrowserResult restartBrowserIfIdle() {
        String busyReason = getBrowserBusyReason();
        if (busyReason != null) {
            throw new IllegalStateException(busyReason + "，请等待任务完成后再重启采集浏览器");
        }
        boolean locked = false;
        if (monitorCoordinator != null) {
            locked = monitorCoordinator.tryAcquireBrowserMaintenanceLock();
            if (!locked) {
                throw new IllegalStateException("当前有平台任务正在占用采集浏览器，请等待完成后再重启");
            }
        }
        try {
            if (!isInitialized()) {
                return new RestartBrowserResult(false, false, "采集浏览器当前处于待命状态，新配置将在下次启动时自动生效");
            }
            if (playwrightQueueDepth.get() > 0 || !initializingPlatforms.isEmpty() || !loggingOutPlatforms.isEmpty()) {
                throw new IllegalStateException("当前有浏览器操作任务正在执行，请稍后再试");
            }
            runOnPlaywright(() -> {
                if (!isInitialized()) {
                    return;
                }
                if (isAnyPlatformLoggingIn()) {
                    throw new IllegalStateException("正在等待扫码或完成登录验证，请登录后再重启");
                }
                // 关闭前先尽力将已在线平台的最新轮换 Cookie 回写 SQLite，切核首次启动即可无缝补注
                for (String platform : new ArrayList<>(initializedPlatforms)) {
                    if (Boolean.TRUE.equals(loginStatus.get(platform))) {
                        try {
                            syncAuthCookiesIfRotated(platform, "pre-restart backup", false, true);
                        } catch (Exception ignored) {
                        }
                    }
                }
                expectedCloseReason = "MANUAL_RESTART";
                resetDeadBrowserStateOnPlaywrightThread();
                expectedCloseReason = null;
            });
            recordDiagnostic("system", BrowserDiagnosticsService.CAT_BROWSER_CLOSED, "INFO",
                    "MANUAL_RESTART", "用户主动重启采集浏览器以应用新内核或代理配置",
                    Map.of("reason", "MANUAL_RESTART"));
            return new RestartBrowserResult(true, true, "已安全关闭旧的采集浏览器，下次登录、扫描或打开原页时将自动按新配置启动");
        } finally {
            if (locked && monitorCoordinator != null) {
                monitorCoordinator.releaseBrowserMaintenanceLock();
            }
        }
    }

    private <T> T withForegroundBrowserOperation(java.util.function.Supplier<T> operation) {
        PlatformMonitorCoordinator coordinator = monitorCoordinator;
        if (coordinator != null && !coordinator.tryBeginForegroundBrowserOperation()) {
            throw new IllegalStateException("采集浏览器正在维护，请稍后重试");
        }
        try {
            return operation.get();
        } finally {
            if (coordinator != null) {
                coordinator.endForegroundBrowserOperation();
            }
        }
    }

    public Set<String> getActivePlatforms() {
        return Collections.unmodifiableSet(initializedPlatforms);
    }

    // ------------------------------------------------------------------
    // Playwright 单线程调度
    //
    // Playwright Java 不是线程安全的：Playwright 对象以及由它创建的所有对象，
    // 都必须在创建它的那个线程上调用。这个项目原本同时从 main、ForkJoinPool、
    // scheduling-1、http-nio 多个线程操作同一个 BrowserContext，会随机爆出
    // "Object doesn't exist: request@/response@"，以及导航被打断的 net::ERR_ABORTED
    // （投递任务因此整个挂掉）。
    //
    // 这里把所有 Playwright 调用收敛到一个专用线程上串行执行。
    // ------------------------------------------------------------------
    private static final String PW_THREAD_NAME = "playwright-thread";

    private final ExecutorService playwrightExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, PW_THREAD_NAME);
        thread.setDaemon(true);
        return thread;
    });

    // 排队中 + 执行中的任务数，给定时监控做"忙就跳过"判断，避免任务堆积
    private final AtomicInteger playwrightQueueDepth = new AtomicInteger();
    private final Object playwrightSubmissionLock = new Object();

    private <T> Future<T> submitPlaywrightTask(Callable<T> task, boolean onlyIfIdle) {
        synchronized (playwrightSubmissionLock) {
            if (onlyIfIdle) {
                if (!playwrightQueueDepth.compareAndSet(0, 1)) return null;
            } else {
                playwrightQueueDepth.incrementAndGet();
            }
            try {
                return playwrightExecutor.submit(() -> {
                    try {
                        return task.call();
                    } finally {
                        playwrightQueueDepth.decrementAndGet();
                    }
                });
            } catch (RejectedExecutionException e) {
                playwrightQueueDepth.decrementAndGet();
                throw e;
            }
        }
    }

    /** 当前是否已经在 Playwright 线程上（嵌套调用要就地执行，否则自己等自己会死锁） */
    private boolean onPlaywrightThread() {
        return PW_THREAD_NAME.equals(Thread.currentThread().getName());
    }

    /**
     * 在 Playwright 专用线程上执行并等待结果。已经在该线程上时就地执行。
     */
    public <T> T callOnPlaywright(Callable<T> task) {
        if (onPlaywrightThread()) {
            try {
                return task.call();
            } catch (Exception e) {
                throw toRuntime(e);
            }
        }
        try {
            return submitPlaywrightTask(task, false).get();
        } catch (ExecutionException e) {
            throw toRuntime(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("等待Playwright任务被中断", e);
        }
    }

    /**
     * 在任务交还浏览器前处理结果中的明确登录失效信号。
     */
    public <T> T callTrackingLoginExpiry(String platform, Callable<T> task, Predicate<T> loginExpired) {
        return callOnPlaywright(() -> {
            T result = task.call();
            if (result != null && loginExpired.test(result)) {
                markLoginExpired(platform);
            }
            return result;
        });
    }

    /**
     * 在 Playwright 专用线程上执行并等待完成。
     */
    public void runOnPlaywright(Runnable task) {
        callOnPlaywright(() -> {
            task.run();
            return null;
        });
    }

    /**
     * 给定时监控用：Playwright 线程正忙（比如正在跑投递）时直接跳过这一轮，
     * 不排队、不阻塞调度线程。
     *
     * @return 是否真的提交了任务
     */
    public boolean tryRunOnPlaywright(Runnable task) {
        try {
            return submitPlaywrightTask(() -> {
                try {
                    task.run();
                } catch (Exception e) {
                    log.debug("Playwright后台任务异常: {}", e.getMessage());
                }
                return null;
            }, true) != null;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    /**
     * 启动前清理持久化 profile 的异常状态：
     * 1. 把"上次崩溃退出"标记改回 Normal，避免 Chrome 弹"要恢复页面吗？"模态框挂死 CDP；
     * 2. 若上次记录了 maximized=true，则重置为 false，避免每次启动强行最大化抢占全屏。
     *
     * @return profile 中是否已有可用的普通窗口位置/尺寸记录（有则沿用用户上次摆放，无则使用默认 1280×820）
     */
    private boolean sanitizeProfileState(Path userDataDir) {
        Path preferences = userDataDir.resolve("Default").resolve("Preferences");
        if (!Files.isRegularFile(preferences)) {
            return false;
        }
        boolean hasValidWindowPlacement = false;
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(preferences.toFile());
            if (!(root instanceof ObjectNode rootNode)) {
                return false;
            }
            boolean modified = false;

            JsonNode profile = rootNode.get("profile");
            if (profile instanceof ObjectNode profileNode) {
                String exitType = profileNode.path("exit_type").asText("");
                boolean exitedCleanly = profileNode.path("exited_cleanly").asBoolean(true);
                if (!"Normal".equals(exitType) || !exitedCleanly) {
                    profileNode.put("exit_type", "Normal");
                    profileNode.put("exited_cleanly", true);
                    modified = true;
                    log.info("已清除浏览器 profile 的崩溃退出标记（原 exit_type={}），避免弹出\"要恢复页面吗？\"", exitType);
                }
            }

            JsonNode browser = rootNode.get("browser");
            if (browser instanceof ObjectNode browserNode) {
                JsonNode placement = browserNode.get("window_placement");
                if (placement instanceof ObjectNode placementNode) {
                    if (placementNode.path("maximized").asBoolean(false)) {
                        placementNode.put("maximized", false);
                        modified = true;
                        log.info("已重置浏览器 profile 的最大化标记，启动时保持普通窗口");
                    }
                    int width = placementNode.path("right").asInt(0) - placementNode.path("left").asInt(0);
                    int height = placementNode.path("bottom").asInt(0) - placementNode.path("top").asInt(0);
                    hasValidWindowPlacement = width >= 400 && height >= 300;
                }
            }

            if (modified) {
                mapper.writeValue(preferences.toFile(), rootNode);
            }
        } catch (Exception e) {
            log.warn("清理 profile 启动状态失败（不影响启动）: {}", e.getMessage());
        }
        return hasValidWindowPlacement;
    }

    /** Playwright 线程上是否有前台任务在跑（投递、初始化等） */
    public boolean isPlaywrightBusy() {
        return playwrightQueueDepth.get() > 0;
    }

    private static RuntimeException toRuntime(Throwable throwable) {
        if (throwable instanceof RuntimeException runtimeException) {
            return runtimeException;
        }
        return new RuntimeException(throwable);
    }

    /**
     * 兼容旧入口：初始化抓岗浏览器并默认准备 Boss 平台标签页（不再一次性拉起 4 个平台页）。
     */
    public void init() {
        ensurePlatformReady("boss");
    }

    /**
     * 确保持久化浏览器上下文已启动（不预开业务标签页）。
     */
    public synchronized void ensureBrowserContextReady() {
        if (isInitialized()) {
            return;
        }
        runOnPlaywright(this::ensureBrowserContextReadyInternal);
    }

    /**
     * 按需确保指定平台的页面已就绪：若浏览器未启动则先按优先级链拉起，再仅打开该平台的标签页。
     */
    public synchronized void ensurePlatformReady(String platform) {
        String key = normalizePlatform(platform);
        if (isPlatformReady(key)) {
            return;
        }
        runOnPlaywright(() -> ensurePlatformReadyInternal(key, false));
    }

    /**
     * 为主动登录准备平台标签页：若本地无有效已存凭证，猎聘与 51job 直接打开官方登录页，
     * 避免冷启动时「先加载首页停留数秒 → 再强跳登录页」的两段式跳页。
     *
     * @return 是否刚执行了冷启动直达登录页
     */
    private synchronized boolean ensurePlatformReadyForLogin(String platform) {
        String key = normalizePlatform(platform);
        if (isPlatformReady(key)) {
            return false;
        }
        boolean directToLogin = ("liepin".equals(key) || "51job".equals(key) || "wpin".equals(key)) && !hasSavedSession(key);
        runOnPlaywright(() -> ensurePlatformReadyInternal(key, directToLogin));
        return directToLogin;
    }

    /**
     * 当前是否有任意平台正处于用户主动触发的扫码/验证登录窗口期内（供后台自动同步顺延避让，避免弹出临时标签页抢焦点）。
     */
    public boolean isAnyPlatformLoggingIn() {
        if (loginWindowUntilMs.isEmpty()) {
            return false;
        }
        long now = System.currentTimeMillis();
        boolean anyActive = false;
        for (Map.Entry<String, Long> entry : new ArrayList<>(loginWindowUntilMs.entrySet())) {
            String key = entry.getKey();
            Long until = entry.getValue();
            if (until == null || until <= now || isLoggedIn(key)) {
                loginWindowUntilMs.remove(key, until);
                continue;
            }
            if (isPlatformReady(key) || initializingPlatforms.contains(key)) {
                anyActive = true;
            } else {
                loginWindowUntilMs.remove(key, until);
            }
        }
        return anyActive;
    }

    void markLoginInteractionActive(String platform) {
        if (platform == null || platform.isBlank()) return;
        try {
            String key = normalizePlatform(platform);
            loginWindowUntilMs.put(key, System.currentTimeMillis() + LOGIN_INTERACTION_WINDOW_MS);
        } catch (IllegalArgumentException ignored) {
        }
    }

    void clearLoginInteraction(String platform) {
        if (platform == null || platform.isBlank()) return;
        try {
            loginWindowUntilMs.remove(normalizePlatform(platform));
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void bringPageToFront(Page page) {
        if (page == null) return;
        page.bringToFront();
    }

    public boolean isPlatformReady(String platform) {
        if (!isInitialized()) {
            return false;
        }
        String key = normalizePlatform(platform);
        if (!initializedPlatforms.contains(key)) {
            return false;
        }
        Page page = getPlatformPage(key);
        try {
            return page != null && !page.isClosed();
        } catch (Exception e) {
            return false;
        }
    }

    private void ensureBrowserContextReadyInternal() {
        if (isInitialized()) {
            return;
        }
        resetDeadBrowserStateOnPlaywrightThread();

        BrowserSettingsSnapshot settings = getConfiguredBrowserSettings();
        BrowserEngineMode engineMode = settings.engineMode();
        BrowserProxyMode proxyMode = settings.proxyMode();
        List<BrowserLauncherResolver.ResolvedBrowser> candidates = BrowserLauncherResolver.resolveBrowserCandidates(
                getRuntimeProperties(), engineMode, settings.customPath()
        );

        log.info("========================================");
        log.info("  按需初始化抓岗浏览器引擎 (mode={}, proxy={})", engineMode, proxyMode);
        log.info("========================================");

        if (candidates.isEmpty()) {
            String message = buildMissingBrowserMessage(engineMode);
            recordDiagnostic("system", BrowserDiagnosticsService.CAT_BROWSER_FALLBACK, "ERROR",
                    "NO_BROWSER_CANDIDATE", message,
                    Map.of("engineMode", engineMode.name(), "proxyMode", proxyMode.name()));
            throw new IllegalStateException(message);
        }

        try {
            launchBrowserWithCandidatesOnPlaywrightThread(candidates, settings);
            log.info("========================================");
        } catch (Exception e) {
            resetDeadBrowserStateOnPlaywrightThread();
            log.error("✗ 抓岗浏览器引擎初始化失败: {}", e.getMessage(), e);
            if (e instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new RuntimeException("抓岗浏览器启动失败: " + e.getMessage(), e);
        }
    }

    /**
     * 按当前模式顺序依次尝试拉起候选浏览器；在非锁定模式（BUNDLED_FIRST / SYSTEM_FIRST）下，
     * 首选内核拉起失败会自动清理残余状态、记录 {@code BROWSER_FALLBACK} 并无缝回退到下一候选。
     */
    void launchBrowserWithCandidatesOnPlaywrightThread(
            List<ResolvedBrowser> candidates, BrowserSettingsSnapshot settings
    ) {
        BrowserEngineMode effectiveMode = settings.engineMode();
        BrowserProxyMode effectiveProxy = settings.proxyMode();

        Exception lastError = null;
        int maxAttempts = effectiveMode.isLockedMode() ? Math.min(1, candidates.size()) : candidates.size();
        for (int i = 0; i < maxAttempts; i++) {
            BrowserLauncherResolver.ResolvedBrowser candidate = candidates.get(i);
            long startMs = System.currentTimeMillis();
            try {
                verifyCustomBrowserTarget(candidate);
                Path candidateProfileDir = BrowserProfileState.profileDirectory(getRuntimeProperties(), candidate, true);
                Files.createDirectories(candidateProfileDir);
                boolean hasSavedWindowPlacement = sanitizeProfileState(candidateProfileDir);
                List<String> launchArgs = buildBrowserLaunchArgs(effectiveProxy, hasSavedWindowPlacement);

                BrowserContext launched = openPersistentContextCandidate(candidate, candidateProfileDir, launchArgs);
                context = launched;
                String version = readBrowserVersionSafely(launched);
                browserClosed = false;
                expectedCloseReason = null;

                attachContextCloseHandler(launched);

                startupBlankPages.clear();
                startupBlankPages.addAll(launched.pages());

                // 若上次在浏览器未启动或使用其他内核时执行过退出登录，启动后立刻清理当前 Profile 残留 Cookie
                flushPendingCookieClearsOnPlaywrightThread(candidateProfileDir);
                activeBrowserSession = new ActiveBrowserSession(
                        candidate, candidateProfileDir, effectiveProxy, version, settings, i > 0);

                long launchMs = System.currentTimeMillis() - startMs;
                log.info("✓ 抓岗浏览器已启动: {} (version={}, proxy={}, profile={}, {}ms)",
                        candidate.describe(),
                        version != null ? version : "unknown",
                        effectiveProxy,
                        candidateProfileDir,
                        launchMs);
                recordDiagnostic("system", BrowserDiagnosticsService.CAT_BROWSER_LAUNCH, "INFO",
                        "LAUNCH_OK",
                        "抓岗浏览器已启动：" + candidate.source().getLabel()
                                + (version != null ? " " + version : ""),
                        Map.of(
                                "engineMode", effectiveMode.name(),
                                "source", candidate.source().name(),
                                "version", version != null ? version : "unknown",
                                "proxyMode", effectiveProxy.name(),
                                "profileDir", candidateProfileDir.getFileName().toString(),
                                "driver", describeDriver(),
                                "launchMs", launchMs
                        ));
                return;
            } catch (Exception e) {
                lastError = e;
                resetDeadBrowserStateOnPlaywrightThread();
                BrowserLauncherResolver.ResolvedBrowser nextCandidate =
                        (i + 1 < maxAttempts) ? candidates.get(i + 1) : null;
                String fallbackSummary = nextCandidate != null
                        ? candidate.source().getLabel() + " 启动失败，自动回退至 " + nextCandidate.source().getLabel()
                        : candidate.source().getLabel() + " 启动失败，无更多可用回退内核";
                log.warn("抓岗浏览器候选 {} 启动失败: {}（{}）",
                        candidate.source().getLabel(), e.getMessage(),
                        nextCandidate != null ? "即将回退到 " + nextCandidate.source().getLabel() : "停止重试");
                Map<String, Object> meta = new java.util.LinkedHashMap<>();
                meta.put("engineMode", effectiveMode.name());
                meta.put("failedSource", candidate.source().name());
                meta.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                if (nextCandidate != null) {
                    meta.put("fallbackTarget", nextCandidate.source().name());
                }
                recordDiagnostic("system", BrowserDiagnosticsService.CAT_BROWSER_FALLBACK,
                        nextCandidate != null ? "WARN" : "ERROR",
                        nextCandidate != null ? "FALLBACK_NEXT" : "ALL_CANDIDATES_FAILED",
                        fallbackSummary, meta);
            }
        }

        String detail = lastError != null && lastError.getMessage() != null ? lastError.getMessage() : "未知原因";
        if (effectiveMode.isLockedMode()) {
            throw new IllegalStateException("所选固定浏览器内核（" + effectiveMode.getLabel()
                    + "）启动失败：" + detail + "。建议在「设置 → 外观与系统」中切回「内置浏览器优先」或「本机 Chrome / Edge 优先」");
        }
        throw new RuntimeException("抓岗浏览器启动失败（已尝试全部可用内核）：" + detail, lastError);
    }

    /**
     * 构造 Chromium 启动参数（包内可见，方便单测直接验证 DIRECT vs SYSTEM 代理行为）。
     */
    static List<String> buildBrowserLaunchArgs(
            BrowserLauncherResolver.BrowserProxyMode proxyMode,
            boolean hasSavedWindowPlacement
    ) {
        BrowserLauncherResolver.BrowserProxyMode effectiveProxy =
                proxyMode != null ? proxyMode : BrowserLauncherResolver.BrowserProxyMode.DIRECT;
        List<String> launchArgs = new ArrayList<>(List.of(
                // Patchright 会加 --disable-blink-features=AutomationControlled，
                // Chrome 因此弹"不受支持的命令行标记"黄条，用 --test-type 抑制
                "--test-type",
                // 抑制上次非正常退出后的"要恢复页面吗？"模态框，避免挂起所有 CDP 操作
                "--disable-session-crashed-bubble",
                "--hide-crash-restore-bubble",
                "--no-first-run",
                "--no-default-browser-check",
                "--disable-blink-features=AutomationControlled"
        ));
        if (effectiveProxy == BrowserLauncherResolver.BrowserProxyMode.DIRECT) {
            // 直连模式不走系统代理；SYSTEM 模式下不传禁代理参数且不覆写系统自带代理绕过表
            launchArgs.add("--no-proxy-server");
            launchArgs.add("--proxy-bypass-list=*");
        }
        if (!hasSavedWindowPlacement) {
            launchArgs.add("--window-size=1280,820");
        }
        return launchArgs;
    }

    BrowserContext openPersistentContextCandidate(
            BrowserLauncherResolver.ResolvedBrowser candidate,
            Path userDataDir,
            List<String> launchArgs
    ) {
        playwright = createPlaywright();
        log.info("✓ Playwright引擎已启动 (driver: {})", describeDriver());
        if (needsCdpAttach(candidate)) {
            return launchAndAttachOverCdp(candidate, userDataDir, launchArgs);
        }
        return playwright.chromium().launchPersistentContext(userDataDir,
                new BrowserType.LaunchPersistentContextOptions()
                        .setExecutablePath(candidate.executablePath())
                        .setHeadless(false)     // 无头必被检测
                        .setSlowMo(50)          // 放慢操作速度，便于调试
                        .setViewportSize(null)  // 不锁视口，用窗口实际大小
                        .setChromiumSandbox(true) // 不加 --no-sandbox：它本身就是自动化特征
                        .setArgs(launchArgs));
    }

    /**
     * 判断是否必须走「外部拉起 + CDP 接管」。
     *
     * <p>Ego Lite 这类 Chromium 壳在启动时会注册自己的单实例 Mach 通道
     * （{@code bootstrap_check_in com.citrolabs.ego.lite.ego-browser}），不接受 Playwright
     * 默认注入的 {@code --remote-debugging-pipe}，进程虽然起来了但管道永远不通，
     * 最终卡满 180 秒超时。对它们改成先带 {@code --remote-debugging-port} 拉起，
     * 再用 connectOverCDP 接上已开好的窗口。</p>
     *
     * <p>其它浏览器（Chrome / Edge / Chromium）不受影响，仍走原生 launchPersistentContext。</p>
     */
    static boolean needsCdpAttach(BrowserLauncherResolver.ResolvedBrowser candidate) {
        try {
            Path executable = candidate.executablePath();
            if (executable == null || executable.getFileName() == null) {
                return false;
            }
            return executable.getFileName().toString().toLowerCase(Locale.ROOT).contains("ego");
        } catch (Exception e) {
            return false;
        }
    }

    private BrowserContext launchAndAttachOverCdp(
            BrowserLauncherResolver.ResolvedBrowser candidate,
            Path userDataDir,
            List<String> launchArgs
    ) {
        // 1) 已经有一个带调试端口的 Ego Lite 在跑？直接接着用。
        //    端口是固定的，所以重启 ZeQi 也是接回同一个窗口，不会再冒出第二个。
        String existingEndpoint = fetchCdpWebSocketEndpoint(EGO_CDP_PORT);
        if (existingEndpoint != null && !existingEndpoint.isBlank()) {
            log.info("检测到已在运行的 Ego Lite（调试端口 {}），直接接管现有窗口", EGO_CDP_PORT);
            Browser existingBrowser = playwright.chromium().connectOverCDP(existingEndpoint);
            cdpAttachedBrowser = existingBrowser;
            List<BrowserContext> existing = existingBrowser.contexts();
            return existing.isEmpty() ? existingBrowser.newContext() : existing.get(0);
        }

        // 2) 没开调试端口但进程在跑（你自己手动开的），先让它退出，把 profile 和端口让出来。
        //    共用同一份 profile 是刻意的：只保留一个浏览器身份，登录态同一份。
        quitRunningEgoLiteQuietly();

        int port = EGO_CDP_PORT;
        List<String> command = new ArrayList<>();
        command.add(candidate.executablePath().toString());
        command.add("--user-data-dir=" + userDataDir.toAbsolutePath());
        command.add("--remote-debugging-port=" + port);
        command.add("--remote-allow-origins=*");
        command.addAll(launchArgs);

        Process process;
        try {
            process = new ProcessBuilder(command)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException e) {
            throw new IllegalStateException("无法启动自定义浏览器进程：" + e.getMessage(), e);
        }
        cdpLaunchedProcess = process;
        log.info("已拉起外部浏览器进程（CDP 端口 {}），等待调试接口就绪…", port);

        String wsEndpoint = null;
        long deadline = System.currentTimeMillis() + 45_000L;
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                int exitCode = -1;
                try {
                    exitCode = process.exitValue();
                } catch (Exception ignored) {
                }
                killCdpProcessQuietly();
                throw new IllegalStateException("自定义浏览器进程启动后立即退出（退出码 " + exitCode + "）");
            }
            wsEndpoint = fetchCdpWebSocketEndpoint(port);
            if (wsEndpoint != null && !wsEndpoint.isBlank()) {
                break;
            }
            try {
                Thread.sleep(300L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (wsEndpoint == null || wsEndpoint.isBlank()) {
            killCdpProcessQuietly();
            throw new IllegalStateException("自定义浏览器的调试端口在 45 秒内未就绪，无法接管窗口");
        }

        Browser attached = playwright.chromium().connectOverCDP(wsEndpoint);
        cdpAttachedBrowser = attached;
        List<BrowserContext> existingContexts = attached.contexts();
        if (!existingContexts.isEmpty()) {
            log.info("✓ 已通过 CDP 接管自定义浏览器窗口（{} 个上下文）", existingContexts.size());
            return existingContexts.get(0);
        }
        log.info("✓ 已通过 CDP 接管自定义浏览器窗口（新建上下文）");
        return attached.newContext();
    }

    /** Ego Lite 的调试端口固定，这样重启 ZeQi 后还能接回同一个窗口。 */
    private static final int EGO_CDP_PORT = 9333;

    /**
     * 让当前正在跑的 Ego Lite 退出，把资料目录和单实例名额让出来。
     * 只在本机还没有可用调试端口时才调用，正常情况下不会打断你正在用的窗口。
     */
    private static void quitRunningEgoLiteQuietly() {
        if (!isEgoLiteProcessRunning()) {
            return;
        }
        try {
            Process quit = new ProcessBuilder("osascript", "-e",
                    "tell application id \"com.citrolabs.ego.lite\" to quit")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            quit.waitFor(8, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        for (int i = 0; i < 20; i++) {
            if (!isEgoLiteProcessRunning()) {
                return;
            }
            try {
                Thread.sleep(300L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        try {
            Process force = new ProcessBuilder("pkill", "-f", "ego lite.app/Contents/MacOS/ego lite")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            force.waitFor(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }

    private static boolean isEgoLiteProcessRunning() {
        try {
            Process check = new ProcessBuilder("pgrep", "-f", "ego lite.app/Contents/MacOS/ego lite")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            return check.waitFor(2, TimeUnit.SECONDS) && check.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static int findFreeDebugPort() {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("无法分配本地调试端口：" + e.getMessage(), e);
        }
    }

    private static String fetchCdpWebSocketEndpoint(int port) {
        java.net.HttpURLConnection connection = null;
        try {
            java.net.URL url = URI.create("http://127.0.0.1:" + port + "/json/version").toURL();
            connection = (java.net.HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(1_000);
            connection.setReadTimeout(2_000);
            connection.setRequestProperty("Host", "127.0.0.1:" + port);
            if (connection.getResponseCode() != 200) {
                return null;
            }
            try (java.io.InputStream in = connection.getInputStream()) {
                String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                JsonNode root = new ObjectMapper().readTree(body);
                JsonNode ws = root == null ? null : root.get("webSocketDebuggerUrl");
                return ws != null && !ws.isNull() ? ws.asText() : null;
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private void killCdpProcessQuietly() {
        Process process = cdpLaunchedProcess;
        cdpLaunchedProcess = null;
        cdpAttachedBrowser = null;
        if (process == null) {
            return;
        }
        try {
            if (process.isAlive()) {
                process.destroy();
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void attachContextCloseHandler(BrowserContext launched) {
        launched.onClose(closed -> {
            String closeReason = expectedCloseReason != null ? expectedCloseReason : "UNEXPECTED_CLOSE";
            expectedCloseReason = null;
            String closedSource = getActiveBrowserSource();
            browserClosed = true;
            activeBrowserSession = null;
            activeProfilePendingClears = Set.of();
            initializedPlatforms.clear();
            initializingPlatforms.clear();
            startupBlankPages.clear();
            loginWindowUntilMs.clear();
            lastZhilianDiagKey = "";
            if ("UNEXPECTED_CLOSE".equals(closeReason)) {
                log.warn("检测到抓岗浏览器已关闭（可能是手动关闭窗口或进程异常退出），下次操作会自动按需重新初始化");
                recordDiagnostic("system", BrowserDiagnosticsService.CAT_BROWSER_CLOSED, "WARN",
                        "UNEXPECTED_CLOSE", "抓岗浏览器窗口已关闭或进程意外退出",
                        Map.of("reason", closeReason, "source", closedSource != null ? closedSource : "UNKNOWN"));
            }
            for (Map.Entry<String, Boolean> entry : new ArrayList<>(loginStatus.entrySet())) {
                if (Boolean.TRUE.equals(entry.getValue())) {
                    setLoginStatus(entry.getKey(), false, closeReason, null);
                }
            }
        });
    }

    private static String readBrowserVersionSafely(BrowserContext launched) {
        if (launched == null) {
            return null;
        }
        try {
            Browser browser = launched.browser();
            if (browser != null && browser.version() != null && !browser.version().isBlank()) {
                return browser.version().trim();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String buildMissingBrowserMessage(BrowserLauncherResolver.BrowserEngineMode mode) {
        if (mode != null && mode.isLockedMode()) {
            return "未找到您指定的固定浏览器（" + mode.getLabel()
                    + "）。请确认该浏览器已安装或路径有效，或在「设置 → 外观与系统」中切回「内置浏览器优先」或「本机 Chrome / Edge 优先」。";
        }
        return "未找到可用的浏览器（已依次检测环境变量指定路径、内置 runtime/chrome、本机 Google Chrome、系统 Edge / Chromium）。"
                + "请安装 Chrome/Edge，或在「设置 → 外观与系统」中指定自定义浏览器路径。";
    }

    private void ensurePlatformReadyInternal(String key, boolean directToLogin) {
        ensureBrowserContextReadyInternal();
        ensureProfileCookieClearCompleted(key);
        if (isPlatformReady(key)) {
            return;
        }
        initializingPlatforms.add(key);
        try {
            Page page = context.newPage();
            page.setDefaultTimeout(DEFAULT_TIMEOUT);
            attachDiagnosticResponseListener(key, page);
            assignPlatformPage(key, page);
            closeStartupBlankPagesIfAny();

            switch (key) {
                case "boss" -> setupBossPlatform();
                case "liepin" -> setupLiepinPlatform(directToLogin);
                case "51job" -> setup51jobPlatform(directToLogin);
                case "zhilian" -> setupZhilianPlatform();
                case "wpin" -> setupWpinPlatform(directToLogin);
                default -> throw new IllegalArgumentException("Unsupported platform: " + key);
            }
            initializedPlatforms.add(key);
            log.info("✓ 平台 [{}] 已按需初始化完成{}", key, directToLogin ? "（直达登录页）" : "");
        } finally {
            initializingPlatforms.remove(key);
        }
    }

    private void closeStartupBlankPagesIfAny() {
        if (startupBlankPages.isEmpty()) {
            return;
        }
        int closedCount = 0;
        for (Page startup : new ArrayList<>(startupBlankPages)) {
            try {
                if (startup.isClosed()) {
                    continue;
                }
                // 共用同一份资料目录后，这里可能混着你自己本来就开着的标签，
                // 只关真正的空白页，绝不关你的页面。
                String url = "";
                try {
                    url = startup.url() == null ? "" : startup.url();
                } catch (Exception ignored) {
                }
                boolean blank = url.isBlank()
                        || "about:blank".equals(url)
                        || url.startsWith("chrome://newtab")
                        || url.startsWith("chrome://welcome")
                        || url.startsWith("chrome://whats-new")
                        || url.startsWith("ego://");
                if (blank) {
                    startup.close();
                    closedCount++;
                }
            } catch (Exception e) {
                log.debug("关闭启动空白页失败（忽略）: {}", e.getMessage());
            }
        }
        startupBlankPages.clear();
        if (closedCount > 0) {
            log.info("✓ 已关闭 {} 个启动空白页", closedCount);
        }
    }

    private void resetDeadBrowserStateOnPlaywrightThread() {
        try {
            // CDP 接管模式下这个浏览器就是你日常在用的那个窗口，只断开连接，不关它，
            // 免得"择栖重启/退出"变成顺手把你的浏览器也关掉。
            if (context != null && cdpAttachedBrowser == null) {
                context.close();
            }
        } catch (Exception ignored) {
        }
        // 不杀 CDP 进程：它现在是你的浏览器，留给下一次启动直接接着用
        cdpLaunchedProcess = null;
        cdpAttachedBrowser = null;
        try {
            if (playwright != null) {
                playwright.close();
            }
        } catch (Exception ignored) {
        }
        playwright = null;
        context = null;
        bossPage = null;
        liepinPage = null;
        job51Page = null;
        zhilianPage = null;
        wpinPage = null;
        startupBlankPages.clear();
        loginWindowUntilMs.clear();
        initializedPlatforms.clear();
        initializingPlatforms.clear();
        activeBrowserSession = null;
        activeProfilePendingClears = Set.of();
        browserClosed = false;
        lastZhilianDiagKey = "";
        lastSavedAuthCookieHash.clear();
        lastCookieRotationSyncMs.clear();
        loginStatus.clear();
    }

    private static String normalizePlatform(String platform) {
        if (platform == null) {
            throw new IllegalArgumentException("Platform must not be null");
        }
        return switch (platform.trim().toLowerCase(Locale.ROOT)) {
            case "boss" -> "boss";
            case "liepin" -> "liepin";
            case "51job", "job51" -> "51job";
            case "zhilian" -> "zhilian";
            case "wpin", "wpinjobs" -> "wpin";
            default -> throw new IllegalArgumentException("Unsupported platform: " + platform);
        };
    }

    private Page getPlatformPage(String key) {
        return switch (key) {
            case "boss" -> bossPage;
            case "liepin" -> liepinPage;
            case "51job" -> job51Page;
            case "zhilian" -> zhilianPage;
            case "wpin" -> wpinPage;
            default -> null;
        };
    }

    private void assignPlatformPage(String key, Page page) {
        switch (key) {
            case "boss" -> bossPage = page;
            case "liepin" -> liepinPage = page;
            case "51job" -> job51Page = page;
            case "zhilian" -> zhilianPage = page;
            case "wpin" -> wpinPage = page;
            default -> throw new IllegalArgumentException("Unsupported platform: " + key);
        }
    }

    /**
     * 创建 Playwright 实例，并把 driver 指向 patchright（优先便携 runtime/patchright-driver）。
     */
    private Playwright createPlaywright() {
        ZeQiRuntimeProperties props = getRuntimeProperties();
        if (System.getProperty("playwright.cli.dir") == null) {
            Path driverDir = BrowserLauncherResolver.resolvePatchrightDriver(props).orElse(null);
            if (driverDir != null) {
                System.setProperty("playwright.cli.dir", driverDir.toString());
            } else {
                log.warn("未找到 patchright driver（runtime/patchright-driver 或 build/patchright-driver），"
                        + "请先执行 gradlew installPatchrightDriver 或检查运行时目录。");
            }
        }

        Map<String, String> env = new HashMap<>();
        // 优先使用便携 runtime/node/node.exe，再回退宿主 PATH 里的 node
        if (System.getProperty("playwright.cli.dir") != null && System.getenv("PLAYWRIGHT_NODEJS_PATH") == null) {
            Path nodePath = BrowserLauncherResolver.resolveNodeExecutable(props).orElse(null);
            if (nodePath != null) {
                env.put("PLAYWRIGHT_NODEJS_PATH", nodePath.toString());
                log.info("使用 Node 运行时: {}", nodePath);
            } else {
                log.warn("未找到 Node.js 可执行文件（runtime/node 或 PATH），patchright driver 可能无法启动");
            }
        }

        return env.isEmpty()
                ? Playwright.create()
                : Playwright.create(new Playwright.CreateOptions().setEnv(env));
    }

    /**
     * driver 来源说明，仅用于启动日志，方便确认到底跑的是不是 patchright。
     */
    private String describeDriver() {
        String cliDir = System.getProperty("playwright.cli.dir");
        if (cliDir == null || cliDir.isBlank()) {
            return "官方 driver-bundle（没找到 patchright，反检测能力下降）";
        }
        return "patchright @ " + cliDir;
    }

    /**
     * 设置Boss直聘平台（仅缺省补注 Cookie、导航、三态探测与监控）
     */
    private void setupBossPlatform() {
        log.info("开始初始化Boss直聘平台...");
        injectSavedCookiesIfMissingAuth("boss");

        // 导航到Boss直聘首页（带重试机制）
        int maxRetries = 3;
        boolean navigateSuccess = false;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                bossPage.navigate(BOSS_ENTRY_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                navigateSuccess = true;
                break;
            } catch (Exception e) {
                // Playwright在并发导航时可能抛出 "Object doesn't exist" 异常，但页面实际已加载
                boolean pageAccessible = false;
                try {
                    String url = bossPage.url();
                    pageAccessible = url != null && url.contains("zhipin.com");
                } catch (Exception ignored) {
                }

                if (pageAccessible) {
                    navigateSuccess = true;
                    break;
                }

                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        if (!navigateSuccess) {
            log.warn("Boss直聘页面导航失败");
        }

        try {
            // 等待页面网络空闲，确保头部导航渲染完成
            try {
                bossPage.waitForLoadState(LoadState.NETWORKIDLE, new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
            } catch (Exception e) {
                log.debug("等待Boss页面网络空闲失败: {}", e.getMessage());
            }

            // 初始化阶段不主动跳转登录页，仅在导航后探测真实登录态
        } catch (Exception e) {
            log.warn("Boss直聘页面导航失败: {}", e.getMessage());
        }

        BossLoginState initialState = observeBossLogin(bossPage);
        long settleDeadline = System.currentTimeMillis() + 3000L;
        while (initialState == BossLoginState.UNKNOWN && System.currentTimeMillis() < settleDeadline) {
            try {
                bossPage.waitForTimeout(300);
            } catch (Exception ignored) {
                break;
            }
            initialState = observeBossLogin(bossPage);
        }

        if (initialState == BossLoginState.SIGNED_IN) {
            setLoginStatus("boss", true);
            syncAuthCookiesIfRotated("boss", "boss init sync", false);
        } else {
            setLoginStatus("boss", false);
        }
        // 设置登录状态监控
        setupLoginMonitoring(bossPage);
    }

    enum BossLoginState {
        SIGNED_IN,
        SIGNED_OUT,
        UNKNOWN
    }

    static boolean isBossSecurityVerifyUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = stripUrlQuery(url).toLowerCase(Locale.ROOT);
        return lower.contains("/web/user/safe/verify-slider")
                || lower.contains("/web/passport/zp/verify")
                || lower.contains("/web/passport/zp/security")
                || lower.contains("security-check");
    }

    static boolean isBossLoginUrl(String url) {
        if (url == null || url.isBlank() || isBossSecurityVerifyUrl(url)) {
            return false;
        }
        if (!isHostMatchingDomain(url, BOSS_DOMAIN)) {
            return false;
        }
        String lower = stripUrlQuery(url).toLowerCase(Locale.ROOT);
        return lower.contains("/web/user/")
                || lower.contains("/web/passport/zp/login")
                || lower.endsWith("/login")
                || lower.contains("/login/");
    }

    void setBossPageForTest(Page page) {
        this.bossPage = page;
    }

    /**
     * 只读取导航事件与限时 DOM 信号，避免在页面切换时卡住共享浏览器线程。
     */
    BossLoginState observeBossLogin(Page page) {
        if (page == null) {
            return BossLoginState.UNKNOWN;
        }
        try {
            if (page.isClosed()) {
                return BossLoginState.UNKNOWN;
            }
            // 等待片刻让 Java 派发待处理的导航事件。page.url() 只读取本地缓存。
            page.waitForTimeout(10);
            String currentUrl = safePageUrl(page);
            if (isBossSecurityVerifyUrl(currentUrl) || !isHostMatchingDomain(currentUrl, BOSS_DOMAIN)) {
                return BossLoginState.UNKNOWN;
            }
            if (isBossLoginUrl(currentUrl)) {
                return BossLoginState.SIGNED_OUT;
            }

            boolean visibleLogin = hasVisibleBossLoginSignal(page,
                    ":is(li.nav-sign a, a[ka='header-login'], .header-login-btn):has-text(\"登录\"):visible");
            if (visibleLogin) {
                return currentUrl.equals(safePageUrl(page)) ? BossLoginState.SIGNED_OUT : BossLoginState.UNKNOWN;
            }

            boolean hasAuthCookie = hasActivePlatformAuthCookie("boss");
            if (!hasAuthCookie && needsFreshPlatformAuth("boss")) {
                return BossLoginState.SIGNED_OUT;
            }
            boolean signedIn = hasAuthCookie || hasVisibleBossLoginSignal(page,
                    ":is(li.nav-figure span.label-text, a[ka='header-username'], .user-nav .nav-figure, li.nav-figure):visible");
            return signedIn && currentUrl.equals(safePageUrl(page))
                    ? BossLoginState.SIGNED_IN : BossLoginState.UNKNOWN;
        } catch (Exception e) {
            log.debug("Boss 登录态探测异常: {}", e.getMessage());
            return BossLoginState.UNKNOWN;
        }
    }

    private static boolean hasVisibleBossLoginSignal(Page page, String selector) {
        return hasLoginSignal(page, selector, WaitForSelectorState.VISIBLE);
    }

    private static boolean hasLoginSignal(Page page, String selector, WaitForSelectorState state) {
        Locator locator = page.locator(selector);
        if (locator == null) {
            return false;
        }
        try {
            locator.first().waitFor(new Locator.WaitForOptions()
                    .setState(state)
                    .setTimeout(BOSS_LOGIN_PROBE_TIMEOUT));
            return true;
        } catch (TimeoutError e) {
            return false;
        }
    }

    /**
     * 检查Boss是否已登录（保守策略：仅 SIGNED_IN 返回 true）
     */
    boolean checkIfLoggedIn() {
        return observeBossLogin(bossPage) == BossLoginState.SIGNED_IN;
    }

    /**
     * 带超时的可见性探测。
     * <p>
     * 不能直接用 Locator.isVisible()：Boss 首页会连续做客户端跳转，
     * 期间 frame 反复重建，这个调用会一直等下去（实测把初始化线程焊死了 2 分钟以上都不返回）。
     * 登录检测只是个探针，等不到就当作"没看到"，绝不能阻塞主流程。
     */
    private boolean isVisibleQuick(Locator locator) {
        try {
            return locator.isVisible(new Locator.IsVisibleOptions().setTimeout(LOCATOR_PROBE_TIMEOUT));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 设置登录状态监控
     *
     * @param page 页面实例
     */
    private void setupLoginMonitoring(Page page) {
        // 监听页面导航事件，检测URL变化
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame()) {
                // 事件回调是在别的调用"进行中"被派发的，此时再去调 Playwright 属于重入，
                // 会打断正在进行的导航。所以除了暂停标志，还要避开前台任务运行期。
                if (!bossMonitoringPaused && !isPlaywrightBusy()) {
                    checkLoginStatus(page, "boss");
                }
            }
        });

        log.info("{}平台登录状态监控已启用", "boss");
    }

    /**
     * 设置猎聘平台（仅缺省补注 Cookie、导航、监控）
     */
    private void setupLiepinPlatform(boolean directToLogin) {
        log.info("开始初始化猎聘平台{}...", directToLogin ? "（直达登录页）" : "");
        injectSavedCookiesIfMissingAuth("liepin");

        String entryUrl = directToLogin ? LIEPIN_LOGIN_URL : LIEPIN_URL;
        // 导航到猎聘落地页（带重试机制）
        int maxRetries = 3;
        boolean navigateSuccess = false;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                liepinPage.navigate(entryUrl, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                navigateSuccess = true;
                break;
            } catch (Exception e) {
                // Playwright在并发导航时可能抛出 "Object doesn't exist" 异常，但页面实际已加载
                boolean pageAccessible = false;
                try {
                    String url = liepinPage.url();
                    pageAccessible = url != null && url.contains("liepin.com");
                } catch (Exception ignored) {
                }

                if (pageAccessible) {
                    navigateSuccess = true;
                    break;
                }

                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        if (!navigateSuccess) {
            log.warn("猎聘页面导航失败");
        }

        if (directToLogin) {
            try {
                liepinPage.waitForTimeout(600);
            } catch (Exception ignored) {
            }
            LiepinLoginState initialState = observeLiepinLogin(liepinPage);
            setLoginStatus("liepin", initialState == LiepinLoginState.SIGNED_IN);
            setupLiepinLoginMonitoring(liepinPage);
            return;
        }

        // 等待页面网络空闲，确保头部导航渲染完成
        try {
            liepinPage.waitForLoadState(LoadState.NETWORKIDLE, new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (Exception e) {
            log.debug("等待猎聘页面网络空闲失败: {}", e.getMessage());
        }

        // 若头部用户区仍在异步渲染，短暂轮询等待登录态落定，避免冷唤醒后瞬间误报未登录
        LiepinLoginState initialState = observeLiepinLogin(liepinPage);
        long settleDeadline = System.currentTimeMillis() + 3000L;
        while (initialState == LiepinLoginState.UNKNOWN && System.currentTimeMillis() < settleDeadline) {
            try {
                liepinPage.waitForTimeout(300);
            } catch (Exception ignored) {
                break;
            }
            initialState = observeLiepinLogin(liepinPage);
        }

        // 初始化登录状态并通知（如果有SSE连接会立即推送）
        if (initialState == LiepinLoginState.SIGNED_IN) {
            setLoginStatus("liepin", true);
            syncAuthCookiesIfRotated("liepin", "liepin init sync", false);
        } else {
            setLoginStatus("liepin", false);
        }
        // 设置登录状态监控
        setupLiepinLoginMonitoring(liepinPage);
    }

    static boolean isLiepinLoginUrl(String url) {
        if (url == null || url.isBlank()) {
            return true;
        }
        String lower = url.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        return lower.startsWith("about:")
                || lower.contains("passport.liepin.com")
                || lower.contains("/login")
                || lower.contains("/signin");
    }

    private static boolean isOAuthOrThirdPartyLoginUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = url.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        return lower.contains("open.weixin.qq.com")
                || lower.contains("graph.qq.com")
                || lower.contains("openauth.alipay.com");
    }

    private static boolean isHostMatchingDomain(String url, String rootDomain) {
        if (url == null || url.isBlank()) return false;
        try {
            String hostAndPath = url.split("[?#]", 2)[0].trim();
            URI uri = URI.create(hostAndPath);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (host == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
                return false;
            }
            return matchesDomain(host.toLowerCase(Locale.ROOT), rootDomain);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean hasActivePlatformAuthCookie(String key) {
        if (context == null || browserClosed || loggingOutPlatforms.contains(key) || hasPendingCookieClear(key)) {
            return false;
        }
        try {
            return hasUsableAuthCookie(key, readPlatformCookies(key));
        } catch (Exception e) {
            log.debug("读取 {} 登录态 Cookie 失败: {}", key, e.getMessage());
            return false;
        }
    }

    void setLiepinPageForTest(Page page) {
        this.liepinPage = page;
    }

    /**
     * 检查猎聘是否已登录（纯只读探测，绝不在后台轮询中触发跳转/点击副作用，且对登录页/空白页保守返回未登录）。
     * 已登录：处于猎聘业务域，无可见登录入口/扫码面板，且检测到有效 auth Cookie、可见用户信息容器/头像或个人中心域。
     */
    boolean checkIfLiepinLoggedIn() {
        return observeLiepinLogin(liepinPage) == LiepinLoginState.SIGNED_IN;
    }

    private enum LiepinLoginState { SIGNED_IN, SIGNED_OUT, UNKNOWN }

    private LiepinLoginState observeLiepinLogin(Page page) {
        if (page == null) return LiepinLoginState.UNKNOWN;
        try {
            String currentUrl = readLivePageUrl(page);
            if (currentUrl == null || currentUrl.isBlank() || currentUrl.startsWith("about:")) {
                return LiepinLoginState.UNKNOWN;
            }
            if (isLiepinLoginUrl(currentUrl)) return LiepinLoginState.SIGNED_OUT;

            // 非猎聘业务域（如第三方微信扫码页 open.weixin.qq.com / 跳转中间页）保持 UNKNOWN，避免抖动误判
            if (!isHostMatchingDomain(currentUrl, LIEPIN_DOMAIN)) {
                return LiepinLoginState.UNKNOWN;
            }

            // 明确未登录特征：遍历前若干个节点，跳过隐藏占位节点，防止 .first() 漏掉真实可见的登录按钮
            try {
                Locator loginEntry = findFirstVisibleMatch(page.locator(
                        "#header-quick-menu-login, a[data-key='login'], button[data-key='login'], " +
                        "a[href*='passport.liepin.com'], a[href*='/login'], " +
                        ".switch-type-mask-img-box, img[src*='qrcode-btn']"
                ), 8);
                if (loginEntry != null) {
                    return LiepinLoginState.SIGNED_OUT;
                }
            } catch (Exception ignored) {}

            boolean hasAuthCookie = hasActivePlatformAuthCookie("liepin");
            if (needsFreshPlatformAuth("liepin") && !hasAuthCookie) {
                return LiepinLoginState.SIGNED_OUT;
            }

            // 明确已登录特征：进入 c.liepin.com 个人中心域、存在有效 auth Cookie，或顶部出现可见的用户信息容器/头像
            String lowerUrl = currentUrl.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            if (lowerUrl.contains("c.liepin.com")) {
                log.debug("猎聘登录检测：当前处于个人中心域，判定已登录");
                return LiepinLoginState.SIGNED_IN;
            }
            if (hasAuthCookie) {
                log.debug("猎聘登录检测：检测到有效猎聘登录态 Cookie，判定已登录");
                return LiepinLoginState.SIGNED_IN;
            }
            try {
                if (findFirstVisibleMatch(page.locator("#header-quick-menu-user-info"), 6) != null) {
                    log.debug("猎聘登录检测：存在可见用户信息容器，判定已登录");
                    return LiepinLoginState.SIGNED_IN;
                }
            } catch (Exception ignored) {}
            try {
                if (findFirstVisibleMatch(page.locator("img.header-quick-menu-user-photo, .header-quick-menu-user-photo"), 6) != null) {
                    log.debug("猎聘登录检测：存在可见用户头像元素，判定已登录");
                    return LiepinLoginState.SIGNED_IN;
                }
            } catch (Exception ignored) {}
            // 仅在无真实浏览器上下文（如纯 DOM 兜底单测）时允许通过简历导航链接判定，避免未登录首页导航项误报
            if (context == null) {
                try {
                    if (findFirstVisibleMatch(page.locator("a[href*='c.liepin.com/resume'], a[href*='c.liepin.com/my']"), 6) != null) {
                        log.debug("猎聘登录检测：存在可见个人中心简历入口，判定已登录");
                        return LiepinLoginState.SIGNED_IN;
                    }
                } catch (Exception ignored) {}
            }

            // 导航刚开始时页面可能还没有登录控件，等待下一次检测再更新已有状态。
            return LiepinLoginState.UNKNOWN;
        } catch (Exception e) {
            log.debug("猎聘登录检测异常: {}", e.getMessage());
            return LiepinLoginState.UNKNOWN;
        }
    }

    /**
     * 设置猎聘登录状态监控
     *
     * @param page 页面实例
     */
    private void setupLiepinLoginMonitoring(Page page) {
        // 监听页面导航事件，检测URL变化
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame()) {
                // 事件回调里再调 Playwright 属于重入，会打断前台任务正在进行的导航
                if (!liepinMonitoringPaused && !isPlaywrightBusy()) {
                    checkLiepinLoginStatus(page);
                }
            }
        });

        log.info("猎聘平台登录状态监控已启用");
    }

    /**
     * 设置51job平台（仅缺省补注 Cookie、导航、监控）
     */
    private void setup51jobPlatform(boolean directToLogin) {
        log.info("开始初始化51job平台{}...", directToLogin ? "（直达登录页）" : "");
        injectSavedCookiesIfMissingAuth("51job");

        String entryUrl = directToLogin ? JOB51_LOGIN_URL : JOB51_URL;
        // 导航到51job落地页（带重试机制）
        int maxRetries = 3;
        boolean navigateSuccess = false;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                job51Page.navigate(entryUrl, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                navigateSuccess = true;
                break;
            } catch (Exception e) {
                // Playwright在并发导航时可能抛出 "Object doesn't exist" 异常，但页面实际已加载
                boolean pageAccessible = false;
                try {
                    String url = job51Page.url();
                    pageAccessible = url != null && url.contains("51job.com");
                } catch (Exception ignored) {
                }

                if (pageAccessible) {
                    navigateSuccess = true;
                    break;
                }

                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        if (!navigateSuccess) {
            log.warn("51job页面导航失败");
        }

        // 初始化登录状态并通知（纯只读探测，绝不在懒启动初始化阶段自动跳转/点击登录）
        if (checkIf51jobLoggedIn()) {
            setLoginStatus("51job", true);
            syncAuthCookiesIfRotated("51job", "51job init sync", false);
        } else {
            setLoginStatus("51job", false);
        }
        // 设置登录状态监控
        setup51jobLoginMonitoring(job51Page);
    }

    enum Job51LoginState {
        SIGNED_IN,
        SIGNED_OUT,
        UNKNOWN
    }

    static boolean is51jobLoginUrl(String url) {
        if (url == null || url.isBlank()) {
            return true;
        }
        String lower = url.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        return lower.startsWith("about:")
                || lower.contains("login.51job.com")
                || lower.contains("passport.51job.com")
                || lower.contains("/login")
                || lower.contains("/signin");
    }

    void setJob51PageForTest(Page page) {
        this.job51Page = page;
    }

    /**
     * 遍历前 maxInspect 个匹配节点，返回第一个可见元素。
     * 避免新版 SPA 首页在 DOM 前部放入隐藏的兼容兜底节点（如 51job 的 v-show="isIE"）导致 .first() 永远不可见。
     */
    private Locator findFirstVisibleMatch(Locator locator, int maxInspect) {
        if (locator == null) {
            return null;
        }
        try {
            int count = locator.count();
            if (count <= 0) {
                return null;
            }
            int limit = Math.min(count, Math.max(1, maxInspect));
            for (int i = 0; i < limit; i++) {
                Locator candidate = (i == 0) ? locator.first() : locator.nth(i);
                if (candidate != null && isVisibleQuick(candidate)) {
                    return candidate;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 只读观测 51job 登录三态（SIGNED_IN / SIGNED_OUT / UNKNOWN），
     * 掉线时可及时回写未登录态，且短暂加载中不抖动误判。
     */
    Job51LoginState observe51jobLogin(Page page) {
        try {
            if (page == null) {
                return Job51LoginState.UNKNOWN;
            }
            String currentUrl = readLivePageUrl(page);
            if (currentUrl == null) {
                return Job51LoginState.UNKNOWN;
            }
            if (is51jobLoginUrl(currentUrl)) {
                return Job51LoginState.SIGNED_OUT;
            }
            // 非 51job 业务域（如微信扫码授权页 open.weixin.qq.com）保持 UNKNOWN，避免抖动误判
            if (!isHostMatchingDomain(currentUrl, JOB51_DOMAIN)) {
                return Job51LoginState.UNKNOWN;
            }

            // 明确未登录特征：顶部「登录/注册」按钮或登录入口可见（跳过隐藏的 IE 兼容占位节点）
            try {
                Locator loginBtn = findFirstVisibleMatch(page.locator(
                        "span.login.loginBtnClick, a[href*='login.51job.com'], [data-sensor-id='sensor_login_wechatScan']"
                ), 8);
                if (loginBtn != null) {
                    return Job51LoginState.SIGNED_OUT;
                }
            } catch (Exception ignored) {}

            boolean hasAuthCookie = hasActivePlatformAuthCookie("51job");
            if (needsFreshPlatformAuth("51job") && !hasAuthCookie) {
                return Job51LoginState.SIGNED_OUT;
            }

            // 明确已登录特征：进入个人中心/简历中心域、存在有效 auth Cookie，或顶部显示可见的用户名入口
            String lowerUrl = currentUrl.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            if (lowerUrl.contains("i.51job.com") || lowerUrl.contains("/pc/my/") || lowerUrl.contains("/resume/center")) {
                return Job51LoginState.SIGNED_IN;
            }
            if (hasAuthCookie) {
                return Job51LoginState.SIGNED_IN;
            }
            try {
                Locator userAnchor = findFirstVisibleMatch(page.locator("a.uname.e_icon.at"), 4);
                if (userAnchor != null) {
                    String txt = userAnchor.textContent(
                            new Locator.TextContentOptions().setTimeout(BOSS_LOGIN_PROBE_TIMEOUT));
                    if (txt == null || !txt.contains("登录")) {
                        return Job51LoginState.SIGNED_IN;
                    }
                    return Job51LoginState.SIGNED_OUT;
                }
            } catch (Exception ignored) {}
            if (context == null) {
                try {
                    Locator myJobLink = findFirstVisibleMatch(
                            page.locator("a[href*='/pc/my/myjob'], a[href*='www.51job.com/resume/center']"), 8);
                    if (myJobLink != null) {
                        return Job51LoginState.SIGNED_IN;
                    }
                } catch (Exception ignored) {}
            }
            try {
                Locator userInfo = findFirstVisibleMatch(page.locator(".user-info, .username"), 8);
                if (userInfo != null) {
                    String txt = userInfo.textContent(
                            new Locator.TextContentOptions().setTimeout(BOSS_LOGIN_PROBE_TIMEOUT));
                    if (txt != null && !txt.isBlank() && !txt.contains("登录")) {
                        return Job51LoginState.SIGNED_IN;
                    }
                }
            } catch (Exception ignored) {}

            return Job51LoginState.UNKNOWN;
        } catch (Exception e) {
            log.debug("51job 登录态探测异常: {}", e.getMessage());
            return Job51LoginState.UNKNOWN;
        }
    }

    /**
     * 检查51job是否已登录（保守策略：仅 SIGNED_IN 返回 true）
     */
    boolean checkIf51jobLoggedIn() {
        return observe51jobLogin(job51Page) == Job51LoginState.SIGNED_IN;
    }

    /**
     * 设置51job登录状态监控
     *
     * @param page 页面实例
     */
    private void setup51jobLoginMonitoring(Page page) {
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame()) {
                if (!job51MonitoringPaused && !isPlaywrightBusy()) {
                    check51jobLoginStatus(page);
                }
            }
        });

        log.info("51job平台登录状态监控已启用");
    }

    /**
     * 检查51job登录状态（支持会话过期回写未登录态）
     *
     * @param page 页面实例
     */
    void check51jobLoginStatus(Page page) {
        Job51LoginState observed = observe51jobLogin(page);
        if (observed == Job51LoginState.SIGNED_OUT) {
            setLoginStatus("51job", false);
        } else if (observed == Job51LoginState.SIGNED_IN) {
            if (!isLoggedIn("51job")) {
                on51jobLoginSuccess();
            } else {
                syncAuthCookiesIfRotated("51job", "51job session cookie rotated", false);
            }
        }
    }

    /**
     * 51job登录成功回调
     */
    private void on51jobLoginSuccess() {
        log.info("51job平台登录成功");

        // 更新登录状态并通知
        setLoginStatus("51job", true);

        // 登录成功时保存 Cookie 到数据库
        syncAuthCookiesIfRotated("51job", "login success", true);
    }

    /**
     * 在后台异步等待 51job 登录成功。
     * 说明：不阻塞初始化主流程，独立线程每秒轮询一次登录状态，最长等待5分钟。
     */
    private void asyncWaitFor51jobLogin() {
        Thread waitThread = new Thread(() -> {
            try {
                int maxSeconds = 300; // 最长等待 5 分钟
                final java.util.concurrent.atomic.AtomicBoolean loggedIn = new java.util.concurrent.atomic.AtomicBoolean(false);
                for (int i = 0; i < maxSeconds; i++) {
                    // 这个线程不能直接调 Playwright：它和 playwright-thread 同时读同一条连接，
                    // 会抢走对方的事件，导致投递时报 "Object doesn't exist: response@..."。
                    // 所以检测动作交给专用线程；专用线程正忙（比如在投递）就跳过这一秒。
                    // tryRunOnPlaywright 是异步提交的，结果在下一轮循环开头再看
                    if (loggedIn.get()) {
                        return;
                    }
                    final int elapsed = i;
                    tryRunOnPlaywright(() -> {
                        if (job51MonitoringPaused) {
                            return;
                        }
                        try {
                            if (checkIf51jobLoggedIn()) {
                                // 交由统一回调处理登录成功逻辑（包含状态更新与保存 Cookie）
                                on51jobLoginSuccess();
                                log.info("后台等待检测到 51job 登录成功，用时约 {} 秒", elapsed);
                                loggedIn.set(true);
                            }
                        } catch (Exception ignored) {
                        }
                    });

                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        log.debug("等待 51job 登录线程被中断");
                        return;
                    }
                }
                log.warn("后台等待 51job 登录超时（约5分钟），仍未检测到登录成功");
            } catch (Exception e) {
                log.warn("后台等待 51job 登录过程中发生异常: {}", e.getMessage());
            }
        }, "wait-51job-login-thread");

        waitThread.setDaemon(true);
        waitThread.start();
    }

    /**
     * 主动保存51job Cookie到数据库（用于调试/验证）
     */
    public void save51jobCookiesToDb(String remark) {
        saveCookiesToDb("51job", remark);
    }

    /**
     * 暂停51job页面的后台登录监控（避免与业务流程并发操作页面）
     */
    public void pause51jobMonitoring() {
        job51MonitoringPaused = true;
        log.debug("51job登录监控已暂停");
    }

    /**
     * 恢复51job页面的后台登录监控
     */
    public void resume51jobMonitoring() {
        job51MonitoringPaused = false;
        log.debug("51job登录监控已恢复");
    }

    /**
     * 触发 51job 登录流程：无已存凭证时冷启动直达官方登录页；已在登录/扫码界面时仅置前不重跳；
     * 不再自动点击微信扫码按钮，避免强跳第三方 open.weixin.qq.com 造成连续跳页。
     */
    public boolean trigger51jobLogin() {
        return withForegroundBrowserOperation(() -> {
            ensurePlatformReadyForLogin("51job");
            return callOnPlaywright(() -> trigger51jobLoginOnPage(job51Page));
        });
    }

    boolean trigger51jobLoginOnPage(Page targetPage) {
        if (targetPage == null) {
            throw new RuntimeException("51job 页面未初始化");
        }
        bringPageToFront(targetPage);

        if (observe51jobLogin(targetPage) == Job51LoginState.SIGNED_IN) {
            on51jobLoginSuccess();
            log.info("检测到已登录51job，跳过登录触发");
            return true;
        }

        boolean freshLogin = prepareExpiredSessionLogin("51job");
        String currentUrl = readLivePageUrl(targetPage);
        if (currentUrl == null || currentUrl.isBlank()) {
            currentUrl = safePageUrl(targetPage);
        }
        boolean alreadyOnLogin = is51jobLoginPageUrl(currentUrl)
                || isOAuthOrThirdPartyLoginUrl(currentUrl)
                || isOn51jobLoginUi(targetPage);
        if (alreadyOnLogin && !freshLogin) {
            markLoginInteractionActive("51job");
            log.info("51job 已处于登录或扫码界面，仅置前当前标签页（不重复导航）");
            return false;
        }

        try {
            targetPage.navigate(JOB51_LOGIN_URL, new Page.NavigateOptions()
                    .setTimeout(60_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        } catch (Exception navEx) {
            if (observe51jobLogin(targetPage) == Job51LoginState.SIGNED_IN) {
                on51jobLoginSuccess();
                return true;
            }
            String afterErrUrl = readLivePageUrl(targetPage);
            if (!isOn51jobLoginUi(targetPage) && !isOAuthOrThirdPartyLoginUrl(afterErrUrl)) {
                throw new RuntimeException("打开 51job 登录页失败: " + navEx.getMessage(), navEx);
            }
            log.debug("51job 登录页导航出现非致命异常但已到达登录界面: {}", navEx.getMessage());
        }

        if (observe51jobLogin(targetPage) == Job51LoginState.SIGNED_IN) {
            on51jobLoginSuccess();
            return true;
        }
        String afterUrl = readLivePageUrl(targetPage);
        if (afterUrl == null || afterUrl.isBlank()) {
            afterUrl = safePageUrl(targetPage);
        }
        if (!isOn51jobLoginUi(targetPage) && !isOAuthOrThirdPartyLoginUrl(afterUrl)) {
            throw new RuntimeException("未能到达 51job 登录页，当前页面: " + safePageUrl(targetPage));
        }

        bringPageToFront(targetPage);
        markLoginInteractionActive("51job");
        log.info("已在受控浏览器打开51job登录页，请在页面内自行选择扫码或账号登录...");
        return false;
    }

    private static boolean is51jobLoginPageUrl(String url) {
        if (url == null || url.isBlank()) return false;
        String lower = url.trim().toLowerCase(Locale.ROOT);
        int q = lower.indexOf('?');
        String hostAndPath = q >= 0 ? lower.substring(0, q) : lower;
        return hostAndPath.contains("login.51job.com")
                || hostAndPath.contains("passport.51job.com")
                || hostAndPath.contains("/login");
    }

    private boolean isOn51jobLoginUi(Page page) {
        if (page == null) return false;
        String url = readLivePageUrl(page);
        if (url == null || url.isBlank()) {
            url = safePageUrl(page);
        }
        if (is51jobLoginPageUrl(url)) {
            return true;
        }
        try {
            Locator loginUi = findFirstVisibleMatch(page.locator(
                    "[data-sensor-id='sensor_login_wechatScan'], " +
                    "input#loginname, input[name='loginname'], " +
                    ".login-box, .login-container, .login_box, " +
                    "form[action*='login']"
            ), 6);
            return loginUi != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String safePageUrl(Page page) {
        try {
            return page != null && page.url() != null ? page.url() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    /**
     * 读取浏览器当前真实 URL：
     * page.url() 只读 Java 端缓存，停在登录页轮询期间可能滞后于扫码后的前端导航；
     * 先做 10ms 限时等待促使 Playwright 派发待处理导航事件，再读取最新 page.url()，
     * 避免使用无超时的 page.evaluate() 在渲染器卡顿时阻塞整个共享 Playwright 线程。
     */
    private static String readLivePageUrl(Page page) {
        if (page == null) {
            return null;
        }
        try {
            if (page.isClosed()) {
                return null;
            }
            page.waitForTimeout(10);
            return safePageUrl(page);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 设置智联招聘平台（仅缺省补注 Cookie、导航、监控）
     */
    private void setupZhilianPlatform() {
        log.info("开始初始化智联招聘平台...");
        injectSavedCookiesIfMissingAuth("zhilian");

        // 导航到智联招聘首页（带重试机制）
        int maxRetries = 3;
        boolean navigateSuccess = false;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                zhilianPage.navigate(ZHILIAN_URL, new Page.NavigateOptions()
                        .setTimeout(60000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                navigateSuccess = true;
                break;
            } catch (Exception e) {
                // Playwright在并发导航时可能抛出 "Object doesn't exist" 异常，但页面实际已加载
                boolean pageAccessible = false;
                try {
                    String url = zhilianPage.url();
                    pageAccessible = url != null && url.contains("zhaopin.com");
                } catch (Exception ignored) {
                }

                if (pageAccessible) {
                    navigateSuccess = true;
                    break;
                }

                if (attempt < maxRetries) {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        if (!navigateSuccess) {
            log.warn("智联招聘页面导航失败");
        }

        // 等待页面加载完成
        try {
            zhilianPage.waitForLoadState(LoadState.NETWORKIDLE, new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT));
        } catch (Exception e) {
            log.debug("等待智联页面网络空闲失败: {}", e.getMessage());
        }

        // 初始化登录状态并通知（纯只读探测，绝不在初始化阶段强行跳转登录页；若浏览器持久化上下文已带有效登录态则顺手同步 Cookie 到数据库）
        if (checkIfZhilianLoggedIn()) {
            onZhilianLoginSuccess();
        } else {
            setLoginStatus("zhilian", false);
        }
        // 设置登录状态监控
        setupZhilianLoginMonitoring(zhilianPage);
    }

    enum ZhilianLoginState {
        SIGNED_IN,
        SIGNED_OUT,
        UNKNOWN
    }

    static boolean isZhilianLoginUrl(String url) {
        java.net.URI uri = parseZhaopinUrl(url);
        if (uri == null) return false;
        String host = uri.getHost();
        String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
        return "passport.zhaopin.com".equalsIgnoreCase(host)
                || "login.zhaopin.com".equalsIgnoreCase(host)
                || path.contains("/login") || path.contains("/signin");
    }

    private static boolean isZhilianBusinessUrl(String url) {
        return isZhaopinHost(url) && !isZhilianLoginUrl(url);
    }

    private static boolean isZhaopinHost(String url) {
        return parseZhaopinUrl(url) != null;
    }

    private static java.net.URI parseZhaopinUrl(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            // 先剥离 query/fragment 再解析，避免 bkurl / Vue hash 中的未转义空格或花括号导致 URI.create 抛异常
            String hostAndPath = url.split("[?#]", 2)[0].trim();
            java.net.URI uri = java.net.URI.create(hostAndPath);
            String host = uri.getHost();
            if (host == null || (!"https".equalsIgnoreCase(uri.getScheme())
                    && !"http".equalsIgnoreCase(uri.getScheme()))) return null;
            String lowerHost = host.toLowerCase(Locale.ROOT);
            return lowerHost.equals("zhaopin.com") || lowerHost.endsWith(".zhaopin.com") ? uri : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isZhilianUserCenterUrl(String url) {
        java.net.URI uri = parseZhaopinUrl(url);
        if (uri == null) return false;
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return "i.zhaopin.com".equals(host) || "c.zhaopin.com".equals(host) || "my.zhaopin.com".equals(host);
    }

    private static String stripUrlQuery(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        return url.split("[?#]", 2)[0];
    }

    void setZhilianPageForTest(Page page) {
        this.zhilianPage = page;
    }

    void setContextForTest(BrowserContext context) {
        this.context = context;
        this.browserClosed = false;
    }

    /**
     * 纯只读三态探测单个智联标签页的登录态（绝不触发跳转或点击副作用）。
     */
    ZhilianLoginState observeZhilianLogin(Page page) {
        if (page == null) {
            return ZhilianLoginState.UNKNOWN;
        }
        try {
            String currentUrl = readLivePageUrl(page);
            if (currentUrl == null || currentUrl.isBlank() || currentUrl.toLowerCase(Locale.ROOT).startsWith("about:")) {
                return ZhilianLoginState.UNKNOWN;
            }

            // 1. 处于登录域/登录路径时明确判为未登录（绝不因旧 Cookie 或缺少首页按钮误判为已登录）
            if (isZhilianLoginUrl(currentUrl)) {
                return ZhilianLoginState.SIGNED_OUT;
            }

            // 非智联业务域（如跳转中间页/外链）保持 UNKNOWN，避免抖动误判
            if (!isZhilianBusinessUrl(currentUrl)) {
                return ZhilianLoginState.UNKNOWN;
            }

            // 2. 明确未登录特征（仅检测可见元素，避免 DOM 残留隐藏节点误拒登录态）
            try {
                Locator loginButton = page.locator("a.home-header__c-no-login").first();
                if (loginButton.count() > 0 && isVisibleQuick(loginButton)) {
                    return ZhilianLoginState.SIGNED_OUT;
                }
            } catch (Exception e) {
                log.debug("智联招聘：检查登录按钮时异常: {}", e.getMessage());
            }

            // 严格匹配智联 Passport 登录/扫码面板，避免将页面常驻 APP/小程序下载二维码误判为登录面板
            try {
                Locator loginPanel = page.locator(ZHILIAN_LOGIN_PANEL_SELECTOR).first();
                if (loginPanel.count() > 0 && isVisibleQuick(loginPanel)) {
                    return ZhilianLoginState.SIGNED_OUT;
                }
            } catch (Exception ignore) {
            }

            boolean hasAuthCookie = hasActivePlatformAuthCookie("zhilian");
            if (needsFreshPlatformAuth("zhilian") && !hasAuthCookie) {
                return ZhilianLoginState.SIGNED_OUT;
            }

            // 3. 明确已登录特征：
            // (a) 已进入个人中心域（i.zhaopin.com / c.zhaopin.com / my.zhaopin.com）
            if (isZhilianUserCenterUrl(currentUrl)) {
                log.debug("智联招聘登录检测：当前处于个人中心域，判定已登录");
                return ZhilianLoginState.SIGNED_IN;
            }

            // (b) 浏览器上下文存在有效未过期的智联登录态 Cookie（at / rt）
            if (hasAuthCookie) {
                log.debug("智联招聘登录检测：检测到有效智联登录态 Cookie，判定已登录");
                return ZhilianLoginState.SIGNED_IN;
            }

            // (c) 页面可见明确的已登录用户信息容器（兼容测试环境无上下文或页面 Cookie 策略变化）
            try {
                Locator userContainer = page.locator(ZHILIAN_LOGGED_IN_USER_SELECTOR).first();
                if (userContainer.count() > 0 && isVisibleQuick(userContainer)) {
                    String txt = null;
                    try {
                        txt = userContainer.textContent(
                                new Locator.TextContentOptions().setTimeout(BOSS_LOGIN_PROBE_TIMEOUT));
                    } catch (Exception ignored) {
                    }
                    if (txt == null || !txt.contains("登录")) {
                        log.debug("智联招聘登录检测：存在已登录用户信息容器，判定已登录");
                        return ZhilianLoginState.SIGNED_IN;
                    }
                }
            } catch (Exception ignore) {
            }

            // 导航或前端渲染中尚未出现明确特征，保持 UNKNOWN 等待下次检测
            return ZhilianLoginState.UNKNOWN;
        } catch (Exception e) {
            log.debug("智联招聘：检查登录状态异常: {}", e.getMessage());
            return ZhilianLoginState.UNKNOWN;
        }
    }

    /**
     * 跨同上下文智联标签页探测登录态：
     * 兼容用户在智联首页手动点击「登录/注册」或扫码后新开标签页完成登录、而原 zhilianPage 停留在未刷新旧页的场景。
     */
    ZhilianLoginState observeZhilianLoginAcrossContext(Page primaryPage) {
        return observeZhilianSession(primaryPage).state();
    }

    private record ZhilianLoginObservation(ZhilianLoginState state, Page signedInPage) {}

    private ZhilianLoginObservation observeZhilianSession(Page primaryPage) {
        ZhilianLoginState primaryState = observeZhilianLogin(primaryPage);
        if (primaryState == ZhilianLoginState.SIGNED_IN) {
            return new ZhilianLoginObservation(primaryState, primaryPage);
        }
        if (context != null && !browserClosed) {
            try {
                List<Page> pages = context.pages();
                if (pages != null) {
                    for (Page candidate : new ArrayList<>(pages)) {
                        if (candidate == null || candidate == primaryPage
                                || candidate == bossPage || candidate == liepinPage || candidate == job51Page) {
                            continue;
                        }
                        try {
                            if (candidate.isClosed()) {
                                continue;
                            }
                            String candidateUrl = readLivePageUrl(candidate);
                            if (candidateUrl == null || !isZhilianBusinessUrl(candidateUrl)) {
                                continue;
                            }
                            if (observeZhilianLogin(candidate) == ZhilianLoginState.SIGNED_IN) {
                                if (!isLoggedIn("zhilian")) {
                                    log.info("智联招聘登录检测：在同上下文其他智联标签页检测到已登录态 ({})", stripUrlQuery(candidateUrl));
                                } else {
                                    log.debug("智联招聘登录检测：同上下文其他智联标签页仍处于已登录态 ({})", stripUrlQuery(candidateUrl));
                                }
                                return new ZhilianLoginObservation(ZhilianLoginState.SIGNED_IN, candidate);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return new ZhilianLoginObservation(primaryState, null);
    }

    /**
     * 检查智联招聘是否已登录（纯只读探测，绝不在后台轮询中触发跳转/点击副作用）
     */
    boolean checkIfZhilianLoggedIn() {
        return observeZhilianLoginAcrossContext(zhilianPage) == ZhilianLoginState.SIGNED_IN;
    }

    /**
     * 设置智联招聘登录状态监控
     *
     * @param page 页面实例
     */
    private void setupZhilianLoginMonitoring(Page page) {
        // 监听页面导航事件，检测URL变化
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame()) {
                if (!zhilianMonitoringPaused && !isPlaywrightBusy()) {
                    checkZhilianLoginStatus(page);
                }
            }
        });

        log.info("智联招聘平台登录状态监控已启用");
    }

    /**
     * 检查智联招聘登录状态（支持扫码成功后同步与会话过期回写未登录态）
     *
     * @param page 页面实例
     */
    void checkZhilianLoginStatus(Page page) {
        try {
            ZhilianLoginState observed = observeZhilianLoginAcrossContext(page);
            if (observed == ZhilianLoginState.SIGNED_OUT) {
                setLoginStatus("zhilian", false);
                logZhilianProbeDiagnosticIfNeeded(page, observed);
            } else if (observed == ZhilianLoginState.SIGNED_IN) {
                lastZhilianDiagKey = "";
                if (!isLoggedIn("zhilian")) {
                    onZhilianLoginSuccess();
                } else {
                    syncAuthCookiesIfRotated("zhilian", "zhilian session cookie rotated", false);
                }
            } else {
                logZhilianProbeDiagnosticIfNeeded(page, observed);
            }
        } catch (Exception e) {
            // 忽略检查过程中的异常，避免影响正常流程
            log.debug("检查智联招聘平台登录状态时发生异常: {}", e.getMessage());
        }
    }

    private void logZhilianProbeDiagnosticIfNeeded(Page page, ZhilianLoginState observed) {
        if (isLoggedIn("zhilian") || page == null) {
            return;
        }
        String url = safePageUrl(page);
        if (!isZhilianBusinessUrl(url)) {
            return;
        }
        boolean hasAuthCookie = hasActivePlatformAuthCookie("zhilian");
        int openZhilianTabs = countOpenZhilianTabs();
        String hostPath = stripUrlQuery(url);
        String diagKey = observed + "|" + hostPath + "|" + hasAuthCookie + "|" + openZhilianTabs;
        if (!diagKey.equals(lastZhilianDiagKey)) {
            lastZhilianDiagKey = diagKey;
            log.info("智联登录探测未命中已登录态：state={}，url={}，hasAuthCookie={}，openZhilianTabs={}",
                    observed, hostPath, hasAuthCookie, openZhilianTabs);
        }
    }

    private int countOpenZhilianTabs() {
        if (context == null || browserClosed) {
            return 0;
        }
        int count = 0;
        try {
            List<Page> pages = context.pages();
            if (pages != null) {
                for (Page candidate : new ArrayList<>(pages)) {
                    if (candidate == null) {
                        continue;
                    }
                    try {
                        if (!candidate.isClosed() && isZhaopinHost(safePageUrl(candidate))) {
                            count++;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return count;
    }

    private Page adoptOpenZhilianPageIfClosed() {
        if (context == null || browserClosed) {
            return null;
        }
        if (zhilianPage != null) {
            try {
                if (!zhilianPage.isClosed()) {
                    return zhilianPage;
                }
            } catch (Exception ignored) {
            }
        }
        try {
            List<Page> pages = context.pages();
            if (pages != null) {
                for (Page candidate : new ArrayList<>(pages)) {
                    if (candidate == null || candidate == bossPage || candidate == liepinPage || candidate == job51Page) {
                        continue;
                    }
                    try {
                        if (candidate.isClosed()) {
                            continue;
                        }
                        String url = safePageUrl(candidate);
                        if (isZhaopinHost(url)) {
                            zhilianPage = candidate;
                            setupZhilianLoginMonitoring(candidate);
                            log.info("智联招聘原标签页已关闭，自动接管当前打开的智联标签页: {}", stripUrlQuery(url));
                            return candidate;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /**
     * 主动触发智联招聘登录：按需拉起浏览器与智联标签页，直接打开官方登录页并尝试切换二维码入口后立即返回，
     * 后续由后台登录监控（onFrameNavigated + scheduledLoginCheck）异步检测扫码结果，避免长时间占用共享 Playwright 线程。
     */
    public void triggerZhilianLogin() {
        withForegroundBrowserOperation(() -> {
            ensurePlatformReady("zhilian");
            return callOnPlaywright(() -> triggerZhilianLoginOnPage(zhilianPage));
        });
    }

    boolean triggerZhilianLoginOnPage(Page targetPage) {
        if (targetPage == null) {
            throw new RuntimeException("智联招聘页面未初始化");
        }
        try {
            if (focusSignedInZhilianPage(targetPage)) {
                log.info("检测到已登录智联招聘，跳过登录触发");
                return true;
            }
            bringPageToFront(targetPage);

            // 未登录时直接导航至官方 Passport 登录页（不再滞留在首页盲找二维码按钮）
            String currentUrl = safePageUrl(targetPage);
            if (prepareExpiredSessionLogin("zhilian") || !isZhilianLoginUrl(currentUrl)) {
                try {
                    targetPage.navigate(ZHILIAN_LOGIN_URL, new Page.NavigateOptions()
                            .setTimeout(60_000)
                            .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                } catch (Exception navEx) {
                    if (com.zeqi.application.util.UserFriendlyErrorTranslator.isBrowserFatalError(navEx) || targetPage.isClosed()) {
                        throw navEx;
                    }
                    if (focusSignedInZhilianPage(targetPage)) return true;
                    if (!isZhilianLoginUrl(safePageUrl(targetPage))) {
                        throw new RuntimeException("打开智联招聘登录页失败: " + navEx.getMessage(), navEx);
                    }
                    log.debug("智联登录页导航出现非致命异常但已到达登录域: {}", navEx.getMessage());
                }
            }

            // 若 Passport 自动 SSO 跳转回已登录业务页，直接同步登录态
            if (focusSignedInZhilianPage(targetPage)) return true;
            if (!isZhilianLoginUrl(safePageUrl(targetPage))) {
                throw new IllegalStateException("未能打开智联招聘登录页，请重试");
            }

            // 等待登录面板渲染（短暂非致命等待，避免卡住 HTTP 请求）
            try {
                targetPage.waitForSelector(
                        ZHILIAN_LOGIN_PANEL_SELECTOR,
                        new Page.WaitForSelectorOptions().setTimeout(8_000)
                );
            } catch (Exception waitEx) {
                if (com.zeqi.application.util.UserFriendlyErrorTranslator.isBrowserFatalError(waitEx) || targetPage.isClosed()) {
                    throw waitEx;
                }
                log.debug("智联登录页等待面板元素超时（可继续手动扫码）: {}", waitEx.getMessage());
            }

            if (focusSignedInZhilianPage(targetPage)) return true;

            bringPageToFront(targetPage);
            // 若当前处于账号/短信登录视图，尝试切换至二维码扫码视图
            try {
                Locator qrToggle = targetPage.locator("div.zppp-panel-normal-bar__img").first();
                if (qrToggle.count() > 0 && isVisibleQuick(qrToggle)) {
                    qrToggle.click(new Locator.ClickOptions().setTimeout(DEFAULT_TIMEOUT));
                    log.info("已切换到智联二维码登录页面，等待用户在浏览器扫码（后台登录监控将自动同步登录态）");
                } else {
                    log.info("智联登录页已就绪，等待用户在浏览器扫码（后台登录监控将自动同步登录态）");
                }
            } catch (Exception clickEx) {
                if (com.zeqi.application.util.UserFriendlyErrorTranslator.isBrowserFatalError(clickEx) || targetPage.isClosed()) {
                    throw clickEx;
                }
                log.debug("智联二维码切换按钮点击失败（登录页已打开，可手动选择扫码）: {}", clickEx.getMessage());
            }
            markLoginInteractionActive("zhilian");
            return false;
        } catch (RuntimeException e) {
            log.error("触发智联登录流程失败: {}", e.getMessage(), e);
            throw e;
        } catch (Exception e) {
            log.error("触发智联登录流程失败: {}", e.getMessage(), e);
            throw new RuntimeException("触发智联登录流程失败", e);
        }
    }

    private boolean focusSignedInZhilianPage(Page primaryPage) {
        Page signedInPage = observeZhilianSession(primaryPage).signedInPage();
        if (signedInPage == null) return false;
        signedInPage.bringToFront();
        onZhilianLoginSuccess();
        return true;
    }

    /**
     * 主动触发猎聘登录：无已存凭证时冷启动直达官方登录页；已在登录/passport/扫码页时仅置前不重跳、不重复切换模式。
     */
    public boolean triggerLiepinLogin() {
        return withForegroundBrowserOperation(() -> {
            boolean freshColdLogin = ensurePlatformReadyForLogin("liepin");
            return callOnPlaywright(() -> triggerLiepinLoginOnPage(liepinPage, freshColdLogin));
        });
    }

    boolean triggerLiepinLoginOnPage(Page targetPage) {
        return triggerLiepinLoginOnPage(targetPage, false);
    }

    boolean triggerLiepinLoginOnPage(Page targetPage, boolean freshColdLogin) {
        if (targetPage == null) {
            throw new RuntimeException("猎聘页面未初始化");
        }
        bringPageToFront(targetPage);
        if (observeLiepinLogin(targetPage) == LiepinLoginState.SIGNED_IN) {
            onLiepinLoginSuccess();
            return true;
        }

        String currentUrl = readLivePageUrl(targetPage);
        if (currentUrl == null || currentUrl.isBlank()) {
            currentUrl = safePageUrl(targetPage);
        }
        boolean isBlank = currentUrl == null || currentUrl.isBlank() || currentUrl.toLowerCase(Locale.ROOT).startsWith("about:");
        boolean alreadyOnLogin = !isBlank && (isLiepinLoginUrl(currentUrl)
                || isOAuthOrThirdPartyLoginUrl(currentUrl)
                || isOnLiepinLoginUi(targetPage));

        boolean navigatedNow = false;
        if (prepareExpiredSessionLogin("liepin") || !alreadyOnLogin) {
            try {
                targetPage.navigate(LIEPIN_LOGIN_URL, new Page.NavigateOptions()
                        .setTimeout(60_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                navigatedNow = true;
                try { Thread.sleep(800); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            } catch (Exception navEx) {
                if (observeLiepinLogin(targetPage) == LiepinLoginState.SIGNED_IN) {
                    onLiepinLoginSuccess();
                    return true;
                }
                String afterUrl = readLivePageUrl(targetPage);
                if (afterUrl == null || afterUrl.isBlank()) {
                    afterUrl = safePageUrl(targetPage);
                }
                boolean reachedLogin = afterUrl != null && afterUrl.startsWith("http")
                        && (isLiepinLoginUrl(afterUrl) || isOAuthOrThirdPartyLoginUrl(afterUrl) || isOnLiepinLoginUi(targetPage));
                if (!reachedLogin) {
                    throw new RuntimeException("打开猎聘登录页失败: " + navEx.getMessage(), navEx);
                }
                navigatedNow = true;
                log.debug("猎聘登录导航出现异常，页面已落到登录地址: {}", navEx.getMessage());
            }
        }

        if (observeLiepinLogin(targetPage) == LiepinLoginState.SIGNED_IN) {
            onLiepinLoginSuccess();
            return true;
        }

        bringPageToFront(targetPage);
        // 仅在刚打开登录页且尚未展示二维码视图时尝试一次自动切换；重复点登录只置前当前页，避免把扫码切回短信/密码页
        if ((navigatedNow || freshColdLogin) && !isLiepinQrViewVisible(targetPage)) {
            try {
                Locator qrSwitch = findFirstVisibleMatch(targetPage.locator(".switch-type-mask-img-box"), 4);
                if (qrSwitch != null) {
                    qrSwitch.click(new Locator.ClickOptions().setTimeout(DEFAULT_TIMEOUT));
                    log.info("已切换到猎聘二维码登录页面，等待用户扫码...");
                } else {
                    Locator qrImg = findFirstVisibleMatch(targetPage.locator("img[src*='qrcode-btn']"), 4);
                    if (qrImg != null) {
                        try {
                            qrImg.click(new Locator.ClickOptions().setTimeout(DEFAULT_TIMEOUT));
                        } catch (Exception ignored) {
                            try {
                                Locator parentBtn = qrImg.locator("xpath=ancestor::button[1] | xpath=ancestor::*[contains(@class,'btn')][1]").first();
                                if (parentBtn.count() > 0 && isVisibleQuick(parentBtn)) {
                                    parentBtn.click(new Locator.ClickOptions().setTimeout(DEFAULT_TIMEOUT));
                                }
                            } catch (Exception ignored2) {}
                        }
                        log.info("已通过二维码按钮切换到猎聘扫码登录状态");
                    } else {
                        log.info("已在受控浏览器打开猎聘登录页，等待用户扫码登录...");
                    }
                }
            } catch (Exception e) {
                log.debug("猎聘二维码按钮自动切换失败（登录页已打开，可手动点二维码登录）: {}", e.getMessage());
            }
        } else {
            log.info("猎聘已处于登录或扫码界面，仅置前当前标签页（不重复导航或切换）");
        }
        markLoginInteractionActive("liepin");
        return false;
    }

    private boolean isOnLiepinLoginUi(Page page) {
        if (page == null) return false;
        try {
            return findFirstVisibleMatch(page.locator(
                    ".switch-type-mask-img-box, img[src*='qrcode-btn'], " +
                    "[class*='login-dialog'], [class*='login-modal'], [class*='passport-login'], " +
                    "[class*='qrcode-login'], [class*='wx-qrcode']"
            ), 6) != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isLiepinQrViewVisible(Page page) {
        if (page == null) return false;
        try {
            return findFirstVisibleMatch(page.locator(
                    "[class*='qrcode-login'] img, [class*='qrcode-login'] canvas, " +
                    "[class*='scan-qrcode'] img, [class*='scan-qrcode'] canvas, " +
                    "img[src*='weixin.qq.com/cgi-bin/showqrcode'], img[src*='login/qrcode']"
            ), 4) != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 智联招聘登录成功回调
     */
    private void onZhilianLoginSuccess() {
        log.info("智联招聘平台登录成功");
        lastZhilianDiagKey = "";

        // 更新登录状态并通知
        setLoginStatus("zhilian", true);

        // 登录成功时保存 Cookie 到数据库
        syncAuthCookiesIfRotated("zhilian", "login success", true);
    }

    /**
     * 主动保存智联招聘Cookie到数据库（用于调试/验证）
     */
    public void saveZhilianCookiesToDb(String remark) {
        saveCookiesToDb("zhilian", remark);
    }

    public record ValidatedPlatformUrl(String normalizedUrl, String platform) {}

    public record OpenUrlResult(boolean opened, String platform, String mode, String message) {}

    /**
     * 校验并标准化招聘平台原岗链接：仅放行 Boss直聘 / 智联招聘 / 猎聘 / 51job 的 http(s) 域名，
     * 杜绝把非招聘站、本机地址或非 http 协议传入受控浏览器。
     */
    public static ValidatedPlatformUrl validatePlatformJobUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("职位原页链接不能为空");
        }
        String trimmed = rawUrl.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char ch = trimmed.charAt(i);
            if (Character.isISOControl(ch) || Character.isWhitespace(ch)) {
                throw new IllegalArgumentException("职位原页链接包含非法空白或控制字符");
            }
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("职位原页链接格式无效");
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new IllegalArgumentException("仅支持打开 http/https 职位链接");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("职位原页链接不支持携带认证信息");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("职位原页链接缺少有效域名");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        while (lowerHost.endsWith(".")) {
            lowerHost = lowerHost.substring(0, lowerHost.length() - 1);
        }
        String platform = resolvePlatformByHost(lowerHost);
        if (platform == null) {
            throw new IllegalArgumentException("仅支持在受控浏览器中打开 Boss直聘、智联招聘、猎聘、51job 或外聘网职位页面");
        }
        return new ValidatedPlatformUrl(uri.toASCIIString(), platform);
    }

    private static String resolvePlatformByHost(String lowerHost) {
        if (matchesDomain(lowerHost, BOSS_DOMAIN)) return "boss";
        if (matchesDomain(lowerHost, ZHILIAN_DOMAIN)) return "zhilian";
        if (matchesDomain(lowerHost, LIEPIN_DOMAIN)) return "liepin";
        if (matchesDomain(lowerHost, JOB51_DOMAIN)) return "51job";
        if (matchesDomain(lowerHost, "wpinjobs.com")) return "wpin";
        return null;
    }

    private static boolean matchesDomain(String host, String rootDomain) {
        return host.equals(rootDomain) || host.endsWith("." + rootDomain);
    }

    /**
     * 在择栖已登录的受控浏览器中以新标签页打开职位原页，方便用户带登录态查看完整信息与直接沟通：
     * 1. 若受控浏览器已运行，优先通过同 profile 的 Chromium 单实例 IPC 唤起新标签页并置前（扫描运行中也能秒开且零干扰）；
     * 2. 若受控浏览器未启动，按需拉起持久化上下文并注入该平台已存 Cookie 后直接打开原岗页。
     */
    public OpenUrlResult openUrlInControlledBrowser(String rawUrl, String platformHint) {
        return withForegroundBrowserOperation(() -> openControlledUrl(rawUrl));
    }

    private OpenUrlResult openControlledUrl(String rawUrl) {
        ValidatedPlatformUrl validated = validatePlatformJobUrl(rawUrl);
        String targetPlatform = validated.platform();
        String url = validated.normalizedUrl();

        if (isInitialized()) {
            if (hasPendingCookieClear(targetPlatform) || loggingOutPlatforms.contains(targetPlatform)) {
                throw new IllegalStateException("上次退出的凭证尚未清理，请稍后重试");
            }
            if (!isPlaywrightBusy() && !isPlatformReady(targetPlatform)) {
                try {
                    runOnPlaywright(() -> injectSavedCookiesIfPresent(targetPlatform));
                } catch (Exception e) {
                    log.debug("打开原页前补注 {} Cookie 失败（继续打开）: {}", targetPlatform, e.getMessage());
                }
            }
            if (activateExistingTab(url)) {
                return new OpenUrlResult(true, targetPlatform, "CONTROLLED_TAB", "已在受控浏览器切换到该职位原页");
            }
            if (openViaRunningBrowserProcess(url)) {
                return new OpenUrlResult(true, targetPlatform, "CONTROLLED_HANDOFF", "已在受控浏览器新标签页打开职位原页");
            }
            if (!isPlaywrightBusy()) {
                runOnPlaywright(() -> openNewTabOnPlaywrightThread(url));
                return new OpenUrlResult(true, targetPlatform, "CONTROLLED_TAB", "已在受控浏览器新标签页打开职位原页");
            }
            return new OpenUrlResult(false, targetPlatform, "BUSY_FALLBACK", "受控浏览器正在扫描，已回退系统浏览器打开");
        }

        ensureBrowserContextReady();
        runOnPlaywright(() -> {
            ensureProfileCookieClearCompleted(targetPlatform);
            if (hasPendingCookieClear(targetPlatform) || loggingOutPlatforms.contains(targetPlatform)) {
                throw new IllegalStateException("上次退出的凭证尚未清理，请稍后重试");
            }
            injectSavedCookiesIfPresent(targetPlatform);
            openNewTabOnPlaywrightThread(url);
        });
        return new OpenUrlResult(true, targetPlatform, "CONTROLLED_LAUNCHED", "已拉起受控浏览器并打开职位原页");
    }

    /**
     * 已经开着同一页就切过去，不再新开。
     * 共用你自己的浏览器后，反复点「看公告」否则会堆一屏重复标签。
     */
    private boolean activateExistingTab(String url) {
        if (context == null || browserClosed) {
            return false;
        }
        try {
            String target = stripUrlQuery(url);
            if (target == null || target.isBlank()) {
                return false;
            }
            for (Page page : context.pages()) {
                if (page.isClosed()) {
                    continue;
                }
                String current = stripUrlQuery(page.url());
                if (current != null && current.equals(target)) {
                    page.bringToFront();
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean openViaRunningBrowserProcess(String url) {
        ActiveBrowserSession session = activeBrowserSession;
        if (session == null || !session.browser().executablePath().toFile().isFile()) {
            return false;
        }
        ResolvedBrowser resolved = session.browser();
        try {
            verifyCustomBrowserTarget(resolved);
            ProcessBuilder pb = new ProcessBuilder(
                    resolved.executablePath().toString(),
                    "--user-data-dir=" + session.profileDir(),
                    url
            );
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Process proc = pb.start();
            boolean exited = proc.waitFor(2, TimeUnit.SECONDS);
            if (exited && proc.exitValue() != 0) {
                log.debug("受控浏览器单实例 IPC 打开标签页返回非零退出码: {}", proc.exitValue());
                return false;
            }
            log.info("已通过受控浏览器打开原页: {}", stripUrlQuery(url));
            return true;
        } catch (Exception e) {
            log.debug("受控浏览器单实例 IPC 唤起失败: {}", e.getMessage());
            return false;
        }
    }

    private static void verifyCustomBrowserTarget(ResolvedBrowser browser) {
        if (browser.source() == BrowserSource.CUSTOM
                && !browser.executablePath().equals(
                        BrowserLauncherResolver.validateCustomBrowserPath(browser.executablePath().toString()))) {
            throw new IllegalStateException("自定义浏览器指向的文件已变更，请在设置中重新选择");
        }
    }

    private void openNewTabOnPlaywrightThread(String url) {
        if (context == null || browserClosed) {
            throw new IllegalStateException("受控浏览器上下文不可用");
        }
        if (activateExistingTab(url)) {
            return;
        }
        Page tab = context.newPage();
        tab.setDefaultTimeout(DEFAULT_TIMEOUT);
        closeStartupBlankPagesIfAny();
        tab.bringToFront();
        try {
            tab.navigate(url, new Page.NavigateOptions()
                    .setTimeout(6_000)
                    .setWaitUntil(WaitUntilState.COMMIT));
        } catch (RuntimeException e) {
            closeQuietly(tab, "未打开的原页标签页");
            throw e;
        }
        tab.bringToFront();
    }

    private void injectSavedCookiesIfPresent(String key) {
        injectSavedCookiesIfMissingAuth(key);
    }

    /** 沿用当前资料目录的会话，只有缺少凭证或其他目录已存入更新的有效快照时才补注。 */
    boolean injectSavedCookiesIfMissingAuth(String platform) {
        if (cookieService == null || context == null || browserClosed || platform == null || platform.isBlank()) {
            return false;
        }
        String key;
        try {
            key = normalizePlatform(platform);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (needsFreshPlatformAuth(key)) {
            return false;
        }
        String domain = platformDomain(key);
        try {
            List<Cookie> existingCookies = readPlatformCookies(key);
            boolean hasProfileAuth = hasUsableAuthCookie(key, existingCookies);
            ActiveBrowserSession session = activeBrowserSession;
            Path profileDir = session != null ? session.profileDir() : null;
            CookieEntity cookieEntity = hasProfileAuth && profileDir == null
                    ? null : cookieService.getCookieByPlatform(key);
            String raw = cookieEntity != null ? cookieEntity.getCookieValue() : null;
            List<Cookie> savedCookies = raw != null && !raw.isBlank()
                    ? filterCookiesByDomain(parseCookiesFromString(raw), domain) : List.of();
            long savedTimestamp = cookieTimestamp(cookieEntity);
            Long profileTimestamp = hasProfileAuth && profileDir != null ? readProfileCookieTimestamp(profileDir, key) : null;
            boolean useNewerSnapshot = profileTimestamp != null && savedTimestamp > profileTimestamp
                    && hasUsableAuthCookie(key, savedCookies);
            if (hasProfileAuth && !useNewerSnapshot) {
                if (profileTimestamp == null && profileDir != null) {
                    // 首次遇到旧资料目录，沿用本地会话，并记录当前备份的时间作为比较基线。
                    recordProfileCookieTimestamp(profileDir, key, savedTimestamp);
                }
                log.info("浏览器持久化上下文已存在有效 {} 登录态 Cookie，跳过数据库旧快照覆盖", key);
                recordDiagnostic(key, BrowserDiagnosticsService.CAT_COOKIE_SYNC, "INFO",
                        "SKIP_INJECT_PROFILE_FRESH",
                        "当前浏览器 Profile 已含有效鉴权凭证，跳过数据库旧快照回灌",
                        buildCookieMetadataMap(key, existingCookies, false));
                return false;
            }
            if (raw != null && !raw.isBlank()) {
                if (!savedCookies.isEmpty() && !needsFreshPlatformAuth(key)) {
                    if (useNewerSnapshot) {
                        clearPlatformCookiesOnPlaywrightThread(key, domain);
                    }
                    try {
                        context.addCookies(savedCookies);
                    } catch (Exception e) {
                        if (useNewerSnapshot) {
                            context.addCookies(existingCookies);
                        }
                        throw e;
                    }
                    if (profileDir != null && hasUsableAuthCookie(key, savedCookies)) {
                        recordProfileCookieTimestamp(profileDir, key, savedTimestamp);
                    }
                    log.info("已从本地数据库同步 {} 的 Cookie，共 {} 条", key, savedCookies.size());
                    recordDiagnostic(key, BrowserDiagnosticsService.CAT_COOKIE_SYNC, "INFO",
                            "INJECT_FROM_DB",
                            "已从本地数据库同步 " + savedCookies.size() + " 条 Cookie",
                            buildCookieMetadataMap(key, savedCookies, false));
                    return true;
                }
                log.warn("解析 {} Cookie 失败，未能补注任何 Cookie", key);
            } else {
                log.info("数据库未找到 {} Cookie 或值为空，跳过 Cookie 补注", key);
            }
        } catch (Exception e) {
            log.warn("从数据库补注 {} Cookie 失败: {}", key, e.getMessage());
        }
        return false;
    }

    /**
     * 非阻塞触发全平台 Cookie 轮换同步（扫描完成后调用）：
     * 若当前已在 Playwright 线程则就地执行；否则仅在空闲时提交，绝不阻塞主流程。
     */
    public void trySyncRotatedCookies(String platform, String remark) {
        if (platform == null || platform.isBlank()) {
            return;
        }
        String key;
        try {
            key = normalizePlatform(platform);
        } catch (IllegalArgumentException e) {
            return;
        }
        if (!isInitialized() || !isLoggedIn(key)) {
            return;
        }
        if (onPlaywrightThread()) {
            syncAuthCookiesIfRotated(key, remark, false);
        } else {
            tryRunOnPlaywright(() -> syncAuthCookiesIfRotated(key, remark, false));
        }
    }

    /**
     * 当平台关键鉴权 Cookie 发生轮换/续期（SHA-256 摘要变化）时，节流回写 SQLite，
     * 防止数据库备份停留在陈旧快照导致后续恢复失效。
     */
    boolean syncAuthCookiesIfRotated(String platform, String remark, boolean force) {
        return syncAuthCookiesIfRotated(platform, remark, force, force);
    }

    private boolean syncAuthCookiesIfRotated(String platform, String remark, boolean force, boolean skipInterval) {
        if (context == null || browserClosed || cookieService == null || platform == null || platform.isBlank()) {
            return false;
        }
        String key;
        try {
            key = normalizePlatform(platform);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (needsFreshPlatformAuth(key)) {
            return false;
        }
        try {
            List<Cookie> cookies = readPlatformCookies(key);
            String currentHash = computeActiveAuthCookieHash(key, cookies);
            if (currentHash.isEmpty()) {
                return false;
            }
            String previousHash = lastSavedAuthCookieHash.get(key);
            long now = System.currentTimeMillis();
            if (!force) {
                if (currentHash.equals(previousHash)) {
                    return false;
                }
                Long lastMs = lastCookieRotationSyncMs.get(key);
                if (!skipInterval && previousHash != null && lastMs != null
                        && (now - lastMs) < COOKIE_ROTATION_SYNC_MIN_INTERVAL_MS) {
                    return false;
                }
            }
            String effectiveRemark = (remark != null && !remark.isBlank()) ? remark : (key + " cookie rotated");
            return saveCookieSnapshot(key, cookies, currentHash, effectiveRemark);
        } catch (Exception e) {
            log.debug("检查并同步 {} 轮换 Cookie 失败（忽略）: {}", key, e.getMessage());
            return false;
        }
    }

    private boolean saveCookieSnapshot(String key, List<Cookie> cookies, String authHash, String remark)
            throws JsonProcessingException {
        if (needsFreshPlatformAuth(key)) {
            return false;
        }
        String previousHash = lastSavedAuthCookieHash.get(key);
        boolean hashChanged = !authHash.isEmpty() && !authHash.equals(previousHash);
        String cookieJson = new ObjectMapper().writeValueAsString(cookies);
        if (!cookieService.saveOrUpdateCookie(key, cookieJson, remark)) {
            return false;
        }
        if (!authHash.isEmpty()) {
            lastSavedAuthCookieHash.put(key, authHash);
            lastCookieRotationSyncMs.put(key, System.currentTimeMillis());
            ActiveBrowserSession session = activeBrowserSession;
            if (session != null) {
                try {
                    CookieEntity saved = cookieService.getCookieByPlatform(key);
                    if (saved != null && cookieJson.equals(saved.getCookieValue())) {
                        recordProfileCookieTimestamp(session.profileDir(), key, cookieTimestamp(saved));
                    }
                } catch (RuntimeException e) {
                    log.debug("读取 {} 凭证同步时间失败", key);
                }
            }
        } else {
            clearSavedAuthCookieHash(key);
        }
        String code = (remark != null && remark.toLowerCase(Locale.ROOT).contains("login"))
                ? "SAVE_ON_LOGIN"
                : "SAVE_ON_ROTATION";
        recordDiagnostic(key, BrowserDiagnosticsService.CAT_COOKIE_SYNC, "INFO", code,
                "SAVE_ON_LOGIN".equals(code)
                        ? "登录成功，已同步保存最新凭证快照（共 " + cookies.size() + " 条）"
                        : "检测到鉴权凭证更新，已增量同步至本地库（共 " + cookies.size() + " 条）",
                buildCookieMetadataMap(key, cookies, hashChanged));
        log.info("保存 {} Cookie 成功，共 {} 条", key, cookies.size());
        return true;
    }

    private static long cookieTimestamp(CookieEntity cookie) {
        return cookie != null && cookie.getUpdatedAt() != null
                ? cookie.getUpdatedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                : 0L;
    }

    private Long readProfileCookieTimestamp(Path profileDir, String key) {
        try {
            return BrowserProfileState.syncTimestamp(profileDir, key);
        } catch (IOException | RuntimeException e) {
            log.debug("读取 {} 浏览器凭证同步时间失败", key);
            return null;
        }
    }

    private void recordProfileCookieTimestamp(Path profileDir, String key, long timestamp) {
        try {
            BrowserProfileState.recordSyncTimestamp(profileDir, key, timestamp);
        } catch (IOException | RuntimeException e) {
            log.debug("保存 {} 浏览器凭证同步时间失败", key);
        }
    }

    private List<Cookie> readPlatformCookies(String key) {
        return filterCookiesByDomain(Objects.requireNonNull(context.cookies()), platformDomain(key));
    }

    private boolean needsFreshPlatformAuth(String key) {
        return loggingOutPlatforms.contains(key) || explicitlyLoggedOutPlatforms.contains(key)
                || rejectedAuthCookieIds.containsKey(key) || hasPendingCookieClear(key);
    }

    private boolean hasUsableAuthCookie(String key, List<Cookie> cookies) {
        Set<String> rejected = rejectedAuthCookieIds.get(key);
        if (rejected != null && rejected.contains(UNKNOWN_REJECTED_AUTH)) {
            return false;
        }
        long nowEpochSec = System.currentTimeMillis() / 1000L;
        return cookies.stream().anyMatch(cookie -> isActiveAuthCookie(key, cookie, nowEpochSec)
                && (rejected == null || !rejected.contains(authCookieId(cookie))));
    }

    private static boolean isAuthCookie(String key, Cookie cookie) {
        return cookie != null && cookie.name != null && cookie.value != null && !cookie.value.isBlank()
                && isPlatformAuthCookie(key, cookie.name, cookie.value);
    }

    private static boolean isActiveAuthCookie(String key, Cookie cookie, long nowEpochSec) {
        return isAuthCookie(key, cookie)
                && (cookie.expires == null || cookie.expires <= 0 || cookie.expires > nowEpochSec);
    }

    private static String authCookieId(Cookie cookie) {
        return HexFormat.of().formatHex(sha256().digest(
                (cookie.name + "\0" + cookie.value).getBytes(StandardCharsets.UTF_8)));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void clearSavedAuthCookieHash(String key) {
        lastSavedAuthCookieHash.remove(key);
        lastCookieRotationSyncMs.remove(key);
    }

    private String computeActiveAuthCookieHash(String key, List<Cookie> cookies) {
        if (cookies == null || cookies.isEmpty()) {
            return "";
        }
        long nowEpochSec = System.currentTimeMillis() / 1000L;
        List<Cookie> authCookies = new ArrayList<>();
        for (Cookie cookie : cookies) {
            if (isActiveAuthCookie(key, cookie, nowEpochSec)) {
                authCookies.add(cookie);
            }
        }
        if (authCookies.isEmpty()) {
            return "";
        }
        authCookies.sort(Comparator
                .comparing((Cookie c) -> c.name == null ? "" : c.name)
                .thenComparing(c -> c.domain == null ? "" : c.domain)
                .thenComparing(c -> c.path == null ? "" : c.path)
                .thenComparing(c -> c.value == null ? "" : c.value));
        MessageDigest md = sha256();
        for (Cookie c : authCookies) {
            String expiresKey = (c.expires == null || c.expires <= 0)
                    ? "session"
                    : String.valueOf(Math.round(c.expires));
            String line = c.name + "|" + (c.domain == null ? "" : c.domain) + "|"
                    + (c.path == null ? "" : c.path) + "|" + c.value + "|" + expiresKey + "\n";
            md.update(line.getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static String platformDomain(String key) {
        return switch (key) {
            case "boss" -> BOSS_DOMAIN;
            case "liepin" -> LIEPIN_DOMAIN;
            case "51job" -> JOB51_DOMAIN;
            case "zhilian" -> ZHILIAN_DOMAIN;
            case "wpin" -> WPIN_DOMAIN;
            default -> "";
        };
    }

    /**
     * 浏览器空闲时提交后台 Cookie 保存任务，返回值表示任务是否已提交。
     * 浏览器未启动或正在处理其他任务时直接跳过，登录成功时会自动持久化 Cookie。
     */
    public boolean trySaveCookiesToDb(String platform, String remark) {
        String key = normalizePlatform(platform);
        if (!isInitialized() || needsFreshPlatformAuth(key)) {
            log.debug("暂时无法保存 {} Cookie", key);
            return false;
        }
        boolean accepted = tryRunOnPlaywright(() -> saveCookiesToDb(key, remark));
        if (!accepted) {
            log.debug("Playwright 线程正忙或已关闭，跳过保存 {} Cookie", key);
        }
        return accepted;
    }

    /**
     * 统一按平台保存 Cookie 到数据库
     *
     * @param platform 平台标识（boss/liepin/51job/zhilian）
     * @param remark   备注
     */
    public void saveCookiesToDb(String platform, String remark) {
        String key = normalizePlatform(platform);
        if (!isInitialized()) {
            log.warn("抓岗浏览器未启动，跳过保存 {} Cookie", key);
            return;
        }
        runOnPlaywright(() -> {
            if (cookieService == null || context == null || browserClosed || needsFreshPlatformAuth(key)) {
                return;
            }
            try {
                List<Cookie> cookies = readPlatformCookies(key);
                if (!"wpin".equals(key) || !cookies.isEmpty()) {
                    saveCookieSnapshot(key, cookies, computeActiveAuthCookieHash(key, cookies), remark);
                }
            } catch (Exception e) {
                log.warn("保存 {} Cookie 失败: {}", key, e.getMessage());
            }
        });
    }

    /**
     * 暂停智联招聘页面的后台登录监控（避免与业务流程并发操作页面）
     */
    public void pauseZhilianMonitoring() {
        zhilianMonitoringPaused = true;
        log.debug("智联招聘登录监控已暂停");
    }

    /**
     * 恢复智联招聘页面的后台登录监控
     */
    public void resumeZhilianMonitoring() {
        zhilianMonitoringPaused = false;
        log.debug("智联招聘登录监控已恢复");
    }

    /**
     * 检查猎聘登录状态
     *
     * @param page 页面实例
     */
    private void checkLiepinLoginStatus(Page page) {
        LiepinLoginState observed = observeLiepinLogin(page);
        if (observed == LiepinLoginState.SIGNED_OUT) {
            setLoginStatus("liepin", false);
        } else if (observed == LiepinLoginState.SIGNED_IN) {
            if (!isLoggedIn("liepin")) {
                onLiepinLoginSuccess();
            } else {
                syncAuthCookiesIfRotated("liepin", "liepin session cookie rotated", false);
            }
        }
    }

    /**
     * 猎聘登录成功回调
     */
    private void onLiepinLoginSuccess() {
        log.info("猎聘平台登录成功");

        // 更新登录状态并通知
        setLoginStatus("liepin", true);

        // 登录成功时保存 Cookie 到数据库
        syncAuthCookiesIfRotated("liepin", "login success", true);
    }

    /**
     * 主动保存猎聘Cookie到数据库（用于调试/验证）
     */
    public void saveLiepinCookiesToDb(String remark) {
        saveCookiesToDb("liepin", remark);
    }

    /**
     * 暂停猎聘页面的后台登录监控（避免与业务流程并发操作页面）
     */
    public void pauseLiepinMonitoring() {
        liepinMonitoringPaused = true;
        log.debug("猎聘登录监控已暂停");
    }

    /**
     * 恢复猎聘页面的后台登录监控
     */
    public void resumeLiepinMonitoring() {
        liepinMonitoringPaused = false;
        log.debug("猎聘登录监控已恢复");
    }

    // ==================== 外聘网（wpin）登录态管理 ====================

    enum WpinLoginState {
        SIGNED_IN,
        SIGNED_OUT,
        UNKNOWN
    }

    void setWpinPageForTest(Page page) {
        this.wpinPage = page;
    }

    private void setupWpinPlatform(boolean directToLogin) {
        log.info("开始初始化外聘网平台{}...", directToLogin ? "（直达登录页）" : "");
        injectSavedCookiesIfMissingAuth("wpin");
        String entryUrl = directToLogin ? WPIN_LOGIN_URL : WPIN_URL;
        try {
            wpinPage.navigate(entryUrl, new Page.NavigateOptions()
                    .setTimeout(45_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        } catch (Exception e) {
            log.warn("外聘网导航到 {} 异常: {}", entryUrl, e.getMessage());
        }
        try {
            wpinPage.waitForTimeout(1000);
        } catch (Exception ignored) {}
        WpinLoginState initialState = observeWpinLogin(wpinPage);
        if (initialState == WpinLoginState.SIGNED_IN) {
            setLoginStatus("wpin", true);
            syncAuthCookiesIfRotated("wpin", "外聘网初始化已登录自动保存", false);
        } else {
            setLoginStatus("wpin", false);
        }
        setupWpinLoginMonitoring(wpinPage);
    }

    private void setupWpinLoginMonitoring(Page page) {
        page.onFrameNavigated(frame -> {
            if (frame == page.mainFrame()) {
                if (!wpinMonitoringPaused && !isPlaywrightBusy()) {
                    checkWpinLoginStatus(page);
                }
            }
        });
        log.info("外聘网平台登录状态监控已启用");
    }

    public boolean checkIfWpinLoggedIn() {
        if (!isPlatformReady("wpin") || wpinPage == null || wpinPage.isClosed()) {
            return false;
        }
        return callOnPlaywright(() -> checkIfWpinLoggedIn(wpinPage));
    }

    /**
     * 纯只读三态探测外聘网登录状态（全限时 DOM 探针，绝不调用无超时 page.evaluate）：
     * 导航切换/探针瞬时异常或非业务过渡页返回 UNKNOWN（保留原态不误判掉线）。
     */
    WpinLoginState observeWpinLogin(Page page) {
        if (page == null) {
            return WpinLoginState.UNKNOWN;
        }
        try {
            String currentUrl = readLivePageUrl(page);
            if (currentUrl == null || currentUrl.isBlank() || currentUrl.toLowerCase(Locale.ROOT).startsWith("about:")) {
                return WpinLoginState.UNKNOWN;
            }
            if (!isHostMatchingDomain(currentUrl, WPIN_DOMAIN)) {
                return WpinLoginState.UNKNOWN;
            }
            String lowerPath = stripUrlQuery(currentUrl).toLowerCase(Locale.ROOT);
            if (lowerPath.contains("/members/login")
                    || lowerPath.contains("/members/register")
                    || lowerPath.contains("/members/user_getpass")) {
                return WpinLoginState.SIGNED_OUT;
            }
            boolean signedInSignal = lowerPath.contains("/personal/")
                    || hasLoginSignal(page,
                    "a[href*='logout'], a[href*='login_out'], a[href*='out.htm'], "
                            + "a[href*='/personal/index'], .J_user_info, .logined, .login_in",
                    WaitForSelectorState.ATTACHED)
                    || hasLoginSignal(page,
                    ":is(a, button, span):has-text(\"退出登录\"), "
                            + ":is(a, button, span):has-text(\"[退出]\"), "
                            + ":is(a, button, span):has-text(\"安全退出\")",
                    WaitForSelectorState.ATTACHED);
            if (signedInSignal) {
                if (!currentUrl.equals(safePageUrl(page))) {
                    return WpinLoginState.UNKNOWN;
                }
                return needsFreshPlatformAuth("wpin") && !hasActivePlatformAuthCookie("wpin")
                        ? WpinLoginState.SIGNED_OUT : WpinLoginState.SIGNED_IN;
            }
            if (hasLoginSignal(page,
                    "form[action*='/members/login'], a[href*='/members/login']",
                    WaitForSelectorState.ATTACHED)) {
                return currentUrl.equals(safePageUrl(page)) ? WpinLoginState.SIGNED_OUT : WpinLoginState.UNKNOWN;
            }
            return WpinLoginState.UNKNOWN;
        } catch (Exception e) {
            log.debug("检测外聘网登录态异常（保持 UNKNOWN 不误判掉线）: {}", e.getMessage());
            return WpinLoginState.UNKNOWN;
        }
    }

    boolean checkIfWpinLoggedIn(Page page) {
        return observeWpinLogin(page) == WpinLoginState.SIGNED_IN;
    }

    void checkWpinLoginStatus(Page page) {
        WpinLoginState observed = observeWpinLogin(page);
        if (observed == WpinLoginState.SIGNED_OUT) {
            setLoginStatus("wpin", false);
        } else if (observed == WpinLoginState.SIGNED_IN) {
            if (!isLoggedIn("wpin")) {
                setLoginStatus("wpin", true);
                clearLoginInteraction("wpin");
                syncAuthCookiesIfRotated("wpin", "外聘网登录成功自动保存", true);
            } else {
                syncAuthCookiesIfRotated("wpin", "wpin session cookie rotated", false);
            }
        }
    }

    public void triggerWpinLogin() {
        withForegroundBrowserOperation(() -> {
            triggerWpinLoginInternal();
            return null;
        });
    }

    private void triggerWpinLoginInternal() {
        markLoginInteractionActive("wpin");
        boolean directToLogin = ensurePlatformReadyForLogin("wpin");
        if (checkIfWpinLoggedIn()) {
            clearLoginInteraction("wpin");
            runOnPlaywright(() -> {
                if (wpinPage != null && !wpinPage.isClosed()) {
                    wpinPage.bringToFront();
                }
            });
            return;
        }
        runOnPlaywright(() -> {
            boolean freshLogin = prepareExpiredSessionLogin("wpin");
            if (wpinPage == null || wpinPage.isClosed()) {
                wpinPage = context.newPage();
                wpinPage.setDefaultTimeout(DEFAULT_TIMEOUT);
                attachDiagnosticResponseListener("wpin", wpinPage);
            }
            wpinPage.bringToFront();
            String currentUrl = "";
            try { currentUrl = wpinPage.url(); } catch (Exception ignored) {}
            if (freshLogin || !directToLogin || currentUrl == null || !currentUrl.toLowerCase(Locale.ROOT).contains("/members/login")) {
                wpinPage.navigate(WPIN_LOGIN_URL, new Page.NavigateOptions()
                        .setTimeout(35_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            }
            wpinPage.bringToFront();
        });
    }

    public void invalidateWpinLogin() {
        runOnPlaywright(() -> {
            markLoginExpired("wpin");
            resetWpinLoginPage();
        });
    }

    private void resetWpinLoginPage() {
        setLoginStatus("wpin", false);
        Page page = wpinPage;
        if (page == null || page.isClosed()) return;
        try {
            page.navigate("about:blank", new Page.NavigateOptions()
                    .setTimeout(5_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        } catch (Exception e) {
            wpinPage = null;
            closeQuietly(page, "外聘网过期会话页面");
        }
    }

    public void pauseWpinMonitoring() {
        wpinMonitoringPaused = true;
    }

    public void resumeWpinMonitoring() {
        wpinMonitoringPaused = false;
    }

    /**
     * 检查登录状态（Boss 支持三态只读观测、掉线回写与轮换 Cookie 节流同步）
     *
     * @param page     页面实例
     * @param platform 平台名称
     */
    void checkLoginStatus(Page page, String platform) {
        try {
            if ("boss".equals(platform)) {
                BossLoginState observed = observeBossLogin(page);
                if (observed == BossLoginState.SIGNED_OUT) {
                    if (isLoggedIn("boss")) {
                        log.warn("检测到 Boss 直聘登录态已失效（当前页={}），已同步更新为未登录", stripUrlQuery(safePageUrl(page)));
                    }
                    setLoginStatus("boss", false);
                } else if (observed == BossLoginState.SIGNED_IN) {
                    if (!isLoggedIn("boss")) {
                        onLoginSuccess("boss");
                    } else {
                        syncAuthCookiesIfRotated("boss", "boss session cookie rotated", false);
                    }
                }
            }
        } catch (Exception e) {
            // 忽略检查过程中的异常，避免影响正常流程
            log.debug("检查{}平台登录状态时发生异常: {}", platform, e.getMessage());
        }
    }

    /**
     * 登录成功回调
     *
     * @param platform 平台名称
     */
    private void onLoginSuccess(String platform) {
        log.info("{}平台登录成功", platform);

        // 更新登录状态并通知（统一使用setLoginStatus方法）
        setLoginStatus(platform, true);

        // 登录成功时保存 Cookie 到数据库（仅 boss 平台）
        if ("boss".equals(platform)) {
            syncAuthCookiesIfRotated("boss", "login success", true);
        }
    }

    /**
     * 主动触发 Boss 直聘登录流程：按需拉起受控浏览器并仅打开 Boss 标签页，置前并跳转到登录页等待用户扫码。
     */
    public boolean triggerBossLogin() {
        return withForegroundBrowserOperation(this::triggerBossLoginInternal);
    }

    private boolean triggerBossLoginInternal() {
        ensurePlatformReady("boss");
        return callOnPlaywright(() -> {
            bringPageToFront(bossPage);
            if (checkIfLoggedIn()) {
                onLoginSuccess("boss");
                return true;
            }
            String currentUrl = safePageUrl(bossPage);
            if (isBossSecurityVerifyUrl(currentUrl)) {
                markLoginInteractionActive("boss");
                return false;
            }
            if (prepareExpiredSessionLogin("boss") || !isBossLoginUrl(currentUrl)) {
                bossPage.navigate("https://www.zhipin.com/web/user/?ka=header-login",
                        new Page.NavigateOptions()
                                .setTimeout(60_000)
                                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            }
            bringPageToFront(bossPage);
            // 如果登录框默认在手机号页，尝试切换为 App 扫码登录
            try {
                Locator qrSwitch = bossPage.locator(":is(.btn-sign-switch, .qr-code-switch, .switch-tip):visible").first();
                qrSwitch.waitFor(new Locator.WaitForOptions().setTimeout(BOSS_LOGIN_PROBE_TIMEOUT));
                qrSwitch.click(new Locator.ClickOptions().setTimeout(3_000));
            } catch (Exception ignore) {}
            markLoginInteractionActive("boss");
            log.info("已在受控浏览器中打开 Boss 登录页，等待用户扫码登录...");
            return false;
        });
    }

    /**
     * 主动保存 Boss Cookie 到数据库（用于调试/验证）
     */
    public void saveBossCookiesToDb(String remark) {
        saveCookiesToDb("boss", remark);
    }

    /**
     * 在不拉起浏览器的前提下，检查本地是否保存了该平台可用（未过期且非手动退出）的登录凭证。
     * 用于懒启动待命期间向前端展示「已存凭证 · 按需唤醒」，并允许用户一键发起扫描时自动唤醒验证。
     */
    public boolean hasSavedSession(String platform) {
        if (platform == null || platform.isBlank()) {
            return false;
        }
        String key;
        try {
            key = normalizePlatform(platform);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (needsFreshPlatformAuth(key)) {
            return false;
        }
        if (isPlatformReady(key) || initializingPlatforms.contains(key)) {
            return isLoggedIn(key);
        }

        if (cookieService != null) {
            try {
                CookieEntity entity = cookieService.getCookieByPlatform(key);
                String raw = entity != null ? entity.getCookieValue() : null;
                return raw != null && !raw.isBlank() && hasValidPersistedCookies(key, raw);
            } catch (Exception e) {
                log.debug("读取 {} 本地缓存 Cookie 失败: {}", key, e.getMessage());
            }
        }
        return false;
    }

    /**
     * 若目标平台当前已在线直接返回 true；
     * 若处于懒启动待命且本地存有凭证，则自动按需拉起浏览器并校验真实登录态，验证通过即返回 true。
     */
    public boolean ensureLoggedInOrWake(String platform) {
        String key = normalizePlatform(platform);
        if (isLoggedIn(key)) {
            return true;
        }
        if (!isPlatformReady(key) && hasSavedSession(key)) {
            log.info("检测到 [{}] 存在本地缓存登录凭证，正在按需唤醒抓岗浏览器校验登录态...", key);
            ensurePlatformReady(key);
            return isLoggedIn(key);
        }
        return false;
    }

    boolean hasValidPersistedCookies(String key, String rawCookieJson) {
        List<Cookie> cookies = filterCookiesByDomain(parseCookiesFromString(rawCookieJson), platformDomain(key));
        long nowEpochSec = System.currentTimeMillis() / 1000L;
        return cookies.stream().anyMatch(cookie -> isActiveAuthCookie(key, cookie, nowEpochSec));
    }

    private static boolean isPlatformAuthCookie(String key, String name, String value) {
        return switch (key) {
            case "boss" -> BOSS_LOGIN_COOKIES.contains(name);
            case "zhilian" -> ZHILIAN_LOGIN_COOKIES.contains(name);
            case "liepin" -> LIEPIN_LOGIN_COOKIES.contains(name);
            case "51job" -> {
                if (JOB51_DIRECT_LOGIN_COOKIES.contains(name)) {
                    yield true;
                }
                if ("51job".equals(name)) {
                    String lowerVal = value.toLowerCase(Locale.ROOT);
                    yield lowerVal.contains("cusername") || lowerVal.contains("userid")
                            || lowerVal.contains("ps%3d") || lowerVal.contains("ps=");
                }
                yield false;
            }
            case "wpin" -> {
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.startsWith("hm_lvt_") || lower.startsWith("hm_lpvt_")
                        || lower.startsWith("acw_") || lower.startsWith("aliyungf_")
                        || lower.startsWith("cdn_sec_") || lower.startsWith("ssxmod_")
                        || lower.equals("_ga") || lower.equals("_gid")
                        || lower.equals("tfstk") || lower.equals("isg")) {
                    yield false;
                }
                yield lower.equals("phpsessid") || lower.contains("member") || lower.contains("uid")
                        || lower.contains("user") || lower.contains("auth") || lower.contains("token")
                        || lower.contains("login") || lower.startsWith("qs_");
            }
            default -> false;
        };
    }

    /**
     * 两处 Cookie 清理前先记录退出意图，进程中断时可在下次浏览器启动后继续。
     */
    public void logout(String platform) {
        withForegroundBrowserOperation(() -> {
            logoutInternal(platform);
            return null;
        });
    }

    private void logoutInternal(String platform) {
        String key = normalizePlatform(platform);
        synchronized (loginStatusLock) {
            if (!loggingOutPlatforms.add(key)) {
                throw new IllegalStateException("正在退出登录，请稍后再试");
            }
        }
        try {
            runOnPlaywright(() -> {
                try {
                    markPendingCookieClear(key);
                    explicitlyLoggedOutPlatforms.add(key);
                    clearLoginInteraction(key);
                    try {
                        markOtherProfilesPendingCookieClear(key);
                        if (context != null && !browserClosed) {
                            completePendingCookieClear(key);
                        } else {
                            clearSavedPlatformCookies(key);
                        }
                        if ("wpin".equals(key)) {
                            resetWpinLoginPage();
                        }
                    } finally {
                        setLoginStatus(key, false, "MANUAL_LOGOUT", null);
                    }
                } finally {
                    loggingOutPlatforms.remove(key);
                }
            });
        } catch (RejectedExecutionException e) {
            loggingOutPlatforms.remove(key);
            throw e;
        }
    }

    /** 服务端明确要求重新登录时，在本次任务释放浏览器前记录被拒绝的凭证。 */
    public void markLoginExpired(String platform) {
        String key = normalizePlatform(platform);
        runOnPlaywright(() -> {
            rememberRejectedAuth(key);
            clearSavedAuthCookieHash(key);
            setLoginStatus(key, false, "API_AUTH_EXPIRED", readSafeCurrentUrl(key));
        });
    }

    private void rememberRejectedAuth(String key) {
        if (context == null || browserClosed) {
            rejectedAuthCookieIds.put(key, Set.of(UNKNOWN_REJECTED_AUTH));
            return;
        }
        try {
            Set<String> ids = new HashSet<>();
            for (Cookie cookie : readPlatformCookies(key)) {
                if (isAuthCookie(key, cookie)) {
                    ids.add(authCookieId(cookie));
                }
            }
            Set<String> previous = rejectedAuthCookieIds.get(key);
            if (previous != null) {
                ids.addAll(previous);
            }
            rejectedAuthCookieIds.put(key, Set.copyOf(ids));
        } catch (Exception e) {
            log.debug("读取 {} 已失效的 Cookie 失败: {}", key, e.getMessage());
            rejectedAuthCookieIds.put(key, Set.of(UNKNOWN_REJECTED_AUTH));
        }
    }

    private boolean prepareExpiredSessionLogin(String key) {
        if (loggingOutPlatforms.contains(key)) {
            throw new IllegalStateException("正在退出登录，请稍后再试");
        }
        if (getPendingCookieClearPlatforms().contains(key)) {
            completePendingCookieClear(key);
            rejectedAuthCookieIds.remove(key);
            return true;
        }
        if (!rejectedAuthCookieIds.containsKey(key)) {
            return false;
        }
        // 只在主动登录时清理失效会话，让平台重新授权。
        clearPlatformCookiesOnPlaywrightThread(key, platformDomain(key));
        explicitlyLoggedOutPlatforms.add(key);
        rejectedAuthCookieIds.remove(key);
        return true;
    }

    private void clearPlatformCookiesOnPlaywrightThread(String platform, String domainSuffix) {
        try {
            if (context != null && !browserClosed) {
                Pattern domainPattern = platformCookieDomainPattern(domainSuffix);
                context.clearCookies(new BrowserContext.ClearCookiesOptions().setDomain(domainPattern));
                log.info("已按域名精准清理 {} 上下文 Cookie（{}），其余平台登录态不受影响", platform, domainSuffix);
            }
        } catch (Exception e) {
            log.error("清理 {} 上下文 Cookie 失败: {}", platform, e.getMessage(), e);
            throw new RuntimeException("清理 " + platform + " 上下文 Cookie 失败", e);
        }
    }

    private Set<String> getPendingCookieClearPlatforms() {
        Set<String> pending = pendingCookieClearPlatforms;
        if (pending != null) {
            return pending;
        }
        synchronized (pendingCookieClearLock) {
            if (pendingCookieClearPlatforms == null) {
                pendingCookieClearPlatforms = Set.copyOf(loadPendingCookieClearPlatforms());
            }
            return pendingCookieClearPlatforms;
        }
    }

    private boolean hasPendingCookieClear(String key) {
        try {
            return activeProfilePendingClears.contains(key) || getPendingCookieClearPlatforms().contains(key);
        } catch (IllegalStateException e) {
            log.debug("{} 的待清理登录状态暂不可用", key);
            return true;
        }
    }

    private Set<String> loadPendingCookieClearPlatforms() {
        Set<String> out = new LinkedHashSet<>();
        if (configService == null) {
            return out;
        }
        try {
            String raw = configService.getConfigValue(CONFIG_KEY_PENDING_COOKIE_CLEAR);
            if (raw == null || raw.isBlank()) {
                return out;
            }
            JsonNode arr = new ObjectMapper().readTree(raw);
            if (arr == null || !arr.isArray()) {
                throw new IllegalArgumentException("待清理登录状态格式无效");
            }
            for (JsonNode item : arr) {
                if (item.isTextual()) {
                    try {
                        out.add(normalizePlatform(item.asText()));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("未能读取待清理的浏览器登录状态，请重试", e);
        }
        return out;
    }

    private void savePendingCookieClearPlatforms(Set<String> platforms) {
        try {
            if (configService != null) {
                String json = new ObjectMapper().writeValueAsString(platforms);
                if (!configService.updateConfig(CONFIG_KEY_PENDING_COOKIE_CLEAR, json)) {
                    throw new IllegalStateException("数据库未确认写入");
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("未能保存待清理的浏览器登录状态，请重试", e);
        }
        pendingCookieClearPlatforms = Set.copyOf(platforms);
    }

    private void markPendingCookieClear(String key) {
        synchronized (pendingCookieClearLock) {
            Set<String> pending = new LinkedHashSet<>(getPendingCookieClearPlatforms());
            if (pending.add(key)) {
                savePendingCookieClearPlatforms(pending);
            }
        }
    }

    private void clearPendingCookieClear(String key) {
        synchronized (pendingCookieClearLock) {
            Set<String> pending = new LinkedHashSet<>(getPendingCookieClearPlatforms());
            if (pending.remove(key)) {
                savePendingCookieClearPlatforms(pending);
            }
        }
    }

    private void clearSavedPlatformCookies(String key) {
        clearSavedAuthCookieHash(key);
        if (cookieService == null || cookieService.clearCookieByPlatform(key, "manual logout")) {
            return;
        }
        if (cookieService.getCookieByPlatform(key) != null) {
            throw new IllegalStateException("未能清除本地登录凭证，请重试");
        }
    }

    private void completePendingCookieClear(String key) {
        if (context == null || browserClosed) {
            throw new IllegalStateException("浏览器尚未就绪，请重试");
        }
        explicitlyLoggedOutPlatforms.add(key);
        rememberRejectedAuth(key);
        clearPlatformCookiesOnPlaywrightThread(key, platformDomain(key));
        clearSavedPlatformCookies(key);
        clearPendingCookieClear(key);
    }

    /**
     * 浏览器持久化上下文拉起后立即执行：补清在「未启动浏览器状态下退出登录」遗留在磁盘 Profile 中的平台 Cookie。
     */
    void flushPendingCookieClearsOnPlaywrightThread() {
        ActiveBrowserSession session = activeBrowserSession;
        flushPendingCookieClearsOnPlaywrightThread(session != null ? session.profileDir() : null);
    }

    private void flushPendingCookieClearsOnPlaywrightThread(Path profileDir) {
        if (context == null || browserClosed) {
            return;
        }
        for (String key : getPendingCookieClearPlatforms()) {
            try {
                completePendingCookieClear(key);
                log.info("浏览器启动后已补清 {} 的登录凭证", key);
            } catch (RuntimeException e) {
                log.warn("浏览器启动后补清 {} 的登录凭证失败: {}", key, e.getMessage());
            }
        }
        if (profileDir != null) {
            flushCurrentProfilePendingCookieClearsOnPlaywrightThread(profileDir);
        }
    }

    /**
     * 跨内核退出登录同步清理：当在内核 A 退出登录某平台时，记录本机其余已存在内核 Profile 目录的待清理标记，
     * 防止后续切换回旧内核时磁盘残留 Cookie 意外复活已退出的账号。
     */
    private void markOtherProfilesPendingCookieClear(String key) {
        if (configService == null) {
            return;
        }
        try {
            String currentProfileName = getActiveProfileDirName();
            List<String> targetProfiles = BrowserProfileState.existingProfileNames(getRuntimeProperties().resolveDataRoot())
                    .stream().filter(name -> !name.equals(currentProfileName)).toList();
            if (targetProfiles.isEmpty()) {
                return;
            }
            synchronized (pendingCookieClearLock) {
                Map<String, Set<String>> map = loadOtherProfilePendingCookieClears();
                boolean changed = false;
                for (String profileDir : targetProfiles) {
                    changed |= map.computeIfAbsent(profileDir, k -> new LinkedHashSet<>()).add(key);
                }
                if (changed) {
                    saveOtherProfilePendingCookieClears(map);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("未能检查其他浏览器资料目录，请重试退出登录", e);
        }
    }

    private void ensureProfileCookieClearCompleted(String key) {
        if (!activeProfilePendingClears.contains(key)) {
            return;
        }
        ActiveBrowserSession session = activeBrowserSession;
        if (session != null) {
            flushCurrentProfilePendingCookieClearsOnPlaywrightThread(session.profileDir());
        }
        if (activeProfilePendingClears.contains(key)) {
            throw new IllegalStateException("上次退出的凭证尚未清理，请稍后重试");
        }
    }

    private void flushCurrentProfilePendingCookieClearsOnPlaywrightThread(Path profileDir) {
        String profileName = profileDir.getFileName().toString();
        synchronized (pendingCookieClearLock) {
            var map = loadOtherProfilePendingCookieClears();
            Set<String> pending = map.getOrDefault(profileName, Set.of());
            activeProfilePendingClears = Set.copyOf(pending);
            Set<String> remaining = new LinkedHashSet<>(pending);
            for (String key : pending) {
                try {
                    clearPlatformCookiesOnPlaywrightThread(key, platformDomain(key));
                    remaining.remove(key);
                    log.info("跨内核切换后已补清 {} 的历史退出凭证", key);
                } catch (RuntimeException e) {
                    explicitlyLoggedOutPlatforms.add(key);
                    rememberRejectedAuth(key);
                    log.warn("跨内核退出清理失败，已阻止使用 {} 的旧会话", key);
                }
            }
            if (remaining.size() == pending.size()) {
                return;
            }
            if (remaining.isEmpty()) {
                map.remove(profileName);
            } else {
                map.put(profileName, remaining);
            }
            saveOtherProfilePendingCookieClears(map);
            activeProfilePendingClears = Set.copyOf(remaining);
        }
    }

    private Map<String, Set<String>> loadOtherProfilePendingCookieClears() {
        Map<String, Set<String>> out = new java.util.LinkedHashMap<>();
        if (configService == null) {
            return out;
        }
        try {
            String raw = configService.getConfigValue(CONFIG_KEY_PENDING_PROFILE_COOKIE_CLEARS);
            if (raw == null || raw.isBlank()) {
                return out;
            }
            JsonNode root = new ObjectMapper().readTree(raw);
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("跨内核待清理登录状态格式无效");
            }
            for (Map.Entry<String, JsonNode> entry : root.properties()) {
                if (!entry.getValue().isArray()) {
                    throw new IllegalArgumentException("跨内核待清理登录状态格式无效");
                }
                Set<String> set = new LinkedHashSet<>();
                for (JsonNode item : entry.getValue()) {
                    if (item.isTextual()) {
                        set.add(normalizePlatform(item.asText()));
                    } else {
                        throw new IllegalArgumentException("跨内核待清理登录状态格式无效");
                    }
                }
                if (!set.isEmpty()) {
                    out.put(entry.getKey(), set);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("未能读取跨内核待清理登录状态，请重试", e);
        }
        return out;
    }

    private void saveOtherProfilePendingCookieClears(Map<String, Set<String>> map) {
        if (configService == null) {
            return;
        }
        try {
            String json = new ObjectMapper().writeValueAsString(map);
            if (!configService.updateConfig(CONFIG_KEY_PENDING_PROFILE_COOKIE_CLEARS, json)) {
                throw new IllegalStateException("数据库未确认写入");
            }
        } catch (Exception e) {
            throw new IllegalStateException("未能记录其他浏览器的退出状态，请重试", e);
        }
    }

    static Pattern platformCookieDomainPattern(String domainSuffix) {
        // Playwright sends the pattern source to the Node driver, which compiles it as JavaScript.
        String literal = domainSuffix.replaceAll("[.*+?^${}()|\\[\\]\\\\]", "\\\\$0");
        return Pattern.compile("(^|\\.)" + literal + "$", Pattern.CASE_INSENSITIVE);
    }

    /**
     * 定时检查登录状态（每3秒）
     * 仅在抓岗浏览器已按需拉起后，检查已打开的平台标签页。
     */
    @Scheduled(fixedDelay = 3000)
    public void scheduledLoginCheck() {
        if (!isInitialized()) {
            return;
        }
        // 必须跑在 Playwright 专用线程上；线程正忙（例如正在投递）就直接跳过这一轮，
        // 否则会打断投递流程里正在进行的导航
        tryRunOnPlaywright(() -> {
            if (!isInitialized()) {
                return;
            }
            try {
                if (liepinPage != null && !liepinPage.isClosed() && !liepinMonitoringPaused) {
                    checkLiepinLoginStatus(liepinPage);
                }
                if (bossPage != null && !bossPage.isClosed() && !bossMonitoringPaused) {
                    checkLoginStatus(bossPage, "boss");
                }
                if (job51Page != null && !job51Page.isClosed() && !job51MonitoringPaused) {
                    check51jobLoginStatus(job51Page);
                }
                if (zhilianPage != null && !zhilianPage.isClosed() && !zhilianMonitoringPaused) {
                    checkZhilianLoginStatus(zhilianPage);
                } else if (!zhilianMonitoringPaused && initializedPlatforms.contains("zhilian")) {
                    Page adopted = adoptOpenZhilianPageIfClosed();
                    if (adopted != null) {
                        checkZhilianLoginStatus(adopted);
                    }
                }
                if (wpinPage != null && !wpinPage.isClosed() && !wpinMonitoringPaused) {
                    checkWpinLoginStatus(wpinPage);
                }
            } catch (Exception e) {
                log.debug("定时登录检测异常: {}", e.getMessage());
            }
        });
    }

    /**
     * 暂停Boss页面的后台登录监控（避免与业务流程并发操作页面）
     */
    public void pauseBossMonitoring() {
        bossMonitoringPaused = true;
        log.debug("Boss登录监控已暂停");
    }

    /**
     * 恢复Boss页面的后台登录监控
     */
    public void resumeBossMonitoring() {
        bossMonitoringPaused = false;
        log.debug("Boss登录监控已恢复");
    }

    /**
     * 关闭Playwright实例
     * 在Spring容器销毁前自动执行，统一切到 Playwright 专用线程释放并收尾，避免残留 Node / 浏览器僵尸进程。
     */
    @PreDestroy
    public void destroy() {
        if (playwright == null && context == null) {
            playwrightExecutor.shutdownNow();
            return;
        }
        log.info("开始优雅关闭Playwright管理器...");
        expectedCloseReason = "GRACEFUL_SHUTDOWN";
        try {
            Future<?> closeFuture = submitPlaywrightTask(() -> {
                closeQuietly(bossPage, "Boss直聘页面");
                closeQuietly(liepinPage, "猎聘页面");
                closeQuietly(job51Page, "51job页面");
                closeQuietly(zhilianPage, "智联招聘页面");
                closeQuietly(wpinPage, "外聘网页面");
                for (Page blank : new ArrayList<>(startupBlankPages)) {
                    closeQuietly(blank, "启动空白页");
                }
                startupBlankPages.clear();
                if (context != null && cdpAttachedBrowser == null) {
                    try {
                        context.close();
                        log.info("共享BrowserContext已关闭，抓岗浏览器已退出");
                    } catch (Exception e) {
                        log.debug("关闭BrowserContext异常（忽略）: {}", e.getMessage());
                    }
                }
                // CDP 接管模式下浏览器是你日常用的窗口，退出择栖不关它
                cdpLaunchedProcess = null;
                cdpAttachedBrowser = null;
                if (playwright != null) {
                    try {
                        playwright.close();
                        log.info("Playwright实例及Node驱动已关闭");
                    } catch (Exception e) {
                        log.debug("关闭Playwright实例异常（忽略）: {}", e.getMessage());
                    }
                }
                playwright = null;
                context = null;
                bossPage = null;
                liepinPage = null;
                job51Page = null;
                zhilianPage = null;
                wpinPage = null;
                activeBrowserSession = null;
                activeProfilePendingClears = Set.of();
                initializedPlatforms.clear();
                initializingPlatforms.clear();
                browserClosed = true;
                recordDiagnostic("system", BrowserDiagnosticsService.CAT_BROWSER_CLOSED, "INFO",
                        "GRACEFUL_SHUTDOWN", "应用优雅停机，已释放受控浏览器与驱动",
                        Map.of("reason", "GRACEFUL_SHUTDOWN"));
                return null;
            }, false);
            closeFuture.get(5, TimeUnit.SECONDS);
            log.info("Playwright管理器关闭完成！");
        } catch (Exception e) {
            log.warn("优雅关闭Playwright管理器超时或异常（强制收尾）: {}", e.getMessage());
        } finally {
            playwrightExecutor.shutdownNow();
        }
    }

    private void closeQuietly(Page page, String label) {
        if (page == null) {
            return;
        }
        try {
            if (!page.isClosed()) {
                page.close();
                log.info("{}已关闭", label);
            }
        } catch (Exception e) {
            log.debug("关闭{}异常（忽略）: {}", label, e.getMessage());
        }
    }

    /**
     * 检查抓岗浏览器上下文是否已启动且存活
     */
    public boolean isInitialized() {
        return playwright != null && context != null && !browserClosed;
    }

    /**
     * 在已登录的共享浏览器上下文中，以独立临时标签页执行只读任务（执行完毕自动关闭临时页，绝不干扰主采集页）。
     */
    public <T> T callWithReadOnlyTab(String platform, java.util.function.Function<Page, T> action) {
        String key = normalizePlatform(platform);
        ensurePlatformReady(key);
        return callOnPlaywright(() -> withTemporaryReadOnlyPage(key, action));
    }

    /**
     * M6：免登录受控浏览器页执行入口（供外聘网 wpin 等免登录但需复用浏览器 WAF Cookie 的公开站使用）。
     * 绝不触发任何商业平台登录检查或账号 Cookie 注入。
     */
    public <T> T callWithUnauthenticatedPage(java.util.function.Function<Page, T> action) {
        ensureBrowserContextReady();
        return callOnPlaywright(() -> {
            if (context == null || browserClosed) {
                throw new IllegalStateException("抓岗浏览器上下文未就绪");
            }
            Page tempPage = context.newPage();
            try {
                return action.apply(tempPage);
            } finally {
                closeQuietly(tempPage, "免登录受控采集临时页");
            }
        });
    }

    /** 自动任务只使用当前打开且已登录的会话。 */
    public <T> Optional<T> callWithHotReadOnlyTab(String platform, java.util.function.Function<Page, T> action) {
        String key = normalizePlatform(platform);
        return callOnPlaywright(() -> {
            if (!isPlatformReady(key) || !isLoggedIn(key)) return Optional.empty();
            return Optional.ofNullable(withTemporaryReadOnlyPage(key, action));
        });
    }

    private <T> T withTemporaryReadOnlyPage(String key, java.util.function.Function<Page, T> action) {
        if (context == null || browserClosed) {
            throw new IllegalStateException("抓岗浏览器上下文未就绪");
        }
        Page tempPage = context.newPage();
        try {
            return action.apply(tempPage);
        } finally {
            closeQuietly(tempPage, key + "只读进展同步临时页");
            Page loginPage = resolvePreferredForegroundPage();
            if (loginPage != null) {
                try {
                    loginPage.bringToFront();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private Page resolvePreferredForegroundPage() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> entry : loginWindowUntilMs.entrySet()) {
            Long until = entry.getValue();
            if (until != null && until > now && !isLoggedIn(entry.getKey())) {
                Page loginPage = getPlatformPage(entry.getKey());
                try {
                    if (loginPage != null && !loginPage.isClosed()) {
                        return loginPage;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    /**
     * 兼容旧入口：确保抓岗浏览器及 Boss 平台页可用（若已关闭则自动重新拉起）。
     */
    public synchronized void ensureReady() {
        ensurePlatformReady("boss");
    }

    /**
     * 获取CDP端口号
     */
    public int getCdpPort() {
        return CDP_PORT;
    }

    /**
     * 注册登录状态监听器
     *
     * @param listener 监听器
     */
    public void addLoginStatusListener(Consumer<LoginStatusChange> listener) {
        loginStatusListeners.add(listener);
    }

    /**
     * 移除登录状态监听器
     *
     * @param listener 监听器
     */
    public void removeLoginStatusListener(Consumer<LoginStatusChange> listener) {
        loginStatusListeners.remove(listener);
    }

    /**
     * 获取平台登录状态
     *
     * @param platform 平台名称
     * @return 是否已登录
     */
    public boolean isLoggedIn(String platform) {
        try {
            String key = normalizePlatform(platform);
            return !needsFreshPlatformAuth(key) && loginStatus.getOrDefault(key, false);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    /**
     * 判断该平台当前是否“非检测中”状态：
     * - 当该平台正处于按需启动/探测登录态过程时返回 false（前端展示“检测中...”）；
     * - 懒启动待命期间或已探测完成时返回 true（前端直接显示可点击的“登录”按钮，避免无限转圈）。
     */
    public boolean isLoginChecked(String platform) {
        if (platform == null || platform.isBlank()) {
            return false;
        }
        try {
            return !initializingPlatforms.contains(normalizePlatform(platform));
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    /**
     * 手动设置平台登录状态（会触发SSE通知）
     *
     * @param platform   平台名称
     * @param isLoggedIn 是否已登录
     */
    public void setLoginStatus(String platform, boolean isLoggedIn) {
        setLoginStatus(platform, isLoggedIn, isLoggedIn ? "SIGNED_IN_DETECTED" : "SESSION_LOST", readSafeCurrentUrl(platform));
    }

    void setLoginStatus(String platform, boolean isLoggedIn, String reasonCode, String currentUrl) {
        String key = normalizePlatform(platform);
        if (isLoggedIn && needsFreshPlatformAuth(key) && !hasActivePlatformAuthCookie(key)) {
            return;
        }
        Boolean previousStatus;
        synchronized (loginStatusLock) {
            if (isLoggedIn) {
                if (loggingOutPlatforms.contains(key)) {
                    return;
                }
                rejectedAuthCookieIds.remove(key);
                explicitlyLoggedOutPlatforms.remove(key);
                loginWindowUntilMs.remove(key);
            }
            previousStatus = loginStatus.put(key, isLoggedIn);
        }

        if ((previousStatus == null || previousStatus != isLoggedIn)
                && (!isLoggedIn || !loggingOutPlatforms.contains(key))) {
            String fromState = previousStatus == null ? "UNKNOWN" : (previousStatus ? "SIGNED_IN" : "SIGNED_OUT");
            String toState = isLoggedIn ? "SIGNED_IN" : "SIGNED_OUT";
            String effectiveCode = (reasonCode != null && !reasonCode.isBlank())
                    ? reasonCode
                    : (isLoggedIn ? "SIGNED_IN_DETECTED" : "SESSION_LOST");
            Map<String, Object> meta = new java.util.LinkedHashMap<>();
            meta.put("from", fromState);
            meta.put("to", toState);
            meta.put("reason", effectiveCode);
            if (currentUrl != null && !currentUrl.isBlank()) {
                meta.put("url", DiagnosticLogSanitizer.stripUrlQuery(currentUrl));
            }
            boolean unexpectedDrop = Boolean.TRUE.equals(previousStatus) && !isLoggedIn
                    && !"MANUAL_LOGOUT".equals(effectiveCode)
                    && !"MANUAL_RESTART".equals(effectiveCode)
                    && !"GRACEFUL_SHUTDOWN".equals(effectiveCode);
            if (previousStatus != null || isLoggedIn || "MANUAL_LOGOUT".equals(effectiveCode)) {
                recordDiagnostic(key, BrowserDiagnosticsService.CAT_AUTH_TRANSITION,
                        unexpectedDrop ? "WARN" : "INFO",
                        effectiveCode,
                        key + " 登录态变更：" + fromState + " -> " + toState + "（" + effectiveCode + "）",
                        meta);
            }

            // 通知所有监听器（触发SSE推送）
            LoginStatusChange change = new LoginStatusChange(key, isLoggedIn, System.currentTimeMillis());
            loginStatusListeners.forEach(listener -> {
                try {
                    listener.accept(change);
                } catch (Exception e) {
                    log.error("通知登录状态监听器失败: platform={}, isLoggedIn={}", platform, isLoggedIn, e);
                }
            });
        }
    }

    /**
     * 向黑匣子记录一次安全验证 / 滑块命中事件（供 5 个平台采集器调用）。
     */
    public void recordRiskVerifyHit(String platform, String code, String summary, String url) {
        String key;
        try {
            key = normalizePlatform(platform);
        } catch (Exception e) {
            key = "system";
        }
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        if (url != null && !url.isBlank()) {
            meta.put("url", DiagnosticLogSanitizer.stripUrlQuery(url));
        }
        recordDiagnostic(key, BrowserDiagnosticsService.CAT_RISK_VERIFY_HIT, "WARN",
                (code == null || code.isBlank()) ? "RISK_VERIFY_HIT" : code,
                (summary == null || summary.isBlank()) ? "命中平台安全验证/滑块，已触发风控保护" : summary,
                meta);
    }

    /**
     * 向黑匣子记录一次平台接口异常摘要（严禁传入业务列表、聊天正文或 Cookie 明文）。
     */
    public void recordPlatformApiAnomaly(String platform, String path, int httpStatus, Integer apiCode, String apiMsg) {
        String key;
        try {
            key = normalizePlatform(platform);
        } catch (Exception e) {
            key = "system";
        }
        String cleanPath = DiagnosticLogSanitizer.stripUrlQuery(path);
        String throttleKey = key + "|" + cleanPath + "|" + httpStatus + "|" + (apiCode == null ? "" : apiCode);
        long now = System.currentTimeMillis();
        Long last = lastApiAnomalyThrottleMs.get(throttleKey);
        if (last != null && (now - last) < 30_000L) {
            return;
        }
        lastApiAnomalyThrottleMs.put(throttleKey, now);
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("path", cleanPath);
        meta.put("httpStatus", httpStatus);
        if (apiCode != null) {
            meta.put("apiCode", apiCode);
        }
        if (apiMsg != null && !apiMsg.isBlank()) {
            meta.put("apiMsg", apiMsg.length() > 80 ? apiMsg.substring(0, 80) : apiMsg);
        }
        String code = apiCode != null ? ("API_CODE_" + apiCode) : ("HTTP_" + httpStatus);
        String summary = key + " 接口返回异常（HTTP " + httpStatus
                + (apiCode != null ? ", code=" + apiCode : "") + "）";
        recordDiagnostic(key, BrowserDiagnosticsService.CAT_PLATFORM_API_ANOMALY, "WARN", code, summary, meta);
    }

    /** 只检查业务代码已经读取的短响应，诊断监听器本身不会读取正文。 */
    public void recordConsumedPlatformApiResponse(String platform, String url, String body) {
        if (diagnosticsService == null || body == null || body.length() > 4096 || !isMonitoredApiPath(platform, url)) {
            return;
        }
        try {
            JsonNode root = new ObjectMapper().readTree(body);
            JsonNode code = root != null ? root.path("code") : null;
            if (code != null && code.isInt()) {
                int apiCode = code.intValue();
                if (apiCode != 0 && ("boss".equals(platform) || apiCode == 401 || apiCode == 403 || apiCode == 429)) {
                    recordPlatformApiAnomaly(platform, url, 200, apiCode, null);
                }
            }
        } catch (Exception ignored) {
            // 诊断只采样，不影响业务解析。
        }
    }

    /**
     * 为诊断体检返回指定平台的脱敏凭证元数据（仅含存在性、关键 Cookie 名称与剩余 TTL 秒数，绝不含明文）。
     */
    public Map<String, Object> getPlatformCookieDiagnosticsSnapshot(String platform) {
        String key = normalizePlatform(platform);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("platform", key);
        out.put("online", isLoggedIn(key));
        out.put("pageReady", isPlatformReady(key));

        List<Cookie> dbCookies = List.of();
        if (cookieService != null) {
            try {
                CookieEntity entity = cookieService.getCookieByPlatform(key);
                if (entity != null && entity.getCookieValue() != null && !entity.getCookieValue().isBlank()) {
                    dbCookies = filterCookiesByDomain(parseCookiesFromString(entity.getCookieValue()), platformDomain(key));
                }
            } catch (Exception ignored) {
            }
        }
        out.put("hasSavedDbSession", !hasPendingCookieClear(key) && hasUsableAuthCookie(key, dbCookies));
        out.put("dbAuthCookies", summarizeAuthCookieMetadata(key, dbCookies));
        out.put("dbCookieTotal", dbCookies.size());

        // 若浏览器当前存活且空闲，可在 Playwright 线程读取实时 Profile Cookie 元数据；否则仅返回 DB 元数据避免干扰采集
        if (isInitialized() && getBrowserBusyReason() == null) {
            try {
                List<Cookie> liveCookies = callOnPlaywright(() -> readPlatformCookies(key));
                out.put("liveCookieTotal", liveCookies.size());
                out.put("liveAuthCookies", summarizeAuthCookieMetadata(key, liveCookies));
            } catch (Exception e) {
                out.put("liveAuthCookies", List.of());
            }
        }
        return out;
    }

    private void attachDiagnosticResponseListener(String key, Page page) {
        if (page == null) {
            return;
        }
        try {
            page.onResponse(response -> {
                if (diagnosticsService == null || response == null) {
                    return;
                }
                try {
                    String url = response.url();
                    if (!isMonitoredApiPath(key, url)) {
                        return;
                    }
                    int status = response.status();
                    if (status == 302 || status == 401 || status == 403 || status == 429 || status >= 500) {
                        recordPlatformApiAnomaly(key, url, status, null, null);
                    }
                } catch (Exception ignored) {
                    // 诊断采样绝不干扰正常页面生命周期
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static boolean isMonitoredApiPath(String key, String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        return switch (key) {
            case "boss" -> lower.contains("zhipin.com/wapi/");
            case "zhilian" -> lower.contains("zhaopin.com/c/i/") || lower.contains("zhaopin.com/fe-api/");
            case "liepin" -> lower.contains("liepin.com/api/com.liepin.");
            case "51job" -> lower.contains("51job.com/open/noauth/") || lower.contains("51job.com/api/");
            case "wpin" -> lower.contains("wpinjobs.com/members/") || lower.contains("wpinjobs.com/home/jobs/");
            default -> false;
        };
    }

    private Map<String, Object> buildCookieMetadataMap(String key, List<Cookie> cookies, boolean hashChanged) {
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("cookieTotal", cookies == null ? 0 : cookies.size());
        meta.put("authCookies", summarizeAuthCookieMetadata(key, cookies));
        meta.put("hashChanged", hashChanged);
        String authHash = computeActiveAuthCookieHash(key, cookies);
        if (!authHash.isEmpty()) {
            meta.put("authShortHash", authHash.substring(0, Math.min(8, authHash.length())));
        }
        return meta;
    }

    private List<Map<String, Object>> summarizeAuthCookieMetadata(String key, List<Cookie> cookies) {
        if (cookies == null || cookies.isEmpty()) {
            return List.of();
        }
        long nowSec = System.currentTimeMillis() / 1000L;
        List<Map<String, Object>> list = new ArrayList<>();
        for (Cookie c : cookies) {
            if (!isAuthCookie(key, c)) {
                continue;
            }
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("name", c.name);
            boolean sessionOnly = c.expires == null || c.expires <= 0;
            item.put("sessionOnly", sessionOnly);
            if (!sessionOnly) {
                long ttlSec = Math.round(c.expires) - nowSec;
                item.put("remainingTtlSeconds", ttlSec);
                item.put("expired", ttlSec <= 0);
            } else {
                item.put("expired", false);
            }
            list.add(item);
        }
        return list;
    }

    private String readSafeCurrentUrl(String platform) {
        try {
            if (!onPlaywrightThread()) {
                return null;
            }
            Page page = getPlatformPage(normalizePlatform(platform));
            if (page != null && !page.isClosed()) {
                return page.url();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void recordDiagnostic(
            String platform,
            String category,
            String level,
            String code,
            String summary,
            Map<String, Object> meta
    ) {
        BrowserDiagnosticsService svc = diagnosticsService;
        if (svc != null) {
            try {
                svc.record(platform, category, level, code, summary, meta);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 从JSON字符串解析Cookie列表
     *
     * @param cookieJson Cookie的JSON字符串
     * @return Cookie列表
     */
    private List<Cookie> parseCookiesFromString(String cookieJson) {
        List<Cookie> cookies = new ArrayList<>();

        try {
            ObjectMapper objectMapper = new ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode jsonArray = objectMapper.readTree(cookieJson);

            for (com.fasterxml.jackson.databind.JsonNode node : jsonArray) {
                // 创建Cookie对象（name和value是必需的）
                Cookie cookie = new Cookie(
                        node.get("name").asText(),
                        node.get("value").asText()
                );

                // 设置可选字段
                if (node.has("domain") && !node.get("domain").isNull()) {
                    cookie.domain = node.get("domain").asText();
                }
                if (node.has("path") && !node.get("path").isNull()) {
                    cookie.path = node.get("path").asText();
                }
                if (node.has("expires") && !node.get("expires").isNull()) {
                    cookie.expires = node.get("expires").asDouble();
                }
                if (node.has("httpOnly") && !node.get("httpOnly").isNull()) {
                    cookie.httpOnly = node.get("httpOnly").asBoolean();
                }
                if (node.has("secure") && !node.get("secure").isNull()) {
                    cookie.secure = node.get("secure").asBoolean();
                }
                if (node.has("sameSite") && !node.get("sameSite").isNull()) {
                    String sameSite = node.get("sameSite").asText();
                    if (sameSite != null && !sameSite.isEmpty()) {
                        cookie.sameSite = com.microsoft.playwright.options.SameSiteAttribute.valueOf(
                                sameSite.toUpperCase()
                        );
                    }
                }

                cookies.add(cookie);
            }

            log.debug("成功解析Cookie，共 {} 条", cookies.size());
        } catch (Exception e) {
            log.error("解析Cookie JSON失败: {}", e.getMessage(), e);
        }

        return cookies;
    }

    private List<Cookie> filterCookiesByDomain(List<Cookie> cookies, String domainSuffix) {
        if (cookies == null || cookies.isEmpty()) {
            return new ArrayList<>();
        }

        String suffix = domainSuffix == null ? "" : domainSuffix.toLowerCase(Locale.ROOT);
        List<Cookie> filtered = new ArrayList<>();
        for (Cookie cookie : cookies) {
            if (cookie == null || cookie.domain == null || cookie.domain.isBlank()) {
                continue;
            }
            String domain = cookie.domain.toLowerCase(Locale.ROOT);
            if (domain.equals(suffix) || domain.endsWith("." + suffix)) {
                filtered.add(cookie);
            }
        }

        return filtered;
    }

    /**
     * LoginStatusChange - 登录状态变化DTO
     */
    public record LoginStatusChange(String platform, boolean isLoggedIn, long timestamp) {
    }
}
