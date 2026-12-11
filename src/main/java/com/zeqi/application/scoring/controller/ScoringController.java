package com.zeqi.application.scoring.controller;

import com.zeqi.application.scoring.dto.MarketInsightModels;
import com.zeqi.application.scoring.dto.MarketInsightModels.MarketInsightResponse;
import com.zeqi.application.scoring.dto.Phase3Models.AiAdvisorPolicyDto;
import com.zeqi.application.scoring.dto.Phase3Models.AiDeepReportDto;
import com.zeqi.application.scoring.dto.Phase3Models.AnalysisTaskDto;
import com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto;
import com.zeqi.application.scoring.dto.Phase3Models.InterviewPrepPackDto;
import com.zeqi.application.scoring.dto.Phase3Models.ResumeTailorPackDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.dto.ScoringModels.RecommendationPagedResult;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.AiAdvisorService;
import com.zeqi.application.scoring.service.AiDeepAnalysisService;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.CompanyResearchService;
import com.zeqi.application.scoring.service.GeoLocationService;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobFeedbackService;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.UserResumeService;
import com.zeqi.application.scoring.service.WebSearchService;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.scheduler.BossMonitorScheduler;
import com.zeqi.worker.scheduler.Job51MonitorScheduler;
import com.zeqi.worker.scheduler.LiepinMonitorScheduler;
import com.zeqi.worker.scheduler.ZhilianMonitorScheduler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 求职偏好问卷、预筛选重算与定制化推荐清单接口
 */
@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/scoring")
@RequiredArgsConstructor
public class ScoringController {

    private final PreferenceProfileService preferenceProfileService;
    private final PreScreenScoringService preScreenScoringService;
    private final BossRecommendationService bossRecommendationService;
    private final MarketInsightService marketInsightService;
    private final GeoLocationService geoLocationService;
    private final JobChangeLogService jobChangeLogService;
    private final BossService bossService;
    private final BossMonitorScheduler bossMonitorScheduler;
    private final WebSearchService webSearchService;
    private final CompanyResearchService companyResearchService;
    private final AiDeepAnalysisService aiDeepAnalysisService;
    private final AiAdvisorService aiAdvisorService;
    private final JobAnalysisQueueService jobAnalysisQueueService;
    private final ApplicationTrackerService applicationTrackerService;
    private final PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private ZhilianMonitorScheduler zhilianMonitorScheduler;

    @Autowired(required = false)
    private LiepinMonitorScheduler liepinMonitorScheduler;

    @Autowired(required = false)
    private Job51MonitorScheduler job51MonitorScheduler;

    @Autowired(required = false)
    private UserResumeService userResumeService;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.JobTrackService jobTrackService;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.MarketSampleSummaryService marketSampleSummaryService;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.JobFeedbackService jobFeedbackService;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.PendingQueueCountService pendingQueueCountService;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.OptionalPlatformVisibilityService optionalPlatformVisibilityService;

    private static final String PLATFORM_REGEX = "{platform:boss|zhilian|liepin|job51|soe|wpin}";

