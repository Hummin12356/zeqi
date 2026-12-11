package com.zeqi.application.scoring.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评分与求职偏好模型 DTO 及常量定义
 */
public final class ScoringModels {

    private ScoringModels() {}

    public static final String PLATFORM_BOSS = "boss";
    public static final String PLATFORM_ZHILIAN = "zhilian";
    public static final String PLATFORM_LIEPIN = "liepin";
    public static final String PLATFORM_JOB51 = "job51";
    public static final String PLATFORM_SOE = "soe";
    public static final String PLATFORM_WPIN = "wpin";
    public static final List<String> ALL_PLATFORMS = List.of(
            PLATFORM_BOSS,
            PLATFORM_ZHILIAN,
            PLATFORM_LIEPIN,
            PLATFORM_JOB51,
            PLATFORM_SOE,
            PLATFORM_WPIN
    );

    public static String normalizePlatform(String raw) {
        if (raw == null || raw.isBlank()) {
            return PLATFORM_BOSS;
        }
        String p = raw.trim().toLowerCase();
        return switch (p) {
            case "boss", "boss直聘", "zhipin" -> PLATFORM_BOSS;
            case "zhilian", "智联", "智联招聘", "zhaopin" -> PLATFORM_ZHILIAN;
            case "liepin", "猎聘" -> PLATFORM_LIEPIN;
            case "job51", "51job", "前程无忧", "51" -> PLATFORM_JOB51;
            case "soe", "央国企", "央国企招聘", "国企", "央企", "国央企" -> PLATFORM_SOE;
            case "wpin", "wpinjobs", "外聘", "外聘网" -> PLATFORM_WPIN;
            default -> throw new IllegalArgumentException("不支持的招聘平台: " + raw);
        };
    }

    public static String platformLabel(String platform) {
        String p = normalizePlatform(platform);
        return switch (p) {
            case PLATFORM_BOSS -> "Boss直聘";
            case PLATFORM_ZHILIAN -> "智联招聘";
            case PLATFORM_LIEPIN -> "猎聘";
            case PLATFORM_JOB51 -> "51job";
            case PLATFORM_SOE -> "央国企招聘";
            case PLATFORM_WPIN -> "外聘网";
            default -> p;
        };
    }

    public static String platformShortLabel(String platform) {
        String p = normalizePlatform(platform);
        return switch (p) {
            case PLATFORM_BOSS -> "Boss";
            case PLATFORM_ZHILIAN -> "智联";
            case PLATFORM_LIEPIN -> "猎聘";
            case PLATFORM_JOB51 -> "51job";
            case PLATFORM_SOE -> "央国企";
            case PLATFORM_WPIN -> "外聘";
            default -> p;
        };
    }

    public static final String STAGE_PRE_SCREEN = "PRE_SCREEN";
    public static final String STAGE_AI_DEEP = "AI_DEEP";

    public static final String AXIS_SUBJECTIVE = "SUBJECTIVE";
    public static final String AXIS_OBJECTIVE = "OBJECTIVE";

    public static final String STATUS_SCORED = "SCORED";
    public static final String STATUS_UNKNOWN = "UNKNOWN";

    // A 轴：主观匹配（5 维）
    public static final String DIM_ROLE_SKILL_FIT = "role_skill_fit";
    public static final String DIM_PERSONAL_GROWTH_FIT = "personal_growth_fit";
    public static final String DIM_SALARY_FIT = "salary_fit";
    public static final String DIM_LOCATION_FIT = "location_fit";
    public static final String DIM_WELFARE_FIT = "welfare_fit";

    // B 轴：客观基本面与含金量（5 维）
    public static final String DIM_ROLE_CORENESS = "role_coreness";
    public static final String DIM_COMPANY_STABILITY = "company_stability";
    public static final String DIM_JOB_FRESHNESS = "job_freshness";
    public static final String DIM_PROJECT_FUNDING = "project_funding";
    public static final String DIM_INDUSTRY_OUTLOOK = "industry_outlook";

    public static final List<String> SUBJECTIVE_KEYS = List.of(
            DIM_ROLE_SKILL_FIT,
            DIM_PERSONAL_GROWTH_FIT,
            DIM_SALARY_FIT,
            DIM_LOCATION_FIT,
            DIM_WELFARE_FIT
    );

