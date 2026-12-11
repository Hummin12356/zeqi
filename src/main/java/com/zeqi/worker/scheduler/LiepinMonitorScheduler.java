package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.AiAdvisorService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.LiepinService;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.liepin.Liepin;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.service.LiepinJobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * 猎聘定时增量监控调度器（复用 PlatformMonitorCoordinator 跨平台互斥与随机抖动调度）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LiepinMonitorScheduler {

    private static final String PLATFORM = ScoringModels.PLATFORM_LIEPIN;
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ConfigService configService;
    private final LiepinService liepinService;
    private final LiepinJobService liepinJobService;
    private final PlaywrightManager playwrightManager;
    private final PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private AiAdvisorService aiAdvisorService;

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
    private volatile String lastMessage = "尚未执行猎聘监控扫描";
    private volatile Consumer<JobProgressMessage> defaultProgressBroadcaster;

    public void setDefaultProgressBroadcaster(Consumer<JobProgressMessage> broadcaster) {
        this.defaultProgressBroadcaster = broadcaster;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 40_000)
    public void tick() {
        LiepinConfig config;
        try {
            config = configService.getLiepinConfig();
        } catch (Exception e) {
            log.debug("定时监控读取猎聘配置失败: {}", e.getMessage());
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
        if (!PlatformMonitorCoordinator.isWithinActiveHours(config.getMonitorActiveHours(), now.toLocalTime())) {
            lastMessage = "当前处于静默时段（允许时段: " + config.getMonitorActiveHours() + "）";
            return;
        }

        if (liepinJobService.isRunning()) {
            return;
        }
        if (monitorCoordinator.isAnotherPlatformRunning(PLATFORM)) {
            lastMessage = "等待其他平台抓取任务完成（当前占用：" + monitorCoordinator.getActiveBrowserPlatform() + "）";
            return;
        }

        if (nextScanAt == null) {
            nextScanAt = now.plusSeconds(15);
            lastMessage = "猎聘监控已就绪，即将开始首轮扫描";
            return;
        }
        if (now.isBefore(nextScanAt)) {
            return;
        }

        if (jobTrackService != null && !jobTrackService.hasExecutableTrack(PLATFORM, null)) {
            lastMessage = "猎聘当前未勾选参与采集的求职岗位，跳过本轮定时监控";
            scheduleNext(config.getMonitorIntervalMinutes());
            return;
        }

        if (pendingQueueCountService != null) {
            Integer pendingCount = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(config.getPendingQueueLimit()) > 0
                    ? pendingQueueCountService.countPendingForPlatform(PLATFORM) : null;
            var wl = waterlineGuard.evaluate(pendingCount, config.getPendingQueueLimit(), config.getPendingQueueResumeLimit());
            if (wl.shouldPause()) {
                lastMessage = wl.message();
                scheduleNext(config.getMonitorIntervalMinutes());
                return;
            }
        }

        boolean ready;
        try {
            ready = playwrightManager.ensureLoggedInOrWake(PLATFORM);
        } catch (Exception e) {
            log.warn("定时监控唤醒猎聘抓岗浏览器校验登录态失败: {}", e.getMessage());
            lastMessage = "猎聘抓岗浏览器唤醒失败，跳过本轮定时监控";
            scheduleNext(config.getMonitorIntervalMinutes());
            return;
        }
        if (!ready) {
            lastMessage = "猎聘未登录，跳过本轮定时监控";
            if (notificationRhythmService != null) {
                notificationRhythmService.onPlatformAlertAsync(
                        PLATFORM,
                        com.zeqi.application.notification.dto.NotificationModels.EVENT_LOGIN_EXPIRED,
                        "猎聘登录态已失效，定时监控暂时跳过，请打开择栖重新扫码登录。");
            }
            scheduleNext(config.getMonitorIntervalMinutes());
            return;
        }

        runScanAsync(null, "SCHEDULED");
    }

    public synchronized Map<String, Object> triggerScanNow(Consumer<JobProgressMessage> progressListener) {
        return triggerScanNow(progressListener, null, (Long) null);
    }

    public synchronized Map<String, Object> triggerScanNow(
            Consumer<JobProgressMessage> progressListener,
            Boolean requestedAutoDeliver
    ) {
        return triggerScanNow(progressListener, requestedAutoDeliver, (Long) null);
    }

    public synchronized Map<String, Object> triggerScanNow(
            Consumer<JobProgressMessage> progressListener,
            Boolean requestedAutoDeliver,
            Long requestedTrackId
    ) {
        return triggerScanNowForTracks(progressListener, requestedAutoDeliver,
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null);
    }

    public synchronized Map<String, Object> triggerScanNowForTracks(
            Consumer<JobProgressMessage> progressListener,
            Boolean requestedAutoDeliver,
            List<Long> requestedTrackIds
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        Long singleTrackId = (requestedTrackIds != null && requestedTrackIds.size() == 1) ? requestedTrackIds.get(0) : null;
        boolean hasMultiIds = requestedTrackIds != null && requestedTrackIds.size() > 1;
        if (jobTrackService != null && !(hasMultiIds
                ? jobTrackService.hasExecutableTracks(PLATFORM, requestedTrackIds)
                : jobTrackService.hasExecutableTrack(PLATFORM, singleTrackId))) {
            resp.put("success", false);
            resp.put("message", "请先在「采集方向设置」为猎聘启用要采集的方向");
            return resp;
        }
        if (liepinJobService.isRunning()) {
            resp.put("success", false);
            resp.put("message", "猎聘任务正在运行中，请稍候或先停止当前任务");
            return resp;
        }
        if (monitorCoordinator.isAnotherPlatformRunning(PLATFORM)) {
            resp.put("success", false);
            resp.put("message", "另一平台正在使用抓取浏览器（" + monitorCoordinator.getActiveBrowserPlatform() + "），请稍候再试");
            return resp;
        }
        if (!playwrightManager.ensureLoggedInOrWake(PLATFORM)) {
            resp.put("success", false);
            resp.put("message", playwrightManager.isPlatformReady(PLATFORM)
                    ? "猎聘未登录或会话已失效，请点击登录并扫码后重试"
                    : "请先在浏览器中登录猎聘");
            return resp;
        }
        pausedByRisk = false;
        pauseReason = null;
        runScanAsync(progressListener, "MANUAL", requestedAutoDeliver, requestedTrackIds);
        resp.put("success", true);
        resp.put("message", hasMultiIds
                ? "已启动猎聘指定 " + requestedTrackIds.size() + " 个方向增量快扫"
                : singleTrackId != null ? "已启动猎聘单岗位增量快扫" : "已启动猎聘增量快扫");
        return resp;
    }

    public void onConfigUpdated() {
        onConfigUpdated(true);
    }

    public void onConfigUpdated(boolean resetRiskPause) {
        try {
            LiepinConfig config = configService.getLiepinConfig();
            if (!Boolean.TRUE.equals(config.getMonitorEnabled())) {
                nextScanAt = null;
                if (resetRiskPause) {
                    pausedByRisk = false;
                    pauseReason = null;
                    lastMessage = "猎聘定时监控已关闭";
                } else if (!pausedByRisk) {
                    lastMessage = "猎聘定时监控已关闭";
                }
            } else {
                if (resetRiskPause) {
                    pausedByRisk = false;
                    pauseReason = null;
                }
                if (!pausedByRisk && nextScanAt == null) {
                    nextScanAt = LocalDateTime.now().plusSeconds(15);
                    lastMessage = "猎聘定时监控已开启，即将开始扫描";
                }
            }
        } catch (Exception e) {
            log.debug("刷新猎聘监控排期异常: {}", e.getMessage());
        }
    }

    /**
     * 返回与 Boss / 智联字段对齐的监控状态快照，直接驱动统一 PlatformWorkbenchShell 与监控控制条。
     */
    public Map<String, Object> getStatusSnapshot() {
        return getStatusSnapshot(true);
    }

    public Map<String, Object> getStatusSnapshot(boolean detailed) {
        if (!detailed) return getCachedStatus();
        Map<String, Object> status = new LinkedHashMap<>();
        LiepinConfig config = null;
        try {
            config = configService.getLiepinConfig();
        } catch (Exception ignore) {}

        boolean monitorEnabled = config != null && Boolean.TRUE.equals(config.getMonitorEnabled());
        monitorEnabledSnapshot = monitorEnabled;
        boolean autoDeliver = config != null && Boolean.TRUE.equals(config.getAutoDeliver());
        int dailyLimit = config != null && config.getDailyDeliverLimit() != null
                ? config.getDailyDeliverLimit() : LiepinConfig.DEFAULT_DAILY_DELIVER_LIMIT;
        int monitorMaxScan = com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(
                config != null ? config.getMonitorMaxScan() : null);
        int fullMaxScan = com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(
                config != null ? config.getFullMaxScan() : null);
        int monitorDailyDetailLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config != null ? config.getMonitorDailyDetailLimit() : null, true);
        int monitorDetailClickLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                config != null ? config.getMonitorDetailClickLimit() : null, true, monitorDailyDetailLimit);
        int fullDetailClickLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                config != null ? config.getFullDetailClickLimit() : null, true, monitorDailyDetailLimit);
        boolean fullRefreshExisting = config != null && Boolean.TRUE.equals(config.getFullRefreshExisting());
        int monitorDetailCooldownHours = com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(
                config != null ? config.getMonitorDetailCooldownHours() : null);
        boolean inRiskCooldown = liepinJobService.isInRiskCooldown();
        long todayDetailFetchCount = liepinService.countTodayDetailFetches();
        long todayDetailRemaining = Math.max(0L, (long) monitorDailyDetailLimit - todayDetailFetchCount);
        List<String> monitorRescanGrades = config != null && config.getMonitorRescanGrades() != null
                ? config.getMonitorRescanGrades() : List.of("S", "A");

        BossJobService.RunHistoryItem lastRun = liepinJobService.getLastRun();
        boolean running = liepinJobService.isRunning();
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

        boolean loggedIn = playwrightManager.isLoggedIn(PLATFORM);
        boolean loginChecked = playwrightManager.isLoginChecked(PLATFORM);
        boolean savedSession = playwrightManager.hasSavedSession(PLATFORM);

        status.put("platform", PLATFORM);
        status.put("monitorEnabled", monitorEnabled);
        status.put("autoDeliver", autoDeliver);
        status.put("autoGreet", autoDeliver);
        status.put("isRunning", running);
        status.put("stopping", liepinJobService.isStopping());
        status.put("currentTaskMode", liepinJobService.getCurrentTaskMode());
        status.put("currentTriggerSource", liepinJobService.getCurrentTriggerSource());
        status.put("activeTrackId", liepinJobService.getCurrentActiveTrackId());
        status.put("activeTrackName", liepinJobService.getCurrentActiveTrackName());
        status.put("activeTrackIndex", liepinJobService.getCurrentActiveTrackIndex());
        status.put("totalActiveTracks", liepinJobService.getCurrentTotalActiveTracks());
        status.put("plannedTrackNames", liepinJobService.getCurrentPlannedTrackNames());
        status.put("currentStartedAt", liepinJobService.getCurrentStartedAtFormatted());
        status.put("runningSeconds", running ? liepinJobService.runningForMillis() / 1000L : 0L);
        status.put("currentProgressMessage", liepinJobService.getCurrentProgressMessage());
        status.put("currentProgressCurrent", liepinJobService.getCurrentProgressCurrent());
        status.put("currentProgressTotal", liepinJobService.getCurrentProgressTotal());
        status.put("isLoggedIn", loggedIn);
        status.put("loginChecked", loginChecked);
        status.put("savedSession", savedSession);
        status.put("liepinLoginChecked", loginChecked);
        status.put("liepinSavedSession", savedSession);
        status.put("browserRunning", playwrightManager.isInitialized());
        status.put("pausedByRisk", pausedByRisk);
        status.put("pauseReason", pauseReason);
        Integer pending = null;
        if (pendingQueueCountService != null) {
            if (monitorEnabled && com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(
                    config.getPendingQueueLimit()) > 0) {
                pendingQueueCountService.countPendingForPlatform(PLATFORM);
            }
            pending = pendingQueueCountService.cachedPendingForPlatform(PLATFORM);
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
        status.put("recentRuns", liepinJobService.getRecentRuns());
        status.put("todayDeliveredCount", liepinService.countTodayDeliveredJobs());
        status.put("todayDetailFetchCount", todayDetailFetchCount);
        status.put("todayDetailRemaining", todayDetailRemaining);
        status.put("inRiskCooldown", inRiskCooldown);
        status.put("dailyDeliverLimit", dailyLimit);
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
        status.put("activeHours", config != null ? config.getMonitorActiveHours() : LiepinConfig.DEFAULT_MONITOR_ACTIVE_HOURS);
        status.put("intervalMinutes", config != null ? config.getMonitorIntervalMinutes() : LiepinConfig.DEFAULT_MONITOR_INTERVAL_MINUTES);
        return status;
    }

    private Map<String, Object> getCachedStatus() {
        Map<String, Object> status = new LinkedHashMap<>();
        BossJobService.RunHistoryItem lastRun = liepinJobService.getLastRun();
        String effectiveLastScanAt = lastScanAt != null ? lastScanAt.format(DT_FMT) : null;
        String effectiveLastMessage = lastMessage;
        if (lastRun != null && lastRun.finishedAt() != null
                && (effectiveLastScanAt == null || lastRun.finishedAt().compareTo(effectiveLastScanAt) >= 0)) {
            effectiveLastScanAt = lastRun.finishedAt();
            if (!pausedByRisk && lastRun.summaryMessage() != null && !lastRun.summaryMessage().isBlank()) {
                effectiveLastMessage = lastRun.summaryMessage();
            }
        }
        status.put("isRunning", liepinJobService.isRunning());
        status.put("lastScanAt", effectiveLastScanAt);
        status.put("pausedByRisk", pausedByRisk);
        status.put("lastMessage", effectiveLastMessage);
        status.put("currentProgressMessage", liepinJobService.getCurrentProgressMessage());
        status.put("currentProgressCurrent", liepinJobService.getCurrentProgressCurrent());
        status.put("currentProgressTotal", liepinJobService.getCurrentProgressTotal());
        Integer pending = pendingQueueCountService == null ? null : pendingQueueCountService.cachedPendingForPlatform(PLATFORM);
        status.putAll(waterlineGuard.cachedSnapshotFields(pending, monitorEnabledSnapshot));
        return status;
    }

    private void runScanAsync(Consumer<JobProgressMessage> progressListener, String triggerSource) {
        runScanAsync(progressListener, triggerSource, null, null);
    }

    private void runScanAsync(
            Consumer<JobProgressMessage> progressListener,
            String triggerSource,
            Boolean requestedAutoDeliver,
            List<Long> requestedTrackIds
    ) {
        lastMessage = "正在执行猎聘增量快扫...";
        CompletableFuture.runAsync(() -> {
            LiepinConfig config = configService.getLiepinConfig();
            Consumer<JobProgressMessage> callback = pm -> {
                if (progressListener != null) {
                    progressListener.accept(pm);
                } else if (defaultProgressBroadcaster != null) {
                    defaultProgressBroadcaster.accept(pm);
                }
                log.info("[liepin-monitor] {}", pm.getMessage());
            };
            Long singleTrackId = (requestedTrackIds != null && requestedTrackIds.size() == 1) ? requestedTrackIds.get(0) : null;
            boolean hasMultiIds = requestedTrackIds != null && requestedTrackIds.size() > 1;
            Liepin.RunSummary summary = hasMultiIds
                    ? liepinJobService.executeMonitorScanForTracks(callback, triggerSource, requestedAutoDeliver, requestedTrackIds)
                    : singleTrackId != null
                    ? liepinJobService.executeMonitorScan(callback, triggerSource, requestedAutoDeliver, singleTrackId)
                    : liepinJobService.executeMonitorScan(callback, triggerSource, requestedAutoDeliver);

            lastScanAt = LocalDateTime.now();
            if (summary != null) {
                lastScannedCount = summary.scannedCount();
                lastNewJobCount = summary.newJobCount();
                lastQualifiedNewJobCount = summary.qualifiedNewJobCount();
                lastDeliveredCount = summary.deliveredCount();
                if (summary.hitLoginExpired() && !summary.hitSecurityVerify()) {
                    lastMessage = "猎聘登录态已失效，请重新登录";
                    if ("SCHEDULED".equalsIgnoreCase(triggerSource) && notificationRhythmService != null) {
                        notificationRhythmService.onPlatformAlertAsync(
                                PLATFORM,
                                com.zeqi.application.notification.dto.NotificationModels.EVENT_LOGIN_EXPIRED,
                                "猎聘定时监控检测到登录态已失效，请打开本机择栖重新登录猎聘。");
                    }
                    if (Boolean.TRUE.equals(config.getMonitorEnabled())) {
                        scheduleNext(config.getMonitorIntervalMinutes());
                    } else {
                        nextScanAt = null;
                    }
                    return;
                }
                if (summary.hitSecurityVerify()) {
                    pausedByRisk = true;
                    pauseReason = "触发猎聘安全验证，已自动暂停监控，请完成后点击「立即恢复快扫」";
                    lastMessage = pauseReason;
                    nextScanAt = null;
                    if (notificationRhythmService != null) {
                        notificationRhythmService.onPlatformAlertAsync(
                                PLATFORM,
                                com.zeqi.application.notification.dto.NotificationModels.EVENT_SECURITY_VERIFY,
                                pauseReason);
                    }
                    return;
                }
                lastMessage = String.format("猎聘扫描 %d 条，新发现 %d 条，沟通 %d 条",
                        summary.scannedCount(), summary.newJobCount(), summary.deliveredCount());
                if (aiAdvisorService != null && !summary.newJobIds().isEmpty()) {
                    try {
                        Map<Long, List<Long>> byTrack = summary.newJobIdsByTrack();
                        if (byTrack != null && !byTrack.isEmpty()) {
                            for (var entry : byTrack.entrySet()) {
                                if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                                    aiAdvisorService.enqueueNewJobsFromScan(PLATFORM, entry.getValue(), entry.getKey());
                                }
                            }
                        } else {
                            aiAdvisorService.enqueueNewJobsFromScan(PLATFORM, summary.newJobIds());
                        }
                    } catch (Exception ex) {
                        log.warn("猎聘扫描结束后触发 AI 参谋自动入池异常: {}", ex.getMessage());
                    }
                }
                if (commAutoSyncScheduler != null && !summary.stoppedByUser()) {
                    commAutoSyncScheduler.notifyScanCompleted(PLATFORM);
                }
            } else {
                lastMessage = "本轮猎聘扫描未返回结果（可能未登录或浏览器正忙）";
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
                ? intervalMinutes : LiepinConfig.DEFAULT_MONITOR_INTERVAL_MINUTES;
        nextScanAt = PlatformMonitorCoordinator.computeNextJitteredRun(LocalDateTime.now(), base);
    }
}
