package com.zeqi.worker.service;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.boss.Boss;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.Bot;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Boss直聘任务服务
 * 管理Boss平台的投递任务、增量监控扫描与单条一键打招呼
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BossJobService implements JobPlatformService {
    static Map<Long, Integer> allocateTrackDetailBudgets(List<JobTrackEntity> tracks, int totalLimit) {
        int minimum = CollectionLimitPolicy.MIN_DETAIL_CLICK_BOSS;
        if (totalLimit < minimum) return JobTrackService.allocateFairBudgets(tracks, totalLimit);

        Map<Long, Integer> allocation = JobTrackService.allocateFairBudgets(tracks, totalLimit / minimum);
        allocation.replaceAll((id, units) -> units * minimum);
        int remainder = totalLimit % minimum;
        if (remainder > 0) {
            for (var entry : allocation.entrySet()) {
                if (entry.getValue() > 0) {
                    entry.setValue(entry.getValue() + remainder);
                    break;
                }
            }
        }
        return allocation;
    }

    private void markTrackRunCompleted(JobTrackService trackService, JobTrackEntity track) {
        try {
            trackService.markTrackRunCompleted(track.getId());
        } catch (Exception e) {
            log.debug("记录 Boss 轨道 {} 的运行时间失败：{}", track.getId(), e.getMessage());
        }
    }

    private static final String PLATFORM = "boss";
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_RECENT_RUNS = 10;

    public record RunHistoryItem(
            String mode,
            String triggerSource,
            String status,
            String startedAt,
            String finishedAt,
            long durationSeconds,
            int scannedCount,
            int newJobCount,
            int qualifiedNewJobCount,
            int deliveredCount,
            String summaryMessage
    ) {}

    private final PlaywrightManager playwrightManager;
    private final ConfigService configService;
    private final BossService bossService;
    private final PlatformRiskCooldown platformRiskCooldown;
    private final ObjectProvider<Boss> bossProvider;
    private final ObjectProvider<PreferenceProfileService> preferenceProfileServiceProvider;
    private final ObjectProvider<PreScreenScoringService> preScreenScoringServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.zeqi.application.scoring.service.PendingQueueCountService pendingQueueCountService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.JobChangeLogService> jobChangeLogServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.mapper.JobEvaluationMapper> jobEvaluationMapperProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.ApplicationTrackerService> applicationTrackerServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.JobTrackService> jobTrackServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.notification.service.NotificationRhythmService> notificationRhythmServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.zeqi.worker.scheduler.PlatformMonitorCoordinator monitorCoordinator;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.PlatformExpectationService> expectationServiceProvider;


    private final PlatformTaskState taskState = new PlatformTaskState();
    // 本次任务的开始时间（毫秒），用于判断任务是不是卡死了
    private volatile long runningSince = 0L;
    private volatile LocalDateTime currentStartedAt = null;
    // 当前运行模式描述
    private volatile String currentTaskMode = "IDLE";
    private volatile String currentTriggerSource = "MANUAL";
    private volatile Long currentActiveTrackId = null;
    private volatile String currentActiveTrackName = null;
    private volatile Integer currentActiveTrackIndex = null;
    private volatile Integer currentTotalActiveTracks = null;
    private volatile List<String> currentPlannedTrackNames = java.util.Collections.emptyList();
    private volatile Consumer<JobProgressMessage> activeProgressCallback = null;
    private volatile String currentProgressMessage = null;
    private volatile Integer currentProgressCurrent = null;
    private volatile Integer currentProgressTotal = null;
    private final Deque<RunHistoryItem> recentRuns = new ArrayDeque<>();

    @Override
    public void executeDelivery(Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(null, progressCallback);
    }

    public void executeDelivery(Long requestedTrackId, Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(requestedTrackId, null, progressCallback);
    }

    public void executeDelivery(Long requestedTrackId, Boolean expectedAutoGreet, Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(requestedTrackId, expectedAutoGreet, false, progressCallback);
    }

    public void executeDelivery(Long requestedTrackId, Boolean expectedAutoGreet, boolean forcePureCollect,
                                Consumer<JobProgressMessage> progressCallback) {
        executeWithMode(Boss.ExecutionMode.FULL_DELIVERY, "MANUAL",
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null,
                expectedAutoGreet, forcePureCollect, progressCallback);
    }

    /**
     * 执行一次增量监控扫描（定时任务或手动“立即扫描”调用）
     */
    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback) {
        return executeMonitorScan(progressCallback, "MANUAL", null);
    }

    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource) {
        return executeMonitorScan(progressCallback, triggerSource, null);
    }

    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource, Long requestedTrackId) {
        return executeMonitorScan(progressCallback, triggerSource, requestedTrackId, null);
    }

    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource,
                                             Long requestedTrackId, Boolean expectedAutoGreet) {
        return executeMonitorScan(progressCallback, triggerSource, requestedTrackId, expectedAutoGreet, false);
    }

    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource,
                                             Long requestedTrackId, Boolean expectedAutoGreet, boolean forcePureCollect) {
        return executeMonitorScanForTracks(progressCallback, triggerSource,
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null,
                expectedAutoGreet, forcePureCollect);
    }

    public Boss.RunSummary executeMonitorScanForTracks(Consumer<JobProgressMessage> progressCallback, String triggerSource,
                                                      List<Long> requestedTrackIds, Boolean expectedAutoGreet, boolean forcePureCollect) {
        return executeWithMode(Boss.ExecutionMode.MONITOR_SCAN, triggerSource != null ? triggerSource : "MANUAL",
                requestedTrackIds, expectedAutoGreet, forcePureCollect, progressCallback);
    }

    public static final String AUTO_GREETING_CHANGED = "自动打招呼开关已变更，请确认当前模式后重试";

    public boolean autoGreetingModeMatches(Boolean expectedAutoGreet) {
        return expectedAutoGreet == null || autoGreetingModeMatches(expectedAutoGreet, configService.getBossConfig());
    }

    private static boolean autoGreetingModeMatches(Boolean expectedAutoGreet, BossConfig config) {
        return expectedAutoGreet == null || expectedAutoGreet.equals(Boolean.TRUE.equals(config.getAutoGreet()));
    }

    private Boss.RunSummary executeWithMode(
            Boss.ExecutionMode mode,
            String triggerSource,
            List<Long> requestedTrackIds,
            Boolean expectedAutoGreet,
            boolean forcePureCollect,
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
            rawCb.accept(JobProgressMessage.warning(PLATFORM, "任务已在运行中"));
            return null;
        }
        if (monitorCoordinator != null && !monitorCoordinator.tryAcquireBrowserSlot(PLATFORM)) {
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
            taskState.finish();
            rawCb.accept(JobProgressMessage.warning(PLATFORM, "另一平台正在使用抓取浏览器，请稍候再试"));
            return null;
        }

        LocalDateTime startedAt = null;
        boolean enteredRunning = false;
        try {
            currentTaskMode = mode.name();
            currentTriggerSource = triggerSource;
            runningSince = System.currentTimeMillis();
            currentStartedAt = LocalDateTime.now();
            activeProgressCallback = cb;
            cb.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            playwrightManager.ensurePlatformReady(PLATFORM);

            Page page = playwrightManager.getBossPage();
            if (page == null) {
                cb.accept(JobProgressMessage.error(PLATFORM, "Boss页面未初始化"));
                return null;
            }

            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                cb.accept(JobProgressMessage.error(PLATFORM, "请先登录Boss直聘"));
                return null;
            }

            if (shouldStop()) return null;
            enteredRunning = true;
            startedAt = currentStartedAt;
            currentActiveTrackId = null;
            currentActiveTrackName = null;
            currentActiveTrackIndex = null;
            currentTotalActiveTracks = null;
            currentPlannedTrackNames = java.util.Collections.emptyList();
            currentProgressCurrent = null;
            currentProgressTotal = null;

            playwrightManager.pauseBossMonitoring();

            BossConfig baseConfig = configService.getBossConfig();
            if (forcePureCollect) {
                baseConfig.setAutoGreet(false);
            } else if (!autoGreetingModeMatches(expectedAutoGreet, baseConfig)) {
                throw new IllegalStateException(AUTO_GREETING_CHANGED);
            }
            cb.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            var trackSvc = jobTrackServiceProvider != null ? jobTrackServiceProvider.getIfAvailable() : null;
            List<com.zeqi.application.scoring.entity.JobTrackEntity> executionTracks = trackSvc != null
                    ? trackSvc.resolveExecutionTracksForIds(PLATFORM, requestedTrackIds)
                    : java.util.Collections.emptyList();
            if (trackSvc != null && executionTracks.isEmpty()) {
                cb.accept(JobProgressMessage.warning(PLATFORM, "Boss直聘当前未选择参与采集的求职岗位，请先在「平台配置」中勾选至少 1 个求职岗位"));
                return null;
            }
            boolean isMonitorMode = mode == Boss.ExecutionMode.MONITOR_SCAN;
            int configuredDailyDetail = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                    baseConfig.getMonitorDailyDetailLimit(), false);
            int configuredMaxScan = isMonitorMode
                    ? com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(baseConfig.getMonitorMaxScan())
                    : com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(baseConfig.getFullMaxScan());
            Map<Long, Integer> scanBudgets = com.zeqi.application.scoring.service.JobTrackService.allocateFairBudgets(executionTracks, configuredMaxScan);
            if (!executionTracks.isEmpty()) {
                executionTracks = executionTracks.stream().filter(t -> scanBudgets.get(t.getId()) > 0).toList();
                if (executionTracks.isEmpty()) {
                    cb.accept(JobProgressMessage.warning(PLATFORM, "本轮扫描额度为 0，已跳过"));
                    return null;
                }
            }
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
                    ? "（共 " + executionTracks.size() + " 个启用求职岗位串行轮转）"
                    : (executionTracks.size() == 1 ? "（岗位：" + executionTracks.get(0).getName() + "）" : "");
            String startMsg = isMonitorMode
                    ? (Boolean.TRUE.equals(baseConfig.getAutoGreet()) ? "开始增量快扫（自动打招呼已开启）" : "开始增量快扫（纯采集推送，不自动打招呼）") + trackHeading + "..."
                    : (Boolean.TRUE.equals(baseConfig.getAutoGreet()) ? "开始深度采集并投递" : "开始深度建库采集（纯采集模式，默认跳过完整老岗）") + trackHeading + "...";
            cb.accept(JobProgressMessage.info(PLATFORM, startMsg));

            int todayDelivered = bossService.countTodayDeliveredJobs();
            boolean inRiskCooldown = isInRiskCooldown();
            int configuredPerRunDetail = isMonitorMode
                    ? com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                            baseConfig.getMonitorDetailClickLimit(), false, configuredDailyDetail)
                    : com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                            baseConfig.getFullDetailClickLimit(), false, configuredDailyDetail);
            int effectivePerRunDetail = resolveEffectivePerRunDetailLimit(configuredPerRunDetail, inRiskCooldown);
            int configuredCooldownHours = com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(
                    baseConfig.getMonitorDetailCooldownHours());
            List<String> rescanGrades = baseConfig.getMonitorRescanGrades() != null
                    ? baseConfig.getMonitorRescanGrades() : List.of("S", "A");

            Boss.RunSummary summary;
            var securityVerifyHitsInRun = new AtomicInteger();
            Map<Long, List<Long>> trackNewJobs = new java.util.LinkedHashMap<>();
            List<com.zeqi.application.scoring.entity.JobTrackEntity> executedTracks = new ArrayList<>();

            var expectSvc = expectationServiceProvider != null ? expectationServiceProvider.getIfAvailable() : null;
            if (executionTracks.isEmpty()) {
                Boss.ProgressCallback bossCallback = (message, current, total) -> {
                    if (current != null && total != null) {
                        cb.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                    } else {
                        cb.accept(JobProgressMessage.info(PLATFORM, message));
                    }
                };
                Boss boss = bossProvider.getObject();
                boss.setPage(page);
                boss.setConfig(baseConfig);
                boss.setExecutionMode(mode);
                boss.setInitialTodayDeliveredCount(todayDelivered);
                boss.setPerRunDetailClickLimit(effectivePerRunDetail);
                boss.setDailyDetailClickLimit(configuredDailyDetail);
                boss.setDetailCooldownHours(configuredCooldownHours);
                boss.setJobChangeLogService(jobChangeLogServiceProvider != null ? jobChangeLogServiceProvider.getIfAvailable() : null);
                boss.setHighGradeJobKeys(loadRescanBossJobKeys(rescanGrades, null));
                if (expectSvc != null && Boolean.TRUE.equals(baseConfig.getEnableExpectFeed())) {
                    boss.setActiveExpectations(expectSvc.listActiveBindingsForExecution(PLATFORM, null));
                }
                boss.setProgressCallback(bossCallback);
                boss.setShouldStopCallback(this::shouldStop);
                boss.prepare();
                summary = playwrightManager.callTrackingLoginExpiry(PLATFORM,
                    () -> boss.executeWithSummary(securityVerifyHitsInRun), Boss.RunSummary::hitLoginExpired);
            } else {
                Map<Long, Integer> detailBudgets = allocateTrackDetailBudgets(executionTracks, effectivePerRunDetail);
                List<JobTrackEntity> tracksWithDetailBudget = new ArrayList<>();
                int totalScanned = 0, totalNew = 0, totalQualified = 0, totalDelivered = 0;
                int totalListRefreshed = 0, totalDetailClicked = 0, totalChanges = 0;
                boolean anyRisk = false, anyLoginExpired = false, anyDailyLimit = false, anyResult = false;
                Boss.DetailBudgetCap detailBudgetCap = Boss.DetailBudgetCap.NONE;
                List<Boss.NewJobDigest> allQualifiedDigests = new ArrayList<>();
                List<Long> allNewIds = new ArrayList<>();
                int runningDelivered = todayDelivered;

                for (int idx = 0; idx < executionTracks.size(); idx++) {
                    if (shouldStop()) break;
                    var track = executionTracks.get(idx);
                    ScoringModels.PreferenceProfileDto trackProfile = trackSvc.getProfileForTrack(track.getId());
                    BossConfig runtimeConfig = trackSvc.buildRuntimeBossConfig(baseConfig, track, trackProfile);
                    int trackDetailLimit = detailBudgets.get(track.getId());
                    int trackScanLimit = scanBudgets.get(track.getId());
                    if (isMonitorMode) {
                        runtimeConfig.setMonitorMaxScan(trackScanLimit);
                        runtimeConfig.setMonitorDetailClickLimit(trackDetailLimit);
                    } else {
                        runtimeConfig.setFullMaxScan(trackScanLimit);
                        runtimeConfig.setFullDetailClickLimit(trackDetailLimit);
                    }
                    currentActiveTrackId = track.getId();
                    currentActiveTrackName = track.getName();
                    currentActiveTrackIndex = idx + 1;
                    if (monitorCoordinator != null) {
                        monitorCoordinator.setActiveTrack(PLATFORM, track.getId(), track.getName());
                    }
                    String prefix = multiTrackMode ? "[" + track.getName() + "] " : "";
                    if (multiTrackMode) {
                        cb.accept(JobProgressMessage.info(PLATFORM, String.format("轮转至第 %d/%d 个求职岗位「%s」（详情配额 %d，扫描配额 %d）...",
                                idx + 1, executionTracks.size(), track.getName(), trackDetailLimit, trackScanLimit)));
                    }

                    Boss.ProgressCallback bossCallback = (message, current, total) -> {
                        String msg = prefix + (message != null ? message : "");
                        if (current != null && total != null) {
                            cb.accept(JobProgressMessage.progress(PLATFORM, msg, current, total));
                        } else {
                            cb.accept(JobProgressMessage.info(PLATFORM, msg));
                        }
                    };

                    Boss boss = bossProvider.getObject();
                    boss.setPage(page);
                    boss.setConfig(runtimeConfig);
                    boss.setExecutionMode(mode);
                    boss.setActiveTrackId(track.getId());
                    boss.setActiveTrackName(track.getName());
                    boss.setInitialTodayDeliveredCount(runningDelivered);
                    boss.setPerRunDetailClickLimit(trackDetailLimit);
                    boss.setDailyDetailClickLimit(configuredDailyDetail);
                    boss.setDetailCooldownHours(configuredCooldownHours);
                    boss.setJobChangeLogService(jobChangeLogServiceProvider != null ? jobChangeLogServiceProvider.getIfAvailable() : null);
                    boss.setHighGradeJobKeys(loadRescanBossJobKeys(rescanGrades, track.getId()));
                    if (expectSvc != null && Boolean.TRUE.equals(runtimeConfig.getEnableExpectFeed())) {
                        boss.setActiveExpectations(expectSvc.listActiveBindingsForExecution(PLATFORM, track.getId()));
                    }
                    boss.setProgressCallback(bossCallback);
                    boss.setShouldStopCallback(this::shouldStop);
                    boss.prepare();

                    Boss.RunSummary sub = playwrightManager.callTrackingLoginExpiry(PLATFORM,
                            () -> boss.executeWithSummary(securityVerifyHitsInRun), Boss.RunSummary::hitLoginExpired);
                    executedTracks.add(track);
                    // 无详情配额的轨道仍执行快扫，下轮优先获得完整的首卡点击预算。
                    if (trackDetailLimit == 0) {
                        markTrackRunCompleted(trackSvc, track);
                    } else {
                        tracksWithDetailBudget.add(track);
                    }

                    if (sub != null) {
                        anyResult = true;
                        totalScanned += sub.scannedCount();
                        totalNew += sub.newJobCount();
                        totalQualified += sub.qualifiedNewJobCount();
                        totalDelivered += sub.deliveredCount();
                        runningDelivered += sub.deliveredCount();
                        totalListRefreshed += sub.listRefreshedCount();
                        totalDetailClicked += sub.detailClickedCount();
                        totalChanges += sub.changeDetectedCount();
                        anyRisk |= sub.hitSecurityVerify();
                        anyLoginExpired |= sub.hitLoginExpired();
                        anyDailyLimit |= sub.hitDailyLimit();
                        detailBudgetCap = detailBudgetCap.merge(sub.detailBudgetCap());
                        if (sub.qualifiedNewJobs() != null) allQualifiedDigests.addAll(sub.qualifiedNewJobs());
                        if (sub.newJobIds() != null && !sub.newJobIds().isEmpty()) {
                            allNewIds.addAll(sub.newJobIds());
                            trackNewJobs.put(track.getId(), new ArrayList<>(sub.newJobIds()));
                        }
                        if (sub.hitLoginExpired() && !sub.hitSecurityVerify()) {
                            cb.accept(JobProgressMessage.warning(PLATFORM, prefix + "Boss 登录态已失效，立即中止后续岗位轮转"));
                            break;
                        }
                        if (sub.hitSecurityVerify()) {
                            cb.accept(JobProgressMessage.warning(PLATFORM, prefix + "触发安全验证，立即中止后续岗位轮转"));
                            break;
                        }
                    }
                    if (idx + 1 < executionTracks.size() && !shouldStop()) {
                        try {
                            Thread.sleep(2500L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                for (JobTrackEntity track : tracksWithDetailBudget) {
                    markTrackRunCompleted(trackSvc, track);
                }
                summary = anyResult ? new Boss.RunSummary(
                        mode, totalScanned, totalNew, totalQualified, totalDelivered,
                        anyRisk, anyDailyLimit, allQualifiedDigests,
                        totalListRefreshed, totalDetailClicked, totalChanges, allNewIds, Map.copyOf(trackNewJobs)
                ).withDetailBudgetCap(detailBudgetCap).withLoginExpired(anyLoginExpired) : null;
            }
            boolean wasStopped = shouldStop();
            if (summary != null && summary.hitSecurityVerify()) {
                platformRiskCooldown.recordPause(PLATFORM, Instant.now());
            } else if (summary != null && !summary.hitLoginExpired()) {
                playwrightManager.trySyncRotatedCookies(PLATFORM, "scan completed");
            }

            if (summary != null && summary.deliveredCount() > 0 && applicationTrackerServiceProvider != null) {
                try {
                    var trackerSvc = applicationTrackerServiceProvider.getIfAvailable();
                    if (trackerSvc != null) trackerSvc.syncDeliveredBossJobsToTracker();
                } catch (Exception trackErr) {
                    log.warn("扫描后同步投后跟进失败: {}", trackErr.getMessage());
                }
            }

            // 扫描完成后按执行过的求职岗位分别刷新本地 10 维规则预筛分（纯本地，0 AI 消耗）
            if (summary != null) {
                cb.accept(JobProgressMessage.info(PLATFORM, "扫描结束，正在按求职岗位刷新本地规则预筛分..."));
                try {
                    PreferenceProfileService prefSvc = preferenceProfileServiceProvider.getIfAvailable();
                    PreScreenScoringService scoreSvc = preScreenScoringServiceProvider.getIfAvailable();
                    if (scoreSvc != null) {
                        if (trackSvc != null && !executedTracks.isEmpty()) {
                            for (var tr : executedTracks) {
                                ScoringModels.PreferenceProfileDto trProfile = trackSvc.getProfileForTrack(tr.getId());
                                if (trProfile != null) {
                                    scoreSvc.rescoreAllJobs(ScoringModels.PLATFORM_BOSS, trProfile, tr.getId());
                                }
                            }
                        } else if (prefSvc != null) {
                            ScoringModels.PreferenceProfileDto profile = prefSvc.getOrCreateActiveProfile();
                            scoreSvc.rescoreAllBossJobs(profile);
                        }
                    }
                } catch (Exception scoreErr) {
                    log.warn("扫描后刷新规则预筛与观测状态失败（不影响扫描结果）: {}", scoreErr.getMessage());
                }
            }

            var rhythmSvc = notificationRhythmServiceProvider != null ? notificationRhythmServiceProvider.getIfAvailable() : null;
            if (summary != null && rhythmSvc != null) {
                rhythmSvc.onPlatformScanCompletedAsync(ScoringModels.PLATFORM_BOSS, summary.newJobIdsByTrack(), summary.newJobIds());
            } else if (summary != null && summary.qualifiedNewJobs() != null && !summary.qualifiedNewJobs().isEmpty()) {
                String notifyTag = executedTracks.size() == 1 ? executedTracks.get(0).getName()
                        : (executedTracks.size() > 1 ? "多岗轮转(" + executedTracks.size() + "岗)" : null);
                pushNewJobsSummary(summary, baseConfig, notifyTag);
            }

            LocalDateTime finishedAt = LocalDateTime.now();
            long durationSec = Math.max(0L, Duration.between(startedAt, finishedAt).getSeconds());
            String modeLabel = mode == Boss.ExecutionMode.MONITOR_SCAN
                    ? "增量快扫"
                    : (Boolean.TRUE.equals(baseConfig.getAutoGreet()) ? "深度采集并投递" : "深度建库采集");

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
                    doneText = String.format("%s中止%s：Boss 直聘登录态已失效，请重新扫码登录后重试（已扫 %d 条，新发现 %d 条）",
                            modeLabel, trackParen, summary.scannedCount(), summary.newJobCount());
                } else if (summary.hitSecurityVerify()) {
                    runStatus = "RISK_PAUSED";
                    doneText = String.format("%s遇安全验证暂停%s：已扫 %d 条，新发现 %d 条",
                            modeLabel, trackParen, summary.scannedCount(), summary.newJobCount());
                    cb.accept(JobProgressMessage.warning(PLATFORM, doneText));
                } else if (wasStopped) {
                    runStatus = "STOPPED";
                    String stopMeta = trackScopeLabel.isEmpty() ? modeLabel : ("岗位：" + trackScopeLabel + " · " + modeLabel);
                    doneText = String.format("任务已手动停止（%s）：已扫 %d 条，新发现 %d 条，打招呼 %d 条",
                            stopMeta, summary.scannedCount(), summary.newJobCount(), summary.deliveredCount());
                    cb.accept(JobProgressMessage.warning(PLATFORM, doneText));
                } else {
                    runStatus = "COMPLETED";
                    String detailStat = summary.listRefreshedCount() > 0
                            ? String.format("（零点击刷新 %d，详情点开 %d%s）",
                                    summary.listRefreshedCount(),
                                    summary.detailClickedCount(),
                                    summary.changeDetectedCount() > 0 ? ("，捕获异动 " + summary.changeDetectedCount() + " 条") : "")
                            : (summary.changeDetectedCount() > 0 ? String.format("（捕获异动 %d 条）", summary.changeDetectedCount()) : "");
                    Boss.DetailBudgetCap cap = summary.detailBudgetCap();
                    String budgetCapNote = cap != Boss.DetailBudgetCap.NONE
                            ? String.format("（已达%s并保存断点，%s）", cap.label(), cap.resumeHint(mode))
                            : "";
                    doneText = String.format(
                            "%s完成%s：扫描 %d 条%s，新发现 %d 条（符合条件 %d 条），自动打招呼 %d 条%s%s",
                            modeLabel,
                            trackParen,
                            summary.scannedCount(),
                            detailStat,
                            summary.newJobCount(),
                            summary.qualifiedNewJobCount(),
                            summary.deliveredCount(),
                            summary.hitDailyLimit() ? "（已达今日上限）" : "",
                            budgetCapNote
                    );
                    cb.accept(JobProgressMessage.success(PLATFORM, doneText));
                }
                recordRunHistory(new RunHistoryItem(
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
                String failMsg = modeLabel + "未返回结果（可能未登录或被跳过）";
                recordRunHistory(new RunHistoryItem(
                        mode.name(),
                        triggerSource,
                        "FAILED",
                        startedAt.format(DT_FMT),
                        finishedAt.format(DT_FMT),
                        durationSec,
                        0, 0, 0, 0,
                        failMsg
                ));
            }
            return summary != null && wasStopped ? summary.asStoppedByUser() : summary;
        } catch (Exception e) {
            log.error("Boss任务执行失败 (mode={})", mode, e);
            String errMsg = com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "Boss 任务执行失败");
            cb.accept(JobProgressMessage.error(PLATFORM, errMsg));
            if (enteredRunning && startedAt != null) {
                LocalDateTime finishedAt = LocalDateTime.now();
                recordRunHistory(new RunHistoryItem(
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
            currentPlannedTrackNames = java.util.Collections.emptyList();
            currentProgressCurrent = null;
            currentProgressTotal = null;
            if (monitorCoordinator != null) {
                monitorCoordinator.setActiveTrack(PLATFORM, null, null);
            }
            try {
                playwrightManager.resumeBossMonitoring();
            } catch (Exception ignored) {}
            releaseRun();
        }
    }

    /**
     * 对列表中指定 ID 的已抓取岗位执行单条一键打招呼
     */
    public Map<String, Object> deliverSingleJob(Long jobId) {
        return deliverSingleJob(jobId, null);
    }

    /**
     * 对列表中指定 ID 的已抓取岗位执行单条一键打招呼（传入非空 customGreeting 时直接发送用户审阅后的定制开场白）
     */
    public Map<String, Object> deliverSingleJob(Long jobId, String customGreeting) {
        return deliverSingleJob(jobId, customGreeting, null, null);
    }

    /**
     * 对列表中指定 ID 的已抓取岗位执行单条一键打招呼，支持单次覆盖附带图片简历、重复沟通与指定简历版本。
     */
    public Map<String, Object> deliverSingleJob(
            Long jobId,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat
    ) {
        return deliverSingleJob(jobId, customGreeting, sendImgResume, allowRepeatChat, null);
    }

    public Map<String, Object> deliverSingleJob(
            Long jobId,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat,
            Long resumeId
    ) {
        return deliverSingleJob(jobId, customGreeting, sendImgResume, allowRepeatChat, resumeId, null);
    }

    public Map<String, Object> deliverSingleJob(
            Long jobId,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat,
            Long resumeId,
            Long trackId
    ) {
        return deliverSingleJob(jobId, customGreeting, sendImgResume, allowRepeatChat, resumeId, trackId, null);
    }

    public Map<String, Object> deliverSingleJob(
            Long jobId,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat,
            Long resumeId,
            Long trackId,
            PreviewSelection expectedResume
    ) {
        Map<String, Object> result = new HashMap<>();
        if (jobId == null) {
            result.put("success", false);
            result.put("message", "缺少岗位 ID");
            return result;
        }
        BossJobDataEntity entity = bossService.getBossJobById(jobId);
        if (entity == null) {
            result.put("success", false);
            result.put("message", "未找到该岗位记录（ID=" + jobId + "）");
            return result;
        }
        if (!taskState.tryStart()) {
            return Map.of("success", false, "message", "当前已有扫描/投递任务在运行中，请稍候或先停止任务");
        }
        if (monitorCoordinator != null && !monitorCoordinator.tryAcquireBrowserSlot(PLATFORM)) {
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
            taskState.finish();
            return Map.of("success", false, "message", "另一平台正在使用抓取浏览器，请稍候再试");
        }
        String sanitizedCustom = (customGreeting != null && !customGreeting.isBlank()) ? customGreeting.trim() : null;
        try {
            runningSince = System.currentTimeMillis();
            currentStartedAt = LocalDateTime.now();
            currentTaskMode = "SINGLE_DELIVER";
            playwrightManager.ensurePlatformReady(PLATFORM);
            Page page = playwrightManager.getBossPage();
            if (page == null) {
                result.put("success", false);
                result.put("message", "Boss页面未初始化");
                return result;
            }
            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                result.put("success", false);
                result.put("message", "请先在浏览器中登录 Boss直聘");
                result.put("loginExpired", true);
                return result;
            }

            if (shouldStop()) return Map.of("success", false, "message", "已停止打招呼");
            playwrightManager.pauseBossMonitoring();

            BossConfig config = configService.getBossConfig();
            Boss boss = bossProvider.getObject();
            boss.setPage(page);
            boss.setConfig(config);
            boss.setShouldStopCallback(this::shouldStop);
            boss.prepare();

            Boss.SingleDeliverResult delivery = playwrightManager.callTrackingLoginExpiry(PLATFORM,
                    () -> boss.deliverSingleJobWithResult(entity, sanitizedCustom, sendImgResume, allowRepeatChat,
                            resumeId, trackId, expectedResume), resultValue -> resultValue.block().loginExpired());
            boolean ok = delivery.success();
            if (ok && applicationTrackerServiceProvider != null) {
                try {
                    var trackerSvc = applicationTrackerServiceProvider.getIfAvailable();
                    if (trackerSvc != null) trackerSvc.ensureAppliedForBossJob(entity);
                } catch (Exception trackErr) {
                    log.debug("自动同步投后漏斗记录失败（不影响打招呼结果）: {}", trackErr.getMessage());
                }
            }
            result.put("success", ok);
            result.put("loginExpired", delivery.block().loginExpired());
            result.put("riskPaused", delivery.block().riskPaused());
            result.put("unconfirmed", delivery.unconfirmed());
            result.put("usedCustomGreeting", sanitizedCustom != null);
            result.put("deliveryStatus", ok ? "已投递" : delivery.unconfirmed() ? "待核对" : "投递失败");
            result.put("message", ok
                    ? (sanitizedCustom != null
                            ? "已使用确认后的开场白向【" + safe(entity.getCompanyName()) + " - " + safe(entity.getJobName()) + "】打招呼"
                            : "已向【" + safe(entity.getCompanyName()) + " - " + safe(entity.getJobName()) + "】发送打招呼消息")
                    : delivery.message() != null ? delivery.message()
                    : "打招呼未成功（可能该 Boss 已沟通过且未勾选允许继续沟通，或页面按钮不可用，请查看日志）");
            return result;
        } catch (IllegalArgumentException e) {
            result.put("success", false);
            result.put("message", e.getMessage());
            return result;
        } catch (Exception e) {
            log.error("单条一键打招呼失败 (jobId={})", jobId, e);
            result.put("success", false);
            result.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "Boss 打招呼失败"));
            return result;
        } finally {
            runningSince = 0L;
            currentStartedAt = null;
            currentTaskMode = "IDLE";
            try {
                playwrightManager.resumeBossMonitoring();
            } catch (Exception ignored) {}
            releaseRun();
        }
    }

    private void releaseRun() {
        if (monitorCoordinator != null) monitorCoordinator.releaseBrowserSlot(PLATFORM);
        if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
        taskState.finish();
    }

    private void pushNewJobsSummary(Boss.RunSummary summary, BossConfig config, String trackTag) {
        List<Boss.NewJobDigest> jobs = summary.qualifiedNewJobs();
        if (jobs == null || jobs.isEmpty()) {
            return;
        }
        StringBuilder md = new StringBuilder();
        md.append("## 🍀 ");
        if (trackTag != null && !trackTag.isBlank()) {
            md.append("[").append(trackTag).append("] ");
        }
        md.append("Boss直聘发现 ").append(jobs.size()).append(" 个新岗位\n");
        md.append("> 时间：").append(LocalDateTime.now().format(TIME_FMT))
                .append(" | 自动打招呼：").append(Boolean.TRUE.equals(config.getAutoGreet()) ? "已开启" : "已关闭")
                .append(" | 本轮已投：").append(summary.deliveredCount()).append("\n");
        if (summary.hitDailyLimit()) {
            md.append("> ⚠️ 已触发今日自动打招呼上限（").append(config.getDailyGreetLimit()).append("），超额新岗需手动投递\n");
        }
        md.append("\n");

        int maxShow = Math.min(jobs.size(), 10);
        for (int i = 0; i < maxShow; i++) {
            Boss.NewJobDigest j = jobs.get(i);
            String tag = j.autoGreeted() ? "✅已打招呼" : "👀待查看";
            String title = safe(j.jobName());
            String linkTitle = (j.jobUrl() != null && !j.jobUrl().isBlank())
                    ? "[" + title + "](" + j.jobUrl() + ")"
                    : title;
            md.append(i + 1).append(". **").append(linkTitle).append("** `")
                    .append(safe(j.salary())).append("` ").append(tag).append("\n");
            md.append("   > ").append(safe(j.companyName()));
            if (j.companyScale() != null && !j.companyScale().isBlank()) {
                md.append(" · ").append(j.companyScale());
            }
            if (j.financingStage() != null && !j.financingStage().isBlank()) {
                md.append(" · ").append(j.financingStage());
            }
            if (j.hrActiveStatus() != null && !j.hrActiveStatus().isBlank()) {
                md.append(" | HR: ").append(j.hrActiveStatus());
            }
            md.append("\n");
        }
        if (jobs.size() > maxShow) {
            md.append("\n> 还有 ").append(jobs.size() - maxShow).append(" 个新岗位，请打开管理后台「投递分析」查看。");
        }
        Bot.sendMarkdownMessage(md.toString());
    }

    private static String safe(String s) {
        return (s == null || s.isBlank()) ? "-" : s.trim();
    }

    @Override
    public void stopDelivery() {
        if (!taskState.requestStop()) return;
        log.info("收到停止Boss任务的请求");
        String stoppingMsg = "收到停止指令，正在安全中止当前扫描...";
        currentProgressMessage = stoppingMsg;
        Consumer<JobProgressMessage> cb = activeProgressCallback;
        if (cb != null) {
            try {
                cb.accept(JobProgressMessage.warning(PLATFORM, stoppingMsg));
            } catch (Exception ignored) {}
        }

    }

    public void recordRunHistory(RunHistoryItem item) {
        if (item == null) return;
        synchronized (recentRuns) {
            recentRuns.addFirst(item);
            while (recentRuns.size() > MAX_RECENT_RUNS) {
                recentRuns.removeLast();
            }
        }
    }

    public List<RunHistoryItem> getRecentRuns() {
        synchronized (recentRuns) {
            return new ArrayList<>(recentRuns);
        }
    }

    public RunHistoryItem getLastRun() {
        synchronized (recentRuns) {
            return recentRuns.peekFirst();
        }
    }

    public String getCurrentTaskMode() {
        return currentTaskMode;
    }

    public String getCurrentTriggerSource() {
        return currentTriggerSource;
    }

    public String getCurrentStartedAtFormatted() {
        LocalDateTime ts = currentStartedAt;
        return ts != null ? ts.format(DT_FMT) : null;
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

    public Long getCurrentActiveTrackId() {
        return currentActiveTrackId;
    }

    public String getCurrentActiveTrackName() {
        return currentActiveTrackName;
    }

    public Integer getCurrentActiveTrackIndex() {
        return currentActiveTrackIndex;
    }

    public Integer getCurrentTotalActiveTracks() {
        return currentTotalActiveTracks;
    }

    public List<String> getCurrentPlannedTrackNames() {
        return currentPlannedTrackNames;
    }

    public boolean isStopping() {
        return taskState.isStopping();
    }


    public long runningForMillis() {
        long since = runningSince;
        return since == 0L ? 0L : System.currentTimeMillis() - since;
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", PLATFORM);
        status.put("isRunning", isRunning());
        status.put("stopping", isStopping());
        status.put("taskMode", currentTaskMode);
        status.put("triggerSource", currentTriggerSource);
        status.put("activeTrackId", currentActiveTrackId);
        status.put("activeTrackName", currentActiveTrackName);
        status.put("activeTrackIndex", currentActiveTrackIndex);
        status.put("totalActiveTracks", currentTotalActiveTracks);
        status.put("plannedTrackNames", currentPlannedTrackNames);
        status.put("startedAt", getCurrentStartedAtFormatted());
        status.put("runningSeconds", isRunning() ? runningForMillis() / 1000L : 0L);
        status.put("progressMessage", currentProgressMessage);
        status.put("progressCurrent", currentProgressCurrent);
        status.put("progressTotal", currentProgressTotal);
        status.put("lastRun", getLastRun());
        status.put("recentRuns", getRecentRuns());
        status.put("isLoggedIn", playwrightManager.isLoggedIn(PLATFORM));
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

    /**
     * 当前是否处于风控触发后的 24h 降速冷却期内。
     */
    public boolean isInRiskCooldown() {
        return platformRiskCooldown.isActive(PLATFORM, Instant.now());
    }

    /**
     * 计算单轮有效详情点击上限：风控触发后的 24h 冷却期内自动降速减半（且不高于用户配置值）。
     */
    public static int resolveEffectivePerRunDetailLimit(int configuredLimit, boolean inRiskCooldown) {
        return com.zeqi.worker.utils.CollectionLimitPolicy.resolveEffectivePerRunDetailLimit(configuredLimit, inRiskCooldown);
    }

    private java.util.Set<String> loadRescanBossJobKeys(List<String> grades, Long trackId) {
        if (grades == null || grades.isEmpty()) {
            return java.util.Collections.emptySet();
        }
        com.zeqi.application.scoring.mapper.JobEvaluationMapper mapper =
                jobEvaluationMapperProvider != null ? jobEvaluationMapperProvider.getIfAvailable() : null;
        if (mapper == null) return java.util.Collections.emptySet();
        try {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<com.zeqi.application.scoring.entity.JobEvaluationEntity> qw =
                    new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<>();
            qw.eq("platform", ScoringModels.PLATFORM_BOSS)
                    .eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN)
                    .in("grade", grades);
            if (trackId != null && trackId > 0) {
                qw.eq("track_id", trackId);
            }
            java.util.Set<String> keys = new java.util.HashSet<>();
            for (var row : mapper.selectList(qw)) {
                if (row != null && row.getJobKey() != null && !row.getJobKey().isBlank()) {
                    keys.add(row.getJobKey());
                }
            }
            return keys;
        } catch (Exception e) {
            return java.util.Collections.emptySet();
        }
    }

    public boolean shouldStop() {
        return taskState.isStopping();
    }
}