    public static final List<String> OBJECTIVE_KEYS = List.of(
            DIM_ROLE_CORENESS,
            DIM_COMPANY_STABILITY,
            DIM_JOB_FRESHNESS,
            DIM_PROJECT_FUNDING,
            DIM_INDUSTRY_OUTLOOK
    );

    public static final List<String> ALL_DIMENSION_KEYS = List.of(
            DIM_ROLE_SKILL_FIT,
            DIM_PERSONAL_GROWTH_FIT,
            DIM_SALARY_FIT,
            DIM_LOCATION_FIT,
            DIM_WELFARE_FIT,
            DIM_ROLE_CORENESS,
            DIM_COMPANY_STABILITY,
            DIM_JOB_FRESHNESS,
            DIM_PROJECT_FUNDING,
            DIM_INDUSTRY_OUTLOOK
    );

    public static final List<DimensionMeta> DIMENSION_METAS = List.of(
            new DimensionMeta(DIM_ROLE_SKILL_FIT, "岗位技能匹配", AXIS_SUBJECTIVE, "技能栈重合度、方向契合度、职级与学历门槛匹配", true),
            new DimensionMeta(DIM_PERSONAL_GROWTH_FIT, "履历增值与跳槽溢价", AXIS_SUBJECTIVE, "对个人下一跳的简历含金量、核心短板补齐与架构/带队跃迁", true),
            new DimensionMeta(DIM_SALARY_FIT, "薪资匹配", AXIS_SUBJECTIVE, "挂牌月薪/年包与期望区间的匹配度（含宽幅折价）", true),
            new DimensionMeta(DIM_LOCATION_FIT, "办公地点匹配", AXIS_SUBJECTIVE, "目标城市、意向商圈及远程/混合办公契合度", true),
            new DimensionMeta(DIM_WELFARE_FIT, "WLB作息与福利体验", AXIS_SUBJECTIVE, "双休/大小周/加班强度优先，叠加五险一金、弹性工时与补贴", true),
            new DimensionMeta(DIM_ROLE_CORENESS, "岗位核心度与地位", AXIS_OBJECTIVE, "招聘者职级、核心业务线索与同社薪资相对分位", true),
            new DimensionMeta(DIM_COMPANY_STABILITY, "公司稳定性", AXIS_OBJECTIVE, "融资阶段与规模基础面（深度阶段叠加财报与舆情）", true),
            new DimensionMeta(DIM_JOB_FRESHNESS, "岗位新鲜度与活跃度", AXIS_OBJECTIVE, "空置挂牌时长、HR 活跃走势，以及复扫捕获的涨薪/放宽门槛等急招信号", true),
            new DimensionMeta(DIM_PROJECT_FUNDING, "团队资源与项目资金", AXIS_OBJECTIVE, "团队招聘真实性、业务预算、独立融资与战略投入（需 AI 联网查证）", false),
            new DimensionMeta(DIM_INDUSTRY_OUTLOOK, "行业未来前景", AXIS_OBJECTIVE, "细分赛道 3-5 年景气周期与趋势（需 AI 联网查证）", false)
    );

