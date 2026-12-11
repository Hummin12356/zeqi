package com.zeqi.worker.service;

import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.Job51PlatformJobAdapter;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.application.service.Job51Service;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.job51.Job51;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;

/**
 * 51job 任务服务（Phase 5-B3 升级版）：
 * 原子化任务/浏览器槽位互斥、显式采集模式双保险、扫描后自动预筛重算与批量投递即时漏斗同步。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class Job51JobService implements JobPlatformService {
    private static final String SCORING_PLATFORM = ScoringModels.PLATFORM_JOB51;
    private static final String PLAYWRIGHT_PLATFORM = "51job";
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_RECENT_RUNS = 10;

    private final PlaywrightManager playwrightManager;
    private final ObjectProvider<Job51> job51Provider;
    private final ConfigService configService;
    private final Job51Service job51Service;
    private final PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.PendingQueueCountService pendingQueueCountService;

    @Autowired(required = false)
    private ObjectProvider<PreferenceProfileService> preferenceProfileServiceProvider;

    @Autowired(required = false)
    private ObjectProvider<PreScreenScoringService> preScreenScoringServiceProvider;

    @Autowired(required = false)
    private ObjectProvider<ApplicationTrackerService> applicationTrackerServiceProvider;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.JobTrackService> jobTrackServiceProvider;

    @Autowired(required = false)
    private ObjectProvider<com.zeqi.application.notification.service.NotificationRhythmService> notificationRhythmServiceProvider;

    @Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.PlatformExpectationService> expectationServiceProvider;

    private final PlatformTaskState taskState = new PlatformTaskState();
    private volatile long runningSince = 0L;
    private volatile LocalDateTime currentStartedAt = null;
    private volatile String currentTaskMode = "IDLE";
    private volatile String currentTriggerSource = "MANUAL";
    private volatile Long currentActiveTrackId = null;
    private volatile String currentActiveTrackName = null;
    private volatile Integer currentActiveTrackIndex = null;
    private volatile Integer currentTotalActiveTracks = null;
    private volatile List<String> currentPlannedTrackNames = Collections.emptyList();
    private volatile Consumer<JobProgressMessage> activeProgressCallback = null;
    private volatile String currentProgressMessage = null;
    private volatile Integer currentProgressCurrent = null;
    private volatile Integer currentProgressTotal = null;
    private final Deque<BossJobService.RunHistoryItem> recentRuns = new ArrayDeque<>();

    public boolean isInRiskCooldown() {
        return platformRiskCooldown.isActive(SCORING_PLATFORM, Instant.now());
    }

    @Override
    public void executeDelivery(Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(null, null, progressCallback);
    }

    public void executeDelivery(Boolean requestedAutoDeliver, Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(requestedAutoDeliver, null, progressCallback);
    }

    public void executeDelivery(Boolean requestedAutoDeliver, Long requestedTrackId, Consumer<JobProgressMessage> progressCallback) {
        executeWithMode(Job51.ExecutionMode.FULL_DELIVERY, "MANUAL", requestedAutoDeliver,
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null, progressCallback);
    }

    public Job51.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource) {
        return executeMonitorScan(progressCallback, triggerSource, null, (Long) null);
    }

    public Job51.RunSummary executeMonitorScan(
            Consumer<JobProgressMessage> progressCallback,
            String triggerSource,
            Boolean requestedAutoDeliver
    ) {
        return executeMonitorScan(progressCallback, triggerSource, requestedAutoDeliver, (Long) null);
    }

    public Job51.RunSummary executeMonitorScan(
            Consumer<JobProgressMessage> progressCallback,
            String triggerSource,
            Boolean requestedAutoDeliver,
            Long requestedTrackId
    ) {
        return executeMonitorScanForTracks(progressCallback, triggerSource, requestedAutoDeliver,
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null);
    }

    public Job51.RunSummary executeMonitorScanForTracks(
            Consumer<JobProgressMessage> progressCallback,
            String triggerSource,
            Boolean requestedAutoDeliver,
            List<Long> requestedTrackIds
    ) {
        return executeWithMode(
                Job51.ExecutionMode.MONITOR_SCAN,
                triggerSource != null ? triggerSource : "MANUAL",
                requestedAutoDeliver,
                requestedTrackIds,
                progressCallback
        );
    }

    private Job51.RunSummary executeWithMode(
            Job51.ExecutionMode mode,
            String triggerSource,
            Boolean requestedAutoDeliver,
            List<Long> requestedTrackIds,
            Consumer<JobProgressMessage> progressCallback
    ) {
        Consumer<JobProgressMessage> rawCb = progressCallback != null ? progressCallback : pm -> {};
        Consumer<JobProgressMessage> cb = pm -> {
            if (pm != null) {
                currentProgressMessage = pm.getMessage();
                if (pm.getCurrent() != null && pm.getTotal() != null) {
                    currentProgressCurrent = pm.getCurrent();
                    currentProgressTotal = pm.getTotal();
                }
            }
            rawCb.accept(pm);
        };

        if (!taskState.tryStart()) {
            rawCb.accept(JobProgressMessage.warning(PLAYWRIGHT_PLATFORM, "51job 任务已在运行中"));
            return null;
        }
        boolean slotAcquired = false;
        if (monitorCoordinator != null) {
            slotAcquired = monitorCoordinator.tryAcquireBrowserSlot(SCORING_PLATFORM);
            if (!slotAcquired) {
                if (pendingQueueCountService != null) pendingQueueCountService.invalidate(SCORING_PLATFORM);
                taskState.finish();
                String active = monitorCoordinator.getActiveBrowserPlatform();
                rawCb.accept(JobProgressMessage.warning(PLAYWRIGHT_PLATFORM,
                        "另一平台正在使用抓取浏览器（" + active + "），请稍候再试"));
                return null;
            }
        }

        LocalDateTime startedAt = null;
        boolean enteredTaskBody = false;
        try {
            activeProgressCallback = cb;
            runningSince = System.currentTimeMillis();
            currentTaskMode = mode.name();
            currentTriggerSource = triggerSource;
            currentActiveTrackId = null;
            currentActiveTrackName = null;
            currentActiveTrackIndex = null;
            currentTotalActiveTracks = null;
            currentPlannedTrackNames = Collections.emptyList();

            cb.accept(JobProgressMessage.info(PLAYWRIGHT_PLATFORM, "检查浏览器状态..."));
            playwrightManager.ensurePlatformReady(PLAYWRIGHT_PLATFORM);

            Page page = playwrightManager.getJob51Page();
            if (page == null) {
                cb.accept(JobProgressMessage.error(PLAYWRIGHT_PLATFORM, "51job 页面未初始化"));
                return null;
            }
            if (!playwrightManager.isLoggedIn(PLAYWRIGHT_PLATFORM)) {
                cb.accept(JobProgressMessage.error(PLAYWRIGHT_PLATFORM, "请先登录 51job"));
                return null;
            }

            Job51Config baseConfig = configService.getJob51Config();
            boolean isMonitorMode = mode == Job51.ExecutionMode.MONITOR_SCAN;
            boolean effectiveAutoDeliver = Job51.resolveEffectiveAutoDeliver(baseConfig, requestedAutoDeliver);
            String modeLabel = isMonitorMode
                    ? "增量快扫"
                    : (effectiveAutoDeliver ? "深度采集并投递" : "深度建库采集");

            enteredTaskBody = true;
            startedAt = LocalDateTime.now();
            currentStartedAt = startedAt;
            currentProgressCurrent = null;
            currentProgressTotal = null;

            playwrightManager.pause51jobMonitoring();

            var trackSvc = jobTrackServiceProvider != null ? jobTrackServiceProvider.getIfAvailable() : null;
            List<com.zeqi.application.scoring.entity.JobTrackEntity> executionTracks = trackSvc != null
                    ? trackSvc.resolveExecutionTracksForIds(SCORING_PLATFORM, requestedTrackIds)
                    : Collections.emptyList();
            if (trackSvc != null && executionTracks.isEmpty()) {
                cb.accept(JobProgressMessage.warning(PLAYWRIGHT_PLATFORM, "51job 当前未选择参与采集的求职岗位，请先在「平台配置」中勾选至少 1 个求职岗位"));
                return null;
            }
            int dailyDetail = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                    baseConfig.getMonitorDailyDetailLimit(), true);
            int baseScan = isMonitorMode
                    ? com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(baseConfig.getMonitorMaxScan())
                    : com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(baseConfig.getFullMaxScan());
            int rawBaseDetail = isMonitorMode
                    ? com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                            baseConfig.getMonitorDetailClickLimit(), true, dailyDetail)
                    : com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                            baseConfig.getFullDetailClickLimit(), true, dailyDetail);
            int baseDetail = com.zeqi.worker.utils.CollectionLimitPolicy.resolveEffectivePerRunDetailLimit(
                    rawBaseDetail, isInRiskCooldown());
            Map<Long, Integer> scanBudgets = com.zeqi.application.scoring.service.JobTrackService.allocateFairBudgets(executionTracks, baseScan);
            if (!executionTracks.isEmpty()) {
                executionTracks = executionTracks.stream().filter(t -> scanBudgets.get(t.getId()) > 0).toList();
                if (executionTracks.isEmpty()) {
                    cb.accept(JobProgressMessage.warning(PLAYWRIGHT_PLATFORM, "本轮扫描额度为 0，已跳过"));
                    return null;
                }
            }
            Map<Long, Integer> detailBudgets = com.zeqi.application.scoring.service.JobTrackService.allocateFairBudgets(executionTracks, baseDetail);
            boolean multiTrackMode = executionTracks.size() > 1;
            if (!executionTracks.isEmpty()) {
                currentTotalActiveTracks = executionTracks.size();
                currentPlannedTrackNames = executionTracks.stream()
                        .map(com.zeqi.application.scoring.entity.JobTrackEntity::getName)
                        .toList();
                currentActiveTrackId = executionTracks.get(0).getId();
                currentActiveTrackName = executionTracks.get(0).getName();
                currentActiveTrackIndex = 1;
            }
            String trackHeading = multiTrackMode
                    ? "（" + executionTracks.size() + " 个求职岗位串行轮转）"
                    : (executionTracks.size() == 1 ? "（岗位：" + executionTracks.get(0).getName() + "）" : "");
            cb.accept(JobProgressMessage.info(PLAYWRIGHT_PLATFORM, "开始" + modeLabel + trackHeading + "..."));

            Job51.RunSummary summary;
            Map<Long, List<Long>> trackNewJobs = new LinkedHashMap<>();
            List<com.zeqi.application.scoring.entity.JobTrackEntity> executedTracks = new ArrayList<>();

            if (executionTracks.isEmpty()) {
                Job51.ProgressCallback job51Callback = (message, current, total) -> {
                    if (current != null && total != null) {
                        cb.accept(JobProgressMessage.progress(PLAYWRIGHT_PLATFORM, message, current, total));
                    } else {
                        cb.accept(JobProgressMessage.info(PLAYWRIGHT_PLATFORM, message));
                    }
                };
                if (isMonitorMode) {
                    baseConfig.setMonitorDetailClickLimit(baseDetail);
                } else {
                    baseConfig.setFullDetailClickLimit(baseDetail);
                }
                var expectSvc = expectationServiceProvider != null ? expectationServiceProvider.getIfAvailable() : null;
                Job51 job51 = job51Provider.getObject();
                job51.setPage(page);
                job51.setConfig(baseConfig);
                if (expectSvc != null && Boolean.TRUE.equals(baseConfig.getEnableExpectFeed())) {
                    job51.setActiveExpectations(expectSvc.listActiveBindingsForExecution(SCORING_PLATFORM, null));
                }
                job51.setProgressCallback(job51Callback);
                job51.setShouldStopCallback(this::shouldStop);
                job51.prepare();
                summary = playwrightManager.callTrackingLoginExpiry(PLAYWRIGHT_PLATFORM,
                    () -> job51.execute(mode, requestedAutoDeliver), Job51.RunSummary::hitLoginExpired);
            } else {
                int scanned = 0, newJobs = 0, qualified = 0, delivered = 0, listRef = 0, detailClk = 0, changes = 0, failedKw = 0;
                boolean hitRisk = false, hitLoginExpired = false, hitLimit = false, stopped = false, anyRes = false;
                String lastErr = null;
                List<Long> allNewIds = new ArrayList<>();

                for (int idx = 0; idx < executionTracks.size(); idx++) {
                    if (shouldStop()) { stopped = true; break; }
                    var track = executionTracks.get(idx);
                    var trackProfile = trackSvc.getProfileForTrack(track.getId());
                    Job51Config runtimeConfig = trackSvc.buildRuntimeJob51Config(baseConfig, track, trackProfile);
                    if (isMonitorMode) {
                        runtimeConfig.setMonitorMaxScan(scanBudgets.get(track.getId()));
                        runtimeConfig.setMonitorDetailClickLimit(detailBudgets.get(track.getId()));
                    } else {
                        runtimeConfig.setFullMaxScan(scanBudgets.get(track.getId()));
                        runtimeConfig.setFullDetailClickLimit(detailBudgets.get(track.getId()));
                    }
                    currentActiveTrackId = track.getId();
                    currentActiveTrackName = track.getName();
                    currentActiveTrackIndex = idx + 1;
                    if (monitorCoordinator != null) monitorCoordinator.setActiveTrack(SCORING_PLATFORM, track.getId(), track.getName());
                    String prefix = multiTrackMode ? "[" + track.getName() + "] " : "";
                    if (multiTrackMode) {
                        cb.accept(JobProgressMessage.info(PLAYWRIGHT_PLATFORM, String.format("轮转至第 %d/%d 个求职岗位「%s」...",
                                idx + 1, executionTracks.size(), track.getName())));
                    }
                    Job51.ProgressCallback job51Callback = (message, current, total) -> {
                        String msg = prefix + (message != null ? message : "");
                        if (current != null && total != null) cb.accept(JobProgressMessage.progress(PLAYWRIGHT_PLATFORM, msg, current, total));
                        else cb.accept(JobProgressMessage.info(PLAYWRIGHT_PLATFORM, msg));
                    };
                    var expectSvc = expectationServiceProvider != null ? expectationServiceProvider.getIfAvailable() : null;
                    Job51 job51 = job51Provider.getObject();
                    job51.setPage(page);
                    job51.setConfig(runtimeConfig);
                    job51.setActiveTrackId(track.getId());
                    job51.setActiveTrackName(track.getName());
                    if (expectSvc != null && Boolean.TRUE.equals(runtimeConfig.getEnableExpectFeed())) {
                        job51.setActiveExpectations(expectSvc.listActiveBindingsForExecution(SCORING_PLATFORM, track.getId()));
                    }
                    job51.setProgressCallback(job51Callback);
                    job51.setShouldStopCallback(this::shouldStop);
                    job51.prepare();

                    Job51.RunSummary sub = playwrightManager.callTrackingLoginExpiry(PLAYWRIGHT_PLATFORM,
                            () -> job51.execute(mode, requestedAutoDeliver), Job51.RunSummary::hitLoginExpired);
                    executedTracks.add(track);
                    try { trackSvc.markTrackRunCompleted(track.getId()); } catch (Exception ignore) {}
                    if (sub != null) {
                        anyRes = true;
                        scanned += sub.scannedCount();
                        newJobs += sub.newJobCount();
                        qualified += sub.qualifiedNewJobCount();
                        delivered += sub.deliveredCount();
                        listRef += sub.listRefreshedCount();
                        detailClk += sub.detailClickedCount();
                        changes += sub.changeDetectedCount();
                        failedKw += sub.failedKeywordCount();
                        if (sub.lastError() != null && !sub.lastError().isBlank()) lastErr = sub.lastError();
                        hitRisk |= sub.hitSecurityVerify();
                        hitLoginExpired |= sub.hitLoginExpired();
                        hitLimit |= sub.hitDailyLimit();
                        stopped |= sub.stoppedByUser();
                        if (sub.newJobIds() != null && !sub.newJobIds().isEmpty()) {
                            allNewIds.addAll(sub.newJobIds());
                            trackNewJobs.put(track.getId(), new ArrayList<>(sub.newJobIds()));
                        }
                        if (sub.hitSecurityVerify() || sub.hitLoginExpired() || sub.stoppedByUser()) break;
                    }
                    if (idx + 1 < executionTracks.size() && !shouldStop()) {
                        try { Thread.sleep(2500L); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    }
                }
                summary = anyRes ? new Job51.RunSummary(scanned, newJobs, qualified, delivered, listRef, detailClk, changes, hitRisk, hitLimit, stopped, allNewIds, failedKw, lastErr, Map.copyOf(trackNewJobs), hitLoginExpired) : null;
            }
            if (summary != null && summary.hitSecurityVerify()) {
                platformRiskCooldown.recordPause(SCORING_PLATFORM, Instant.now());
            } else if (summary != null && !summary.hitLoginExpired()) {
                playwrightManager.trySyncRotatedCookies(PLAYWRIGHT_PLATFORM, "scan completed");
            }

            if (summary != null && (summary.newJobCount() > 0 || summary.listRefreshedCount() > 0)) {
                rescoreJob51JobsQuietly(trackSvc, executedTracks);
            }
            if (summary != null && summary.newJobCount() > 0 && notificationRhythmServiceProvider != null) {
                var rhythmSvc = notificationRhythmServiceProvider.getIfAvailable();
                if (rhythmSvc != null) {
                    rhythmSvc.onPlatformScanCompletedAsync(SCORING_PLATFORM, summary.newJobIdsByTrack(), summary.newJobIds());
                }
            }
            if (summary != null && summary.deliveredCount() > 0) {
                syncDeliveredTrackerQuietly();
            }

            LocalDateTime finishedAt = LocalDateTime.now();
            long durationSec = Math.max(0L, Duration.between(startedAt, finishedAt).getSeconds());

            if (summary != null) {
                String runStatus;
                String doneText;
                String trackScopeLabel = executedTracks.isEmpty()
                        ? ""
                        : executedTracks.stream()
                                .map(com.zeqi.application.scoring.entity.JobTrackEntity::getName)
                                .collect(java.util.stream.Collectors.joining(" / "));
                String trackParen = trackScopeLabel.isEmpty() ? "" : "（岗位：" + trackScopeLabel + "）";
                if (summary.hitLoginExpired() && !summary.hitSecurityVerify()) {
                    runStatus = "LOGIN_EXPIRED";
                    doneText = String.format("%s中止%s：51job 登录态已失效，请重新登录后重试（已扫 %d，新岗 %d，投递 %d）",
                            modeLabel, trackParen, summary.scannedCount(), summary.newJobCount(), summary.deliveredCount());
                } else if (summary.hitSecurityVerify()) {
                    runStatus = "RISK_PAUSED";
                    doneText = String.format("%s遇访问验证暂停%s：已扫 %d，新岗 %d，投递 %d",
                            modeLabel, trackParen, summary.scannedCount(), summary.newJobCount(), summary.deliveredCount());
                    cb.accept(JobProgressMessage.warning(PLAYWRIGHT_PLATFORM, doneText));
                } else if (summary.stoppedByUser() || shouldStop()) {
                    runStatus = "STOPPED";
                    String stopMeta = trackScopeLabel.isEmpty() ? modeLabel : ("岗位：" + trackScopeLabel + " · " + modeLabel);
                    doneText = String.format("任务已手动停止（%s）：已扫 %d，新岗 %d，投递 %d",
                            stopMeta, summary.scannedCount(), summary.newJobCount(), summary.deliveredCount());
                    cb.accept(JobProgressMessage.info(PLAYWRIGHT_PLATFORM, doneText));
                } else if (summary.failedKeywordCount() > 0 && summary.scannedCount() == 0) {
                    runStatus = "FAILED";
                    doneText = String.format("%s失败%s：%s",
                            modeLabel,
                            trackParen,
                            summary.lastError() != null && !summary.lastError().isBlank()
                                    ? summary.lastError()
                                    : "搜索页面加载超时或异常");
                    cb.accept(JobProgressMessage.error(PLAYWRIGHT_PLATFORM, doneText));
                } else if (summary.failedKeywordCount() > 0) {
                    runStatus = "FAILED";
                    doneText = String.format("%s部分失败%s（%d 个关键词异常）：扫描 %d 条（新发现 %d），投递 %d 条；%s",
                            modeLabel,
                            trackParen,
                            summary.failedKeywordCount(),
                            summary.scannedCount(),
                            summary.newJobCount(),
                            summary.deliveredCount(),
                            summary.lastError() != null ? summary.lastError() : "");
                    cb.accept(JobProgressMessage.warning(PLAYWRIGHT_PLATFORM, doneText));
                } else {
                    runStatus = "COMPLETED";
                    doneText = String.format("%s完成%s：扫描 %d 条（新发现 %d，刷新 %d，详情 %d），投递 %d 条%s",
                            modeLabel,
                            trackParen,
                            summary.scannedCount(),
                            summary.newJobCount(),
                            summary.listRefreshedCount(),
                            summary.detailClickedCount(),
                            summary.deliveredCount(),
                            summary.hitDailyLimit() ? "（已达今日上限）" : "");
                    cb.accept(JobProgressMessage.success(PLAYWRIGHT_PLATFORM, doneText));
                }
                recordRunHistory(new BossJobService.RunHistoryItem(
                        mode.name(),
                        triggerSource,
                        runStatus,
                        startedAt.format(DT_FMT),
                        finishedAt.format(DT_FMT),
                        durationSec,
                        summary.scannedCount(),
                        summary.newJobCount(),
                        summary.qualifiedNewJobCount(),
                        summary.deliveredCount(),
                        doneText
                ));
                if ("LOGIN_EXPIRED".equals(runStatus)) {
                    cb.accept(JobProgressMessage.loginExpired(PLAYWRIGHT_PLATFORM, doneText));
                }
            } else {
                recordRunHistory(new BossJobService.RunHistoryItem(
                        mode.name(),
                        triggerSource,
                        "FAILED",
                        startedAt.format(DT_FMT),
                        finishedAt.format(DT_FMT),
                        durationSec,
                        0, 0, 0, 0,
                        modeLabel + "未返回结果"
                ));
            }
            return summary;
        } catch (Exception e) {
            log.error("51job 任务执行失败 (mode={})", mode, e);
            String errMsg = com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "51job 任务执行失败");
            cb.accept(JobProgressMessage.error(PLAYWRIGHT_PLATFORM, errMsg));
            if (enteredTaskBody && startedAt != null) {
                LocalDateTime finishedAt = LocalDateTime.now();
                recordRunHistory(new BossJobService.RunHistoryItem(
                        mode.name(),
                        triggerSource,
                        "FAILED",
                        startedAt.format(DT_FMT),
                        finishedAt.format(DT_FMT),
                        Math.max(0L, Duration.between(startedAt, finishedAt).getSeconds()),
                        0, 0, 0, 0,
                        errMsg
                ));
            }
            return null;
        } finally {
            activeProgressCallback = null;
            runningSince = 0L;
            currentStartedAt = null;
            currentTaskMode = "IDLE";
            currentTriggerSource = "MANUAL";
            currentActiveTrackId = null;
            currentActiveTrackName = null;
            currentActiveTrackIndex = null;
            currentTotalActiveTracks = null;
            currentPlannedTrackNames = Collections.emptyList();
            currentProgressCurrent = null;
            currentProgressTotal = null;
            if (monitorCoordinator != null) {
                monitorCoordinator.setActiveTrack(SCORING_PLATFORM, null, null);
            }
            try {
                playwrightManager.resume51jobMonitoring();
            } catch (Exception ignored) {}
            if (slotAcquired && monitorCoordinator != null) {
                monitorCoordinator.releaseBrowserSlot(SCORING_PLATFORM);
            }
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(SCORING_PLATFORM);
            taskState.finish();
        }
    }

    /**
     * 对指定已入库 51job 岗位执行单条申请并同步投后漏斗。
     */
    public Map<String, Object> deliverSingleJob(Long jobId) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (jobId == null) {
            result.put("success", false);
            result.put("message", "缺少岗位 ID");
            return result;
        }
        Job51Entity entity = job51Service.getJob51ById(jobId);
        if (entity == null) {
            result.put("success", false);
            result.put("message", "未找到 51job 岗位记录（ID=" + jobId + "）");
            return result;
        }
        if (!taskState.tryStart()) {
            result.put("success", false);
            result.put("message", "51job 任务正在运行中，请稍候或先停止当前任务");
            return result;
        }
        boolean slotAcquired = false;
        if (monitorCoordinator != null) {
            slotAcquired = monitorCoordinator.tryAcquireBrowserSlot(SCORING_PLATFORM);
            if (!slotAcquired) {
                if (pendingQueueCountService != null) pendingQueueCountService.invalidate(SCORING_PLATFORM);
                taskState.finish();
                result.put("success", false);
                result.put("message", "另一平台正在使用抓取浏览器（" + monitorCoordinator.getActiveBrowserPlatform() + "），请稍候再试");
                return result;
            }
        }

        try {
            runningSince = System.currentTimeMillis();
            currentTaskMode = "SINGLE_DELIVER";

            playwrightManager.ensurePlatformReady(PLAYWRIGHT_PLATFORM);
            Page page = playwrightManager.getJob51Page();
            if (page == null) {
                result.put("success", false);
                result.put("message", "51job 页面未初始化");
                return result;
            }
            if (!playwrightManager.isLoggedIn(PLAYWRIGHT_PLATFORM)) {
                result.put("success", false);
                result.put("message", "请先登录 51job 后再申请职位");
                result.put("loginExpired", true);
                return result;
            }

            playwrightManager.pause51jobMonitoring();

            Job51 job51 = job51Provider.getObject();
            job51.setPage(page);
            job51.setConfig(configService.getJob51Config());
            job51.setShouldStopCallback(this::shouldStop);
            job51.prepare();

            Job51.SingleDeliverResult deliverRes = playwrightManager.callTrackingLoginExpiry(PLAYWRIGHT_PLATFORM,
                    () -> job51.deliverSingleJob(entity), delivery -> delivery.block().loginExpired());

            boolean ok = deliverRes != null && deliverRes.success();
            if (ok && applicationTrackerServiceProvider != null) {
                try {
                    ApplicationTrackerService trackerSvc = applicationTrackerServiceProvider.getIfAvailable();
                    if (trackerSvc != null) {
                        Job51Entity refreshed = job51Service.getJob51ById(jobId);
                        var canonical = Job51PlatformJobAdapter.toCanonical(refreshed != null ? refreshed : entity);
                        if (canonical != null) {
                            trackerSvc.ensureAppliedForJob(SCORING_PLATFORM, canonical.toScoringView());
                        }
                    }
                } catch (Exception ex) {
                    log.debug("51job 单岗投递同步投后漏斗失败: {}", ex.getMessage());
                }
            }

            result.put("success", ok);
            boolean loginExpired = deliverRes != null && deliverRes.block().loginExpired();
            result.put("loginExpired", loginExpired);
            result.put("riskPaused", deliverRes != null && deliverRes.block().riskPaused());
            result.put("unconfirmed", deliverRes != null && "待核对".equals(deliverRes.deliveryStatus()));
            result.put("deliveryStatus", deliverRes != null ? deliverRes.deliveryStatus() : "投递失败");
            result.put("message", deliverRes != null ? deliverRes.message() : "投递未返回结果");
            return result;
        } catch (Exception e) {
            log.error("51job 单岗申请异常 (jobId={})", jobId, e);
            result.put("success", false);
            result.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "51job 申请失败"));
            return result;
        } finally {
            runningSince = 0L;
            currentTaskMode = "IDLE";
            try {
                playwrightManager.resume51jobMonitoring();
            } catch (Exception ignored) {}
            if (slotAcquired && monitorCoordinator != null) {
                monitorCoordinator.releaseBrowserSlot(SCORING_PLATFORM);
            }
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(SCORING_PLATFORM);
            taskState.finish();
        }
    }

    private void rescoreJob51JobsQuietly(
            com.zeqi.application.scoring.service.JobTrackService trackSvc,
            List<com.zeqi.application.scoring.entity.JobTrackEntity> executedTracks
    ) {
        if (preScreenScoringServiceProvider == null) return;
        try {
            PreScreenScoringService scoringSvc = preScreenScoringServiceProvider.getIfAvailable();
            if (scoringSvc == null) return;
            if (trackSvc != null && executedTracks != null && !executedTracks.isEmpty()) {
                int totalUpdated = 0;
                for (var tr : executedTracks) {
                    var trProfile = trackSvc.getProfileForTrack(tr.getId());
                    if (trProfile != null) totalUpdated += scoringSvc.rescoreAllJobs(SCORING_PLATFORM, trProfile, tr.getId());
                }
                log.info("51job 采集后自动完成 {} 个求职岗位 10 维规则预筛重算：更新 {} 条", executedTracks.size(), totalUpdated);
                return;
            }
            PreferenceProfileService profileSvc = preferenceProfileServiceProvider != null ? preferenceProfileServiceProvider.getIfAvailable() : null;
            if (profileSvc != null) {
                var profile = profileSvc.getOrCreateActiveProfile();
                int updated = scoringSvc.rescoreAllJobs(SCORING_PLATFORM, profile);
                log.info("51job 采集后自动完成 10 维规则预筛重算：更新 {} 条", updated);
            }
        } catch (Exception e) {
            log.debug("51job 采集后触发预筛重算异常: {}", e.getMessage());
        }
    }

    public Long getCurrentActiveTrackId() { return currentActiveTrackId; }
    public String getCurrentActiveTrackName() { return currentActiveTrackName; }
    public Integer getCurrentActiveTrackIndex() { return currentActiveTrackIndex; }
    public Integer getCurrentTotalActiveTracks() { return currentTotalActiveTracks; }
    public List<String> getCurrentPlannedTrackNames() { return currentPlannedTrackNames; }
    public boolean isStopping() { return taskState.isStopping(); }

    private void syncDeliveredTrackerQuietly() {
        if (applicationTrackerServiceProvider == null) return;
        try {
            ApplicationTrackerService trackerSvc = applicationTrackerServiceProvider.getIfAvailable();
            if (trackerSvc != null) {
                int created = trackerSvc.syncDeliveredJobsToTracker(SCORING_PLATFORM);
                if (created > 0) {
                    log.info("51job 批量投递完成，即时补录 {} 条投后跟进记录", created);
                }
            }
        } catch (Exception e) {
            log.debug("51job 批量投递后同步跟进漏斗异常: {}", e.getMessage());
        }
    }

    private synchronized void recordRunHistory(BossJobService.RunHistoryItem item) {
        if (item == null) return;
        recentRuns.addFirst(item);
        while (recentRuns.size() > MAX_RECENT_RUNS) {
            recentRuns.removeLast();
        }
    }

    public synchronized BossJobService.RunHistoryItem getLastRun() {
        return recentRuns.peekFirst();
    }

    public synchronized List<BossJobService.RunHistoryItem> getRecentRuns() {
        return new ArrayList<>(recentRuns);
    }

    @Override
    public void stopDelivery() {
        if (taskState.requestStop()) {
            log.info("收到停止 51job 任务的请求");
            currentProgressMessage = "收到停止指令，正在安全中止当前扫描...";
            Consumer<JobProgressMessage> cb = activeProgressCallback;
            if (cb != null) {
                try {
                    cb.accept(JobProgressMessage.warning(PLAYWRIGHT_PLATFORM, "收到停止指令，正在安全中止当前扫描..."));
                } catch (Exception ignored) {}
            }
        }
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", PLAYWRIGHT_PLATFORM);
        status.put("isRunning", taskState.isRunning());
        status.put("stopping", taskState.isStopping());
        status.put("isLoggedIn", playwrightManager.isLoggedIn(PLAYWRIGHT_PLATFORM));
        status.put("currentTaskMode", currentTaskMode);
        status.put("activeTrackId", currentActiveTrackId);
        status.put("activeTrackName", currentActiveTrackName);
        status.put("activeTrackIndex", currentActiveTrackIndex);
        status.put("totalActiveTracks", currentTotalActiveTracks);
        status.put("plannedTrackNames", currentPlannedTrackNames);
        status.put("runningSeconds", runningForMillis() / 1000L);
        return status;
    }

    @Override
    public String getPlatformName() {
        return PLAYWRIGHT_PLATFORM;
    }

    @Override
    public boolean isRunning() {
        return taskState.isRunning();
    }

    public boolean shouldStop() {
        return taskState.isStopping();
    }

    public long runningForMillis() {
        if (!taskState.isRunning() || runningSince <= 0L) return 0L;
        return Math.max(0L, System.currentTimeMillis() - runningSince);
    }

    public String getCurrentTaskMode() {
        return currentTaskMode;
    }

    public String getCurrentTriggerSource() {
        return currentTriggerSource;
    }

    public String getCurrentStartedAtFormatted() {
        return currentStartedAt != null ? currentStartedAt.format(DT_FMT) : null;
    }

    public String getCurrentProgressMessage() {
        return currentProgressMessage;
    }

    public Integer getCurrentProgressCurrent() {
        return currentProgressCurrent;
    }

    public Integer getCurrentProgressTotal() {
        return currentProgressTotal;
    }
}
