package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.service.AiAdvisorService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.worker.boss.Boss;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.utils.Bot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * Boss直聘定时增量监控调度器。
 * 架构保持平台解耦，后续扩展猎聘等平台时可按同样约定实现对应 Scheduler。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BossMonitorScheduler {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long OFFLINE_ALERT_COOLDOWN_MS = 60L * 60L * 1000L; // 掉线告警冷却 60 分钟

    private final ConfigService configService;
    private final BossService bossService;
    private final BossJobService bossJobService;
    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private AiAdvisorService aiAdvisorService;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.JobTrackService jobTrackService;

    @Autowired(required = false)
    private com.zeqi.application.notification.service.NotificationRhythmService notificationRhythmService;

    @Autowired(required = false)
    private PlatformCommAutoSyncScheduler commAutoSyncScheduler;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.PendingQueueCountService pendingQueueCountService;

    private volatile boolean monitorEnabledSnapshot;

    private final com.zeqi.worker.utils.PendingQueueWaterlineGuard waterlineGuard =
            new com.zeqi.worker.utils.PendingQueueWaterlineGuard();

    private volatile boolean pausedByRisk = false;
    private volatile String pauseReason = null;
    private volatile LocalDateTime lastScanAt = null;
    private volatile LocalDateTime nextScanAt = null;
    private volatile int lastScannedCount = 0;
    private volatile int lastNewJobCount = 0;
    private volatile int lastQualifiedNewJobCount = 0;
    private volatile int lastDeliveredCount = 0;
    private volatile String lastMessage = "尚未执行监控扫描";
    private volatile long lastOfflineAlertMs = 0L;
    private volatile Consumer<JobProgressMessage> defaultProgressBroadcaster;

    public void setDefaultProgressBroadcaster(Consumer<JobProgressMessage> broadcaster) {
        this.defaultProgressBroadcaster = broadcaster;
    }

    void setNextScanAtForTest(LocalDateTime nextScanAt) {
        this.nextScanAt = nextScanAt;
    }

    void setPendingQueueCountServiceForTest(com.zeqi.application.scoring.service.PendingQueueCountService service) {
        this.pendingQueueCountService = service;
    }

    /**
     * 每分钟巡检一次是否到达监控执行窗口（真正执行间隔由 boss_config.monitor_interval_minutes + 随机抖动控制）
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 20_000)
    public void tick() {
        BossConfig config;
        try {
            config = configService.getBossConfig();
        } catch (Exception e) {
            log.debug("定时监控读取Boss配置失败: {}", e.getMessage());
            return;
        }

        monitorEnabledSnapshot = config != null && Boolean.TRUE.equals(config.getMonitorEnabled());
        if (!monitorEnabledSnapshot) {
            nextScanAt = null;
            return;
        }

        if (pausedByRisk) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        if (!isWithinActiveHours(config.getMonitorActiveHours(), now.toLocalTime())) {
            lastMessage = "当前处于静默时段（允许时段: " + config.getMonitorActiveHours() + "）";
            return;
        }

        if (bossJobService.isRunning()) {
            return;
        }
        if (monitorCoordinator != null && monitorCoordinator.isAnotherPlatformRunning("boss")) {
            lastMessage = "等待其他平台抓取任务完成（当前占用：" + monitorCoordinator.getActiveBrowserPlatform() + "）";
            return;
        }

        if (nextScanAt == null) {
            // 首次开启监控后安排 15 秒内执行第一轮，便于即时看到效果
            nextScanAt = now.plusSeconds(15);
            lastMessage = "监控已就绪，即将开始首轮扫描";
            return;
        }

        if (now.isBefore(nextScanAt)) {
            return;
        }

        if (jobTrackService != null && !jobTrackService.hasExecutableTrack("boss", null)) {
            lastMessage = "当前平台未勾选参与采集的求职岗位，跳过本轮定时监控";
            scheduleNext(config.getMonitorIntervalMinutes());
            return;
        }

        if (pendingQueueCountService != null) {
            Integer pendingCount = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(config.getPendingQueueLimit()) > 0
                    ? pendingQueueCountService.countPendingForPlatform("boss") : null;
            var wl = waterlineGuard.evaluate(pendingCount, config.getPendingQueueLimit(), config.getPendingQueueResumeLimit());
            if (wl.shouldPause()) {
                lastMessage = wl.message();
                scheduleNext(config.getMonitorIntervalMinutes());
                return;
            }
        }

        boolean bossReady;
        try {
            bossReady = playwrightManager.ensureLoggedInOrWake("boss");
        } catch (Exception e) {
            log.warn("定时监控唤醒 Boss 抓岗浏览器校验登录态失败: {}", e.getMessage());
            lastMessage = "Boss抓岗浏览器唤醒失败，跳过本轮定时监控";
            scheduleNext(config.getMonitorIntervalMinutes());
            return;
        }
        if (!bossReady) {
            lastMessage = "Boss直聘未登录，跳过本轮定时监控";
            maybeSendOfflineAlert();
            scheduleNext(config.getMonitorIntervalMinutes());
            return;
        }

        runScanAsync(null, "SCHEDULED");
    }

    /**
     * 手动触发一次增量监控扫描（会清除风控暂停标记）
     */
    public synchronized Map<String, Object> triggerScanNow(Consumer<JobProgressMessage> progressListener) {
        return triggerScanNow(progressListener, null);
    }

    public synchronized Map<String, Object> triggerScanNow(Consumer<JobProgressMessage> progressListener, Long requestedTrackId) {
        return triggerScanNow(progressListener, requestedTrackId, null);
    }

    public synchronized Map<String, Object> triggerScanNow(Consumer<JobProgressMessage> progressListener,
                                                            Long requestedTrackId, Boolean expectedAutoGreet) {
        return triggerScanNow(progressListener, requestedTrackId, expectedAutoGreet, false);
    }

    public synchronized Map<String, Object> triggerScanNow(Consumer<JobProgressMessage> progressListener,
                                                            Long requestedTrackId, Boolean expectedAutoGreet,
                                                            boolean forcePureCollect) {
        return triggerScanNowForTracks(progressListener,
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null,
                expectedAutoGreet, forcePureCollect);
    }

    public synchronized Map<String, Object> triggerScanNowForTracks(Consumer<JobProgressMessage> progressListener,
                                                                     List<Long> requestedTrackIds, Boolean expectedAutoGreet,
                                                                     boolean forcePureCollect) {
        if (!forcePureCollect && expectedAutoGreet != null && !bossJobService.autoGreetingModeMatches(expectedAutoGreet)) {
            return Map.of("success", false, "message", BossJobService.AUTO_GREETING_CHANGED);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        Long singleTrackId = (requestedTrackIds != null && requestedTrackIds.size() == 1) ? requestedTrackIds.get(0) : null;
        boolean hasMultiIds = requestedTrackIds != null && requestedTrackIds.size() > 1;
        if (jobTrackService != null && !(hasMultiIds
                ? jobTrackService.hasExecutableTracks("boss", requestedTrackIds)
                : jobTrackService.hasExecutableTrack("boss", singleTrackId))) {
            resp.put("success", false);
            resp.put("message", "请先在「采集方向设置」为 Boss直聘启用要采集的方向");
            return resp;
        }
        if (bossJobService.isRunning()) {
            resp.put("success", false);
            resp.put("message", "Boss任务正在运行中，请稍候或先停止当前任务");
            return resp;
        }
        if (monitorCoordinator != null && monitorCoordinator.isAnotherPlatformRunning("boss")) {
            resp.put("success", false);
            resp.put("message", "另一平台正在使用抓取浏览器（" + monitorCoordinator.getActiveBrowserPlatform() + "），请稍候再试");
            return resp;
        }
        if (!playwrightManager.ensureLoggedInOrWake("boss")) {
            resp.put("success", false);
            resp.put("message", playwrightManager.isPlatformReady("boss")
                    ? "Boss 登录已失效，请点击「去登录 Boss」，扫码后重试"
                    : "请先点击「去登录 Boss」扫码登录");
            return resp;
        }
        pausedByRisk = false;
        pauseReason = null;
        runScanAsync(progressListener, "MANUAL", requestedTrackIds, expectedAutoGreet, forcePureCollect);
        resp.put("success", true);
        resp.put("message", hasMultiIds
                ? "已启动 Boss 指定 " + requestedTrackIds.size() + " 个方向增量快扫"
                : singleTrackId != null ? "已启动 Boss 单岗位增量快扫" : "已启动 Boss 增量快扫");
        return resp;
    }

    /**
     * 配置更新后刷新排期（用户重新保存监控配置时清除风控挂起状态）
     */
    public void onConfigUpdated() {
        onConfigUpdated(true);
    }

    /**
     * 配置更新后刷新排期；套用偏好等仅修改搜索筛选条件的入口应传 resetRiskPause=false，
     * 避免意外解除风控暂停。
     */
    public void onConfigUpdated(boolean resetRiskPause) {
        try {
            BossConfig config = configService.getBossConfig();
            if (!Boolean.TRUE.equals(config.getMonitorEnabled())) {
                nextScanAt = null;
                if (resetRiskPause) {
                    pausedByRisk = false;
                    pauseReason = null;
                    lastMessage = "定时监控已关闭";
                } else if (!pausedByRisk) {
                    lastMessage = "定时监控已关闭";
                }
            } else {
                if (resetRiskPause) {
                    pausedByRisk = false;
                    pauseReason = null;
                }
                if (!pausedByRisk && nextScanAt == null) {
                    nextScanAt = LocalDateTime.now().plusSeconds(15);
                    lastMessage = "定时监控已开启，即将开始扫描";
                }
            }
        } catch (Exception e) {
            log.debug("刷新监控排期异常: {}", e.getMessage());
        }
    }

    /**
     * 返回监控面板状态快照
     */
    public Map<String, Object> getStatusSnapshot() {
        return getStatusSnapshot(true);
    }

    public Map<String, Object> getStatusSnapshot(boolean detailed) {
        if (!detailed) return getCachedStatus();
        Map<String, Object> status = new LinkedHashMap<>();
        BossConfig config = null;
        try {
            config = configService.getBossConfig();
        } catch (Exception ignore) {}

        boolean monitorEnabled = config != null && Boolean.TRUE.equals(config.getMonitorEnabled());
        monitorEnabledSnapshot = monitorEnabled;
        boolean autoGreet = config != null && Boolean.TRUE.equals(config.getAutoGreet());
        int dailyLimit = config != null && config.getDailyGreetLimit() != null
                ? config.getDailyGreetLimit() : BossConfig.DEFAULT_DAILY_GREET_LIMIT;
        int monitorMaxScan = com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(
                config != null ? config.getMonitorMaxScan() : null);
        int fullMaxScan = com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(
                config != null ? config.getFullMaxScan() : null);
        int monitorDailyDetailLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config != null ? config.getMonitorDailyDetailLimit() : null, false);
        int monitorDetailClickLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                config != null ? config.getMonitorDetailClickLimit() : null, false, monitorDailyDetailLimit);
        int fullDetailClickLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                config != null ? config.getFullDetailClickLimit() : null, false, monitorDailyDetailLimit);
        boolean fullRefreshExisting = config != null && Boolean.TRUE.equals(config.getFullRefreshExisting());
        int monitorDetailCooldownHours = com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(
                config != null ? config.getMonitorDetailCooldownHours() : null);
        boolean inRiskCooldown = bossJobService.isInRiskCooldown();
        int todayDetailFetchCount = bossService.countTodayDetailFetches();
        int todayDetailRemaining = Math.max(0, monitorDailyDetailLimit - todayDetailFetchCount);
        java.util.List<String> monitorRescanGrades = config != null && config.getMonitorRescanGrades() != null
                ? config.getMonitorRescanGrades() : java.util.List.of("S", "A");
        boolean monitorPreferLatestSort = config != null && Boolean.TRUE.equals(config.getMonitorPreferLatestSort());

        BossJobService.RunHistoryItem lastRun = bossJobService.getLastRun();
        boolean running = bossJobService.isRunning();
        String effectiveLastScanAt = lastScanAt != null ? lastScanAt.format(DT_FMT) : null;
        String effectiveLastMessage = lastMessage;
        int effectiveScanned = lastScannedCount;
        int effectiveNew = lastNewJobCount;
        int effectiveQualified = lastQualifiedNewJobCount;
        int effectiveDelivered = lastDeliveredCount;

        if (lastRun != null && (effectiveLastScanAt == null
                || (lastRun.finishedAt() != null && lastRun.finishedAt().compareTo(effectiveLastScanAt) >= 0))) {
            effectiveLastScanAt = lastRun.finishedAt();
            effectiveScanned = lastRun.scannedCount();
            effectiveNew = lastRun.newJobCount();
            effectiveQualified = lastRun.qualifiedNewJobCount();
            effectiveDelivered = lastRun.deliveredCount();
            if (!pausedByRisk && lastRun.summaryMessage() != null && !lastRun.summaryMessage().isBlank()) {
                effectiveLastMessage = lastRun.summaryMessage();
            }
        }

        status.put("monitorEnabled", monitorEnabled);
        status.put("autoGreet", autoGreet);
        status.put("isRunning", running);
        status.put("stopping", bossJobService.isStopping());
        status.put("currentTaskMode", bossJobService.getCurrentTaskMode());
        status.put("currentTriggerSource", bossJobService.getCurrentTriggerSource());
        status.put("activeTrackId", bossJobService.getCurrentActiveTrackId());
        status.put("activeTrackName", bossJobService.getCurrentActiveTrackName());
        status.put("activeTrackIndex", bossJobService.getCurrentActiveTrackIndex());
        status.put("totalActiveTracks", bossJobService.getCurrentTotalActiveTracks());
        status.put("plannedTrackNames", bossJobService.getCurrentPlannedTrackNames());
        status.put("currentStartedAt", bossJobService.getCurrentStartedAtFormatted());
        status.put("runningSeconds", running ? bossJobService.runningForMillis() / 1000L : 0L);
        status.put("currentProgressMessage", bossJobService.getCurrentProgressMessage());
        status.put("currentProgressCurrent", bossJobService.getCurrentProgressCurrent());
        status.put("currentProgressTotal", bossJobService.getCurrentProgressTotal());
        status.put("isLoggedIn", playwrightManager.isLoggedIn("boss"));
        status.put("bossLoginChecked", playwrightManager.isLoginChecked("boss"));
        status.put("bossSavedSession", playwrightManager.hasSavedSession("boss"));
        status.put("browserRunning", playwrightManager.isInitialized());
        status.put("pausedByRisk", pausedByRisk);
        status.put("pauseReason", pauseReason);
        Integer pending = null;
        if (pendingQueueCountService != null) {
            if (monitorEnabled && com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(
                    config.getPendingQueueLimit()) > 0) {
                pendingQueueCountService.countPendingForPlatform("boss");
            }
            pending = pendingQueueCountService.cachedPendingForPlatform("boss");
        }
        Map<String, Object> wlSnap = waterlineGuard.snapshotFields(
                pending,
                config != null ? config.getPendingQueueLimit() : null,
                config != null ? config.getPendingQueueResumeLimit() : null,
                monitorEnabled);
        status.putAll(wlSnap);
        if (!pausedByRisk && Boolean.TRUE.equals(wlSnap.get("pausedByWaterline"))
                && wlSnap.get("pendingQueueCount") instanceof Integer count) {
            effectiveLastMessage = com.zeqi.worker.utils.PendingQueueWaterlineGuard.buildPauseMessage(
                    count, (Integer) wlSnap.get("waterlineLimit"), (Integer) wlSnap.get("waterlineResumeAt"));
        }
        status.put("lastScanAt", effectiveLastScanAt);
        status.put("nextScanAt", (monitorEnabled && !pausedByRisk && nextScanAt != null) ? nextScanAt.format(DT_FMT) : null);
        status.put("lastScannedCount", effectiveScanned);
        status.put("lastNewJobCount", effectiveNew);
        status.put("lastQualifiedNewJobCount", effectiveQualified);
        status.put("lastDeliveredCount", effectiveDelivered);
        status.put("lastMessage", effectiveLastMessage);
        status.put("lastRun", lastRun);
        status.put("recentRuns", bossJobService.getRecentRuns());
        status.put("todayDeliveredCount", bossService.countTodayDeliveredJobs());
        status.put("todayDetailFetchCount", todayDetailFetchCount);
        status.put("todayDetailRemaining", todayDetailRemaining);
        status.put("inRiskCooldown", inRiskCooldown);
        status.put("dailyGreetLimit", dailyLimit);
        status.put("monitorMaxScan", monitorMaxScan);
        status.put("fullMaxScan", fullMaxScan);
        status.put("monitorDetailClickLimit", monitorDetailClickLimit);
        status.put("fullDetailClickLimit", fullDetailClickLimit);
        status.put("effectiveMonitorDetailClickLimit",
                com.zeqi.worker.utils.CollectionLimitPolicy.resolveEffectivePerRunDetailLimit(monitorDetailClickLimit, inRiskCooldown));
        status.put("effectiveFullDetailClickLimit",
                com.zeqi.worker.utils.CollectionLimitPolicy.resolveEffectivePerRunDetailLimit(fullDetailClickLimit, inRiskCooldown));
        status.put("fullRefreshExisting", fullRefreshExisting);
        status.put("monitorDailyDetailLimit", monitorDailyDetailLimit);
        status.put("monitorDetailCooldownHours", monitorDetailCooldownHours);
        status.put("monitorRescanGrades", monitorRescanGrades);
        status.put("monitorPreferLatestSort", monitorPreferLatestSort);
        status.put("activeHours", config != null ? config.getMonitorActiveHours() : BossConfig.DEFAULT_MONITOR_ACTIVE_HOURS);
        status.put("intervalMinutes", config != null ? config.getMonitorIntervalMinutes() : BossConfig.DEFAULT_MONITOR_INTERVAL_MINUTES);
        return status;
    }

    private Map<String, Object> getCachedStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        BossJobService.RunHistoryItem lastRun = bossJobService.getLastRun();
        String effectiveLastScanAt = lastScanAt != null ? lastScanAt.format(DT_FMT) : null;
        String effectiveLastMessage = lastMessage;
        if (lastRun != null && lastRun.finishedAt() != null
                && (effectiveLastScanAt == null || lastRun.finishedAt().compareTo(effectiveLastScanAt) >= 0)) {
            effectiveLastScanAt = lastRun.finishedAt();
            if (!pausedByRisk && lastRun.summaryMessage() != null && !lastRun.summaryMessage().isBlank()) {
                effectiveLastMessage = lastRun.summaryMessage();
            }
        }
        status.put("isRunning", bossJobService.isRunning());
        status.put("lastScanAt", effectiveLastScanAt);
        status.put("pausedByRisk", pausedByRisk);
        status.put("lastMessage", effectiveLastMessage);
        status.put("currentProgressMessage", bossJobService.getCurrentProgressMessage());
        status.put("currentProgressCurrent", bossJobService.getCurrentProgressCurrent());
        status.put("currentProgressTotal", bossJobService.getCurrentProgressTotal());
        Integer pending = pendingQueueCountService == null ? null : pendingQueueCountService.cachedPendingForPlatform("boss");
        status.putAll(waterlineGuard.cachedSnapshotFields(pending, monitorEnabledSnapshot));
        return status;
    }

    private void runScanAsync(Consumer<JobProgressMessage> progressListener, String triggerSource) {
        runScanAsync(progressListener, triggerSource, null, null, false);
    }

    private void runScanAsync(Consumer<JobProgressMessage> progressListener, String triggerSource,
                              List<Long> requestedTrackIds, Boolean expectedAutoGreet, boolean forcePureCollect) {
        lastMessage = "正在执行增量快扫...";
        CompletableFuture.runAsync(() -> {
            BossConfig config = configService.getBossConfig();
            Consumer<JobProgressMessage> callback = pm -> {
                if (progressListener != null) {
                    progressListener.accept(pm);
                } else if (defaultProgressBroadcaster != null) {
                    defaultProgressBroadcaster.accept(pm);
                }
                log.info("[boss-monitor] {}", pm.getMessage());
            };
            Long singleTrackId = (requestedTrackIds != null && requestedTrackIds.size() == 1) ? requestedTrackIds.get(0) : null;
            boolean hasMultiIds = requestedTrackIds != null && requestedTrackIds.size() > 1;
            Boss.RunSummary summary = hasMultiIds
                    ? bossJobService.executeMonitorScanForTracks(callback, triggerSource, requestedTrackIds, expectedAutoGreet, forcePureCollect)
                    : forcePureCollect
                    ? bossJobService.executeMonitorScan(callback, triggerSource, singleTrackId, expectedAutoGreet, true)
                    : expectedAutoGreet != null
                    ? bossJobService.executeMonitorScan(callback, triggerSource, singleTrackId, expectedAutoGreet)
                    : singleTrackId != null ? bossJobService.executeMonitorScan(callback, triggerSource, singleTrackId)
                    : bossJobService.executeMonitorScan(callback, triggerSource);
            lastScanAt = LocalDateTime.now();
            if (summary != null) {
                lastScannedCount = summary.scannedCount();
                lastNewJobCount = summary.newJobCount();
                lastQualifiedNewJobCount = summary.qualifiedNewJobCount();
                lastDeliveredCount = summary.deliveredCount();
                if (summary.hitSecurityVerify()) {
                    pausedByRisk = true;
                    pauseReason = "触发 Boss 安全验证，已自动暂停监控，请完成滑块验证后点击「立即扫描」或重新保存配置恢复";
                    lastMessage = pauseReason;
                    nextScanAt = null;
                    return;
                }
                if (summary.hitLoginExpired()) {
                    lastMessage = "Boss直聘登录态已失效，请重新扫码登录";
                    if ("SCHEDULED".equalsIgnoreCase(triggerSource)) {
                        maybeSendOfflineAlert();
                    }
                    if (Boolean.TRUE.equals(config.getMonitorEnabled())) {
                        scheduleNext(config.getMonitorIntervalMinutes());
                    } else {
                        nextScanAt = null;
                    }
                    return;
                }
                lastMessage = String.format("扫描 %d 条，新发现 %d 条（符合 %d 条），打招呼 %d 条",
                        summary.scannedCount(), summary.newJobCount(),
                        summary.qualifiedNewJobCount(), summary.deliveredCount());
                // 自动研判接收本轮新入库或首次命中该求职方向的岗位。
                if (aiAdvisorService != null && !summary.newJobIds().isEmpty()) {
                    try {
                        Map<Long, java.util.List<Long>> byTrack = summary.newJobIdsByTrack();
                        if (byTrack != null && !byTrack.isEmpty()) {
                            for (var entry : byTrack.entrySet()) {
                                if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                                    aiAdvisorService.enqueueNewJobsFromScan("boss", entry.getValue(), entry.getKey());
                                }
                            }
                        } else {
                            aiAdvisorService.enqueueNewJobsFromScan(summary.newJobIds());
                        }
                    } catch (Exception ex) {
                        log.warn("扫描结束后触发 AI 参谋自动入池异常（不影响主监控流程）: {}", ex.getMessage());
                    }
                }
                if (commAutoSyncScheduler != null && !summary.stoppedByUser()) {
                    commAutoSyncScheduler.notifyScanCompleted("boss");
                }
            } else {
                lastMessage = "本轮扫描未返回结果（可能未登录或被跳过）";
            }

            if (Boolean.TRUE.equals(config.getMonitorEnabled())) {
                scheduleNext(config.getMonitorIntervalMinutes());
            } else {
                nextScanAt = null;
            }
        });
    }

    private void scheduleNext(Integer intervalMinutes) {
        int base = (intervalMinutes != null && intervalMinutes >= 10)
                ? intervalMinutes : BossConfig.DEFAULT_MONITOR_INTERVAL_MINUTES;
        long delaySeconds = computeNextDelaySeconds(base, ThreadLocalRandom.current().nextDouble());
        nextScanAt = LocalDateTime.now().plusSeconds(delaySeconds);
    }

    private void maybeSendOfflineAlert() {
        if (notificationRhythmService != null) {
            notificationRhythmService.onPlatformAlertAsync(
                    com.zeqi.application.scoring.dto.ScoringModels.PLATFORM_BOSS,
                    com.zeqi.application.notification.dto.NotificationModels.EVENT_LOGIN_EXPIRED,
                    "定时监控无法继续扫描，请打开本机择栖重新扫码登录 Boss直聘。");
            return;
        }
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastOfflineAlertMs < OFFLINE_ALERT_COOLDOWN_MS) {
            return;
        }
        lastOfflineAlertMs = nowMs;
        Bot.sendMarkdownMessage("## ⚠️ BOSS直聘登录状态已失效\n"
                + "> 时间：" + LocalDateTime.now().format(DT_FMT) + "\n"
                + "> 定时监控无法继续扫描，请打开本机 Chrome 窗口重新扫码登录。");
    }

    /**
     * 判断当前时间是否处于允许运行的时间段内（格式如 "09:00-21:00"，支持跨午夜如 "22:00-02:00"）。
     * 为空或格式无法解析时兜底返回 true，避免配置手误导致监控静默失效。
     */
    public static boolean isWithinActiveHours(String activeHours, LocalTime now) {
        if (activeHours == null || activeHours.isBlank() || now == null) {
            return true;
        }
        String[] parts = activeHours.trim().split("-");
        if (parts.length != 2) {
            return true;
        }
        try {
            LocalTime start = LocalTime.parse(parts[0].trim());
            LocalTime end = LocalTime.parse(parts[1].trim());
            if (start.equals(end)) {
                return true;
            }
            if (start.isBefore(end)) {
                return !now.isBefore(start) && !now.isAfter(end);
            }
            // 跨午夜时段（如 22:00-02:00）
            return !now.isBefore(start) || !now.isAfter(end);
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 计算带 ±15% 随机抖动的下次调度秒数，避免机械固定周期成为风控特征。
     */
    public static long computeNextDelaySeconds(int intervalMinutes, double randomZeroToOne) {
        int safeMinutes = Math.max(10, intervalMinutes);
        double clamped = Math.max(0.0, Math.min(1.0, randomZeroToOne));
        double factor = 0.85 + clamped * 0.30; // [0.85, 1.15]
        return Math.max(60L, Math.round(safeMinutes * 60.0 * factor));
    }
}