    public static final Map<String, DimensionMeta> DIMENSION_META_MAP;
    static {
        Map<String, DimensionMeta> m = new LinkedHashMap<>();
        for (DimensionMeta meta : DIMENSION_METAS) {
            m.put(meta.getKey(), meta);
        }
        DIMENSION_META_MAP = Map.copyOf(m);
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DimensionMeta {
        private String key;
        private String label;
        private String axis;
        private String description;
        private boolean preScreenSupported;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DimensionScore {
        private String key;
        private String label;
        private String axis;
        private String status;      // SCORED / UNKNOWN
        private Double score;       // 0..100 or null when UNKNOWN
        private String confidence;  // HIGH / MEDIUM / LOW / UNKNOWN
        private String reason;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class HardVetoRules {
        @Builder.Default
        private boolean vetoBlacklist = true;
        @Builder.Default
        private boolean vetoOutsource = true;
        @Builder.Default
        private boolean vetoHeadhunter = false;
        @Builder.Default
        private boolean vetoBelowFloorSalary = true;
        @Builder.Default
        private boolean vetoSingleRest = false;
        @Builder.Default
        private boolean vetoDegreeMismatch = false;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PresetDefinition {
        private String code;
        private String name;
        private String description;
        private double subjectiveRatio;
        private Map<String, Integer> stars;
        private Map<String, Double> weights;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PreferenceProfileDto {
        private Long id;
        private String presetMode;
        private String profileInputHash;
        private Long scoringRevision;
        @Builder.Default
        private List<String> targetRoles = new ArrayList<>();
        private String targetLevel; // 兼容字段：取 targetLevels 首项
        @Builder.Default
        private List<String> targetLevels = new ArrayList<>(); // 支持多选职级
        @Builder.Default
        private List<String> coreSkills = new ArrayList<>();
        @Builder.Default
        private List<String> bonusSkills = new ArrayList<>();
        private String resumeText;
        private Integer expectedSalaryMinK;
        private Integer expectedSalaryMaxK;
        private Integer hardFloorSalaryK;
        private String homeCity;
        @Builder.Default
        private List<String> preferredDistricts = new ArrayList<>();
        private String remotePreference;
        private Double subjectiveRatio;
        @Builder.Default
        private Map<String, Integer> dimensionStars = new LinkedHashMap<>(); // 0-10 打星权重
        @Builder.Default
        private Map<String, Double> weights = new LinkedHashMap<>();         // 自动归一化后的 100% 权重
        @Builder.Default
        private HardVetoRules hardVetoRules = new HardVetoRules();
        private Integer unseenWarnDays;
        private Integer unseenDemoteDays;
        @Builder.Default
        private boolean syncWithBossConfig = true;
        @Builder.Default
        private List<String> preferredIndustries = new ArrayList<>();
        @Builder.Default
        private List<String> preferredScales = new ArrayList<>();
        @Builder.Default
        private List<String> preferredStages = new ArrayList<>();
        @Builder.Default
        private List<String> preferredDegrees = new ArrayList<>();
        @Builder.Default
        private List<String> preferredExperiences = new ArrayList<>();
        private String jobType; // 全职 / 兼职 / 不限
        @Builder.Default
        private boolean filterDeadHr = true;
        private String userDegree; // 本人实际学历：大专 / 本科 / 硕士 / 博士 / 空
        @Builder.Default
        private List<String> excludeKeywords = new ArrayList<>(); // 负向排雷词
        private Long activeResumeId; // 当前关联的本地简历档案 ID（不计入 profile_input_hash）
        private String greetingIntroduce; // Boss 自动打招呼专用精炼简介（为空时回退 resumeText，不计入 profile_input_hash）
        private LocalDateTime updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ScoreAggregationResult {
        private Double totalScore;
        private Double subjectiveScore;
        private Double objectiveScore;
        private Double riskPenalty;
        private String grade;
        private String quadrantLabel;
        private boolean vetoTriggered;
        @Builder.Default
        private List<String> vetoReasons = new ArrayList<>();
        private Double coverageRatio;
        private Double objectiveCoverageRatio;
        private int scoredCount;
        private int totalDimensionCount;
        private String overallConfidence;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class EvaluationSummaryDto {
        private String evalStage;
        private Double totalScore;
        private Double subjectiveScore;
        private Double objectiveScore;
        private Double riskPenalty;
        private String grade;
        private String quadrantLabel;
        private boolean vetoTriggered;
        @Builder.Default
        private List<String> vetoReasons = new ArrayList<>();
        private Double coverageRatio;
        private int scoredCount;
        private int totalDimensionCount;
        private String overallConfidence;
        @Builder.Default
        private List<String> recommendReasons = new ArrayList<>();
        @Builder.Default
        private Map<String, DimensionScore> dimensions = new LinkedHashMap<>();
        private boolean stale;
        private String modelUsed;
        private LocalDateTime analyzedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RecommendationItemDto {
        // 统一岗位标识与平台归属
        @Builder.Default
        private String platform = PLATFORM_BOSS;
        private Long id;
        private String jobKey;
        private String companyName;
        private String jobName;
        private String salary;
        private Double parsedSalaryMedianK;
        private String location;
        private String district;
        private Double distanceKm;
        private Boolean distanceNotApplicable;
        private String experience;
        private String degree;
        private String hrName;
        private String hrPosition;
        private LocalDateTime hrStatusObservedAt;
        private String hrActiveStatus;
        private String deliveryStatus;
        private String jobUrl;
        private String recruitmentStatus;
        private String companyAddress;
        private String industry;
        private String introduce;
        private String financingStage;
        private String companyScale;
        private String jobDescription;
        private List<String> jobLabels;
        private List<String> searchKeywords;
        private String sourceType;
        private String sourceExpectId;
        private String sourceExpectLabel;
        private boolean platformFavorite;
        @Builder.Default
        private List<Long> matchedTrackIds = new ArrayList<>();
        private Long activeTrackId;
        private Long bestTrackId;
        private String bestTrackName;
        private String bestTrackColor;
        @Builder.Default
        private List<JobTrackModels.TrackScoreSummaryDto> trackScores = new ArrayList<>();
        private LocalDateTime createdAt;

        // 独立观测字段
        private LocalDateTime firstSeenAt;
        private LocalDateTime lastSeenAt;
        private LocalDateTime lastDetailFetchedAt;
        private LocalDateTime closedAt;
        private Integer seenCount;
        private String observationStatus;
        private boolean platformClosed;
        private boolean userIgnored;
        private boolean userArchived;
        private boolean baseline;
        private Long observedDays;
        private boolean demotedByUnseen;

        // 本地聚合同社信号、生命周期阶段与复扫异动轨迹
        private Integer companyActiveJobCount;
        private String responseHeat;      // HOT / WARM / NORMAL / COLD
        private String responseHeatLabel; // 如：新岗热招 / HR活跃 / 响应偏冷
        private String vacancyStage;      // FRESH_HOT / FRESH / BASELINE / STEADY / LONG_ACTIVE / ZOMBIE_RISK / CLOSED
        private String vacancyStageLabel; // 如：新出热岗 / 基线追踪 / 长挂待甄别 / 疑似僵尸 / 已停招
        private boolean hasRecentChanges;
        @Builder.Default
        private List<JobChangeItemDto> recentChanges = new ArrayList<>();

        // 分阶段评分结果（主列表默认按 preScreen 排序，aiDeep 独立展示）
        private EvaluationSummaryDto preScreen;
        private EvaluationSummaryDto aiDeep;
        // Phase 4-B：投后求职漏斗追踪状态（若该岗已入轨）
        private Phase3Models.ApplicationTrackerDto tracker;
        // Phase 5-C：跨平台同公司 / 同岗位关联提示（防重复投递、快速对照多平台薪资）
        @Builder.Default
        private List<CrossPlatformJobRef> crossPlatformMatches = new ArrayList<>();

        // T-23：央国企招聘扩展字段（前 4 商业平台为 null / 空列表）
        private LocalDateTime deadlineAt;
        private String recruitmentType;    // CAMPUS / SOCIAL / INTERN / GENERAL
        private String majorRequirements;
        private String sourceSubPlatform;  // 如：国聘网·央国企专场 / 24365 / 通用技术集团官网 / 广西国资委
        private String officialDomain;     // 原始官方域名（防钓鱼）
        private String entryType;          // JOB / NOTICE
        private String companyNature;      // 央企 / 省属国企 / 市属国企 / 国有银行 / 机关事业单位 / 高校科研院所
        private String companyTier;        // CENTRAL_SOE / PROVINCIAL_SOE / MUNICIPAL_SOE / STATE_BANK / PUBLIC_INSTITUTION / OTHER
        @Builder.Default
        private List<String> riskFlags = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CrossPlatformJobRef {
        private String platform;       // boss / zhilian / liepin / job51
        private String platformLabel;  // Boss / 智联 / 猎聘 / 51job
        private Long sourceRowId;
        private String jobName;
        private String salary;
        private String deliveryStatus;
        private boolean sameRole;      // true=同公司+相似岗位；false=同公司在其他平台招其他岗
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class JobChangeItemDto {
        private Long id;
        private String platform;
        private Long sourceRowId;
        private String jobKey;
        private String companyName;
        private String jobName;
        private String fieldName;
        private String changeType;   // SALARY_UP / SALARY_DOWN / REQ_RELAXED / REQ_TIGHTENED / JD_UPDATED / HR_WARMED / HR_COOLED / CLOSED / REOPENED
        private String changeLabel;  // 短徽章文案：涨薪 ↑ / 放宽门槛 / JD改写 等
        private String oldValue;
        private String newValue;
        private String summary;
        private LocalDateTime detectedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CommuteOriginSummaryDto {
        private String city;
        private String label;
        private String query;
        private String precision;   // EXACT / DISTRICT_ESTIMATE / CITY_ESTIMATE
        private String source;      // USER_MANUAL / MAP_PICK / PREFERRED_DISTRICT / HOME_CITY
        private boolean estimated;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RecommendationPagedResult {
        private List<RecommendationItemDto> items;
        private long total;
        private int page;
        private int size;
        private String sortBy;
        private Boolean hasDistanceResults;
        private CommuteOriginSummaryDto distanceOrigin;
        private Map<String, Long> gradeCounts;
        private long unseenCount;
        private long ignoredCount;
        private long aiDeepCount;
        private long trackedCount;
        private long interviewingCount;
        private long offerCount;
        private boolean rescoringInProgress;
        private long pendingScoreCount;
        private List<MarketInsightModels.NameCount> sourceKeywordCounts;
        private Map<String, Long> sourceCounts;
        private Long activeTrackId;
        @Builder.Default
        private List<JobTrackModels.JobTrackDto> tracks = new ArrayList<>();
    }

    public static List<PresetDefinition> defaultPresets() {
        return List.of(
                buildPreset("BALANCED", "长期蹲好岗（均衡）", "主客观均衡兼顾，适合中长期持续追踪高质量匹配岗位",
                        orderedStars(8, 7, 7, 6, 6, 5, 7, 7, 6, 6)),
                buildPreset("FRESH_GRAD", "应届生 / 校招实习", "放宽年限门槛扣分，优先看团队成长、薪资真实性与避坑稳定性",
                        orderedStars(7, 10, 6, 6, 8, 6, 8, 9, 7, 8)),
                buildPreset("HIGH_PAY", "冲刺高薪型", "突出薪资涨幅、核心盈利业务与技能直接变现能力",
                        orderedStars(8, 6, 10, 4, 4, 5, 8, 6, 7, 5)),
                buildPreset("STABLE", "稳健避雷型", "高权重关注公司稳定性、办公地点与双休福利体验",
                        orderedStars(7, 5, 6, 8, 8, 4, 6, 10, 6, 6)),
                buildPreset("GROWTH", "成长镀金型", "重点押注个人履历复利、核心团队、项目资源与赛道前景",
                        orderedStars(8, 10, 5, 4, 4, 6, 9, 6, 8, 9))
        );
    }

    private static PresetDefinition buildPreset(String code, String name, String desc, Map<String, Integer> stars) {
        Map<String, Double> weights = starsToWeights(stars);
        double subSum = 0.0;
        for (String key : SUBJECTIVE_KEYS) {
            subSum += weights.getOrDefault(key, 0.0);
        }
        double subRatio = Math.round(subSum) / 100.0;
        return PresetDefinition.builder()
                .code(code)
                .name(name)
                .description(desc)
                .subjectiveRatio(subRatio)
                .stars(stars)
                .weights(weights)
                .build();
    }

    /** 兼容旧 9 参调用（第 10 维岗位新鲜度默认为 0 星，不改变历史单测数值） */
    public static Map<String, Integer> orderedStars(
            int roleSkill,
            int personalGrowth,
            int salary,
            int location,
            int welfare,
            int roleCoreness,
            int companyStability,
            int projectFunding,
            int industryOutlook
    ) {
        return orderedStars(roleSkill, personalGrowth, salary, location, welfare, 0,
                roleCoreness, companyStability, projectFunding, industryOutlook);
    }

    public static Map<String, Integer> orderedStars(
            int roleSkill,
            int personalGrowth,
            int salary,
            int location,
            int welfare,
            int jobFreshness,
            int roleCoreness,
            int companyStability,
            int projectFunding,
            int industryOutlook
    ) {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put(DIM_ROLE_SKILL_FIT, roleSkill);
        map.put(DIM_PERSONAL_GROWTH_FIT, personalGrowth);
        map.put(DIM_SALARY_FIT, salary);
        map.put(DIM_LOCATION_FIT, location);
        map.put(DIM_WELFARE_FIT, welfare);
        map.put(DIM_ROLE_CORENESS, roleCoreness);
        map.put(DIM_COMPANY_STABILITY, companyStability);
        map.put(DIM_JOB_FRESHNESS, jobFreshness);
        map.put(DIM_PROJECT_FUNDING, projectFunding);
        map.put(DIM_INDUSTRY_OUTLOOK, industryOutlook);
        return map;
    }

    public static Map<String, Double> starsToWeights(Map<String, Integer> stars) {
        Map<String, Double> raw = new LinkedHashMap<>();
        double sum = 0.0;
        for (String key : ALL_DIMENSION_KEYS) {
            int s = stars != null && stars.get(key) != null ? Math.max(0, Math.min(10, stars.get(key))) : 0;
            raw.put(key, (double) s);
            sum += s;
        }
        if (sum <= 0.0) {
            return orderedWeights(12.31, 10.77, 10.77, 9.23, 9.23, 7.69, 10.77, 10.77, 9.23, 9.23);
        }
        Map<String, Double> normalized = new LinkedHashMap<>();
        double running = 0.0;
        for (int i = 0; i < ALL_DIMENSION_KEYS.size(); i++) {
            String key = ALL_DIMENSION_KEYS.get(i);
            if (i == ALL_DIMENSION_KEYS.size() - 1) {
                normalized.put(key, Math.max(0.0, Math.round((100.0 - running) * 100.0) / 100.0));
            } else {
                double val = Math.round((raw.get(key) * 100.0 / sum) * 100.0) / 100.0;
                normalized.put(key, val);
                running += val;
            }
        }
        return normalized;
    }

    public static Map<String, Integer> weightsToStars(Map<String, Double> weights) {
        Map<String, Integer> stars = new LinkedHashMap<>();
        double max = 0.0;
        for (String key : ALL_DIMENSION_KEYS) {
            double v = weights != null && weights.get(key) != null ? Math.max(0.0, weights.get(key)) : 0.0;
            if (v > max) max = v;
        }
        if (max <= 0.0001) {
            return orderedStars(8, 7, 7, 6, 6, 5, 7, 7, 6, 6);
        }
        for (String key : ALL_DIMENSION_KEYS) {
            double v = weights != null && weights.get(key) != null ? Math.max(0.0, weights.get(key)) : 0.0;
            int s = v <= 0.0 ? 0 : (int) Math.max(1, Math.min(10, Math.round(v / max * 8.0)));
            stars.put(key, s);
        }
        return stars;
    }

    /** 兼容旧 9 参调用（第 10 维权重为 0，确保既有权重单测严格一致） */
    public static Map<String, Double> orderedWeights(
            double roleSkill,
            double personalGrowth,
            double salary,
            double location,
            double welfare,
            double roleCoreness,
            double companyStability,
            double projectFunding,
            double industryOutlook
    ) {
        return orderedWeights(roleSkill, personalGrowth, salary, location, welfare, 0.0,
                roleCoreness, companyStability, projectFunding, industryOutlook);
    }

    public static Map<String, Double> orderedWeights(
            double roleSkill,
            double personalGrowth,
            double salary,
            double location,
            double welfare,
            double jobFreshness,
            double roleCoreness,
            double companyStability,
            double projectFunding,
            double industryOutlook
    ) {
        Map<String, Double> map = new LinkedHashMap<>();
        map.put(DIM_ROLE_SKILL_FIT, roleSkill);
        map.put(DIM_PERSONAL_GROWTH_FIT, personalGrowth);
        map.put(DIM_SALARY_FIT, salary);
        map.put(DIM_LOCATION_FIT, location);
        map.put(DIM_WELFARE_FIT, welfare);
        map.put(DIM_ROLE_CORENESS, roleCoreness);
        map.put(DIM_COMPANY_STABILITY, companyStability);
        map.put(DIM_JOB_FRESHNESS, jobFreshness);
        map.put(DIM_PROJECT_FUNDING, projectFunding);
        map.put(DIM_INDUSTRY_OUTLOOK, industryOutlook);
        return map;
    }
}
