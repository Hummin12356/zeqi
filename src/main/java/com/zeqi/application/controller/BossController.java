package com.zeqi.application.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.JobTrackService.TrackIdScope;
import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.BossMonitorScheduler;
import com.zeqi.worker.service.BossJobService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Boss 平台控制器（单平台合并版）：进度 SSE 与任务接口
 */
@Slf4j
@RestController
@RequestMapping("/api/boss")
@CrossOrigin(origins = "*")
@RequiredArgsConstructor
public class BossController {
    private static final ObjectMapper objectMapper = new ObjectMapper();

    private final BossJobService bossJobService;
    private final PlaywrightManager playwrightManager;
    private final BossMonitorScheduler bossMonitorScheduler;

    private final List<SseEmitter> bossProgressEmitters = new CopyOnWriteArrayList<>();

    @PostConstruct
    void initProgressBroadcaster() {
        bossMonitorScheduler.setDefaultProgressBroadcaster(this::sendBossProgress);
    }

    /** SSE - Boss投递任务进度推送 */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamBossProgress() {
        SseEmitter emitter = new SseEmitter(0L); // 永不超时
        bossProgressEmitters.add(emitter);

        emitter.onCompletion(() -> {
            log.info("Boss进度SSE连接已完成");
            bossProgressEmitters.remove(emitter);
        });
        emitter.onTimeout(() -> {
            log.info("Boss进度SSE连接超时");
            bossProgressEmitters.remove(emitter);
        });
        emitter.onError(e -> {
            log.error("Boss进度SSE连接错误", e);
            bossProgressEmitters.remove(emitter);
        });

        try {
            emitter.send(SseEmitter.event().name("connected").data(Map.of("message", "已连接到Boss投递进度推送")));
        } catch (IOException e) {
            log.error("发送SSE连接消息失败", e);
        }
        return emitter;
    }

    /** POST - 启动Boss投递任务 */
    @PostMapping("/execute")
    public ResponseEntity<Map<String, Object>> executeBoss() {
        if (bossJobService.isRunning()) {
            return ResponseEntity.ok(Map.of(
                    "status", "already_running",
                    "message", "Boss投递任务已在运行中"
            ));
        }

        CompletableFuture.runAsync(() -> bossJobService.executeDelivery(this::sendBossProgress));

        return ResponseEntity.ok(Map.of(
                "status", "started",
                "message", "Boss投递任务已启动"
        ));
    }

