package com.zeqi.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.CookieEntity;
import com.zeqi.application.entity.Job51ConfigEntity;
import com.zeqi.application.entity.Job51OptionEntity;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.ExpectationSyncCompleted;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.ExpectationSyncStateChanged;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.JobTrackService.TrackIdScope;
import com.zeqi.application.scoring.service.OnboardingTaskService;
import com.zeqi.application.scoring.service.PlatformExpectationService;
import com.zeqi.application.scoring.service.PlatformSalaryFilters;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.service.CookieService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.Job51MonitorScheduler;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.service.Job51JobService;
import com.zeqi.worker.dto.JobProgressMessage;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * JobController：51job 平台控制器（含配置、任务、分析、SSE、登录状态）
 * 路由保持原样：/api/51job/... 和 /api/jobs/login-status/...
 */
@Slf4j
@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class JobController {
    private static final ObjectMapper objectMapper = new ObjectMapper();

    // Services / Managers
    private final Job51Service job51Service;
    private final Job51JobService job51JobService;
    private final PlaywrightManager playwrightManager;
    private final CookieService cookieService;

    @Autowired(required = false)
    private Job51MonitorScheduler job51MonitorScheduler;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private PlatformExpectationService platformExpectationService;

    @Autowired(required = false)
    private OnboardingTaskService onboardingTaskService;

    @PostConstruct
    void initJob51ProgressBroadcaster() {
        if (job51MonitorScheduler != null) {
            job51MonitorScheduler.setDefaultProgressBroadcaster(this::sendJob51Progress);
        }
    }

    // SSE emitter lists
    private final List<SseEmitter> job51ProgressEmitters = new CopyOnWriteArrayList<>();
    private final List<SseEmitter> loginStatusEmitters = new CopyOnWriteArrayList<>();
    private final AtomicBoolean loginListenerRegistered = new AtomicBoolean(false);

    // ==================== 51job 投递进度 SSE ====================

    /** SSE - 51job投递任务进度推送 */
    @GetMapping(value = "/51job/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamJob51Progress() {
        SseEmitter emitter = new SseEmitter(0L); // 0 = 永不超时
        job51ProgressEmitters.add(emitter);

        emitter.onCompletion(() -> {
            log.info("51job进度SSE连接已完成");
            job51ProgressEmitters.remove(emitter);
        });

        emitter.onTimeout(() -> {
            log.info("51job进度SSE连接超时");
            job51ProgressEmitters.remove(emitter);
        });

        emitter.onError(e -> {
            log.error("51job进度SSE连接错误", e);
            job51ProgressEmitters.remove(emitter);
        });

        try {
            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(Map.of("message", "已连接到51job投递进度推送")));
        } catch (IOException e) {
            log.error("发送SSE连接消息失败", e);
        }

        return emitter;
    }

    /** SSE - 登录状态变化推送 */
    @GetMapping(value = "/jobs/login-status/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamLoginStatus() {
        SseEmitter emitter = new SseEmitter(0L);
        loginStatusEmitters.add(emitter);

        if (loginListenerRegistered.compareAndSet(false, true)) {
            playwrightManager.addLoginStatusListener(this::sendLoginStatusChange);
        }

        emitter.onCompletion(() -> {
            log.info("登录状态SSE连接已完成");
            loginStatusEmitters.remove(emitter);
        });

        emitter.onTimeout(() -> {
            log.info("登录状态SSE连接超时");
            loginStatusEmitters.remove(emitter);
        });

        emitter.onError(e -> {
            log.error("登录状态SSE连接错误", e);
            loginStatusEmitters.remove(emitter);
        });

        try {
            boolean bossLoggedIn = playwrightManager.isLoggedIn("boss");
            boolean liepinLoggedIn = playwrightManager.isLoggedIn("liepin");
            boolean job51LoggedIn = playwrightManager.isLoggedIn("51job");
            boolean zhilianLoggedIn = playwrightManager.isLoggedIn("zhilian");
            boolean wpinLoggedIn = playwrightManager.isLoggedIn("wpin");

            Map<String, Object> connectedPayload = new HashMap<>();
            connectedPayload.put("message", "已连接到登录状态推送");
            connectedPayload.put("bossLoggedIn", bossLoggedIn);
            connectedPayload.put("liepinLoggedIn", liepinLoggedIn);
            connectedPayload.put("job51LoggedIn", job51LoggedIn);
            connectedPayload.put("zhilianLoggedIn", zhilianLoggedIn);
            connectedPayload.put("wpinLoggedIn", wpinLoggedIn);
            connectedPayload.put("bossChecked", playwrightManager.isLoginChecked("boss"));
            connectedPayload.put("liepinChecked", playwrightManager.isLoginChecked("liepin"));
            connectedPayload.put("job51Checked", playwrightManager.isLoginChecked("51job"));
            connectedPayload.put("zhilianChecked", playwrightManager.isLoginChecked("zhilian"));
            connectedPayload.put("wpinChecked", playwrightManager.isLoginChecked("wpin"));
            connectedPayload.put("bossSavedSession", playwrightManager.hasSavedSession("boss"));
            connectedPayload.put("liepinSavedSession", playwrightManager.hasSavedSession("liepin"));
            connectedPayload.put("job51SavedSession", playwrightManager.hasSavedSession("51job"));
            connectedPayload.put("zhilianSavedSession", playwrightManager.hasSavedSession("zhilian"));
            connectedPayload.put("wpinSavedSession", playwrightManager.hasSavedSession("wpin"));
            connectedPayload.put("browserRunning", playwrightManager.isInitialized());
            connectedPayload.put("syncingPlatforms", platformExpectationService != null
                    ? platformExpectationService.getSyncingPlatforms() : List.of());
            if (onboardingTaskService != null) {
                connectedPayload.put("onboardingTasks", onboardingTaskService.getSnapshot());
            }

            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(connectedPayload));
        } catch (IOException e) {
            log.error("发送SSE连接消息失败", e);
        }

        return emitter;
    }

    private void sendJob51Progress(JobProgressMessage message) {
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : job51ProgressEmitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name("progress")
                        .data(objectMapper.writeValueAsString(message)));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("51job进度 SSE 客户端已断开，移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送51job进度消息失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        job51ProgressEmitters.removeAll(deadEmitters);
    }

    private void sendLoginStatusChange(PlaywrightManager.LoginStatusChange change) {
        if (loginStatusEmitters.isEmpty()) return;
        boolean savedSession = !change.isLoggedIn() && playwrightManager.hasSavedSession(change.platform());
        sendWorkbenchEvent("login-status", Map.of(
                "platform", change.platform(),
                "isLoggedIn", change.isLoggedIn(),
                "savedSession", savedSession,
                "timestamp", change.timestamp()));
    }

    @EventListener
    public void onExpectationSyncStateChanged(ExpectationSyncStateChanged event) {
        sendWorkbenchEvent("expectations-syncing", event);
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onExpectationSyncCompleted(ExpectationSyncCompleted event) {
        sendWorkbenchEvent("expectations-synced", event);
    }

    @EventListener
    public void onOnboardingTaskUpdated(OnboardingTaskService.OnboardingTaskUpdated event) {
        if (event != null && event.snapshot() != null) {
            sendWorkbenchEvent("onboarding-task-update", event.snapshot());
        }
    }

    /** 心跳 - 登录状态 SSE */
    @Scheduled(fixedRate = 30000)
    public void heartbeatLoginStatus() {
        sendWorkbenchEvent("ping", "keep-alive");
    }

    private void sendWorkbenchEvent(String name, Object data) {
        List<SseEmitter> deadEmitters = new ArrayList<>();
        for (SseEmitter emitter : loginStatusEmitters) {
            try {
                emitter.send(SseEmitter.event().name(name).data(data));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("工作台 SSE 客户端已断开，移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送工作台 SSE 消息失败: {}", name, e);
                }
                deadEmitters.add(emitter);
            }
        }
        loginStatusEmitters.removeAll(deadEmitters);
    }

    /** 心跳 - Boss进度 SSE */
    @Scheduled(fixedRate = 30000)
    public void heartbeatJob51Progress() {
        if (job51ProgressEmitters.isEmpty()) return;
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : job51ProgressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keep-alive"));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("51job进度 SSE 客户端已断开（心跳），移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送51job进度心跳失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        job51ProgressEmitters.removeAll(deadEmitters);
    }

    /** 停机前主动结束所有 SSE 长连接，避免 Tomcat 优雅停机阶段卡死等待连接释放 */
    @PreDestroy
    public void closeAllEmitters() {
        for (SseEmitter emitter : loginStatusEmitters) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
        loginStatusEmitters.clear();
        for (SseEmitter emitter : job51ProgressEmitters) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
        job51ProgressEmitters.clear();
    }

    // ==================== 51job 配置 / 登录 / Cookie / 任务 ====================

    /** 获取 51job 配置与可选项 */
    @GetMapping("/51job/config")
    public Map<String, Object> getAllJob51Config() {
        Map<String, Object> result = new HashMap<>();

        Job51ConfigEntity config = job51Service.getFirstConfig();
        if (config == null) config = new Job51ConfigEntity();
        fillDefaultConfigFields(config);

        Map<String, List<Map<String, String>>> options = new HashMap<>();
        options.put("jobArea", buildOptionsFromDb("jobArea"));
        options.put("salary", buildOptionsFromDb("salary"));

        result.put("config", config);
        result.put("options", options);
        result.put("globalDefaults", buildGlobalDefaults());
        return result;
    }

    /** 更新 51job 配置 */
    @PutMapping("/51job/config")
    public Job51ConfigEntity updateConfig(@RequestBody Job51ConfigEntity config) {
        if (config == null) return job51Service.getFirstConfig();

        if (config.getKeywords() != null) {
            List<String> list = job51Service.parseListString(config.getKeywords());
            config.setKeywords(toBracketListString(list));
        }
        if (config.getJobArea() != null) {
            List<String> raw = job51Service.parseListString(config.getJobArea());
            List<String> names = toNames("jobArea", raw);
            config.setJobArea(toBracketListString(names));
        }
        if (config.getSalary() != null) {
            List<String> raw = job51Service.parseListString(config.getSalary());
            List<String> names = toNames("salary", raw);
            config.setSalary(toBracketListString(names));
        }

        Job51ConfigEntity saved = job51Service.updateConfig(config);
        if (job51MonitorScheduler != null) {
            // 普通配置保存不解除风控暂停
            job51MonitorScheduler.onConfigUpdated(false);
        }
        return saved;
    }

    /** 一键从全局求职偏好继承关键词、目标城市与期望月薪区间到 51job 配置（保留监控与投递安全开关） */
    @PostMapping("/51job/config/apply-preferences")
    public ResponseEntity<Map<String, Object>> applyGlobalPreferences51() {
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        Map<String, Object> defaults = buildGlobalDefaults();
        if (defaults.isEmpty()) {
            resp.put("success", false);
            resp.put("message", "未读取到求职意向配置，请先在「求职意向」页面保存目标岗位与城市");
            return ResponseEntity.badRequest().body(resp);
        }

        Job51ConfigEntity patch = new Job51ConfigEntity();
        @SuppressWarnings("unchecked")
        List<String> keywords = (List<String>) defaults.get("keywords");
        if (keywords != null && !keywords.isEmpty()) {
            patch.setKeywords(toBracketListString(keywords));
        }
        String matchedCityName = defaults.get("matchedCityName") != null ? String.valueOf(defaults.get("matchedCityName")) : null;
        if (matchedCityName != null && !matchedCityName.isBlank()) {
            patch.setJobArea(toBracketListString(List.of(matchedCityName)));
        }
        @SuppressWarnings("unchecked")
        List<String> matchedSalaryNames = (List<String>) defaults.get("matchedSalaryNames");
        if (matchedSalaryNames != null && !matchedSalaryNames.isEmpty()) {
            patch.setSalary(toBracketListString(matchedSalaryNames));
        }

        Job51ConfigEntity updated = job51Service.saveOrUpdateFirstSelective(patch);
        if (job51MonitorScheduler != null) {
            job51MonitorScheduler.onConfigUpdated(false);
        }
        resp.put("success", true);
        resp.put("config", updated);
        resp.put("globalDefaults", defaults);
        resp.put("message", "已从求职意向同步 51job 搜索关键词、城市与薪资区间");
        return ResponseEntity.ok(resp);
    }

    private void fillDefaultConfigFields(Job51ConfigEntity config) {
        if (config.getAutoDeliver() == null) config.setAutoDeliver(0);
        if (config.getMonitorEnabled() == null) config.setMonitorEnabled(0);
        if (config.getMonitorIntervalMinutes() == null) config.setMonitorIntervalMinutes(Job51Config.DEFAULT_MONITOR_INTERVAL_MINUTES);
        if (config.getMonitorActiveHours() == null || config.getMonitorActiveHours().isBlank()) {
            config.setMonitorActiveHours(Job51Config.DEFAULT_MONITOR_ACTIVE_HOURS);
        }
        if (config.getMonitorMaxScan() == null) config.setMonitorMaxScan(Job51Config.DEFAULT_MONITOR_MAX_SCAN);
        if (config.getFullMaxScan() == null) config.setFullMaxScan(Job51Config.DEFAULT_FULL_MAX_SCAN);
        if (config.getMonitorDetailClickLimit() == null) config.setMonitorDetailClickLimit(Job51Config.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT);
        if (config.getFullDetailClickLimit() == null) config.setFullDetailClickLimit(Job51Config.DEFAULT_FULL_DETAIL_CLICK_LIMIT);
        if (config.getFullRefreshExisting() == null) config.setFullRefreshExisting(0);
        if (config.getMonitorDailyDetailLimit() == null) config.setMonitorDailyDetailLimit(Job51Config.DEFAULT_MONITOR_DAILY_DETAIL_LIMIT);
        if (config.getMonitorDetailCooldownHours() == null) config.setMonitorDetailCooldownHours(Job51Config.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS);
        if (config.getMonitorRescanGrades() == null || config.getMonitorRescanGrades().isBlank()) config.setMonitorRescanGrades("S,A");
        if (config.getDailyDeliverLimit() == null) config.setDailyDeliverLimit(Job51Config.DEFAULT_DAILY_DELIVER_LIMIT);
        com.zeqi.application.service.Job51Service.sanitizeJob51CollectionLimits(config);
    }

    private Map<String, Object> buildGlobalDefaults() {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        if (preferenceProfileService == null) return out;
        try {
            ScoringModels.PreferenceProfileDto profile = preferenceProfileService.getOrCreateActiveProfile();
            if (profile == null) return out;
            List<String> roles = profile.getTargetRoles() != null
                    ? profile.getTargetRoles().stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList()
                    : java.util.Collections.emptyList();
            out.put("keywords", roles);

            String homeCity = profile.getHomeCity() != null ? profile.getHomeCity().trim() : "";
            String matchedCityName = "";
            String matchedCityCode = "";
            if (!homeCity.isEmpty()) {
                List<Job51OptionEntity> areaOptions = job51Service.getOptionsByType("jobArea");
                String trimmed = homeCity.endsWith("市") && homeCity.length() > 1
                        ? homeCity.substring(0, homeCity.length() - 1) : homeCity;
                for (Job51OptionEntity opt : areaOptions) {
                    if (homeCity.equals(opt.getName()) || trimmed.equals(opt.getName())) {
                        matchedCityName = opt.getName();
                        matchedCityCode = opt.getCode();
                        break;
                    }
                }
            }
            out.put("cityName", homeCity);
            out.put("matchedCityName", matchedCityName);
            out.put("cityCode", matchedCityCode);

            Integer minK = profile.getExpectedSalaryMinK();
            Integer maxK = profile.getExpectedSalaryMaxK();
            List<String> matchedSalaryNames = PlatformSalaryFilters.matchingBuckets(
                            minK, maxK, job51Service.getOptionsByType("salary"), Job51OptionEntity::getName)
                    .stream().map(Job51OptionEntity::getName).distinct().toList();
            out.put("matchedSalaryNames", matchedSalaryNames);
            out.put("expectedSalaryMinK", minK);
            out.put("expectedSalaryMaxK", maxK);
        } catch (Exception e) {
            log.debug("构建 51job 全局偏好默认映射失败: {}", e.getMessage());
        }
        return out;
    }

    /** 返回 jobArea 选项列表 */
    @GetMapping("/51job/config/options/jobArea")
    public List<Map<String, String>> getJobAreaOptions() { return buildOptionsFromDb("jobArea"); }

    /** 返回 salary 选项列表 */
    @GetMapping("/51job/config/options/salary")
    public List<Map<String, String>> getSalaryOptions() { return buildOptionsFromDb("salary"); }

    /** 触发51job登录流程 */
    @PostMapping("/51job/login")
    public ResponseEntity<Map<String, Object>> triggerLogin() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean alreadyLoggedIn = playwrightManager.trigger51jobLogin();
            response.put("success", true);
            response.put("alreadyLoggedIn", alreadyLoggedIn);
            response.put("message", alreadyLoggedIn
                    ? "检测到 51job 已登录！"
                    : "已在独立受控浏览器打开 51job 登录页，请前往扫码登录（完成后自动同步状态）。");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            if (UserFriendlyErrorTranslator.isBrowserClosed(e)) {
                log.info("用户关闭了采集浏览器窗口，已取消 51job 登录");
                response.put("success", false);
                response.put("cancelled", true);
                response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "51job"));
                return ResponseEntity.ok(response);
            }
            log.error("触发51job登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "51job"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** 检查51job登录状态 */
    @GetMapping("/51job/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus51() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean isLoggedIn = playwrightManager.isLoggedIn("51job");
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("savedSession", playwrightManager.hasSavedSession("51job"));
            response.put("loginChecked", playwrightManager.isLoginChecked("51job"));
            response.put("message", isLoggedIn ? "已登录" : "未登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("检查登录状态失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "检查 51job 登录状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** 退出51job登录 */
    @PostMapping("/51job/logout")
    public ResponseEntity<Map<String, Object>> logout51job() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.logout("51job");
            response.put("success", true);
            response.put("message", "51job 已退出登录并清除本机登录状态");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("退出登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "退出登录失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** 读取数据库中的 51job Cookie 记录 */
    @GetMapping("/51job/cookie")
    public ResponseEntity<Map<String, Object>> get51jobCookieRecord() {
        Map<String, Object> response = new HashMap<>();
        try {
            CookieEntity cookie = cookieService.getCookieByPlatform("51job");
            Map<String, Object> data = new HashMap<>();
            if (cookie != null) {
                data.put("platform", cookie.getPlatform());
                data.put("cookie_value", cookie.getCookieValue());
                data.put("remark", cookie.getRemark());
                data.put("created_at", cookie.getCreatedAt());
                data.put("updated_at", cookie.getUpdatedAt());
            } else {
                data.put("platform", "51job");
                data.put("cookie_value", null);
                data.put("message", "未找到51job Cookie记录");
            }
            response.put("success", true);
            response.put("data", data);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("读取 51job Cookie 记录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "读取 Cookie 记录失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** 主动保存51job Cookie到数据库 */
    @PostMapping("/51job/save-cookie")
    public ResponseEntity<Map<String, Object>> save51jobCookie() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean accepted = playwrightManager.trySaveCookiesToDb("51job", "manual save");
            response.put("success", true);
            response.put("deferred", !accepted);
            response.put("message", accepted ? "已安排后台保存 51job 登录凭证" : "浏览器正忙或尚未启动，请稍后再同步 51job 登录凭证");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("保存 51job Cookie 失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "保存 51job Cookie 失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** 启动 51job 全量采集/投递任务 */
    @PostMapping("/51job/start")
    public ResponseEntity<Map<String, Object>> start51jobJob(
            @RequestParam(value = "trackId", required = false) Long trackIdParam,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!playwrightManager.ensureLoggedInOrWake("51job")) {
                response.put("success", false);
                response.put("message", playwrightManager.isPlatformReady("51job")
                        ? "51job 未登录或会话已失效，请点击登录并扫码后重试"
                        : "请先登录 51job");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }
            if (job51JobService.isRunning()) {
                response.put("success", false);
                response.put("message", "51job 任务已在运行中，请等待当前任务完成");
                response.put("status", "running");
                return ResponseEntity.badRequest().body(response);
            }
            if (monitorCoordinator != null && monitorCoordinator.isAnotherPlatformRunning(ScoringModels.PLATFORM_JOB51)) {
                response.put("success", false);
                response.put("message", "另一平台正在使用抓取浏览器（" + monitorCoordinator.getActiveBrowserPlatform() + "），请稍候再试");
                response.put("status", "busy");
                return ResponseEntity.badRequest().body(response);
            }

            Boolean requestedAutoDeliver = parseOptionalBoolean(body != null ? body.get("autoDeliver") : null);
            Long requestedTrackId = trackIdParam != null && trackIdParam > 0
                    ? trackIdParam
                    : parseOptionalLong(body != null ? body.get("trackId") : null);
            CompletableFuture.runAsync(() -> job51JobService.executeDelivery(requestedAutoDeliver, requestedTrackId, pm -> {
                sendJob51Progress(pm);
                log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
            }));
            response.put("success", true);
            response.put("message", Boolean.FALSE.equals(requestedAutoDeliver)
                    ? "51job 纯采集任务启动成功"
                    : "51job 任务启动成功");
            response.put("status", "started");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("启动51job任务失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "启动 51job 任务失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    private static Long parseOptionalLong(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.longValue() > 0 ? n.longValue() : null;
        try {
            long v = Long.parseLong(String.valueOf(raw).trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Boolean parseOptionalBoolean(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Boolean b) return b;
        String s = String.valueOf(raw).trim();
        if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
        return null;
    }

    @GetMapping("/51job/monitor/status")
    public ResponseEntity<Map<String, Object>> getJob51MonitorStatus() {
        if (job51MonitorScheduler == null) {
            return ResponseEntity.ok(job51JobService.getStatus());
        }
        return ResponseEntity.ok(job51MonitorScheduler.getStatusSnapshot());
    }

    @PostMapping("/51job/monitor/scan-now")
    public ResponseEntity<Map<String, Object>> scanNow51job(
            @RequestParam(value = "trackId", required = false) String trackIdParam,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        TrackIdScope scope = JobTrackService.parseRequestedTrackIds(body, trackIdParam);
        if (scope.isInvalid()) {
            return ResponseEntity.badRequest().body(Map.of("success", false,
                    "message", "请选择有效的求职方向（trackId 须为正整数，trackIds 须为非空正整数数组）"));
        }
        List<Long> requestedTrackIds = scope.ids();
        if (job51MonitorScheduler == null) {
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "51job 监控调度器未初始化"));
        }
        Boolean requestedAutoDeliver = parseOptionalBoolean(body != null ? body.get("autoDeliver") : null);
        Map<String, Object> result = requestedTrackIds.size() > 1
                ? job51MonitorScheduler.triggerScanNowForTracks(pm -> {
                    sendJob51Progress(pm);
                    log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
                }, requestedAutoDeliver, requestedTrackIds)
                : job51MonitorScheduler.triggerScanNow(pm -> {
                    sendJob51Progress(pm);
                    log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
                }, requestedAutoDeliver, requestedTrackIds.isEmpty() ? null : requestedTrackIds.get(0));
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    @PostMapping("/51job/jobs/{id}/deliver")
    public ResponseEntity<Map<String, Object>> deliverSingle51job(@PathVariable Long id) {
        Map<String, Object> result = job51JobService.deliverSingleJob(id);
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    /** 停止51job任务 */
    @PostMapping("/51job/stop")
    public ResponseEntity<Map<String, Object>> stop51jobJob() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!job51JobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的51job任务");
                return ResponseEntity.badRequest().body(response);
            }
            job51JobService.stopDelivery();
            response.put("success", true);
            response.put("message", "51job任务停止请求已发送");
            log.info("通过API停止51job任务");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("停止51job任务失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "停止 51job 任务失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** 获取当前51job运行状态 */
    @GetMapping("/51job/status")
    public ResponseEntity<Map<String, Object>> getCurrentStatus() {
        Map<String, Object> response = new HashMap<>();
        try {
            Map<String, Object> status = job51JobService.getStatus();
            response.put("success", true);
            response.putAll(status);
            response.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("获取当前状态失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "获取 51job 状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** 51job健康检查 */
    @GetMapping("/51job/health")
    public ResponseEntity<Map<String, Object>> healthCheck() {
        Map<String, Object> response = new HashMap<>();
        response.put("success", true);
        response.put("service", "Job51Controller");
        response.put("status", "healthy");
        response.put("timestamp", System.currentTimeMillis());
        return ResponseEntity.ok(response);
    }

    // ==================== 51job Analytics ====================

    /** 投递分析统计与图表（支持筛选条件） */
    @GetMapping("/51job/stats")
    public Job51Service.StatsResponse getStats(
            @RequestParam(value = "statuses", required = false) String statuses,
            @RequestParam(value = "location", required = false) String location,
            @RequestParam(value = "experience", required = false) String experience,
            @RequestParam(value = "degree", required = false) String degree,
            @RequestParam(value = "minK", required = false) Double minK,
            @RequestParam(value = "maxK", required = false) Double maxK,
            @RequestParam(value = "keyword", required = false) String keyword
    ) {
        List<String> statusList = null;
        if (statuses != null && !statuses.trim().isEmpty()) {
            statusList = List.of(statuses.split(",")).stream()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        }
        return job51Service.getJob51Stats(statusList, location, experience, degree, minK, maxK, keyword);
    }

    /** 岗位列表（分页 + 筛选） */
    @GetMapping("/51job/list")
    public Job51Service.PagedResult51 list(
            @RequestParam(value = "statuses", required = false) String statuses,
            @RequestParam(value = "location", required = false) String location,
            @RequestParam(value = "experience", required = false) String experience,
            @RequestParam(value = "degree", required = false) String degree,
            @RequestParam(value = "minK", required = false) Double minK,
            @RequestParam(value = "maxK", required = false) Double maxK,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "page", required = false, defaultValue = "1") Integer page,
            @RequestParam(value = "size", required = false, defaultValue = "20") Integer size
    ) {
        List<String> statusList = null;
        if (statuses != null && !statuses.trim().isEmpty()) {
            statusList = List.of(statuses.split(",")).stream()
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        }
        return job51Service.listJob51(statusList, location, experience, degree, minK, maxK, keyword, page, size);
    }

    /** 刷新 job51_data，返回总数 */
    @GetMapping("/51job/reload")
    public Map<String, Object> reload() { return job51Service.reloadJob51Data(); }

    // ==================== 辅助方法 ====================

    private String toBracketListString(List<String> list) {
        if (list == null || list.isEmpty()) return "[]";
        String joined = list.stream()
                .filter(s -> s != null && !s.trim().isEmpty())
                .map(s -> s.replace("\"", "\\\""))
                .map(s -> "\"" + s + "\"")
                .collect(java.util.stream.Collectors.joining(", "));
        return "[" + joined + "]";
    }

    private List<String> toNames(String type, List<String> inputs) {
        List<Job51OptionEntity> options = job51Service.getOptionsByType(type);
        Map<String, String> codeToName = new HashMap<>();
        Map<String, String> nameToName = new HashMap<>();
        for (Job51OptionEntity o : options) {
            if (o.getCode() != null) codeToName.put(o.getCode(), o.getName());
            if (o.getName() != null) nameToName.put(o.getName(), o.getName());
        }
        List<String> names = new ArrayList<>();
        for (String s : inputs) {
            if (s == null) continue;
            String t = s.trim();
            if (t.isEmpty()) continue;
            String name = codeToName.getOrDefault(t, nameToName.getOrDefault(t, t));
            names.add(name);
        }
        return names;
    }

    private List<Map<String, String>> buildOptionsFromDb(String type) {
        List<Job51OptionEntity> rows = job51Service.getOptionsByType(type);
        List<Map<String, String>> list = new ArrayList<>();
        for (Job51OptionEntity row : rows) {
            Map<String, String> item = new HashMap<>();
            item.put("name", row.getName());
            item.put("code", row.getCode());
            list.add(item);
        }
        return list;
    }
}
