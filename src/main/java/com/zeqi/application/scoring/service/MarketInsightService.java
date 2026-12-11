package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.MarketInsightModels;
import com.zeqi.application.scoring.dto.MarketInsightModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Phase 2：市场与行业现状分析引擎。
 * <p>
 * 核心工程约束：
 * 1. 与推荐清单共用 {@link BossRecommendationService#matchesBaseFilters}，保证筛选口径 100% 一致；
 * 2. 所有统计均先按 {@link BossService#buildBossJobKey} 去重，并向前端显式返回样本口径与各图有效分母；
 * 3. 岗位职级分层严格禁止使用薪资字段，仅依据岗位标题、JD 职责与经验要求判定，且资深技术专家与管理岗分离；
 * 4. 观测时长分布仅统计存在真实 {@code first_seen_at} 与 {@code last_seen_at} 的样本，绝不用 {@code updated_at} 替代；
 * 5. 高活跃招聘公司仅统计当前有效在招样本，诚实展示在招数/均薪/活跃HR占比，不凭截面数据宣称“扩招”。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MarketInsightService {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE;

    private static final List<String> SCALE_ORDER = List.of(
            "0-20人", "20-99人", "100-499人", "500-999人", "1000-9999人", "10000人以上", "未标注"
    );

    private static final Pattern LOCATION_SPLIT_PATTERN = Pattern.compile("[·•・/|\\s,，-]+");
    private static final Pattern ADMIN_PREFIX_PATTERN = Pattern.compile("^.*?(?:自治区|特别行政区|省)");
    private static final Pattern CITY_PREFIX_PATTERN = Pattern.compile("^[\\u4e00-\\u9fa5]{1,5}市");
    private static final Pattern DISTRICT_PATTERN = Pattern.compile(
            "^([\\u4e00-\\u9fa5]{1,5}(?:高新区|经开区|开发区|自贸区|新区|工业园区|产业园|区|县))"
    );
    private static final Pattern DISTRICT_ANYWHERE_PATTERN = Pattern.compile(
            "([\\u4e00-\\u9fa5]{2,5}(?:高新区|经开区|开发区|自贸区|新区|区|县))"
    );

    public static final int RECOMMENDED_MIN_SAMPLES = 30;
    public static final int HIGH_CONFIDENCE_MIN_SAMPLES = 80;
    public static final int INSUFFICIENT_SAMPLE_THRESHOLD = 10;

    private static final Map<String, Integer> PLATFORM_PRIORITY = Map.of(
            ScoringModels.PLATFORM_BOSS, 5,
            ScoringModels.PLATFORM_LIEPIN, 4,
            ScoringModels.PLATFORM_ZHILIAN, 3,
            ScoringModels.PLATFORM_JOB51, 2,
            ScoringModels.PLATFORM_SOE, 1,
            ScoringModels.PLATFORM_WPIN, 1
    );

    /**
     * 供大盘接口与可选 AI 样本摘要共用的同口径打包结果。
     */
    public record InsightSampleBundle(
            MarketInsightResponse response,
            List<BossJobDataEntity> sampledJobs,
            PreferenceProfileDto profile
    ) {}

    private record SourceJob(String platform, BossJobDataEntity job) {
        String jobKey() {
            return BossService.buildBossJobKey(job);
        }
    }

    private record AggregatedJobEntry(BossJobDataEntity job, List<SourceJob> sources, String evalLookupKey) {
        String primaryPlatform() {
            return sources.getFirst().platform();
        }

        List<String> sourcePlatforms() {
            return sources.stream().map(SourceJob::platform).toList();
        }
    }

    private final BossService bossService;
    private final PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private JobEvaluationMapper evaluationMapper;

    @Autowired(required = false)
    private GeoLocationService geoLocationService;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private ConfigService configService;

    public void setEvaluationMapper(JobEvaluationMapper evaluationMapper) {
        this.evaluationMapper = evaluationMapper;
    }

    public void setGeoLocationService(GeoLocationService geoLocationService) {
        this.geoLocationService = geoLocationService;
    }

    public void setJobChangeLogService(JobChangeLogService jobChangeLogService) {
        this.jobChangeLogService = jobChangeLogService;
    }

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    public void setConfigService(ConfigService configService) {
        this.configService = configService;
    }

    public boolean isAiConfigured() {
        if (configService == null) {
            return false;
        }
        String baseUrl = configService.getConfigValue("BASE_URL");
        String apiKey = configService.getConfigValue("API_KEY");
        String model = configService.getConfigValue("MODEL");
        return baseUrl != null && !baseUrl.isBlank()
                && apiKey != null && !apiKey.isBlank()
                && model != null && !model.isBlank();
    }

    private List<BossJobDataEntity> loadPlatformJobs(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.listScoringViews(p);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.listAllBossJobs() : Collections.emptyList();
    }

    public MarketInsightResponse getBossMarketInsights(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive
    ) {
        return getBossMarketInsights(deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, windowDays, includeInactive, null);
    }

    public MarketInsightResponse getBossMarketInsights(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry
    ) {
        return getBossMarketInsights(deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, windowDays, includeInactive, industry, null);
    }

    public MarketInsightResponse getBossMarketInsights(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword
    ) {
        return getBossMarketInsights(deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, windowDays, includeInactive, industry, sourceKeyword, false);
    }

    public MarketInsightResponse getBossMarketInsights(
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword,
            boolean includeFiltered
    ) {
        return getPlatformMarketInsights(
                ScoringModels.PLATFORM_BOSS,
                deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, windowDays, includeInactive, industry, sourceKeyword, includeFiltered
        );
    }

    public MarketInsightResponse getPlatformMarketInsights(
            String platform,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword,
            boolean includeFiltered
    ) {
        return getPlatformMarketInsights(
                platform, deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, windowDays, includeInactive, industry, sourceKeyword, includeFiltered, null
        );
    }

    public MarketInsightResponse getPlatformMarketInsights(
            String platform,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword,
            boolean includeFiltered,
            Long trackId
    ) {
        return getPlatformMarketInsights(
                platform, deliveryStatuses, location, experience, degree, minK, maxK, keyword,
                filterHeadhunter, windowDays, includeInactive, industry, sourceKeyword, includeFiltered, trackId, null
        );
    }

    public MarketInsightResponse getPlatformMarketInsights(
            String platform,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword,
            boolean includeFiltered,
            Long trackId,
            String sourceFilter
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        PreferenceProfileDto profile;
        List<BossJobDataEntity> allJobs = loadPlatformJobs(normPlatform);
        Long effectiveTrackFilter = (trackId != null && trackId > 0) ? trackId : null;
        if (effectiveTrackFilter != null && jobTrackService != null) {
            profile = jobTrackService.getProfileForTrack(effectiveTrackFilter);
            long defaultTrackId = jobTrackService.resolveTrackIdOrDefault(null);
            var trackEntity = jobTrackService.getTrackEntityById(effectiveTrackFilter);
            List<String> trackKws = JobTrackService.resolveTrackKeywords(trackEntity, profile);
            allJobs = allJobs.stream()
                    .filter(j -> JobTrackService.jobBelongsToTrack(j, effectiveTrackFilter, defaultTrackId, trackKws))
                    .toList();
        } else {
            profile = resolveAllTracksProfile();
        }
        PreScreenSnapshotLookup preScreenLookup = loadEffectivePreScreenLookup(normPlatform, allJobs, profile, effectiveTrackFilter);
        return analyzeJobsSingleInternal(
                normPlatform,
                allJobs,
                profile,
                deliveryStatuses,
                location,
                experience,
                degree,
                minK,
                maxK,
                keyword,
                filterHeadhunter,
                windowDays,
                includeInactive,
                LocalDateTime.now(),
                preScreenLookup.gradesByJobKey(),
                preScreenLookup.scoresByJobKey(),
                industry,
                sourceKeyword,
                includeFiltered,
                sourceFilter,
                null
        );
    }

    /**
     * M2-A：跨 4 平台（或自定义多平台子集）去重聚合市场行情大盘。
     * 先平台内按 job_key 去重，再跨平台按「标准化公司 + 城市 + 同岗位标题」合并去重，并保留各平台独立水位对比。
     */
    public MarketInsightResponse getCrossPlatformMarketInsights(
            List<String> requestedPlatforms,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword,
            boolean includeFiltered,
            Long trackId
    ) {
        return getCrossPlatformMarketInsights(
                requestedPlatforms, deliveryStatuses, location, experience, degree,
                minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive,
                industry, sourceKeyword, includeFiltered, trackId, null
        );
    }

    public MarketInsightResponse getCrossPlatformMarketInsights(
            List<String> requestedPlatforms,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword,
            boolean includeFiltered,
            Long trackId,
            String sourceFilter
    ) {
        return collectCrossPlatformSampleBundle(
                requestedPlatforms, deliveryStatuses, location, experience, degree,
                minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive,
                industry, sourceKeyword, includeFiltered, trackId, sourceFilter
        ).response();
    }

    /**
     * 供大盘接口与可选 AI 样本摘要共用的统一采样入口（自动兼容单平台与 all 跨平台聚合）。
     */
    public InsightSampleBundle collectSampleBundle(
            String platformOrAll,
            List<String> platforms,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword,
            boolean includeFiltered,
            Long trackId
    ) {
        return collectSampleBundle(platformOrAll, platforms, deliveryStatuses, location, experience, degree,
                minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive,
                industry, sourceKeyword, includeFiltered, trackId, null);
    }

    public InsightSampleBundle collectSampleBundle(
            String platformOrAll,
            List<String> platforms,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword,
            boolean includeFiltered,
            Long trackId,
            String sourceFilter
    ) {
        boolean isAll = platformOrAll == null || platformOrAll.isBlank()
                || "all".equalsIgnoreCase(platformOrAll.trim());
        if (isAll) {
            return collectCrossPlatformSampleBundle(
                    platforms, deliveryStatuses, location, experience, degree,
                    minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive,
                    industry, sourceKeyword, includeFiltered, trackId, sourceFilter
            );
        }
        String normPlatform = ScoringModels.normalizePlatform(platformOrAll);
        PreferenceProfileDto profile;
        List<BossJobDataEntity> allJobs = loadPlatformJobs(normPlatform);
        Long effectiveTrackFilter = (trackId != null && trackId > 0) ? trackId : null;
        if (effectiveTrackFilter != null && jobTrackService != null) {
            profile = jobTrackService.getProfileForTrack(effectiveTrackFilter);
            long defaultTrackId = jobTrackService.resolveTrackIdOrDefault(null);
            var trackEntity = jobTrackService.getTrackEntityById(effectiveTrackFilter);
            List<String> trackKws = JobTrackService.resolveTrackKeywords(trackEntity, profile);
            allJobs = allJobs.stream()
                    .filter(j -> JobTrackService.jobBelongsToTrack(j, effectiveTrackFilter, defaultTrackId, trackKws))
                    .toList();
        } else {
            profile = resolveAllTracksProfile();
        }
        PreScreenSnapshotLookup preScreenLookup = loadEffectivePreScreenLookup(normPlatform, allJobs, profile, effectiveTrackFilter);
        List<BossJobDataEntity> capturedJobs = new ArrayList<>();
        MarketInsightResponse resp = analyzeJobsSingleInternal(
                normPlatform, allJobs, profile, deliveryStatuses, location, experience, degree,
                minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive, LocalDateTime.now(),
                preScreenLookup.gradesByJobKey(), preScreenLookup.scoresByJobKey(),
                industry, sourceKeyword, includeFiltered, sourceFilter, capturedJobs
        );
        return new InsightSampleBundle(resp, capturedJobs, profile);
    }

    private InsightSampleBundle collectCrossPlatformSampleBundle(
            List<String> requestedPlatforms,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            String industry,
            String sourceKeyword,
            boolean includeFiltered,
            Long trackId,
            String sourceFilter
    ) {
        List<String> targetPlatforms = normalizePlatformSelection(requestedPlatforms);
        Long effectiveTrackFilter = (trackId != null && trackId > 0) ? trackId : null;
        PreferenceProfileDto profile;
        long defaultTrackId = 1L;
        List<String> trackKws = Collections.emptyList();
        if (effectiveTrackFilter != null && jobTrackService != null) {
            profile = jobTrackService.getProfileForTrack(effectiveTrackFilter);
            defaultTrackId = jobTrackService.resolveTrackIdOrDefault(null);
            var trackEntity = jobTrackService.getTrackEntityById(effectiveTrackFilter);
            trackKws = JobTrackService.resolveTrackKeywords(trackEntity, profile);
        } else {
            profile = resolveAllTracksProfile();
        }

        Map<String, List<BossJobDataEntity>> jobsByPlatform = new LinkedHashMap<>();
        Map<String, String> compositeGrades = new HashMap<>();
        Map<String, Double> compositeScores = new HashMap<>();
        for (String pf : targetPlatforms) {
            List<BossJobDataEntity> pfJobs = loadPlatformJobs(pf);
            if (effectiveTrackFilter != null && jobTrackService != null) {
                final long defTid = defaultTrackId;
                final List<String> kws = trackKws;
                pfJobs = pfJobs.stream()
                        .filter(j -> JobTrackService.jobBelongsToTrack(j, effectiveTrackFilter, defTid, kws))
                        .toList();
            }
            jobsByPlatform.put(pf, pfJobs);
            PreScreenSnapshotLookup lookup = loadEffectivePreScreenLookup(pf, pfJobs, profile, effectiveTrackFilter);
            lookup.gradesByJobKey().forEach((k, v) -> compositeGrades.put(pf + "::" + k, v));
            lookup.scoresByJobKey().forEach((k, v) -> compositeScores.put(pf + "::" + k, v));
        }

        List<BossJobDataEntity> capturedJobs = new ArrayList<>();
        MarketInsightResponse resp = analyzeCrossPlatformJobsInternal(
                jobsByPlatform, profile, deliveryStatuses, location, experience, degree,
                minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive,
                LocalDateTime.now(), compositeGrades, compositeScores,
                industry, sourceKeyword, includeFiltered, sourceFilter, capturedJobs
        );
        return new InsightSampleBundle(resp, capturedJobs, profile);
    }

    /**
     * 纯内存跨平台去重聚合分析入口（便于单元测试与首页速览直接复用，零数据库副作用）。
     */
    public MarketInsightResponse analyzeCrossPlatformJobs(
            Map<String, List<BossJobDataEntity>> jobsByPlatform,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now,
            Map<String, String> compositeGradesByPlatformAndKey,
            Map<String, Double> compositeScoresByPlatformAndKey,
            String industry,
            String sourceKeyword,
            boolean includeFiltered
    ) {
        return analyzeCrossPlatformJobsInternal(
                jobsByPlatform, profile, deliveryStatuses, location, experience, degree,
                minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive,
                now, compositeGradesByPlatformAndKey, compositeScoresByPlatformAndKey,
                industry, sourceKeyword, includeFiltered, null, null
        );
    }

    private static final List<String> DEFAULT_MARKET_PLATFORMS = ScoringModels.ALL_PLATFORMS.stream()
            .filter(platform -> !ScoringModels.PLATFORM_WPIN.equals(platform))
            .toList();

    private static List<String> normalizePlatformSelection(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return DEFAULT_MARKET_PLATFORMS;
        }
        LinkedHashSet<String> valid = new LinkedHashSet<>();
        for (String raw : requested) {
            if (raw == null || raw.isBlank()) continue;
            if ("all".equalsIgnoreCase(raw.trim())) {
                return DEFAULT_MARKET_PLATFORMS;
            }
            try {
                valid.add(ScoringModels.normalizePlatform(raw));
            } catch (IllegalArgumentException ignore) {
                // 忽略未知平台名
            }
        }
        return valid.isEmpty() ? DEFAULT_MARKET_PLATFORMS : new ArrayList<>(valid);
    }

    /**
     * 纯内存分析入口（无外部副作用，便于单元测试精确控制时间与样本）。
     */
    public MarketInsightResponse analyzeJobs(
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now
    ) {
        PreScreenSnapshotLookup preScreenLookup = loadEffectivePreScreenLookup(ScoringModels.PLATFORM_BOSS, allJobs, profile);
        return analyzeJobs(
                allJobs, profile, deliveryStatuses, location, experience, degree,
                minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive, now,
                preScreenLookup.gradesByJobKey(), preScreenLookup.scoresByJobKey()
        );
    }

    public MarketInsightResponse analyzeJobs(
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now,
            Map<String, String> preScreenGradesByJobKey
    ) {
        return analyzeJobs(
                allJobs, profile, deliveryStatuses, location, experience, degree,
                minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive, now,
                preScreenGradesByJobKey, Collections.emptyMap()
        );
    }

    public MarketInsightResponse analyzeJobs(
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now,
            Map<String, String> preScreenGradesByJobKey,
            Map<String, Double> preScreenScoresByJobKey
    ) {
        return analyzeJobs(allJobs, profile, deliveryStatuses, location, experience, degree, minK, maxK,
                keyword, filterHeadhunter, windowDays, includeInactive, now,
                preScreenGradesByJobKey, preScreenScoresByJobKey, null);
    }

    public MarketInsightResponse analyzeJobs(
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now,
            Map<String, String> preScreenGradesByJobKey,
            Map<String, Double> preScreenScoresByJobKey,
            String industry
    ) {
        return analyzeJobs(allJobs, profile, deliveryStatuses, location, experience, degree, minK, maxK,
                keyword, filterHeadhunter, windowDays, includeInactive, now,
                preScreenGradesByJobKey, preScreenScoresByJobKey, industry, null);
    }

    public MarketInsightResponse analyzeJobs(
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now,
            Map<String, String> preScreenGradesByJobKey,
            Map<String, Double> preScreenScoresByJobKey,
            String industry,
            String sourceKeyword
    ) {
        return analyzeJobs(allJobs, profile, deliveryStatuses, location, experience, degree, minK, maxK,
                keyword, filterHeadhunter, windowDays, includeInactive, now,
                preScreenGradesByJobKey, preScreenScoresByJobKey, industry, sourceKeyword, false);
    }

    public MarketInsightResponse analyzeJobs(
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now,
            Map<String, String> preScreenGradesByJobKey,
            Map<String, Double> preScreenScoresByJobKey,
            String industry,
            String sourceKeyword,
            boolean includeFiltered
    ) {
        return analyzeJobs(
                ScoringModels.PLATFORM_BOSS,
                allJobs, profile, deliveryStatuses, location, experience, degree, minK, maxK,
                keyword, filterHeadhunter, windowDays, includeInactive, now,
                preScreenGradesByJobKey, preScreenScoresByJobKey, industry, sourceKeyword, includeFiltered
        );
    }

    public MarketInsightResponse analyzeJobs(
            String platform,
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now,
            Map<String, String> preScreenGradesByJobKey,
            Map<String, Double> preScreenScoresByJobKey,
            String industry,
            String sourceKeyword,
            boolean includeFiltered
    ) {
        return analyzeJobsSingleInternal(
                platform, allJobs, profile, deliveryStatuses, location, experience, degree,
                minK, maxK, keyword, filterHeadhunter, windowDays, includeInactive, now,
                preScreenGradesByJobKey, preScreenScoresByJobKey, industry, sourceKeyword, includeFiltered, null, null
        );
    }

    private MarketInsightResponse analyzeJobsSingleInternal(
            String platform,
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now,
            Map<String, String> preScreenGradesByJobKey,
            Map<String, Double> preScreenScoresByJobKey,
            String industry,
            String sourceKeyword,
            boolean includeFiltered,
            String sourceFilter,
            List<BossJobDataEntity> sampledJobsOut
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        String normSourceFilter = BossRecommendationService.normalizeSourceFilter(sourceFilter);
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        int demoteDays = (profile != null && profile.getUnseenDemoteDays() != null) ? profile.getUnseenDemoteDays() : 14;
        LocalDateTime windowCutoff = windowDays > 0 ? refNow.minusDays(windowDays) : null;
        boolean explicitFilteredStatus = deliveryStatuses != null && deliveryStatuses.stream()
                .anyMatch(s -> "已过滤".equals(safe(s)));
        boolean allowFiltered = includeFiltered || explicitFilteredStatus;

        java.util.function.Predicate<BossJobDataEntity> coreFilter = job -> job != null
                && (includeInactive || (!BossService.isPlatformClosed(job) && !BossService.isUserIgnored(job)))
                && BossRecommendationService.matchesIndustry(job, industry)
                && BossRecommendationService.matchesBaseFilters(
                        job, deliveryStatuses, location, experience, degree, minK, maxK, keyword, filterHeadhunter)
                && (windowCutoff == null || (latestTimestamp(job) != null && !latestTimestamp(job).isBefore(windowCutoff)));
        java.util.function.Predicate<BossJobDataEntity> baseFilter = job -> coreFilter.test(job)
                && (allowFiltered || !"已过滤".equals(safe(job.getDeliveryStatus())));

        List<BossJobDataEntity> rows = allJobs != null ? allJobs : List.of();
        List<BossJobDataEntity> deduplicatedRows = deduplicateByJobKey(rows);
        int excludedFilteredCount = allowFiltered ? 0 : (int) deduplicatedRows.stream()
                .filter(coreFilter)
                .filter(job -> BossService.matchesSourceKeyword(job, sourceKeyword))
                .filter(job -> BossRecommendationService.matchesSourceFilter(job, normSourceFilter))
                .filter(job -> "已过滤".equals(safe(job.getDeliveryStatus())))
                .count();
        List<BossJobDataEntity> preKeywordUnique = deduplicatedRows.stream().filter(baseFilter).toList();
        List<NameCount> sourceKeywordCounts = BossRecommendationService.buildSourceKeywordCounts(preKeywordUnique);
        List<BossJobDataEntity> preSourceUnique = preKeywordUnique.stream()
                .filter(job -> BossService.matchesSourceKeyword(job, sourceKeyword))
                .toList();
        int[] sourceBreakdown = countSourceBreakdown(preSourceUnique);
        List<BossJobDataEntity> uniqueJobs = preSourceUnique.stream()
                .filter(job -> BossRecommendationService.matchesSourceFilter(job, normSourceFilter))
                .toList();
        long rawMatchedRows = rows.stream()
                .filter(baseFilter)
                .filter(job -> BossService.matchesSourceKeyword(job, sourceKeyword))
                .filter(job -> BossRecommendationService.matchesSourceFilter(job, normSourceFilter))
                .count();

        List<AggregatedJobEntry> entries = new ArrayList<>(uniqueJobs.size());
        for (BossJobDataEntity job : uniqueJobs) {
            entries.add(new AggregatedJobEntry(
                    job,
                    List.of(new SourceJob(normPlatform, job)),
                    BossService.buildBossJobKey(job)
            ));
        }

        LocalDateTime activeRecencyCutoff = refNow.minusDays(Math.max(1, demoteDays));
        List<PlatformBreakdownItem> breakdown = List.of(
                buildPlatformBreakdownItem(normPlatform, (int) rawMatchedRows, uniqueJobs, uniqueJobs.size(), activeRecencyCutoff, refNow)
        );
        if (sampledJobsOut != null) {
            sampledJobsOut.addAll(uniqueJobs);
        }

        return analyzeAggregatedEntries(
                false,
                List.of(normPlatform),
                ScoringModels.platformLabel(normPlatform) + " 监控样本挂牌岗位",
                ScoringModels.PLATFORM_BOSS.equals(normPlatform)
                        ? "encrypt_id:encrypt_user_id（缺招聘者ID时回退 encrypt_id）"
                        : "platform + job_id 唯一业务键",
                entries,
                breakdown,
                sourceKeywordCounts,
                (int) rawMatchedRows,
                0,
                excludedFilteredCount,
                allowFiltered,
                includeInactive,
                windowDays,
                profile,
                location,
                refNow,
                preScreenGradesByJobKey,
                preScreenScoresByJobKey,
                normSourceFilter,
                sourceBreakdown[0],
                sourceBreakdown[1],
                sourceBreakdown[2]
        );
    }

    private MarketInsightResponse analyzeCrossPlatformJobsInternal(
            Map<String, List<BossJobDataEntity>> jobsByPlatform,
            PreferenceProfileDto profile,
            List<String> deliveryStatuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter,
            int windowDays,
            boolean includeInactive,
            LocalDateTime now,
            Map<String, String> compositeGradesByPlatformAndKey,
            Map<String, Double> compositeScoresByPlatformAndKey,
            String industry,
            String sourceKeyword,
            boolean includeFiltered,
            String sourceFilter,
            List<BossJobDataEntity> sampledJobsOut
    ) {
        String normSourceFilter = BossRecommendationService.normalizeSourceFilter(sourceFilter);
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        int demoteDays = (profile != null && profile.getUnseenDemoteDays() != null) ? profile.getUnseenDemoteDays() : 14;
        LocalDateTime windowCutoff = windowDays > 0 ? refNow.minusDays(windowDays) : null;
        LocalDateTime activeRecencyCutoff = refNow.minusDays(Math.max(1, demoteDays));

        boolean explicitFilteredStatus = deliveryStatuses != null && deliveryStatuses.stream()
                .anyMatch(s -> "已过滤".equals(safe(s)));
        boolean allowFiltered = includeFiltered || explicitFilteredStatus;

        java.util.function.Predicate<BossJobDataEntity> coreFilter = job -> job != null
                && (includeInactive || (!BossService.isPlatformClosed(job) && !BossService.isUserIgnored(job)))
                && BossRecommendationService.matchesIndustry(job, industry)
                && BossRecommendationService.matchesBaseFilters(
                        job, deliveryStatuses, location, experience, degree, minK, maxK, keyword, filterHeadhunter)
                && (windowCutoff == null || (latestTimestamp(job) != null && !latestTimestamp(job).isBefore(windowCutoff)));
        java.util.function.Predicate<BossJobDataEntity> baseFilter = job -> coreFilter.test(job)
                && (allowFiltered || !"已过滤".equals(safe(job.getDeliveryStatus())));

        List<String> includedPlatforms = new ArrayList<>();
        Map<String, List<BossJobDataEntity>> filteredUniqueByPlatform = new LinkedHashMap<>();
        Map<String, Integer> rawMatchedByPlatform = new LinkedHashMap<>();
        List<BossJobDataEntity> allPreKeywordUnique = new ArrayList<>();
        List<BossJobDataEntity> allPreSourceUnique = new ArrayList<>();
        int totalRawMatched = 0;
        int totalExcludedFiltered = 0;

        if (jobsByPlatform != null) {
            var orderedPlatforms = jobsByPlatform.entrySet().stream()
                    .sorted(Comparator.comparingInt(entry ->
                            ScoringModels.ALL_PLATFORMS.indexOf(ScoringModels.normalizePlatform(entry.getKey()))))
                    .toList();
            for (Map.Entry<String, List<BossJobDataEntity>> entry : orderedPlatforms) {
                String pf = ScoringModels.normalizePlatform(entry.getKey());
                includedPlatforms.add(pf);
                List<BossJobDataEntity> rows = entry.getValue() != null ? entry.getValue() : List.of();
                List<BossJobDataEntity> dedupRows = deduplicateByJobKey(rows);
                if (!allowFiltered) {
                    totalExcludedFiltered += (int) dedupRows.stream()
                            .filter(coreFilter)
                            .filter(job -> BossService.matchesSourceKeyword(job, sourceKeyword))
                            .filter(job -> BossRecommendationService.matchesSourceFilter(job, normSourceFilter))
                            .filter(job -> "已过滤".equals(safe(job.getDeliveryStatus())))
                            .count();
                }
                List<BossJobDataEntity> preKw = dedupRows.stream().filter(baseFilter).toList();
                allPreKeywordUnique.addAll(preKw);
                List<BossJobDataEntity> preSrc = preKw.stream()
                        .filter(job -> BossService.matchesSourceKeyword(job, sourceKeyword))
                        .toList();
                allPreSourceUnique.addAll(preSrc);
                List<BossJobDataEntity> pfUnique = preSrc.stream()
                        .filter(job -> BossRecommendationService.matchesSourceFilter(job, normSourceFilter))
                        .toList();
                int pfRaw = (int) rows.stream()
                        .filter(baseFilter)
                        .filter(job -> BossService.matchesSourceKeyword(job, sourceKeyword))
                        .filter(job -> BossRecommendationService.matchesSourceFilter(job, normSourceFilter))
                        .count();
                filteredUniqueByPlatform.put(pf, pfUnique);
                rawMatchedByPlatform.put(pf, pfRaw);
                totalRawMatched += pfRaw;
            }
        }
        if (includedPlatforms.isEmpty()) {
            includedPlatforms.addAll(DEFAULT_MARKET_PLATFORMS);
        }

        int[] sourceBreakdown = countSourceBreakdown(allPreSourceUnique);
        int totalBeforeCrossDedup = filteredUniqueByPlatform.values().stream().mapToInt(List::size).sum();
        List<AggregatedJobEntry> mergedEntries = deduplicateAcrossPlatforms(filteredUniqueByPlatform);
        int crossPlatformMergedCount = Math.max(0, totalBeforeCrossDedup - mergedEntries.size());

        List<PlatformBreakdownItem> breakdown = new ArrayList<>();
        for (String pf : includedPlatforms) {
            List<BossJobDataEntity> pfJobs = filteredUniqueByPlatform.getOrDefault(pf, List.of());
            breakdown.add(buildPlatformBreakdownItem(
                    pf,
                    rawMatchedByPlatform.getOrDefault(pf, 0),
                    pfJobs,
                    totalBeforeCrossDedup,
                    activeRecencyCutoff,
                    refNow
            ));
        }

        List<NameCount> sourceKeywordCounts = BossRecommendationService.buildSourceKeywordCounts(allPreKeywordUnique);
        if (sampledJobsOut != null) {
            for (AggregatedJobEntry e : mergedEntries) {
                sampledJobsOut.add(e.job());
            }
        }

        String sourceLabel = includedPlatforms.size() == ScoringModels.ALL_PLATFORMS.size()
                ? "跨全平台聚合去重样本"
                : includedPlatforms.stream().map(ScoringModels::platformShortLabel).collect(Collectors.joining(" + ")) + " 跨平台聚合样本";
        String dedupRule = "平台内岗位去重，跨平台按公司、城市、岗位和职级合并";

        return analyzeAggregatedEntries(
                true,
                includedPlatforms,
                sourceLabel,
                dedupRule,
                mergedEntries,
                breakdown,
                sourceKeywordCounts,
                totalRawMatched,
                crossPlatformMergedCount,
                totalExcludedFiltered,
                allowFiltered,
                includeInactive,
                windowDays,
                profile,
                location,
                refNow,
                compositeGradesByPlatformAndKey,
                compositeScoresByPlatformAndKey,
                normSourceFilter,
                sourceBreakdown[0],
                sourceBreakdown[1],
                sourceBreakdown[2]
        );
    }

    private static int[] countSourceBreakdown(List<BossJobDataEntity> jobs) {
        int kw = 0;
        int expect = 0;
        int fav = 0;
        if (jobs != null) {
            for (BossJobDataEntity job : jobs) {
                if (job == null) continue;
                String st = com.zeqi.application.scoring.platform.CanonicalJob.normalizeSourceType(job.getSourceType());
                if (com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED.equals(st)) {
                    expect++;
                } else if (com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH.equals(st)) {
                    kw++;
                }
                if (com.zeqi.application.scoring.platform.CanonicalJob.isPlatformFavorite(job.getIsPlatformFavorite(), st)) {
                    fav++;
                }
            }
        }
        return new int[]{kw, expect, fav};
    }

    private record CrossPlatformIdentity(String company, String city, String seniority) {}

    /**
     * 跨平台去重。先从各平台原始记录确定主样本，再按相同顺序补齐缺失字段。
     */
    private static List<AggregatedJobEntry> deduplicateAcrossPlatforms(
            Map<String, List<BossJobDataEntity>> filteredUniqueByPlatform
    ) {
        List<List<SourceJob>> allClusters = new ArrayList<>();
        Map<CrossPlatformIdentity, List<List<SourceJob>>> clustersByIdentity = new HashMap<>();

        for (Map.Entry<String, List<BossJobDataEntity>> pfEntry : filteredUniqueByPlatform.entrySet()) {
            String platform = pfEntry.getKey();
            List<BossJobDataEntity> rows = pfEntry.getValue().stream()
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(BossService::buildBossJobKey))
                    .toList();
            for (BossJobDataEntity job : rows) {
                String compKey = BossRecommendationService.normalizeCrossPlatformCompanyKey(job.getCompanyName());
                String city = marketCity(job);
                var source = new SourceJob(platform, job);
                if (compKey.length() < 2 || city.isEmpty()) {
                    allClusters.add(new ArrayList<>(List.of(source)));
                    continue;
                }
                var identity = new CrossPlatformIdentity(compKey, city, classifySeniority(job));
                List<List<SourceJob>> candidates = clustersByIdentity.computeIfAbsent(identity, key -> new ArrayList<>());
                List<SourceJob> matched = candidates.stream()
                        .filter(cluster -> cluster.stream().allMatch(member ->
                                !member.platform().equals(platform)
                                        && BossRecommendationService.isSameRoleTitle(member.job().getJobName(), job.getJobName())))
                        .findFirst().orElse(null);
                if (matched != null) {
                    matched.add(source);
                } else {
                    List<SourceJob> created = new ArrayList<>(List.of(source));
                    candidates.add(created);
                    allClusters.add(created);
                }
            }
        }

        Comparator<SourceJob> primaryOrder = Comparator
                .comparing((SourceJob source) -> BossService.isPlatformClosed(source.job()))
                .thenComparing(source -> BossService.isUserIgnored(source.job()))
                .thenComparing(Comparator.comparingInt((SourceJob source) ->
                        jobRichnessScore(source.job(), source.platform())).reversed())
                .thenComparingInt(source -> ScoringModels.ALL_PLATFORMS.indexOf(source.platform()))
                .thenComparing(SourceJob::jobKey);
        List<AggregatedJobEntry> out = new ArrayList<>(allClusters.size());
        for (List<SourceJob> cluster : allClusters) {
            cluster.sort(primaryOrder);
            SourceJob primary = cluster.getFirst();
            BossJobDataEntity merged = copyJobForAggregation(primary.job());
            for (SourceJob source : cluster.subList(1, cluster.size())) {
                enrichMissingFields(merged, source.job());
            }
            out.add(new AggregatedJobEntry(merged, List.copyOf(cluster), primary.platform() + "::" + primary.jobKey()));
        }
        return out;
    }

    private static int jobRichnessScore(BossJobDataEntity job, String platform) {
        if (job == null) return 0;
        int score = PLATFORM_PRIORITY.getOrDefault(platform, 0);
        BossService.SalaryInfo sal = BossService.parseSalary(job.getSalary());
        if (sal != null && sal.medianK != null) score += 30;
        if (job.getJobDescription() != null && !job.getJobDescription().isBlank()) {
            score += 25 + Math.min(15, job.getJobDescription().trim().length() / 40);
        }
        if (job.getLongitude() != null && job.getLatitude() != null) score += 20;
        if (job.getCompanyAddress() != null && !job.getCompanyAddress().isBlank()) score += 8;
        if (job.getHrActiveStatus() != null && !job.getHrActiveStatus().isBlank()) score += 5;
        if (job.getIndustry() != null && !job.getIndustry().isBlank()) score += 4;
        if (job.getFinancingStage() != null && !job.getFinancingStage().isBlank()) score += 3;
        return score;
    }

    private static BossJobDataEntity copyJobForAggregation(BossJobDataEntity src) {
        BossJobDataEntity c = new BossJobDataEntity();
        c.setId(src.getId());
        c.setEncryptId(src.getEncryptId());
        c.setEncryptUserId(src.getEncryptUserId());
        c.setJobName(src.getJobName());
        c.setCompanyName(src.getCompanyName());
        c.setSalary(src.getSalary());
        c.setLocation(src.getLocation());
        c.setExperience(src.getExperience());
        c.setDegree(src.getDegree());
        c.setHrName(src.getHrName());
        c.setHrPosition(src.getHrPosition());
        c.setHrActiveStatus(src.getHrActiveStatus());
        c.setHrStatusObservedAt(src.getHrStatusObservedAt());
        c.setDeliveryStatus(src.getDeliveryStatus());
        c.setCompanyAddress(src.getCompanyAddress());
        c.setIndustry(src.getIndustry());
        c.setFinancingStage(src.getFinancingStage());
        c.setCompanyScale(src.getCompanyScale());
        c.setJobDescription(src.getJobDescription());
        c.setJobLabels(src.getJobLabels());
        c.setJobUrl(src.getJobUrl());
        c.setFirstSeenAt(src.getFirstSeenAt());
        c.setLastSeenAt(src.getLastSeenAt());
        c.setSeenCount(src.getSeenCount());
        c.setObservationStatus(src.getObservationStatus());
        c.setUserIgnored(src.getUserIgnored());
        c.setUserArchived(src.getUserArchived());
        c.setRecruitmentStatus(src.getRecruitmentStatus());
        c.setClosedAt(src.getClosedAt());
        c.setIsBaseline(src.getIsBaseline());
        c.setSearchKeywords(src.getSearchKeywords());
        c.setTrackIdsJson(src.getTrackIdsJson());
        c.setSourceType(src.getSourceType());
        c.setSourceExpectId(src.getSourceExpectId());
        c.setSourceExpectLabel(src.getSourceExpectLabel());
        c.setIsPlatformFavorite(src.getIsPlatformFavorite());
        c.setBusinessDistrict(src.getBusinessDistrict());
        c.setLongitude(src.getLongitude());
        c.setLatitude(src.getLatitude());
        c.setGeoSource(src.getGeoSource());
        c.setEntryType(src.getEntryType());
        c.setDeadlineAt(src.getDeadlineAt());
        c.setRecruitmentType(src.getRecruitmentType());
        c.setMajorRequirements(src.getMajorRequirements());
        c.setSourceSubPlatform(src.getSourceSubPlatform());
        c.setOfficialDomain(src.getOfficialDomain());
        c.setCompanyNature(src.getCompanyNature());
        c.setCompanyTier(src.getCompanyTier());
        c.setRiskFlagsJson(src.getRiskFlagsJson());
        c.setCreatedAt(src.getCreatedAt());
        c.setUpdatedAt(src.getUpdatedAt());
        return c;
    }

    private static void enrichMissingFields(BossJobDataEntity target, BossJobDataEntity donor) {
        if (target == null || donor == null) return;
        BossService.SalaryInfo targetSal = BossService.parseSalary(target.getSalary());
        if ((targetSal == null || targetSal.medianK == null) && donor.getSalary() != null && !donor.getSalary().isBlank()) {
            BossService.SalaryInfo donorSal = BossService.parseSalary(donor.getSalary());
            if (donorSal != null && donorSal.medianK != null) {
                target.setSalary(donor.getSalary());
            }
        }
        if ((target.getJobDescription() == null || target.getJobDescription().isBlank())
                && donor.getJobDescription() != null && !donor.getJobDescription().isBlank()) {
            target.setJobDescription(donor.getJobDescription());
        }
        if ((target.getJobLabels() == null || target.getJobLabels().isBlank())
                && donor.getJobLabels() != null && !donor.getJobLabels().isBlank()) {
            target.setJobLabels(donor.getJobLabels());
        }
        if ((target.getLongitude() == null || target.getLatitude() == null)
                && donor.getLongitude() != null && donor.getLatitude() != null) {
            target.setLongitude(donor.getLongitude());
            target.setLatitude(donor.getLatitude());
            target.setGeoSource(donor.getGeoSource());
        }
        if ((target.getBusinessDistrict() == null || target.getBusinessDistrict().isBlank())
                && donor.getBusinessDistrict() != null && !donor.getBusinessDistrict().isBlank()) {
            target.setBusinessDistrict(donor.getBusinessDistrict());
        }
        if (donor.getLocation() != null && !donor.getLocation().isBlank()) {
            String tLoc = safe(target.getLocation());
            String dLoc = safe(donor.getLocation());
            boolean targetHasDistrict = LOCATION_SPLIT_PATTERN.split(tLoc).length >= 2;
            boolean donorHasDistrict = LOCATION_SPLIT_PATTERN.split(dLoc).length >= 2;
            if (tLoc.isEmpty() || (!targetHasDistrict && donorHasDistrict)) {
                target.setLocation(dLoc);
            }
        }
        if ((target.getCompanyAddress() == null || target.getCompanyAddress().isBlank())
                && donor.getCompanyAddress() != null && !donor.getCompanyAddress().isBlank()) {
            target.setCompanyAddress(donor.getCompanyAddress());
        }
        if ((target.getIndustry() == null || target.getIndustry().isBlank())
                && donor.getIndustry() != null && !donor.getIndustry().isBlank()) {
            target.setIndustry(donor.getIndustry());
        }
        if ((target.getFinancingStage() == null || target.getFinancingStage().isBlank())
                && donor.getFinancingStage() != null && !donor.getFinancingStage().isBlank()) {
            target.setFinancingStage(donor.getFinancingStage());
        }
        if ((target.getCompanyScale() == null || target.getCompanyScale().isBlank())
                && donor.getCompanyScale() != null && !donor.getCompanyScale().isBlank()) {
            target.setCompanyScale(donor.getCompanyScale());
        }
        if ((target.getHrActiveStatus() == null || target.getHrActiveStatus().isBlank())
                && donor.getHrActiveStatus() != null && !donor.getHrActiveStatus().isBlank()) {
            target.setHrActiveStatus(donor.getHrActiveStatus());
            target.setHrStatusObservedAt(donor.getHrStatusObservedAt());
        }
        if (target.getFirstSeenAt() == null || (donor.getFirstSeenAt() != null && donor.getFirstSeenAt().isBefore(target.getFirstSeenAt()))) {
            target.setFirstSeenAt(donor.getFirstSeenAt());
        }
        if (target.getLastSeenAt() == null || (donor.getLastSeenAt() != null && donor.getLastSeenAt().isAfter(target.getLastSeenAt()))) {
            target.setLastSeenAt(donor.getLastSeenAt());
        }
    }

    private PlatformBreakdownItem buildPlatformBreakdownItem(
            String platform,
            int rawCount,
            List<BossJobDataEntity> pfUniqueJobs,
            int shareDenominator,
            LocalDateTime activeRecencyCutoff,
            LocalDateTime refNow
    ) {
        List<Double> salaries = new ArrayList<>();
        int active = 0;
        for (BossJobDataEntity job : pfUniqueJobs) {
            if (isCurrentlyActiveJob(job, activeRecencyCutoff, refNow)) active++;
            if ("NOTICE".equalsIgnoreCase(job.getEntryType())) {
                continue;
            }
            BossService.SalaryInfo sal = BossService.parseSalary(job.getSalary());
            if (sal != null && sal.medianK != null) {
                salaries.add(sal.medianK);
            }
        }
        Collections.sort(salaries);
        return PlatformBreakdownItem.builder()
                .platform(platform)
                .platformLabel(ScoringModels.platformLabel(platform))
                .rawJobCount(rawCount)
                .uniqueJobCount(pfUniqueJobs.size())
                .activeJobCount(active)
                .salaryValidCount(salaries.size())
                .salaryP25K(percentile(salaries, 0.25))
                .salaryMedianK(percentile(salaries, 0.50))
                .salaryP75K(percentile(salaries, 0.75))
                .salaryAvgK(average(salaries))
                .sharePct(shareDenominator > 0 ? round1(pfUniqueJobs.size() * 100.0 / shareDenominator) : 0.0)
                .build();
    }

    /**
     * M2-A：样本量置信度评估（面向普通求职者与应届生的温和防误导提示，低于 30 条有效样本显式提醒）。
     */
    public static SampleConfidence evaluateSampleConfidence(int uniqueJobCount, int salaryValidCount) {
        int effective = Math.min(Math.max(0, uniqueJobCount), Math.max(0, salaryValidCount));
        if (uniqueJobCount <= 0) {
            return SampleConfidence.builder()
                    .level("NONE")
                    .label("暂无样本")
                    .lowSampleWarning(false)
                    .recommendedMinSamples(RECOMMENDED_MIN_SAMPLES)
                    .effectiveSampleCount(0)
                    .message("当前筛选条件下暂无岗位样本，可放宽筛选条件或采集几轮岗位后查看行情。")
                    .build();
        }
        if (salaryValidCount <= 0) {
            return SampleConfidence.builder()
                    .level("INSUFFICIENT")
                    .label("暂无有效薪资")
                    .lowSampleWarning(true)
                    .recommendedMinSamples(RECOMMENDED_MIN_SAMPLES)
                    .effectiveSampleCount(0)
                    .message("当前共有 " + uniqueJobCount + " 个去重岗位，但暂无可解析薪资（多为面议），建议多采集几轮后再作为谈薪议价参考。")
                    .build();
        }
        if (effective < INSUFFICIENT_SAMPLE_THRESHOLD) {
            return SampleConfidence.builder()
                    .level("INSUFFICIENT")
                    .label("样本积累中")
                    .lowSampleWarning(true)
                    .recommendedMinSamples(RECOMMENDED_MIN_SAMPLES)
                    .effectiveSampleCount(effective)
                    .message("当前有效薪资样本仅 " + salaryValidCount + " 岗（建议达到 " + RECOMMENDED_MIN_SAMPLES
                            + " 岗以上），少量极高/极低薪岗位容易拉偏分位，建议多采集几轮后再作为谈薪议价参考。")
                    .build();
        }
        if (effective < RECOMMENDED_MIN_SAMPLES) {
            return SampleConfidence.builder()
                    .level("LOW")
                    .label("样本积累中")
                    .lowSampleWarning(true)
                    .recommendedMinSamples(RECOMMENDED_MIN_SAMPLES)
                    .effectiveSampleCount(effective)
                    .message("样本积累中（有效薪资 " + salaryValidCount + " / " + RECOMMENDED_MIN_SAMPLES
                            + " 岗，去重共 " + uniqueJobCount + " 岗），当前薪资分位与技能占比可先作趋势观察，多采集几轮后作为议价参考更稳妥。")
                    .build();
        }
        if (effective < HIGH_CONFIDENCE_MIN_SAMPLES) {
            return SampleConfidence.builder()
                    .level("MODERATE")
                    .label("参考可靠")
                    .lowSampleWarning(false)
                    .recommendedMinSamples(RECOMMENDED_MIN_SAMPLES)
                    .effectiveSampleCount(effective)
                    .message("当前有效薪资样本 " + salaryValidCount + " 岗（去重共 " + uniqueJobCount
                            + " 岗），薪资分位与技能分布具备良好议价参考价值。")
                    .build();
        }
        return SampleConfidence.builder()
                .level("HIGH")
                .label("高置信样本")
                .lowSampleWarning(false)
                .recommendedMinSamples(RECOMMENDED_MIN_SAMPLES)
                .effectiveSampleCount(effective)
                .message("当前有效薪资样本 " + salaryValidCount + " 岗（去重共 " + uniqueJobCount
                        + " 岗），样本充足，可稳定作为谈薪与方向判断基准。")
                .build();
    }

    /**
     * M2-A：全行业 7 档月薪分布直方图（覆盖应届/基层 <8K 到高阶 50K+，并标注命中用户期望区间的档位）。
     */
    public static List<SalaryHistogramBucket> buildSalaryHistogram(List<Double> salaries, PreferenceProfileDto profile) {
        record RangeDef(String label, Double minK, Double maxK) {}
        List<RangeDef> defs = List.of(
                new RangeDef("<8K", null, 8.0),
                new RangeDef("8-12K", 8.0, 12.0),
                new RangeDef("12-18K", 12.0, 18.0),
                new RangeDef("18-25K", 18.0, 25.0),
                new RangeDef("25-35K", 25.0, 35.0),
                new RangeDef("35-50K", 35.0, 50.0),
                new RangeDef("50K+", 50.0, null)
        );
        int[] counts = new int[defs.size()];
        int total = 0;
        if (salaries != null) {
            for (Double k : salaries) {
                if (k == null) continue;
                total++;
                if (k < 8.0) counts[0]++;
                else if (k < 12.0) counts[1]++;
                else if (k < 18.0) counts[2]++;
                else if (k < 25.0) counts[3]++;
                else if (k < 35.0) counts[4]++;
                else if (k < 50.0) counts[5]++;
                else counts[6]++;
            }
        }
        Integer expMin = profile != null ? profile.getExpectedSalaryMinK() : null;
        Integer expMax = profile != null ? profile.getExpectedSalaryMaxK() : null;
        boolean hasExp = (expMin != null && expMin > 0) || (expMax != null && expMax > 0);
        double lo = expMin != null && expMin > 0 ? expMin.doubleValue() : 0.0;
        double hi = expMax != null && expMax > 0 ? expMax.doubleValue() : Double.POSITIVE_INFINITY;
        if (hi < lo) {
            double tmp = lo;
            lo = hi;
            hi = tmp;
        }

        List<SalaryHistogramBucket> out = new ArrayList<>(defs.size());
        for (int i = 0; i < defs.size(); i++) {
            RangeDef d = defs.get(i);
            double bMin = d.minK() != null ? d.minK() : 0.0;
            double bMax = d.maxK() != null ? d.maxK() : Double.POSITIVE_INFINITY;
            boolean inExpected = hasExp && bMin <= hi && bMax > lo;
            out.add(SalaryHistogramBucket.builder()
                    .label(d.label())
                    .minK(d.minK())
                    .maxK(d.maxK())
                    .jobCount(counts[i])
                    .sharePct(total > 0 ? round1(counts[i] * 100.0 / total) : 0.0)
                    .inExpectedRange(inExpected)
                    .build());
        }
        return out;
    }

    private MarketInsightResponse analyzeAggregatedEntries(
            boolean crossPlatform,
            List<String> includedPlatforms,
            String sourceLabel,
            String dedupKeyRule,
            List<AggregatedJobEntry> entries,
            List<PlatformBreakdownItem> platformBreakdown,
            List<NameCount> sourceKeywordCounts,
            int rawMatchedRows,
            int crossPlatformMergedCount,
            int excludedFilteredCount,
            boolean allowFiltered,
            boolean includeInactive,
            int windowDays,
            PreferenceProfileDto profile,
            String location,
            LocalDateTime refNow,
            Map<String, String> preScreenGradesByKey,
            Map<String, Double> preScreenScoresByKey,
            String sourceFilter,
            int keywordSearchSampleCount,
            int expectFeedSampleCount,
            int favoriteSampleCount
    ) {
        int demoteDays = (profile != null && profile.getUnseenDemoteDays() != null) ? profile.getUnseenDemoteDays() : 14;
        LocalDateTime windowCutoff = windowDays > 0 ? refNow.minusDays(windowDays) : null;
        Map<String, String> gradeLookup = preScreenGradesByKey != null ? preScreenGradesByKey : Collections.emptyMap();
        Map<String, Double> scoreLookup = preScreenScoresByKey != null ? preScreenScoresByKey : Collections.emptyMap();

        List<BossJobDataEntity> uniqueJobs = new ArrayList<>(entries.size());
        for (AggregatedJobEntry e : entries) {
            uniqueJobs.add(e.job());
        }

        // 3. 计算时间窗边界与各图有效样本分母
        LocalDate minDate = null;
        LocalDate maxDate = null;
        int activeCount = 0;
        int activeHrJobCount = 0;
        int staleHrJobCount = 0;
        int salaryValidCount = 0;
        int jdValidCount = 0;
        int observedValidCount = 0;
        int delivered = 0, pending = 0, filtered = 0, failed = 0;
        int highGradeJobCount = 0;
        int scoredJobCount = 0;
        List<Double> allSalaries = new ArrayList<>();

        Map<String, List<BossJobDataEntity>> jobsByTier = new LinkedHashMap<>();
        for (String tier : MarketInsightModels.SENIORITY_ORDER) {
            jobsByTier.put(tier, new ArrayList<>());
        }
        Map<String, List<BossJobDataEntity>> jobsByExperience = new LinkedHashMap<>();
        for (String expLabel : MarketInsightModels.EXPERIENCE_ORDER) {
            jobsByExperience.put(expLabel, new ArrayList<>());
        }
        Map<String, Integer> gradeMap = new LinkedHashMap<>();
        for (String g : List.of("S", "A", "B", "C", "D")) {
            gradeMap.put(g, 0);
        }
        int unscoredCount = 0;

        Map<String, Integer> deliveryMap = new LinkedHashMap<>();
        Map<String, Integer> degreeMap = new LinkedHashMap<>();
        Map<String, Integer> scaleMap = new LinkedHashMap<>();
        Map<String, Integer> salaryBucketMap = new LinkedHashMap<>();
        for (String b : List.of("<10K", "10-15K", "15-20K", "20-30K", "30-50K", "50K+")) {
            salaryBucketMap.put(b, 0);
        }

        Map<LocalDate, Integer> discoveryByDate = new TreeMap<>();
        Map<String, Integer> obsDurationMap = new LinkedHashMap<>();
        for (String b : List.of("1天(首次观测)", "2-7天", "8-14天", "15-30天", "30天以上(长期挂牌)")) {
            obsDurationMap.put(b, 0);
        }
        int longStandingCount = 0;

        LocalDateTime activeRecencyCutoff = refNow.minusDays(Math.max(1, demoteDays));

        for (AggregatedJobEntry entry : entries) {
            BossJobDataEntity job = entry.job();
            LocalDateTime discoveryTs = job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt();
            LocalDateTime latestTs = latestTimestamp(job);
            if (discoveryTs != null) {
                LocalDate d = discoveryTs.toLocalDate();
                if (minDate == null || d.isBefore(minDate)) minDate = d;
                if (maxDate == null || d.isAfter(maxDate)) maxDate = d;
                if (windowCutoff == null || !discoveryTs.isBefore(windowCutoff)) {
                    discoveryByDate.merge(d, 1, Integer::sum);
                }
            }
            if (latestTs != null) {
                LocalDate d = latestTs.toLocalDate();
                if (minDate == null || d.isBefore(minDate)) minDate = d;
                if (maxDate == null || d.isAfter(maxDate)) maxDate = d;
            }

            if (isCurrentlyActiveJob(job, activeRecencyCutoff, refNow)) {
                activeCount++;
            }
            if (isActiveHrStatus(BossService.recentHrStatus(job, refNow))) {
                activeHrJobCount++;
            } else if (BossService.isExpiredPositiveHrStatus(job, refNow)) {
                staleHrJobCount++;
            }

            String grade = gradeLookup.get(entry.evalLookupKey());
            if (grade != null && gradeMap.containsKey(grade)) {
                scoredJobCount++;
                gradeMap.merge(grade, 1, Integer::sum);
                if ("S".equals(grade) || "A".equals(grade)) {
                    highGradeJobCount++;
                }
            } else {
                unscoredCount++;
            }

            String ds = nonBlankOr(job.getDeliveryStatus(), "未标注");
            deliveryMap.merge(ds, 1, Integer::sum);
            if ("已投递".equals(ds)) delivered++;
            else if ("未投递".equals(ds)) pending++;
            else if ("已过滤".equals(ds)) filtered++;
            else if ("投递失败".equals(ds)) failed++;

            degreeMap.merge(nonBlankOr(job.getDegree(), "未标注"), 1, Integer::sum);
            scaleMap.merge(normalizeCompanyScale(job.getCompanyScale()), 1, Integer::sum);

            // 无循环污染职级分层（严格不触碰薪资）
            String tier = classifySeniority(job);
            jobsByTier.get(tier).add(job);
            String expBucket = normalizeExperienceBucket(job.getExperience());
            jobsByExperience.computeIfAbsent(expBucket, k -> new ArrayList<>()).add(job);

            if (!"NOTICE".equalsIgnoreCase(job.getEntryType())) {
                BossService.SalaryInfo sal = BossService.parseSalary(job.getSalary());
                if (sal != null && sal.medianK != null) {
                    salaryValidCount++;
                    allSalaries.add(sal.medianK);
                    salaryBucketMap.merge(toSalaryBucket(sal.medianK), 1, Integer::sum);
                }
            }

            if (hasJdContent(job)) {
                jdValidCount++;
            }

            // 仅统计具有真实观测时间（firstSeenAt & lastSeenAt）的样本
            if (job.getFirstSeenAt() != null && job.getLastSeenAt() != null) {
                observedValidCount++;
                long days = Math.max(1L, Duration.between(job.getFirstSeenAt(), job.getLastSeenAt()).toDays() + 1L);
                if (days >= 30) {
                    longStandingCount++;
                    obsDurationMap.merge("30天以上(长期挂牌)", 1, Integer::sum);
                } else if (days >= 15) {
                    obsDurationMap.merge("15-30天", 1, Integer::sum);
                } else if (days >= 8) {
                    obsDurationMap.merge("8-14天", 1, Integer::sum);
                } else if (days >= 2) {
                    obsDurationMap.merge("2-7天", 1, Integer::sum);
                } else {
                    obsDurationMap.merge("1天(首次观测)", 1, Integer::sum);
                }
            }
        }

        if (unscoredCount > 0) {
            gradeMap.put("未评分", unscoredCount);
        }

        Collections.sort(allSalaries);
        Double overallP25 = percentile(allSalaries, 0.25);
        Double overallMedian = percentile(allSalaries, 0.50);
        Double overallP75 = percentile(allSalaries, 0.75);
        Double overallAvg = average(allSalaries);
        List<SalaryHistogramBucket> salaryHistogram = buildSalaryHistogram(allSalaries, profile);

        // 4. 各职级分布 + 挂牌薪资分位
        int totalUnique = uniqueJobs.size();
        List<SeniorityBucket> seniorityStats = new ArrayList<>();
        for (String tier : MarketInsightModels.SENIORITY_ORDER) {
            List<BossJobDataEntity> tierJobs = jobsByTier.get(tier);
            List<Double> tierSalaries = new ArrayList<>();
            for (BossJobDataEntity j : tierJobs) {
                if ("NOTICE".equalsIgnoreCase(j.getEntryType())) continue;
                BossService.SalaryInfo s = BossService.parseSalary(j.getSalary());
                if (s != null && s.medianK != null) {
                    tierSalaries.add(s.medianK);
                }
            }
            Collections.sort(tierSalaries);
            seniorityStats.add(SeniorityBucket.builder()
                    .tierCode(tier)
                    .tierLabel(MarketInsightModels.SENIORITY_LABELS.getOrDefault(tier, tier))
                    .jobCount(tierJobs.size())
                    .sharePct(totalUnique > 0 ? round1(tierJobs.size() * 100.0 / totalUnique) : 0.0)
                    .salaryValidCount(tierSalaries.size())
                    .p25K(percentile(tierSalaries, 0.25))
                    .medianK(percentile(tierSalaries, 0.50))
                    .p75K(percentile(tierSalaries, 0.75))
                    .avgK(average(tierSalaries))
                    .minK(tierSalaries.isEmpty() ? null : round1(tierSalaries.get(0)))
                    .maxK(tierSalaries.isEmpty() ? null : round1(tierSalaries.get(tierSalaries.size() - 1)))
                    .build());
        }

        // 4B. 平台原生经验年限分布 + 挂牌薪资分位（零推断口径）
        List<ExperienceBucket> experienceStats = new ArrayList<>();
        for (Map.Entry<String, List<BossJobDataEntity>> entry : jobsByExperience.entrySet()) {
            List<BossJobDataEntity> expJobs = entry.getValue();
            if (expJobs.isEmpty()) continue;
            List<Double> expSalaries = new ArrayList<>();
            for (BossJobDataEntity j : expJobs) {
                if ("NOTICE".equalsIgnoreCase(j.getEntryType())) continue;
                BossService.SalaryInfo s = BossService.parseSalary(j.getSalary());
                if (s != null && s.medianK != null) {
                    expSalaries.add(s.medianK);
                }
            }
            Collections.sort(expSalaries);
            experienceStats.add(ExperienceBucket.builder()
                    .experienceLabel(entry.getKey())
                    .jobCount(expJobs.size())
                    .sharePct(totalUnique > 0 ? round1(expJobs.size() * 100.0 / totalUnique) : 0.0)
                    .salaryValidCount(expSalaries.size())
                    .p25K(percentile(expSalaries, 0.25))
                    .medianK(percentile(expSalaries, 0.50))
                    .p75K(percentile(expSalaries, 0.75))
                    .avgK(average(expSalaries))
                    .minK(expSalaries.isEmpty() ? null : round1(expSalaries.get(0)))
                    .maxK(expSalaries.isEmpty() ? null : round1(expSalaries.get(expSalaries.size() - 1)))
                    .build());
        }

        // 5. 跨行业 JD 高频技能 + 分类分布 + 用户技能缺口高亮 + 对应挂牌均薪
        List<SkillFrequencyItem> topSkills = computeTopSkills(uniqueJobs, jdValidCount, profile);
        List<String> topGapSkills = topSkills.stream()
                .filter(s -> "GAP".equals(s.getUserSkillStatus()))
                .limit(5)
                .map(SkillFrequencyItem::getSkill)
                .collect(Collectors.toList());
        Map<String, Integer> skillCategoryCounts = new LinkedHashMap<>();
        for (SkillFrequencyItem sk : topSkills) {
            if (sk.getCategoryLabel() != null && !sk.getCategoryLabel().isBlank()) {
                skillCategoryCounts.merge(sk.getCategoryLabel(), sk.getJobCount(), Integer::sum);
            }
        }

        // 6. 区域/商圈岗位密度 × 均薪（高亮用户偏好区域）
        List<DistrictStatItem> districtStats = computeDistrictStats(uniqueJobs, profile, crossPlatform);

        // 7. 公司规模 × 挂牌均薪
        List<CompanyScaleStatItem> companyScaleStats = computeCompanyScaleStats(uniqueJobs);

        // 8. 行业 TOP8 × 融资阶段堆叠矩阵
        List<IndustryFinancingRow> industryMatrix = computeIndustryFinancingMatrix(uniqueJobs);

        // 9. 每日首次发现趋势（最多展示最近 30 个有数据日期，按时间升序）
        List<NameCount> dailyTrend = discoveryByDate.entrySet().stream()
                .map(e -> new NameCount(e.getKey().format(DATE_FMT), e.getValue()))
                .collect(Collectors.toList());
        if (dailyTrend.size() > 30) {
            dailyTrend = dailyTrend.subList(dailyTrend.size() - 30, dailyTrend.size());
        }

        // 10. 当前高活跃招聘公司 TOP10（仅计有效在招样本）
        List<ActiveCompanyItem> topCompanies = computeTopActiveCompanies(uniqueJobs, activeRecencyCutoff, refNow, crossPlatform);

        // 11. 岗位商圈地图数据（与上方看板共用 100% 一致的去重与筛选口径，0 外网耗时）
        GeoMapData geoMap = computeGeoMapData(
                entries,
                profile,
                location,
                gradeLookup,
                scoreLookup,
                refNow
        );

        // 12. 岗位新鲜度 / 生命周期结构 & 近期招聘条件异动动态
        VacancyLifecycleSummary vacancyLifecycle = computeVacancyLifecycle(includedPlatforms, entries, refNow);

        SampleConfidence confidence = evaluateSampleConfidence(totalUnique, salaryValidCount);

        int personalizedInDisplayed = 0;
        for (BossJobDataEntity j : uniqueJobs) {
            String st = com.zeqi.application.scoring.platform.CanonicalJob.normalizeSourceType(j.getSourceType());
            if (com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED.equals(st)
                    || com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_FAVORITE.equals(st)) {
                personalizedInDisplayed++;
            }
        }
        double personalizedRatioPct = totalUnique > 0 ? round1(personalizedInDisplayed * 100.0 / totalUnique) : 0.0;

        SampleMeta meta = SampleMeta.builder()
                .sourceLabel(sourceLabel)
                .dedupKeyRule(dedupKeyRule)
                .windowDays(Math.max(0, windowDays))
                .includeInactive(includeInactive)
                .includeFiltered(allowFiltered)
                .excludedFilteredCount(excludedFilteredCount)
                .windowStart(windowCutoff != null ? windowCutoff.toLocalDate().format(DATE_FMT)
                        : minDate != null ? minDate.format(DATE_FMT) : "-")
                .windowEnd(windowCutoff != null || maxDate == null ? refNow.toLocalDate().format(DATE_FMT) : maxDate.format(DATE_FMT))
                .rawMatchedRows(rawMatchedRows)
                .uniqueJobCount(totalUnique)
                .activeJobCount(activeCount)
                .salaryValidCount(salaryValidCount)
                .jdValidCount(jdValidCount)
                .observedValidCount(observedValidCount)
                .crossPlatform(crossPlatform)
                .includedPlatforms(List.copyOf(includedPlatforms))
                .crossPlatformMergedCount(crossPlatformMergedCount)
                .confidence(confidence)
                .sourceFilter(BossRecommendationService.normalizeSourceFilter(sourceFilter))
                .keywordSearchSampleCount(keywordSearchSampleCount)
                .expectFeedSampleCount(expectFeedSampleCount)
                .favoriteSampleCount(favoriteSampleCount)
                .personalizedRatioPct(personalizedRatioPct)
                .build();

        OverviewKpi kpi = OverviewKpi.builder()
                .uniqueJobs(totalUnique)
                .activeJobs(activeCount)
                .deliveredJobs(delivered)
                .pendingJobs(pending)
                .filteredJobs(filtered)
                .failedJobs(failed)
                .salaryP25K(overallP25)
                .salaryMedianK(overallMedian)
                .salaryP75K(overallP75)
                .salaryAvgK(overallAvg)
                .salaryValidCount(salaryValidCount)
                .expectedSalaryMinK(profile != null ? profile.getExpectedSalaryMinK() : null)
                .expectedSalaryMaxK(profile != null ? profile.getExpectedSalaryMaxK() : null)
                .activeHrJobCount(activeHrJobCount)
                .activeHrRatioPct(totalUnique > 0 ? round1(activeHrJobCount * 100.0 / totalUnique) : null)
                .staleHrJobCount(staleHrJobCount)
                .highGradeJobCount(highGradeJobCount)
                .highGradeRatioPct(totalUnique > 0 && scoredJobCount > 0 ? round1(highGradeJobCount * 100.0 / totalUnique) : null)
                .longStandingCount(longStandingCount)
                .longStandingRatioPct(observedValidCount > 0 ? round1(longStandingCount * 100.0 / observedValidCount) : null)
                .observedValidCount(observedValidCount)
                .build();

        return MarketInsightResponse.builder()
                .meta(meta)
                .kpi(kpi)
                .seniorityStats(seniorityStats)
                .experienceStats(experienceStats)
                .topSkills(topSkills)
                .topGapSkills(topGapSkills)
                .districtStats(districtStats)
                .companyScaleStats(companyScaleStats)
                .financingStageOrder(MarketInsightModels.FINANCING_BUCKETS)
                .industryFinancingMatrix(industryMatrix)
                .dailyDiscoveryTrend(dailyTrend)
                .observationDurationBuckets(mapToNameCounts(obsDurationMap, false))
                .topActiveCompanies(topCompanies)
                .gradeBreakdown(mapToNameCounts(gradeMap, false))
                .deliveryStatusBreakdown(mapToNameCounts(deliveryMap, true))
                .degreeBreakdown(mapToNameCounts(degreeMap, true))
                .salaryBuckets(mapToNameCounts(salaryBucketMap, false))
                .salaryHistogram(salaryHistogram)
                .platformBreakdown(platformBreakdown)
                .skillCategoryBreakdown(mapToNameCounts(skillCategoryCounts, true))
                .companyScaleBreakdown(mapToNameCounts(scaleMap, true))
                .geoMap(geoMap)
                .vacancyLifecycle(vacancyLifecycle)
                .sourceKeywordCounts(sourceKeywordCounts)
                .aiSummaryAvailable(isAiConfigured())
                .build();
    }

    /**
     * 无循环污染岗位职级判定器：
     * 严禁读取 salary 字段！仅依据岗位标题、JD 职责描述与经验要求归入 6 档互斥职级，
     * 并将「资深专家/架构」与「管理岗」严格区分，同时收紧「专家/主管」等易通胀头衔的经验校验。
     */
    public static String classifySeniority(BossJobDataEntity job) {
        if (job == null) return MarketInsightModels.TIER_UNSPECIFIED;
        String title = safe(job.getJobName()).toLowerCase(Locale.ROOT);
        String jd = safe(job.getJobDescription()).toLowerCase(Locale.ROOT);
        String exp = safe(job.getExperience()).toLowerCase(Locale.ROOT);

        boolean titleExplicitJunior = containsAnyChineseOrWord(title,
                "实习", "应届", "校招", "管培", "助理", "初级", "junior", "intern", "trainee");
        int expRank = JobChangeLogService.experienceRank(exp);
        boolean expIsJunior = exp.contains("在校") || exp.contains("应届")
                || expRank == 1 || expRank == 2;
        boolean expIsMid = expRank == 3;
        boolean expIsSenior = expRank == 4 || expRank == 5 || exp.contains("10年+");

        // 0. 显式初级/实习/助理头衔直接锁定基层（防止「总经理助理」「架构师助理」「高级实习生」误升档）
        if (titleExplicitJunior) {
            return MarketInsightModels.TIER_JUNIOR;
        }

        // 1. 管理岗（排除产品经理/项目经理/客户经理/销售经理/运营经理等非带队头衔；
        //    一线「主管/组长」若仅要求 1-3 年及以下经验，不与总监/总经理混档，转入中层/骨干）
        boolean titleCoreManagement = containsAnyChineseOrWord(title,
                "总监", "副总裁", "总经理", "cto", "cio", "ceo", "coo", "vp", "director", "head of",
                "技术经理", "研发经理", "开发经理", "工程经理", "算法经理", "测试经理", "运维经理", "部门经理",
                "团队负责人", "研发负责人", "技术负责人", "部门负责人",
                "tech lead", "team lead", "engineering manager");
        boolean titleFrontlineSupervisor = containsAnyChineseOrWord(title, "主管", "组长");
        boolean jdTeamManagement = !expIsJunior && containsAnyChineseOrWord(jd,
                "带领研发团队", "带领技术团队", "管理研发团队", "管理技术团队", "团队梯队建设", "梯队建设", "负责团队管理", "下属绩效");
        if (titleCoreManagement || (titleFrontlineSupervisor && !expIsJunior) || jdTeamManagement) {
            return MarketInsightModels.TIER_MANAGEMENT;
        }

        // 2. 资深专家 / 架构师（独立于管理岗；
        //    收紧泛化「专家」二字：仅显式技术/架构/首席专家直接入档，泛化「XX专家」需 5 年以上经验，
        //    防止 1-3 年「临床医学专家/客服专家」等跨行业头衔误拉低顶档水位）
        boolean titleExplicitExpert = containsAnyChineseOrWord(title,
                "架构师", "技术专家", "资深专家", "算法专家", "研发专家", "安全专家", "系统专家", "数据专家",
                "首席", "architect", "staff", "principal", "fellow");
        boolean titleGenericExpert = !titleExplicitExpert && containsAnyChineseOrWord(title, "专家");
        boolean jdOrgArch = expIsSenior
                && containsAnyChineseOrWord(jd, "整体架构规划", "公司级架构", "技术演进路线", "顶层架构设计");
        if (titleExplicitExpert || (titleGenericExpert && expIsSenior) || jdOrgArch) {
            return MarketInsightModels.TIER_STAFF_EXPERT;
        }

        // 3. 高级 / 资深（显式高级头衔、3-5 年泛化「XX专家」如业务落地专家、或 5 年以上经验）
        boolean titleSenior = containsAnyChineseOrWord(title,
                "高级", "资深", "高工", "主程", "核心开发", "核心研发", "senior", "sr");
        if (titleSenior || (titleGenericExpert && expIsMid) || expIsSenior) {
            return MarketInsightModels.TIER_SENIOR;
        }

        // 4. 一线小组长/主管（1-3 年经验）及显式中层骨干/内容主创头衔
        boolean titleMidBackbone = titleFrontlineSupervisor
                || containsAnyChineseOrWord(title, "中级", "骨干", "主编", "主美", "主策",
                "美术指导", "创意指导", "艺术指导", "设计指导");
        if (titleMidBackbone) {
            return MarketInsightModels.TIER_MID;
        }

        // 5. 基层 / 初级（0-3 年经验兜底）
        if (expIsJunior) {
            return MarketInsightModels.TIER_JUNIOR;
        }

        // 6. 中层 / 骨干（3-5 年经验、或 JD 强调独立负责核心模块）
        if (expIsMid || containsAnyChineseOrWord(jd, "独立负责", "独立完成核心", "独立设计")) {
            return MarketInsightModels.TIER_MID;
        }

        return MarketInsightModels.TIER_UNSPECIFIED;
    }

    /**
     * 归一化跨平台经验要求标签，用于「按经验年限 × 挂牌月薪」零推断视图与列表经验筛选。
     */
    public static String normalizeExperienceBucket(String rawExp) {
        String s = safe(rawExp);
        if (s.isEmpty() || s.matches(".*\\b(?:19|20)\\d{2}\\s*年.*")) return "未标注";
        if (s.contains("不限") || s.contains("无需") || s.contains("无经验")) return "经验不限";
        if (s.contains("在校") || s.contains("应届")) return "在校/应届";
        if (s.contains("10年以上") || s.contains("10年+")) return "10年以上";
        int rank = JobChangeLogService.experienceRank(s);
        return switch (rank) {
            case 1 -> "1年以内";
            case 2 -> "1-3年";
            case 3 -> "3-5年";
            case 4 -> "5-10年";
            case 5 -> "10年以上";
            default -> s;
        };
    }

    /**
     * 归一化融资阶段到 5 个可读桶，供堆叠柱图展示。
     */
    public static String normalizeFinancingBucket(String rawStage) {
        String s = safe(rawStage);
        if (s.isEmpty() || s.contains("不需要融资") || s.contains("不限")) {
            return "不需要融资/未标注";
        }
        if (PreScreenScoringService.isListedCompanyStage(s)) {
            return "已上市";
        }
        if (s.contains("C轮") || s.contains("D轮") || s.contains("以上") || s.contains("战略融资")) {
            return "成熟期(C/D轮+)";
        }
        if (s.contains("A轮") || s.contains("B轮")) {
            return "成长期(A/B轮)";
        }
        if (s.contains("天使") || s.contains("未融资") || s.contains("种子")) {
            return "早期/未融资";
        }
        return "不需要融资/未标注";
    }

    /**
     * 标准 R-7 线性插值分位数（确保 min <= P25 <= P50 <= P75 <= max）。
     */
    public static Double percentile(List<Double> sortedValues, double p) {
        if (sortedValues == null || sortedValues.isEmpty()) return null;
        if (sortedValues.size() == 1) return round1(sortedValues.get(0));
        double clampedP = Math.max(0.0, Math.min(1.0, p));
        double idx = clampedP * (sortedValues.size() - 1);
        int lo = (int) Math.floor(idx);
        int hi = (int) Math.ceil(idx);
        if (lo == hi) return round1(sortedValues.get(lo));
        double val = sortedValues.get(lo) + (idx - lo) * (sortedValues.get(hi) - sortedValues.get(lo));
        return round1(val);
    }

    private List<SkillFrequencyItem> computeTopSkills(
            List<BossJobDataEntity> uniqueJobs,
            int jdValidCount,
            PreferenceProfileDto profile
    ) {
        if (jdValidCount <= 0) return Collections.emptyList();

        Set<String> userCoreLower = toLowerSet(profile != null ? profile.getCoreSkills() : null);
        Set<String> userBonusLower = toLowerSet(profile != null ? profile.getBonusSkills() : null);

        // 组合跨行业当前生效词典（内置基准 + 用户覆盖/增量层）+ 用户自定义的额外核心/加分技能
        CrossIndustrySkillCatalog.CatalogSnapshot catalog = CrossIndustrySkillCatalog.currentSnapshot();
        List<CrossIndustrySkillCatalog.SkillDefinition> effectiveDict = new ArrayList<>(catalog.activeSkills());
        Set<String> coveredAliases = new HashSet<>(catalog.coveredTermsLower());
        List<String> userCustomCandidates = new ArrayList<>();
        if (profile != null && profile.getCoreSkills() != null) userCustomCandidates.addAll(profile.getCoreSkills());
        if (profile != null && profile.getBonusSkills() != null) userCustomCandidates.addAll(profile.getBonusSkills());
        for (String skill : userCustomCandidates) {
            String trimmed = safe(skill);
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty() && !catalog.disabledTermsLower().contains(lower) && coveredAliases.add(lower)) {
                effectiveDict.add(new CrossIndustrySkillCatalog.SkillDefinition(
                        trimmed, CrossIndustrySkillCatalog.CAT_USER_CUSTOM, List.of(lower)));
            }
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Double> salarySums = new LinkedHashMap<>();
        Map<String, Integer> salaryCounts = new LinkedHashMap<>();
        Map<String, CrossIndustrySkillCatalog.SkillDefinition> entryByCanonical = new LinkedHashMap<>();
        for (CrossIndustrySkillCatalog.SkillDefinition entry : effectiveDict) {
            counts.put(entry.canonical(), 0);
            salarySums.put(entry.canonical(), 0.0);
            salaryCounts.put(entry.canonical(), 0);
            entryByCanonical.put(entry.canonical(), entry);
        }

        for (BossJobDataEntity job : uniqueJobs) {
            if (!hasJdContent(job)) continue;
            BossService.SalaryInfo sal = BossService.parseSalary(job.getSalary());
            Double salMedian = (sal != null && sal.medianK != null) ? sal.medianK : null;
            List<String> labels = PreScreenScoringService.parseStringList(job.getJobLabels());
            String haystack = (safe(job.getJobName()) + " " + safe(job.getJobDescription()) + " " + String.join(" ", labels))
                    .toLowerCase(Locale.ROOT);
            for (CrossIndustrySkillCatalog.SkillDefinition entry : effectiveDict) {
                boolean matched = PreScreenScoringService.matchesTerm(haystack, entry.canonical());
                if (!matched) {
                    for (String alias : entry.aliases()) {
                        if (PreScreenScoringService.matchesTerm(haystack, alias)) {
                            matched = true;
                            break;
                        }
                    }
                }
                if (matched) {
                    counts.merge(entry.canonical(), 1, Integer::sum);
                    if (salMedian != null) {
                        salarySums.merge(entry.canonical(), salMedian, Double::sum);
                        salaryCounts.merge(entry.canonical(), 1, Integer::sum);
                    }
                }
            }
        }

        return counts.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .sorted((a, b) -> {
                    int cmp = Integer.compare(b.getValue(), a.getValue());
                    return cmp != 0 ? cmp : a.getKey().compareToIgnoreCase(b.getKey());
                })
                .limit(60)
                .map(e -> {
                    CrossIndustrySkillCatalog.SkillDefinition entry = entryByCanonical.get(e.getKey());
                    String status = resolveUserSkillStatus(entry, userCoreLower, userBonusLower);
                    int salCnt = salaryCounts.getOrDefault(e.getKey(), 0);
                    Double avgSal = salCnt > 0 ? round1(salarySums.getOrDefault(e.getKey(), 0.0) / salCnt) : null;
                    return SkillFrequencyItem.builder()
                            .skill(e.getKey())
                            .category(entry != null ? entry.category() : CrossIndustrySkillCatalog.CAT_GENERAL)
                            .categoryLabel(entry != null ? entry.categoryLabel() : "综合能力")
                            .jobCount(e.getValue())
                            .coveragePct(round1(e.getValue() * 100.0 / jdValidCount))
                            .salaryValidCount(salCnt)
                            .avgSalaryMedianK(avgSal)
                            .userSkillStatus(status)
                            .build();
                })
                .collect(Collectors.toList());
    }

    private record PreScreenSnapshotLookup(Map<String, String> gradesByJobKey, Map<String, Double> scoresByJobKey) {}

    private PreferenceProfileDto resolveAllTracksProfile() {
        PreferenceProfileDto aggregated = jobTrackService != null ? jobTrackService.resolveProfileForAllTracks() : null;
        if (aggregated != null) {
            return aggregated;
        }
        return preferenceProfileService != null ? preferenceProfileService.getOrCreateActiveProfile() : null;
    }

    private PreScreenSnapshotLookup loadEffectivePreScreenLookup(
            String platform,
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile
    ) {
        return loadEffectivePreScreenLookup(platform, allJobs, profile, null);
    }

    private PreScreenSnapshotLookup loadEffectivePreScreenLookup(
            String platform,
            List<BossJobDataEntity> allJobs,
            PreferenceProfileDto profile,
            Long trackId
    ) {
        if (evaluationMapper == null || allJobs == null || allJobs.isEmpty()) {
            return new PreScreenSnapshotLookup(Collections.emptyMap(), Collections.emptyMap());
        }
        String normPlatform = ScoringModels.normalizePlatform(platform);
        QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<JobEvaluationEntity>()
                .eq("platform", normPlatform)
                .eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN);
        if (trackId != null && trackId > 0) {
            qw.eq("track_id", trackId);
        }
        List<JobEvaluationEntity> rows = evaluationMapper.selectList(qw);
        Map<String, JobEvaluationEntity> byKey = new HashMap<>();
        if (rows != null) {
            for (JobEvaluationEntity row : rows) {
                if (row == null || row.getJobKey() == null) continue;
                JobEvaluationEntity prev = byKey.get(row.getJobKey());
                if (prev == null) {
                    byKey.put(row.getJobKey(), row);
                } else {
                    // 全部岗位视角下，同岗多轨取最高分快照（非红线优先）
                    double prevScore = Integer.valueOf(1).equals(prev.getVetoTriggered()) ? -1.0
                            : (prev.getTotalScore() != null ? prev.getTotalScore() : 0.0);
                    double curScore = Integer.valueOf(1).equals(row.getVetoTriggered()) ? -1.0
                            : (row.getTotalScore() != null ? row.getTotalScore() : 0.0);
                    if (curScore > prevScore) {
                        byKey.put(row.getJobKey(), row);
                    }
                }
            }
        }
        boolean mixed = trackId != null && BossRecommendationService.hasMixedPublishedVersions(allJobs, byKey);
        boolean useBlacklist = profile == null || profile.getHardVetoRules() == null
                || profile.getHardVetoRules().isVetoBlacklist();
        Set<String> companies = bossService != null && useBlacklist ? bossService.getBlackCompanies() : Set.of();
        Set<String> jobs = bossService != null && useBlacklist ? bossService.getBlackJobs() : Set.of();
        Set<String> recruiters = bossService != null && useBlacklist ? bossService.getBlackRecruiters() : Set.of();
        Map<String, String> gradeMap = new HashMap<>();
        Map<String, Double> scoreMap = new HashMap<>();
        for (BossJobDataEntity job : allJobs) {
            if (job == null) continue;
            String key = BossService.buildBossJobKey(job);
            if (key.isBlank()) continue;
            JobEvaluationEntity row = byKey.get(key);
            var summary = BossRecommendationService.applyLiveBlacklistGuard(
                    BossRecommendationService.toSummaryDto(row), job,
                    row != null && PreScreenScoringService.PRE_SCREEN_VERSION.equals(row.getPromptVersion()),
                    useBlacklist, companies, jobs, recruiters);
            if (summary == null || (mixed && !summary.isVetoTriggered())) continue;
            if (summary.getGrade() != null) gradeMap.put(key, summary.getGrade());
            if (summary.getTotalScore() != null) scoreMap.put(key, summary.getTotalScore());
        }
        return new PreScreenSnapshotLookup(gradeMap, scoreMap);
    }

    private GeoMapData computeGeoMapData(
            List<AggregatedJobEntry> entries,
            PreferenceProfileDto profile,
            String location,
            Map<String, String> gradeLookup,
            Map<String, Double> scoreLookup,
            LocalDateTime refNow
    ) {
        GeoLocationService geoSvc = this.geoLocationService != null
                ? this.geoLocationService : new GeoLocationService(null, null, null);
        Map<String, GeoLocationService.GeoCacheRecord> cacheMap = geoSvc.loadAllCache();
        boolean amapConfigured = geoSvc.isAmapKeyConfigured();
        String homeCity = profile != null && profile.getHomeCity() != null ? profile.getHomeCity().trim() : "";
        List<String> preferredDistricts = profile != null && profile.getPreferredDistricts() != null
                ? profile.getPreferredDistricts() : Collections.emptyList();

        List<Long> backfillJobIds = new ArrayList<>();
        Map<String, List<Long>> backfillJobIdsByPlatform = new LinkedHashMap<>();
        List<MapJobPoint> points = new ArrayList<>();
        int exactCount = 0;
        int estimatedCount = 0;
        int unlocatedCount = 0;
        double sumLng = 0.0;
        double sumLat = 0.0;
        int coordCount = 0;

        if (entries != null) {
            for (AggregatedJobEntry entry : entries) {
                if (entry == null || entry.job() == null) continue;
                BossJobDataEntity job = entry.job();
                if (GeoLocationService.isOverseasPlatform(entry.primaryPlatform(), adapterRegistry)
                        || GeoLocationService.isOverseasJobLocation(job)) continue;
                GeoLocationService.ResolvedGeo resolved = geoSvc.resolveForJob(job, cacheMap);
                if (!GeoLocationService.PRECISION_EXACT.equals(resolved.precision())) {
                    entry.sources().stream()
                            .filter(source -> source.job().getId() != null && !safe(source.job().getCompanyAddress()).isEmpty())
                            .filter(source -> !GeoLocationService.isOverseasPlatform(source.platform(), adapterRegistry))
                            .filter(source -> !GeoLocationService.isOverseasJobLocation(source.job()))
                            .findFirst().ifPresent(source -> {
                                Long id = source.job().getId();
                                backfillJobIds.add(id);
                                backfillJobIdsByPlatform.computeIfAbsent(source.platform(), key -> new ArrayList<>()).add(id);
                            });
                }
                String district = extractDistrict(job);
                String grade = gradeLookup.get(entry.evalLookupKey());
                Double totalScore = scoreLookup.get(entry.evalLookupKey());
                BossService.SalaryInfo sal = BossService.parseSalary(job.getSalary());
                boolean preferred = isPreferredDistrict(district, preferredDistricts);

                if (resolved.hasCoordinate()) {
                    if (GeoLocationService.PRECISION_EXACT.equals(resolved.precision())) {
                        exactCount++;
                    } else {
                        estimatedCount++;
                    }
                    sumLng += resolved.longitude();
                    sumLat += resolved.latitude();
                    coordCount++;
                } else {
                    unlocatedCount++;
                }

                points.add(MapJobPoint.builder()
                        .id(job.getId())
                        .platform(entry.primaryPlatform())
                        .platformLabel(ScoringModels.platformShortLabel(entry.primaryPlatform()))
                        .sourcePlatforms(entry.sourcePlatforms())
                        .jobName(job.getJobName())
                        .companyName(job.getCompanyName())
                        .salary(job.getSalary())
                        .salaryMedianK(sal != null && sal.medianK != null ? round1(sal.medianK) : null)
                        .location(job.getLocation())
                        .city(marketCity(job))
                        .district(district)
                        .businessDistrict(resolved.businessDistrict())
                        .buildingName(resolved.buildingName())
                        .companyAddress(job.getCompanyAddress())
                        .longitude(resolved.longitude())
                        .latitude(resolved.latitude())
                        .geoPrecision(resolved.precision())
                        .geoSource(resolved.geoSource())
                        .grade(grade)
                        .totalScore(totalScore)
                        .hrActiveStatus(job.getHrActiveStatus())
                        .activeHr(isActiveHrStatus(BossService.recentHrStatus(job, refNow)))
                        .deliveryStatus(job.getDeliveryStatus())
                        .industry(job.getIndustry())
                        .companyScale(job.getCompanyScale())
                        .financingStage(job.getFinancingStage())
                        .experience(job.getExperience())
                        .degree(job.getDegree())
                        .jobUrl(job.getJobUrl())
                        .preferredDistrict(preferred)
                        .build());
            }
        }

        Double centerLng = null;
        Double centerLat = null;
        if (coordCount > 0) {
            centerLng = Math.round((sumLng / coordCount) * 1_000_000.0) / 1_000_000.0;
            centerLat = Math.round((sumLat / coordCount) * 1_000_000.0) / 1_000_000.0;
        } else {
            String filteredCity = GeoLocationService.extractDomesticCity(location);
            GeoLocationService.GeoPoint fallbackCenter = GeoLocationService.lookupCityCenter(
                    filteredCity.isEmpty() ? homeCity : filteredCity);
            if (fallbackCenter != null) {
                centerLng = fallbackCenter.lng();
                centerLat = fallbackCenter.lat();
            }
        }

        return GeoMapData.builder()
                .amapKeyConfigured(amapConfigured)
                .totalJobCount(entries != null ? entries.size() : 0)
                .exactCount(exactCount)
                .estimatedCount(estimatedCount)
                .backfillJobIds(backfillJobIds)
                .backfillJobIdsByPlatform(backfillJobIdsByPlatform)
                .unlocatedCount(unlocatedCount)
                .homeCity(homeCity)
                .centerLng(centerLng)
                .centerLat(centerLat)
                .points(points)
                .build();
    }

    private VacancyLifecycleSummary computeVacancyLifecycle(
            List<String> includedPlatforms,
            List<AggregatedJobEntry> entries,
            LocalDateTime refNow
    ) {
        Map<String, Integer> stageMap = new LinkedHashMap<>();
        stageMap.put("新出热岗 (增量≤7天·HR活跃)", 0);
        stageMap.put("近期新岗 (增量≤7天)", 0);
        stageMap.put("基线追踪 (首批存量·观察中)", 0);
        stageMap.put("常规在招", 0);
        stageMap.put("长挂待甄别 (≥21天·HR活跃)", 0);
        stageMap.put("疑似僵尸 (≥30天·HR偏冷)", 0);
        stageMap.put("已停招 / 招满", 0);

        Map<String, Set<String>> validKeysByPlatform = new HashMap<>();
        int closedCount = 0;
        List<Double> closedVacancyDaysList = new ArrayList<>();

        if (entries != null) {
            for (AggregatedJobEntry entry : entries) {
                if (entry == null || entry.job() == null) continue;
                BossJobDataEntity job = entry.job();
                for (SourceJob source : entry.sources()) {
                    if (!source.jobKey().isBlank()) {
                        validKeysByPlatform.computeIfAbsent(source.platform(), k -> new HashSet<>()).add(source.jobKey());
                    }
                }

                Long observedDays = null;
                if (job.getFirstSeenAt() != null && job.getLastSeenAt() != null) {
                    observedDays = Math.max(1L, Duration.between(job.getFirstSeenAt(), job.getLastSeenAt()).toDays() + 1L);
                }
                BossRecommendationService.VacancyStage st = BossRecommendationService.evaluateVacancyStage(job, observedDays, refNow);
                switch (st.code()) {
                    case "FRESH_HOT" -> stageMap.merge("新出热岗 (增量≤7天·HR活跃)", 1, Integer::sum);
                    case "FRESH" -> stageMap.merge("近期新岗 (增量≤7天)", 1, Integer::sum);
                    case "BASELINE" -> stageMap.merge("基线追踪 (首批存量·观察中)", 1, Integer::sum);
                    case "LONG_ACTIVE" -> stageMap.merge("长挂待甄别 (≥21天·HR活跃)", 1, Integer::sum);
                    case "ZOMBIE_RISK" -> stageMap.merge("疑似僵尸 (≥30天·HR偏冷)", 1, Integer::sum);
                    case "CLOSED" -> {
                        stageMap.merge("已停招 / 招满", 1, Integer::sum);
                        closedCount++;
                        LocalDateTime start = job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt();
                        LocalDateTime end = job.getClosedAt() != null ? job.getClosedAt() : job.getLastSeenAt();
                        if (start != null && end != null && !end.isBefore(start)) {
                            closedVacancyDaysList.add((double) Math.max(1L, Duration.between(start, end).toDays() + 1L));
                        }
                    }
                    default -> stageMap.merge("常规在招", 1, Integer::sum);
                }
            }
        }

        List<ScoringModels.JobChangeItemDto> allMatchedChanges = new ArrayList<>();
        Map<String, Integer> changeCounts = new LinkedHashMap<>();
        if (jobChangeLogService != null && !validKeysByPlatform.isEmpty()) {
            List<String> platformsToScan = includedPlatforms != null && !includedPlatforms.isEmpty()
                    ? includedPlatforms : new ArrayList<>(validKeysByPlatform.keySet());
            for (String pf : platformsToScan) {
                Set<String> pfKeys = validKeysByPlatform.get(pf);
                if (pfKeys == null || pfKeys.isEmpty()) continue;
                List<ScoringModels.JobChangeItemDto> feed = jobChangeLogService.loadRecentChangesFeed(
                        ScoringModels.normalizePlatform(pf), 30, Integer.MAX_VALUE);
                for (ScoringModels.JobChangeItemDto item : feed) {
                    if (item == null || !pfKeys.contains(item.getJobKey())) continue;
                    String lbl = item.getChangeLabel() != null ? item.getChangeLabel() : JobChangeLogService.toShortLabel(item.getChangeType());
                    changeCounts.merge(lbl, 1, Integer::sum);
                    allMatchedChanges.add(item);
                }
            }
            allMatchedChanges.sort(Comparator.comparing(
                    ScoringModels.JobChangeItemDto::getDetectedAt,
                    Comparator.nullsLast(Comparator.reverseOrder())
            ));
        }
        List<ScoringModels.JobChangeItemDto> filteredChanges = allMatchedChanges.size() > 15
                ? new ArrayList<>(allMatchedChanges.subList(0, 15)) : allMatchedChanges;

        return VacancyLifecycleSummary.builder()
                .stageBreakdown(mapToNameCounts(stageMap, false))
                .closedJobCount(closedCount)
                .avgClosedVacancyDays(average(closedVacancyDaysList))
                .recentChangeCount(changeCounts.values().stream().mapToInt(Integer::intValue).sum())
                .changeTypeCounts(mapToNameCounts(changeCounts, true))
                .recentChanges(filteredChanges)
                .build();
    }

    private record DistrictScope(String city, String district) {}

    private static String marketCity(BossJobDataEntity job) {
        String city = GeoLocationService.extractCity(job.getLocation(), job.getCompanyAddress());
        return switch (city) {
            case "不限", "全国", "未知", "未标注", "未标注城市", "远程" -> "";
            default -> city;
        };
    }

    private List<DistrictStatItem> computeDistrictStats(
            List<BossJobDataEntity> uniqueJobs,
            PreferenceProfileDto profile,
            boolean crossPlatform
    ) {
        if (uniqueJobs == null || uniqueJobs.isEmpty()) return Collections.emptyList();
        List<String> preferredDistricts = profile != null && profile.getPreferredDistricts() != null
                ? profile.getPreferredDistricts() : Collections.emptyList();

        boolean showCity = crossPlatform && uniqueJobs.stream().map(MarketInsightService::marketCity)
                .filter(city -> !city.isEmpty()).distinct().limit(2).count() > 1;
        String homeCity = profile != null ? GeoLocationService.normalizeCityName(profile.getHomeCity()) : "";
        Map<DistrictScope, List<BossJobDataEntity>> byDistrict = new LinkedHashMap<>();
        for (BossJobDataEntity job : uniqueJobs) {
            var scope = new DistrictScope(showCity ? marketCity(job) : "", extractDistrict(job));
            byDistrict.computeIfAbsent(scope, k -> new ArrayList<>()).add(job);
        }

        return byDistrict.entrySet().stream()
                .map(entry -> {
                    List<Double> salaries = new ArrayList<>();
                    for (BossJobDataEntity j : entry.getValue()) {
                        BossService.SalaryInfo s = BossService.parseSalary(j.getSalary());
                        if (s != null && s.medianK != null) salaries.add(s.medianK);
                    }
                    Collections.sort(salaries);
                    DistrictScope scope = entry.getKey();
                    String district = showCity ? nonBlankOr(scope.city(), "未标注城市") + "·" + scope.district() : scope.district();
                    return DistrictStatItem.builder()
                            .district(district)
                            .jobCount(entry.getValue().size())
                            .salaryValidCount(salaries.size())
                            .avgSalaryMedianK(average(salaries))
                            .medianSalaryK(percentile(salaries, 0.50))
                            .preferred((!showCity || homeCity.isEmpty() || homeCity.equals(scope.city()))
                                    && isPreferredDistrict(scope.district(), preferredDistricts))
                            .build();
                })
                .sorted((a, b) -> {
                    int cmp = Integer.compare(b.getJobCount(), a.getJobCount());
                    if (cmp != 0) return cmp;
                    double sa = a.getAvgSalaryMedianK() != null ? a.getAvgSalaryMedianK() : -1.0;
                    double sb = b.getAvgSalaryMedianK() != null ? b.getAvgSalaryMedianK() : -1.0;
                    return Double.compare(sb, sa);
                })
                .limit(10)
                .collect(Collectors.toList());
    }

    /**
     * 提取行政区/核心商圈名称（优先 location 第二段如「南宁·青秀区·东盟商务区」->「青秀区」，
     * 其次从 companyAddress 解析区/县/高新区/新区，最后回退 location 首段或「未标注区域」）。
     */
    public static String extractDistrict(BossJobDataEntity job) {
        if (job == null) return "未标注区域";
        String loc = safe(job.getLocation());
        String cityPrefix = "";
        if (!loc.isEmpty()) {
            String[] parts = LOCATION_SPLIT_PATTERN.split(loc);
            if (parts.length > 0) cityPrefix = parts[0].trim();
            if (parts.length >= 2 && !parts[1].isBlank()) {
                return parts[1].trim();
            }
        }
        String addr = safe(job.getCompanyAddress());
        if (!addr.isEmpty()) {
            String stripped = ADMIN_PREFIX_PATTERN.matcher(addr).replaceFirst("");
            stripped = CITY_PREFIX_PATTERN.matcher(stripped).replaceFirst("");
            if (!cityPrefix.isEmpty() && stripped.startsWith(cityPrefix)) {
                stripped = stripped.substring(cityPrefix.length());
            }
            Matcher m = DISTRICT_PATTERN.matcher(stripped);
            if (m.find()) {
                String candidate = m.group(1);
                if (!candidate.endsWith("自治区") && !candidate.endsWith("地区") && !candidate.endsWith("行政区")) {
                    return candidate;
                }
            }
            Matcher m2 = DISTRICT_ANYWHERE_PATTERN.matcher(stripped);
            while (m2.find()) {
                String candidate = m2.group(1);
                if (!candidate.endsWith("自治区") && !candidate.endsWith("地区") && !candidate.endsWith("行政区")) {
                    return candidate;
                }
            }
        }
        return !cityPrefix.isEmpty() ? cityPrefix : "未标注区域";
    }

    private static boolean isPreferredDistrict(String district, List<String> preferredDistricts) {
        if (district == null || district.isBlank() || preferredDistricts == null || preferredDistricts.isEmpty()) {
            return false;
        }
        String normD = stripDistrictSuffix(district.trim().toLowerCase(Locale.ROOT));
        if (normD.isEmpty()) return false;
        for (String pref : preferredDistricts) {
            if (pref == null || pref.isBlank()) continue;
            String pLower = pref.trim().toLowerCase(Locale.ROOT);
            String normP = stripDistrictSuffix(pLower);
            if (normD.equals(normP) || (normP.length() >= 2 && district.toLowerCase(Locale.ROOT).contains(normP))) {
                return true;
            }
        }
        return false;
    }

    private static String stripDistrictSuffix(String s) {
        if (s.endsWith("区") || s.endsWith("县")) {
            return s.substring(0, s.length() - 1);
        }
        return s;
    }

    private List<CompanyScaleStatItem> computeCompanyScaleStats(List<BossJobDataEntity> uniqueJobs) {
        if (uniqueJobs == null || uniqueJobs.isEmpty()) return Collections.emptyList();
        Map<String, List<BossJobDataEntity>> byScale = new LinkedHashMap<>();
        for (String s : SCALE_ORDER) {
            byScale.put(s, new ArrayList<>());
        }
        for (BossJobDataEntity job : uniqueJobs) {
            String scale = normalizeCompanyScale(job.getCompanyScale());
            byScale.computeIfAbsent(scale, k -> new ArrayList<>()).add(job);
        }
        List<CompanyScaleStatItem> result = new ArrayList<>();
        for (Map.Entry<String, List<BossJobDataEntity>> entry : byScale.entrySet()) {
            if (entry.getValue().isEmpty()) continue;
            List<Double> salaries = new ArrayList<>();
            for (BossJobDataEntity j : entry.getValue()) {
                BossService.SalaryInfo s = BossService.parseSalary(j.getSalary());
                if (s != null && s.medianK != null) salaries.add(s.medianK);
            }
            result.add(CompanyScaleStatItem.builder()
                    .scale(entry.getKey())
                    .jobCount(entry.getValue().size())
                    .salaryValidCount(salaries.size())
                    .avgSalaryMedianK(average(salaries))
                    .build());
        }
        return result;
    }

    public static String normalizeCompanyScale(String raw) {
        String s = safe(raw);
        if (s.isEmpty() || "不限".equals(s)) return "未标注";
        int[] bounds = PreScreenScoringService.parseCompanyScaleBounds(s);
        if (bounds != null) {
            if (bounds[0] >= 10000) return "10000人以上";
            if (bounds[0] >= 1000) return "1000-9999人";
            if (bounds[0] >= 500) return "500-999人";
            if (bounds[1] <= 20) return "0-20人";
            if (bounds[0] < 100 && bounds[1] <= 100) return "20-99人";
            return "100-499人";
        }
        return "未标注";
    }

    public static boolean isActiveHrStatus(String hrActiveStatus) {
        return JobChangeLogService.hrHeatRank(hrActiveStatus) >= 3;
    }

    private String resolveUserSkillStatus(CrossIndustrySkillCatalog.SkillDefinition entry, Set<String> coreLower, Set<String> bonusLower) {
        if (entry == null) return "GAP";
        if (matchesUserSet(entry, coreLower)) return "CORE";
        if (matchesUserSet(entry, bonusLower)) return "BONUS";
        return "GAP";
    }

    private boolean matchesUserSet(CrossIndustrySkillCatalog.SkillDefinition entry, Set<String> userTerms) {
        if (userTerms.isEmpty()) return false;
        String canonLower = entry.canonical().toLowerCase(Locale.ROOT);
        if (userTerms.contains(canonLower)) return true;
        for (String alias : entry.aliases()) {
            if (userTerms.contains(alias)) return true;
        }
        return false;
    }

    private List<IndustryFinancingRow> computeIndustryFinancingMatrix(List<BossJobDataEntity> uniqueJobs) {
        Map<String, List<BossJobDataEntity>> byIndustry = new LinkedHashMap<>();
        for (BossJobDataEntity job : uniqueJobs) {
            String ind = BossRecommendationService.industryLabel(job.getIndustry());
            byIndustry.computeIfAbsent(ind, k -> new ArrayList<>()).add(job);
        }

        return byIndustry.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue().size(), a.getValue().size()))
                .limit(8)
                .map(entry -> {
                    Map<String, Integer> stages = new LinkedHashMap<>();
                    for (String bucket : MarketInsightModels.FINANCING_BUCKETS) {
                        stages.put(bucket, 0);
                    }
                    for (BossJobDataEntity j : entry.getValue()) {
                        String b = normalizeFinancingBucket(j.getFinancingStage());
                        stages.merge(b, 1, Integer::sum);
                    }
                    return IndustryFinancingRow.builder()
                            .industry(entry.getKey())
                            .totalCount(entry.getValue().size())
                            .stageCounts(stages)
                            .build();
                })
                .collect(Collectors.toList());
    }

    private List<ActiveCompanyItem> computeTopActiveCompanies(
            List<BossJobDataEntity> uniqueJobs,
            LocalDateTime activeRecencyCutoff,
            LocalDateTime refNow,
            boolean crossPlatform
    ) {
        Map<String, List<BossJobDataEntity>> byCompany = new LinkedHashMap<>();
        for (BossJobDataEntity job : uniqueJobs) {
            if (!isCurrentlyActiveJob(job, activeRecencyCutoff, refNow)) continue;
            String company = safe(job.getCompanyName());
            if (company.isEmpty()) continue;
            String key = crossPlatform ? BossRecommendationService.normalizeCrossPlatformCompanyKey(company) : "";
            if (key.isBlank()) key = PreScreenScoringService.normalizeCompanyKey(company);
            byCompany.computeIfAbsent(key, k -> new ArrayList<>()).add(job);
        }

        return byCompany.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue().size(), a.getValue().size()))
                .limit(10)
                .map(entry -> {
                    List<BossJobDataEntity> list = entry.getValue();
                    BossJobDataEntity sample = list.get(0);
                    List<Double> salaries = new ArrayList<>();
                    int activeHr = 0;
                    for (BossJobDataEntity j : list) {
                        BossService.SalaryInfo s = BossService.parseSalary(j.getSalary());
                        if (s != null && s.medianK != null) salaries.add(s.medianK);
                        if (isActiveHrStatus(BossService.recentHrStatus(j, refNow))) {
                            activeHr++;
                        }
                    }
                    return ActiveCompanyItem.builder()
                            .companyName(sample.getCompanyName())
                            .industry(nonBlankOr(sample.getIndustry(), "未标注"))
                            .financingStage(nonBlankOr(sample.getFinancingStage(), "未标注"))
                            .companyScale(nonBlankOr(sample.getCompanyScale(), "未标注"))
                            .activeJobCount(list.size())
                            .salaryValidCount(salaries.size())
                            .avgSalaryMedianK(average(salaries))
                            .activeHrRatioPct(round1(activeHr * 100.0 / list.size()))
                            .build();
                })
                .collect(Collectors.toList());
    }

    static List<BossJobDataEntity> deduplicateByJobKey(List<BossJobDataEntity> jobs) {
        return CanonicalJob.deduplicateByJobKey(jobs, BossService::buildBossJobKey,
                MarketInsightService::latestTimestamp, BossJobDataEntity::getId);
    }

    private static boolean isCurrentlyActiveJob(BossJobDataEntity job, LocalDateTime activeRecencyCutoff, LocalDateTime refNow) {
        if (BossService.isPlatformClosed(job) || BossService.isUserIgnored(job)
                || (job.getDeadlineAt() != null && !job.getDeadlineAt().isAfter(refNow))) {
            return false;
        }
        LocalDateTime recencyRef = job.getLastSeenAt() != null ? job.getLastSeenAt() : job.getCreatedAt();
        return recencyRef != null && (activeRecencyCutoff == null || !recencyRef.isBefore(activeRecencyCutoff));
    }

    private static LocalDateTime latestTimestamp(BossJobDataEntity job) {
        return CanonicalJob.latestObservation(job.getLastSeenAt(), job.getFirstSeenAt(), job.getCreatedAt());
    }

    private static boolean hasJdContent(BossJobDataEntity job) {
        if ("NOTICE".equalsIgnoreCase(job.getEntryType())) {
            String description = safe(job.getJobDescription());
            return !description.isBlank()
                    && !description.endsWith("或在抽屉中上传官方 Excel/Word 岗位表按简历一键筛岗。")
                    && !description.endsWith("点击直达官方详情页查看完整岗位说明与报名方式。")
                    && !description.equals("来自公开 RSS 订阅源，点击查看详情原文。");
        }
        if (job.getJobDescription() != null && !job.getJobDescription().isBlank()) return true;
        List<String> labels = PreScreenScoringService.parseStringList(job.getJobLabels());
        return !labels.isEmpty();
    }

    private static boolean containsAnyChineseOrWord(String textLower, String... terms) {
        if (textLower == null || textLower.isBlank()) return false;
        for (String term : terms) {
            if (PreScreenScoringService.matchesTerm(textLower, term)) {
                return true;
            }
        }
        return false;
    }

    private static String toSalaryBucket(double medianK) {
        if (medianK < 10.0) return "<10K";
        if (medianK < 15.0) return "10-15K";
        if (medianK < 20.0) return "15-20K";
        if (medianK < 30.0) return "20-30K";
        if (medianK < 50.0) return "30-50K";
        return "50K+";
    }

    private static List<NameCount> mapToNameCounts(Map<String, Integer> map, boolean sortDesc) {
        var stream = map.entrySet().stream();
        if (sortDesc) {
            stream = stream.sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        }
        return stream.map(e -> new NameCount(e.getKey(), e.getValue())).collect(Collectors.toList());
    }

    private static Set<String> toLowerSet(List<String> list) {
        if (list == null || list.isEmpty()) return Collections.emptySet();
        return list.stream()
                .filter(Objects::nonNull)
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    private static Double average(List<Double> values) {
        if (values == null || values.isEmpty()) return null;
        double sum = 0.0;
        for (Double v : values) sum += v;
        return round1(sum / values.size());
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String nonBlankOr(String s, String fallback) {
        return (s == null || s.isBlank()) ? fallback : s.trim();
    }
}
