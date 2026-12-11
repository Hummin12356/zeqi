package com.zeqi.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.CookieEntity;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.JobTrackService.TrackIdScope;
import com.zeqi.application.scoring.service.PlatformSalaryFilters;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.service.CookieService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.scheduler.ZhilianMonitorScheduler;
import com.zeqi.worker.service.ZhilianJobService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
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
 * 智联招聘控制器（Phase 5-B1 统一工作台整合版）：
 * 提供智联配置、全局偏好套用、登录/Cookie、进度 SSE、定时增量监控与单岗申请接口。
 */
@Slf4j
@RestController
@RequestMapping("/api/zhilian")
@CrossOrigin(origins = "*")
public class ZhilianController {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Autowired
    private ZhilianService zhilianService;

    @Autowired
    private PlaywrightManager playwrightManager;

    @Autowired
    private CookieService cookieService;

    @Autowired
    private ZhilianJobService zhilianJobService;

    @Autowired
    private ZhilianMonitorScheduler zhilianMonitorScheduler;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    private final List<SseEmitter> progressEmitters = new CopyOnWriteArrayList<>();

    @PostConstruct
    void initProgressBroadcaster() {
        if (zhilianMonitorScheduler != null) {
            zhilianMonitorScheduler.setDefaultProgressBroadcaster(this::sendProgress);
        }
    }

