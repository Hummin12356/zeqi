package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.*;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Boss 定制化推荐清单查询与聚合服务。
 * <p>
 * 关键规则：
 * 1. 主推荐列表默认统一按规则分（PRE_SCREEN.totalScore）降序排序，AI 深度分单独展示，杜绝跨尺度混排；
 * 2. 若发现有 Boss 岗位尚未生成 PRE_SCREEN 记录（如首次启用或新入库），自动补算本地规则分（0 AI 消耗）；
 * 3. 超过 unseenDemoteDays 未见的岗位默认沉降到列表后部（或按观测筛选隐藏），重新扫到后自动恢复。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BossRecommendationService {

    private final BossService bossService;
    private final PreferenceProfileService preferenceProfileService;
    private final PreScreenScoringService preScreenScoringService;
    private final JobEvaluationMapper evaluationMapper;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ApplicationTrackerService applicationTrackerService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private JobTrackService jobTrackService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GeoLocationService geoLocationService;

    public void setJobTrackServiceForTesting(JobTrackService jobTrackService) {
        this.jobTrackService = jobTrackService;
    }

    public void setJobChangeLogService(JobChangeLogService jobChangeLogService) {
        this.jobChangeLogService = jobChangeLogService;
    }

    public void setApplicationTrackerServiceForTesting(ApplicationTrackerService applicationTrackerService) {
        this.applicationTrackerService = applicationTrackerService;
    }

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    private List<BossJobDataEntity> loadPlatformJobs(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.listScoringViews(p);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.listAllBossJobs() : Collections.emptyList();
    }

    private BossJobDataEntity loadPlatformJobById(String platform, Long id) {
        if (id == null) return null;
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.getScoringViewById(p, id);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.getBossJobById(id) : null;
    }

    private Set<String> loadBlackCompanies(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            Set<String> s = adapterRegistry.getRequired(p).getBlackCompanies();
            return s != null ? s : Collections.emptySet();
        }
        return bossService != null && bossService.getBlackCompanies() != null
                ? bossService.getBlackCompanies() : Collections.emptySet();
    }

    private Set<String> loadBlackJobs(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            Set<String> s = adapterRegistry.getRequired(p).getBlackJobs();
            return s != null ? s : Collections.emptySet();
        }
        return bossService != null && bossService.getBlackJobs() != null
                ? bossService.getBlackJobs() : Collections.emptySet();
    }

    private Set<String> loadBlackRecruiters(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            Set<String> s = adapterRegistry.getRequired(p).getBlackRecruiters();
            return s != null ? s : Collections.emptySet();
        }
        return bossService != null && bossService.getBlackRecruiters() != null
                ? bossService.getBlackRecruiters() : Collections.emptySet();
    }

    public RecommendationPagedResult listRecommendations(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter, // DEFAULT / ACTIVE_ONLY / ALL / UNSEEN_ONLY / IGNORED_ONLY
            boolean hideVetoed,
            String sortBy,            // score / latest / salary / ai_score
            int page,
            int size
    ) {
        return listRecommendations(
                deliveryStatuses, location, experience, degree, minK, maxK, keyword, filterHeadhunter,
                grades, observationFilter, hideVetoed, false, sortBy, page, size
        );
    }

    public RecommendationPagedResult listRecommendations(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter, // DEFAULT / ACTIVE_ONLY / ALL / UNSEEN_ONLY / IGNORED_ONLY
            boolean hideVetoed,
            boolean activeHrOnly,
            String sortBy,            // score / latest / salary / ai_score
            int page,
            int size
    ) {
        return listRecommendations(
                deliveryStatuses, location, experience, degree, minK, maxK, keyword, filterHeadhunter,
                grades, observationFilter, hideVetoed, activeHrOnly, false, false, sortBy, page, size
        );
    }

    public RecommendationPagedResult listRecommendations(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter, // DEFAULT / ACTIVE_ONLY / ALL / UNSEEN_ONLY / IGNORED_ONLY
            boolean hideVetoed,
            boolean activeHrOnly,
            boolean changedOnly,
            boolean freshOnly,
            String sortBy,            // score / latest / salary / ai_score
            int page,
            int size
    ) {
        return listRecommendations(deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, grades, observationFilter, hideVetoed, activeHrOnly, changedOnly, freshOnly,
                sortBy, page, size, null);
    }

    public RecommendationPagedResult listRecommendations(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter, // DEFAULT / ACTIVE_ONLY / ALL / UNSEEN_ONLY / IGNORED_ONLY
            boolean hideVetoed,
            boolean activeHrOnly,
            boolean changedOnly,
            boolean freshOnly,
            String sortBy,            // score / latest / salary / ai_score
            int page,
            int size,
            String industry
    ) {
        return listRecommendations(deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, grades, observationFilter, hideVetoed, activeHrOnly, changedOnly, freshOnly,
                sortBy, page, size, industry, null);
    }

    public RecommendationPagedResult listRecommendations(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter, // DEFAULT / ACTIVE_ONLY / ALL / UNSEEN_ONLY / IGNORED_ONLY
            boolean hideVetoed,
            boolean activeHrOnly,
            boolean changedOnly,
            boolean freshOnly,
            String sortBy,            // score / latest / salary / ai_score
            int page,
            int size,
            String industry,
            String sourceKeyword
    ) {
        return listRecommendations(
                deliveryStatuses, location, experience, degree, minK, maxK, keyword, filterHeadhunter,
                grades, observationFilter, hideVetoed, activeHrOnly, changedOnly, freshOnly,
                sortBy, page, size, industry, sourceKeyword, null
        );
    }

    public RecommendationPagedResult listRecommendations(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter, // DEFAULT / ACTIVE_ONLY / ALL / UNSEEN_ONLY / IGNORED_ONLY
            boolean hideVetoed,
            boolean activeHrOnly,
            boolean changedOnly,
            boolean freshOnly,
            String sortBy,            // score / latest / salary / ai_score
            int page,
            int size,
            String industry,
            String sourceKeyword,
            String trackerFilter      // ALL / TRACKED / INTERVIEW / OFFER / 具体阶段
    ) {
        return listPlatformRecommendations(
                ScoringModels.PLATFORM_BOSS,
                deliveryStatuses, location, experience, degree, minK, maxK, keyword, filterHeadhunter,
                grades, observationFilter, hideVetoed, activeHrOnly, changedOnly, freshOnly,
                sortBy, page, size, industry, sourceKeyword, trackerFilter
        );
    }

    public RecommendationPagedResult listPlatformRecommendations(
            String platform,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter, // DEFAULT / ACTIVE_ONLY / ALL / UNSEEN_ONLY / IGNORED_ONLY
            boolean hideVetoed,
            boolean activeHrOnly,
            boolean changedOnly,
            boolean freshOnly,
            String sortBy,            // score / latest / salary / ai_score
            int page,
            int size,
            String industry,
            String sourceKeyword,
            String trackerFilter      // ALL / TRACKED / INTERVIEW / OFFER / 具体阶段
    ) {
        return listPlatformRecommendations(
                platform, deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, grades, observationFilter, hideVetoed, activeHrOnly, changedOnly,
                freshOnly, sortBy, page, size, industry, sourceKeyword, trackerFilter, null
        );
    }

    public RecommendationPagedResult listPlatformRecommendations(
            String platform,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter, // DEFAULT / ACTIVE_ONLY / ALL / UNSEEN_ONLY / IGNORED_ONLY
            boolean hideVetoed,
            boolean activeHrOnly,
            boolean changedOnly,
            boolean freshOnly,
            String sortBy,            // score / latest / salary / ai_score
            int page,
            int size,
            String industry,
            String sourceKeyword,
            String trackerFilter,     // ALL / TRACKED / INTERVIEW / OFFER / 具体阶段
            Long trackId              // null = 全部岗位聚合（每岗取最高分轨道）；非空 = 仅看该轨道
    ) {
        return listPlatformRecommendations(
                platform, deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, grades, observationFilter, hideVetoed, activeHrOnly, changedOnly,
                freshOnly, sortBy, page, size, industry, sourceKeyword, trackerFilter, trackId, null
        );
    }

    public RecommendationPagedResult listPlatformRecommendations(
            String platform,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter, // DEFAULT / ACTIVE_ONLY / ALL / UNSEEN_ONLY / IGNORED_ONLY
            boolean hideVetoed,
            boolean activeHrOnly,
            boolean changedOnly,
            boolean freshOnly,
            String sortBy,            // score / latest / salary / ai_score
            int page,
            int size,
            String industry,
            String sourceKeyword,
            String trackerFilter,     // ALL / TRACKED / INTERVIEW / OFFER / 具体阶段
            Long trackId,             // null = 全部岗位聚合（每岗取最高分轨道）；非空 = 仅看该轨道
            String sourceFilter       // ALL / KEYWORD_SEARCH / PLATFORM_EXPECT_FEED / PLATFORM_FAVORITE
    ) {
        return listPlatformRecommendations(
                platform, deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, grades, observationFilter, hideVetoed, activeHrOnly, changedOnly,
                freshOnly, sortBy, page, size, industry, sourceKeyword, trackerFilter, trackId, sourceFilter,
                null, null, null, false, null
        );
    }

    public RecommendationPagedResult listPlatformRecommendations(
            String platform,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            List<String> grades,
            String observationFilter,
            boolean hideVetoed,
            boolean activeHrOnly,
            boolean changedOnly,
            boolean freshOnly,
            String sortBy,
            int page,
            int size,
            String industry,
            String sourceKeyword,
            String trackerFilter,
            Long trackId,
            String sourceFilter,
            String recruitmentType,
            String entryType,
            String majorFilter,
            boolean unexpiredOnly,
            GeoLocationService.GeoPoint distanceOrigin
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        if (page <= 0) page = 1;
        if (size <= 0) size = 20;

        String effectiveSort = (sortBy == null || sortBy.isBlank()) ? "score" : sortBy.trim().toLowerCase(Locale.ROOT);
        boolean requestedDistanceSort = "distance".equals(effectiveSort)
                && geoLocationService != null
                && !ScoringModels.PLATFORM_WPIN.equals(normPlatform);
        boolean explicitInvalidOrigin = requestedDistanceSort
                && distanceOrigin != null
                && !isValidDistanceOrigin(distanceOrigin);
        if (explicitInvalidOrigin || ("distance".equals(effectiveSort) && !requestedDistanceSort)) {
            requestedDistanceSort = false;
            effectiveSort = "score";
        }

        Long requestedTrackId = (trackId != null && trackId > 0) ? trackId : null;
        long defaultTrackId = jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
        long effectiveScoreTrackId = requestedTrackId != null ? requestedTrackId : defaultTrackId;

        List<com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto> allTrackDtos =
                jobTrackService != null ? jobTrackService.listTracks(normPlatform) : Collections.emptyList();
        Map<Long, com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto> trackDtoById = new LinkedHashMap<>();
        for (var td : allTrackDtos) {
            if (td.getId() != null) trackDtoById.put(td.getId(), td);
        }

        PreferenceProfileDto profile = (requestedTrackId != null && jobTrackService != null)
                ? jobTrackService.getProfileForTrack(requestedTrackId)
                : preferenceProfileService.getOrCreateActiveProfile();

        GeoLocationService.GeoPoint resolvedOriginPoint = null;
        CommuteOriginSummaryDto resolvedOriginSummary = null;
        if (requestedDistanceSort) {
            if (distanceOrigin != null) {
                resolvedOriginPoint = distanceOrigin;
            } else {
                GeoLocationService.EffectiveCommuteOrigin effectiveOrigin =
                        geoLocationService.resolveEffectiveCommuteOrigin(location, profile);
                if (effectiveOrigin != null && isValidDistanceOrigin(effectiveOrigin.toGeoPoint())) {
                    resolvedOriginPoint = effectiveOrigin.toGeoPoint();
                    resolvedOriginSummary = effectiveOrigin.toSummaryDto();
                }
            }
        }
        boolean distanceSort = resolvedOriginPoint != null;
        if ("distance".equals(effectiveSort) && !distanceSort) {
            effectiveSort = "score";
        }
        var geoCache = distanceSort ? geoLocationService.loadAllCache() : Map.<String, GeoLocationService.GeoCacheRecord>of();
        List<BossJobDataEntity> allJobsRaw = MarketInsightService.deduplicateByJobKey(loadPlatformJobs(normPlatform));
        Map<Long, List<String>> trackKeywords = jobTrackService != null ? jobTrackService.trackKeywordsById() : Map.of();
        List<BossJobDataEntity> scoreableJobs = allJobsRaw.stream()
                .filter(job -> JobTrackService.matchingTrackIds(job, defaultTrackId, trackKeywords).contains(effectiveScoreTrackId))
                .toList();
        List<BossJobDataEntity> allJobs = requestedTrackId != null ? scoreableJobs : allJobsRaw;

        // 拉取该平台全部轨道的评分快照，支持单轨精准过滤与「全部岗位」最高分轨道徽章
        Map<String, List<JobEvaluationEntity>> allTrackPreByKey = loadAllTrackEvaluationsByStage(normPlatform, ScoringModels.STAGE_PRE_SCREEN);
        Map<String, List<JobEvaluationEntity>> allTrackAiByKey = loadAllTrackEvaluationsByStage(normPlatform, ScoringModels.STAGE_AI_DEEP);
        Map<String, JobEvaluationEntity> preMap = extractTrackMap(allTrackPreByKey, effectiveScoreTrackId);
        Map<String, JobEvaluationEntity> aiMap = extractTrackMap(allTrackAiByKey, effectiveScoreTrackId);
        Map<String, com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto> trackerMap =
                applicationTrackerService != null ? applicationTrackerService.loadTrackerMap(normPlatform) : Collections.emptyMap();

        // Recover stale saved revisions after a restart; never fill new rows into an older snapshot.
        if (!scoreableJobs.isEmpty()) {
            if (hasOutdatedPreScreen(scoreableJobs, preMap, profile)) {
                PreScreenScoringService.RescoreSummary summary =
                        preScreenScoringService.rescoreJobsConsistent(normPlatform, profile, effectiveScoreTrackId);
                if (!summary.asyncInProgress()) {
                    allTrackPreByKey = loadAllTrackEvaluationsByStage(normPlatform, ScoringModels.STAGE_PRE_SCREEN);
                    preMap = extractTrackMap(allTrackPreByKey, effectiveScoreTrackId);
                }
            } else if (!preScreenScoringService.isRescoringInProgress(effectiveScoreTrackId) && hasMissingPreScreen(scoreableJobs, preMap)) {
                preScreenScoringService.rescoreMissingPreScreenOnly(normPlatform, profile, effectiveScoreTrackId);
                allTrackPreByKey = loadAllTrackEvaluationsByStage(normPlatform, ScoringModels.STAGE_PRE_SCREEN);
                preMap = extractTrackMap(allTrackPreByKey, effectiveScoreTrackId);
            }
        }

        int warnDays = profile.getUnseenWarnDays() != null ? profile.getUnseenWarnDays() : 7;
        int demoteDays = profile.getUnseenDemoteDays() != null ? profile.getUnseenDemoteDays() : 14;
        LocalDateTime now = LocalDateTime.now();

        Map<String, PreScreenScoringService.CompanyPeerStats> peerStatsMap =
                PreScreenScoringService.buildCompanyPeerStats(allJobs, demoteDays, now);
        Map<String, List<JobChangeItemDto>> recentChangesMap = jobChangeLogService != null
                ? jobChangeLogService.loadRecentChangesByJobKey(normPlatform, 14)
                : Collections.emptyMap();

        // 实时黑名单兜底：无论快照是否刚重算完毕，实时黑名单均立即生效，确保「隐藏红线岗」绝不放行
        boolean vetoBlacklistEnabled = profile.getHardVetoRules() == null || profile.getHardVetoRules().isVetoBlacklist();
        Set<String> liveBlackCompanies = vetoBlacklistEnabled ? loadBlackCompanies(normPlatform) : Collections.emptySet();
        Set<String> liveBlackJobs = vetoBlacklistEnabled ? loadBlackJobs(normPlatform) : Collections.emptySet();
        Set<String> liveBlackRecruiters = vetoBlacklistEnabled ? loadBlackRecruiters(normPlatform) : Collections.emptySet();

        long pendingScoreCount = countPendingPreScreen(scoreableJobs, preMap, profile);
        boolean rescoringInProgress = preScreenScoringService.isRescoringInProgress(effectiveScoreTrackId);
        boolean mixedScores = hasMixedPublishedVersions(scoreableJobs, preMap);

        String obsFilter = (observationFilter == null || observationFilter.isBlank())
                ? "DEFAULT" : observationFilter.trim().toUpperCase(Locale.ROOT);
        String normTrackerFilter = (trackerFilter == null || trackerFilter.isBlank() || "ALL".equalsIgnoreCase(trackerFilter.trim()))
                ? "" : trackerFilter.trim().toUpperCase(Locale.ROOT);
        Set<String> gradeSet = grades == null ? Collections.emptySet()
                : grades.stream().map(g -> g.trim().toUpperCase(Locale.ROOT)).collect(java.util.stream.Collectors.toSet());

        // 基础属性过滤后的全局计数（便于前端展示各等级/未见/忽略/投后跟进计数）
        Map<String, Long> gradeCounts = new LinkedHashMap<>();
        for (String g : List.of("S", "A", "B", "C", "D")) {
            gradeCounts.put(g, 0L);
        }
        long unseenCount = 0L;
        long ignoredCount = 0L;
        long aiDeepCount = 0L;
        long trackedCount = 0L;
        long interviewingCount = 0L;
        long offerCount = 0L;

        // 基础属性筛选后的集合（先按行业/薪资/地点等过滤，来源胶囊计数放在观测视角与红线过滤之后以保证与列表总数 100% 口径一致）
        List<BossJobDataEntity> baseFilteredJobs = new ArrayList<>();
        Map<String, Long> sourceCounts = new LinkedHashMap<>();
        sourceCounts.put(com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH, 0L);
        sourceCounts.put(com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED, 0L);
        sourceCounts.put(com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_FAVORITE, 0L);
        for (BossJobDataEntity job : allJobs) {
            if (!matchesIndustry(job, industry) || !matchesBaseFilters(job, deliveryStatuses, location, experience, degree, minK, maxK, keyword, filterHeadhunter)) {
                continue;
            }
            if (!matchesSoeFilters(job, recruitmentType, entryType, majorFilter, unexpiredOnly, now)) {
                continue;
            }
            baseFilteredJobs.add(job);
        }
        List<com.zeqi.application.scoring.dto.MarketInsightModels.NameCount> sourceKeywordCounts =
                buildSourceKeywordCounts(baseFilteredJobs);

        List<RecommendationItemDto> matched = new ArrayList<>();
        for (BossJobDataEntity job : baseFilteredJobs) {
            if (!BossService.matchesSourceKeyword(job, sourceKeyword)) {
                continue;
            }

            String jobKey = BossService.buildBossJobKey(job);
            List<Long> matchedTrackIds = JobTrackService.matchingTrackIds(job, defaultTrackId, trackKeywords);
            List<JobEvaluationEntity> jobTrackPres = allTrackPreByKey.getOrDefault(jobKey, Collections.emptyList());
            List<JobEvaluationEntity> jobTrackAis = allTrackAiByKey.getOrDefault(jobKey, Collections.emptyList());
            List<com.zeqi.application.scoring.dto.JobTrackModels.TrackScoreSummaryDto> trackSummaries =
                    buildTrackScoreSummaries(matchedTrackIds, jobTrackPres, jobTrackAis, trackDtoById, defaultTrackId);

            JobEvaluationEntity pre;
            JobEvaluationEntity ai;
            Long bestTrackId = effectiveScoreTrackId;
            if (requestedTrackId != null) {
                pre = preMap.get(jobKey);
                ai = aiMap.get(jobKey);
                bestTrackId = requestedTrackId;
            } else {
                pre = pickBestTrackEvaluation(jobTrackPres, matchedTrackIds, defaultTrackId);
                bestTrackId = pre != null ? Long.valueOf(evaluationTrackId(pre, defaultTrackId))
                        : matchedTrackIds.isEmpty() ? null : matchedTrackIds.getFirst();
                ai = evaluationForTrack(jobTrackAis, bestTrackId, defaultTrackId);
            }
            var bestTrackDto = trackDtoById.get(bestTrackId);
            EvaluationSummaryDto preSummary = applyLiveBlacklistGuard(
                    toSummaryDto(pre), job, pre != null && PreScreenScoringService.PRE_SCREEN_VERSION.equals(pre.getPromptVersion()),
                    vetoBlacklistEnabled, liveBlackCompanies, liveBlackJobs, liveBlackRecruiters
            );
            if (requestedTrackId != null && mixedScores && preSummary != null && !preSummary.isVetoTriggered()) {
                preSummary = null;
            }

            // 动态推导有效观测状态：平台关闭最高优先，用户忽略独立保存，新鲜度按当前窗口实时生效
            boolean platformClosed = BossService.isPlatformClosed(job);
            boolean userIgnored = BossService.isUserIgnored(job);
            String obsStatus = BossService.resolveEffectiveObservationStatus(job, warnDays, now);
            boolean demotedByUnseen = isDemotedByUnseen(obsStatus, job.getLastSeenAt(), demoteDays, now);

            // 红线过滤（基于叠加了实时黑名单兜底的 preSummary）
            if (hideVetoed && preSummary != null && preSummary.isVetoTriggered()) {
                continue;
            }

            // 仅看近期活跃 HR 快捷筛选（与市场洞察大盘口径 100% 一致）
            if (activeHrOnly && !MarketInsightService.isActiveHrStatus(BossService.recentHrStatus(job, now))) {
                continue;
            }

            List<JobChangeItemDto> jobRecentChanges = recentChangesMap.getOrDefault(jobKey, Collections.emptyList());
            if (changedOnly && jobRecentChanges.isEmpty()) {
                continue;
            }

            if (freshOnly) {
                LocalDateTime discovered = job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt();
                boolean within7d = discovered != null && !discovered.isBefore(now.minusDays(7));
                boolean trueFresh = !BossService.isBaselineJob(job) || BossService.isPlatformMarkedFresh(job);
                if (!within7d || !trueFresh) continue;
            }

            boolean matchesSource = matchesSourceFilter(job, sourceFilter);

            boolean observationMatches = matchesObservationFilter(obsStatus, demotedByUnseen, obsFilter);
            com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto tracker = trackerMap.get(jobKey);

            // 统计当前观测视角与前置筛选下的「采集来源」胶囊计数（在应用 sourceFilter 之前统计，且与在招/已关闭口径 100% 一致）
            boolean visibleInCurrentView = !normTrackerFilter.isEmpty()
                    ? matchesTrackerFilter(tracker, normTrackerFilter)
                    : observationMatches;
            if (visibleInCurrentView) {
                String st = com.zeqi.application.scoring.platform.CanonicalJob.normalizeSourceType(job.getSourceType());
                if (com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED.equals(st)) {
                    sourceCounts.merge(com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED, 1L, Long::sum);
                } else if (com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH.equals(st)) {
                    sourceCounts.merge(com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH, 1L, Long::sum);
                }
                if (com.zeqi.application.scoring.platform.CanonicalJob.isPlatformFavorite(job.getIsPlatformFavorite(), st)) {
                    sourceCounts.merge(com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_FAVORITE, 1L, Long::sum);
                }
            }

            if (!matchesSource) {
                continue;
            }

            if (BossService.OBS_UNSEEN_RECENTLY.equals(obsStatus)) unseenCount++;
            if (userIgnored || platformClosed) ignoredCount++;
            if (ai != null) aiDeepCount++;

            if (!"DEFAULT".equals(obsFilter) && !observationMatches) continue;

            if (tracker != null) {
                String st = tracker.getStage() != null ? tracker.getStage().toUpperCase(Locale.ROOT) : "";
                if (ApplicationTrackerService.ACTIVE_STAGES.contains(st) || ApplicationTrackerService.STAGE_OFFER.equals(st)) {
                    trackedCount++;
                }
                if (ApplicationTrackerService.INTERVIEW_STAGES.contains(st)) {
                    interviewingCount++;
                }
                if (ApplicationTrackerService.STAGE_OFFER.equals(st)) {
                    offerCount++;
                }
            }

            // 投后漏斗筛选（用户显式查「跟进中 / 待面试 / Offer」时，DEFAULT 观测视图不隐藏已停招或未见老岗，防止已约面岗位因原贴关闭而消失）
            if (!normTrackerFilter.isEmpty()) {
                if (!matchesTrackerFilter(tracker, normTrackerFilter)) {
                    continue;
                }
            } else if (!observationMatches) {
                continue;
            }

            // 等级计数放在所有前置筛选（含仅活跃HR、隐藏红线、观测视角）之后，与列表总数 100% 实时联动
            if (preSummary != null && preSummary.getGrade() != null && gradeCounts.containsKey(preSummary.getGrade())) {
                gradeCounts.put(preSummary.getGrade(), gradeCounts.get(preSummary.getGrade()) + 1);
            }

            // 推荐等级过滤
            if (!gradeSet.isEmpty()) {
                String g = preSummary != null && preSummary.getGrade() != null ? preSummary.getGrade().toUpperCase(Locale.ROOT) : "";
                if (!gradeSet.contains(g)) continue;
            }

            // AI 深度视图时仅展示已跑过 AI 分析的岗位
            if ("ai_score".equalsIgnoreCase(sortBy) && ai == null) {
                continue;
            }

            BossService.SalaryInfo salaryInfo = BossService.parseSalary(job.getSalary());
            PreScreenScoringService.CompanyPeerStats peer = job.getCompanyName() != null
                    ? peerStatsMap.get(PreScreenScoringService.normalizeCompanyKey(job.getCompanyName()))
                    : null;

            Long observedDays = null;
            if (job.getFirstSeenAt() != null && job.getLastSeenAt() != null) {
                long diff = Duration.between(job.getFirstSeenAt(), job.getLastSeenAt()).toDays();
                observedDays = Math.max(1L, diff + 1L);
            }

            ResponseHeat heat = evaluateResponseHeat(job, observedDays, now);
            VacancyStage vacancyStage = evaluateVacancyStage(job, observedDays, now);

            RecommendationItemDto dto = RecommendationItemDto.builder()
                    .platform(normPlatform)
                    .id(job.getId())
                    .jobKey(jobKey)
                    .companyName(job.getCompanyName())
                    .jobName(job.getJobName())
                    .salary(job.getSalary())
                    .parsedSalaryMedianK(salaryInfo != null ? salaryInfo.medianK : null)
                    .location(job.getLocation())
                    .district(MarketInsightService.extractDistrict(job))
                    .experience(job.getExperience())
                    .degree(job.getDegree())
                    .hrName(job.getHrName())
                    .hrPosition(job.getHrPosition())
                    .hrStatusObservedAt(job.getHrStatusObservedAt())
                    .hrActiveStatus(job.getHrActiveStatus())
                    .deliveryStatus(job.getDeliveryStatus())
                    .jobUrl(job.getJobUrl())
                    .recruitmentStatus(job.getRecruitmentStatus())
                    .companyAddress(job.getCompanyAddress())
                    .industry(job.getIndustry())
                    .introduce(job.getIntroduce())
                    .financingStage(job.getFinancingStage())
                    .companyScale(job.getCompanyScale())
                    .jobDescription(job.getJobDescription())
                    .jobLabels(PreScreenScoringService.parseStringList(job.getJobLabels()))
                    .searchKeywords(BossService.parseSearchKeywords(job.getSearchKeywords()))
                    .sourceType(com.zeqi.application.scoring.platform.CanonicalJob.normalizeSourceType(job.getSourceType()))
                    .sourceExpectId(job.getSourceExpectId())
                    .sourceExpectLabel(job.getSourceExpectLabel())
                    .platformFavorite(com.zeqi.application.scoring.platform.CanonicalJob.isPlatformFavorite(
                            job.getIsPlatformFavorite(), job.getSourceType()))
                    .matchedTrackIds(matchedTrackIds)
                    .activeTrackId(requestedTrackId != null ? requestedTrackId : bestTrackId)
                    .bestTrackId(bestTrackId)
                    .bestTrackName(bestTrackDto != null ? bestTrackDto.getName() : null)
                    .bestTrackColor(bestTrackDto != null ? bestTrackDto.getColorTag() : null)
                    .trackScores(trackSummaries)
                    .createdAt(job.getCreatedAt())
                    .firstSeenAt(job.getFirstSeenAt())
                    .lastSeenAt(job.getLastSeenAt())
                    .lastDetailFetchedAt(job.getLastDetailFetchedAt())
                    .closedAt(job.getClosedAt())
                    .seenCount(job.getSeenCount())
                    .observationStatus(obsStatus)
                    .platformClosed(platformClosed)
                    .userIgnored(userIgnored)
                    .userArchived(BossService.isManuallyArchived(job))
                    .baseline(BossService.isBaselineJob(job))
                    .observedDays(observedDays)
                    .demotedByUnseen(demotedByUnseen)
                    .companyActiveJobCount(peer != null ? peer.activeCount() : 0)
                    .responseHeat(heat.code())
                    .responseHeatLabel(heat.label())
                    .vacancyStage(vacancyStage.code())
                    .vacancyStageLabel(vacancyStage.label())
                    .hasRecentChanges(!jobRecentChanges.isEmpty())
                    .recentChanges(jobRecentChanges.size() > 6 ? jobRecentChanges.subList(0, 6) : jobRecentChanges)
                    .preScreen(preSummary)
                    .aiDeep(toSummaryDto(ai))
                    .tracker(tracker)
                    .deadlineAt(job.getDeadlineAt())
                    .recruitmentType(job.getRecruitmentType())
                    .majorRequirements(job.getMajorRequirements())
                    .sourceSubPlatform(job.getSourceSubPlatform())
                    .officialDomain(job.getOfficialDomain())
                    .entryType(job.getEntryType())
                    .companyNature(job.getCompanyNature())
                    .companyTier(job.getCompanyTier())
                    .riskFlags(BossService.parseSearchKeywords(job.getRiskFlagsJson()))
                    .build();
            if (distanceSort) {
                setDistance(dto, job, resolvedOriginPoint, geoCache);
            }
            matched.add(dto);
        }

        matched.sort(buildComparator(effectiveSort));

        // 越界页码自动夹回最后一有效页，防止忽略末页最后一条后停留在空白页
        int total = matched.size();
        int maxPage = total == 0 ? 1 : (int) Math.ceil((double) total / size);
        int effectivePage = Math.min(page, maxPage);
        int from = Math.max(0, (effectivePage - 1) * size);
        int to = Math.min(total, from + size);
        List<RecommendationItemDto> pageItems = from >= to ? Collections.emptyList() : new ArrayList<>(matched.subList(from, to));

        // Phase 5-C：仅为最终返回的当前页条目附加跨平台同公司 / 同岗位关联提示，低开销防重复投递
        attachCrossPlatformMatches(normPlatform, pageItems);

        return RecommendationPagedResult.builder()
                .items(pageItems)
                .total(total)
                .page(effectivePage)
                .size(size)
                .sortBy(effectiveSort)
                .hasDistanceResults(distanceSort ? !matched.isEmpty() && matched.getFirst().getDistanceKm() != null : null)
                .distanceOrigin(resolvedOriginSummary)
                .gradeCounts(gradeCounts)
                .unseenCount(unseenCount)
                .ignoredCount(ignoredCount)
                .aiDeepCount(aiDeepCount)
                .trackedCount(trackedCount)
                .interviewingCount(interviewingCount)
                .offerCount(offerCount)
                .rescoringInProgress(rescoringInProgress)
                .pendingScoreCount(pendingScoreCount)
                .sourceKeywordCounts(sourceKeywordCounts)
                .sourceCounts(sourceCounts)
                .activeTrackId(requestedTrackId)
                .tracks(allTrackDtos)
                .build();
    }

    private static boolean matchesTrackerFilter(
            com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto tracker,
            String filter
    ) {
        if (tracker == null || tracker.getStage() == null) return false;
        String stage = tracker.getStage().trim().toUpperCase(Locale.ROOT);
        return switch (filter) {
            case "TRACKED" -> ApplicationTrackerService.ACTIVE_STAGES.contains(stage)
                    || ApplicationTrackerService.STAGE_OFFER.equals(stage);
            case "INTERVIEW" -> ApplicationTrackerService.INTERVIEW_STAGES.contains(stage);
            case "OFFER" -> ApplicationTrackerService.STAGE_OFFER.equals(stage);
            default -> filter.equals(stage);
        };
    }

    /**
     * 聚合每个「来源搜索词」覆盖的去重岗位数（降序排列）；若库内既有已标记词也有历史未标记岗位，则在末尾追加「未标记来源词」。
     */
    public static List<com.zeqi.application.scoring.dto.MarketInsightModels.NameCount> buildSourceKeywordCounts(
            List<BossJobDataEntity> jobs
    ) {
        if (jobs == null || jobs.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, String> displayByLower = new LinkedHashMap<>();
        Map<String, Integer> countsByLower = new LinkedHashMap<>();
        int untagged = 0;
        for (BossJobDataEntity job : jobs) {
            List<String> kws = BossService.parseSearchKeywords(job != null ? job.getSearchKeywords() : null);
            if (kws.isEmpty()) {
                untagged++;
                continue;
            }
            for (String kw : kws) {
                String lower = kw.toLowerCase(Locale.ROOT);
                displayByLower.putIfAbsent(lower, kw);
                countsByLower.merge(lower, 1, Integer::sum);
            }
        }
        List<com.zeqi.application.scoring.dto.MarketInsightModels.NameCount> list = new ArrayList<>();
        countsByLower.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .forEach(e -> list.add(new com.zeqi.application.scoring.dto.MarketInsightModels.NameCount(
                        displayByLower.get(e.getKey()), e.getValue())));
        if (untagged > 0 && !list.isEmpty()) {
            list.add(new com.zeqi.application.scoring.dto.MarketInsightModels.NameCount(
                    BossService.UNTAGGED_SOURCE_KEYWORD_LABEL, untagged));
        }
        return list;
    }

    /**
     * 按主键 ID 查询单条岗位完整推荐详情（供数据图表地图面板直达右侧 JD/评分抽屉）。
     */
    public RecommendationItemDto getRecommendationById(Long id) {
        return getRecommendationById(ScoringModels.PLATFORM_BOSS, id);
    }

    public RecommendationItemDto getRecommendationById(String platform, Long id) {
        return getRecommendationById(platform, id, null);
    }

    public RecommendationItemDto getRecommendationById(String platform, Long id, Long trackId) {
        if (id == null) return null;
        String normPlatform = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = loadPlatformJobById(normPlatform, id);
        if (job == null) return null;

        Long requestedTrackId = (trackId != null && trackId > 0) ? trackId : null;
        long defaultTrackId = jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
        Map<Long, List<String>> trackKeywords = jobTrackService != null ? jobTrackService.trackKeywordsById() : Map.of();
        List<Long> matchedTrackIds = JobTrackService.matchingTrackIds(job, defaultTrackId, trackKeywords);
        if (requestedTrackId != null && !matchedTrackIds.contains(requestedTrackId)) return null;

        PreferenceProfileDto profile = (requestedTrackId != null && jobTrackService != null)
                ? jobTrackService.getProfileForTrack(requestedTrackId)
                : preferenceProfileService.getOrCreateActiveProfile();
        List<BossJobDataEntity> allJobs = loadPlatformJobs(normPlatform);
        Map<String, List<JobEvaluationEntity>> allTrackPre = loadAllTrackEvaluationsByStage(normPlatform, ScoringModels.STAGE_PRE_SCREEN);
        Map<String, List<JobEvaluationEntity>> allTrackAi = loadAllTrackEvaluationsByStage(normPlatform, ScoringModels.STAGE_AI_DEEP);

        Map<Long, com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto> trackDtoById = new LinkedHashMap<>();
        if (jobTrackService != null) {
            for (var td : jobTrackService.listTracks(normPlatform)) {
                if (td.getId() != null) trackDtoById.put(td.getId(), td);
            }
        }

        int warnDays = profile.getUnseenWarnDays() != null ? profile.getUnseenWarnDays() : 7;
        int demoteDays = profile.getUnseenDemoteDays() != null ? profile.getUnseenDemoteDays() : 14;
        LocalDateTime now = LocalDateTime.now();

        Map<String, PreScreenScoringService.CompanyPeerStats> peerStatsMap =
                PreScreenScoringService.buildCompanyPeerStats(allJobs, demoteDays, now);

        boolean vetoBlacklistEnabled = profile.getHardVetoRules() == null || profile.getHardVetoRules().isVetoBlacklist();
        Set<String> liveBlackCompanies = vetoBlacklistEnabled ? loadBlackCompanies(normPlatform) : Collections.emptySet();
        Set<String> liveBlackJobs = vetoBlacklistEnabled ? loadBlackJobs(normPlatform) : Collections.emptySet();
        Set<String> liveBlackRecruiters = vetoBlacklistEnabled ? loadBlackRecruiters(normPlatform) : Collections.emptySet();

        String jobKey = BossService.buildBossJobKey(job);
        List<JobEvaluationEntity> jobTrackPres = allTrackPre.getOrDefault(jobKey, Collections.emptyList());
        List<JobEvaluationEntity> jobTrackAis = allTrackAi.getOrDefault(jobKey, Collections.emptyList());
        List<com.zeqi.application.scoring.dto.JobTrackModels.TrackScoreSummaryDto> trackSummaries =
                buildTrackScoreSummaries(matchedTrackIds, jobTrackPres, jobTrackAis, trackDtoById, defaultTrackId);
        JobEvaluationEntity pre = requestedTrackId != null
                ? evaluationForTrack(jobTrackPres, requestedTrackId, defaultTrackId)
                : pickBestTrackEvaluation(jobTrackPres, matchedTrackIds, defaultTrackId);
        Long bestTrackId = requestedTrackId != null ? requestedTrackId
                : pre != null ? Long.valueOf(evaluationTrackId(pre, defaultTrackId))
                : matchedTrackIds.isEmpty() ? null : matchedTrackIds.getFirst();
        JobEvaluationEntity ai = evaluationForTrack(jobTrackAis, bestTrackId, defaultTrackId);
        var bestTrackDto = trackDtoById.get(bestTrackId);
        EvaluationSummaryDto preSummary = applyLiveBlacklistGuard(
                toSummaryDto(pre),
                job,
                pre != null && PreScreenScoringService.PRE_SCREEN_VERSION.equals(pre.getPromptVersion()),
                vetoBlacklistEnabled,
                liveBlackCompanies,
                liveBlackJobs,
                liveBlackRecruiters
        );

        boolean platformClosed = BossService.isPlatformClosed(job);
        boolean userIgnored = BossService.isUserIgnored(job);
        String obsStatus = BossService.resolveEffectiveObservationStatus(job, warnDays, now);
        boolean demotedByUnseen = isDemotedByUnseen(obsStatus, job.getLastSeenAt(), demoteDays, now);

        BossService.SalaryInfo salaryInfo = BossService.parseSalary(job.getSalary());
        PreScreenScoringService.CompanyPeerStats peer = job.getCompanyName() != null
                ? peerStatsMap.get(PreScreenScoringService.normalizeCompanyKey(job.getCompanyName()))
                : null;
        Long observedDays = null;
        if (job.getFirstSeenAt() != null && job.getLastSeenAt() != null) {
            long diff = Duration.between(job.getFirstSeenAt(), job.getLastSeenAt()).toDays();
            observedDays = Math.max(1L, diff + 1L);
        }
        ResponseHeat heat = evaluateResponseHeat(job, observedDays, now);
        VacancyStage vacancyStage = evaluateVacancyStage(job, observedDays, now);
        List<JobChangeItemDto> changeHistory = jobChangeLogService != null
                ? jobChangeLogService.loadChangesForJob(normPlatform, jobKey, 20)
                : Collections.emptyList();

        RecommendationItemDto dto = RecommendationItemDto.builder()
                .platform(normPlatform)
                .id(job.getId())
                .jobKey(jobKey)
                .companyName(job.getCompanyName())
                .jobName(job.getJobName())
                .salary(job.getSalary())
                .parsedSalaryMedianK(salaryInfo != null ? salaryInfo.medianK : null)
                .location(job.getLocation())
                .district(MarketInsightService.extractDistrict(job))
                .experience(job.getExperience())
                .degree(job.getDegree())
                .hrName(job.getHrName())
                .hrPosition(job.getHrPosition())
                .hrStatusObservedAt(job.getHrStatusObservedAt())
                .hrActiveStatus(job.getHrActiveStatus())
                .deliveryStatus(job.getDeliveryStatus())
                .jobUrl(job.getJobUrl())
                .recruitmentStatus(job.getRecruitmentStatus())
                .companyAddress(job.getCompanyAddress())
                .industry(job.getIndustry())
                .introduce(job.getIntroduce())
                .financingStage(job.getFinancingStage())
                .companyScale(job.getCompanyScale())
                .jobDescription(job.getJobDescription())
                .jobLabels(PreScreenScoringService.parseStringList(job.getJobLabels()))
                .matchedTrackIds(matchedTrackIds)
                .activeTrackId(bestTrackId)
                .bestTrackId(bestTrackId)
                .bestTrackName(bestTrackDto != null ? bestTrackDto.getName() : null)
                .bestTrackColor(bestTrackDto != null ? bestTrackDto.getColorTag() : null)
                .trackScores(trackSummaries)
                .searchKeywords(BossService.parseSearchKeywords(job.getSearchKeywords()))
                .sourceType(com.zeqi.application.scoring.platform.CanonicalJob.normalizeSourceType(job.getSourceType()))
                .sourceExpectId(job.getSourceExpectId())
                .sourceExpectLabel(job.getSourceExpectLabel())
                .platformFavorite(com.zeqi.application.scoring.platform.CanonicalJob.isPlatformFavorite(
                        job.getIsPlatformFavorite(), job.getSourceType()))
                .createdAt(job.getCreatedAt())
                .firstSeenAt(job.getFirstSeenAt())
                .lastSeenAt(job.getLastSeenAt())
                .lastDetailFetchedAt(job.getLastDetailFetchedAt())
                .closedAt(job.getClosedAt())
                .seenCount(job.getSeenCount())
                .observationStatus(obsStatus)
                .platformClosed(platformClosed)
                .userIgnored(userIgnored)
                .userArchived(BossService.isManuallyArchived(job))
                .baseline(BossService.isBaselineJob(job))
                .observedDays(observedDays)
                .demotedByUnseen(demotedByUnseen)
                .companyActiveJobCount(peer != null ? peer.activeCount() : 0)
                .responseHeat(heat.code())
                .responseHeatLabel(heat.label())
                .vacancyStage(vacancyStage.code())
                .vacancyStageLabel(vacancyStage.label())
                .hasRecentChanges(!changeHistory.isEmpty())
                .recentChanges(changeHistory)
                .preScreen(preSummary)
                .aiDeep(toSummaryDto(ai))
                .tracker(applicationTrackerService != null ? applicationTrackerService.getTrackerByJobKey(normPlatform, jobKey) : null)
                .deadlineAt(job.getDeadlineAt())
                .recruitmentType(job.getRecruitmentType())
                .majorRequirements(job.getMajorRequirements())
                .sourceSubPlatform(job.getSourceSubPlatform())
                .officialDomain(job.getOfficialDomain())
                .entryType(job.getEntryType())
                .companyNature(job.getCompanyNature())
                .companyTier(job.getCompanyTier())
                .riskFlags(BossService.parseSearchKeywords(job.getRiskFlagsJson()))
                .build();
        attachCrossPlatformMatches(normPlatform, List.of(dto));
        return dto;
    }

    private record PeerJobRecord(
            String platform,
            String platformLabel,
            Long sourceRowId,
            String jobName,
            String normalizedTitle,
            String salary,
            String deliveryStatus
    ) {}

    /**
     * 为当前页岗位附加跨平台同公司 / 同岗位关联提示（跳过当前平台自身，仅保留最相关的同岗/已投/同社线索）。
     */
    private void attachCrossPlatformMatches(String currentPlatform, List<RecommendationItemDto> items) {
        if (adapterRegistry == null || items == null || items.isEmpty()) {
            return;
        }
        Set<String> targetCompanyKeys = new HashSet<>();
        for (RecommendationItemDto item : items) {
            if (item == null || item.getCompanyName() == null) continue;
            String key = normalizeCrossPlatformCompanyKey(item.getCompanyName());
            if (key.length() >= 2) {
                targetCompanyKeys.add(key);
            }
        }
        if (targetCompanyKeys.isEmpty()) {
            return;
        }

        Map<String, List<PeerJobRecord>> peersByCompany = new HashMap<>();
        for (String otherPlatform : ScoringModels.ALL_PLATFORMS) {
            if (otherPlatform.equals(currentPlatform) || adapterRegistry.find(otherPlatform).isEmpty()) {
                continue;
            }
            List<BossJobDataEntity> peerRows;
            try {
                peerRows = MarketInsightService.deduplicateByJobKey(adapterRegistry.listScoringViews(otherPlatform));
            } catch (Exception e) {
                log.debug("读取跨平台关联岗位失败 (platform={}): {}", otherPlatform, e.getMessage());
                continue;
            }
            String shortLabel = ScoringModels.platformShortLabel(otherPlatform);
            for (BossJobDataEntity row : peerRows) {
                if (row == null || row.getCompanyName() == null) continue;
                boolean delivered = "已投递".equals(row.getDeliveryStatus());
                if (!delivered && (BossService.isPlatformClosed(row) || BossService.isUserIgnored(row))) {
                    continue;
                }
                String companyKey = normalizeCrossPlatformCompanyKey(row.getCompanyName());
                if (!targetCompanyKeys.contains(companyKey)) {
                    continue;
                }
                peersByCompany.computeIfAbsent(companyKey, k -> new ArrayList<>())
                        .add(new PeerJobRecord(
                                otherPlatform,
                                shortLabel,
                                row.getId(),
                                row.getJobName(),
                                normalizeJobTitleForCrossMatch(row.getJobName()),
                                row.getSalary(),
                                row.getDeliveryStatus()
                        ));
            }
        }
        if (peersByCompany.isEmpty()) {
            return;
        }

        for (RecommendationItemDto item : items) {
            if (item == null || item.getCompanyName() == null) continue;
            String companyKey = normalizeCrossPlatformCompanyKey(item.getCompanyName());
            List<PeerJobRecord> peers = peersByCompany.get(companyKey);
            if (peers == null || peers.isEmpty()) continue;

            String itemNormTitle = normalizeJobTitleForCrossMatch(item.getJobName());
            // 每个外部平台只挑选最关键的 1 条关联记录：同岗+已投 > 同岗 > 已投 > 同社在招
            Map<String, CrossPlatformJobRef> bestByPlatform = new LinkedHashMap<>();
            Map<String, Integer> rankByPlatform = new HashMap<>();
            for (PeerJobRecord peer : peers) {
                boolean sameRole = isNormalizedSameRole(itemNormTitle, peer.normalizedTitle());
                boolean delivered = "已投递".equals(peer.deliveryStatus());
                int score = (sameRole ? 4 : 0) + (delivered ? 2 : 0) + 1;
                Integer existingRank = rankByPlatform.get(peer.platform());
                if (existingRank == null || score > existingRank) {
                    rankByPlatform.put(peer.platform(), score);
                    bestByPlatform.put(peer.platform(), CrossPlatformJobRef.builder()
                            .platform(peer.platform())
                            .platformLabel(peer.platformLabel())
                            .sourceRowId(peer.sourceRowId())
                            .jobName(peer.jobName())
                            .salary(peer.salary())
                            .deliveryStatus(peer.deliveryStatus())
                            .sameRole(sameRole)
                            .build());
                }
            }

            List<CrossPlatformJobRef> sorted = new ArrayList<>(bestByPlatform.values());
            sorted.sort(Comparator
                    .comparing((CrossPlatformJobRef r) -> !r.isSameRole())
                    .thenComparing((CrossPlatformJobRef r) -> !"已投递".equals(r.getDeliveryStatus()))
                    .thenComparing(CrossPlatformJobRef::getPlatform));
            item.setCrossPlatformMatches(sorted);
        }
    }

    private static final List<String> ROLE_GENERIC_MODIFIERS = List.of(
            "软件开发工程师", "开发工程师", "研发工程师", "软件工程师", "系统工程师", "技术工程师", "工程师",
            "开发人员", "研发人员", "研发专家", "开发专家", "技术专家", "架构师", "开发", "研发",
            "资深", "高级", "中级", "初级", "首席", "主管", "经理", "专员", "顾问", "总监", "助理", "实习生",
            "团队负责人", "负责人", "组长", "岗位", "职位", "岗",
            "senior", "junior", "staff", "principal", "lead", "leader", "engineer", "developer", "manager"
    );

    private static final List<String> EXCLUSIVE_DISCIPLINES = List.of(
            "前端", "后端", "服务端", "测试", "运维", "算法", "产品", "设计", "销售", "运营", "人事", "财务", "法务", "客服"
    );

    private static final java.util.regex.Pattern ASCII_TECH_TOKEN =
            java.util.regex.Pattern.compile("[a-z][a-z0-9+#.-]{1,15}");

    private static final List<String> COMPANY_LEGAL_SUFFIXES = List.of(
            "有限责任公司", "股份有限公司", "集团有限公司", "有限公司", "集团公司", "股份有限公司分公司",
            "总公司", "分公司", "集团", "控股", "公司", "工作室", "办事处",
            "co.,ltd.", "co.ltd.", "co.,ltd", "coltd", "ltd", "inc"
    );

    /**
     * 跨平台公司名标准化（剥离括号地域与工商尾缀，解决 Boss 显示简称「星辰科技」而智联/51job 显示「星辰科技有限公司」的匹配断层）。
     */
    public static String normalizeCrossPlatformCompanyKey(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[（(【\\[][^）)】\\]]*[）)】\\]]", "")
                .replaceAll("[\\s·•・\\-_.,，。/]+", "");
        boolean stripped;
        do {
            stripped = false;
            for (String suffix : COMPANY_LEGAL_SUFFIXES) {
                if (s.endsWith(suffix) && s.length() - suffix.length() >= 2) {
                    s = s.substring(0, s.length() - suffix.length());
                    stripped = true;
                    break;
                }
            }
        } while (stripped);
        return s.trim();
    }

    public static boolean isSameRoleTitle(String titleA, String titleB) {
        return isNormalizedSameRole(normalizeJobTitleForCrossMatch(titleA), normalizeJobTitleForCrossMatch(titleB));
    }

    private static String normalizeJobTitleForCrossMatch(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String stripped = raw.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[（(【\\[][^）)】\\]]*[）)】\\]]", "")
                .replaceAll("[^\\p{IsHan}a-z0-9+#]+", "");
        return stripped.trim();
    }

    private static String stripGenericRoleWords(String normalized) {
        String s = normalized;
        for (String w : ROLE_GENERIC_MODIFIERS) {
            s = s.replace(w, "");
        }
        return s.trim();
    }

    private static Set<String> extractAsciiTokens(String s) {
        Set<String> tokens = new HashSet<>();
        java.util.regex.Matcher m = ASCII_TECH_TOKEN.matcher(s);
        while (m.find()) {
            String tok = m.group();
            if (!"sr".equals(tok) && !"jr".equals(tok) && !"it".equals(tok)) {
                tokens.add(tok);
            }
        }
        return tokens;
    }

    private static Set<String> extractDisciplines(String s) {
        Set<String> found = new HashSet<>();
        for (String d : EXCLUSIVE_DISCIPLINES) {
            if (s.contains(d)) {
                found.add("服务端".equals(d) ? "后端" : d);
            }
        }
        return found;
    }

    private static boolean isNormalizedSameRole(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;

        // 1. 互斥职能方向直接判不同岗（如前端 vs 后端、研发 vs 测试/产品/运维）
        Set<String> discA = extractDisciplines(a);
        Set<String> discB = extractDisciplines(b);
        if (!discA.isEmpty() && !discB.isEmpty() && Collections.disjoint(discA, discB)) {
            return false;
        }

        // 2. 剥离通用职级与岗位后缀，比较核心角色主题（避免「开发工程师」公共尾缀导致跨职能误判）
        String coreA = stripGenericRoleWords(a);
        String coreB = stripGenericRoleWords(b);

        Set<String> techA = extractAsciiTokens(coreA);
        Set<String> techB = extractAsciiTokens(coreB);
        if (!techA.isEmpty() && !techB.isEmpty() && Collections.disjoint(techA, techB)) {
            return false;
        }

        if (!coreA.isEmpty() && !coreB.isEmpty()) {
            if (coreA.equals(coreB)) return true;
            int minCore = Math.min(coreA.length(), coreB.length());
            if (minCore >= 2 && (coreA.contains(coreB) || coreB.contains(coreA))) {
                return true;
            }
            if (minCore >= 2) {
                Set<String> bgA = toBigrams(coreA);
                Set<String> bgB = toBigrams(coreB);
                if (!bgA.isEmpty() && !bgB.isEmpty()) {
                    int inter = 0;
                    for (String bg : bgA) {
                        if (bgB.contains(bg)) inter++;
                    }
                    double dice = (2.0 * inter) / (bgA.size() + bgB.size());
                    return dice >= 0.65;
                }
            }
            return false;
        }

        // 3. 剥离后无核心词（如纯「软件开发工程师」vs「软件研发工程师」）时回退全文高阈值比对
        int minLen = Math.min(a.length(), b.length());
        if (minLen < 2) return false;
        Set<String> bigramsA = toBigrams(a);
        Set<String> bigramsB = toBigrams(b);
        if (bigramsA.isEmpty() || bigramsB.isEmpty()) return false;
        int intersection = 0;
        for (String bg : bigramsA) {
            if (bigramsB.contains(bg)) intersection++;
        }
        double dice = (2.0 * intersection) / (bigramsA.size() + bigramsB.size());
        return dice >= 0.75;
    }

    private static Set<String> toBigrams(String s) {
        Set<String> set = new HashSet<>();
        for (int i = 0; i < s.length() - 1; i++) {
            set.add(s.substring(i, i + 2));
        }
        return set;
    }

    private void setDistance(RecommendationItemDto item, BossJobDataEntity job, GeoLocationService.GeoPoint origin,
                             Map<String, GeoLocationService.GeoCacheRecord> geoCache) {
        if (PreScreenScoringService.isExplicitlyFullRemote(job)) {
            item.setDistanceNotApplicable(true);
            return;
        }
        GeoLocationService.ResolvedGeo geo = geoLocationService.resolveForJob(job, geoCache);
        if (geo.hasCoordinate() && GeoLocationService.PRECISION_EXACT.equals(geo.precision())) {
            item.setDistanceKm(straightLineKm(origin, geo));
        }
    }

    private static boolean isValidDistanceOrigin(GeoLocationService.GeoPoint origin) {
        return origin != null && Double.isFinite(origin.lng()) && Math.abs(origin.lng()) <= 180
                && Double.isFinite(origin.lat()) && Math.abs(origin.lat()) <= 90;
    }

    private static double straightLineKm(GeoLocationService.GeoPoint origin, GeoLocationService.ResolvedGeo workplace) {
        return GeoLocationService.straightLineKm(origin.lng(), origin.lat(), workplace.longitude(), workplace.latitude());
    }

    private Comparator<RecommendationItemDto> buildComparator(String sortBy) {
        Comparator<RecommendationItemDto> byCreatedDesc = Comparator.comparing(
                RecommendationItemDto::getCreatedAt,
                Comparator.nullsLast(Comparator.reverseOrder())
        );
        Comparator<RecommendationItemDto> byRuleScore = Comparator.comparing(RecommendationItemDto::isDemotedByUnseen)
                .thenComparing(it -> it.getPreScreen() != null && it.getPreScreen().isVetoTriggered())
                .thenComparing(
                        it -> it.getPreScreen() != null ? it.getPreScreen().getTotalScore() : null,
                        Comparator.nullsLast(Comparator.reverseOrder())
                )
                .thenComparing(byCreatedDesc);

        return switch (sortBy) {
            case "distance" -> Comparator.comparing(
                    RecommendationItemDto::getDistanceKm, Comparator.nullsLast(Comparator.naturalOrder())
            ).thenComparing(byRuleScore)
                    .thenComparing(RecommendationItemDto::getJobKey, Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(RecommendationItemDto::getId, Comparator.nullsLast(Comparator.naturalOrder()));
            case "latest" -> byCreatedDesc;
            case "freshness" -> Comparator.comparing(RecommendationItemDto::isDemotedByUnseen)
                    .thenComparing(it -> it.getPreScreen() != null && it.getPreScreen().isVetoTriggered())
                    .thenComparing(
                            (RecommendationItemDto it) -> extractDimensionScore(it, ScoringModels.DIM_JOB_FRESHNESS),
                            Comparator.nullsLast(Comparator.reverseOrder())
                    )
                    .thenComparing(
                            (RecommendationItemDto it) -> it.getPreScreen() != null ? it.getPreScreen().getTotalScore() : null,
                            Comparator.nullsLast(Comparator.reverseOrder())
                    )
                    .thenComparing(byCreatedDesc);
            case "salary" -> Comparator.comparing(
                    RecommendationItemDto::getParsedSalaryMedianK,
                    Comparator.nullsLast(Comparator.reverseOrder())
            ).thenComparing(byCreatedDesc);
            case "ai_score" -> Comparator.comparing(
                    (RecommendationItemDto it) -> it.getAiDeep() != null ? it.getAiDeep().getTotalScore() : null,
                    Comparator.nullsLast(Comparator.reverseOrder())
            ).thenComparing(byCreatedDesc);
            case "deadline" -> {
                LocalDateTime refNow = LocalDateTime.now();
                yield Comparator
                        .comparing((RecommendationItemDto it) -> it.getDeadlineAt() == null || it.getDeadlineAt().isBefore(refNow))
                        .thenComparing(RecommendationItemDto::getDeadlineAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(byCreatedDesc);
            }
            default -> byRuleScore;
        };
    }

    private static Double extractDimensionScore(RecommendationItemDto it, String dimKey) {
        if (it == null || it.getPreScreen() == null || it.getPreScreen().getDimensions() == null) return null;
        DimensionScore ds = it.getPreScreen().getDimensions().get(dimKey);
        return ds != null && ScoringModels.STATUS_SCORED.equals(ds.getStatus()) ? ds.getScore() : null;
    }

    static boolean matchesIndustry(BossJobDataEntity job, String industry) {
        return industry == null || industry.isBlank()
                || industry.trim().equalsIgnoreCase(industryLabel(job.getIndustry()));
    }

    /**
     * 央国企专属轻量过滤（校社招、岗位/公告、未截止、专业大类且自动包含「专业不限」）。
     */
    static boolean matchesSoeFilters(
            BossJobDataEntity job,
            String recruitmentType,
            String entryType,
            String majorFilter,
            boolean unexpiredOnly,
            LocalDateTime now
    ) {
        if (job == null) return false;
        if (recruitmentType != null && !recruitmentType.isBlank() && !"ALL".equalsIgnoreCase(recruitmentType.trim())) {
            String target = recruitmentType.trim().toUpperCase(Locale.ROOT);
            String actual = job.getRecruitmentType() != null ? job.getRecruitmentType().trim().toUpperCase(Locale.ROOT) : "";
            if (!target.equals(actual)) return false;
        }
        if (entryType != null && !entryType.isBlank() && !"ALL".equalsIgnoreCase(entryType.trim())) {
            String target = entryType.trim().toUpperCase(Locale.ROOT);
            String actual = job.getEntryType() != null && !job.getEntryType().isBlank()
                    ? job.getEntryType().trim().toUpperCase(Locale.ROOT) : "JOB";
            if (!target.equals(actual)) return false;
        }
        if (unexpiredOnly && job.getDeadlineAt() != null && now != null && job.getDeadlineAt().isBefore(now)) {
            return false;
        }
        if (majorFilter != null && !majorFilter.isBlank()) {
            String jobMajor = job.getMajorRequirements() != null ? job.getMajorRequirements().trim() : "";
            // 自动包含「专业不限」或未写明专业限制的岗位，不误杀宽口径好岗
            if (jobMajor.isEmpty() || jobMajor.contains("不限")) {
                return true;
            }
            String q = majorFilter.trim().toLowerCase(Locale.ROOT);
            String stem = q.replaceAll("(相关专业|专业|大类|类)$", "").trim();
            String searchKey = stem.length() >= 2 ? stem : q;
            if (!jobMajor.toLowerCase(Locale.ROOT).contains(searchKey)) {
                return false;
            }
        }
        return true;
    }

    static String industryLabel(String industry) {
        return industry == null || industry.isBlank() ? "未标注行业" : industry.trim();
    }

    /**
     * T-18（P2）：统一来源通道过滤（与 MarketInsightService 共用 100% 一致口径）：
     * - ALL / 空：全部来源；
     * - KEYWORD_SEARCH：关键词搜索样本（含历史存量）；
     * - PLATFORM_EXPECT_FEED：平台自选求职期望推荐流；
     * - PLATFORM_FAVORITE：平台收藏/感兴趣（含先经搜索/推荐入库后在 App 收藏的岗位）。
     */
    public static boolean matchesSourceFilter(BossJobDataEntity job, String sourceFilter) {
        if (job == null) return false;
        String norm = normalizeSourceFilter(sourceFilter);
        if ("ALL".equals(norm)) return true;
        String st = com.zeqi.application.scoring.platform.CanonicalJob.normalizeSourceType(job.getSourceType());
        if (com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_FAVORITE.equals(norm)) {
            return com.zeqi.application.scoring.platform.CanonicalJob.isPlatformFavorite(job.getIsPlatformFavorite(), st);
        }
        return norm.equals(st);
    }

    public static String normalizeSourceFilter(String sourceFilter) {
        if (sourceFilter == null || sourceFilter.isBlank()) return "ALL";
        String upper = sourceFilter.trim().toUpperCase(Locale.ROOT);
        if (com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH.equals(upper)) {
            return com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH;
        }
        if (com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED.equals(upper)) {
            return com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED;
        }
        if (com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_FAVORITE.equals(upper)) {
            return com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_FAVORITE;
        }
        return "ALL";
    }

    public static boolean matchesBaseFilters(
            BossJobDataEntity job,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter
    ) {
        if (deliveryStatuses != null && !deliveryStatuses.isEmpty()) {
            if (!deliveryStatuses.contains(job.getDeliveryStatus())) return false;
        }
        if (location != null && !location.isBlank()) {
            String loc = job.getLocation() != null ? job.getLocation() : "";
            String addr = job.getCompanyAddress() != null ? job.getCompanyAddress() : "";
            String requested = location.trim();
            if (!loc.contains(requested) && !addr.contains(requested)) {
                String[] scope = requested.split("·", 2);
                String city = GeoLocationService.extractCity(loc, addr);
                if (scope.length != 2 || !GeoLocationService.normalizeCityName(scope[0]).equals(city)
                        || (!loc.contains(scope[1]) && !addr.contains(scope[1]))) return false;
            }
        }
        if (experience != null && !experience.isBlank()) {
            String expVal = job.getExperience() != null ? job.getExperience() : "";
            String req = experience.trim();
            if (!expVal.contains(req)) {
                String normReq = MarketInsightService.normalizeExperienceBucket(req);
                String normVal = MarketInsightService.normalizeExperienceBucket(expVal);
                if ("未标注".equals(normReq) || !normReq.equals(normVal)) return false;
            }
        }
        if (degree != null && !degree.isBlank()) {
            String degVal = job.getDegree() != null ? job.getDegree() : "";
            if (!degVal.contains(degree.trim())) return false;
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim().toLowerCase(Locale.ROOT);
            String c = job.getCompanyName() != null ? job.getCompanyName().toLowerCase(Locale.ROOT) : "";
            String j = job.getJobName() != null ? job.getJobName().toLowerCase(Locale.ROOT) : "";
            String h = job.getHrName() != null ? job.getHrName().toLowerCase(Locale.ROOT) : "";
            String hp = job.getHrPosition() != null ? job.getHrPosition().toLowerCase(Locale.ROOT) : "";
            String ind = job.getIndustry() != null ? job.getIndustry().toLowerCase(Locale.ROOT) : "";
            String labels = job.getJobLabels() != null ? job.getJobLabels().toLowerCase(Locale.ROOT) : "";
            String jd = job.getJobDescription() != null ? job.getJobDescription().toLowerCase(Locale.ROOT) : "";
            if (!c.contains(kw) && !j.contains(kw) && !h.contains(kw) && !hp.contains(kw)
                    && !ind.contains(kw) && !labels.contains(kw) && !jd.contains(kw)) {
                return false;
            }
        }
        if (filterHeadhunter) {
            String hp = job.getHrPosition() != null ? job.getHrPosition() : "";
            if (hp.contains("猎头") || hp.contains("獵頭")) return false;
        }
        if (minK != null || maxK != null) {
            BossService.SalaryInfo info = BossService.parseSalary(job.getSalary());
            if (info == null || info.medianK == null) return false;
            if (minK != null && info.medianK < minK) return false;
            if (maxK != null && info.medianK > maxK) return false;
        }
        return true;
    }

    private boolean matchesObservationFilter(String obsStatus, boolean demotedByUnseen, String obsFilter) {
        return switch (obsFilter) {
            case "ALL" -> true;
            case "ACTIVE_ONLY" -> BossService.OBS_ACTIVE.equals(obsStatus);
            case "UNSEEN_ONLY" -> BossService.OBS_UNSEEN_RECENTLY.equals(obsStatus);
            case "IGNORED_ONLY" -> BossService.OBS_IGNORED.equals(obsStatus) || BossService.OBS_CLOSED_CONFIRMED.equals(obsStatus);
            default -> // DEFAULT: 排除已忽略、已确认关闭及超过 demoteDays 沉降的未见岗
                    !BossService.OBS_IGNORED.equals(obsStatus)
                            && !BossService.OBS_CLOSED_CONFIRMED.equals(obsStatus)
                            && !demotedByUnseen;
        };
    }

    private boolean isDemotedByUnseen(String obsStatus, LocalDateTime lastSeenAt, int demoteDays, LocalDateTime now) {
        if (!BossService.OBS_UNSEEN_RECENTLY.equals(obsStatus) || lastSeenAt == null) {
            return false;
        }
        return lastSeenAt.isBefore(now.minusDays(Math.max(1, demoteDays)));
    }

    private Map<String, List<JobEvaluationEntity>> loadAllTrackEvaluationsByStage(String platform, String stage) {
        QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<>();
        qw.eq("platform", ScoringModels.normalizePlatform(platform)).eq("eval_stage", stage);
        Map<String, List<JobEvaluationEntity>> map = new HashMap<>();
        List<JobEvaluationEntity> rows = evaluationMapper.selectList(qw);
        if (rows != null) {
            for (JobEvaluationEntity e : rows) {
                if (e != null && e.getJobKey() != null) {
                    map.computeIfAbsent(e.getJobKey(), k -> new ArrayList<>()).add(e);
                }
            }
        }
        return map;
    }

    private static Map<String, JobEvaluationEntity> extractTrackMap(
            Map<String, List<JobEvaluationEntity>> allByKey,
            long trackId
    ) {
        Map<String, JobEvaluationEntity> map = new HashMap<>();
        for (Map.Entry<String, List<JobEvaluationEntity>> entry : allByKey.entrySet()) {
            for (JobEvaluationEntity e : entry.getValue()) {
                long tid = e.getTrackId() != null && e.getTrackId() > 0
                        ? e.getTrackId() : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
                if (tid == trackId) {
                    map.put(entry.getKey(), e);
                    break;
                }
            }
        }
        return map;
    }

    private static JobEvaluationEntity pickBestTrackEvaluation(
            List<JobEvaluationEntity> candidates,
            List<Long> matchedTrackIds,
            long defaultTrackId
    ) {
        if (candidates == null || candidates.isEmpty()) return null;
        JobEvaluationEntity best = null;
        double bestRank = Double.NEGATIVE_INFINITY;
        for (JobEvaluationEntity e : candidates) {
            if (!matchedTrackIds.contains(evaluationTrackId(e, defaultTrackId))) continue;
            double score = e.getTotalScore() != null ? e.getTotalScore() : 0.0;
            double rank = Integer.valueOf(1).equals(e.getVetoTriggered()) ? (score - 1000.0) : score;
            if (best == null || rank > bestRank) {
                best = e;
                bestRank = rank;
            }
        }
        return best;
    }

    private static long evaluationTrackId(JobEvaluationEntity evaluation, long defaultTrackId) {
        return evaluation.getTrackId() != null && evaluation.getTrackId() > 0 ? evaluation.getTrackId() : defaultTrackId;
    }

    private static JobEvaluationEntity evaluationForTrack(List<JobEvaluationEntity> evaluations, Long trackId, long defaultTrackId) {
        if (trackId == null) return null;
        return evaluations.stream().filter(e -> evaluationTrackId(e, defaultTrackId) == trackId).findFirst().orElse(null);
    }

    private static List<com.zeqi.application.scoring.dto.JobTrackModels.TrackScoreSummaryDto> buildTrackScoreSummaries(
            List<Long> matchedTrackIds,
            List<JobEvaluationEntity> preList,
            List<JobEvaluationEntity> aiList,
            Map<Long, com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto> trackDtoById,
            long defaultTrackId
    ) {
        if (trackDtoById.isEmpty()) return Collections.emptyList();
        Set<Long> matchedSet = new HashSet<>(matchedTrackIds);

        Map<Long, JobEvaluationEntity> preByTrack = new HashMap<>();
        for (JobEvaluationEntity e : preList) {
            long tid = e.getTrackId() != null && e.getTrackId() > 0 ? e.getTrackId() : defaultTrackId;
            preByTrack.put(tid, e);
        }
        Map<Long, JobEvaluationEntity> aiByTrack = new HashMap<>();
        for (JobEvaluationEntity e : aiList) {
            long tid = e.getTrackId() != null && e.getTrackId() > 0 ? e.getTrackId() : defaultTrackId;
            aiByTrack.put(tid, e);
        }

        List<com.zeqi.application.scoring.dto.JobTrackModels.TrackScoreSummaryDto> out = new ArrayList<>();
        for (var td : trackDtoById.values()) {
            Long tid = td.getId();
            JobEvaluationEntity pre = preByTrack.get(tid);
            JobEvaluationEntity ai = aiByTrack.get(tid);
            if (!matchedSet.contains(tid)) continue;
            out.add(com.zeqi.application.scoring.dto.JobTrackModels.TrackScoreSummaryDto.builder()
                    .trackId(tid)
                    .trackName(td.getName())
                    .colorTag(td.getColorTag())
                    .preScore(pre != null ? pre.getTotalScore() : null)
                    .preGrade(pre != null ? pre.getGrade() : null)
                    .vetoTriggered(pre != null && Integer.valueOf(1).equals(pre.getVetoTriggered()))
                    .aiScore(ai != null ? ai.getTotalScore() : null)
                    .aiGrade(ai != null ? ai.getGrade() : null)
                    .matchedByCollection(true)
                    .build());
        }
        out.sort((a, b) -> {
            double sa = a.getPreScore() != null ? (a.isVetoTriggered() ? a.getPreScore() - 1000 : a.getPreScore()) : -2000;
            double sb = b.getPreScore() != null ? (b.isVetoTriggered() ? b.getPreScore() - 1000 : b.getPreScore()) : -2000;
            return Double.compare(sb, sa);
        });
        return out;
    }

    private boolean hasOutdatedPreScreen(List<BossJobDataEntity> jobs, Map<String, JobEvaluationEntity> preMap,
                                         PreferenceProfileDto profile) {
        for (BossJobDataEntity job : jobs) {
            String key = BossService.buildBossJobKey(job);
            if (key.isBlank()) continue;
            JobEvaluationEntity eval = preMap.get(key);
            if (eval != null && !PreScreenScoringService.isEvaluationCurrent(eval, profile)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasMixedPublishedVersions(List<BossJobDataEntity> jobs, Map<String, JobEvaluationEntity> preMap) {
        JobEvaluationEntity first = null;
        for (BossJobDataEntity job : jobs) {
            JobEvaluationEntity score = preMap.get(BossService.buildBossJobKey(job));
            if (score == null) continue;
            if (first == null) {
                first = score;
            } else if (!Objects.equals(first.getScoringRevision(), score.getScoringRevision())
                    || !Objects.equals(first.getPromptVersion(), score.getPromptVersion())
                    || !Objects.equals(first.getProfileInputHash(), score.getProfileInputHash())) {
                return true;
            }
        }
        return false;
    }

    private boolean hasMissingPreScreen(List<BossJobDataEntity> jobs, Map<String, JobEvaluationEntity> preMap) {
        for (BossJobDataEntity job : jobs) {
            String key = BossService.buildBossJobKey(job);
            if (!key.isBlank() && !preMap.containsKey(key)) {
                return true;
            }
        }
        return false;
    }

    private long countPendingPreScreen(
            List<BossJobDataEntity> jobs,
            Map<String, JobEvaluationEntity> preMap,
            PreferenceProfileDto profile
    ) {
        long count = 0L;
        for (BossJobDataEntity job : jobs) {
            String key = BossService.buildBossJobKey(job);
            if (key.isBlank()) continue;
            JobEvaluationEntity eval = preMap.get(key);
            if (!PreScreenScoringService.isEvaluationCurrent(eval, profile)) {
                count++;
            }
        }
        return count;
    }

    private static final Set<String> BLACKLIST_VETO_LABELS = Set.of("命中公司黑名单", "命中职位黑名单", "命中招聘者黑名单");

    /**
     * 双向实时黑名单校验：
     * - 新增黑名单时立即拦截并标 D / 红线避坑；
     * - 解除黑名单（或关闭黑名单红线开关）后立即撤销旧快照里的黑名单红线并重新聚合真实等级。
     */
    static EvaluationSummaryDto applyLiveBlacklistGuard(
            EvaluationSummaryDto summary,
            BossJobDataEntity job,
            boolean hasCurrentRules,
            boolean vetoBlacklistEnabled,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackRecruiters
    ) {
        List<String> liveHits = vetoBlacklistEnabled ? liveBlacklistHits(job, blackCompanies, blackJobs, blackRecruiters) : List.of();

        if (summary == null) {
            if (liveHits.isEmpty()) return null;
            return EvaluationSummaryDto.builder()
                    .evalStage(ScoringModels.STAGE_PRE_SCREEN)
                    .totalScore(0.0)
                    .grade("D")
                    .quadrantLabel("红线避坑")
                    .vetoTriggered(true)
                    .vetoReasons(liveHits)
                    .recommendReasons(List.of("红线：" + liveHits.get(0)))
                    .build();
        }

        List<String> existingVetos = summary.getVetoReasons() != null ? summary.getVetoReasons() : Collections.emptyList();
        boolean hadBlacklistVeto = existingVetos.stream().anyMatch(BLACKLIST_VETO_LABELS::contains);
        if (liveHits.isEmpty() && !hadBlacklistVeto) {
            return summary;
        }

        List<String> nonBlacklistVetos = existingVetos.stream()
                .filter(v -> !BLACKLIST_VETO_LABELS.contains(v))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        List<String> mergedVetos = new ArrayList<>(liveHits);
        mergedVetos.addAll(nonBlacklistVetos);

        List<String> cleanedReasons = (summary.getRecommendReasons() != null ? summary.getRecommendReasons() : Collections.<String>emptyList())
                .stream()
                .filter(r -> !r.startsWith("红线：命中公司黑名单") && !r.startsWith("红线：命中职位黑名单") && !r.startsWith("红线：命中招聘者黑名单"))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));

        if (!mergedVetos.isEmpty()) {
            String banner = "红线：" + mergedVetos.get(0);
            if (!cleanedReasons.contains(banner)) {
                cleanedReasons.add(0, banner);
            }
            summary.setVetoTriggered(true);
            summary.setVetoReasons(mergedVetos);
            summary.setGrade("D");
            summary.setQuadrantLabel("红线避坑");
            summary.setRecommendReasons(cleanedReasons);
            return summary;
        }

        // Keep the score from the published snapshot; remove only the current blacklist veto.
        summary.setVetoTriggered(false);
        summary.setVetoReasons(Collections.emptyList());
        if (!hasCurrentRules) {
            // Older rules did not store independent deductions for vetoed jobs.
            return null;
        }
        summary.setRecommendReasons(cleanedReasons);
        Double subjective = summary.getSubjectiveScore();
        Double objective = summary.getObjectiveScore();
        summary.setGrade(ScoringAggregator.recommendationGrade(
                summary.getTotalScore() != null ? summary.getTotalScore() : 0.0,
                subjective != null || objective != null, false, false));
        summary.setQuadrantLabel(ScoringAggregator.recommendationQuadrant(subjective, objective, false));
        return summary;
    }

    public static List<String> liveBlacklistHits(BossJobDataEntity job, Set<String> companies, Set<String> jobs, Set<String> recruiters) {
        List<String> hits = new ArrayList<>(3);
        if (containsAnyTerm(job.getCompanyName(), companies)) hits.add("命中公司黑名单");
        if (containsAnyTerm(job.getJobName(), jobs)) hits.add("命中职位黑名单");
        if (containsAnyTerm(job.getHrPosition(), recruiters)) hits.add("命中招聘者黑名单");
        return hits;
    }

    private static boolean containsAnyTerm(String text, Set<String> terms) {
        if (text == null || text.isBlank() || terms == null || terms.isEmpty()) return false;
        for (String t : terms) {
            if (t != null && !t.isBlank() && text.contains(t)) return true;
        }
        return false;
    }

    public record ResponseHeat(String code, String label) {}

    public record VacancyStage(String code, String label) {}

    /**
     * 交叉空置时长与 HR 活跃度判定岗位生命周期阶段（清晰区分长挂活跃 vs 疑似僵尸）：
     * - CLOSED: 平台已确认停招 / 招满归档
     * - ZOMBIE_RISK: 观测≥30天且 HR 偏冷，或 HR 长期不活跃（半年/年以上）
     * - LONG_ACTIVE: 观测≥21天但 HR 仍保持活跃（需甄别高要求难招 vs 蓄水池）
     * - FRESH_HOT: 首次发现≤7天且 HR 刚刚/今日/本周活跃（黄金投递窗）
     * - FRESH: 首次发现≤7天
     * - STEADY: 其余常规在招
     */
    public static VacancyStage evaluateVacancyStage(BossJobDataEntity job, Long observedDays, LocalDateTime now) {
        if (job == null) return new VacancyStage("STEADY", "常规在招");
        if (BossService.isPlatformClosed(job)) {
            return new VacancyStage("CLOSED", "已停招");
        }
        int hrRank = JobChangeLogService.hrHeatRank(BossService.recentHrStatus(job, now));
        long spanDays = observedDays != null ? observedDays : 0L;
        if (spanDays <= 0) {
            LocalDateTime discovered = job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt();
            if (discovered != null && now != null) {
                spanDays = Math.max(1L, Duration.between(discovered, now).toDays() + 1L);
            }
        }
        if ((spanDays >= 30 && hrRank >= 0 && hrRank <= 2) || hrRank == 0) {
            return new VacancyStage("ZOMBIE_RISK", "疑似僵尸");
        }
        if (spanDays >= 21 && hrRank >= 3) {
            return new VacancyStage("LONG_ACTIVE", "长挂待甄别");
        }
        LocalDateTime discoveredAt = job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt();
        if (discoveredAt != null && now != null && !discoveredAt.isBefore(now.minusDays(7))) {
            if (BossService.isBaselineJob(job) && !BossService.isPlatformMarkedFresh(job)) {
                return new VacancyStage("BASELINE", "基线追踪");
            }
            return hrRank >= 3
                    ? new VacancyStage("FRESH_HOT", "新出热岗")
                    : new VacancyStage("FRESH", "近期新岗");
        }
        return new VacancyStage("STEADY", "常规在招");
    }

    /**
     * 独立计算「投递响应热度」（与 9 维岗位价值分严格解耦）：
     * - HOT: HR 刚在线/今日活跃，且近 7 天新发现或急招
     * - WARM: HR 近期活跃（刚刚/在线/今日/小时/本周/3日）
     * - COLD: HR 活跃偏冷（年/半年前/月）或持续观测超 30 天
     * - NORMAL: 其他常规状态
     */
    public static ResponseHeat evaluateResponseHeat(BossJobDataEntity job, Long observedDays, LocalDateTime now) {
        String hrActive = BossService.recentHrStatus(job, now);
        String recruit = job.getRecruitmentStatus() != null ? job.getRecruitmentStatus().trim() : "";

        int hrRank = JobChangeLogService.hrHeatRank(hrActive);
        boolean veryActiveHr = hrRank >= 4;
        boolean warmHr = hrRank >= 3;
        boolean coldHr = hrRank == 0 || hrRank == 1;

        boolean isFresh = false;
        LocalDateTime refTime = job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt();
        if (refTime != null && now != null) {
            isFresh = Duration.between(refTime, now).toDays() <= 7;
        }
        boolean isUrgent = recruit.contains("急");

        if (coldHr || (observedDays != null && observedDays >= 30)) {
            return new ResponseHeat("COLD", observedDays != null && observedDays >= 30 ? "长期挂牌" : "响应偏冷");
        }
        if (veryActiveHr && (isFresh || isUrgent)) {
            return new ResponseHeat("HOT", isUrgent ? "急招热岗" : "新岗热招");
        }
        if (warmHr) {
            return new ResponseHeat("WARM", "HR活跃");
        }
        return new ResponseHeat("NORMAL", "常规");
    }

    static EvaluationSummaryDto toSummaryDto(JobEvaluationEntity e) {
        if (e == null) return null;
        Map<String, DimensionScore> dims = PreScreenScoringService.parseDimensions(e.getDimensionScoresJson());
        int scoredCount = (int) dims.values().stream()
                .filter(d -> ScoringModels.STATUS_SCORED.equals(d.getStatus()) && d.getScore() != null)
                .count();
        return EvaluationSummaryDto.builder()
                .evalStage(e.getEvalStage())
                .totalScore(e.getTotalScore())
                .subjectiveScore(e.getSubjectiveScore())
                .objectiveScore(e.getObjectiveScore())
                .riskPenalty(e.getRiskPenalty())
                .grade(e.getGrade())
                .quadrantLabel(e.getQuadrantLabel())
                .vetoTriggered(e.getVetoTriggered() != null && e.getVetoTriggered() == 1)
                .vetoReasons(PreScreenScoringService.parseStringList(e.getVetoReasonsJson()))
                .coverageRatio(e.getCoverageRatio())
                .scoredCount(scoredCount)
                .totalDimensionCount(ScoringModels.ALL_DIMENSION_KEYS.size())
                .overallConfidence(e.getOverallConfidence())
                .recommendReasons(PreScreenScoringService.parseStringList(e.getRecommendReasonsJson()))
                .dimensions(dims)
                .stale(e.getStaleFlag() != null && e.getStaleFlag() == 1)
                .modelUsed(e.getModelUsed())
                .analyzedAt(e.getAnalyzedAt())
                .build();
    }
}
