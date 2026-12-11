package com.zeqi.application.wpin.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.service.OverseasLocationCatalog;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import com.zeqi.application.wpin.dto.WpinModels.WpinConfigDto;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.wpin.WpinMonitorScheduler;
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
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * M6：外聘网（wpin）第 6 平台 REST 控制器（免登录跨境/出海岗位采集、配置与 SSE 实时进度）。
 */
@Slf4j
@RestController
@RequestMapping("/api/wpin")
@CrossOrigin(origins = "*")
public class WpinController {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Autowired
    private WpinService wpinService;

    @Autowired
    private WpinMonitorScheduler monitorScheduler;

    @Autowired(required = false)
    private PlaywrightManager playwrightManager;

    private final List<SseEmitter> progressEmitters = new CopyOnWriteArrayList<>();

    @PostConstruct
    void bindBroadcaster() {
        if (monitorScheduler != null) {
            monitorScheduler.setDefaultProgressBroadcaster(this::broadcastProgress);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamProgress() {
        SseEmitter emitter = new SseEmitter(0L);
        progressEmitters.add(emitter);
        emitter.onCompletion(() -> progressEmitters.remove(emitter));
        emitter.onTimeout(() -> progressEmitters.remove(emitter));
        emitter.onError(e -> progressEmitters.remove(emitter));
        try {
            emitter.send(SseEmitter.event().name("connected").data(Map.of("message", "已连接到外聘网采集进度推送")));
        } catch (IOException e) {
            log.debug("发送外聘网 SSE 连接消息失败: {}", e.getMessage());
        }
        return emitter;
    }

    public void broadcastProgress(JobProgressMessage message) {
        List<SseEmitter> dead = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : progressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("progress").data(OBJECT_MAPPER.writeValueAsString(message)));
            } catch (Exception e) {
                if (isClientDisconnect(e)) {
                    try { emitter.complete(); } catch (Exception ignored) {}
                }
                dead.add(emitter);
            }
        }
        progressEmitters.removeAll(dead);
    }

    @Scheduled(fixedRate = 25000)
    public void sendHeartbeat() {
        if (progressEmitters.isEmpty()) return;
        List<SseEmitter> dead = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : progressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keepalive"));
            } catch (Exception e) {
                dead.add(emitter);
            }
        }
        progressEmitters.removeAll(dead);
    }

    @PreDestroy
    public void shutdownEmitters() {
        for (SseEmitter emitter : progressEmitters) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
        progressEmitters.clear();
    }

    @GetMapping("/config")
    public ResponseEntity<Map<String, Object>> getConfig() {
        WpinConfigDto cfg = wpinService.getConfig();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", cfg);
        body.put("config", cfg);
        body.put("continentFilters", OverseasLocationCatalog.listContinentFilters());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/config")
    public ResponseEntity<Map<String, Object>> saveConfig(@RequestBody(required = false) WpinConfigDto dto) {
        WpinConfigDto saved;
        try {
            saved = wpinService.saveConfig(dto);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("message", "外聘网采集配置已保存");
        body.put("data", saved);
        body.put("config", saved);
        return ResponseEntity.ok(body);
    }

    @GetMapping({"/monitor/status", "/status"})
    public ResponseEntity<Map<String, Object>> getMonitorStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.putAll(monitorScheduler.getStatusSnapshot());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus() {
        Map<String, Object> response = new LinkedHashMap<>();
        try {
            boolean isLoggedIn = playwrightManager != null && playwrightManager.isLoggedIn("wpin");
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("savedSession", playwrightManager != null && playwrightManager.hasSavedSession("wpin"));
            response.put("loginChecked", playwrightManager == null || playwrightManager.isLoginChecked("wpin"));
            response.put("message", isLoggedIn ? "已登录" : "未登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("检查外聘网登录状态失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "检查外聘网登录状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerWpinLogin() {
        Map<String, Object> response = new LinkedHashMap<>();
        if (playwrightManager == null) {
            return ResponseEntity.status(503).body(Map.of("success", false, "message", "浏览器管理器未就绪"));
        }
        try {
            playwrightManager.triggerWpinLogin();
            boolean alreadyLoggedIn = playwrightManager.isLoggedIn("wpin");
            response.put("success", true);
            response.put("alreadyLoggedIn", alreadyLoggedIn);
            response.put("message", alreadyLoggedIn
                    ? "检测到外聘网已登录！"
                    : "已在受控浏览器打开外聘网登录页（支持账号密码 / 手机验证码 / 微信扫码），登录后自动同步状态。");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("触发外聘网登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "外聘网"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutWpin() {
        Map<String, Object> response = new LinkedHashMap<>();
        if (playwrightManager == null) {
            return ResponseEntity.status(503).body(Map.of("success", false, "message", "浏览器管理器未就绪"));
        }
        try {
            playwrightManager.logout("wpin");
            response.put("success", true);
            response.put("message", "外聘网已退出登录并清除本机登录状态");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("外聘网退出登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "退出外聘网登录失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping({"/monitor/run-now", "/monitor/scan-now"})
    public ResponseEntity<Map<String, Object>> runNow(
            @RequestParam(value = "trackId", required = false) Long trackIdParam,
            @RequestBody(required = false) Map<String, Object> payload
    ) {
        Long trackId = resolveTrackId(trackIdParam, payload);
        boolean started = monitorScheduler.runNowAsync(trackId, "MANUAL", false);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", started);
        body.put("message", started
                ? "已启动外聘网快速增量采集"
                : monitorScheduler.getLastMessageOrDefault("当前无法启动外聘网采集，请确认已登录且无其他任务占用浏览器"));
        return started ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body);
    }

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startFullScan(
            @RequestParam(value = "trackId", required = false) Long trackIdParam,
            @RequestBody(required = false) Map<String, Object> payload
    ) {
        Long trackId = resolveTrackId(trackIdParam, payload);
        boolean started = monitorScheduler.runNowAsync(trackId, "MANUAL", true);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", started);
        body.put("message", started
                ? "已启动外聘网深度全量采集"
                : monitorScheduler.getLastMessageOrDefault("当前无法启动外聘网深度采集，请确认已登录且无其他任务占用浏览器"));
        return started ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body);
    }

    @PostMapping("/jobs/{id}/deliver")
    public ResponseEntity<Map<String, Object>> deliverSingleJob(@PathVariable Long id) {
        Map<String, Object> result = monitorScheduler.deliverSingleJob(id);
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    private static Long resolveTrackId(Long queryTrackId, Map<String, Object> payload) {
        if (queryTrackId != null && queryTrackId > 0) return queryTrackId;
        if (payload == null) return null;
        if (payload.get("trackId") instanceof Number n && n.longValue() > 0) return n.longValue();
        if (payload.get("trackIds") instanceof Collection<?> col) {
            for (Object item : col) {
                if (item instanceof Number n && n.longValue() > 0) return n.longValue();
            }
        }
        return null;
    }

    @PostMapping("/monitor/resume")
    public ResponseEntity<Map<String, Object>> resumeAfterRisk(@RequestBody(required = false) Map<String, Object> payload) {
        monitorScheduler.resumeFromRisk();
        boolean started = monitorScheduler.runNowAsync(null, "MANUAL");
        return ResponseEntity.ok(Map.of(
                "success", true,
                "started", started,
                "message", started ? "已解除验证暂停并继续采集外聘网岗位" : "已解除验证暂停，可随时点击立即扫描"
        ));
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stop() {
        boolean stopped = monitorScheduler.requestStop();
        return ResponseEntity.ok(Map.of(
                "success", stopped,
                "message", stopped ? "已发送安全停止信号，等待当前页面完成" : "当前无正在运行的外聘网采集任务"
        ));
    }

    private static boolean isClientDisconnect(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof ClientAbortException || cur instanceof AsyncRequestNotUsableException) return true;
            cur = cur.getCause();
        }
        return false;
    }
}