    // ==================== 进度 SSE ====================

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamZhilianProgress() {
        SseEmitter emitter = new SseEmitter(0L);
        progressEmitters.add(emitter);

        emitter.onCompletion(() -> progressEmitters.remove(emitter));
        emitter.onTimeout(() -> progressEmitters.remove(emitter));
        emitter.onError(e -> progressEmitters.remove(emitter));

        try {
            emitter.send(SseEmitter.event().name("connected").data(Map.of("message", "已连接到智联招聘进度推送")));
        } catch (IOException e) {
            log.debug("发送智联 SSE 连接消息失败: {}", e.getMessage());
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
                    log.debug("发送智联进度消息失败: {}", e.getMessage());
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

    // ==================== 配置管理相关接口 ====================

    @GetMapping("/config")
    public Map<String, Object> getAllZhilianConfig() {
        Map<String, Object> result = new HashMap<>();

        ZhilianConfigEntity config = zhilianService.getFirstConfig();
        if (config == null) {
            config = new ZhilianConfigEntity();
            config.setAutoDeliver(0);
            config.setMonitorEnabled(0);
            config.setMonitorActiveHours("09:00-21:00");
            config.setMonitorRescanGrades("S,A");
        }
        com.zeqi.application.service.ZhilianService.sanitizeZhilianCollectionLimits(config, null);

        Map<String, List<Map<String, String>>> options = new HashMap<>();
        options.put("city", zhilianService.getOptionsByType("city").stream().map(e -> {
            Map<String, String> m = new HashMap<>();
            m.put("name", e.getName());
            m.put("code", e.getCode());
            return m;
        }).collect(Collectors.toList()));

        result.put("config", config);
        result.put("options", options);
        result.put("globalDefaults", buildGlobalDefaults());
        return result;
    }

    @PutMapping("/config")
    public ZhilianConfigEntity updateConfig(@RequestBody ZhilianConfigEntity config) {
        ZhilianConfigEntity saved = zhilianService.updateConfig(config);
        if (zhilianMonitorScheduler != null) {
            // 普通配置保存不解除风控暂停（须由用户手动「立即恢复快扫」或关闭监控后再开启）
            zhilianMonitorScheduler.onConfigUpdated(false);
        }
        return saved;
    }

    /**
     * 一键从全局求职偏好继承关键词、目标城市与期望月薪区间到智联配置（保留监控与投递安全开关）。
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

        ZhilianConfigEntity patch = new ZhilianConfigEntity();
        @SuppressWarnings("unchecked")
        List<String> keywords = (List<String>) defaults.get("keywords");
        if (keywords != null && !keywords.isEmpty()) {
            try {
                patch.setKeywords(OBJECT_MAPPER.writeValueAsString(keywords));
            } catch (Exception ignored) {
                patch.setKeywords(String.join(",", keywords));
            }
        }
        String cityCode = defaults.get("cityCode") != null ? String.valueOf(defaults.get("cityCode")) : null;
        if (cityCode != null && !cityCode.isBlank()) {
            patch.setCityCode(cityCode);
        }
        String salary = defaults.get("salary") != null ? String.valueOf(defaults.get("salary")) : null;
        if (salary != null && !salary.isBlank()) {
            patch.setSalary(salary);
        }

        ZhilianConfigEntity updated = zhilianService.saveOrUpdateFirstSelective(patch);
        if (zhilianMonitorScheduler != null) {
            zhilianMonitorScheduler.onConfigUpdated(false);
        }
        resp.put("success", true);
        resp.put("config", updated);
        resp.put("globalDefaults", defaults);
        resp.put("message", "已从求职意向同步智联搜索关键词、城市与薪资条件");
        return ResponseEntity.ok(resp);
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
            String cityCode = "";
            if (!homeCity.isEmpty()) {
                String matched = zhilianService.getCodeByTypeAndName("city", homeCity);
                if (matched != null) cityCode = matched;
            }
            out.put("cityName", homeCity);
            out.put("cityCode", cityCode);

            Integer minK = profile.getExpectedSalaryMinK();
            Integer maxK = profile.getExpectedSalaryMaxK();
            out.put("salary", PlatformSalaryFilters.zhilianRange(minK, maxK));
            out.put("expectedSalaryMinK", minK);
            out.put("expectedSalaryMaxK", maxK);
        } catch (Exception e) {
            log.debug("构建智联全局偏好默认映射失败: {}", e.getMessage());
        }
        return out;
    }

    @GetMapping("/config/options/city")
    public List<Map<String, String>> getCityOptions() {
        return zhilianService.getOptionsByType("city").stream().map(e -> {
            Map<String, String> m = new HashMap<>();
            m.put("name", e.getName());
            m.put("code", e.getCode());
            return m;
        }).collect(Collectors.toList());
    }

    // ==================== 登录和认证相关接口 ====================

    @GetMapping("/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean isLoggedIn = playwrightManager.isLoggedIn("zhilian");
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("savedSession", playwrightManager.hasSavedSession("zhilian"));
            response.put("loginChecked", playwrightManager.isLoginChecked("zhilian"));
            response.put("message", isLoggedIn ? "已登录" : "未登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("检查智联登录状态失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "检查智联招聘登录状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerZhilianLogin() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.triggerZhilianLogin();
            boolean alreadyLoggedIn = playwrightManager.isLoggedIn("zhilian");
            response.put("success", true);
            response.put("alreadyLoggedIn", alreadyLoggedIn);
            response.put("message", alreadyLoggedIn
                    ? "检测到智联招聘已登录！"
                    : "已在受控浏览器打开智联二维码登录入口，请前往扫码登录（完成后自动同步状态）。");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            if (UserFriendlyErrorTranslator.isBrowserClosed(e)) {
                log.info("用户关闭了采集浏览器窗口，已取消智联招聘登录");
                response.put("success", false);
                response.put("cancelled", true);
                response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "智联招聘"));
                return ResponseEntity.ok(response);
            }
            log.error("触发智联登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "智联招聘"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutZhilian() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.logout("zhilian");
            response.put("success", true);
            response.put("message", "智联招聘已退出登录并清除本机登录状态");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("退出登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "退出登录失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    // ==================== Cookie管理相关接口 ====================

    @GetMapping("/cookie")
    public ResponseEntity<Map<String, Object>> getZhilianCookieRecord() {
        Map<String, Object> response = new HashMap<>();
        try {
            CookieEntity cookie = cookieService.getCookieByPlatform("zhilian");
            Map<String, Object> data = new HashMap<>();
            if (cookie != null) {
                data.put("platform", cookie.getPlatform());
                data.put("cookie_value", cookie.getCookieValue());
                data.put("remark", cookie.getRemark());
                data.put("created_at", cookie.getCreatedAt());
                data.put("updated_at", cookie.getUpdatedAt());
            } else {
                data.put("platform", "zhilian");
                data.put("cookie_value", null);
                data.put("message", "未找到智联招聘Cookie记录");
            }
            response.put("success", true);
            response.put("data", data);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("读取智联招聘 Cookie 记录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "读取 Cookie 记录失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/save-cookie")
    public ResponseEntity<Map<String, Object>> saveZhilianCookie() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean accepted = playwrightManager.trySaveCookiesToDb("zhilian", "manual save");
            response.put("success", true);
            response.put("deferred", !accepted);
            response.put("message", accepted ? "已安排后台保存智联招聘登录凭证" : "浏览器正忙或尚未启动，请稍后再同步智联招聘登录凭证");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("保存智联招聘 Cookie 失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "保存智联招聘 Cookie 失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    // ==================== 兼容旧版数据分析与列表 ====================

    @GetMapping("/stats")
    public ZhilianService.StatsResponse stats(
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
        return zhilianService.getZhilianStats(statusList, location, experience, degree, minK, maxK, keyword);
    }

    @GetMapping("/list")
    public ZhilianService.PagedResult list(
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
        return zhilianService.listZhilianJobs(statusList, location, experience, degree, minK, maxK, keyword, page, size);
    }

    // ==================== 任务、监控与单岗申请接口 ====================

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startZhilianJob(
            @RequestParam(value = "trackId", required = false) Long trackIdParam,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!playwrightManager.ensureLoggedInOrWake("zhilian")) {
                response.put("success", false);
                response.put("message", playwrightManager.isPlatformReady("zhilian")
                        ? "智联招聘未登录或会话已失效，请点击登录并扫码后重试"
                        : "请先登录智联招聘");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }
            if (zhilianJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "智联招聘任务已在运行中，请等待当前任务完成");
                response.put("status", "running");
                return ResponseEntity.badRequest().body(response);
            }
            if (monitorCoordinator != null && monitorCoordinator.isAnotherPlatformRunning("zhilian")) {
                response.put("success", false);
                response.put("message", "另一平台正在使用抓取浏览器（" + monitorCoordinator.getActiveBrowserPlatform() + "），请稍候再试");
                response.put("status", "busy");
                return ResponseEntity.badRequest().body(response);
            }

            Boolean requestedAutoDeliver = parseOptionalBoolean(body != null ? body.get("autoDeliver") : null);
            Long requestedTrackId = trackIdParam != null && trackIdParam > 0
                    ? trackIdParam
                    : parseOptionalLong(body != null ? body.get("trackId") : null);
            CompletableFuture.runAsync(() -> zhilianJobService.executeDelivery(requestedAutoDeliver, requestedTrackId, pm -> {
                sendProgress(pm);
                log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
            }));

            response.put("success", true);
            response.put("message", Boolean.FALSE.equals(requestedAutoDeliver)
                    ? "智联招聘纯采集任务启动成功"
                    : "智联招聘任务启动成功");
            response.put("status", "started");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("启动智联招聘任务失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "启动智联招聘任务失败"));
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
    public ResponseEntity<Map<String, Object>> stopZhilianJob() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!zhilianJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的智联招聘任务");
                return ResponseEntity.badRequest().body(response);
            }
            zhilianJobService.stopDelivery();
            response.put("success", true);
            response.put("message", "智联招聘任务停止请求已发送");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("停止智联招聘任务失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "停止智联招聘任务失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getCurrentStatus() {
        Map<String, Object> response = new HashMap<>();
        try {
            response.put("success", true);
            response.putAll(zhilianJobService.getStatus());
            response.put("timestamp", System.currentTimeMillis());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("获取智联状态失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "获取智联招聘状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @GetMapping("/monitor/status")
    public ResponseEntity<Map<String, Object>> getMonitorStatus() {
        return ResponseEntity.ok(zhilianMonitorScheduler.getStatusSnapshot());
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
                ? zhilianMonitorScheduler.triggerScanNowForTracks(pm -> {
                    sendProgress(pm);
                    log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
                }, requestedAutoDeliver, requestedTrackIds)
                : zhilianMonitorScheduler.triggerScanNow(pm -> {
                    sendProgress(pm);
                    log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
                }, requestedAutoDeliver, requestedTrackIds.isEmpty() ? null : requestedTrackIds.get(0));
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    @PostMapping("/jobs/{id}/deliver")
    public ResponseEntity<Map<String, Object>> deliverSingleJob(@PathVariable Long id) {
        Map<String, Object> result = zhilianJobService.deliverSingleJob(id);
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> healthCheck() {
        Map<String, Object> response = new HashMap<>();
        response.put("success", true);
        response.put("service", "ZhilianController");
        response.put("status", "healthy");
        response.put("timestamp", System.currentTimeMillis());
        return ResponseEntity.ok(response);
    }
}