    /** POST - 启动Boss投递任务（前端使用的接口，支持按指定 trackId 定向采集）*/
    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startBoss(
            @RequestParam(value = "trackId", required = false) Long trackIdParam,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!playwrightManager.ensureLoggedInOrWake("boss")) {
                response.put("success", false);
                response.put("message", playwrightManager.isPlatformReady("boss")
                        ? "Boss 登录已失效，请点击「去登录 Boss」，扫码后重试"
                        : "请先点击「去登录 Boss」扫码登录");
                response.put("status", "not_logged_in");
                return ResponseEntity.badRequest().body(response);
            }
            if (bossJobService.isRunning()) {
                long seconds = bossJobService.runningForMillis() / 1000;
                response.put("success", false);
                response.put("message", String.format(
                        "Boss任务已在运行中（已运行 %d 分 %d 秒）。如果长时间没有进展，先点\"停止投递\"再重新开始",
                        seconds / 60, seconds % 60));
                response.put("status", "running");
                response.put("runningSeconds", seconds);
                return ResponseEntity.badRequest().body(response);
            }
            Long requestedTrackId = trackIdParam != null && trackIdParam > 0
                    ? trackIdParam
                    : parseOptionalLong(body != null ? body.get("trackId") : null);
            Boolean expectedAutoGreet = parseOptionalBoolean(body != null ? body.get("expectedAutoGreet") : null);
            boolean forcePureCollect = body != null && Boolean.TRUE.equals(body.get("forcePureCollect"));
            if (!forcePureCollect && expectedAutoGreet != null && !bossJobService.autoGreetingModeMatches(expectedAutoGreet)) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", BossJobService.AUTO_GREETING_CHANGED));
            }
            CompletableFuture.runAsync(() -> bossJobService.executeDelivery(requestedTrackId, expectedAutoGreet, forcePureCollect, pm -> {
                sendBossProgress(pm);
                log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
            }));
            response.put("success", true);
            response.put("message", requestedTrackId != null ? "Boss单岗位采集任务启动成功" : "Boss任务启动成功");
            response.put("status", "started");
            log.info("通过API启动Boss任务成功 (trackId={})", requestedTrackId);
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("启动Boss任务失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "启动 Boss 任务失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** POST - 停止Boss投递任务 */
    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            if (!bossJobService.isRunning()) {
                response.put("success", false);
                response.put("message", "没有正在运行的Boss任务");
                return ResponseEntity.badRequest().body(response);
            }
            bossJobService.stopDelivery();
            response.put("success", true);
            response.put("message", "Boss任务停止请求已发送");
            log.info("通过API停止Boss任务");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("停止Boss任务失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "停止 Boss 任务失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** POST - 唤起受控浏览器并打开Boss登录页 */
    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerBossLogin() {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean alreadyLoggedIn = playwrightManager.triggerBossLogin();
            response.put("success", true);
            response.put("alreadyLoggedIn", alreadyLoggedIn);
            response.put("message", alreadyLoggedIn
                    ? "检测到 Boss 直聘已登录！"
                    : "已在独立受控 Chrome 窗口打开 Boss 登录页，请前往该窗口扫码登录（完成后 3 秒内自动识别）。");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            if (UserFriendlyErrorTranslator.isBrowserClosed(e)) {
                log.info("用户关闭了采集浏览器窗口，已取消 Boss 登录");
                response.put("success", false);
                response.put("cancelled", true);
                response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "Boss 直聘"));
                return ResponseEntity.ok(response);
            }
            log.error("打开Boss登录页失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "Boss 直聘"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** POST - 退出Boss登录 */
    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutBoss() {
        Map<String, Object> response = new HashMap<>();
        try {
            playwrightManager.logout("boss");
            response.put("success", true);
            response.put("message", "Boss 直聘已退出登录并清除本机登录状态");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("退出登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "退出登录失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /** GET - 获取Boss任务状态 */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getBossStatus() {
        return ResponseEntity.ok(bossJobService.getStatus());
    }

    /** GET - 获取定时监控状态快照 */
    @GetMapping("/monitor/status")
    public ResponseEntity<Map<String, Object>> getMonitorStatus() {
        return ResponseEntity.ok(bossMonitorScheduler.getStatusSnapshot());
    }

    /** POST - 手动立即触发一次增量监控扫描（可选 trackId 定向单岗快扫） */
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
        Boolean expectedAutoGreet = parseOptionalBoolean(body != null ? body.get("expectedAutoGreet") : null);
        boolean forcePureCollect = body != null && Boolean.TRUE.equals(body.get("forcePureCollect"));
        Map<String, Object> result = requestedTrackIds.size() > 1
                ? bossMonitorScheduler.triggerScanNowForTracks(pm -> {
                    sendBossProgress(pm);
                    log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
                }, requestedTrackIds, expectedAutoGreet, forcePureCollect)
                : bossMonitorScheduler.triggerScanNow(pm -> {
                    sendBossProgress(pm);
                    log.info("[{}] {}", pm.getPlatform(), pm.getMessage());
                }, requestedTrackIds.isEmpty() ? null : requestedTrackIds.get(0), expectedAutoGreet, forcePureCollect);
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    /** POST - 对指定已入库岗位执行单条一键打招呼（支持 customGreeting、sendImgResume、allowRepeatChat、resumeId、trackId 单次覆盖） */
    @PostMapping("/jobs/{id}/deliver")
    public ResponseEntity<Map<String, Object>> deliverSingleJob(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        String customGreeting = body != null && body.get("customGreeting") != null
                ? String.valueOf(body.get("customGreeting"))
                : null;
        Boolean sendImgResume = parseOptionalBoolean(body != null ? body.get("sendImgResume") : null);
        Boolean allowRepeatChat = parseOptionalBoolean(body != null ? body.get("allowRepeatChat") : null);
        Long resumeId = parseOptionalLong(body != null ? body.get("resumeId") : null);
        Long trackId = parseOptionalLong(body != null ? body.get("trackId") : null);
        PreviewSelection expected = null;
        if (body != null && body.get("expectedResume") != null) {
            if (!(body.get("expectedResume") instanceof Map<?, ?> selection)
                    || !(selection.get("source") instanceof String source) || source.isBlank()) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "请重新预览简历后再试"));
            }
            expected = new PreviewSelection(parseOptionalLong(selection.get("resumeId")),
                    parseOptionalLong(selection.get("trackId")), source,
                    selection.get("imageSha256") instanceof String digest ? digest : null);
        }
        Map<String, Object> result = expected == null
                ? bossJobService.deliverSingleJob(id, customGreeting, sendImgResume, allowRepeatChat, resumeId, trackId)
                : bossJobService.deliverSingleJob(id, customGreeting, sendImgResume, allowRepeatChat, resumeId, trackId, expected);
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        return ok ? ResponseEntity.ok(result) : ResponseEntity.badRequest().body(result);
    }

    private static Long parseOptionalLong(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) {
            long v = n.longValue();
            return v > 0 ? v : null;
        }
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

    private void sendBossProgress(JobProgressMessage message) {
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : bossProgressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("progress").data(objectMapper.writeValueAsString(message)));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("Boss进度 SSE 客户端已断开，移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送Boss进度消息失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        bossProgressEmitters.removeAll(deadEmitters);
    }

    /** 心跳 - Boss进度 SSE */
    @Scheduled(fixedRate = 30000)
    public void heartbeatBossProgress() {
        if (bossProgressEmitters.isEmpty()) return;
        List<SseEmitter> deadEmitters = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : bossProgressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keep-alive"));
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException ||
                        e instanceof ClientAbortException ||
                        (e.getCause() instanceof ClientAbortException) ||
                        (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止了一个已建立的连接"))) {
                    log.debug("Boss进度 SSE 客户端已断开（心跳），移除连接: {}", e.getMessage());
                    try { emitter.complete(); } catch (Exception ignored) {}
                } else {
                    log.error("发送Boss进度心跳失败", e);
                }
                deadEmitters.add(emitter);
            }
        }
        bossProgressEmitters.removeAll(deadEmitters);
    }

    /** 停机前主动结束 Boss 进度 SSE 长连接，避免 Tomcat 优雅停机阶段等待超时 */
    @PreDestroy
    public void closeAllEmitters() {
        for (SseEmitter emitter : bossProgressEmitters) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
        bossProgressEmitters.clear();
    }
}
