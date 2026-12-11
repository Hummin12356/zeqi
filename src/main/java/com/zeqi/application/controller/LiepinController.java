package com.zeqi.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.CookieEntity;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.entity.LiepinOptionEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.JobTrackService.TrackIdScope;
import com.zeqi.application.scoring.service.PlatformSalaryFilters;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.service.CookieService;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.LiepinMonitorScheduler;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.service.LiepinJobService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.apache.catalina.connector.ClientAbortException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * 猎聘控制器（Phase 5-B2 统一工作台整合版）：
 * 提供猎聘配置、全局偏好套用、登录/Cookie、进度 SSE、定时增量监控与单岗聊一聊接口。
 */
@RestController
@RequestMapping("/api/liepin")
@CrossOrigin(origins = "*")
public class LiepinController {

    private static final Logger log = LoggerFactory.getLogger(LiepinController.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Autowired
    private LiepinJobService liepinJobService;

    @Autowired
    private PlaywrightManager playwrightManager;

    @Autowired
    private CookieService cookieService;

    @Autowired
    private LiepinService liepinService;

    @Autowired
    private LiepinMonitorScheduler liepinMonitorScheduler;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    private final List<SseEmitter> progressEmitters = new CopyOnWriteArrayList<>();

    @PostConstruct
    void initProgressBroadcaster() {
        if (liepinMonitorScheduler != null) {
            liepinMonitorScheduler.setDefaultProgressBroadcaster(this::sendProgress);
        }
    }

    // ==================== 进度 SSE ====================

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamLiepinProgress() {
        SseEmitter emitter = new SseEmitter(0L);
        progressEmitters.add(emitter);

        emitter.onCompletion(() -> progressEmitters.remove(emitter));
        emitter.onTimeout(() -> progressEmitters.remove(emitter));
        emitter.onError(e -> progressEmitters.remove(emitter));

        try {
            emitter.send(SseEmitter.event().name("connected").data(Map.of("message", "已连接到猎聘进度推送")));
        } catch (IOException e) {
            log.debug("发送猎聘 SSE 连接消息失败: {}", e.getMessage());
        }
        return emitter;
    }

    private void sendProgress(JobProgressMessage message) {
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : progressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("progress").data(OBJECT_MAPPER.writeValueAsString(message)));
            } catch (Exception e) {
                if (isClientDisconnect(e)) {
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.debug("发送猎聘进度消息失败: {}", e.getMessage());
                }
                deadEmitters.add(emitter);
            }
        }
        progressEmitters.removeAll(deadEmitters);
    }

    @Scheduled(fixedRate = 30000)
    public void heartbeatProgress() {
        if (progressEmitters.isEmpty()) return;
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : progressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keep-alive"));
            } catch (Exception e) {
                if (isClientDisconnect(e)) {
                    try { emitter.complete(); } catch (Exception ignored) {}
                }
                deadEmitters.add(emitter);
            }
        }
        progressEmitters.removeAll(deadEmitters);
    }

    @PreDestroy
    public void closeAllEmitters() {
        for (SseEmitter emitter : progressEmitters) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
        progressEmitters.clear();
    }

    private static boolean isClientDisconnect(Exception e) {
        return e instanceof AsyncRequestNotUsableException
                || e instanceof ClientAbortException
                || (e.getCause() instanceof ClientAbortException)
                || (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"));
    }

    // ==================== 登录与认证 ====================

    @GetMapping("/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean isLoggedIn = playwrightManager.isLoggedIn("liepin");
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("savedSession", playwrightManager.hasSavedSession("liepin"));
            response.put("loginChecked", playwrightManager.isLoginChecked("liepin"));
            response.put("message", isLoggedIn ? "已登录" : "未登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("检查猎聘登录状态失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "检查猎聘登录状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerLiepinLogin() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean alreadyLoggedIn = playwrightManager.triggerLiepinLogin();
            response.put("success", true);
            response.put("alreadyLoggedIn", alreadyLoggedIn);
            response.put("message", alreadyLoggedIn
                    ? "检测到猎聘已登录！"
                    : "已在独立受控浏览器打开猎聘二维码登录页，请前往扫码登录（完成后自动同步状态）。");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            if (UserFriendlyErrorTranslator.isBrowserClosed(e)) {
                log.info("用户关闭了采集浏览器窗口，已取消猎聘登录");
                response.put("success", false);
                response.put("cancelled", true);
                response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "猎聘"));
                return ResponseEntity.ok(response);
            }
            log.error("打开猎聘登录页失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "猎聘"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    // ==================== 任务、监控与单岗聊一聊 ====================

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startLiepinJob(
            @RequestParam(value = "trackId", required = false) Long trackIdParam,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!playwrightManager.ensureLoggedInOrWake("liepin")) {
                response.put("success", false);
                response.put("message", playwrightManager.isPlatformReady("liepin")
                        ? "猎聘未登录或会话已失效，请点击登录并扫码后重试"
                        : "请先登录猎聘");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }
            if (liepinJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "猎聘任务已在运行中，请等待当前任务完成");
                response.put("status", "running");
                return ResponseEntity.badRequest().body(response);
            }
            if (monitorCoordinator != null && monitorCoordinator.isAnotherPlatformRunning("liepin")) {
                response.put("success", false);
                response.put("message", "另一平台正在使用抓取浏览器（" + monitorCoordinator.getActiveBrowserPlatform() + "），请稍候再试");
                response.put("status", "busy");
                return ResponseEntity.badRequest().body(response);
            }

            Boolean requestedAutoDeliver = parseOptionalBoolean(body != null ? body.get("autoDeliver") : null);
            Long requestedTrackId = trackIdParam != null && trackIdParam > 0
                    ? trackIdParam
                    : parseOptionalLong(body != null ? body.get("trackId") : null);
            CompletableFuture.runAsync(() -> liepinJobService.executeDelivery(requestedAutoDeliver, requestedTrackId, pm -> {
                sendProgress(pm);
                log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
            }));

            response.put("success", true);
            response.put("message", Boolean.FALSE.equals(requestedAutoDeliver)
                    ? "猎聘纯采集任务启动成功"
                    : "猎聘任务启动成功");
            response.put("status", "started");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("启动猎聘任务失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "启动猎聘任务失败"));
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

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopLiepinJob() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!liepinJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的猎聘任务");
                return ResponseEntity.badRequest().body(response);
            }
            liepinJobService.stopDelivery();
            response.put("success", true);
            response.put("message", "猎聘任务停止请求已发送");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("停止猎聘任务失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "停止猎聘任务失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getCurrentStatus() {
        Map<String, Object> response = new HashMap<>();
        try {
            response.put("success", true);
            response.putAll(liepinJobService.getStatus());
            response.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("获取猎聘当前状态失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "获取猎聘状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @GetMapping("/monitor/status")
    public ResponseEntity<Map<String, Object>> getMonitorStatus() {
        return ResponseEntity.ok(liepinMonitorScheduler.getStatusSnapshot());
    }

    @PostMapping("/monitor/scan-now")
    public ResponseEntity<Map<String, Object>> scanNow(
            @RequestParam(value = "trackId", required = false) String trackIdParam,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        TrackIdScope scope = JobTrackService.parseRequestedTrackIds(body, trackIdParam);
        if (scope.isInvalid()) {
            return ResponseEntity.badRequest().body(Map.of("success", false,
                    "message", "请选择有效的求职方向（trackId 须为正整数，trackIds 须为非空正整数数组）"));
        }
        List<Long> requestedTrackIds = scope.ids();
        Boolean requestedAutoDeliver = parseOptionalBoolean(body != null ? body.get("autoDeliver") : null);
        Map<String, Object> result = requestedTrackIds.size() > 1
                ? liepinMonitorScheduler.triggerScanNowForTracks(pm -> {
                    sendProgress(pm);
                    log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
                }, requestedAutoDeliver, requestedTrackIds)
                : liepinMonitorScheduler.triggerScanNow(pm -> {
                    sendProgress(pm);
                    log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
                }, requestedAutoDeliver, requestedTrackIds.isEmpty() ? null : requestedTrackIds.get(0));
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    @PostMapping("/jobs/{id}/deliver")
    public ResponseEntity<Map<String, Object>> deliverSingleJob(@PathVariable Long id) {
        Map<String, Object> result = liepinJobService.deliverSingleJob(id);
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> healthCheck() {
        Map<String, Object> response = new HashMap<>();
        response.put("success", true);
        response.put("service", "LiepinController");
        response.put("status", "healthy");
        response.put("timestamp", System.currentTimeMillis());
        return ResponseEntity.ok(response);
    }

    // ==================== 配置管理 ====================

    @GetMapping("/config")
    public Map<String, Object> getAllLiepinConfig() {
        Map<String, Object> result = new HashMap<>();
        LiepinConfigEntity config = liepinService.getFirstConfig();
        if (config == null) {
            config = new LiepinConfigEntity();
        }
        fillDefaultConfigFields(config);
        Map<String, List<LiepinOptionEntity>> options = new HashMap<>();
        options.put("city", liepinService.getOptionsByType("city"));
        result.put("config", config);
        result.put("options", options);
        result.put("globalDefaults", buildGlobalDefaults());
        return result;
    }

    @PutMapping("/config")
    public LiepinConfigEntity updateConfig(@RequestBody LiepinConfigEntity config) {
        if (config.getCity() != null && !config.getCity().isEmpty()) {
            String cityName = liepinService.normalizeCityToName(config.getCity());
            config.setCity(cityName);
        }
        LiepinConfigEntity saved = liepinService.saveOrUpdateFirstSelective(config);
        if (liepinMonitorScheduler != null) {
            // 普通配置保存不解除风控暂停（须由用户手动「立即恢复快扫」或关闭监控后再开启）
            liepinMonitorScheduler.onConfigUpdated(false);
        }
        return saved;
    }

    /**
     * 一键从全局求职偏好继承关键词、目标城市与期望月薪区间（minK$maxK）到猎聘配置，保留安全开关。
     */
    @PostMapping("/config/apply-preferences")
    public ResponseEntity<Map<String, Object>> applyGlobalPreferences() {
        Map<String, Object> resp = new LinkedHashMap<>();
        Map<String, Object> defaults = buildGlobalDefaults();
        if (defaults.isEmpty()) {
            resp.put("success", false);
            resp.put("message", "未读取到求职意向配置，请先在「求职意向」页面保存目标岗位与城市");
            return ResponseEntity.badRequest().body(resp);
        }

        LiepinConfigEntity patch = new LiepinConfigEntity();
        @SuppressWarnings("unchecked")
        List<String> keywords = (List<String>) defaults.get("keywords");
        if (keywords != null && !keywords.isEmpty()) {
            try {
                patch.setKeywords(OBJECT_MAPPER.writeValueAsString(keywords));
            } catch (Exception ignored) {
                patch.setKeywords(String.join(",", keywords));
            }
        }
        String matchedCity = defaults.get("matchedCityName") != null ? String.valueOf(defaults.get("matchedCityName")) : null;
        if (matchedCity != null && !matchedCity.isBlank()) {
            patch.setCity(matchedCity);
        }
        String salaryCode = defaults.get("salaryCode") != null ? String.valueOf(defaults.get("salaryCode")) : null;
        if (salaryCode != null && !salaryCode.isBlank()) {
            patch.setSalaryCode(salaryCode);
        }

        LiepinConfigEntity updated = liepinService.saveOrUpdateFirstSelective(patch);
        if (liepinMonitorScheduler != null) {
            liepinMonitorScheduler.onConfigUpdated(false);
        }
        resp.put("success", true);
        resp.put("config", updated);
        resp.put("globalDefaults", defaults);
        resp.put("message", "已从求职意向同步猎聘搜索关键词、城市与薪资区间");
        return ResponseEntity.ok(resp);
    }

    private void fillDefaultConfigFields(LiepinConfigEntity config) {
        if (config.getAutoDeliver() == null) config.setAutoDeliver(0);
        if (config.getMonitorEnabled() == null) config.setMonitorEnabled(0);
        if (config.getMonitorIntervalMinutes() == null) config.setMonitorIntervalMinutes(LiepinConfig.DEFAULT_MONITOR_INTERVAL_MINUTES);
        if (config.getMonitorActiveHours() == null || config.getMonitorActiveHours().isBlank()) {
            config.setMonitorActiveHours(LiepinConfig.DEFAULT_MONITOR_ACTIVE_HOURS);
        }
        if (config.getMonitorMaxScan() == null) config.setMonitorMaxScan(LiepinConfig.DEFAULT_MONITOR_MAX_SCAN);
        if (config.getFullMaxScan() == null) config.setFullMaxScan(LiepinConfig.DEFAULT_FULL_MAX_SCAN);
        if (config.getMonitorDetailClickLimit() == null) config.setMonitorDetailClickLimit(LiepinConfig.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT);
        if (config.getFullDetailClickLimit() == null) config.setFullDetailClickLimit(LiepinConfig.DEFAULT_FULL_DETAIL_CLICK_LIMIT);
        if (config.getFullRefreshExisting() == null) config.setFullRefreshExisting(0);
        if (config.getMonitorDailyDetailLimit() == null) config.setMonitorDailyDetailLimit(LiepinConfig.DEFAULT_MONITOR_DAILY_DETAIL_LIMIT);
        if (config.getMonitorDetailCooldownHours() == null) config.setMonitorDetailCooldownHours(LiepinConfig.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS);
        if (config.getMonitorRescanGrades() == null || config.getMonitorRescanGrades().isBlank()) config.setMonitorRescanGrades("S,A");
        if (config.getDailyDeliverLimit() == null) config.setDailyDeliverLimit(LiepinConfig.DEFAULT_DAILY_DELIVER_LIMIT);
        com.zeqi.application.service.LiepinService.sanitizeLiepinCollectionLimits(config);
    }

    private Map<String, Object> buildGlobalDefaults() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (preferenceProfileService == null) return out;
        try {
            ScoringModels.PreferenceProfileDto profile = preferenceProfileService.getOrCreateActiveProfile();
            if (profile == null) return out;
            List<String> roles = profile.getTargetRoles() != null
                    ? profile.getTargetRoles().stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList()
                    : Collections.emptyList();
            out.put("keywords", roles);

            String homeCity = profile.getHomeCity() != null ? profile.getHomeCity().trim() : "";
            String matchedCityName = "";
            String matchedCityCode = "";
            if (!homeCity.isEmpty()) {
                String code = liepinService.getCodeByTypeAndName("city", homeCity);
                if (code != null && !code.isEmpty()) {
                    matchedCityName = homeCity;
                    matchedCityCode = code;
                } else if (homeCity.endsWith("市") && homeCity.length() > 1) {
                    String trimmed = homeCity.substring(0, homeCity.length() - 1);
                    String trimmedCode = liepinService.getCodeByTypeAndName("city", trimmed);
                    if (trimmedCode != null && !trimmedCode.isEmpty()) {
                        matchedCityName = trimmed;
                        matchedCityCode = trimmedCode;
                    }
                }
            }
            out.put("cityName", homeCity);
            out.put("matchedCityName", matchedCityName);
            out.put("cityCode", matchedCityCode);

            Integer minK = profile.getExpectedSalaryMinK();
            Integer maxK = profile.getExpectedSalaryMaxK();
            out.put("salaryCode", PlatformSalaryFilters.liepinCode(minK, maxK));
            out.put("expectedSalaryMinK", minK);
            out.put("expectedSalaryMaxK", maxK);
        } catch (Exception e) {
            log.debug("构建猎聘全局偏好默认映射失败: {}", e.getMessage());
        }
        return out;
    }

    @GetMapping("/config/options/{type}")
    public List<LiepinOptionEntity> getOptionsByType(@PathVariable String type) {
        return liepinService.getOptionsByType(type);
    }

    // ==================== 兼容旧版投递分析 ====================

    @GetMapping("/stats")
    public LiepinService.StatsResponse getStats(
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
            statusList = Arrays.stream(statuses.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        }
        return liepinService.getLiepinStats(statusList, location, experience, degree, minK, maxK, keyword);
    }

    @GetMapping("/list")
    public LiepinService.PagedResult list(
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
            statusList = Arrays.stream(statuses.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        }
        return liepinService.listLiepinJobs(statusList, location, experience, degree, minK, maxK, keyword, page, size);
    }

    // ==================== Cookie 与退出登录 ====================

    @GetMapping("/cookie")
    public ResponseEntity<Map<String, Object>> getLiepinCookieRecord() {
        Map<String, Object> response = new HashMap<>();
        try {
            CookieEntity cookie = cookieService.getCookieByPlatform("liepin");
            Map<String, Object> data = new HashMap<>();
            if (cookie != null) {
                data.put("platform", cookie.getPlatform());
                data.put("cookie_value", cookie.getCookieValue());
                data.put("remark", cookie.getRemark());
                data.put("created_at", cookie.getCreatedAt());
                data.put("updated_at", cookie.getUpdatedAt());
            } else {
                data.put("platform", "liepin");
                data.put("cookie_value", null);
                data.put("message", "未找到猎聘Cookie记录");
            }
            response.put("success", true);
            response.put("data", data);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("读取猎聘 Cookie 记录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "读取 Cookie 记录失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutLiepin() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.logout("liepin");
            response.put("success", true);
            response.put("message", "猎聘已退出登录并清除本机登录状态");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("猎聘退出登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "退出登录失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/save-cookie")
    public ResponseEntity<Map<String, Object>> saveLiepinCookie() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean accepted = playwrightManager.trySaveCookiesToDb("liepin", "manual save");
            response.put("success", true);
            response.put("deferred", !accepted);
            response.put("message", accepted ? "已安排后台保存猎聘登录凭证" : "浏览器正忙或尚未启动，请稍后再同步猎聘登录凭证");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("保存猎聘 Cookie 失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "保存猎聘 Cookie 失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }
}