    /**
     * 查询所有已接入平台的能力清单（供共享前端工作台按平台能力自适应渲染）
     */
    @GetMapping("/platforms")
    public ResponseEntity<Map<String, Object>> listPlatformCapabilities() {
        List<PlatformCapabilities> list = adapterRegistry.listCapabilities();
        Map<String, PlatformCapabilities> byKey = new LinkedHashMap<>();
        for (PlatformCapabilities cap : list) {
            byKey.put(cap.getPlatform(), cap);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("platforms", list);
        resp.put("byPlatform", byKey);
        if (optionalPlatformVisibilityService != null) {
            resp.put("hiddenPlatforms", optionalPlatformVisibilityService.getHiddenPlatforms());
            resp.put("enabledOptionalPlatforms", optionalPlatformVisibilityService.getEnabledOptionalPlatforms());
            resp.put("optionalPlatforms", optionalPlatformVisibilityService.listAllPlatformVisibilityDescriptors());
        }
        return ResponseEntity.ok(resp);
    }

    /**
     * 读取侧栏招聘平台显隐配置（默认 6 平台全部显示，支持任意平台收纳至隐藏分组）
     */
    @GetMapping("/platforms/visibility")
    public ResponseEntity<Map<String, Object>> getOptionalPlatformVisibility() {
        List<String> hidden = optionalPlatformVisibilityService != null
                ? optionalPlatformVisibilityService.getHiddenPlatforms() : List.of();
        List<String> enabled = optionalPlatformVisibilityService != null
                ? optionalPlatformVisibilityService.getEnabledOptionalPlatforms() : List.of();
        List<Map<String, Object>> descriptors = optionalPlatformVisibilityService != null
                ? optionalPlatformVisibilityService.listAllPlatformVisibilityDescriptors() : List.of();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("hiddenPlatforms", hidden);
        resp.put("platforms", descriptors);
        resp.put("enabledOptionalPlatforms", enabled);
        resp.put("optionalPlatforms", descriptors);
        return ResponseEntity.ok(resp);
    }

    /**
     * 更新侧栏招聘平台显隐配置（持久化至 config 表 HIDDEN_SIDEBAR_PLATFORMS_JSON）
     */
    @PutMapping("/platforms/visibility")
    public ResponseEntity<Map<String, Object>> updateOptionalPlatformVisibility(
            @RequestBody(required = false) Map<String, Object> body
    ) {
        if (optionalPlatformVisibilityService == null) {
            return ResponseEntity.status(503).body(Map.of("success", false, "message", "平台显隐服务未就绪"));
        }
        try {
            List<String> hidden;
            if (body != null && body.get("platform") instanceof String singlePlatform) {
                boolean nextHidden = body.containsKey("hidden")
                        ? Boolean.TRUE.equals(body.get("hidden"))
                        : !Boolean.TRUE.equals(body.get("enabled"));
                hidden = optionalPlatformVisibilityService.togglePlatformHidden(singlePlatform, nextHidden);
            } else if (body != null && body.get("hiddenPlatforms") instanceof List<?> rawHidden) {
                List<String> list = new ArrayList<>();
                for (Object o : rawHidden) {
                    if (o != null) list.add(String.valueOf(o));
                }
                hidden = optionalPlatformVisibilityService.setHiddenPlatforms(list);
            } else {
                List<String> list = new ArrayList<>();
                if (body != null && body.get("enabledOptionalPlatforms") instanceof List<?> rawList) {
                    for (Object o : rawList) {
                        if (o != null) list.add(String.valueOf(o));
                    }
                }
                optionalPlatformVisibilityService.setEnabledOptionalPlatforms(list);
                hidden = optionalPlatformVisibilityService.getHiddenPlatforms();
            }
            List<Map<String, Object>> descriptors = optionalPlatformVisibilityService.listAllPlatformVisibilityDescriptors();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("hiddenPlatforms", hidden);
            resp.put("platforms", descriptors);
            resp.put("enabledOptionalPlatforms", optionalPlatformVisibilityService.getEnabledOptionalPlatforms());
            resp.put("optionalPlatforms", descriptors);
            resp.put("message", "已更新招聘平台侧栏显示设置");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    /**
     * 获取当前全局求职偏好档案 + 预设模板 + 9 维元数据 + 全量筛选字典（城市/商圈/行业/学历/规模/融资）
     */
    @GetMapping("/profile")
    public ResponseEntity<Map<String, Object>> getProfile() {
        PreferenceProfileDto profile = preferenceProfileService.getOrCreateActiveProfile();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("profile", profile);
        resp.put("presets", ScoringModels.defaultPresets());
        resp.put("dimensions", ScoringModels.DIMENSION_METAS);
        resp.put("options", preferenceProfileService.getGlobalOptionCatalog(profile.getHomeCity()));
        resp.put("bossReference", preferenceProfileService.getBossConfigReferenceSummary());
        resp.put("bossExpectedDefaults", preferenceProfileService.computeExpectedBossFilterDefaults());
        if (userResumeService != null) {
            resp.put("activeResume", userResumeService.getActiveResumeSummary(profile.getActiveResumeId()));
            resp.put("resumes", userResumeService.listResumes());
            resp.put("resumeCount", userResumeService.countResumes());
            resp.put("resumeAiConfigured", userResumeService.isAiConfigured());
        }
        return ResponseEntity.ok(resp);
    }

    /**
     * 将全局求职偏好作为默认条件一键下发映射到 Boss 平台配置（支持各平台后续独立微调覆写）
     */
    @PostMapping("/apply-to-boss")
    public ResponseEntity<Map<String, Object>> applyProfileToBoss() {
        Map<String, Object> applied = preferenceProfileService.applyProfileToBossConfig();
        // 仅套用搜索筛选条件，绝不自动解除风控暂停（pausedByRisk）
        bossMonitorScheduler.onConfigUpdated(false);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("applied", applied);
        resp.put("bossReference", preferenceProfileService.getBossConfigReferenceSummary());
        Object warningsObj = applied.get("warnings");
        if (warningsObj instanceof List<?> warnList && !warnList.isEmpty()) {
            resp.put("warnings", warnList);
            resp.put("message", "已应用默认条件到 Boss 配置（提示：" + warnList.get(0) + "）");
        } else {
            resp.put("message", "已将求职意向默认条件应用到 Boss 平台配置（可在 Boss 页继续单独微调）");
        }
        return ResponseEntity.ok(resp);
    }

    /**
     * Phase 5-C：将全局求职偏好一键同步到全部 4 个平台（Boss / 智联 / 猎聘 / 51job），保留各平台自动投递与监控开关且绝不解除风控暂停
     */
    @PostMapping("/apply-to-all-platforms")
    public ResponseEntity<Map<String, Object>> applyProfileToAllPlatforms() {
        Map<String, Object> applied = preferenceProfileService.applyProfileToAllPlatforms();
        // 仅套用搜索筛选条件，严禁自动解除任何平台的风控暂停（pausedByRisk）
        if (bossMonitorScheduler != null) bossMonitorScheduler.onConfigUpdated(false);
        if (zhilianMonitorScheduler != null) zhilianMonitorScheduler.onConfigUpdated(false);
        if (liepinMonitorScheduler != null) liepinMonitorScheduler.onConfigUpdated(false);
        if (job51MonitorScheduler != null) job51MonitorScheduler.onConfigUpdated(false);

        @SuppressWarnings("unchecked")
        List<String> syncedPlatforms = (List<String>) applied.getOrDefault("syncedPlatforms", Collections.emptyList());
        @SuppressWarnings("unchecked")
        List<String> warnings = (List<String>) applied.getOrDefault("warnings", Collections.emptyList());

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("platforms", applied.get("platforms"));
        resp.put("syncedPlatforms", syncedPlatforms);
        resp.put("syncedCount", syncedPlatforms.size());
        resp.put("warnings", warnings);
        resp.put("bossReference", preferenceProfileService.getBossConfigReferenceSummary());

        String joined = syncedPlatforms.isEmpty() ? "所有可用平台" : String.join(" / ", syncedPlatforms);
        if (!warnings.isEmpty()) {
            resp.put("message", "已同步默认筛选条件至 " + joined + "（保留各平台自动投递与监控开关；注意：" + warnings.get(0) + "）");
        } else {
            resp.put("message", "已一键同步默认筛选条件至 " + joined + "（保留各平台自动投递与监控开关，各平台仍可独立微调）");
        }
        return ResponseEntity.ok(resp);
    }

    /**
     * 兼容迁移：从现有 Boss 平台配置迁入基础字段到全局求职偏好
     */
    @PostMapping("/sync-boss")
    public ResponseEntity<Map<String, Object>> syncFromBossConfig() {
        PreferenceProfileService.SaveProfileOutcome outcome = preferenceProfileService.syncFromBossConfig(true);
        Map<String, Object> resp = new LinkedHashMap<>();
        if (outcome == null) {
            resp.put("success", false);
            resp.put("message", "未找到可迁入的 Boss 平台配置");
            return ResponseEntity.badRequest().body(resp);
        }
        PreferenceProfileDto saved = outcome.profile();
        int count = preScreenScoringService.rescoreAllBossJobs(saved);
        int staleAi = preScreenScoringService.markAiDeepReportsStale(saved);
        resp.put("success", true);
        resp.put("profile", saved);
        resp.put("options", preferenceProfileService.getGlobalOptionCatalog(saved.getHomeCity()));
        resp.put("bossReference", preferenceProfileService.getBossConfigReferenceSummary());
        resp.put("recalculatedCount", count);
        resp.put("staleAiReports", staleAi);
        resp.put("message", String.format("已从 Boss 旧配置迁入（保留了你的星级权重与技能），并重算 %d 条岗位推荐分", count));
        return ResponseEntity.ok(resp);
    }

    /**
     * 获取可筛选城市列表与指定城市的行政区/热门商圈候选
     */
    @GetMapping("/location-options")
    public ResponseEntity<Map<String, Object>> getLocationOptions(
            @RequestParam(value = "city", required = false) String city
    ) {
        Map<String, Object> data = preferenceProfileService.getGlobalOptionCatalog(city);
        data.put("success", true);
        return ResponseEntity.ok(data);
    }

    /**
     * 保存求职偏好档案并按变更类型自动触发极速重算：
     * - 仅调整权重：基于已存分项 JSON 毫秒级重排（0 AI 调用）
     * - 偏好输入变更：全量重算本地规则分，并将既有 AI 深度报告标为待更新
     */
    @PutMapping("/profile")
    public ResponseEntity<Map<String, Object>> saveProfile(@RequestBody PreferenceProfileDto request) {
        PreferenceProfileService.SaveProfileOutcome outcome = preferenceProfileService.saveProfile(request);
        PreferenceProfileDto saved = outcome.profile();
        if (jobTrackService != null) {
            try {
                long defaultTrackId = jobTrackService.resolveTrackIdOrDefault(null);
                jobTrackService.syncTrackMetadataFromProfile(defaultTrackId, saved);
            } catch (Exception ignore) {}
        }
        List<String> bossSynced = outcome.bossSyncedFields() != null ? outcome.bossSyncedFields() : Collections.emptyList();
        List<String> bossPreserved = outcome.bossPreservedOverrides() != null ? outcome.bossPreservedOverrides() : Collections.emptyList();
        if (!bossSynced.isEmpty()) {
            // 仅同步了搜索筛选条件，绝不自动解除风控暂停
            bossMonitorScheduler.onConfigUpdated(false);
        }

        int recalculatedCount;
        int deferredCount = 0;
        boolean asyncInProgress = false;
        int staleAiCount = 0;
        String mode;
        if (outcome.weightsOnlyChanged()) {
            recalculatedCount = preScreenScoringService.recalculateWeightsOnly(saved);
            if (recalculatedCount == 0) {
                PreScreenScoringService.RescoreSummary summary = preScreenScoringService.rescoreBossJobsConsistent(saved);
                recalculatedCount = summary.syncedNow();
                deferredCount = summary.deferredCount();
                asyncInProgress = summary.asyncInProgress();
                for (String other : ScoringModels.ALL_PLATFORMS) {
                    if (ScoringModels.PLATFORM_BOSS.equals(other)) continue;
                    if (adapterRegistry != null && adapterRegistry.find(other).isPresent()) {
                        recalculatedCount += preScreenScoringService.rescoreJobsConsistent(other, saved).syncedNow();
                    }
                }
            }
            mode = "WEIGHTS_ONLY";
        } else {
            staleAiCount = preScreenScoringService.markAiDeepReportsStale(saved);
            PreScreenScoringService.RescoreSummary summary = preScreenScoringService.rescoreBossJobsConsistent(saved);
            recalculatedCount = summary.syncedNow();
            deferredCount = summary.deferredCount();
            asyncInProgress = summary.asyncInProgress();
            for (String other : ScoringModels.ALL_PLATFORMS) {
                if (ScoringModels.PLATFORM_BOSS.equals(other)) continue;
                if (adapterRegistry != null && adapterRegistry.find(other).isPresent()) {
                    recalculatedCount += preScreenScoringService.rescoreJobsConsistent(other, saved).syncedNow();
                }
            }
            mode = "FULL_RESCORE";
        }

        String syncNote = "";
        if (!bossSynced.isEmpty()) {
            syncNote = "；已自动同步「" + String.join("、", bossSynced) + "」至 Boss 抓取筛选";
            if (!bossPreserved.isEmpty()) {
                syncNote += "（保留 " + bossPreserved.size() + " 项 Boss 独立覆写）";
            }
        } else if (!bossPreserved.isEmpty()) {
            syncNote = "（Boss 已单独覆写的 " + bossPreserved.size() + " 项保持不变）";
        }

        String msg;
        if (asyncInProgress) {
            msg = String.format("偏好已保存并同步简历%s，后台正在整库一致重算 %d 条岗位（完成后自动切换新版本）", syncNote, deferredCount);
        } else if ("WEIGHTS_ONLY".equals(mode)) {
            msg = String.format("偏好权重已保存，已重算 %d 条评分快照（0 AI 消耗）", recalculatedCount);
        } else {
            msg = String.format("偏好已保存并同步简历%s，已即时重算 %d 条岗位推荐分", syncNote, recalculatedCount);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("profile", saved);
        resp.put("mode", mode);
        resp.put("recalculatedCount", recalculatedCount);
        resp.put("deferredCount", deferredCount);
        resp.put("rescoringInProgress", asyncInProgress);
        resp.put("staleAiReports", staleAiCount);
        resp.put("bossSyncedFields", bossSynced);
        resp.put("bossPreservedOverrides", bossPreserved);
        if (userResumeService != null) {
            resp.put("activeResume", userResumeService.getActiveResumeSummary(saved.getActiveResumeId()));
            resp.put("resumes", userResumeService.listResumes());
            resp.put("resumeCount", userResumeService.countResumes());
        }
        resp.put("message", msg);
        return ResponseEntity.ok(resp);
    }

    /**
     * 手动触发本地规则预筛重算与观测状态刷新（不传 platform 时重算全部已接入平台）
     */
    @PostMapping("/recalculate")
    public ResponseEntity<Map<String, Object>> recalculateAll(
            @RequestParam(value = "platform", required = false) String platform,
            @RequestParam(value = "trackId", required = false) Long requestedTrackId
    ) {
        long trackId = com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
        PreferenceProfileDto profile;
        if (jobTrackService != null) {
            try {
                trackId = requestedTrackId != null ? jobTrackService.requireTrackEntity(requestedTrackId).getId()
                        : jobTrackService.resolveTrackIdOrDefault(null);
                profile = jobTrackService.getProfileForTrack(trackId);
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
            }
        } else {
            profile = preferenceProfileService.getOrCreateActiveProfile();
        }
        int count;
        String label;
        if (platform != null && !platform.isBlank()) {
            String norm = ScoringModels.normalizePlatform(platform);
            count = preScreenScoringService.rescoreAllJobs(norm, profile, trackId);
            label = ScoringModels.platformLabel(norm);
        } else {
            count = preScreenScoringService.rescoreAllPlatforms(profile, trackId);
            label = "全平台";
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("recalculatedCount", count);
        resp.put("message", "已完成 " + count + " 条" + label + "岗位的本地规则预筛重算");
        return ResponseEntity.ok(resp);
    }

    /**
     * Phase 2 / Phase 5：市场与行业现状分析大盘（支持 boss / zhilian / liepin / job51，原 /boss/... 路径 100% 兼容）
     */
    @GetMapping("/" + PLATFORM_REGEX + "/market-insights")
    public MarketInsightResponse getPlatformMarketInsights(
            @PathVariable("platform") String platform,
            @RequestParam(value = "statuses", required = false) String statuses,
            @RequestParam(value = "location", required = false) String location,
            @RequestParam(value = "experience", required = false) String experience,
            @RequestParam(value = "degree", required = false) String degree,
            @RequestParam(value = "minK", required = false) Double minK,
            @RequestParam(value = "maxK", required = false) Double maxK,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "sourceKeyword", required = false) String sourceKeyword,
            @RequestParam(value = "industry", required = false) String industry,
            @RequestParam(value = "filterHeadhunter", required = false) Boolean filterHeadhunter,
            @RequestParam(value = "windowDays", required = false, defaultValue = "0") Integer windowDays,
            @RequestParam(value = "includeInactive", required = false, defaultValue = "false") Boolean includeInactive,
            @RequestParam(value = "includeFiltered", required = false, defaultValue = "false") Boolean includeFiltered,
            @RequestParam(value = "trackId", required = false) Long trackId,
            @RequestParam(value = "sourceFilter", required = false) String sourceFilter
    ) {
        return marketInsightService.getPlatformMarketInsights(
                platform,
                splitCsv(statuses),
                location,
                experience,
                degree,
                minK,
                maxK,
                keyword,
                Boolean.TRUE.equals(filterHeadhunter),
                windowDays != null ? windowDays : 0,
                Boolean.TRUE.equals(includeInactive),
                industry,
                sourceKeyword,
                Boolean.TRUE.equals(includeFiltered),
                trackId,
                sourceFilter
        );
    }

    /**
     * M2-A：跨 4 平台（或自定义多平台子集）去重聚合市场行情大盘
     */
    @GetMapping({"/market-insights", "/all/market-insights"})
    public MarketInsightResponse getCrossPlatformMarketInsights(
            @RequestParam(value = "platforms", required = false) String platforms,
            @RequestParam(value = "statuses", required = false) String statuses,
            @RequestParam(value = "location", required = false) String location,
            @RequestParam(value = "experience", required = false) String experience,
            @RequestParam(value = "degree", required = false) String degree,
            @RequestParam(value = "minK", required = false) Double minK,
            @RequestParam(value = "maxK", required = false) Double maxK,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "sourceKeyword", required = false) String sourceKeyword,
            @RequestParam(value = "industry", required = false) String industry,
            @RequestParam(value = "filterHeadhunter", required = false) Boolean filterHeadhunter,
            @RequestParam(value = "windowDays", required = false, defaultValue = "0") Integer windowDays,
            @RequestParam(value = "includeInactive", required = false, defaultValue = "false") Boolean includeInactive,
            @RequestParam(value = "includeFiltered", required = false, defaultValue = "false") Boolean includeFiltered,
            @RequestParam(value = "trackId", required = false) Long trackId,
            @RequestParam(value = "sourceFilter", required = false) String sourceFilter
    ) {
        return marketInsightService.getCrossPlatformMarketInsights(
                splitCsv(platforms),
                splitCsv(statuses),
                location,
                experience,
                degree,
                minK,
                maxK,
                keyword,
                Boolean.TRUE.equals(filterHeadhunter),
                windowDays != null ? windowDays : 0,
                Boolean.TRUE.equals(includeInactive),
                industry,
                sourceKeyword,
                Boolean.TRUE.equals(includeFiltered),
                trackId,
                sourceFilter
        );
    }

    /**
     * M2-A：按需手动触发 AI 样本趋势与 JD 隐性要求摘要（单平台或跨平台聚合，0-Key 时返回友好引导不报错）
     */
    @PostMapping({"/market-insights/ai-summary", "/all/market-insights/ai-summary", "/" + PLATFORM_REGEX + "/market-insights/ai-summary"})
    public ResponseEntity<MarketInsightModels.AiMarketSummaryDto> summarizeMarketSamples(
            @PathVariable(value = "platform", required = false) String platform,
            @RequestParam(value = "platforms", required = false) String platforms,
            @RequestParam(value = "statuses", required = false) String statuses,
            @RequestParam(value = "location", required = false) String location,
            @RequestParam(value = "experience", required = false) String experience,
            @RequestParam(value = "degree", required = false) String degree,
            @RequestParam(value = "minK", required = false) Double minK,
            @RequestParam(value = "maxK", required = false) Double maxK,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "sourceKeyword", required = false) String sourceKeyword,
            @RequestParam(value = "industry", required = false) String industry,
            @RequestParam(value = "filterHeadhunter", required = false) Boolean filterHeadhunter,
            @RequestParam(value = "windowDays", required = false, defaultValue = "0") Integer windowDays,
            @RequestParam(value = "includeInactive", required = false, defaultValue = "false") Boolean includeInactive,
            @RequestParam(value = "includeFiltered", required = false, defaultValue = "false") Boolean includeFiltered,
            @RequestParam(value = "trackId", required = false) Long trackId,
            @RequestParam(value = "sourceFilter", required = false) String sourceFilter
    ) {
        if (marketSampleSummaryService == null) {
            return ResponseEntity.ok(MarketInsightModels.AiMarketSummaryDto.builder()
                    .success(false)
                    .aiConfigured(false)
                    .message("AI 样本摘要服务暂未初始化")
                    .implicitRequirements(List.of())
                    .skillGapAdvice(List.of())
                    .salaryNegotiationTips(List.of())
                    .build());
        }
        return ResponseEntity.ok(marketSampleSummaryService.summarizeMarketSamples(
                platform != null ? platform : "all",
                splitCsv(platforms),
                splitCsv(statuses),
                location,
                experience,
                degree,
                minK,
                maxK,
                keyword,
                Boolean.TRUE.equals(filterHeadhunter),
                windowDays != null ? windowDays : 0,
                Boolean.TRUE.equals(includeInactive),
                industry,
                sourceKeyword,
                Boolean.TRUE.equals(includeFiltered),
                trackId,
                sourceFilter
        ));
    }

    /**
     * 定制化推荐清单（支持 boss / zhilian / liepin / job51，分页 + 统一规则分排序 + 观测状态与等级筛选）
     */
    @GetMapping("/" + PLATFORM_REGEX + "/recommendations")
    public RecommendationPagedResult listPlatformRecommendations(
            @PathVariable("platform") String platform,
            @RequestParam(value = "statuses", required = false) String statuses,
            @RequestParam(value = "location", required = false) String location,
            @RequestParam(value = "experience", required = false) String experience,
            @RequestParam(value = "degree", required = false) String degree,
            @RequestParam(value = "minK", required = false) Double minK,
            @RequestParam(value = "maxK", required = false) Double maxK,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "sourceKeyword", required = false) String sourceKeyword,
            @RequestParam(value = "industry", required = false) String industry,
            @RequestParam(value = "filterHeadhunter", required = false) Boolean filterHeadhunter,
            @RequestParam(value = "grades", required = false) String grades,
            @RequestParam(value = "observationFilter", required = false, defaultValue = "DEFAULT") String observationFilter,
            @RequestParam(value = "hideVetoed", required = false, defaultValue = "false") Boolean hideVetoed,
            @RequestParam(value = "activeHrOnly", required = false, defaultValue = "false") Boolean activeHrOnly,
            @RequestParam(value = "changedOnly", required = false, defaultValue = "false") Boolean changedOnly,
            @RequestParam(value = "freshOnly", required = false, defaultValue = "false") Boolean freshOnly,
            @RequestParam(value = "trackerFilter", required = false) String trackerFilter,
            @RequestParam(value = "sortBy", required = false, defaultValue = "score") String sortBy,
            @RequestParam(value = "page", required = false, defaultValue = "1") Integer page,
            @RequestParam(value = "size", required = false, defaultValue = "20") Integer size,
            @RequestParam(value = "exportAll", defaultValue = "false") boolean exportAll,
            @RequestParam(value = "trackId", required = false) Long trackId,
            @RequestParam(value = "sourceFilter", required = false) String sourceFilter,
            @RequestParam(value = "recruitmentType", required = false) String recruitmentType,
            @RequestParam(value = "entryType", required = false) String entryType,
            @RequestParam(value = "major", required = false) String major,
            @RequestParam(value = "unexpiredOnly", required = false, defaultValue = "false") Boolean unexpiredOnly,
            @RequestParam(value = "originLng", required = false) Double originLng,
            @RequestParam(value = "originLat", required = false) Double originLat
    ) {
        String trimmedSortBy = sortBy == null ? "" : sortBy.trim();
        String effectiveSortBy = exportAll && "distance".equalsIgnoreCase(trimmedSortBy) ? "score" : trimmedSortBy;
        GeoLocationService.GeoPoint distanceOrigin = exportAll || originLng == null || originLat == null
                ? null : new GeoLocationService.GeoPoint(originLng, originLat);
        return bossRecommendationService.listPlatformRecommendations(
                platform,
                splitCsv(statuses),
                location,
                experience,
                degree,
                minK,
                maxK,
                keyword,
                Boolean.TRUE.equals(filterHeadhunter),
                splitCsv(grades),
                observationFilter,
                Boolean.TRUE.equals(hideVetoed),
                Boolean.TRUE.equals(activeHrOnly),
                Boolean.TRUE.equals(changedOnly),
                Boolean.TRUE.equals(freshOnly),
                effectiveSortBy,
                exportAll ? 1 : page,
                exportAll ? Integer.MAX_VALUE : size, industry, sourceKeyword, trackerFilter, trackId, sourceFilter,
                recruitmentType, entryType, major, Boolean.TRUE.equals(unexpiredOnly), distanceOrigin
        );
    }

    /**
     * 手动切换单个岗位的观测状态（如 IGNORED 移出清单 / ACTIVE 恢复推荐 / CLOSED_CONFIRMED 归档），绝不修改 updated_at
     */
    @PostMapping("/" + PLATFORM_REGEX + "/jobs/{id}/observation-status")
    public ResponseEntity<Map<String, Object>> updatePlatformJobObservationStatus(
            @PathVariable("platform") String platform,
            @PathVariable Long id,
            @RequestBody Map<String, String> body
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        String status = body != null ? body.get("status") : null;
        PlatformJobAdapter adapter = adapterRegistry.getRequired(normPlatform);
        boolean ok = adapter.updateObservationStatus(id, status);
        if (ok) {
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(normPlatform);
            try {
                var job = adapterRegistry.getScoringViewById(normPlatform, id);
                if (BossService.OBS_IGNORED.equals(status) && jobFeedbackService != null && body != null
                        && body.get("reasonCode") != null && !body.get("reasonCode").isBlank()) {
                    Long trackId = null;
                    if (body.get("trackId") != null && !body.get("trackId").isBlank()) {
                        try { trackId = Long.parseLong(body.get("trackId").trim()); } catch (NumberFormatException ignored) {}
                    }
                    jobFeedbackService.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                            .platform(normPlatform)
                            .jobId(id)
                            .trackId(trackId)
                            .actionType(JobFeedbackService.ACTION_IGNORE)
                            .reasonCode(body.get("reasonCode"))
                            .reasonNote(body.get("reasonNote"))
                            .build());
                }
                if (job != null) {
                    if (BossService.OBS_CLOSED_CONFIRMED.equals(status) && jobChangeLogService != null) {
                        jobChangeLogService.recordManualLifecycleChange(
                                normPlatform,
                                job,
                                JobChangeLogService.TYPE_CLOSED,
                                "招聘中",
                                "已停招（手动归档）",
                                "用户手动标记该岗位已停止招聘，后续复扫将跳过详情请求"
                        );
                    }
                    if (job.getCompanyName() != null && !job.getCompanyName().isBlank()) {
                        preScreenScoringService.rescoreCompanyJobs(
                                normPlatform,
                                job.getCompanyName(),
                                preferenceProfileService.getOrCreateActiveProfile()
                        );
                    }
                }
            } catch (Exception ignore) {}
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", ok);
        resp.put("status", status);
        resp.put("message", ok ? "岗位状态已更新" : "更新失败：无效的岗位 ID 或状态值");
        return ok ? ResponseEntity.ok(resp) : ResponseEntity.badRequest().body(resp);
    }

    /**
     * M3（Issue #5）：记录或补充更新岗位忽略/拉黑原因反馈（不修改岗位 updated_at）
     */
    @PostMapping("/feedback")
    public ResponseEntity<Map<String, Object>> recordJobFeedback(
            @RequestBody JobFeedbackService.FeedbackRecordRequest req
    ) {
        if (jobFeedbackService == null) {
            return ResponseEntity.status(503).body(Map.of("success", false, "message", "反馈服务未就绪"));
        }
        try {
            var saved = jobFeedbackService.recordFeedback(req);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", saved != null);
            resp.put("id", saved != null ? saved.getId() : null);
            resp.put("reasonCode", saved != null ? saved.getReasonCode() : null);
            resp.put("message", saved != null ? "已记录筛选原因" : "未能记录筛选原因");
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.warn("记录岗位反馈原因失败: {}", e.getMessage());
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "记录反馈失败：" + e.getMessage()));
        }
    }

    /**
     * M3（Issue #5）：查询近 N 天常拒特征分布与确定性一键调优建议（0-Key）
     */
    @GetMapping("/feedback/insights")
    public ResponseEntity<Map<String, Object>> getJobFeedbackInsights(
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(required = false) Long trackId
    ) {
        if (jobFeedbackService == null) {
            return ResponseEntity.ok(Map.of("success", true, "insights", Map.of("totalCount", 0)));
        }
        var insights = jobFeedbackService.getInsights(days, trackId);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("insights", insights);
        return ResponseEntity.ok(resp);
    }

    /**
     * 手动标记单个岗位为「已投递」并自动入轨投后漏斗（供外链手动投递或单岗直投复用）
     */
    @PostMapping("/" + PLATFORM_REGEX + "/jobs/{id}/mark-delivered")
    public ResponseEntity<Map<String, Object>> markPlatformJobDelivered(
            @PathVariable("platform") String platform,
            @PathVariable Long id
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        PlatformJobAdapter adapter = adapterRegistry.getRequired(normPlatform);
        boolean ok = adapter.markDelivered(id);
        ApplicationTrackerDto tracker = null;
        if (ok) {
            var job = adapterRegistry.getScoringViewById(normPlatform, id);
            if (job != null && applicationTrackerService != null) {
                tracker = applicationTrackerService.ensureAppliedForJob(normPlatform, job);
            }
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(normPlatform);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", ok);
        resp.put("tracker", tracker);
        resp.put("message", ok ? "已标记为已投递并加入投后追踪" : "标记失败：未找到对应岗位");
        return ok ? ResponseEntity.ok(resp) : ResponseEntity.badRequest().body(resp);
    }

    /**
     * 获取单条岗位完整推荐/JD/评分详情（供商圈地图面板点击直达右侧核对抽屉）
     */
    @GetMapping("/" + PLATFORM_REGEX + "/recommendations/{id}")
    public ResponseEntity<Map<String, Object>> getPlatformRecommendationDetail(
            @PathVariable("platform") String platform,
            @PathVariable Long id,
            @RequestParam(value = "trackId", required = false) Long trackId
    ) {
        ScoringModels.RecommendationItemDto item = bossRecommendationService.getRecommendationById(platform, id, trackId);
        Map<String, Object> resp = new LinkedHashMap<>();
        if (item == null) {
            resp.put("success", false);
            resp.put("message", "未找到该岗位记录");
            return ResponseEntity.notFound().build();
        }
        resp.put("success", true);
        resp.put("item", item);
        return ResponseEntity.ok(resp);
    }

    /**
     * 批量补全历史缺失精准坐标的岗位（优先命中本地 geo_cache，未命中时调用高德 Web 服务 Key 并永久缓存）
     */
    @PostMapping("/" + PLATFORM_REGEX + "/geo/backfill")
    public ResponseEntity<GeoLocationService.BackfillSummary> backfillPlatformGeo(
            @PathVariable("platform") String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
        if (body != null && body.get("jobIds") instanceof List<?> requested) {
            for (Object id : requested) {
                if (id instanceof Number n && n.longValue() > 0) ids.add(n.longValue());
            }
        }
        GeoLocationService.BackfillSummary summary = geoLocationService.backfillMissingJobCoordinates(platform, ids);
        return ResponseEntity.ok(summary);
    }

    /**
     * M2-A：跨平台聚合地图批量补全高德精准坐标（支持按 platform -> jobIds 分组或全 4 平台补全）
     */
    @PostMapping("/all/geo/backfill")
    public ResponseEntity<Map<String, Object>> backfillAllPlatformsGeo(
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Map<String, java.util.Set<Long>> idsByPlatform = new LinkedHashMap<>();
        Object platformJobIds = body != null ? body.get("platformJobIds") : null;
        if (platformJobIds != null && !(platformJobIds instanceof Map<?, ?>)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "平台岗位列表格式无效"));
        }
        if (platformJobIds instanceof Map<?, ?> rawMap) {
            for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                if (!(entry.getKey() instanceof String key) || key.isBlank()
                        || !(entry.getValue() instanceof List<?> list)) {
                    return ResponseEntity.badRequest().body(Map.of("success", false, "message", "平台岗位列表格式无效"));
                }
                try {
                    String pf = ScoringModels.normalizePlatform(key);
                    java.util.Set<Long> set = idsByPlatform.computeIfAbsent(pf, k -> new java.util.LinkedHashSet<>());
                    for (Object id : list) {
                        if (id instanceof Number n && n.longValue() > 0) set.add(n.longValue());
                    }
                } catch (IllegalArgumentException e) {
                    return ResponseEntity.badRequest().body(Map.of("success", false, "message", "不支持的招聘平台"));
                }
            }
        }
        if (idsByPlatform.isEmpty()) {
            for (String pf : ScoringModels.ALL_PLATFORMS) {
                idsByPlatform.put(pf, null);
            }
        }
        int totalMissing = 0;
        int totalFromCache = 0;
        int totalFromAmap = 0;
        int totalFailed = 0;
        int totalRemaining = 0;
        boolean needAmapKey = false;
        boolean anySuccess = false;
        String lastMessage = null;
        for (Map.Entry<String, java.util.Set<Long>> entry : idsByPlatform.entrySet()) {
            GeoLocationService.BackfillSummary s = geoLocationService.backfillMissingJobCoordinates(entry.getKey(), entry.getValue());
            if (s != null) {
                totalMissing += s.totalMissing();
                totalFromCache += s.resolvedFromCache();
                totalFromAmap += s.resolvedFromAmap();
                totalFailed += s.failedCount();
                totalRemaining += s.remainingUnresolved();
                if (s.needAmapKey()) needAmapKey = true;
                if (s.success()) anySuccess = true;
                if (s.message() != null && !s.message().isBlank()) lastMessage = s.message();
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", anySuccess || totalFromCache > 0 || totalFromAmap > 0);
        resp.put("needAmapKey", needAmapKey);
        resp.put("totalMissing", totalMissing);
        resp.put("resolvedFromCache", totalFromCache);
        resp.put("resolvedFromAmap", totalFromAmap);
        resp.put("failedCount", totalFailed);
        resp.put("remainingUnresolved", totalRemaining);
        resp.put("message", (totalFromCache + totalFromAmap > 0)
                ? String.format("跨平台坐标补全完成：命中缓存 %d 岗，高德新解析 %d 岗%s",
                totalFromCache, totalFromAmap, totalRemaining > 0 ? "，剩余 " + totalRemaining + " 岗可继续点击补全" : "")
                : (lastMessage != null ? lastMessage : "暂无需要补全的岗位坐标"));
        return ResponseEntity.ok(resp);
    }

    /**
     * T-39：查询统一持久化的常驻出发点映射及当前生效起点（含四级静默降级结果，跨全部 5 个国内平台共享）
     */
    @GetMapping("/commute-origin")
    public ResponseEntity<Map<String, Object>> getCommuteOrigin(
            @RequestParam(value = "city", required = false) String city,
            @RequestParam(value = "trackId", required = false) Long trackId,
            @RequestParam(value = "districts", required = false) String districts
    ) {
        PreferenceProfileDto profile = resolveProfileForOrigin(trackId);
        if (districts != null) {
            List<String> previewDistricts = splitCsv(districts);
            profile = PreferenceProfileDto.builder()
                    .homeCity(city != null && !city.isBlank() ? city.trim() : (profile != null ? profile.getHomeCity() : null))
                    .preferredDistricts(previewDistricts)
                    .build();
        }
        GeoLocationService.CommuteOriginStoreSnapshot store;
        try {
            store = geoLocationService.loadCommuteOriginStore();
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "读取本地常驻点失败，请稍后重试"));
        }
        GeoLocationService.EffectiveCommuteOrigin effective = geoLocationService.resolveEffectiveCommuteOrigin(city, profile, store);
        Map<String, Object> resp = buildCommuteOriginResponse(true, store, effective, null, null);
        return ResponseEntity.ok(resp);
    }

    /**
     * T-39：保存统一常驻出发点（支持输入地址解析保存，或地图点选/旧版迁移直接传坐标保存）
     */
    @PutMapping("/commute-origin")
    public ResponseEntity<Map<String, Object>> saveCommuteOrigin(
            @RequestBody(required = false) Map<String, Object> body
    ) {
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "请求参数不能为空"));
        }
        String city = body.get("city") instanceof String s ? s : null;
        String address = body.get("address") instanceof String s ? s : null;
        String label = body.get("label") instanceof String s ? s : null;
        String query = body.get("query") instanceof String s ? s : null;
        String precision = body.get("precision") instanceof String s ? s : null;
        String source = body.get("source") instanceof String s ? s : null;
        boolean onlyIfAbsent = Boolean.TRUE.equals(body.get("onlyIfAbsent"));
        Long trackId = body.get("trackId") instanceof Number n && n.longValue() > 0 ? n.longValue() : null;
        Double lng = toFiniteDouble(body.get("lng"));
        Double lat = toFiniteDouble(body.get("lat"));

        GeoLocationService.CommuteOriginSaveResult result;
        if (lng != null && lat != null) {
            if (!GeoLocationService.isValidChinaCoord(lng, lat)) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "常驻点坐标无效或超出国内范围"));
            }
            result = geoLocationService.saveUserCommuteOrigin(
                    city, lng, lat,
                    label != null && !label.isBlank() ? label : address,
                    query != null && !query.isBlank() ? query : address,
                    precision,
                    source != null && !source.isBlank() ? source : GeoLocationService.ORIGIN_SOURCE_MAP_PICK,
                    onlyIfAbsent
            );
        } else if (!onlyIfAbsent && address != null && !address.isBlank()) {
            result = geoLocationService.resolveAndSaveOriginAddress(address, city);
        } else {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "请输入常驻地址或提供有效坐标"));
        }

        PreferenceProfileDto profile = resolveProfileForOrigin(trackId);
        String effectiveCityHint = result.saved() != null && result.saved().city() != null && !result.saved().city().isBlank()
                ? result.saved().city() : city;
        GeoLocationService.EffectiveCommuteOrigin effective = result.store() != null
                ? geoLocationService.resolveEffectiveCommuteOrigin(effectiveCityHint, profile, result.store()) : null;
        return ResponseEntity.ok(buildCommuteOriginResponse(
                result.success(), result.store(), effective, result.saved(), result.message()));
    }

    /**
     * T-39：清除指定城市的手动常驻出发点（清除后自动回退意向区/市中心静默降级）
     */
    @DeleteMapping("/commute-origin")
    public ResponseEntity<Map<String, Object>> deleteCommuteOrigin(
            @RequestParam(value = "city", required = false) String city,
            @RequestParam(value = "trackId", required = false) Long trackId
    ) {
        GeoLocationService.CommuteOriginClearResult clearResult = geoLocationService.clearUserCommuteOrigin(city);
        PreferenceProfileDto profile = resolveProfileForOrigin(trackId);
        GeoLocationService.EffectiveCommuteOrigin effective = clearResult.store() != null
                ? geoLocationService.resolveEffectiveCommuteOrigin(city, profile, clearResult.store()) : null;
        return ResponseEntity.ok(buildCommuteOriginResponse(
                clearResult.success(), clearResult.store(), effective, null, clearResult.message()));
    }

    private PreferenceProfileDto resolveProfileForOrigin(Long trackId) {
        try {
            if (trackId != null && trackId > 0 && jobTrackService != null) {
                return jobTrackService.getProfileForTrack(trackId);
            }
            if (preferenceProfileService != null) {
                return preferenceProfileService.getOrCreateActiveProfile();
            }
        } catch (Exception ignore) {}
        return null;
    }

    private Map<String, Object> buildCommuteOriginResponse(
            boolean success,
            GeoLocationService.CommuteOriginStoreSnapshot store,
            GeoLocationService.EffectiveCommuteOrigin effective,
            GeoLocationService.SavedCommuteOrigin saved,
            String message
    ) {
        GeoLocationService.CommuteOriginStoreSnapshot safeStore = store != null
                ? store : GeoLocationService.CommuteOriginStoreSnapshot.empty();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", success);
        resp.put("defaultCity", safeStore.defaultCity());
        resp.put("byCity", safeStore.byCity());
        resp.put("effectiveOrigin", effective);
        if (saved != null) {
            resp.put("saved", saved);
        }
        resp.put("amapKeyConfigured", geoLocationService.isAmapKeyConfigured());
        if (message != null && !message.isBlank()) {
            resp.put("message", message);
        }
        return resp;
    }

    private static Double toFiniteDouble(Object raw) {
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            return Double.isFinite(v) ? v : null;
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                double v = Double.parseDouble(s.trim());
                return Double.isFinite(v) ? v : null;
            } catch (NumberFormatException ignore) {
                return null;
            }
        }
        return null;
    }

    /**
     * 解析用户输入的常驻地 / 通勤中心点坐标（支持高德精准解析 + 0-Key 内置区域兜底）
     */
    @PostMapping({"/" + PLATFORM_REGEX + "/geo/origin", "/all/geo/origin"})
    public ResponseEntity<GeoLocationService.OriginResolveResult> resolveCommuteOrigin(
            @PathVariable(value = "platform", required = false) String platform,
            @RequestBody Map<String, String> body
    ) {
        String address = body != null ? body.get("address") : null;
        String city = body != null ? body.get("city") : null;
        return ResponseEntity.ok(geoLocationService.geocodeOriginAddress(address, city));
    }

    /**
     * 清除旧常驻地坐标缓存
     */
    @PostMapping({"/" + PLATFORM_REGEX + "/geo/origin/clear", "/all/geo/origin/clear"})
    public ResponseEntity<Void> clearCommuteOrigin(
            @PathVariable(value = "platform", required = false) String platform,
            @RequestBody Map<String, String> body
    ) {
        geoLocationService.clearLegacyOriginCache(body.get("address"), body.get("city"));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/" + PLATFORM_REGEX + "/geo/test-amap")
    public ResponseEntity<Map<String, Object>> testAmapWebKey(
            @PathVariable("platform") String platform,
            @RequestBody(required = false) Map<String, String> body
    ) {
        String key = body != null ? body.get("key") : null;
        Map<String, Object> result = geoLocationService.testAmapKey(key);
        return Boolean.TRUE.equals(result.get("success"))
                ? ResponseEntity.ok(result)
                : ResponseEntity.badRequest().body(result);
    }

    // ==================== Phase 3：AI 深度分析、联网背调与队列接口 ====================

    /**
     * 测试联网背调搜索引擎（博查 Bocha / Tavily）连通性
     */
    @PostMapping("/search/test")
    public ResponseEntity<Map<String, Object>> testWebSearch(
            @RequestBody(required = false) Map<String, String> body
    ) {
        String provider = body != null ? body.get("provider") : null;
        String apiKey = body != null ? body.get("apiKey") : null;
        WebSearchService.NativeSearchConfig draft = body != null && body.containsKey("baseUrl")
                ? new WebSearchService.NativeSearchConfig(body.get("baseUrl"), body.get("modelApiKey"),
                        body.get("model"), body.get("aiProxy"), body.get("reasoningEffort"))
                : null;
        Map<String, Object> result = webSearchService.testSearch(provider, apiKey, draft);
        return Boolean.TRUE.equals(result.get("success"))
                ? ResponseEntity.ok(result)
                : ResponseEntity.badRequest().body(result);
    }

    /**
     * 预览外发给大模型的脱敏简历文本（与实际入参 100% 同源）
     */
    @GetMapping("/resume/sanitized-preview")
    public ResponseEntity<Map<String, Object>> getSanitizedResumePreview(@RequestParam(required = false) Long trackId) {
        try {
            return ResponseEntity.ok(aiDeepAnalysisService.getSanitizedResumePreview(trackId));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    /**
     * 批量或单岗送入 AI 深度分析异步队列
     */
    @PostMapping("/analysis/tasks")
    public ResponseEntity<Map<String, Object>> enqueueAiAnalysisTasks(
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            List<Long> jobIds = new ArrayList<>();
            if (body != null && body.get("jobIds") instanceof List<?> rawList) {
                for (Object item : rawList) {
                    if (item instanceof Number n && n.longValue() > 0) {
                        jobIds.add(n.longValue());
                    } else if (item != null) {
                        try {
                            long parsed = Long.parseLong(String.valueOf(item).trim());
                            if (parsed > 0) jobIds.add(parsed);
                        } catch (NumberFormatException ignore) {}
                    }
                }
            }
            boolean forceRefreshCompany = body != null && Boolean.TRUE.equals(body.get("forceRefreshCompany"));
            String platform = body != null && body.get("platform") instanceof String ps && !ps.isBlank()
                    ? ps : ScoringModels.PLATFORM_BOSS;
            Long trackId = body != null && body.get("trackId") instanceof Number n && n.longValue() > 0 ? n.longValue() : null;
            JobAnalysisQueueService.EnqueueResult result =
                    jobAnalysisQueueService.enqueueJobs(platform, jobIds, forceRefreshCompany, trackId);
            resp.put("success", !result.queuedTasks().isEmpty() || result.skippedDuplicateCount() > 0);
            resp.put("tasks", result.queuedTasks());
            resp.put("queuedCount", result.queuedTasks().size());
            resp.put("skippedDuplicateCount", result.skippedDuplicateCount());
            resp.put("notFoundCount", result.notFoundCount());
            resp.put("summary", jobAnalysisQueueService.getQueueSummary());
            resp.put("message", result.message());
            return ResponseEntity.ok(resp);
        } catch (IllegalStateException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (Exception e) {
            log.error("加入 AI 深度分析队列失败", e);
            resp.put("success", false);
            resp.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "提交 AI 深度分析失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    /**
     * 查询 AI 深度分析任务队列状态与近期任务列表
     */
    @GetMapping("/analysis/tasks")
    public ResponseEntity<Map<String, Object>> listAiAnalysisTasks(
            @RequestParam(value = "limit", required = false, defaultValue = "30") Integer limit
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("summary", jobAnalysisQueueService.getQueueSummary());
        resp.put("tasks", jobAnalysisQueueService.listRecentTasks(limit != null ? limit : 30));
        resp.put("aiConfigured", aiDeepAnalysisService.isAiConfigured());
        resp.put("webSearchEnabled", webSearchService.isConfigured());
        resp.put("webSearchProvider", webSearchService.getConfiguredProvider());
        return ResponseEntity.ok(resp);
    }

    /**
     * 重试失败或已取消的 AI 深度分析任务
     */
    @PostMapping("/analysis/tasks/{id}/retry")
    public ResponseEntity<Map<String, Object>> retryAiAnalysisTask(@PathVariable Long id) {
        AnalysisTaskDto dto;
        try {
            dto = jobAnalysisQueueService.retryTask(id);
        } catch (IllegalStateException | IllegalArgumentException e) {
            return ResponseEntity.status(409).body(Map.of("success", false, "message", e.getMessage()));
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        if (dto == null) {
            resp.put("success", false);
            resp.put("message", "未找到该分析任务");
            return ResponseEntity.status(404).body(resp);
        }
        if (!JobAnalysisQueueService.STATUS_QUEUED.equals(dto.getStatus())) {
            return ResponseEntity.status(409).body(Map.of("success", false, "message", "任务当前状态不可重试"));
        }
        resp.put("success", true);
        resp.put("task", dto);
        resp.put("summary", jobAnalysisQueueService.getQueueSummary());
        resp.put("message", "已重新加入 AI 深度分析队列");
        return ResponseEntity.ok(resp);
    }

    /**
     * 取消排队中或运行中的 AI 深度分析任务
     */
    @PostMapping("/analysis/tasks/{id}/cancel")
    public ResponseEntity<Map<String, Object>> cancelAiAnalysisTask(@PathVariable Long id) {
        AnalysisTaskDto dto = jobAnalysisQueueService.cancelTask(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        if (dto == null) {
            resp.put("success", false);
            resp.put("message", "未找到该分析任务");
            return ResponseEntity.status(404).body(resp);
        }
        if (JobAnalysisQueueService.STATUS_DONE.equals(dto.getStatus()) || JobAnalysisQueueService.STATUS_FAILED.equals(dto.getStatus())) {
            return ResponseEntity.status(409).body(Map.of("success", false, "message", "任务已结束，无法取消"));
        }
        resp.put("success", true);
        resp.put("task", dto);
        resp.put("summary", jobAnalysisQueueService.getQueueSummary());
        resp.put("message", "已请求取消任务");
        return ResponseEntity.ok(resp);
    }

    /**
     * SSE：实时推送 AI 深度分析队列状态流转
     */
    @GetMapping(value = "/analysis/tasks/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamAiAnalysisTasks() {
        return jobAnalysisQueueService.subscribe();
    }

    /**
     * 查询单个岗位的完整 AI 深度评估报告（含 Stage 1 参谋研判、10 维拆解、已验证来源、红旗、定制开场白与 Stage 2 面试腹稿）
     */
    @GetMapping("/" + PLATFORM_REGEX + "/jobs/{id}/ai-report")
    public ResponseEntity<Map<String, Object>> getPlatformJobAiReport(
            @PathVariable("platform") String platform,
            @PathVariable Long id,
            @RequestParam(value = "trackId", required = false) Long trackId
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        var job = adapterRegistry.getScoringViewById(normPlatform, id);
        String jobKey = job != null ? BossService.buildBossJobKey(job) : null;
        AnalysisTaskDto activeTask = jobAnalysisQueueService.findActiveTaskForJob(normPlatform, id, jobKey, trackId);
        AiDeepReportDto report;
        try {
            report = aiDeepAnalysisService.getAiReportForJob(normPlatform, id, activeTask, trackId);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("report", report);
        return ResponseEntity.ok(resp);
    }

    /**
     * Stage 2：按需为指定岗位生成并持久化「面试攻略与 STAR 腹稿作战包」
     */
    @PostMapping("/" + PLATFORM_REGEX + "/jobs/{id}/interview-prep")
    public ResponseEntity<Map<String, Object>> generatePlatformJobInterviewPrep(
            @PathVariable("platform") String platform,
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            boolean force = body != null && Boolean.TRUE.equals(body.get("force"));
            Long trackId = body != null && body.get("trackId") instanceof Number n && n.longValue() > 0 ? n.longValue() : null;
            InterviewPrepPackDto pack = aiDeepAnalysisService.generateInterviewPrepForJob(platform, id, force, trackId);
            resp.put("success", true);
            resp.put("interviewPrep", pack);
            resp.put("message", "已生成专属面试攻略与 STAR 回答腹稿");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException | IllegalStateException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (Exception e) {
            log.error("生成 Stage 2 面试攻略与 STAR 腹稿失败 (platform={}, jobId={})", platform, id, e);
            resp.put("success", false);
            resp.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "生成面试攻略失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    /**
     * Stage 3：按需生成并保存投递前复核用的简历微调草稿。
     */
    @PostMapping("/" + PLATFORM_REGEX + "/jobs/{id}/resume-tailor")
    public ResponseEntity<Map<String, Object>> generatePlatformJobResumeTailor(
            @PathVariable("platform") String platform,
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            boolean force = body != null && Boolean.TRUE.equals(body.get("force"));
            Long resumeId = body != null && body.get("resumeId") instanceof Number n ? n.longValue() : null;
            Long trackId = body != null && body.get("trackId") instanceof Number n && n.longValue() > 0 ? n.longValue() : null;
            ResumeTailorPackDto pack = aiDeepAnalysisService.generateResumeTailorForJob(platform, id, force, resumeId, trackId);
            resp.put("success", true);
            resp.put("resumeTailor", pack);
            resp.put("message", "已生成简历微调草稿，投递前请对照原简历复核");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException | IllegalStateException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (Exception e) {
            log.error("生成 Stage 3 简历微调方案失败 (platform={}, jobId={})", platform, id, e);
            resp.put("success", false);
            resp.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "生成岗位优化建议失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    /**
     * 「AI 参谋」Tab：获取指定平台已研判与队列中岗位决策池、统计分桶与自动入池策略
     */
    @GetMapping("/" + PLATFORM_REGEX + "/advisor/pool")
    public ResponseEntity<Map<String, Object>> getPlatformAdvisorPool(
            @PathVariable("platform") String platform,
            @RequestParam(value = "trackId", required = false) Long trackId
    ) {
        return ResponseEntity.ok(aiAdvisorService.getAdvisorPool(platform, trackId));
    }

    /**
     * 「AI 参谋」Tab：保存自动研判入池规则（初筛 S / S+A 级、仅未投递、每日上限）
     */
    @PutMapping("/" + PLATFORM_REGEX + "/advisor/policy")
    public ResponseEntity<Map<String, Object>> savePlatformAdvisorPolicy(
            @PathVariable("platform") String platform,
            @RequestBody AiAdvisorPolicyDto request
    ) {
        AiAdvisorPolicyDto saved = aiAdvisorService.savePolicy(platform, request);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("policy", saved);
        int limit = saved.getDailyLimit() != null ? saved.getDailyLimit() : AiAdvisorService.DEFAULT_DAILY_LIMIT;
        int concurrency = saved.getConcurrency() != null ? saved.getConcurrency() : AiAdvisorService.DEFAULT_CONCURRENCY;
        String limitText = limit <= 0 ? "每日不限" : String.format("每日上限 %d 岗", limit);
        String concurrencyText = concurrency > 1 ? String.format("，并发 %d", concurrency) : "";
        resp.put("message", saved.isAutoEnabled()
                ? String.format("已开启自动研判入池（命中 %s 级新岗，%s%s）",
                        String.join("/", saved.getAutoGrades()), limitText, concurrencyText)
                : String.format("已保存 AI 参谋入池策略（自动入池已关闭，%s%s）", limitText, concurrencyText));
        return ResponseEntity.ok(resp);
    }

    /**
     * 「AI 参谋」Tab：读取高级提示词与评估风格设置（含内置默认模板预览）
     */
    @GetMapping("/" + PLATFORM_REGEX + "/advisor/prompt-config")
    public ResponseEntity<Map<String, Object>> getPlatformAdvisorPromptConfig(@PathVariable("platform") String platform) {
        return ResponseEntity.ok(aiAdvisorService.getPromptConfig());
    }

    /**
     * 「AI 参谋」Tab：保存高级提示词与评估风格设置（下次研判/重评立即生效）
     */
    @PutMapping("/" + PLATFORM_REGEX + "/advisor/prompt-config")
    public ResponseEntity<Map<String, Object>> savePlatformAdvisorPromptConfig(
            @PathVariable("platform") String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        return ResponseEntity.ok(aiAdvisorService.savePromptConfig(body));
    }

    /**
     * 「AI 参谋」Tab：一键扫描指定平台符合自动条件的未分析岗位送入 AI 研判队列
     */
    @PostMapping("/" + PLATFORM_REGEX + "/advisor/enqueue-eligible")
    public ResponseEntity<Map<String, Object>> enqueueEligiblePlatformJobs(
            @PathVariable("platform") String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        Integer limit = null;
        if (body != null && body.get("limit") instanceof Number n && n.intValue() > 0) {
            limit = n.intValue();
        }
        Long trackId = body != null && body.get("trackId") instanceof Number n && n.longValue() > 0 ? n.longValue() : null;
        Map<String, Object> result = aiAdvisorService.enqueueEligibleJobs(platform, false, limit, trackId);
        return Boolean.TRUE.equals(result.get("success"))
                ? ResponseEntity.ok(result)
                : ResponseEntity.badRequest().body(result);
    }

    /**
     * 手动刷新单个公司的联网背调缓存（仅更新缓存并将该公司旧 AI 报告标为待重评，绝不级联重跑 AI）
     */
    @PostMapping("/company-research/refresh")
    public ResponseEntity<Map<String, Object>> refreshCompanyResearch(
            @RequestBody(required = false) Map<String, String> body
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String companyName = body != null ? body.get("companyName") : null;
            String industry = body != null ? body.get("industry") : null;
            String cityHint = body != null ? body.get("cityHint") : null;
            CompanyResearchService.RefreshResult result =
                    companyResearchService.refreshCompanyResearch(companyName, industry, cityHint);
            if (!result.refreshed()) {
                resp.put("success", false);
                resp.put("cacheVersion", result.context().cacheVersion());
                resp.put("message", result.context().warnings().isEmpty() ? "未取得有效来源，背调缓存未更新"
                        : String.join("。", result.context().warnings()));
                return ResponseEntity.ok(resp);
            }
            resp.put("success", true);
            resp.put("snapshot", result.context().snapshot());
            resp.put("evidences", result.context().evidences());
            resp.put("redFlags", result.context().redFlags());
            resp.put("cacheVersion", result.context().cacheVersion());
            resp.put("staleReportsMarked", result.staleReportsMarked());
            resp.put("message", String.format(
                    "已刷新「%s」公司背调缓存（v%d，采集 %d 条来源），已将 %d 份旧 AI 报告标为待重评（未自动重跑）",
                    result.context().companyName(),
                    result.context().cacheVersion(),
                    result.context().evidences().size(),
                    result.staleReportsMarked()
            ));
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException | IllegalStateException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (Exception e) {
            log.error("刷新公司背调缓存失败", e);
            resp.put("success", false);
            resp.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "刷新公司背调失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    /**
     * 保存公司级「人工背调备注」（不会覆盖联网背调缓存，备注变动后仅将该公司旧 AI 报告标为待重评）
     */
    @PutMapping("/company-research/notes")
    public ResponseEntity<Map<String, Object>> saveCompanyUserNotes(
            @RequestBody(required = false) Map<String, String> body
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String companyName = body != null ? body.get("companyName") : null;
            String industry = body != null ? body.get("industry") : null;
            String cityHint = body != null ? body.get("cityHint") : null;
            String userNotes = body != null ? body.get("userNotes") : null;
            CompanyResearchService.SaveNotesResult result =
                    companyResearchService.saveUserNotes(companyName, industry, cityHint, userNotes);
            resp.put("success", true);
            resp.put("userNotes", result.userNotes());
            resp.put("updatedAt", result.updatedAt());
            resp.put("staleReportsMarked", result.staleReportsMarked());
            resp.put("message", result.userNotes().isEmpty()
                    ? "已清空该公司人工背调备注"
                    : (result.staleReportsMarked() > 0
                            ? String.format("已保存「%s」人工背调备注（已标记 %d 份报告可重评，下次研判自动带入）",
                                    result.companyName(), result.staleReportsMarked())
                            : String.format("已保存「%s」人工背调备注（下次研判与面试攻略将自动参考）", result.companyName())));
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException | IllegalStateException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (Exception e) {
            log.error("保存公司人工背调备注失败", e);
            resp.put("success", false);
            resp.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "保存人工背调备注失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    /**
     * 获取指定平台投递后求职漏斗汇总（按阶段分桶 + 优先跟进列表）
     */
    @GetMapping("/" + PLATFORM_REGEX + "/tracker/summary")
    public ResponseEntity<Map<String, Object>> getPlatformTrackerSummary(@PathVariable("platform") String platform) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.putAll(applicationTrackerService.getPipelineSummary(platform));
        return ResponseEntity.ok(resp);
    }

    /**
     * 更新单个岗位的投后跟进阶段、面试轮次、时间节点、谈薪与面后复盘笔记
     */
    @PutMapping("/" + PLATFORM_REGEX + "/jobs/{id}/tracker")
    public ResponseEntity<Map<String, Object>> upsertPlatformJobTracker(
            @PathVariable("platform") String platform,
            @PathVariable Long id,
            @RequestParam(defaultValue = "true") boolean allowResurrect,
            @RequestBody(required = false) Map<String, String> body
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            String stage = body != null ? body.get("stage") : null;
            String interviewRound = body != null ? body.get("interviewRound") : null;
            String nextActionAt = body != null ? body.get("nextActionAt") : null;
            String salaryNotes = body != null ? body.get("salaryNotes") : null;
            String userNotes = body != null ? body.get("userNotes") : null;
            ApplicationTrackerDto dto = applicationTrackerService.upsertJobTracker(
                    platform, id, stage, interviewRound, nextActionAt, salaryNotes, userNotes, allowResurrect);
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(ScoringModels.normalizePlatform(platform));
            resp.put("success", true);
            resp.put("tracker", dto);
            resp.put("message", "已更新跟进状态为「" + dto.getStageLabel() + "」");
            return ResponseEntity.ok(resp);
        } catch (ApplicationTrackerService.RemovedTrackerException e) {
            return ResponseEntity.status(409).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            resp.put("success", false);
            resp.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(resp);
        } catch (Exception e) {
            log.error("更新岗位投后追踪失败 (platform={}, jobId={})", platform, id, e);
            resp.put("success", false);
            resp.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "更新跟进状态失败"));
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    /**
     * 将单个岗位移出投后追踪列表
     */
    @DeleteMapping("/" + PLATFORM_REGEX + "/jobs/{id}/tracker")
    public ResponseEntity<Map<String, Object>> removePlatformJobTracker(
            @PathVariable("platform") String platform,
            @PathVariable Long id
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        boolean removed = applicationTrackerService.removeJobTracker(platform, id);
        if (removed && pendingQueueCountService != null) {
            pendingQueueCountService.invalidate(ScoringModels.normalizePlatform(platform));
        }
        resp.put("success", true);
        resp.put("removed", removed);
        resp.put("message", removed ? "已移出投后跟进列表" : "该岗位当前不在跟进列表中");
        return ResponseEntity.ok(resp);
    }

    private List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) return null;
        List<String> list = Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
        return list.isEmpty() ? null : list;
    }
}
