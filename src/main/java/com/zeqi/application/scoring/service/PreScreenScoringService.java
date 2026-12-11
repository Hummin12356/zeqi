package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.*;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.entity.UserPreferenceProfileEntity;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 本地确定性规则预筛选打分引擎（0 AI Token，毫秒级重算）。
 * <p>
 * 严格遵循 v2.0 规范：
 * 1. 只认真计算本地有硬信号的维度，project_funding / industry_outlook 及无依据维度诚实标为 UNKNOWN；
 * 2. 同一负面信号只归口一处扣分（宽薪资归 A3、大小周归 A5、独立风险归 riskPenalty），杜绝双重惩罚；
 * 3. 只修改权重时直接基于已存分项 JSON 毫秒级重算，零 AI 调用、零重解析；
 * 4. 所有写库重算统一经由已保存偏好版本校验 + 单写锁 + 单事务原子提交 + SQLITE_BUSY 整事务重试，
 *    杜绝旧任务覆盖新偏好与 SQLITE_BUSY_SNAPSHOT 冲突；
 * 5. 偏好输入改变时重算本地 PRE_SCREEN，并将受影响的 AI_DEEP 报告标为 stale_flag = 1（绝不覆盖 AI 分项）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PreScreenScoringService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final String PRE_SCREEN_VERSION = "pre-v3.0";
    /** 同步整库原子重算上限；超出时交由单一后台串行线程整库原子完成，杜绝半新半旧混排 */
    public static final int SYNC_RESCORE_LIMIT = 2000;
    private static final int MAX_SQLITE_RETRY_ATTEMPTS = 5;

    /** 全局串行写入锁，彻底避免并行请求争抢 SQLite 单写锁（与 Phase 3 写库共用） */
    private static final ReentrantLock WRITE_LOCK = ScoringWriteLock.LOCK;
    private static final ExecutorService DEFAULT_RESCORE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "prescreen-rescore-worker");
        t.setDaemon(true);
        return t;
    });
    private static final ConcurrentHashMap<String, Pattern> TERM_PATTERN_CACHE = new ConcurrentHashMap<>();
    private static final List<String> NEGATION_PREFIXES = List.of(
            "非", "不是", "并非", "绝非", "无", "无需", "不用", "不需要", "不要求", "无要求",
            "不接受", "不涉及", "拒绝", "谢绝", "严禁", "免", "不含", "非属", "不属",
            "不搞", "不做", "不安排", "无须", "不需", "没有", "禁止", "杜绝",
            "不提供", "未提供", "没有提供", "不享受", "不发", "不发放", "不缴纳", "不承担", "不支持", "不允许",
            "不能", "不可", "无法", "不"
    );
    private static final List<String> VENDOR_MANAGEMENT_VERBS = List.of(
            "管理", "对接", "协调", "统筹", "评估", "评审", "引入", "审核", "监督",
            "监控", "管控", "配合", "沟通", "协同", "考核", "合作", "指导", "跟进", "选型", "采购", "招采"
    );
    private static final List<String> VENDOR_NOUNS = List.of(
            "供应商", "厂商", "服务商", "合作方", "伙伴", "采购", "质量", "管理"
    );

    private final BossService bossService;
    private final JobEvaluationMapper evaluationMapper;

    @Autowired
    private UserPreferenceProfileMapper profileMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    public void setJobTrackServiceForTesting(JobTrackService jobTrackService) {
        this.jobTrackService = jobTrackService;
    }

    private long resolveDefaultTrackId() {
        return jobTrackService != null ? jobTrackService.resolveTrackIdOrDefault(null) : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
    }

    public void setJobChangeLogService(JobChangeLogService jobChangeLogService) {
        this.jobChangeLogService = jobChangeLogService;
    }

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    private List<BossJobDataEntity> loadPlatformScoringViews(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.listScoringViews(p);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.listAllBossJobs() : Collections.emptyList();
    }

    private List<BossJobDataEntity> loadTrackScoringViews(String platform, PreferenceProfileDto profile, long trackId) {
        List<BossJobDataEntity> jobs = loadPlatformScoringViews(platform);
        if (jobTrackService == null) return jobs;
        var track = jobTrackService.getTrackEntityById(trackId);
        if (track == null || !Objects.equals(track.getProfileId(), profile.getId())) return List.of();
        long defaultTrackId = resolveDefaultTrackId();
        List<String> keywords = JobTrackService.resolveTrackKeywords(track, profile);
        return jobs.stream().filter(job -> JobTrackService.jobBelongsToTrack(job, trackId, defaultTrackId, keywords)).toList();
    }

    private void refreshPlatformStaleness(String platform, int warnDays) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            adapterRegistry.getRequired(p).refreshObservationStaleness(warnDays);
        } else if (ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null) {
            bossService.refreshObservationStaleness(warnDays);
        }
    }

    private Set<String> loadBlackCompanies(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return safeSet(adapterRegistry.getRequired(p).getBlackCompanies());
        }
        return bossService != null ? safeSet(bossService.getBlackCompanies()) : Set.of();
    }

    private Set<String> loadBlackJobs(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return safeSet(adapterRegistry.getRequired(p).getBlackJobs());
        }
        return bossService != null ? safeSet(bossService.getBlackJobs()) : Set.of();
    }

    private Set<String> loadBlackRecruiters(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return safeSet(adapterRegistry.getRequired(p).getBlackRecruiters());
        }
        return bossService != null ? safeSet(bossService.getBlackRecruiters()) : Set.of();
    }

    private final Map<Long, PendingRescore> pendingRescores = new ConcurrentHashMap<>();
    private volatile ExecutorService rescoreExecutor = DEFAULT_RESCORE_EXECUTOR;

    private record PendingRescore(long revision) {}

    public record RescoreSummary(int syncedNow, int deferredCount, int totalJobs, boolean asyncInProgress) {}

    public boolean isRescoringInProgress() {
        return !pendingRescores.isEmpty();
    }

    public boolean isRescoringInProgress(long trackId) {
        return pendingRescores.containsKey(trackId);
    }

    /** Allows deterministic scheduling in regression tests. */
    public void setRescoreExecutorForTesting(ExecutorService executor) {
        this.rescoreExecutor = executor;
    }

    public static boolean isEvaluationCurrent(JobEvaluationEntity eval, PreferenceProfileDto profile) {
        return isEvaluationCurrent(eval, profile, profile.getScoringRevision());
    }

    private static boolean isEvaluationCurrent(JobEvaluationEntity eval, PreferenceProfileDto profile, Long revision) {
        return eval != null
                && !Integer.valueOf(1).equals(eval.getStaleFlag())
                && PRE_SCREEN_VERSION.equals(eval.getPromptVersion())
                && (eval.getAnalyzedAt() == null || !eval.getAnalyzedAt().toLocalDate().isBefore(java.time.LocalDate.now()))
                && Objects.equals(revision, eval.getScoringRevision())
                && Objects.equals(profile.getProfileInputHash(), eval.getProfileInputHash());
    }

    private boolean isCurrentProfile(PreferenceProfileDto profile) {
        if (profileMapper == null) return true; // Isolated scoring tests omit persistence.
        UserPreferenceProfileEntity saved = profile.getId() == null ? null : profileMapper.selectById(profile.getId());
        return saved != null && Objects.equals(saved.getScoringRevision(), profile.getScoringRevision());
    }

    /**
     * 同公司本地有效在招岗位薪资分布上下文（用于辅助评估岗位核心度）。
     * 采用中点分位且要求至少 3 个存在薪资差异的样本，防止 2 个同薪岗互相误判为“前 30%”。
     */
    public record CompanyPeerStats(int activeCount, List<Double> sortedMedians) {
        public Double salaryPercentile(Double medianK) {
            if (medianK == null || sortedMedians == null || sortedMedians.size() < 3) return null;
            double min = sortedMedians.get(0);
            double max = sortedMedians.get(sortedMedians.size() - 1);
            if (max - min <= 0.01) {
                // 所有样本薪资完全相同，无法区分高低位，返回中性空值
                return null;
            }
            long strictlyLess = 0;
            long equal = 0;
            for (Double m : sortedMedians) {
                if (m < medianK - 0.0001) strictlyLess++;
                else if (Math.abs(m - medianK) <= 0.0001) equal++;
            }
            return (strictlyLess + 0.5 * equal) / sortedMedians.size();
        }
    }

    /** Updates compatible AI reports independently of the completeness of the pre-screen snapshot. */
    public int recalculateWeightsOnly(PreferenceProfileDto profile) {
        Long trackFilter = jobTrackService != null ? resolveDefaultTrackId() : null;
        return recalculateWeightsOnlyInternal(profile, trackFilter);
    }

    public int recalculateWeightsOnly(PreferenceProfileDto profile, long trackId) {
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        return recalculateWeightsOnlyInternal(profile, effectiveTrackId);
    }

    private int recalculateWeightsOnlyInternal(PreferenceProfileDto profile, Long trackFilter) {
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            List<JobEvaluationEntity> evaluations = trackFilter != null
                    ? evaluationMapper.selectList(new QueryWrapper<JobEvaluationEntity>().eq("track_id", trackFilter))
                    : evaluationMapper.selectList(null);
            Map<String, JobEvaluationEntity> bossScores = new HashMap<>();
            for (JobEvaluationEntity evaluation : evaluations) {
                if (ScoringModels.PLATFORM_BOSS.equals(evaluation.getPlatform())
                        && ScoringModels.STAGE_PRE_SCREEN.equals(evaluation.getEvalStage())) {
                    bossScores.put(evaluation.getJobKey(), evaluation);
                }
            }
            Long previousRevision = profile.getScoringRevision() == null ? null : profile.getScoringRevision() - 1;
            boolean completePreScreen = true;
            List<BossJobDataEntity> bossJobs = trackFilter == null ? bossService.listAllBossJobs()
                    : loadTrackScoringViews(ScoringModels.PLATFORM_BOSS, profile, trackFilter);
            for (BossJobDataEntity job : bossJobs) {
                String key = BossService.buildBossJobKey(job);
                if (key.isBlank()) continue;
                JobEvaluationEntity evaluation = bossScores.get(key);
                if ((!isEvaluationCurrent(evaluation, profile, previousRevision) && !isEvaluationCurrent(evaluation, profile))
                        || parseDimensions(evaluation.getDimensionScoresJson()).isEmpty()) {
                    completePreScreen = false;
                    break;
                }
            }

            LocalDateTime now = LocalDateTime.now();
            int updated = 0;
            for (JobEvaluationEntity evaluation : evaluations) {
                boolean aiDeep = ScoringModels.STAGE_AI_DEEP.equals(evaluation.getEvalStage());
                if (aiDeep && (Integer.valueOf(1).equals(evaluation.getStaleFlag())
                        || !Objects.equals(evaluation.getProfileInputHash(), profile.getProfileInputHash()))) continue;
                if (!completePreScreen && !aiDeep) continue;
                Map<String, DimensionScore> dimensions = parseDimensions(evaluation.getDimensionScoresJson());
                if (dimensions.isEmpty()) continue;
                ScoreAggregationResult score = reweightEvaluation(evaluation, dimensions, profile);
                evaluation.setTotalScore(score.getTotalScore());
                evaluation.setSubjectiveScore(score.getSubjectiveScore());
                evaluation.setObjectiveScore(score.getObjectiveScore());
                evaluation.setRiskPenalty(score.getRiskPenalty());
                evaluation.setGrade(score.getGrade());
                evaluation.setQuadrantLabel(score.getQuadrantLabel());
                evaluation.setCoverageRatio(score.getCoverageRatio());
                evaluation.setOverallConfidence(score.getOverallConfidence());
                if (aiDeep || ScoringModels.STAGE_PRE_SCREEN.equals(evaluation.getEvalStage())) {
                    evaluation.setScoringRevision(profile.getScoringRevision());
                }
                evaluation.setUpdatedAt(now);
                evaluationMapper.updateById(evaluation);
                updated++;
            }
            // 返回 0 让调用方在预筛快照不完整时执行整库重算。
            return completePreScreen ? updated : 0;
        });
    }

    public static ScoreAggregationResult reweightEvaluation(JobEvaluationEntity evaluation, Map<String, DimensionScore> dimensions, PreferenceProfileDto profile) {
        String gradeCap = ScoringAggregator.inferGradeCapFromRiskNotes(parseStringList(evaluation.getRedFlagsJson()));
        return ScoringAggregator.aggregate(
                dimensions, profile.getWeights(),
                evaluation.getRiskPenalty() != null ? evaluation.getRiskPenalty() : 0,
                Integer.valueOf(1).equals(evaluation.getVetoTriggered()),
                parseStringList(evaluation.getVetoReasonsJson()), evaluation.getEvalStage(), gradeCap);
    }

    public int markAiDeepReportsStale(PreferenceProfileDto profile) {
        return markAiDeepReportsStale(profile, resolveDefaultTrackId());
    }

    public int markAiDeepReportsStale(PreferenceProfileDto profile, long trackId) {
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            UpdateWrapper<JobEvaluationEntity> update = new UpdateWrapper<>();
            update.eq("eval_stage", ScoringModels.STAGE_AI_DEEP)
                    .eq("track_id", effectiveTrackId)
                    .and(where -> where.isNull("profile_input_hash")
                            .or().ne("profile_input_hash", profile.getProfileInputHash()))
                    .set("stale_flag", 1)
                    .set("updated_at", LocalDateTime.now());
            return evaluationMapper.update(null, update);
        });
    }

    /**
     * 当某方向绑定（或跟随默认）的母版简历内容更新时，直接将该方向未过期的 AI_DEEP 报告标记为 stale_flag = 1，
     * 避免因 user_preference_profile 未变化导致 profile_input_hash 仍一致而漏标过期。
     */
    public int markAiDeepReportsStaleForTrack(long trackId) {
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        return runInWriteLockTransaction(() -> {
            UpdateWrapper<JobEvaluationEntity> update = new UpdateWrapper<>();
            update.eq("eval_stage", ScoringModels.STAGE_AI_DEEP)
                    .eq("track_id", effectiveTrackId)
                    .and(where -> where.isNull("stale_flag").or().ne("stale_flag", 1))
                    .set("stale_flag", 1)
                    .set("updated_at", LocalDateTime.now());
            return evaluationMapper.update(null, update);
        });
    }

    public int rescoreAllBossJobs(PreferenceProfileDto profile) {
        return rescoreAllJobs(ScoringModels.PLATFORM_BOSS, profile, resolveDefaultTrackId());
    }

    public int rescoreAllJobs(String platform, PreferenceProfileDto profile) {
        return rescoreAllJobs(platform, profile, resolveDefaultTrackId());
    }

    public int rescoreAllJobs(String platform, PreferenceProfileDto profile, long trackId) {
        if (profile == null) return 0;
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        String p = ScoringModels.normalizePlatform(platform);
        int updated = runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            int warnDays = profile.getUnseenWarnDays() != null ? profile.getUnseenWarnDays() : 7;
            refreshPlatformStaleness(p, warnDays);
            List<BossJobDataEntity> jobs = loadTrackScoringViews(p, profile, effectiveTrackId);
            return executePlatformRescoreBatch(p, jobs, jobs, profile, effectiveTrackId);
        });
        if (updated > 0 && ScoringModels.PLATFORM_BOSS.equals(p)) {
            long revision = revisionOf(profile);
            pendingRescores.computeIfPresent(effectiveTrackId, (id, task) -> task.revision() < revision ? null : task);
        }
        return updated;
    }

    /** 偏好保存或手动重算时，重算全部已注册平台的本地预筛评分 */
    public int rescoreAllPlatforms(PreferenceProfileDto profile) {
        return rescoreAllPlatforms(profile, resolveDefaultTrackId());
    }

    public int rescoreAllPlatforms(PreferenceProfileDto profile, long trackId) {
        if (profile == null) return 0;
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        int total = 0;
        List<String> platforms = adapterRegistry != null
                ? adapterRegistry.listAllAdapters().stream().map(PlatformJobAdapter::platform).toList()
                : List.of(ScoringModels.PLATFORM_BOSS);
        for (String p : platforms) {
            total += rescoreAllJobs(p, profile, effectiveTrackId);
        }
        return total;
    }

    public RescoreSummary rescoreBossJobsConsistent(PreferenceProfileDto profile) {
        return rescoreJobsConsistent(ScoringModels.PLATFORM_BOSS, profile, SYNC_RESCORE_LIMIT, resolveDefaultTrackId());
    }

    public RescoreSummary rescoreBossJobsConsistent(PreferenceProfileDto profile, int syncLimit) {
        return rescoreJobsConsistent(ScoringModels.PLATFORM_BOSS, profile, syncLimit, resolveDefaultTrackId());
    }

    public RescoreSummary rescoreJobsConsistent(String platform, PreferenceProfileDto profile) {
        return rescoreJobsConsistent(platform, profile, SYNC_RESCORE_LIMIT, resolveDefaultTrackId());
    }

    public RescoreSummary rescoreJobsConsistent(String platform, PreferenceProfileDto profile, long trackId) {
        return rescoreJobsConsistent(platform, profile, SYNC_RESCORE_LIMIT, trackId);
    }

    public RescoreSummary rescoreJobsConsistent(String platform, PreferenceProfileDto profile, int syncLimit) {
        return rescoreJobsConsistent(platform, profile, syncLimit, resolveDefaultTrackId());
    }

    public RescoreSummary rescoreJobsConsistent(String platform, PreferenceProfileDto profile, int syncLimit, long trackId) {
        if (profile == null || !isCurrentProfile(profile)) return new RescoreSummary(0, 0, 0, false);
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        String p = ScoringModels.normalizePlatform(platform);
        int total = loadTrackScoringViews(p, profile, effectiveTrackId).size();
        int limit = syncLimit > 0 ? syncLimit : SYNC_RESCORE_LIMIT;
        if (total <= limit) {
            int updated = total == 0 ? 0 : rescoreAllJobs(p, profile, effectiveTrackId);
            return new RescoreSummary(updated, 0, total, false);
        }

        if (!ScoringModels.PLATFORM_BOSS.equals(p)) {
            int updated = rescoreAllJobs(p, profile, effectiveTrackId);
            return new RescoreSummary(updated, 0, total, false);
        }

        PendingRescore request = new PendingRescore(revisionOf(profile));
        PendingRescore scheduled = pendingRescores.compute(effectiveTrackId, (id, previous) ->
                previous != null && previous.revision() >= request.revision() ? previous : request);
        if (scheduled != request) return new RescoreSummary(0, total, total, true);

        try {
            rescoreExecutor.submit(() -> {
                try {
                    if (pendingRescores.get(effectiveTrackId) == request) rescoreAllJobs(p, profile, effectiveTrackId);
                } catch (RuntimeException e) {
                    log.warn("后台预筛重算失败（偏好版本 {}）", request.revision(), e);
                } finally {
                    pendingRescores.remove(effectiveTrackId, request);
                }
            });
        } catch (RuntimeException e) {
            pendingRescores.remove(effectiveTrackId, request);
            throw e;
        }
        return new RescoreSummary(0, total, total, true);
    }

    private static long revisionOf(PreferenceProfileDto profile) {
        return profile.getScoringRevision() != null ? profile.getScoringRevision() : 0L;
    }

    public int rescoreCompanyBossJobs(String companyName, PreferenceProfileDto profile) {
        return rescoreCompanyJobs(ScoringModels.PLATFORM_BOSS, companyName, profile, resolveDefaultTrackId());
    }

    public int rescoreCompanyJobs(String platform, String companyName, PreferenceProfileDto profile) {
        return rescoreCompanyJobs(platform, companyName, profile, resolveDefaultTrackId());
    }

    public int rescoreCompanyJobs(String platform, String companyName, PreferenceProfileDto profile, long trackId) {
        if (profile == null || companyName == null || companyName.isBlank()) return 0;
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        String p = ScoringModels.normalizePlatform(platform);
        String companyKey = normalizeCompanyKey(companyName);
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            List<BossJobDataEntity> jobs = loadTrackScoringViews(p, profile, effectiveTrackId);
            if (hasIncompatibleSnapshots(jobs, loadPreScreenMap(p, effectiveTrackId), profile)) return 0;
            List<BossJobDataEntity> peers = jobs.stream()
                    .filter(job -> companyKey.equals(normalizeCompanyKey(job.getCompanyName())))
                    .toList();
            return executePlatformRescoreBatch(p, jobs, peers, profile, effectiveTrackId);
        });
    }

    public int rescoreMissingPreScreenOnly(PreferenceProfileDto profile) {
        return rescoreMissingPreScreenOnly(ScoringModels.PLATFORM_BOSS, profile, resolveDefaultTrackId());
    }

    public int rescoreMissingPreScreenOnly(String platform, PreferenceProfileDto profile) {
        return rescoreMissingPreScreenOnly(platform, profile, resolveDefaultTrackId());
    }

    public int rescoreMissingPreScreenOnly(String platform, PreferenceProfileDto profile, long trackId) {
        if (profile == null) return 0;
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        String p = ScoringModels.normalizePlatform(platform);
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            List<BossJobDataEntity> jobs = loadTrackScoringViews(p, profile, effectiveTrackId);
            Map<String, JobEvaluationEntity> existing = loadPreScreenMap(p, effectiveTrackId);
            if (hasIncompatibleSnapshots(jobs, existing, profile)) return 0;
            List<BossJobDataEntity> missing = jobs.stream()
                    .filter(job -> {
                        String key = BossService.buildBossJobKey(job);
                        return !key.isBlank() && !existing.containsKey(key);
                    })
                    .toList();
            return executePlatformRescoreBatch(p, jobs, missing, profile, effectiveTrackId);
        });
    }

    /** 详情补齐后仅重评目标岗位，并保留各求职方向的偏好与版本。 */
    public int rescoreJob(String platform, long rowId, PreferenceProfileDto activeProfile) {
        String p = ScoringModels.normalizePlatform(platform);
        if (jobTrackService == null) return rescoreJobForTrack(p, rowId, activeProfile, resolveDefaultTrackId());
        int updated = 0;
        for (var track : jobTrackService.listTrackEntities()) {
            updated += rescoreJobForTrack(p, rowId, jobTrackService.getProfileForTrack(track.getId()), track.getId());
        }
        return updated;
    }

    private int rescoreJobForTrack(String platform, long rowId, PreferenceProfileDto profile, long trackId) {
        if (profile == null) return 0;
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            List<BossJobDataEntity> jobs = loadTrackScoringViews(platform, profile, trackId);
            List<BossJobDataEntity> target = jobs.stream().filter(job -> Objects.equals(job.getId(), rowId)).toList();
            return executePlatformRescoreBatch(platform, jobs, target, profile, trackId);
        });
    }

    private static boolean hasIncompatibleSnapshots(
            List<BossJobDataEntity> jobs, Map<String, JobEvaluationEntity> existing, PreferenceProfileDto profile) {
        for (BossJobDataEntity job : jobs) {
            JobEvaluationEntity evaluation = existing.get(BossService.buildBossJobKey(job));
            if (evaluation != null && !isEvaluationCurrent(evaluation, profile)) return true;
        }
        return false;
    }

    private int runInWriteLockTransaction(IntSupplier action) {
        WRITE_LOCK.lock();
        try {
            for (int attempt = 1; ; attempt++) {
                try {
                    if (transactionManager == null) return action.getAsInt();
                    TransactionTemplate transaction = new TransactionTemplate(transactionManager);
                    return transaction.execute(status -> {
                        // Acquire the write lock before any reads without touching a real row.
                        evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                                .setSql("id = id").apply("1 = 0"));
                        return action.getAsInt();
                    });
                } catch (RuntimeException e) {
                    if (!isSqliteBusyException(e) || attempt >= MAX_SQLITE_RETRY_ATTEMPTS) throw e;
                    try {
                        Thread.sleep(50L * attempt * attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        } finally {
            WRITE_LOCK.unlock();
        }
    }

    private static boolean isSqliteBusyException(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 12) {
            String msg = cur.getMessage();
            if (msg != null) {
                String upper = msg.toUpperCase(Locale.ROOT);
                if (upper.contains("SQLITE_BUSY") || upper.contains("DATABASE IS LOCKED") || upper.contains("DATABASE TABLE IS LOCKED")) {
                    return true;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    private int executePlatformRescoreBatch(
            String platform,
            List<BossJobDataEntity> allJobsForPeerStats,
            List<BossJobDataEntity> batchJobs,
            PreferenceProfileDto profile,
            long trackId
    ) {
        if (batchJobs.isEmpty()) return 0;
        String p = ScoringModels.normalizePlatform(platform);

        Set<String> blackCompanies = loadBlackCompanies(p);
        Set<String> blackJobs = loadBlackJobs(p);
        Set<String> blackRecruiters = loadBlackRecruiters(p);

        int demoteDays = profile.getUnseenDemoteDays() != null ? profile.getUnseenDemoteDays() : 14;
        LocalDateTime now = LocalDateTime.now();
        Map<String, CompanyPeerStats> peerStatsMap = buildCompanyPeerStats(allJobsForPeerStats, demoteDays, now);
        Map<String, JobEvaluationEntity> existingByKey = loadPreScreenMap(p, trackId);
        Map<String, List<JobChangeItemDto>> recentChangesMap = jobChangeLogService != null
                ? jobChangeLogService.loadRecentChangesByJobKey(p, 14)
                : Collections.emptyMap();

        int count = 0;
        for (BossJobDataEntity job : batchJobs) {
            String jobKey = BossService.buildBossJobKey(job);
            if (jobKey.isBlank()) continue;

            CompanyPeerStats peer = job.getCompanyName() != null
                    ? peerStatsMap.get(normalizeCompanyKey(job.getCompanyName()))
                    : null;

            JobEvaluationEntity computed = evaluateSingleJob(
                    p, job, profile, blackCompanies, blackJobs, blackRecruiters, peer,
                    recentChangesMap.getOrDefault(jobKey, Collections.emptyList()), now
            );
            computed.setTrackId(trackId);

            JobEvaluationEntity existing = existingByKey.get(jobKey);
            if (existing == null) {
                computed.setCreatedAt(now);
                evaluationMapper.insert(computed);
            } else {
                computed.setId(existing.getId());
                computed.setCreatedAt(existing.getCreatedAt());
                evaluationMapper.updateById(computed);
            }
            count++;
        }
        return count;
    }

    private Map<String, JobEvaluationEntity> loadPreScreenMap(String platform, long trackId) {
        QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<>();
        qw.eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN)
                .eq("track_id", trackId);
        Map<String, JobEvaluationEntity> existingByKey = new HashMap<>();
        for (JobEvaluationEntity e : evaluationMapper.selectList(qw)) {
            if (e.getJobKey() != null) {
                existingByKey.put(e.getJobKey(), e);
            }
        }
        return existingByKey;
    }

    /**
     * 纯本地评估单条 Boss 岗位（无副作用，可直接供单元测试调用）。
     */
    public JobEvaluationEntity evaluateSingleBossJob(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackRecruiters,
            CompanyPeerStats peerStats,
            LocalDateTime now
    ) {
        return evaluateSingleJob(ScoringModels.PLATFORM_BOSS, job, profile, blackCompanies, blackJobs, blackRecruiters, peerStats, Collections.emptyList(), now);
    }

    public JobEvaluationEntity evaluateSingleBossJob(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackRecruiters,
            CompanyPeerStats peerStats,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now
    ) {
        return evaluateSingleJob(ScoringModels.PLATFORM_BOSS, job, profile, blackCompanies, blackJobs, blackRecruiters, peerStats, recentChanges, now);
    }

    public JobEvaluationEntity evaluateSingleJob(
            String platform,
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackRecruiters,
            CompanyPeerStats peerStats,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        String jobKey = BossService.buildBossJobKey(job);
        List<String> labels = parseStringList(job.getJobLabels());
        BossService.SalaryInfo salaryInfo = BossService.parseSalary(job.getSalary());

        // 1. 硬红线判定
        List<String> vetoReasons = evaluateHardVetos(job, labels, salaryInfo, profile, blackCompanies, blackJobs, blackRecruiters);
        boolean vetoTriggered = !vetoReasons.isEmpty();

        // 2. 10 维本地打分（无依据诚实标 UNKNOWN）
        Map<String, DimensionScore> dims = new LinkedHashMap<>();
        List<String> reasons = new ArrayList<>();

        DimensionScore dRole = scoreRoleSkillFit(job, labels, profile, reasons);
        DimensionScore dGrowth = scorePersonalGrowthFit(job, labels, profile, reasons);
        DimensionScore dSalary = scoreSalaryFit(job, salaryInfo, profile, reasons);
        DimensionScore dLoc = scoreLocationFit(job, labels, normPlatform, profile, reasons);
        DimensionScore dWelfare = scoreWelfareFit(job, labels, reasons);
        DimensionScore dFreshness = scoreJobFreshness(job, recentChanges, now, reasons);
        DimensionScore dCore = scoreRoleCoreness(job, salaryInfo, peerStats, reasons);
        DimensionScore dStability = scoreCompanyStability(job, profile, reasons);
        DimensionScore dFunding = unknownDimension(
                ScoringModels.DIM_PROJECT_FUNDING,
                "本地数据无法核实部门预算与项目资金，待 AI 深度查证"
        );
        DimensionScore dIndustry = unknownDimension(
                ScoringModels.DIM_INDUSTRY_OUTLOOK,
                "行业中长期景气度需结合最新行业报告，待 AI 深度查证"
        );

        dims.put(dRole.getKey(), dRole);
        dims.put(dGrowth.getKey(), dGrowth);
        dims.put(dSalary.getKey(), dSalary);
        dims.put(dLoc.getKey(), dLoc);
        dims.put(dWelfare.getKey(), dWelfare);
        dims.put(dCore.getKey(), dCore);
        dims.put(dStability.getKey(), dStability);
        dims.put(dFreshness.getKey(), dFreshness);
        dims.put(dFunding.getKey(), dFunding);
        dims.put(dIndustry.getKey(), dIndustry);

        // 3. 独立风险惩罚（与维度内部扣分严格互斥，杜绝双重扣分）
        List<String> riskNotes = new ArrayList<>();
        double riskPenalty = evaluateIndependentRiskPenalty(job, normPlatform, profile, now, riskNotes);
        String gradeCap = ScoringAggregator.inferGradeCapFromRiskNotes(riskNotes);

        // 4. 聚合总分与互斥等级（含学历硬门槛等级封顶）
        ScoreAggregationResult agg = ScoringAggregator.aggregate(
                dims, profile.getWeights(), riskPenalty, vetoTriggered, vetoReasons, ScoringModels.STAGE_PRE_SCREEN, gradeCap
        );

        // 整理精简推荐理由（最多 4 条展示在列表首屏）
        List<String> topReasons = new ArrayList<>();
        if (vetoTriggered) {
            topReasons.add("红线：" + vetoReasons.get(0));
        }
        for (String r : reasons) {
            if (topReasons.size() >= 3) break;
            topReasons.add(r);
        }
        if (!riskNotes.isEmpty() && topReasons.size() < 4) {
            topReasons.add("风险：" + riskNotes.get(0));
        }

        JobEvaluationEntity entity = new JobEvaluationEntity();
        entity.setPlatform(normPlatform);
        entity.setSourceRowId(job.getId());
        entity.setJobKey(jobKey);
        entity.setTrackId(com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID);
        entity.setCompanyName(job.getCompanyName());
        entity.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        entity.setTotalScore(agg.getTotalScore());
        entity.setSubjectiveScore(agg.getSubjectiveScore());
        entity.setObjectiveScore(agg.getObjectiveScore());
        entity.setRiskPenalty(agg.getRiskPenalty());
        entity.setGrade(agg.getGrade());
        entity.setQuadrantLabel(agg.getQuadrantLabel());
        entity.setVetoTriggered(vetoTriggered ? 1 : 0);
        entity.setVetoReasonsJson(toJson(vetoReasons));
        entity.setCoverageRatio(agg.getCoverageRatio());
        entity.setOverallConfidence(agg.getOverallConfidence());
        entity.setRecommendReasonsJson(toJson(topReasons));
        entity.setDimensionScoresJson(toJson(dims));
        entity.setRedFlagsJson(toJson(riskNotes));
        entity.setProfileInputHash(profile.getProfileInputHash());
        entity.setScoringRevision(profile.getScoringRevision());
        entity.setStaleFlag(0);
        entity.setPromptVersion(PRE_SCREEN_VERSION);
        entity.setAnalyzedAt(now);
        entity.setUpdatedAt(now);
        return entity;
    }

    public static Map<String, CompanyPeerStats> buildCompanyPeerStats(List<BossJobDataEntity> jobs) {
        return buildCompanyPeerStats(jobs, 14, LocalDateTime.now());
    }

    /**
     * 统计同社近期有效在招岗位（排除平台确认关闭、用户忽略及超过沉降窗口未见的旧岗）。
     */
    public static Map<String, CompanyPeerStats> buildCompanyPeerStats(
            List<BossJobDataEntity> jobs,
            int unseenDemoteDays,
            LocalDateTime now
    ) {
        Map<String, List<BossJobDataEntity>> grouped = new HashMap<>();
        LocalDateTime cutoff = (now != null) ? now.minusDays(Math.max(1, unseenDemoteDays)) : null;
        for (BossJobDataEntity j : jobs) {
            if (j.getCompanyName() == null || j.getCompanyName().isBlank()) continue;
            if (BossService.isPlatformClosed(j) || BossService.isUserIgnored(j)) continue;
            LocalDateTime recencyRef = j.getLastSeenAt() != null ? j.getLastSeenAt() : j.getCreatedAt();
            if (cutoff != null && recencyRef != null && recencyRef.isBefore(cutoff)) continue;
            grouped.computeIfAbsent(normalizeCompanyKey(j.getCompanyName()), k -> new ArrayList<>()).add(j);
        }
        Map<String, CompanyPeerStats> res = new HashMap<>();
        for (Map.Entry<String, List<BossJobDataEntity>> entry : grouped.entrySet()) {
            List<Double> medians = new ArrayList<>();
            for (BossJobDataEntity j : entry.getValue()) {
                BossService.SalaryInfo info = BossService.parseSalary(j.getSalary());
                if (info != null && info.medianK != null) {
                    medians.add(info.medianK);
                }
            }
            Collections.sort(medians);
            res.put(entry.getKey(), new CompanyPeerStats(entry.getValue().size(), medians));
        }
        return res;
    }

    public static String normalizeCompanyKey(String companyName) {
        if (companyName == null) return "";
        return companyName.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[\\s·•・()（）]", "");
    }

    // ==================== 硬红线判定 ====================

    private List<String> evaluateHardVetos(
            BossJobDataEntity job,
            List<String> labels,
            BossService.SalaryInfo salaryInfo,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackRecruiters
    ) {
        List<String> reasons = new ArrayList<>();
        HardVetoRules rules = profile.getHardVetoRules() != null ? profile.getHardVetoRules() : new HardVetoRules();

        String company = safe(job.getCompanyName());
        String jobName = safe(job.getJobName());
        String hrPos = safe(job.getHrPosition());
        String jd = safe(job.getJobDescription());
        String labelsText = labels != null && !labels.isEmpty() ? String.join(" ", labels) : "";

        if (rules.isVetoBlacklist()) {
            if (containsAny(company, blackCompanies)) reasons.add("命中公司黑名单");
            if (containsAny(jobName, blackJobs)) reasons.add("命中职位黑名单");
            if (containsAny(hrPos, blackRecruiters)) reasons.add("命中招聘者黑名单");
        }
        if (rules.isVetoOutsource()) {
            if (hasPositiveOutsourceSignal(company, jobName, jd + (labelsText.isBlank() ? "" : " " + labelsText))) {
                reasons.add("命中外包/驻场红线");
            }
        }
        if (rules.isVetoHeadhunter()) {
            if (hrPos.contains("猎头") || hrPos.contains("獵頭")) {
                reasons.add("命中猎头代招红线");
            }
        }
        if (rules.isVetoBelowFloorSalary() && profile.getHardFloorSalaryK() != null && profile.getHardFloorSalaryK() > 0) {
            if (salaryInfo != null && salaryInfo.maxK != null && salaryInfo.maxK < profile.getHardFloorSalaryK()) {
                reasons.add("薪资上限(" + salaryInfo.maxK + "K)低于底薪红线(" + profile.getHardFloorSalaryK() + "K)");
            }
        }
        if (rules.isVetoSingleRest()) {
            if (containsPositiveTerm(jd, "单休")
                    || containsPositiveTerm(jobName, "单休")
                    || containsPositiveTerm(labelsText, "单休")) {
                reasons.add("明确单休");
            }
        }
        if (rules.isVetoDegreeMismatch()) {
            String reqDeg = effectiveJobDegree(job);
            int degreeGap = compareJobDegreeToUserDegree(reqDeg, profile.getUserDegree());
            if (degreeGap > 0) {
                reasons.add("学历不达标(要求" + reqDeg + " > 本人" + safe(profile.getUserDegree()) + ")");
            }
        }
        return reasons;
    }

    /**
     * 外包/驻场硬红线判定：
     * 1. 排除否定句式（非外包、无需驻场、不要求驻场、非劳务派遣等）；
     * 2. 排除甲方管理/对接外包供应商等非本岗位用工方式描述（如「甲方直招，负责管理外包供应商」「对接外包团队」）；
     * 3. 仅当确切描述本岗位用工性质为外包/驻场/劳务派遣/人力外派时触发硬红线。
     */
    public static boolean hasPositiveOutsourceSignal(String company, String jobName, String jd) {
        String[] terms = { "外包", "驻场", "劳务派遣", "人力外派" };
        String safeCompany = safe(company);
        if (!safeCompany.isBlank()) {
            for (String term : terms) {
                if (containsPositiveTerm(safeCompany, term)) {
                    return true;
                }
            }
        }
        String safeTitle = safe(jobName);
        if (!safeTitle.isBlank()) {
            for (String term : terms) {
                if (containsDirectEmploymentOutsource(safeTitle, term)) {
                    return true;
                }
            }
        }
        String safeJd = safe(jd);
        if (!safeJd.isBlank()) {
            for (String term : terms) {
                if (containsDirectEmploymentOutsource(safeJd, term)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean containsDirectEmploymentOutsource(String text, String term) {
        if (text == null || text.isBlank() || term == null || term.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        String target = term.trim().toLowerCase(Locale.ROOT);
        int idx = lower.indexOf(target);
        while (idx >= 0) {
            if (!isPrecededByNegation(lower, idx)
                    && !isVendorManagementContext(lower, idx, idx + target.length())) {
                return true;
            }
            idx = lower.indexOf(target, idx + target.length());
        }
        return false;
    }

    private static boolean isVendorManagementContext(String lower, int matchStart, int matchEnd) {
        // 检查词后紧跟的供应商/管理名词（如：外包供应商、外包厂商、外包服务商、外包管理）
        String suffix = lower.substring(matchEnd, Math.min(lower.length(), matchEnd + 6));
        for (String noun : VENDOR_NOUNS) {
            if (suffix.startsWith(noun)) {
                return true;
            }
        }
        // 检查同一分句内词前紧邻的甲方管理/协同动词（如：管理外包团队、对接外包、配合驻场客户、与外包团队协同）
        int windowStart = Math.max(0, matchStart - 10);
        String prefix = lower.substring(windowStart, matchStart);
        int sepIdx = Math.max(
                Math.max(prefix.lastIndexOf('，'), prefix.lastIndexOf(',')),
                Math.max(Math.max(prefix.lastIndexOf('。'), prefix.lastIndexOf('；')),
                        Math.max(prefix.lastIndexOf(';'), prefix.lastIndexOf('\n')))
        );
        if (sepIdx >= 0) {
            prefix = prefix.substring(sepIdx + 1);
        }
        for (String verb : VENDOR_MANAGEMENT_VERBS) {
            if (prefix.contains(verb)) {
                return true;
            }
        }
        if ((prefix.endsWith("与") || prefix.endsWith("和") || prefix.endsWith("对"))
                && (suffix.startsWith("团队") || suffix.startsWith("人员") || suffix.startsWith("开发"))) {
            return true;
        }
        return false;
    }

    /**
     * 判断文本中是否存在未被否定词修饰的关键词出现（如“非外包/无需驻场/无单休/不出差”返回 false）。
     */
    public static boolean containsPositiveTerm(String text, String term) {
        if (text == null || text.isBlank() || term == null || term.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        String target = term.trim().toLowerCase(Locale.ROOT);
        int idx = lower.indexOf(target);
        while (idx >= 0) {
            if (!isPrecededByNegation(lower, idx)) {
                return true;
            }
            idx = lower.indexOf(target, idx + target.length());
        }
        return false;
    }

    private static boolean isPrecededByNegation(String text, int matchStart) {
        if (matchStart <= 0) return false;
        int windowStart = Math.max(0, matchStart - 8);
        String prefix = text.substring(windowStart, matchStart);
        // 若前置窗口内有句号/分号/逗号/换行等分句边界，仅保留当前短语
        int sepIdx = Math.max(
                Math.max(prefix.lastIndexOf('，'), prefix.lastIndexOf(',')),
                Math.max(Math.max(prefix.lastIndexOf('。'), prefix.lastIndexOf('；')),
                        Math.max(prefix.lastIndexOf(';'), prefix.lastIndexOf('\n')))
        );
        if (sepIdx >= 0) {
            prefix = prefix.substring(sepIdx + 1);
        }
        String trimmed = prefix.replaceAll("[\\s:：/、\"'“”‘’()（）\\[\\]【】]+$", "");
        if (trimmed.endsWith("不得不")) {
            return false;
        }
        for (String neg : NEGATION_PREFIXES) {
            if (trimmed.endsWith(neg) || trimmed.contains(neg + "属") || trimmed.contains(neg + "任何")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 技能/岗位词匹配：
     * - 含 ASCII 字母数字的词（如 Java / Go / AI / C++ / RAG）使用 ASCII 词边界，
     *   避免 Java 误命中 JavaScript、AI 误命中 email/detail、Go 误命中 good/golang，
     *   同时允许紧邻中文字符（如「精通Java开发」「AI应用开发」）。
     * - 纯中文词使用精确子串匹配。
     */
    public static boolean matchesTerm(String haystackLower, String rawTerm) {
        if (haystackLower == null || haystackLower.isBlank() || rawTerm == null || rawTerm.isBlank()) return false;
        String term = rawTerm.trim().toLowerCase(Locale.ROOT);
        boolean startsAscii = isAsciiAlphaNum(term.charAt(0));
        boolean endsAscii = isAsciiAlphaNum(term.charAt(term.length() - 1));
        boolean endsPlusOrHash = term.endsWith("+") || term.endsWith("#");
        if (!startsAscii && !endsAscii && !endsPlusOrHash) {
            return haystackLower.contains(term);
        }
        Pattern pat = TERM_PATTERN_CACHE.computeIfAbsent(term, t -> {
            String left = isAsciiAlphaNum(t.charAt(0)) ? "(?<![a-z0-9])" : "";
            char last = t.charAt(t.length() - 1);
            String right = (isAsciiAlphaNum(last) || last == '+' || last == '#') ? "(?![a-z0-9+#])" : "";
            return Pattern.compile(left + Pattern.quote(t) + right);
        });
        return pat.matcher(haystackLower).find();
    }

    private static boolean isAsciiAlphaNum(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9');
    }

    // ==================== 9 维本地规则打分 ====================

    private DimensionScore scoreRoleSkillFit(
            BossJobDataEntity job,
            List<String> labels,
            PreferenceProfileDto profile,
            List<String> topReasons
    ) {
        List<String> targetRoles = profile.getTargetRoles() != null ? profile.getTargetRoles() : Collections.emptyList();
        List<String> coreSkills = profile.getCoreSkills() != null ? profile.getCoreSkills() : Collections.emptyList();
        List<String> bonusSkills = profile.getBonusSkills() != null ? profile.getBonusSkills() : Collections.emptyList();

        String titleLower = safe(job.getJobName()).toLowerCase(Locale.ROOT);
        String bodyLower = (safe(job.getJobName()) + " " + safe(job.getJobDescription()) + " "
                + safe(job.getMajorRequirements()) + " " + String.join(" ", labels))
                .toLowerCase(Locale.ROOT);

        if (targetRoles.isEmpty() && coreSkills.isEmpty() && bodyLower.isBlank()) {
            return unknownDimension(ScoringModels.DIM_ROLE_SKILL_FIT, "尚未填写目标岗位或核心技能，无法计算技能匹配度");
        }

        double score = 30.0;
        List<String> notes = new ArrayList<>();

        // 1. 目标岗位方向匹配（最多 +32 分，ASCII 词采用边界匹配防子串误命中）
        if (!targetRoles.isEmpty()) {
            int roleHits = 0;
            for (String role : targetRoles) {
                if (matchesTerm(titleLower, role)) {
                    roleHits += 2;
                } else if (matchesTerm(bodyLower, role)) {
                    roleHits += 1;
                }
            }
            double rolePts = Math.min(32.0, roleHits * 16.0);
            score += rolePts;
            if (roleHits >= 2) notes.add("标题直中目标方向");
            else if (roleHits == 1) notes.add("JD关联目标方向");
        } else {
            score += 16.0;
        }

        // 2. 核心技能命中率（最多 +32 分，避免 Java 命中 JavaScript / AI 命中 email 等）
        if (!coreSkills.isEmpty()) {
            int hit = 0;
            List<String> hitNames = new ArrayList<>();
            for (String skill : coreSkills) {
                if (CrossIndustrySkillCatalog.matchesProfileSkill(bodyLower, skill)) {
                    hit++;
                    if (hitNames.size() < 3) hitNames.add(skill);
                }
            }
            double ratio = (double) hit / Math.min(coreSkills.size(), 6);
            double skillPts = Math.min(32.0, ratio * 32.0);
            score += skillPts;
            if (hit > 0) {
                notes.add("核心技能命中 " + hit + "/" + coreSkills.size() + "(" + String.join("/", hitNames) + ")");
                topReasons.add("技能命中 " + hit + "/" + coreSkills.size());
            } else {
                notes.add("未命中设定核心技能");
            }
        } else {
            score += 14.0;
        }

        // 3. 加分技能（最多 +6 分）
        if (!bonusSkills.isEmpty()) {
            long bHit = bonusSkills.stream().filter(s -> CrossIndustrySkillCatalog.matchesProfileSkill(bodyLower, s)).count();
            score += Math.min(6.0, bHit * 3.0);
        }

        // 4. 经验/职级兼容度微调（仅在用户设定了期望职级时参与加减分，未设定期望职级不默认按 SENIOR 扣分）
        List<String> targetLevels = profile.getTargetLevels() != null && !profile.getTargetLevels().isEmpty()
                ? profile.getTargetLevels()
                : (profile.getTargetLevel() != null && !profile.getTargetLevel().isBlank()
                        ? List.of(profile.getTargetLevel().trim())
                        : Collections.emptyList());
        if (!targetLevels.isEmpty()) {
            int minAbsDelta = compareExperienceToTargetLevels(job.getExperience(), targetLevels);
            if (minAbsDelta == 0) {
                score += 4.0;
            } else if (minAbsDelta >= 2) {
                score -= 8.0;
                notes.add("经验要求(" + safe(job.getExperience()) + ")与期望职级跨度较大");
            }
        }

        // 5. 参考全局意向行业偏好（命中加分）
        List<String> prefIndustries = profile.getPreferredIndustries() != null ? profile.getPreferredIndustries() : Collections.emptyList();
        String jobIndustry = safe(job.getIndustry());
        if (!prefIndustries.isEmpty() && !jobIndustry.isBlank()) {
            boolean indHit = prefIndustries.stream().anyMatch(ind ->
                    jobIndustry.contains(ind) || ind.contains(jobIndustry));
            if (indHit) {
                score += 5.0;
                notes.add("命中意向行业(" + jobIndustry + ")");
            }
        }

        // 6. 本人实际学历门槛核查（独立阶梯罚分与等级封顶统一归口至 evaluateIndependentRiskPenalty，此处仅保留说明与标签，杜绝双重扣分）
        String reqDegree = effectiveJobDegree(job);
        int degreeGap = compareJobDegreeToUserDegree(reqDegree, profile.getUserDegree());
        if (degreeGap > 0) {
            notes.add("学历门槛高于本人(" + reqDegree + " > " + safe(profile.getUserDegree()) + ")");
            topReasons.add("学历门槛风险(要" + reqDegree + ")");
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 100.0));
        String confidence = !safe(job.getJobDescription()).isBlank() && (!coreSkills.isEmpty() || !targetRoles.isEmpty())
                ? "HIGH" : "MEDIUM";
        return scoredDimension(
                ScoringModels.DIM_ROLE_SKILL_FIT,
                finalScore,
                confidence,
                notes.isEmpty() ? "基础岗位方向匹配" : String.join("；", notes)
        );
    }

    private DimensionScore scorePersonalGrowthFit(
            BossJobDataEntity job,
            List<String> labels,
            PreferenceProfileDto profile,
            List<String> topReasons
    ) {
        String jd = safe(job.getJobDescription());
        String title = safe(job.getJobName());
        String labelsStr = labels != null && !labels.isEmpty() ? String.join(" ", labels) : "";
        if (jd.length() < 20 && title.isBlank() && labelsStr.isBlank()) {
            return unknownDimension(ScoringModels.DIM_PERSONAL_GROWTH_FIT, "岗位描述信息过少，暂无法判断成长空间");
        }
        String text = (title + " " + jd + " " + labelsStr).toLowerCase(Locale.ROOT);

        double score = 58.0;
        List<String> posHits = new ArrayList<>();
        List<String> negHits = new ArrayList<>();

        String[] positives = {"架构", "从0到1", "0到1", "主导", "技术负责", "高并发", "分布式", "大模型", "llm", "agent", "rag", "自研", "核心系统", "平台化", "带团队", "技术演进"};
        for (String kw : positives) {
            if (matchesTerm(text, kw)) {
                posHits.add(kw);
                score += 6.0;
            }
        }
        // 跨行业通用成长/培训/晋升线索（照顾非研发岗位）
        String[] generalGrowth = {"岗位晋升", "发展空间大", "晋升空间", "技能培训", "专业培训", "系统培训", "导师带教", "管培"};
        int generalHits = 0;
        for (String kw : generalGrowth) {
            if (matchesTerm(text, kw)) {
                posHits.add(kw);
                if (generalHits < 2) {
                    score += 4.0;
                }
                generalHits++;
            }
        }
        String[] negatives = {"外包", "驻场", "打杂", "纯维护", "简单维护", "客服", "电销"};
        for (String kw : negatives) {
            if (containsPositiveTerm(text, kw)) {
                negHits.add(kw);
                score -= 14.0;
            }
        }

        if (posHits.isEmpty() && negHits.isEmpty()) {
            return unknownDimension(ScoringModels.DIM_PERSONAL_GROWTH_FIT, "JD 未体现明确技术/职责成长信号，待 AI 深度分析");
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 15.0, 96.0));
        if (posHits.size() >= 2 && finalScore >= 76.0) {
            topReasons.add("成长线索：" + String.join("/", posHits.subList(0, Math.min(2, posHits.size()))));
        }
        String reason = (!posHits.isEmpty() ? "正向信号：" + String.join("、", posHits.subList(0, Math.min(4, posHits.size()))) : "")
                + (!negHits.isEmpty() ? (posHits.isEmpty() ? "" : "；") + "负向信号：" + String.join("、", negHits) : "");
        return scoredDimension(ScoringModels.DIM_PERSONAL_GROWTH_FIT, finalScore, "MEDIUM", reason);
    }

    private DimensionScore scoreSalaryFit(
            BossJobDataEntity job,
            BossService.SalaryInfo info,
            PreferenceProfileDto profile,
            List<String> topReasons
    ) {
        if (info == null || info.medianK == null) {
            return unknownDimension(ScoringModels.DIM_SALARY_FIT, "薪资标注为面议或无法解析");
        }
        Integer rawMin = profile.getExpectedSalaryMinK();
        Integer rawMax = profile.getExpectedSalaryMaxK();
        boolean hasMin = rawMin != null && rawMin > 0;
        boolean hasMax = rawMax != null && rawMax > 0;
        if (!hasMin && !hasMax) {
            return unknownDimension(ScoringModels.DIM_SALARY_FIT, "尚未设置期望月薪区间，暂不评价薪资匹配度");
        }
        double minExp = hasMin ? rawMin : 0;
        double maxExp = hasMax ? Math.max(minExp, rawMax) : Math.max(minExp + 5.0, minExp * 1.4);
        Integer hardFloor = profile.getHardFloorSalaryK();
        double floor = hardFloor != null && hardFloor > 0 ? hardFloor : (hasMin ? Math.max(1.0, minExp * 0.8) : 0);

        // 折算月均（把 14/15/16 薪折入等价月薪 K）
        double effectiveMonthlyK = info.medianK * (info.months != null ? info.months : 12) / 12.0;
        double score;
        String bandNote;

        if (effectiveMonthlyK < floor) {
            score = 15.0 + (effectiveMonthlyK / floor) * 28.0;
            bandNote = "低于底薪预期";
        } else if (effectiveMonthlyK >= maxExp) {
            double excessRatio = Math.min(1.0, (effectiveMonthlyK - maxExp) / Math.max(5.0, maxExp * 0.4));
            score = 90.0 + excessRatio * 10.0;
            bandNote = effectiveMonthlyK == maxExp ? "达到期望上限" : "高于期望上限";
            topReasons.add((effectiveMonthlyK == maxExp ? "薪资达标(" : "薪资超期望(") + job.getSalary() + ")");
        } else if (!hasMin) {
            score = 70.0 + 20.0 * (effectiveMonthlyK / maxExp);
            bandNote = "位于期望上限内";
            topReasons.add("薪资达标(" + job.getSalary() + ")");
        } else if (effectiveMonthlyK >= minExp) {
            double pos = maxExp > minExp ? (effectiveMonthlyK - minExp) / (maxExp - minExp) : 0.5;
            score = 74.0 + pos * 16.0;
            bandNote = "落入期望区间";
            topReasons.add("薪资达标(" + job.getSalary() + ")");
        } else {
            double pos = minExp > floor ? (effectiveMonthlyK - floor) / (minExp - floor) : 0.5;
            score = 46.0 + pos * 26.0;
            bandNote = "略低于期望下限";
        }

        // 宽薪资跨度只在本维度内部折价，绝不在 riskPenalty 重复扣分
        String spreadNote = "";
        if (info.minK != null && info.maxK != null && info.minK > 0 && ((double) info.maxK / info.minK) >= 1.8) {
            score -= 8.0;
            spreadNote = "；薪资跨度偏宽(" + info.minK + "-" + info.maxK + "K)，已折价8分";
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 100.0));
        String reason = String.format("挂牌 %s（折合月均 %.1fK），%s%s", job.getSalary(), effectiveMonthlyK, bandNote, spreadNote);
        return scoredDimension(ScoringModels.DIM_SALARY_FIT, finalScore, "HIGH", reason);
    }

    private static final String NON_WORK_REMOTE_SUFFIX =
            "(?!\\s*(?:进行|参加|完成)?\\s*(?:视频面试|面试|笔试|技术支持|协助|运维|控制|监控))";
    private static final Pattern REMOTE_WORK_PATTERN = Pattern.compile(
            "(?:远程办公|居家办公|远程工作|(?:全|纯|可|支持)远程)" + NON_WORK_REMOTE_SUFFIX + "|\\b(?i:wfh)\\b");
    private static final Pattern FULL_REMOTE_WORK_PATTERN = Pattern.compile(
            "(?:全|纯|完全|100\\s*[%％])\\s*远程(?:办公|工作)?+" + NON_WORK_REMOTE_SUFFIX
                    + "|(?<!not )(?<!not a )(?<!no )\\b(?:fully[ -]+|100\\s*%\\s*)remote\\b"
                    + "(?!\\s+(?:video\\s+)?(?:interview|screening|test|assessment|technical support))");

    private static boolean hasRemoteWorkSignal(String text, Pattern pattern) {
        var matcher = pattern.matcher(text);
        while (matcher.find()) {
            if (!isPrecededByNegation(text, matcher.start())) return true;
        }
        return false;
    }

    private static boolean listsRemoteLocation(String text) {
        return Arrays.stream(text.split("[/·,，、()（）\\[\\]【】]+"))
                .map(String::trim)
                .anyMatch(segment -> "远程".equals(segment) || "remote".equalsIgnoreCase(segment));
    }

    static boolean isExplicitlyFullRemote(BossJobDataEntity job) {
        String location = safe(job.getLocation());
        String address = safe(job.getCompanyAddress());
        String text = String.join("\n", location, address, safe(job.getJobName()),
                safe(job.getJobLabels()), safe(job.getJobDescription())).toLowerCase(Locale.ROOT);
        if (containsPositiveTerm(text, "混合办公") || matchesTerm(text, "hybrid")) {
            return false;
        }
        return listsRemoteLocation(location) || listsRemoteLocation(address)
                || "远程办公".equals(location) || "居家办公".equals(location)
                || hasRemoteWorkSignal(text, FULL_REMOTE_WORK_PATTERN);
    }

    private DimensionScore scoreLocationFit(
            BossJobDataEntity job,
            List<String> labels,
            String normPlatform,
            PreferenceProfileDto profile,
            List<String> topReasons
    ) {
        String loc = safe(job.getLocation());
        String addr = safe(job.getCompanyAddress());
        String jd = safe(job.getJobDescription());
        String title = safe(job.getJobName());
        String labelsStr = labels != null ? String.join("\n", labels) : "";
        String homeCity = safe(profile.getHomeCity());
        List<String> districts = profile.getPreferredDistricts() != null ? profile.getPreferredDistricts() : Collections.emptyList();
        List<String> targetRoles = profile.getTargetRoles() != null ? profile.getTargetRoles() : Collections.emptyList();

        String fullLoc = (loc + " " + addr).toLowerCase(Locale.ROOT);
        String remoteContext = String.join("\n", loc, addr, title, labelsStr, jd);
        boolean isFullRemote = listsRemoteLocation(loc) || listsRemoteLocation(addr)
                || hasRemoteWorkSignal(remoteContext, REMOTE_WORK_PATTERN);
        boolean isHybrid = containsPositiveTerm(remoteContext, "混合办公") || matchesTerm(remoteContext, "hybrid");
        boolean onsiteOnly = "ONSITE_ONLY".equals(profile.getRemotePreference());
        if (loc.isBlank() && addr.isBlank() && (!isFullRemote || onsiteOnly)) {
            return unknownDimension(ScoringModels.DIM_LOCATION_FIT, "岗位未提供城市与办公地址");
        }

        // M5：跨境/海外岗位地点保护——避免用户仅填写国内城市时被误判为 26 分跨城低分
        boolean isOverseasJob = ScoringModels.PLATFORM_WPIN.equals(normPlatform)
                || GeoLocationService.isOverseasJobLocation(job);
        if (isOverseasJob) {
            String regionLabel = OverseasLocationCatalog.extractRegionLabel(loc, addr);
            String displayRegion = regionLabel != null ? regionLabel : (loc.isBlank() ? addr : loc);
            if (OverseasLocationCatalog.matchesUserOverseasIntent(loc, addr, homeCity, districts, targetRoles)) {
                double overseasScore = isFullRemote && !onsiteOnly ? 90.0 : 84.0;
                topReasons.add("海外地点匹配(" + displayRegion + ")");
                return scoredDimension(ScoringModels.DIM_LOCATION_FIT, overseasScore, "HIGH",
                        "命中海外/驻外意向地点（" + displayRegion + "）");
            }
            if (!onsiteOnly && isFullRemote) {
                return scoredDimension(ScoringModels.DIM_LOCATION_FIT, 78.0, "MEDIUM",
                        "海外岗位支持远程办公（" + displayRegion + "）");
            }
            return unknownDimension(ScoringModels.DIM_LOCATION_FIT,
                    "海外/驻外岗位（" + displayRegion + "），你当前仅配置国内常驻城市，不作跨城扣分惩罚");
        }

        double score;
        List<String> notes = new ArrayList<>();

        if (homeCity.isBlank()) {
            score = 72.0;
            if (!fullLoc.isBlank()) notes.add("地点：" + (loc.isBlank() ? addr : loc));
        } else if (fullLoc.contains(homeCity.toLowerCase(Locale.ROOT))) {
            score = 74.0;
            notes.add("同城(" + homeCity + ")");
        } else if (!onsiteOnly && isFullRemote) {
            score = 76.0;
            notes.add("跨城但支持全远程办公");
        } else if (!onsiteOnly && isHybrid) {
            score = 42.0;
            notes.add("跨城且仅支持混合办公（仍需部分到岗）");
        } else {
            score = 26.0;
            notes.add("与常住城市(" + homeCity + ")不一致");
        }

        String matchedDistrict = null;
        for (String d : districts) {
            if (!d.isBlank() && fullLoc.contains(d.toLowerCase(Locale.ROOT))) {
                matchedDistrict = d;
                break;
            }
        }
        if (matchedDistrict != null) {
            score += 20.0;
            notes.add("命中意向商圈/区(" + matchedDistrict + ")");
            topReasons.add("商圈匹配(" + matchedDistrict + ")");
        }

        if (!onsiteOnly && (isFullRemote || isHybrid)) {
            if ("PREFER_REMOTE".equals(profile.getRemotePreference())) {
                score += isFullRemote ? 14.0 : 8.0;
                notes.add(isFullRemote ? "符合远程办公偏好" : "支持混合办公");
            } else {
                score += isFullRemote ? 6.0 : 3.0;
                notes.add(isFullRemote ? "支持远程办公" : "支持混合办公");
            }
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 100.0));
        return scoredDimension(ScoringModels.DIM_LOCATION_FIT, finalScore, homeCity.isBlank() ? "LOW" : "HIGH", String.join("；", notes));
    }

    private static boolean hasPositiveBenefit(String[] clauses, String... terms) {
        for (String clause : clauses) {
            if (clause.contains("自理") || clause.contains("自费")) continue;
            for (String term : terms) {
                if (containsPositiveTerm(clause, term)) return true;
            }
        }
        return false;
    }

    private DimensionScore scoreWelfareFit(
            BossJobDataEntity job,
            List<String> labels,
            List<String> topReasons
    ) {
        String text = String.join("\n", safe(job.getJobName()), safe(job.getJobDescription()), String.join("\n", labels))
                .toLowerCase(Locale.ROOT);
        if (text.isBlank()) {
            return unknownDimension(ScoringModels.DIM_WELFARE_FIT, "岗位未披露福利与作息信息");
        }

        double score = 60.0;
        List<String> pos = new ArrayList<>();
        List<String> neg = new ArrayList<>();
        String[] benefitClauses = text.split("[\\n。；;，,、！!？?]+");

        if (hasPositiveBenefit(benefitClauses, "周末双休", "每周双休", "双休")) {
            score += 16; pos.add("双休");
        }
        if (hasPositiveBenefit(benefitClauses, "全额公积金", "六险一金", "六险二金")) {
            score += 14; pos.add("高标准五险一金");
        } else if (hasPositiveBenefit(benefitClauses, "五险一金")) {
            score += 8; pos.add("五险一金");
        }
        if (hasPositiveBenefit(benefitClauses, "弹性")) { score += 8; pos.add("弹性工时"); }
        if (hasPositiveBenefit(benefitClauses, "年终奖", "年底双薪", "年终双薪", "13薪", "14薪", "15薪", "16薪",
                "股票", "期权", "绩效奖金", "项目奖金")) {
            score += 6; pos.add("年终/激励");
        }
        if (hasPositiveBenefit(benefitClauses, "餐补", "餐饮补贴", "餐费补贴", "房补", "住房补贴", "交通补",
                "免费三餐", "通讯补", "通讯津贴", "包食宿", "包吃住", "包吃包住", "免费提供吃住", "提供住宿",
                "免费住宿", "驻外补贴", "海外补贴", "外派津贴", "出差补贴")) {
            score += 6; pos.add("生活/驻外补贴");
        }
        if (hasPositiveBenefit(benefitClauses, "带薪年假", "补充医疗", "定期体检", "境外保险", "海外保险",
                "探亲假", "带薪回国休假")) {
            score += 5; pos.add("年假/保障");
        }
        if (hasPositiveBenefit(benefitClauses, "报销机票", "往返机票", "机票报销", "报销签证", "签证报销",
                "可协助办理工作签证", "正规工签")) {
            score += 6; pos.add("出海配套");
        }

        // 大小周/单休/高压加班只在本维度内扣分，绝不在 riskPenalty 重复扣分
        if (containsPositiveTerm(text, "大小周")) { score -= 20; neg.add("大小周"); }
        if (containsPositiveTerm(text, "单休")) { score -= 35; neg.add("单休"); }
        if (containsPositiveTerm(text, "996") || containsPositiveTerm(text, "高强度加班") || containsPositiveTerm(text, "接受加班")) { score -= 18; neg.add("加班强度信号"); }

        if (pos.isEmpty() && neg.isEmpty()) {
            return unknownDimension(ScoringModels.DIM_WELFARE_FIT, "JD 及标签未提及作息与福利细节");
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 98.0));
        if (pos.size() >= 2 && neg.isEmpty()) {
            topReasons.add("福利：" + String.join("/", pos.subList(0, Math.min(2, pos.size()))));
        }
        String reason = (!pos.isEmpty() ? "亮点：" + String.join("、", pos) : "")
                + (!neg.isEmpty() ? (pos.isEmpty() ? "" : "；") + "扣分：" + String.join("、", neg) : "");
        return scoredDimension(ScoringModels.DIM_WELFARE_FIT, finalScore, "MEDIUM", reason);
    }

    /**
     * 第 10 维：岗位新鲜度与活跃度（A 轴主观匹配，支持 0–10 星权重自由调节）。
     * 综合真实空置挂牌天数、HR 活跃度走势与近 14 天复扫异动（涨薪/放宽门槛/重启/降薪）给出本地确定性评分。
     */
    private DimensionScore scoreJobFreshness(
            BossJobDataEntity job,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now,
            List<String> topReasons
    ) {
        if (BossService.isPlatformClosed(job)) {
            return scoredDimension(ScoringModels.DIM_JOB_FRESHNESS, 10.0, "HIGH", "岗位已停止招聘 / 招满归档");
        }
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        String hrActive = BossService.recentHrStatus(job, refNow);
        int hrRank = JobChangeLogService.hrHeatRank(hrActive);
        boolean veryActiveHr = hrRank >= 4;
        boolean warmHr = hrRank >= 3;
        boolean coldHr = hrRank == 0 || hrRank == 1;

        boolean hasMultiObservation = job.getFirstSeenAt() != null && job.getLastSeenAt() != null;
        LocalDateTime discovered = job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt();
        Long spanDays = discovered != null ? Math.max(1L, Duration.between(discovered, refNow).toDays() + 1L) : null;
        long observedDays = hasMultiObservation
                ? Duration.between(job.getFirstSeenAt(), job.getLastSeenAt()).toDays() + 1L : 0L;

        if (spanDays == null && hrRank < 0 && (recentChanges == null || recentChanges.isEmpty())) {
            return unknownDimension(ScoringModels.DIM_JOB_FRESHNESS, "缺少发现时间与 HR 活跃度信息");
        }

        List<String> notes = new ArrayList<>();
        double score = 72.0;
        boolean isBaseline = BossService.isBaselineJob(job);
        boolean platformFresh = BossService.isPlatformMarkedFresh(job);

        if (spanDays != null) {
            if (spanDays <= 3) {
                if (!isBaseline) {
                    score = 90.0;
                    notes.add("增量新发现(" + spanDays + "天)");
                } else if (platformFresh) {
                    score = 88.0;
                    notes.add("平台标「最新」(追踪" + spanDays + "天)");
                } else {
                    score = 72.0;
                    notes.add("建库基线(已追踪" + spanDays + "天，原发布日未知)");
                }
            } else if (spanDays <= 7) {
                if (!isBaseline) {
                    score = 82.0;
                    notes.add("近期新岗(" + spanDays + "天)");
                } else if (platformFresh) {
                    score = 82.0;
                    notes.add("平台标「最新」(追踪" + spanDays + "天)");
                } else {
                    score = 72.0;
                    notes.add("建库基线(已追踪" + spanDays + "天，原发布日未知)");
                }
            } else if (spanDays <= 14) {
                score = 72.0;
                notes.add("常规在招(" + spanDays + "天)");
            } else if (observedDays < 30) {
                score = veryActiveHr ? 65.0 : 58.0;
                notes.add("发现距今" + spanDays + "天");
            } else {
                // 长期空置≥30天：区分「HR仍活跃（可能高门槛难招）」与「HR偏冷（疑似僵尸岗）」
                if (warmHr) {
                    score = 52.0;
                    notes.add("长挂" + spanDays + "天但HR仍活跃(待甄别)");
                } else if (coldHr) {
                    score = 26.0;
                    notes.add("持续观测" + observedDays + "天且HR偏冷(疑似僵尸)");
                } else {
                    score = 58.0;
                    notes.add("持续观测" + observedDays + "天，当前 HR 活跃度待确认");
                }
            }
        }

        // HR 活跃度修正
        if (hrRank == 4) {
            score += 8.0;
            notes.add("HR" + hrActive);
        } else if (hrRank == 3) {
            score += 3.0;
            notes.add("HR" + hrActive);
        } else if (hrRank == 1) {
            score -= 12.0;
            notes.add("HR活跃偏低(" + hrActive + ")");
        } else if (hrRank == 0) {
            score -= 24.0;
            notes.add("HR长期不活跃(" + hrActive + ")");
        }

        // 近期复扫异动修正（涨薪/放宽门槛/重启代表诚意与急招，降薪代表预算收缩）
        if (recentChanges != null && !recentChanges.isEmpty()) {
            Set<String> seenTypes = new LinkedHashSet<>();
            for (JobChangeItemDto ch : recentChanges) {
                if (ch == null || ch.getChangeType() == null || !seenTypes.add(ch.getChangeType())) continue;
                switch (ch.getChangeType()) {
                    case JobChangeLogService.TYPE_SALARY_UP -> {
                        score += 12.0;
                        notes.add("复扫捕获涨薪↑");
                        topReasons.add("近期涨薪↑");
                    }
                    case JobChangeLogService.TYPE_REQ_RELAXED -> {
                        score += 10.0;
                        notes.add("复扫捕获门槛放宽");
                        topReasons.add("门槛放宽");
                    }
                    case JobChangeLogService.TYPE_REOPENED -> {
                        score += 8.0;
                        notes.add("停招/沉寂后重启");
                        topReasons.add("重启急招");
                    }
                    case JobChangeLogService.TYPE_HR_WARMED -> {
                        score += 5.0;
                        notes.add("HR近期升温");
                    }
                    case JobChangeLogService.TYPE_SALARY_DOWN -> {
                        score -= 15.0;
                        notes.add("复扫捕获降薪↓");
                    }
                    case JobChangeLogService.TYPE_HR_COOLED -> {
                        score -= 8.0;
                        notes.add("HR近期转冷");
                    }
                    default -> {}
                }
            }
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 98.0));
        if (finalScore >= 90.0 && spanDays != null && spanDays <= 7 && veryActiveHr && !coldHr && (!isBaseline || platformFresh)) {
            topReasons.add("新出热岗");
        }
        String confidence = (isBaseline && !platformFresh && (spanDays == null || spanDays <= 7))
                ? "MEDIUM"
                : (hasMultiObservation && hrRank >= 0 ? "HIGH" : "MEDIUM");
        return scoredDimension(ScoringModels.DIM_JOB_FRESHNESS, finalScore, confidence,
                notes.isEmpty() ? "综合挂牌时长与 HR 活跃度评估" : String.join("；", notes));
    }

    private DimensionScore scoreRoleCoreness(
            BossJobDataEntity job,
            BossService.SalaryInfo salaryInfo,
            CompanyPeerStats peerStats,
            List<String> topReasons
    ) {
        String hrPos = safe(job.getHrPosition());
        String text = (safe(job.getJobName()) + " " + safe(job.getJobDescription())).toLowerCase(Locale.ROOT);

        double score = 56.0;
        int signalCount = 0;
        List<String> notes = new ArrayList<>();

        if (hrPos.contains("CTO") || hrPos.contains("VP") || hrPos.contains("总监") || hrPos.contains("创始人")
                || hrPos.contains("CEO") || hrPos.contains("首席") || hrPos.contains("负责人") || hrPos.contains("架构师")) {
            score += 20;
            signalCount++;
            notes.add("业务/技术负责人直招(" + hrPos + ")");
            topReasons.add("负责人直招");
        } else if (hrPos.contains("经理") || hrPos.contains("主管") || hrPos.contains("组长") || hrPos.toLowerCase(Locale.ROOT).contains("lead")) {
            score += 10;
            signalCount++;
            notes.add("团队管理层直招(" + hrPos + ")");
        }

        Double percentile = (peerStats != null && salaryInfo != null) ? peerStats.salaryPercentile(salaryInfo.medianK) : null;
        if (percentile != null) {
            signalCount++;
            if (percentile >= 0.7) {
                score += 14;
                notes.add("薪资居同社在招岗前30%(共" + peerStats.activeCount() + "岗)");
            } else if (percentile <= 0.25) {
                score -= 10;
                notes.add("薪资居同社在招岗后25%(共" + peerStats.activeCount() + "岗)");
            } else {
                notes.add("薪资居同社中位(共" + peerStats.activeCount() + "岗)");
            }
        }

        if (text.contains("核心业务") || text.contains("核心团队") || text.contains("主力产品") || text.contains("主航道") || text.contains("商业化")) {
            score += 10;
            signalCount++;
            notes.add("JD提及核心业务/商业化");
        }
        if (containsPositiveTerm(text, "外包") || containsPositiveTerm(text, "驻场")
                || containsPositiveTerm(text, "劳务派遣") || containsPositiveTerm(text, "临时支持")) {
            score -= 26;
            signalCount++;
            notes.add("存在外包/边缘支撑表述");
        }

        if (signalCount == 0) {
            return unknownDimension(ScoringModels.DIM_ROLE_CORENESS, "本地暂无直招职级或同社对比信号，待 AI 深度查证");
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 15.0, 95.0));
        String confidence = signalCount >= 2 ? "MEDIUM" : "LOW";
        return scoredDimension(ScoringModels.DIM_ROLE_CORENESS, finalScore, confidence, String.join("；", notes));
    }

    private static final String SCALE_QUANTITY = "((?:\\d{1,3}(?:[,，]\\d{3})+|\\d+)(?:\\.\\d+)?)"
            + "\\s*([万千]?)\\s*(人(?:员)?|名(?:员工)?|员工)?";
    private static final Pattern SCALE_RANGE_PATTERN = Pattern.compile(SCALE_QUANTITY + "\\s*[-－–—~～至到]\\s*" + SCALE_QUANTITY);
    private static final Pattern SCALE_SINGLE_PATTERN = Pattern.compile(
            "(?:(大于等于|大于|超过|不低于|不少于|至少|少于|小于|不超过|至多|[<>＜＞]=?|[≥≤])\\s*)?"
                    + SCALE_QUANTITY + "(?:\\s*(以上|以下|以内|[+＋](?:人)?))?");

    /**
     * 解析跨平台公司规模人数区间 [min, max]（覆盖 Boss / 智联 / 51job / 猎聘 / 央国企 / 外聘网全部常见格式）。
     */
    public static int[] parseCompanyScaleBounds(String scale) {
        if (scale == null || scale.isBlank()) return null;
        String s = scale.trim();
        var range = SCALE_RANGE_PATTERN.matcher(s);
        if (range.matches()) {
            // “1-2万人”共用末尾单位，“500-1千人”前端点按人数理解。
            String rightUnit = range.group(5);
            boolean usesTrailingUnit = range.group(2).isEmpty() && range.group(3) == null && !rightUnit.isEmpty();
            if (!range.group(2).isEmpty() && rightUnit.isEmpty() && range.group(6) == null) return null;
            String leftUnit = usesTrailingUnit ? rightUnit : range.group(2);
            Integer a = parseHeadcount(range.group(1), leftUnit);
            Integer b = parseHeadcount(range.group(4), rightUnit);
            if (usesTrailingUnit && a != null && b != null && a > b) {
                a = parseHeadcount(range.group(1), "");
            }
            if (a == null || b == null || (usesTrailingUnit && a > b)) return null;
            return new int[]{Math.min(a, b), Math.max(a, b)};
        }
        var single = SCALE_SINGLE_PATTERN.matcher(s);
        if (!single.matches()) return null;
        Integer n = parseHeadcount(single.group(2), single.group(3));
        if (n == null || (single.group(1) != null && single.group(5) != null)) return null;
        String qualifier = single.group(1) != null ? single.group(1) : single.group(5);
        return switch (qualifier == null ? "" : qualifier) {
            case "以上", "+", "＋", "+人", "＋人", "大于等于", "大于", "超过", "不低于", "不少于", "至少",
                    ">", "＞", ">=", "＞=", "≥" -> new int[]{n, Integer.MAX_VALUE};
            case "以下", "少于", "小于", "<", "＜" -> new int[]{0, Math.max(0, n - 1)};
            case "以内", "不超过", "至多", "<=", "＜=", "≤" -> new int[]{0, n};
            default -> new int[]{n, n};
        };
    }

    private static Integer parseHeadcount(String number, String unit) {
        int scale = switch (unit) {
            case "万" -> 4;
            case "千" -> 3;
            default -> 0;
        };
        try {
            return new BigDecimal(number.replace(",", "").replace("，", ""))
                    .scaleByPowerOfTen(scale)
                    .intValueExact();
        } catch (NumberFormatException | ArithmeticException ignored) {
            return null;
        }
    }

    private static boolean scaleBoundsOverlap(int[] a, int[] b) {
        if (a == null || b == null) return false;
        if (a[0] == a[1] || b[0] == b[1]) {
            return a[0] <= b[1] && b[0] <= a[1];
        }
        // 区间采用严格内点重叠，避免 0-20人 与 20-99人、500-1000人 与 1000-9999人 在端点相切误命中
        return a[0] < b[1] && b[0] < a[1];
    }

    private static boolean isUninformativeStage(String stage) {
        if (stage == null || stage.isBlank()) return true;
        String s = stage.trim();
        return s.equals("融资未公开") || s.equals("公开单位") || s.equals("其他") || s.equals("其它") || s.equals("未知");
    }

    static boolean isListedCompanyStage(String stage) {
        return containsPositiveTerm(stage, "上市") && !stage.contains("未上市")
                && !stage.contains("非上市") && !stage.contains("拟上市");
    }

    private static String friendlyTierLabel(String tierHint) {
        if (tierHint == null || tierHint.isBlank()) return "";
        return switch (tierHint.trim().toUpperCase(Locale.ROOT)) {
            case "CENTRAL_SOE" -> "央企";
            case "STATE_BANK" -> "国有银行";
            case "PUBLIC_INSTITUTION" -> "事业单位";
            case "PROVINCIAL_SOE" -> "省属国企";
            case "MUNICIPAL_SOE" -> "市属国企";
            case "OTHER" -> "";
            default -> tierHint.trim();
        };
    }

    private DimensionScore scoreCompanyStability(BossJobDataEntity job, PreferenceProfileDto profile, List<String> topReasons) {
        String stage = safe(job.getFinancingStage());
        String scale = safe(job.getCompanyScale());
        String tierHint = safe(job.getCompanyTier());
        String tierUpper = tierHint.toUpperCase(Locale.ROOT);
        String tierLabel = friendlyTierLabel(tierHint);
        boolean hasUsefulTier = !tierLabel.isBlank();
        boolean hasUsefulStage = !isUninformativeStage(stage);
        int[] scaleBounds = parseCompanyScaleBounds(scale);

        if (!hasUsefulStage && !hasUsefulTier && scaleBounds == null) {
            return unknownDimension(ScoringModels.DIM_COMPANY_STABILITY, "缺少公司融资阶段与规模信息");
        }

        double score = 58.0;
        boolean largeScale = scaleBounds != null && scaleBounds[0] >= 1000;
        boolean listed = isListedCompanyStage(stage);
        if (listed) score = 84.0;
        else if (tierUpper.contains("CENTRAL_SOE") || stage.contains("央企") || stage.contains("中央企业") || tierHint.contains("央企")) score = 84.0;
        else if (tierUpper.contains("STATE_BANK") || stage.contains("国有银行")) score = 82.0;
        else if (tierUpper.contains("PUBLIC_INSTITUTION") || stage.contains("事业单位") || stage.contains("机关")) score = 80.0;
        else if (tierUpper.contains("PROVINCIAL_SOE") || tierUpper.contains("MUNICIPAL_SOE")
                || stage.contains("国有") || stage.contains("国企") || stage.contains("省属") || stage.contains("市属") || tierHint.contains("国企")) score = 78.0;
        else if (stage.contains("D轮") || stage.contains("以上")) score = 78.0;
        else if (stage.contains("C轮")) score = 72.0;
        else if (stage.contains("外商独资") || stage.contains("外资") || stage.contains("外企")) score = 72.0;
        else if (stage.contains("战略融资")) score = 70.0;
        else if (stage.contains("不需要融资")) score = largeScale ? 80.0 : 68.0;
        else if (stage.contains("合资") || stage.contains("港澳台")) score = 68.0;
        else if (stage.contains("B轮")) score = 65.0;
        else if (stage.contains("股份制")) score = 64.0;
        else if (stage.contains("A轮")) score = 56.0;
        else if (stage.contains("天使")) score = 46.0;
        else if (stage.contains("未融资")) score = 48.0;

        if (scaleBounds != null) {
            if (scaleBounds[0] >= 10000) score += 8.0;
            else if (scaleBounds[0] >= 1000) score += 5.0;
            else if (scaleBounds[0] >= 500) score += 2.0;
            else if (scaleBounds[1] <= 20) score -= 10.0;
            else if (scaleBounds[1] <= 50 && scaleBounds[0] <= 1) score -= 4.0;
        }

        // 参考全局偏好中勾选的公司规模/融资阶段（规模同时支持跨平台人数区间重叠匹配）
        List<String> prefNotes = new ArrayList<>();
        if (profile != null && profile.getPreferredScales() != null && scaleBounds != null) {
            boolean scaleMatched = profile.getPreferredScales().stream()
                    .anyMatch(s -> scaleBoundsOverlap(scaleBounds, parseCompanyScaleBounds(s)));
            if (scaleMatched) {
                score += 3.0;
                prefNotes.add("符合偏好规模");
            }
        }
        if (profile != null && profile.getPreferredStages() != null && !profile.getPreferredStages().isEmpty() && hasUsefulStage) {
            if (profile.getPreferredStages().stream().filter(s -> s != null && !s.isBlank())
                    .anyMatch(s -> isListedCompanyStage(s) ? listed : stage.contains(s) || s.contains(stage))) {
                score += 3.0;
                prefNotes.add("符合偏好融资");
            }
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 20.0, 92.0));
        String displayStage = hasUsefulTier && (!hasUsefulStage || "国企".equals(stage) || "国有企业".equals(stage))
                ? tierLabel : (hasUsefulStage ? stage : tierLabel);
        if (finalScore >= 82.0) {
            topReasons.add(displayStage + (scaleBounds == null ? "" : "·" + scale));
        }
        String suffix = prefNotes.isEmpty() ? "" : "；" + String.join("、", prefNotes);
        String reason = String.format("基于基础资料(%s / %s)%s，尚未联网核查财报与舆情",
                displayStage.isBlank() ? (stage.isBlank() ? "融资/性质未知" : stage) : displayStage,
                scaleBounds == null ? "规模未知" : scale,
                suffix);
        return scoredDimension(ScoringModels.DIM_COMPANY_STABILITY, finalScore, "LOW", reason);
    }

    // ==================== 独立风险扣分（绝不与维度重复扣分） ====================

    static boolean freshnessWeighted(PreferenceProfileDto profile) {
        return profile == null || profile.getWeights() == null
                || profile.getWeights().getOrDefault(ScoringModels.DIM_JOB_FRESHNESS, 0.0) > 0.0001;
    }

    private double evaluateIndependentRiskPenalty(
            BossJobDataEntity job,
            String normPlatform,
            PreferenceProfileDto profile,
            LocalDateTime now,
            List<String> riskNotes
    ) {
        double penalty = 0.0;

        // 学历硬门槛独立阶梯罚分 + 等级封顶（不与 role_skill_fit 重复扣分）：
        // - 跨 2 档及以上（如本科遇博士/博士后、大专遇硕士/博士）：-24 分，封顶 C 级；
        // - 跨 1 档且为央国企（网申系统铁门槛）：-18 分，封顶 C 级；
        // - 跨 1 档且为商业四平台（保留极少数经验破格空间）：-10 分，封顶 B 级（绝不进 S/A）。
        if (profile != null) {
            String reqDeg = effectiveJobDegree(job);
            int degreeGap = compareJobDegreeToUserDegree(reqDeg, profile.getUserDegree());
            if (degreeGap >= 2) {
                penalty += 24.0;
                riskNotes.add("学历硬门槛严重不符(要求" + reqDeg + " > 本人" + safe(profile.getUserDegree()) + "，封顶C级)");
            } else if (degreeGap == 1) {
                if (ScoringModels.PLATFORM_SOE.equals(normPlatform)) {
                    penalty += 18.0;
                    riskNotes.add("央国企学历硬门槛不符(要求" + reqDeg + " > 本人" + safe(profile.getUserDegree()) + "，封顶C级)");
                } else {
                    penalty += 10.0;
                    riskNotes.add("学历门槛高于本人(要求" + reqDeg + " > 本人" + safe(profile.getUserDegree()) + "，封顶B级)");
                }
            }
        }

        // 注：HR 长期不活跃与挂牌≥30天空置已归口至第 10 维「岗位新鲜度与活跃度」独立打分，
        // 仅在用户将该维度设为 0 星（关闭新鲜度权重）时才保留极端僵尸岗兜底风险扣分，彻底杜绝双重扣分。
        if (!freshnessWeighted(profile)) {
            String hrActive = BossService.recentHrStatus(job, now != null ? now : LocalDateTime.now());
            if (hrActive.contains("年") || hrActive.contains("半年前")) {
                penalty += 10.0;
                riskNotes.add("HR长期不活跃(" + hrActive + ")");
            }
            if (job.getFirstSeenAt() != null && job.getLastSeenAt() != null) {
                long days = Duration.between(job.getFirstSeenAt(), job.getLastSeenAt()).toDays();
                int rank = JobChangeLogService.hrHeatRank(hrActive);
                if (days >= 30 && rank >= 1 && rank < 3
                        && (rank == 1 || hrActive.contains("月") || hrActive.contains("周") || hrActive.contains("超30天"))) {
                    penalty += 6.0;
                    riskNotes.add("持续观测超" + days + "天且HR活跃偏低");
                }
            }
        }

        if (!"NOTICE".equalsIgnoreCase(job.getEntryType()) && safe(job.getJobDescription()).length() < 30) {
            penalty += 6.0;
            riskNotes.add("岗位描述过于简略");
        }
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        if (job.getDeadlineAt() != null && job.getDeadlineAt().isBefore(refNow)) {
            penalty += 12.0;
            riskNotes.add("网申报名已截止");
        }

        // M5：0-Key 驻外/出国求职防坑红线（仅对明确高危红线扣分提醒）
        boolean overseasJob = ScoringModels.PLATFORM_WPIN.equals(normPlatform)
                || GeoLocationService.isOverseasJobLocation(job);
        if (overseasJob) {
            List<OverseasRiskTagDetector.OverseasRiskTag> overseasRisks = OverseasRiskTagDetector.detect(
                    job.getJobName(), job.getCompanyName(), job.getJobDescription(), job.getJobLabels(), true);
            for (OverseasRiskTagDetector.OverseasRiskTag tag : overseasRisks) {
                if ("HIGH".equalsIgnoreCase(tag.severity())) {
                    penalty += 18.0;
                    riskNotes.add(tag.label());
                }
            }
        }

        // 负向排雷词独立于硬红线计分，解除红线后仍保留原扣分。
        List<String> excludes = profile != null && profile.getExcludeKeywords() != null
                ? profile.getExcludeKeywords() : Collections.emptyList();
        if (!excludes.isEmpty()) {
            String haystack = (safe(job.getCompanyName()) + " " + safe(job.getJobName()) + " "
                    + safe(job.getJobDescription()) + " " + safe(job.getIndustry())).toLowerCase(Locale.ROOT);
            List<String> matched = new ArrayList<>();
            for (String kw : excludes) {
                if (kw == null || kw.isBlank()) continue;
                String trimmed = kw.trim();
                boolean hit = isAsciiAlphaNum(trimmed.toLowerCase(Locale.ROOT).charAt(0))
                        ? matchesTerm(haystack, trimmed)
                        : containsPositiveTerm(haystack, trimmed);
                if (hit) {
                    matched.add(trimmed);
                }
            }
            if (!matched.isEmpty()) {
                penalty += Math.min(16.0, matched.size() * 8.0);
                riskNotes.add(0, "命中排雷词(" + String.join("/", matched.subList(0, Math.min(2, matched.size()))) + ")");
            }
        }

        return Math.min(32.0, penalty);
    }

    /**
     * 解析岗位有效学历要求：优先读结构化 degree 字段；若留空且岗位名明示「博士后 / 博士生」，自动补全为「博士」。
     */
    static String effectiveJobDegree(BossJobDataEntity job) {
        if (job == null) return "";
        String raw = safe(job.getDegree());
        if (!raw.isBlank()) return raw;
        String title = safe(job.getJobName());
        if (title.contains("博士后") || title.contains("博士生")) {
            return "博士";
        }
        return raw;
    }

    /**
     * 比较岗位学历要求与本人实际学历：返回 >0 表示岗位门槛严格高于本人学历
     */
    public static int compareJobDegreeToUserDegree(String jobDegree, String userDegree) {
        int userRank = degreeRank(userDegree);
        int jobRank = minimumJobDegreeRank(jobDegree);
        if (userRank <= 0 || jobRank <= 0) return 0;
        return jobRank - userRank;
    }

    private static final java.util.regex.Pattern DEGREE_LEVEL = java.util.regex.Pattern.compile(
            "博士(?:后|研究生)?|硕士(?:研究生)?|研究生|本科|大专|专科|高中|中专|中技");

    private static int minimumJobDegreeRank(String degree) {
        if (degree == null || degree.isBlank() || degree.contains("不限")) return 0;
        var levels = DEGREE_LEVEL.matcher(degree);
        int minimum = 0;
        while (levels.find()) {
            int rank = degreeRank(levels.group());
            if (minimum == 0 || rank < minimum) minimum = rank;
        }
        return minimum;
    }

    private static int degreeRank(String degree) {
        if (degree == null || degree.isBlank() || degree.contains("不限")) return 0;
        if (degree.contains("博士")) return 5;
        if (degree.contains("硕士") || degree.contains("研究生")) return 4;
        if (degree.contains("本科")) return 3;
        if (degree.contains("大专") || degree.contains("专科")) return 2;
        if (degree.contains("高中") || degree.contains("中专") || degree.contains("中技")) return 1;
        return 0;
    }

    // ==================== 工具方法 ====================

    private static DimensionScore scoredDimension(String key, double score, String confidence, String reason) {
        DimensionMeta meta = ScoringModels.DIMENSION_META_MAP.get(key);
        return DimensionScore.builder()
                .key(key)
                .label(meta != null ? meta.getLabel() : key)
                .axis(meta != null ? meta.getAxis() : ScoringModels.AXIS_SUBJECTIVE)
                .status(ScoringModels.STATUS_SCORED)
                .score(score)
                .confidence(confidence)
                .reason(reason)
                .build();
    }

    private static DimensionScore unknownDimension(String key, String reason) {
        DimensionMeta meta = ScoringModels.DIMENSION_META_MAP.get(key);
        return DimensionScore.builder()
                .key(key)
                .label(meta != null ? meta.getLabel() : key)
                .axis(meta != null ? meta.getAxis() : ScoringModels.AXIS_OBJECTIVE)
                .status(ScoringModels.STATUS_UNKNOWN)
                .score(null)
                .confidence("UNKNOWN")
                .reason(reason)
                .build();
    }

    private static int compareExperienceToTargetLevels(String expRaw, List<String> targetLevels) {
        if (expRaw == null || expRaw.isBlank()) return -1;
        String s = expRaw.trim();
        if (s.contains("不限") || s.contains("无需") || s.contains("无经验")) return 0;
        int expRank = JobChangeLogService.experienceRank(s);
        if (expRank < 0) return -1;
        int jobLvl = switch (expRank) {
            case 0, 1, 2 -> 1; // 应届/在校/1年以内/1-3年/1-2年以上
            case 3 -> 2;       // 3-5年/3年以上/2-4年
            case 4 -> 3;       // 5-10年/5年以上/5-7年/8年以上
            case 5 -> 4;       // 10年以上
            default -> -1;
        };
        if (jobLvl < 0) return -1;

        if (targetLevels == null || targetLevels.isEmpty()) return -1;
        int minAbs = Integer.MAX_VALUE;
        for (String level : targetLevels) {
            if (level == null || level.isBlank()) continue;
            int userLvl = switch (level.trim()) {
                case "JUNIOR" -> 1;
                case "MID" -> 2;
                case "SENIOR" -> 3;
                case "STAFF_EXPERT", "MANAGER" -> 4;
                default -> -1;
            };
            if (userLvl < 0) continue;
            minAbs = Math.min(minAbs, Math.abs(jobLvl - userLvl));
        }
        return minAbs == Integer.MAX_VALUE ? -1 : minAbs;
    }

    private static boolean containsAny(String text, Set<String> terms) {
        if (text == null || text.isBlank() || terms == null || terms.isEmpty()) return false;
        for (String term : terms) {
            if (term != null && !term.isBlank() && text.contains(term)) return true;
        }
        return false;
    }

    private static Set<String> safeSet(Set<String> s) {
        return s != null ? s : Collections.emptySet();
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    public static Map<String, DimensionScore> parseDimensions(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    public static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        String trimmed = json.trim();
        if (trimmed.startsWith("[")) {
            try {
                List<String> parsed = MAPPER.readValue(trimmed, new TypeReference<>() {});
                return parsed != null ? parsed : new ArrayList<>();
            } catch (Exception ignored) {
                // fall through to delimited fallback
            }
        }
        // 兼容旧版或非 Boss 平台以逗号/分号分隔写入的标签串（如 "双休,五险一金"）
        List<String> out = new ArrayList<>();
        for (String token : trimmed.split("[,，;；、|]+")) {
            String clean = token.trim();
            if (!clean.isEmpty()) {
                out.add(clean);
            }
        }
        return out;
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return null;
        }
    }
}
