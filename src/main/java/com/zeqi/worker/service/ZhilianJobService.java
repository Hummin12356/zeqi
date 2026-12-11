package com.zeqi.worker.service;

import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.zhilian.ZhiLian;
import com.zeqi.worker.zhilian.ZhilianConfig;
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
 * 智联招聘任务服务（Phase 5-B1 加固版）：
 * 原子化任务/浏览器槽位互斥、显式采集模式保护、扫描后自动预筛重算与批量投递即时漏斗同步。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ZhilianJobService implements JobPlatformService {
    private static final String PLATFORM = ScoringModels.PLATFORM_ZHILIAN;
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_RECENT_RUNS = 10;

    private final PlaywrightManager playwrightManager;
    private final ObjectProvider<ZhiLian> zhilianProvider;
    private final ConfigService configService;
    private final ZhilianService zhilianService;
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
        return platformRiskCooldown.isActive(PLATFORM, Instant.now());
    }

    @Override
    public void executeDelivery(Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(null, null, progressCallback);
    }

    public void executeDelivery(Boolean requestedAutoDeliver, Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(requestedAutoDeliver, null, progressCallback);
    }

    public void executeDelivery(Boolean requestedAutoDeliver, Long requestedTrackId, Consumer<JobProgressMessage> progressCallback) {
        executeWithMode(ZhiLian.ExecutionMode.FULL_DELIVERY, "MANUAL", requestedAutoDeliver,
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null, progressCallback);
    }

    public ZhiLian.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource) {
        return executeMonitorScan(progressCallback, triggerSource, null, (Long) null);
    }

    public ZhiLian.RunSummary executeMonitorScan(
            Consumer<JobProgressMessage> progressCallback,
            String triggerSource,
            Boolean requestedAutoDeliver
    ) {
        return executeMonitorScan(progressCallback, triggerSource, requestedAutoDeliver, (Long) null);
    }

    public ZhiLian.RunSummary executeMonitorScan(
            Consumer<JobProgressMessage> progressCallback,
            String triggerSource,
            Boolean requestedAutoDeliver,
            Long requestedTrackId
    ) {
        return executeMonitorScanForTracks(progressCallback, triggerSource, requestedAutoDeliver,
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null);
    }

    public ZhiLian.RunSummary executeMonitorScanForTracks(
            Consumer<JobProgressMessage> progressCallback,
            String triggerSource,
            Boolean requestedAutoDeliver,
            List<Long> requestedTrackIds
    ) {
        return executeWithMode(
                ZhiLian.ExecutionMode.MONITOR_SCAN,
                triggerSource != null ? triggerSource : "MANUAL",
                requestedAutoDeliver,
                requestedTrackIds,
                progressCallback
        );
    }

    private ZhiLian.RunSummary executeWithMode(
            ZhiLian.ExecutionMode mode,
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

        // 原子化同时锁定本平台运行态与全局浏览器槽位，杜绝同平台/跨平台并发双占
        if (!taskState.tryStart()) {
            rawCb.accept(JobProgressMessage.warning(PLATFORM, "智联任务已在运行中"));
            return null;
        }
        boolean slotAcquired = false;
        if (monitorCoordinator != null) {
            slotAcquired = monitorCoordinator.tryAcquireBrowserSlot(PLATFORM);
            if (!slotAcquired) {
                if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
                taskState.finish();
                String active = monitorCoordinator.getActiveBrowserPlatform();
                rawCb.accept(JobProgressMessage.warning(PLATFORM,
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

            cb.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            playwrightManager.ensurePlatformReady(PLATFORM);

            Page page = playwrightManager.getZhilianPage();
            if (page == null) {
                cb.accept(JobProgressMessage.error(PLATFORM, "智联招聘页面未初始化"));
                return null;
            }

            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                cb.accept(JobProgressMessage.error(PLATFORM, "请先登录智联招聘"));
                return null;
            }

            ZhilianConfig baseConfig = configService.getZhilianConfig();
            boolean isMonitorMode = mode == ZhiLian.ExecutionMode.MONITOR_SCAN;
            boolean effectiveAutoDeliver = ZhiLian.resolveEffectiveAutoDeliver(baseConfig, requestedAutoDeliver);
            String modeLabel = isMonitorMode
                    ? "增量快扫"
                    : (effectiveAutoDeliver ? "深度采集并投递" : "深度建库采集");

            enteredTaskBody = true;
            startedAt = LocalDateTime.now();
            currentStartedAt = startedAt;
            currentProgressCurrent = null;
            currentProgressTotal = null;

            playwrightManager.pauseZhilianMonitoring();

            var trackSvc = jobTrackServiceProvider != null ? jobTrackServiceProvider.getIfAvailable() : null;
            List<com.zeqi.application.scoring.entity.JobTrackEntity> executionTracks = trackSvc != null
                    ? trackSvc.resolveExecutionTracksForIds(PLATFORM, requestedTrackIds)
                    : Collections.emptyList();
            if (trackSvc != null && executionTracks.isEmpty()) {
                cb.accept(JobProgressMessage.warning(PLATFORM, "智联招聘当前未选择参与采集的求职岗位，请先在「平台配置」中勾选至少 1 个求职岗位"));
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
                    cb.accept(JobProgressMessage.warning(PLATFORM, "本轮扫描额度为 0，已跳过"));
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
            cb.accept(JobProgressMessage.info(PLATFORM, "开始" + modeLabel + trackHeading + "..."));

            ZhiLian.RunSummary summary;
            Map<Long, List<Long>> trackNewJobs = new LinkedHashMap<>();
            List<com.zeqi.application.scoring.entity.JobTrackEntity> executedTracks = new ArrayList<>();

            if (executionTracks.isEmpty()) {
                ZhiLian.ProgressCallback zhilianCallback = (message, current, total) -> {
                    if (current != null && total != null) {
                        cb.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                    } else {
                        cb.accept(JobProgressMessage.info(PLATFORM, message));
                    }
                };
                if (isMonitorMode) {
                    baseConfig.setMonitorDetailClickLimit(baseDetail);
                } else {
                    baseConfig.setFullDetailClickLimit(baseDetail);
                }
                var expectSvc = expectationServiceProvider != null ? expectationServiceProvider.getIfAvailable() : null;
                ZhiLian zhilian = zhilianProvider.getObject();
                zhilian.setPage(page);
                zhilian.setConfig(baseConfig);
                if (expectSvc != null && Boolean.TRUE.equals(baseConfig.getEnableExpectFeed())) {
                    zhilian.setActiveExpectations(expectSvc.listActiveBindingsForExecution(PLATFORM, null));
                }
                zhilian.setProgressCallback(zhilianCallback);
                zhilian.setShouldStopCallback(this::shouldStop);
                zhilian.prepare();
                summary = playwrightManager.callTrackingLoginExpiry(PLATFORM,
                    () -> zhilian.execute(mode, requestedAutoDeliver), ZhiLian.RunSummary::hitLoginExpired);
            } else {
                int scanned = 0, newJobs = 0, qualified = 0, delivered = 0, listRef = 0, detailClk = 0, changes = 0;
                boolean hitRisk = false, hitLoginExpired = false, hitLimit = false, stopped = false, anyRes = false;
                List<Long> allNewIds = new ArrayList<>();

                for (int idx = 0; idx < executionTracks.size(); idx++) {
                    if (shouldStop()) { stopped = true; break; }
                    var track = executionTracks.get(idx);
                    var trackProfile = trackSvc.getProfileForTrack(track.getId());
                    ZhilianConfig runtimeConfig = trackSvc.buildRuntimeZhilianConfig(baseConfig, track, trackProfile);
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
                    if (monitorCoordinator != null) monitorCoordinator.setActiveTrack(PLATFORM, track.getId(), track.getName());
                    String prefix = multiTrackMode ? "[" + track.getName() + "] " : "";
                    if (multiTrackMode) {
                        cb.accept(JobProgressMessage.info(PLATFORM, String.format("轮转至第 %d/%d 个求职岗位「%s」...",
                                idx + 1, executionTracks.size(), track.getName())));
                    }
                    ZhiLian.ProgressCallback zhilianCallback = (message, current, total) -> {
                        String msg = prefix + (message != null ? message : "");
                        if (current != null && total != null) cb.accept(JobProgressMessage.progress(PLATFORM, msg, current, total));
                        else cb.accept(JobProgressMessage.info(PLATFORM, msg));
                    };
                    var expectSvc = expectationServiceProvider != null ? expectationServiceProvider.getIfAvailable() : null;
                    ZhiLian zhilian = zhilianProvider.getObject();
                    zhilian.setPage(page);
                    zhilian.setConfig(runtimeConfig);
                    zhilian.setActiveTrackId(track.getId());
                    zhilian.setActiveTrackName(track.getName());
                    if (expectSvc != null && Boolean.TRUE.equals(runtimeConfig.getEnableExpectFeed())) {
                        zhilian.setActiveExpectations(expectSvc.listActiveBindingsForExecution(PLATFORM, track.getId()));
                    }
                    zhilian.setProgressCallback(zhilianCallback);
                    zhilian.setShouldStopCallback(this::shouldStop);
                    zhilian.prepare();

                    ZhiLian.RunSummary sub = playwrightManager.callTrackingLoginExpiry(PLATFORM,
                            () -> zhilian.execute(mode, requestedAutoDeliver), ZhiLian.RunSummary::hitLoginExpired);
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
                summary = anyRes ? new ZhiLian.RunSummary(scanned, newJobs, qualified, delivered, listRef, detailClk, changes, hitRisk, hitLimit, stopped, allNewIds, Map.copyOf(trackNewJobs), hitLoginExpired) : null;
            }
            if (summary != null && summary.hitSecurityVerify()) {
                platformRiskCooldown.recordPause(PLATFORM, Instant.now());
            } else if (summary != null && !summary.hitLoginExpired()) {
                playwrightManager.trySyncRotatedCookies(PLATFORM, "scan completed");
            }

            // 扫描后按执行轨道自动刷新智联 10 维规则预筛评分
            if (summary != null && (summary.newJobCount() > 0 || summary.listRefreshedCount() > 0)) {
                rescoreZhilianJobsQuietly(trackSvc, executedTracks);
            }
            if (summary != null && summary.newJobCount() > 0 && notificationRhythmServiceProvider != null) {
                var rhythmSvc = notificationRhythmServiceProvider.getIfAvailable();
                if (rhythmSvc != null) {
                    rhythmSvc.onPlatformScanCompletedAsync(PLATFORM, summary.newJobIdsByTrack(), summary.newJobIds());
                }
            }
            // 若本轮有真实自动投递，立刻同步入轨投后跟进漏斗（无需重启应用）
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
                    doneText = String.format("%s中止%s：智联招聘登录态已失效，请重新登录后重试（已扫 %d，新岗 %d，投递 %d）",
                            modeLabel, trackParen, summary.scannedCount(), summary.newJobCount(), summary.deliveredCount());
                } else if (summary.hitSecurityVerify()) {
                    runStatus = "RISK_PAUSED";
                    doneText = String.format("%s遇安全验证暂停%s：已扫 %d，新岗 %d，投递 %d",
                            modeLabel, trackParen, summary.scannedCount(), summary.newJobCount(), summary.deliveredCount());
                    cb.accept(JobProgressMessage.warning(PLATFORM, doneText));
                } else if (summary.stoppedByUser() || shouldStop()) {
                    runStatus = "STOPPED";
                    String stopMeta = trackScopeLabel.isEmpty() ? modeLabel : ("岗位：" + trackScopeLabel + " · " + modeLabel);
                    doneText = String.format("任务已手动停止（%s）：已扫 %d，新岗 %d，投递 %d",
                            stopMeta, summary.scannedCount(), summary.newJobCount(), summary.deliveredCount());
                    cb.accept(JobProgressMessage.info(PLATFORM, doneText));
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
                    cb.accept(JobProgressMessage.success(PLATFORM, doneText));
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
                    cb.accept(JobProgressMessage.loginExpired(PLATFORM, doneText));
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
            log.error("智联招聘任务执行失败 (mode={})", mode, e);
            String errMsg = com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "智联招聘任务执行失败");
            cb.accept(JobProgressMessage.error(PLATFORM, errMsg));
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
                monitorCoordinator.setActiveTrack(PLATFORM, null, null);
            }
            try {
                playwrightManager.resumeZhilianMonitoring();
            } catch (Exception ignored) {}
            if (slotAcquired && monitorCoordinator != null) {
                monitorCoordinator.releaseBrowserSlot(PLATFORM);
            }
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
            taskState.finish();
        }
    }

    /**
     * 对指定已入库智联岗位执行单条申请并同步投后漏斗。
     */
    public Map<String, Object> deliverSingleJob(Long jobId) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (jobId == null) {
            result.put("success", false);
            result.put("message", "缺少岗位 ID");
            return result;
        }
        ZhilianJobDataEntity entity = zhilianService.getZhilianJobById(jobId);
        if (entity == null) {
            result.put("success", false);
            result.put("message", "未找到智联岗位记录（ID=" + jobId + "）");
            return result;
        }
        if (!taskState.tryStart()) {
            result.put("success", false);
            result.put("message", "智联任务正在运行中，请稍候或先停止当前任务");
            return result;
        }
        boolean slotAcquired = false;
        if (monitorCoordinator != null) {
            slotAcquired = monitorCoordinator.tryAcquireBrowserSlot(PLATFORM);
            if (!slotAcquired) {
                if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
                taskState.finish();
                result.put("success", false);
                result.put("message", "另一平台正在使用抓取浏览器（" + monitorCoordinator.getActiveBrowserPlatform() + "），请稍候再试");
                return result;
            }
        }

        try {
            runningSince = System.currentTimeMillis();
            currentTaskMode = "SINGLE_DELIVER";

            playwrightManager.ensurePlatformReady(PLATFORM);
            Page page = playwrightManager.getZhilianPage();
            if (page == null) {
                result.put("success", false);
                result.put("message", "智联招聘页面未初始化");
                return result;
            }
            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                result.put("success", false);
                result.put("message", "请先登录智联招聘后再提交申请");
                result.put("loginExpired", true);
                return result;
            }

            playwrightManager.pauseZhilianMonitoring();

            ZhiLian zhilian = zhilianProvider.getObject();
            zhilian.setPage(page);
            zhilian.setConfig(configService.getZhilianConfig());
            zhilian.setShouldStopCallback(this::shouldStop);
            zhilian.prepare();

            ZhiLian.SingleDeliverResult deliverRes = playwrightManager.callTrackingLoginExpiry(PLATFORM,
                    () -> zhilian.deliverSingleJob(entity), delivery -> delivery.block().loginExpired());

            boolean ok = deliverRes != null && deliverRes.success();
            boolean alreadyApplied = ok && deliverRes.alreadyApplied();
            if (ok && applicationTrackerServiceProvider != null) {
                try {
                    ApplicationTrackerService trackerSvc = applicationTrackerServiceProvider.getIfAvailable();
                    if (trackerSvc != null) {
                        ZhilianJobDataEntity refreshed = zhilianService.getZhilianJobById(jobId);
                        ZhilianJobDataEntity current = refreshed != null ? refreshed : entity;
                        var canonical = ZhilianPlatformJobAdapter.toCanonical(current);
                        if (canonical != null) {
                            if (alreadyApplied) {
                                trackerSvc.ensureAppliedForJob(PLATFORM, canonical.toScoringView(), current.getDeliveredAt());
                            } else {
                                trackerSvc.ensureAppliedForJob(PLATFORM, canonical.toScoringView());
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.debug("智联单岗投递同步投后漏斗失败: {}", ex.getMessage());
                }
            }

            result.put("success", ok);
            result.put("alreadyApplied", alreadyApplied);
            boolean loginExpired = deliverRes != null && deliverRes.block().loginExpired();
            result.put("loginExpired", loginExpired);
            result.put("riskPaused", deliverRes != null && deliverRes.block().riskPaused());
            result.put("unconfirmed", deliverRes != null && "待核对".equals(deliverRes.deliveryStatus()));
            result.put("deliveryStatus", deliverRes != null ? deliverRes.deliveryStatus() : "投递失败");
            result.put("message", deliverRes != null ? deliverRes.message() : "投递未返回结果");
            return result;
        } catch (Exception e) {
            log.error("智联单岗申请异常 (jobId={})", jobId, e);
            result.put("success", false);
            result.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "智联申请失败"));
            return result;
        } finally {
            runningSince = 0L;
            currentTaskMode = "IDLE";
            try {
                playwrightManager.resumeZhilianMonitoring();
            } catch (Exception ignored) {}
            if (slotAcquired && monitorCoordinator != null) {
                monitorCoordinator.releaseBrowserSlot(PLATFORM);
            }
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
            taskState.finish();
        }
    }

    private void rescoreZhilianJobsQuietly(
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
                    if (trProfile != null) totalUpdated += scoringSvc.rescoreAllJobs(PLATFORM, trProfile, tr.getId());
                }
                log.info("智联采集后自动完成 {} 个求职岗位 10 维规则预筛重算：更新 {} 条", executedTracks.size(), totalUpdated);
                return;
            }
            PreferenceProfileService profileSvc = preferenceProfileServiceProvider != null ? preferenceProfileServiceProvider.getIfAvailable() : null;
            if (profileSvc != null) {
                var profile = profileSvc.getOrCreateActiveProfile();
                int updated = scoringSvc.rescoreAllJobs(PLATFORM, profile);
                log.info("智联采集后自动完成 10 维规则预筛重算：更新 {} 条", updated);
            }
        } catch (Exception e) {
            log.debug("智联采集后触发预筛重算异常: {}", e.getMessage());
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
                int created = trackerSvc.syncDeliveredJobsToTracker(PLATFORM);
                if (created > 0) {
                    log.info("智联批量投递完成，即时补录 {} 条投后跟进记录", created);
                }
            }
        } catch (Exception e) {
            log.debug("智联批量投递后同步跟进漏斗异常: {}", e.getMessage());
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
            log.info("收到停止智联招聘任务的请求");
            currentProgressMessage = "收到停止指令，正在安全中止当前扫描...";
            Consumer<JobProgressMessage> cb = activeProgressCallback;
            if (cb != null) {
                try {
                    cb.accept(JobProgressMessage.warning(PLATFORM, "收到停止指令，正在安全中止当前扫描..."));
                } catch (Exception ignored) {}
            }
        }
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", PLATFORM);
        status.put("isRunning", taskState.isRunning());
        status.put("stopping", taskState.isStopping());
        status.put("isLoggedIn", playwrightManager.isLoggedIn(PLATFORM));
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
        return PLATFORM;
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
