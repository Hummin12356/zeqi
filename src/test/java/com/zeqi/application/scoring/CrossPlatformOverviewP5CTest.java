package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.BossOptionEntity;
import com.zeqi.application.entity.Job51ConfigEntity;
import com.zeqi.application.entity.Job51OptionEntity;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.scoring.controller.ScoringController;
import com.zeqi.application.scoring.dto.MarketInsightModels;
import com.zeqi.application.scoring.dto.MarketInsightModels.MarketInsightResponse;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.CrossPlatformJobRef;
import com.zeqi.application.scoring.dto.ScoringModels.EvaluationSummaryDto;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.dto.ScoringModels.RecommendationItemDto;
import com.zeqi.application.scoring.dto.ScoringModels.RecommendationPagedResult;
import com.zeqi.application.scoring.entity.UserPreferenceProfileEntity;
import com.zeqi.application.scoring.mapper.CompanyResearchCacheMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.CompanyResearchService;
import com.zeqi.application.scoring.service.GeoLocationService;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.scoring.service.OverviewService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.WebSearchService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.scheduler.BossMonitorScheduler;
import com.zeqi.worker.scheduler.Job51MonitorScheduler;
import com.zeqi.worker.scheduler.LiepinMonitorScheduler;
import com.zeqi.worker.scheduler.ZhilianMonitorScheduler;
import com.zeqi.worker.service.BossJobService;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Phase 5-C 跨平台收口与体验联动测试：
 * 1. 首页总览全 4 平台聚合（KPI、跨平台优先队列公平排位、合并运行动态、多平台风控告警与轻量状态汇总）；
 * 2. 跨平台同公司 / 同岗位关联标识提示（防重复投递、排除自匹配）；
 * 3. 公司联网背调缓存跨平台缺行业字段无歧义复用（同时严格隔离明确不同行业或不同城市）；
 * 4. 全局求职偏好一键同步全 4 平台（保留所有安全开关且绝不解除风控暂停）。
 */
class CrossPlatformOverviewP5CTest {

    @TempDir
    Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void overviewAggregatesAllFourPlatformsPriorityRunsAndRiskAlerts() {
        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .homeCity("南宁")
                .targetRoles(List.of("Java开发"))
                .coreSkills(List.of("Java", "Spring Boot"))
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(25)
                .build();
        when(profileService.getOrCreateActiveProfile()).thenReturn(profile);

        RecommendationItemDto bossA = RecommendationItemDto.builder()
                .platform("boss").id(1L).jobName("Boss A岗").companyName("甲公司")
                .hrActiveStatus("刚刚活跃").hrStatusObservedAt(LocalDateTime.now())
                .preScreen(EvaluationSummaryDto.builder().grade("A").totalScore(82.0).build())
                .build();
        RecommendationItemDto zhilianS = RecommendationItemDto.builder()
                .platform("zhilian").id(2L).jobName("智联 S岗").companyName("乙公司")
                .preScreen(EvaluationSummaryDto.builder().grade("S").totalScore(94.0).build())
                .build();
        RecommendationItemDto liepinA = RecommendationItemDto.builder()
                .platform("liepin").id(3L).jobName("猎聘 A岗").companyName("丙公司")
                .preScreen(EvaluationSummaryDto.builder().grade("A").totalScore(86.0).build())
                .build();
        RecommendationItemDto job51S = RecommendationItemDto.builder()
                .platform("job51").id(4L).jobName("51job S岗").companyName("丁公司")
                .preScreen(EvaluationSummaryDto.builder().grade("S").totalScore(91.0).build())
                .build();

        BossRecommendationService recService = mock(BossRecommendationService.class);
        when(recService.listRecommendations(any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), anyBoolean(), any(), anyInt(), anyInt()))
                .thenReturn(RecommendationPagedResult.builder().items(List.of(bossA)).total(1).build());
        when(recService.listPlatformRecommendations(eq("zhilian"), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), anyBoolean(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(RecommendationPagedResult.builder().items(List.of(zhilianS)).total(1).build());
        when(recService.listPlatformRecommendations(eq("liepin"), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), anyBoolean(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(RecommendationPagedResult.builder().items(List.of(liepinA)).total(1).build());
        when(recService.listPlatformRecommendations(eq("job51"), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), any(), any(), anyBoolean(), anyBoolean(), anyBoolean(), anyBoolean(), any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn(RecommendationPagedResult.builder().items(List.of(job51S)).total(1).build());

        PlatformJobAdapter bossAdapter = stubAdapter("boss", List.of(makeJob(1L, "b1", "甲公司", "Boss A岗", "18-22K", "未投递")));
        PlatformJobAdapter zhilianAdapter = stubAdapter("zhilian", List.of(makeJob(2L, "z1", "乙公司", "智联 S岗", "20-28K", "未投递")));
        PlatformJobAdapter liepinAdapter = stubAdapter("liepin", List.of(makeJob(3L, "l1", "丙公司", "猎聘 A岗", "18-25K", "未投递")));
        PlatformJobAdapter job51Adapter = stubAdapter("job51", List.of(makeJob(4L, "j1", "丁公司", "51job S岗", "22-30K", "未投递")));
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(bossAdapter, zhilianAdapter, liepinAdapter, job51Adapter));

        BossMonitorScheduler bossMonitor = mock(BossMonitorScheduler.class);
        ZhilianMonitorScheduler zhilianMonitor = mock(ZhilianMonitorScheduler.class);
        LiepinMonitorScheduler liepinMonitor = mock(LiepinMonitorScheduler.class);
        Job51MonitorScheduler job51Monitor = mock(Job51MonitorScheduler.class);

        BossJobService.RunHistoryItem bossRun = new BossJobService.RunHistoryItem(
                "INCREMENTAL_SCAN", "MANUAL", "SUCCESS", "2026-11-27 10:00:00", "2026-11-27 10:01:00", 60L,
                12, 3, 2, 0, "Boss 快扫完成");
        BossJobService.RunHistoryItem zhilianRun = new BossJobService.RunHistoryItem(
                "INCREMENTAL_SCAN", "SCHEDULED", "SUCCESS", "2026-11-27 11:00:00", "2026-11-27 11:02:00", 120L,
                18, 5, 3, 1, "智联定时巡检完成");

        when(bossMonitor.getStatusSnapshot()).thenReturn(Map.of(
                "isLoggedIn", true, "isRunning", false, "monitorEnabled", true,
                "todayDeliveredCount", 3, "dailyGreetLimit", 30,
                "pausedByRisk", true, "pauseReason", "Boss 出现滑块验证",
                "recentRuns", List.of(bossRun)
        ));
        when(zhilianMonitor.getStatusSnapshot()).thenReturn(Map.of(
                "isLoggedIn", true, "isRunning", false, "monitorEnabled", true,
                "todayDeliveredCount", 2, "dailyDeliverLimit", 25,
                "pausedByRisk", false,
                "recentRuns", List.of(zhilianRun)
        ));
        when(liepinMonitor.getStatusSnapshot()).thenReturn(Map.of(
                "isLoggedIn", false, "isRunning", false, "monitorEnabled", false,
                "todayDeliveredCount", 0, "dailyDeliverLimit", 20,
                "pausedByRisk", true, "pauseReason", "猎聘安全验证已暂停"
        ));
        when(job51Monitor.getStatusSnapshot()).thenReturn(Map.of(
                "isLoggedIn", true, "isRunning", true, "monitorEnabled", false,
                "todayDeliveredCount", 1, "dailyDeliverLimit", 30,
                "pausedByRisk", false, "currentProgressMessage", "正在扫描 51job 第 2 页"
        ));

        MarketInsightService insightService = mock(MarketInsightService.class);
        MarketInsightResponse sampleInsight = MarketInsightResponse.builder()
                .kpi(MarketInsightModels.OverviewKpi.builder()
                        .uniqueJobs(1).activeJobs(1).salaryMedianK(22.0).salaryValidCount(1).build())
                .build();
        when(insightService.getBossMarketInsights(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), anyInt(), anyBoolean()))
                .thenReturn(sampleInsight);
        when(insightService.getPlatformMarketInsights(anyString(), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), anyInt(), anyBoolean(), any(), any(), anyBoolean()))
                .thenReturn(sampleInsight);
        when(insightService.analyzeJobs(anyList(), any(), any(), any(), any(), any(), any(), any(), any(),
                anyBoolean(), anyInt(), anyBoolean(), any()))
                .thenReturn(MarketInsightResponse.builder()
                        .kpi(MarketInsightModels.OverviewKpi.builder()
                                .uniqueJobs(4).activeJobs(4).salaryMedianK(23.5).salaryValidCount(4).build())
                        .topGapSkills(List.of("Kubernetes"))
                        .districtStats(List.of())
                        .build());

        ConfigService configService = mock(ConfigService.class);
        when(configService.getAllConfigsAsMap()).thenReturn(Map.of(
                "API_KEY", "k", "BASE_URL", "https://example.com/v1", "MODEL", "gpt-5"
        ));

        OverviewService overviewService = new OverviewService(
                profileService, recService, insightService, null, bossMonitor, null, configService);
        overviewService.setMultiPlatformDependenciesForTesting(
                registry, zhilianMonitor, liepinMonitor, job51Monitor, null, null, null);

        Map<String, Object> summary = overviewService.getHomeOverview();
        assertEquals(Boolean.TRUE, summary.get("success"));

        // 1. 全 6 平台全部开启智能评分 & 支持快扫（5 个登录平台支持登录触发，soe 为免登录公开源）
        List<Map<String, Object>> platforms = (List<Map<String, Object>>) summary.get("platforms");
        assertEquals(6, platforms.size());
        for (Map<String, Object> pf : platforms) {
            assertEquals(Boolean.TRUE, pf.get("scoringEnabled"), "平台应已开启智能评分: " + pf.get("code"));
            assertEquals(Boolean.TRUE, pf.get("supportsQuickScan"));
            boolean expectedLoginTrigger = !"soe".equals(pf.get("code"));
            assertEquals(expectedLoginTrigger, pf.get("supportsLoginTrigger"));
        }

        // 2. 跨平台 KPI 聚合正确
        Map<String, Object> kpi = (Map<String, Object>) summary.get("funnelKpi");
        assertEquals(6, kpi.get("scoringEnabledPlatformCount"));
        assertEquals(4, kpi.get("activeTotalCount"));
        assertEquals(4, kpi.get("pendingHighGradeCount"));
        assertEquals(6, kpi.get("todayDeliveredCount")); // 3 + 2 + 0 + 1
        assertEquals(3, kpi.get("loggedInPlatformCount"));

        // 3. 跨平台优先队列：智联 94 分 S 岗不被 Boss 82 分活跃 A 岗埋没
        List<Map<String, Object>> priorityItems = (List<Map<String, Object>>) summary.get("priorityItems");
        assertEquals(4, priorityItems.size());
        assertEquals("zhilian", priorityItems.get(0).get("platform"));
        assertEquals("job51", priorityItems.get(1).get("platform"));
        assertEquals("liepin", priorityItems.get(2).get("platform"));
        assertEquals("boss", priorityItems.get(3).get("platform"));

        // 4. 合并最近运行记录按完成时间降序（智联 11:02 在 Boss 10:01 前）
        List<Map<String, Object>> recentRuns = (List<Map<String, Object>>) summary.get("recentRuns");
        assertEquals(2, recentRuns.size());
        assertEquals("zhilian", recentRuns.get(0).get("platform"));
        assertEquals("boss", recentRuns.get(1).get("platform"));

        // 5. 多平台风控暂停告警同时上浮
        List<Map<String, Object>> alerts = (List<Map<String, Object>>) summary.get("alerts");
        assertEquals(2, alerts.size());
        assertTrue(alerts.stream().anyMatch(a -> "boss".equals(a.get("platform"))));
        assertTrue(alerts.stream().anyMatch(a -> "liepin".equals(a.get("platform"))
                && "/liepin?tab=config".equals(a.get("actionHref"))));

        // 6. 轻量监控状态聚合接口准确反映 51job 正在运行
        when(bossMonitor.getStatusSnapshot(false)).thenAnswer(invocation -> bossMonitor.getStatusSnapshot());
        when(zhilianMonitor.getStatusSnapshot(false)).thenAnswer(invocation -> zhilianMonitor.getStatusSnapshot());
        when(liepinMonitor.getStatusSnapshot(false)).thenAnswer(invocation -> liepinMonitor.getStatusSnapshot());
        when(job51Monitor.getStatusSnapshot(false)).thenAnswer(invocation -> job51Monitor.getStatusSnapshot());
        Map<String, Object> monitorSummary = overviewService.getMonitorStatusSummary();
        assertEquals(Boolean.TRUE, monitorSummary.get("anyRunning"));
        Map<String, Object> monitorPlatforms = (Map<String, Object>) monitorSummary.get("platforms");
        assertEquals(6, monitorPlatforms.size());
        assertEquals(Boolean.TRUE, ((Map<String, Object>) monitorPlatforms.get("51job")).get("isRunning"));
    }

    @Test
    void crossPlatformRecommendationsAttachSameRoleAndSameCompanyMatchesWithoutSelfMatch() {
        assertTrue(BossRecommendationService.isSameRoleTitle("高级Java开发工程师", "Java高级开发工程师（南宁）"));
        assertTrue(BossRecommendationService.isSameRoleTitle("Java开发工程师", "Java研发工程师"));
        assertFalse(BossRecommendationService.isSameRoleTitle("Java后端开发工程师", "前端开发工程师"));
        assertFalse(BossRecommendationService.isSameRoleTitle("Java后端开发工程师", "Python后端开发工程师"));

        BossJobDataEntity bossRole = makeJob(10L, "b10", "星辰科技有限公司", "高级Java开发工程师", "18-24K", "未投递");
        BossJobDataEntity zhilianSameRoleDelivered = makeJob(20L, "z20", "星辰科技", "Java高级开发工程师（南宁）", "18-25K", "已投递");
        BossJobDataEntity liepinOtherRole = makeJob(30L, "l30", "星辰科技有限公司", "Web前端开发工程师", "15-20K", "未投递");
        BossJobDataEntity unrelatedCompany = makeJob(40L, "j40", "另家公司", "高级Java开发工程师", "20-25K", "未投递");

        PlatformJobAdapter bossAdapter = stubAdapter("boss", List.of(bossRole));
        PlatformJobAdapter zhilianAdapter = stubAdapter("zhilian", List.of(zhilianSameRoleDelivered));
        PlatformJobAdapter liepinAdapter = stubAdapter("liepin", List.of(liepinOtherRole));
        PlatformJobAdapter job51Adapter = stubAdapter("job51", List.of(unrelatedCompany));
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(
                List.of(bossAdapter, zhilianAdapter, liepinAdapter, job51Adapter));

        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        when(profileService.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .scoringRevision(1L).profileInputHash("h1").build());
        PreScreenScoringService preScreenService = mock(PreScreenScoringService.class);
        when(preScreenService.rescoreJobsConsistent(anyString(), any()))
                .thenReturn(new PreScreenScoringService.RescoreSummary(0, 0, 1, false));
        JobEvaluationMapper evalMapper = mock(JobEvaluationMapper.class);
        when(evalMapper.selectList(any())).thenReturn(Collections.emptyList());

        BossRecommendationService service = new BossRecommendationService(
                mock(BossService.class), profileService, preScreenService, evalMapper);
        service.setAdapterRegistry(registry);

        RecommendationPagedResult result = service.listPlatformRecommendations(
                "boss", null, null, null, null, null, null, null,
                false, null, "DEFAULT", false, false, false, false,
                "score", 1, 20, null, null, null
        );
        assertEquals(1, result.getItems().size());
        List<CrossPlatformJobRef> matches = result.getItems().get(0).getCrossPlatformMatches();
        assertEquals(2, matches.size());
        assertTrue(matches.stream().noneMatch(m -> "boss".equals(m.getPlatform())), "绝不能自匹配当前平台");

        // 同岗 + 已投递排在最前
        assertEquals("zhilian", matches.get(0).getPlatform());
        assertTrue(matches.get(0).isSameRole());
        assertEquals("已投递", matches.get(0).getDeliveryStatus());

        // 同社其他岗排在次位
        assertEquals("liepin", matches.get(1).getPlatform());
        assertFalse(matches.get(1).isSameRole());

        // 单条详情查询同样附带跨平台关联
        RecommendationItemDto single = service.getRecommendationById("boss", 10L);
        assertNotNull(single);
        assertEquals(2, single.getCrossPlatformMatches().size());
        assertEquals("zhilian", single.getCrossPlatformMatches().get(0).getPlatform());
    }

    @Test
    void companyResearchCacheSharesAcrossPlatformsWhenIndustryMissingButIsolatesDifferentIndustriesAndCities() throws Exception {
        Path dbFile = tempDir.resolve("p5c_company_cache.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile.toAbsolutePath());

        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.addMapper(CompanyResearchCacheMapper.class);
        cfg.addMapper(JobEvaluationMapper.class);
        Environment env = new Environment("test", new SpringManagedTransactionFactory(), ds);
        cfg.setEnvironment(env);
        SqlSessionTemplate sqlSession = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));

        CompanyResearchCacheMapper cacheMapper = sqlSession.getMapper(CompanyResearchCacheMapper.class);
        JobEvaluationMapper evalMapper = sqlSession.getMapper(JobEvaluationMapper.class);
        ConfigService configService = mock(ConfigService.class);
        when(configService.getConfigValue(WebSearchService.CONFIG_KEY_PROVIDER)).thenReturn(WebSearchService.PROVIDER_BOCHA);
        when(configService.getConfigValue(WebSearchService.CONFIG_KEY_API_KEY)).thenReturn("fixture-key");
        WebSearchService webSearch = new WebSearchService(configService);
        AtomicInteger searchCalls = new AtomicInteger();
        webSearch.setTransportForTesting((provider, key, query, max) -> {
            searchCalls.incrementAndGet();
            return List.of(new WebSearchService.SearchHit(
                    "星海科技公开资料", "https://example.com/xinghai-" + searchCalls.get(),
                    "星海科技主营企业级云软件服务", "2026-06-01", "示例财经", query));
        });

        CompanyResearchService researchService = new CompanyResearchService(cacheMapper, evalMapper, webSearch);
        ReflectionTestUtils.setField(researchService, "transactionManager", new DataSourceTransactionManager(ds));

        // 1. Boss 首次对「星海科技（互联网 / 南宁）」发起联网背调
        CompanyResearchService.CompanyResearchContext bossCtx =
                researchService.getOrResearchCompany("星海科技", "互联网", "南宁·青秀区", false);
        assertFalse(bossCtx.fromCache());
        int callsAfterBoss = searchCalls.get();
        assertTrue(callsAfterBoss > 0);

        // 2. 智联 / 51job 同公司（简称或带「有限公司」全称）同城但缺少行业字段：零额外联网搜索，直接复用缓存
        CompanyResearchService.CompanyResearchContext zhilianCtx =
                researchService.getOrResearchCompany("星海科技", "", "南宁市·高新区", false);
        assertTrue(zhilianCtx.fromCache(), "跨平台缺行业字段时应复用同城同公司背调缓存");
        CompanyResearchService.CompanyResearchContext job51FullNameCtx =
                researchService.getOrResearchCompany("星海科技有限公司", "", "南宁", false);
        assertTrue(job51FullNameCtx.fromCache(), "跨平台「简称 <-> 有限公司全称」缺行业时应复用同城缓存");
        assertEquals(callsAfterBoss, searchCalls.get(), "跨平台命中缓存不应再次触发联网检索");

        researchService.saveUserNotes("星海科技有限公司", "", "南宁", "仅限全称岗位的备注");
        var job51WithNotes = researchService.getOrResearchCompany("星海科技有限公司", "", "南宁", false);
        assertTrue(job51WithNotes.fromCache());
        assertEquals(job51FullNameCtx.effectiveCacheKey(), job51WithNotes.effectiveCacheKey());
        assertEquals("仅限全称岗位的备注", job51WithNotes.userNotes());
        assertEquals(callsAfterBoss, searchCalls.get());

        // 3. 括号内容不同的公司必须严格隔离，且另一公司的人工备注绝不能进入缓存命中或模型请求；清空精确备注后不得回读他司备注
        researchService.saveUserNotes("星海科技", "互联网", "南宁", "Boss 侧星海科技内部备注");
        CompanyResearchService.CompanyResearchContext zhilianWithoutExactNotes =
                researchService.getOrResearchCompany("星海科技", "", "南宁", false);
        assertTrue(zhilianWithoutExactNotes.fromCache());
        assertEquals("", zhilianWithoutExactNotes.userNotes(), "跨平台共享公开证据时绝不能带入另一主体键的人工备注");
        assertNull(zhilianWithoutExactNotes.snapshot().getUserNotes());
        assertNotEquals(zhilianWithoutExactNotes.researchKey(), zhilianWithoutExactNotes.effectiveCacheKey());
        assertEquals(zhilianWithoutExactNotes.effectiveCacheKey(), zhilianWithoutExactNotes.snapshot().getSourceResearchKey());

        // 括号内名称不同的两家公司（同城同行业）绝不共享缓存或备注
        researchService.getOrResearchCompany("华智科技（北京）有限公司", "软件", "北京", false);
        researchService.saveUserNotes("华智科技（北京）有限公司", "软件", "北京", "仅限北京子公司备注");
        int callsBeforeShanghaiBranch = searchCalls.get();
        CompanyResearchService.CompanyResearchContext otherParenCompany =
                researchService.getOrResearchCompany("华智科技（上海）有限公司", "软件", "北京", false);
        assertFalse(otherParenCompany.fromCache(), "名称仅在括号内不同的公司不得共享背调缓存");
        assertTrue(searchCalls.get() > callsBeforeShanghaiBranch);
        assertEquals("", otherParenCompany.userNotes(), "另一括号公司的备注绝不能泄漏");

        var group = researchService.getOrResearchCompany("海峰集团有限公司", "软件", "北京", false);
        assertTrue(group.webSearchEnabled());
        int callsAfterGroup = searchCalls.get();
        var company = researchService.getOrResearchCompany("海峰有限公司", "", "北京", false);
        assertFalse(company.fromCache());
        assertTrue(searchCalls.get() > callsAfterGroup);

        // 4. 明确不同行业（服装）严格隔离，避免同名异业误复用
        CompanyResearchService.CompanyResearchContext otherIndustry =
                researchService.getOrResearchCompany("星海科技", "服装", "南宁", false);
        assertFalse(otherIndustry.fromCache(), "双方明确不同行业时必须严格隔离");
        assertTrue(searchCalls.get() > callsAfterBoss);

        // 5. 明确不同城市（北京）严格隔离
        int callsBeforeBeijing = searchCalls.get();
        CompanyResearchService.CompanyResearchContext otherCity =
                researchService.getOrResearchCompany("星海科技", "", "北京", false);
        assertFalse(otherCity.fromCache(), "明确不同城市时必须严格隔离");
        assertTrue(searchCalls.get() > callsBeforeBeijing);
    }

    @Test
    @SuppressWarnings("unchecked")
    void applyProfileToAllPlatformsSyncsFourPlatformsAndPreservesSafetySwitchesAndRiskPause() {
        UserPreferenceProfileMapper profileMapper = mock(UserPreferenceProfileMapper.class);
        UserPreferenceProfileEntity stored = new UserPreferenceProfileEntity();
        stored.setId(1L);
        stored.setIsActive(1);
        stored.setTargetRolesJson("[\"Java开发\",\"AI应用开发\"]");
        stored.setHomeCity("南宁市");
        stored.setExpectedSalaryMinK(15);
        stored.setExpectedSalaryMaxK(25);
        stored.setPreferredExperiencesJson("[\"3-5年\"]");
        stored.setJobType("全职");
        stored.setFilterDeadHr(1);
        when(profileMapper.selectOne(any())).thenReturn(stored);

        BossService bossService = mock(BossService.class);
        BossOptionEntity bossCity = new BossOptionEntity();
        bossCity.setType("city");
        bossCity.setName("南宁");
        bossCity.setCode("101300100");
        when(bossService.normalizeCityToName("南宁市")).thenReturn("南宁");
        when(bossService.findOptionByTypeAndName("city", "南宁")).thenReturn(bossCity);
        when(bossService.getOptionsByType("salary")).thenReturn(List.of(makeBossOpt("salary", "15-25K", "405")));
        when(bossService.toBracketListString(anyList())).thenAnswer(inv -> inv.getArgument(0).toString());
        BossConfigEntity savedBoss = new BossConfigEntity();
        savedBoss.setCityCode("南宁");
        when(bossService.saveOrUpdateFirstSelective(any(BossConfigEntity.class))).thenReturn(savedBoss);

        ZhilianService zhilianService = mock(ZhilianService.class);
        when(zhilianService.getCodeByTypeAndName("city", "南宁市")).thenReturn(null);
        when(zhilianService.getCodeByTypeAndName("city", "南宁")).thenReturn("779");
        when(zhilianService.saveOrUpdateFirstSelective(any(ZhilianConfigEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        LiepinService liepinService = mock(LiepinService.class);
        when(liepinService.getCodeByTypeAndName("city", "南宁市")).thenReturn(null);
        when(liepinService.getCodeByTypeAndName("city", "南宁")).thenReturn("140020");
        when(liepinService.saveOrUpdateFirstSelective(any(LiepinConfigEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        Job51Service job51Service = mock(Job51Service.class);
        Job51OptionEntity j51City = new Job51OptionEntity();
        j51City.setType("jobArea");
        j51City.setName("南宁");
        j51City.setCode("140200");
        Job51OptionEntity j51Salary = new Job51OptionEntity();
        j51Salary.setType("salary");
        j51Salary.setName("1.5-2.5万");
        j51Salary.setCode("08");
        when(job51Service.getOptionsByType("jobArea")).thenReturn(List.of(j51City));
        when(job51Service.getOptionsByType("salary")).thenReturn(List.of(j51Salary));
        when(job51Service.saveOrUpdateFirstSelective(any(Job51ConfigEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, bossService);
        profileService.setMultiPlatformServicesForTesting(zhilianService, liepinService, job51Service);

        BossMonitorScheduler bossScheduler = mock(BossMonitorScheduler.class);
        ZhilianMonitorScheduler zhilianScheduler = mock(ZhilianMonitorScheduler.class);
        LiepinMonitorScheduler liepinScheduler = mock(LiepinMonitorScheduler.class);
        Job51MonitorScheduler job51Scheduler = mock(Job51MonitorScheduler.class);

        ScoringController controller = new ScoringController(
                profileService, null, null, null, null, null, bossService, bossScheduler,
                null, null, null, null, null, null, null
        );
        ReflectionTestUtils.setField(controller, "zhilianMonitorScheduler", zhilianScheduler);
        ReflectionTestUtils.setField(controller, "liepinMonitorScheduler", liepinScheduler);
        ReflectionTestUtils.setField(controller, "job51MonitorScheduler", job51Scheduler);

        ResponseEntity<Map<String, Object>> resp = controller.applyProfileToAllPlatforms();
        assertEquals(200, resp.getStatusCode().value());
        Map<String, Object> body = resp.getBody();
        assertNotNull(body);
        assertEquals(Boolean.TRUE, body.get("success"));
        assertEquals(4, body.get("syncedCount"));
        assertTrue(((List<?>) body.get("warnings")).isEmpty());

        // 校验 4 个平台分别写入了正确格式且均未触碰自动投递与监控开关
        ArgumentCaptor<BossConfigEntity> bossCap = ArgumentCaptor.forClass(BossConfigEntity.class);
        verify(bossService).saveOrUpdateFirstSelective(bossCap.capture());
        assertEquals("南宁", bossCap.getValue().getCityCode());
        assertNull(bossCap.getValue().getAutoGreet());
        assertNull(bossCap.getValue().getMonitorEnabled());

        ArgumentCaptor<ZhilianConfigEntity> zlCap = ArgumentCaptor.forClass(ZhilianConfigEntity.class);
        verify(zhilianService).saveOrUpdateFirstSelective(zlCap.capture());
        assertEquals("779", zlCap.getValue().getCityCode());
        assertEquals("15000,25000", zlCap.getValue().getSalary());
        assertNull(zlCap.getValue().getAutoDeliver());
        assertNull(zlCap.getValue().getMonitorEnabled());

        ArgumentCaptor<LiepinConfigEntity> lpCap = ArgumentCaptor.forClass(LiepinConfigEntity.class);
        verify(liepinService).saveOrUpdateFirstSelective(lpCap.capture());
        assertEquals("南宁", lpCap.getValue().getCity());
        assertEquals("15$25", lpCap.getValue().getSalaryCode());
        assertNull(lpCap.getValue().getAutoDeliver());
        assertNull(lpCap.getValue().getMonitorEnabled());

        ArgumentCaptor<Job51ConfigEntity> j51Cap = ArgumentCaptor.forClass(Job51ConfigEntity.class);
        verify(job51Service).saveOrUpdateFirstSelective(j51Cap.capture());
        assertEquals("[\"Java开发\",\"AI应用开发\"]", j51Cap.getValue().getKeywords());
        assertEquals("[\"南宁\"]", j51Cap.getValue().getJobArea());
        assertEquals("[\"1.5-2.5万\"]", j51Cap.getValue().getSalary());
        assertNull(j51Cap.getValue().getAutoDeliver());
        assertNull(j51Cap.getValue().getMonitorEnabled());

        // 绝不解除任何平台的风控暂停：必须全部调用 onConfigUpdated(false)
        verify(bossScheduler).onConfigUpdated(false);
        verify(zhilianScheduler).onConfigUpdated(false);
        verify(liepinScheduler).onConfigUpdated(false);
        verify(job51Scheduler).onConfigUpdated(false);
        verify(bossScheduler, never()).onConfigUpdated(true);
        verify(zhilianScheduler, never()).onConfigUpdated(true);
        verify(liepinScheduler, never()).onConfigUpdated(true);
        verify(job51Scheduler, never()).onConfigUpdated(true);
    }

    @Test
    void onConfigUpdatedFalsePreservesPausedByRiskEvenWhenMonitorDisabled() {
        ConfigService configService = mock(ConfigService.class);
        com.zeqi.worker.job51.Job51Config cfg = new com.zeqi.worker.job51.Job51Config();
        cfg.setMonitorEnabled(false);
        when(configService.getJob51Config()).thenReturn(cfg);

        Job51MonitorScheduler scheduler = new Job51MonitorScheduler(
                configService,
                mock(Job51Service.class),
                mock(com.zeqi.worker.service.Job51JobService.class),
                mock(com.zeqi.worker.manager.PlaywrightManager.class),
                mock(com.zeqi.worker.scheduler.PlatformMonitorCoordinator.class)
        );
        ReflectionTestUtils.setField(scheduler, "pausedByRisk", true);
        ReflectionTestUtils.setField(scheduler, "pauseReason", "手动快扫触发 51job 验证暂停");

        // 一键同步调用 onConfigUpdated(false) 时，即使定时监控为关闭状态，也必须保留已有风控暂停标记和原因
        scheduler.onConfigUpdated(false);
        assertEquals(Boolean.TRUE, scheduler.getStatusSnapshot().get("pausedByRisk"));
        assertEquals("手动快扫触发 51job 验证暂停", scheduler.getStatusSnapshot().get("pauseReason"));

        // 显式允许重置风控态时才清除
        scheduler.onConfigUpdated(true);
        assertEquals(Boolean.FALSE, scheduler.getStatusSnapshot().get("pausedByRisk"));
        assertNull(scheduler.getStatusSnapshot().get("pauseReason"));
    }

    @Test
    void sharedReportTracksSourceVersionAndExactCacheIndependently() {
        Path dbFile = tempDir.resolve("p5c_stage1_shared_cache.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile.toAbsolutePath());
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.addMapper(CompanyResearchCacheMapper.class);
        cfg.addMapper(JobEvaluationMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        SqlSessionTemplate sqlSession = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));

        CompanyResearchCacheMapper cacheMapper = sqlSession.getMapper(CompanyResearchCacheMapper.class);
        JobEvaluationMapper evalMapper = sqlSession.getMapper(JobEvaluationMapper.class);

        ConfigService configService = mock(ConfigService.class);
        when(configService.getConfigValue(WebSearchService.CONFIG_KEY_PROVIDER)).thenReturn(WebSearchService.PROVIDER_BOCHA);
        when(configService.getConfigValue(WebSearchService.CONFIG_KEY_API_KEY)).thenReturn("fixture-key");
        when(configService.getConfigValue("BASE_URL")).thenReturn("https://example.com/v1");
        when(configService.getConfigValue("API_KEY")).thenReturn("fixture-ai-key");
        when(configService.getConfigValue("MODEL")).thenReturn("gpt-5");

        WebSearchService webSearch = new WebSearchService(configService);
        AtomicInteger searchCounter = new AtomicInteger();
        webSearch.setTransportForTesting((provider, key, query, max) -> List.of(new WebSearchService.SearchHit(
                "星云软件公开资料", "https://example.com/xingyun-" + searchCounter.incrementAndGet(),
                "星云软件提供企业软件服务", "2026-06-01", "示例财经", query)));

        CompanyResearchService researchService = new CompanyResearchService(cacheMapper, evalMapper, webSearch);
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);
        ReflectionTestUtils.setField(researchService, "transactionManager", txManager);

        // 1. Boss 侧先缓存「星云软件（软件 / 南宁）」并写入仅属 Boss 侧精确主体的人工备注
        researchService.getOrResearchCompany("星云软件", "软件", "南宁", false);
        researchService.saveUserNotes("星云软件", "软件", "南宁", "机密备注_仅限软件行业精确主体");

        // 2. 智联岗位行业为空（「星云软件 / "" / 南宁」），命中共享公开缓存后 Stage 1 必须成功且不带入上述备注
        BossJobDataEntity zhilianJob = makeJob(501L, "z501", "星云软件", "Java研发工程师", "18-25K", "未投递");
        zhilianJob.setLocation("南宁·青秀区");
        zhilianJob.setIndustry("");
        zhilianJob.setJobDescription("负责 Java Spring Boot 后端服务研发");

        PlatformJobAdapter zhilianAdapter = stubAdapter("zhilian", List.of(zhilianJob));
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(zhilianAdapter));

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .id(1L).scoringRevision(1L).profileInputHash("h1")
                .homeCity("南宁").targetRoles(List.of("Java研发")).coreSkills(List.of("Java", "Spring Boot"))
                .expectedSalaryMinK(15).expectedSalaryMaxK(25)
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();
        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        when(profileService.getOrCreateActiveProfile()).thenReturn(profile);

        com.zeqi.application.scoring.service.AiDeepAnalysisService aiDeepService =
                new com.zeqi.application.scoring.service.AiDeepAnalysisService(
                        null, configService, mock(BossService.class), profileService, evalMapper, researchService, webSearch);
        ReflectionTestUtils.setField(aiDeepService, "transactionManager", txManager);
        ReflectionTestUtils.setField(aiDeepService, "adapterRegistry", registry);

        java.util.concurrent.atomic.AtomicReference<String> capturedUserPrompt = new java.util.concurrent.atomic.AtomicReference<>();
        String validStageOneJson = """
                {
                  "actionVerdict": "GO",
                  "jobArchetype": "自研后端岗",
                  "executiveVerdict": "匹配度较高",
                  "dimensions": {
                    "role_skill_fit": {"status": "SCORED", "score": 88, "confidence": "HIGH", "reason": "技能吻合"},
                    "salary_fit": {"status": "SCORED", "score": 84, "confidence": "HIGH", "reason": "薪资达标"},
                    "company_stability": {"status": "SCORED", "score": 80, "confidence": "MEDIUM", "reason": "公开信息正常"}
                  },
                  "pros": ["技术栈匹配"],
                  "cons": ["需核实加班情况"],
                  "tailoredGreeting": "您好，对贵司 Java 研发岗位很感兴趣。"
                }
                """;
        aiDeepService.setLlmCallerForTesting((sys, usr, json, timeout) -> {
            capturedUserPrompt.set(usr);
            return new com.zeqi.application.service.AiService.AiChatResult(
                    validStageOneJson, "gpt-5", "chat", 10, 20, 30, 100L);
        });

        var savedEval = aiDeepService.analyzeJob("zhilian", zhilianJob, null, null);
        assertNotNull(savedEval);
        assertEquals(0, savedEval.getStaleFlag());
        assertNotNull(capturedUserPrompt.get());
        assertFalse(capturedUserPrompt.get().contains("机密备注_仅限软件行业精确主体"),
                "共享缓存精确主体的个人备注绝不能带入另一主体的 Stage 1 模型请求");

        var reportBeforeRefresh = aiDeepService.getAiReportForJob("zhilian", 501L, null);
        assertTrue(reportBeforeRefresh.isEvaluated());
        assertFalse(reportBeforeRefresh.isCompanyCacheStale());
        assertNull(reportBeforeRefresh.getCompanyUserNotes());

        // 3. 刷新来源共享缓存（「星云软件 / 软件 / 南宁」v1 -> v2）后，智联依赖报告必须自动标为过期
        var refreshed = researchService.refreshCompanyResearch("星云软件", "软件", "南宁");
        assertEquals(2, refreshed.context().cacheVersion());
        assertEquals(1, refreshed.staleReportsMarked(), "刷新共享来源缓存时必须标记跨平台依赖报告为待重评");

        var reportAfterRefresh = aiDeepService.getAiReportForJob("zhilian", 501L, null);
        assertTrue(reportAfterRefresh.isCompanyCacheStale(), "来源共享缓存版本升级后，报告应识别 companyCacheStale=true");

        var sharedEvaluation = aiDeepService.analyzeJob("zhilian", zhilianJob, null, null);
        assertEquals(2, sharedEvaluation.getCompanyCacheVersion());
        assertFalse(aiDeepService.getAiReportForJob("zhilian", 501L, null).isCompanyCacheStale());

        // 新的精确 v1 优先于借用的 v2，读取与后续生成也要独立核对。
        var exactRefresh = researchService.refreshCompanyResearch("星云软件", "", "南宁");
        assertEquals(1, exactRefresh.context().cacheVersion());
        assertEquals(1, exactRefresh.staleReportsMarked());
        var stored = evalMapper.selectById(sharedEvaluation.getId());
        assertEquals(1, stored.getStaleFlag());
        stored.setStaleFlag(0);
        evalMapper.updateById(stored);
        var replaced = aiDeepService.getAiReportForJob("zhilian", 501L, null);
        assertTrue(replaced.isCompanyCacheStale());
        assertNull(replaced.getLatestCompanyCacheVersion());
        capturedUserPrompt.set(null);
        assertThrows(IllegalStateException.class, () -> aiDeepService.generateInterviewPrepForJob("zhilian", 501L, true));
        assertThrows(IllegalStateException.class, () -> aiDeepService.generateResumeTailorForJob("zhilian", 501L, true));
        assertNull(capturedUserPrompt.get());

        // 过期的精确 v7 不影响当前共享 v2 的读取或保存。
        var expiredExact = researchService.findCachedEntity(exactRefresh.context().researchKey());
        expiredExact.setCacheVersion(7);
        expiredExact.setExpiresAt(LocalDateTime.now().minusDays(1));
        cacheMapper.updateById(expiredExact);
        var regenerated = aiDeepService.analyzeJob("zhilian", zhilianJob, null, null);
        assertEquals(2, regenerated.getCompanyCacheVersion());
        assertFalse(aiDeepService.getAiReportForJob("zhilian", 501L, null).isCompanyCacheStale());
    }

    @Test
    void zhilianDistanceSortFiltersBeforeOrderingAllPagesAndUsesOnlyPreciseWorkplaces() {
        LocalDateTime now = LocalDateTime.now();
        BossJobDataEntity farther = distanceJob(71L, "较远现场岗", "南宁·青秀区", 108.34);
        farther.setCreatedAt(now);
        BossJobDataEntity nearbyCached = distanceJob(72L, "较近缓存岗", "南宁·青秀区", null);
        nearbyCached.setCreatedAt(now.minusDays(2));
        nearbyCached.setCompanyAddress("南宁青秀区测试路1号");
        BossJobDataEntity excluded = distanceJob(73L, "其他城市岗", "柳州·城中区", 108.30);
        BossJobDataEntity district = distanceJob(74L, "区级估算岗", "南宁·青秀区", null);
        BossJobDataEntity city = distanceJob(75L, "市级估算岗", "南宁", null);
        BossJobDataEntity remote = distanceJob(76L, "全远程岗", "南宁·青秀区", 108.301);
        remote.setJobDescription("本岗位为全远程办公");
        BossJobDataEntity hybrid = distanceJob(77L, "混合办公岗", "南宁·青秀区", 108.312);
        hybrid.setJobDescription("支持混合办公，也可选择全远程工作");
        BossJobDataEntity remoteInterview = distanceJob(78L, "远程面试岗", "南宁·青秀区", 108.316);
        remoteInterview.setJobDescription("全远程面试，工作地点在南宁市");

        var adapter = stubAdapter("zhilian", List.of(farther, nearbyCached, excluded, district, city, remote, hybrid, remoteInterview));
        var profileService = mock(PreferenceProfileService.class);
        when(profileService.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .scoringRevision(1L).profileInputHash("h1").build());
        var preScreenService = mock(PreScreenScoringService.class);
        when(preScreenService.rescoreJobsConsistent(anyString(), any()))
                .thenReturn(new PreScreenScoringService.RescoreSummary(0, 0, 1, false));
        var service = new BossRecommendationService(mock(BossService.class), profileService, preScreenService,
                mock(JobEvaluationMapper.class));
        service.setAdapterRegistry(new PlatformJobAdapterRegistry(List.of(adapter)));

        var geoService = spy(new GeoLocationService(null, null, null));
        String queryKey = GeoLocationService.buildQueryKey("南宁", nearbyCached.getCompanyAddress());
        var cached = new GeoLocationService.GeoCacheRecord(queryKey, "南宁", 108.302, 22.81,
                nearbyCached.getCompanyAddress(), "青秀区", null, GeoLocationService.SOURCE_AMAP_GEOCODE, "OK");
        doReturn(Map.of(queryKey, cached)).when(geoService).loadAllCache();
        ReflectionTestUtils.setField(service, "geoLocationService", geoService);

        var invalidOrigin = distancePage(service, null, 1, 1, new GeoLocationService.GeoPoint(Double.NaN, 22.81));
        assertEquals("score", invalidOrigin.getSortBy());
        assertEquals(71L, invalidOrigin.getItems().getFirst().getId());
        assertNull(invalidOrigin.getHasDistanceResults());
        verifyNoInteractions(geoService);

        var origin = new GeoLocationService.GeoPoint(108.30, 22.81);
        var page1 = distancePage(service, null, 1, 2, origin);
        assertEquals("distance", page1.getSortBy());
        assertEquals(7, page1.getTotal());
        assertEquals(List.of(72L, 77L), page1.getItems().stream().map(RecommendationItemDto::getId).toList());
        assertEquals(0.205, page1.getItems().getFirst().getDistanceKm(), 0.002);
        verify(geoService).loadAllCache();
        verify(geoService, never()).resolveForJob(argThat(job -> excluded.getId().equals(job.getId())), anyMap());

        var page2 = distancePage(service, null, 2, 2, origin);
        assertEquals(List.of(78L, 71L), page2.getItems().stream().map(RecommendationItemDto::getId).toList());
        var page3 = distancePage(service, null, 3, 2, origin);
        assertTrue(page3.getHasDistanceResults());
        assertEquals(List.of(74L, 75L), page3.getItems().stream().map(RecommendationItemDto::getId).toList());
        assertTrue(page3.getItems().stream().allMatch(it -> it.getDistanceKm() == null && !Boolean.TRUE.equals(it.getDistanceNotApplicable())));
        var lastPage = distancePage(service, null, 4, 2, origin);
        assertEquals(76L, lastPage.getItems().getFirst().getId());
        assertTrue(lastPage.getItems().getFirst().getDistanceNotApplicable());
        assertNull(lastPage.getItems().getFirst().getDistanceKm());

        var onlyEstimates = distancePage(service, "估算岗", 1, 2, origin);
        assertEquals(2, onlyEstimates.getTotal());
        assertFalse(onlyEstimates.getHasDistanceResults());
    }

    @Test
    void distanceSortWithoutQueryOriginUsesBackendFallbackAndControllerCrud() {
        BossJobDataEntity nearQingxiu = distanceJob(81L, "青秀区近岗", "南宁·青秀区", 108.392);
        nearQingxiu.setLatitude(22.815);
        BossJobDataEntity nearXixiangtang = distanceJob(82L, "西乡塘近岗", "南宁·西乡塘区", 108.307);
        nearXixiangtang.setLatitude(22.833);

        var adapter = stubAdapter("boss", List.of(nearQingxiu, nearXixiangtang));
        var profileService = mock(PreferenceProfileService.class);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .scoringRevision(1L)
                .profileInputHash("h1")
                .homeCity("南宁")
                .preferredDistricts(List.of("青秀区"))
                .build();
        when(profileService.getOrCreateActiveProfile()).thenReturn(profile);

        var preScreenService = mock(PreScreenScoringService.class);
        when(preScreenService.rescoreJobsConsistent(anyString(), any(), anyLong()))
                .thenReturn(new PreScreenScoringService.RescoreSummary(0, 0, 1, false));
        var service = new BossRecommendationService(mock(BossService.class), profileService, preScreenService,
                mock(JobEvaluationMapper.class));
        service.setAdapterRegistry(new PlatformJobAdapterRegistry(List.of(adapter)));

        java.util.concurrent.atomic.AtomicReference<String> storedOrigins = new java.util.concurrent.atomic.AtomicReference<>();
        ConfigService configService = mock(ConfigService.class);
        when(configService.getConfigValue(GeoLocationService.CONFIG_KEY_COMMUTE_ORIGINS))
                .thenAnswer(inv -> storedOrigins.get());
        when(configService.updateConfig(eq(GeoLocationService.CONFIG_KEY_COMMUTE_ORIGINS), anyString()))
                .thenAnswer(inv -> {
                    storedOrigins.set(inv.getArgument(1));
                    return true;
                });
        GeoLocationService geoService = new GeoLocationService(null, configService, null);
        ReflectionTestUtils.setField(service, "geoLocationService", geoService);

        ScoringController controller = new ScoringController(
                profileService, preScreenService, service, null, geoService, null,
                mock(BossService.class), null, null, null, null, null, null, null, null
        );

        // 1. 未手动设点时，不传 originLng/originLat 也可静默按「求职意向」意向区（青秀区）排序
        RecommendationPagedResult fallbackPage = controller.listPlatformRecommendations(
                "boss", null, null, null, null, null, null, null, null, null, false,
                null, "DEFAULT", false, false, false, false, null, "distance",
                1, 10, false, null, null, null, null, null, false, null, null
        );
        assertEquals("distance", fallbackPage.getSortBy());
        assertTrue(Boolean.TRUE.equals(fallbackPage.getHasDistanceResults()));
        assertNotNull(fallbackPage.getDistanceOrigin());
        assertEquals(GeoLocationService.ORIGIN_SOURCE_PREFERRED_DISTRICT, fallbackPage.getDistanceOrigin().getSource());
        assertTrue(fallbackPage.getDistanceOrigin().isEstimated());
        assertEquals(List.of(81L, 82L), fallbackPage.getItems().stream().map(RecommendationItemDto::getId).toList());

        // 2. 通过统一接口保存西乡塘区常驻点后，列表排序自动翻转且透出用户起点摘要
        ResponseEntity<Map<String, Object>> putResp = controller.saveCommuteOrigin(Map.of(
                "city", "南宁",
                "lng", 108.3065,
                "lat", 22.8328,
                "label", "西乡塘地铁站",
                "query", "西乡塘地铁站",
                "precision", GeoLocationService.PRECISION_EXACT,
                "source", GeoLocationService.ORIGIN_SOURCE_USER_MANUAL
        ));
        assertEquals(200, putResp.getStatusCode().value());
        assertEquals(Boolean.TRUE, putResp.getBody().get("success"));

        var legacyResp = controller.saveCommuteOrigin(Map.of(
                "city", "南宁", "lng", 108.39, "lat", 22.81,
                "label", "旧版地图点", "onlyIfAbsent", true
        ));
        assertEquals(Boolean.TRUE, legacyResp.getBody().get("success"));
        assertEquals("西乡塘地铁站", geoService.loadCommuteOriginStore().byCity().get("南宁").label());

        RecommendationPagedResult manualPage = controller.listPlatformRecommendations(
                "boss", null, null, null, null, null, null, null, null, null, false,
                null, "DEFAULT", false, false, false, false, null, "distance",
                1, 10, false, null, null, null, null, null, false, null, null
        );
        assertEquals("distance", manualPage.getSortBy());
        assertNotNull(manualPage.getDistanceOrigin());
        assertEquals("西乡塘地铁站", manualPage.getDistanceOrigin().getLabel());
        assertEquals(GeoLocationService.ORIGIN_SOURCE_USER_MANUAL, manualPage.getDistanceOrigin().getSource());
        assertFalse(manualPage.getDistanceOrigin().isEstimated());
        assertEquals(List.of(82L, 81L), manualPage.getItems().stream().map(RecommendationItemDto::getId).toList());

        // 3. exportAll=true 时即使带前后空格的 " distance " 也不触发距离排序（防止导出依赖或泄漏个人常驻点）
        RecommendationPagedResult exported = controller.listPlatformRecommendations(
                "boss", null, null, null, null, null, null, null, null, null, false,
                null, "DEFAULT", false, false, false, false, null, " distance ",
                1, 10, true, null, null, null, null, null, false, null, null
        );
        assertEquals("score", exported.getSortBy());
        assertNull(exported.getDistanceOrigin());
        assertNull(exported.getHasDistanceResults());

        // 4. DELETE 接口清除后自动恢复 Level 3 意向区降级
        ResponseEntity<Map<String, Object>> delResp = controller.deleteCommuteOrigin("南宁", null);
        assertEquals(200, delResp.getStatusCode().value());
        assertEquals(Boolean.TRUE, delResp.getBody().get("success"));

        ResponseEntity<Map<String, Object>> getResp = controller.getCommuteOrigin("南宁", null, null);
        assertEquals(200, getResp.getStatusCode().value());
        var effectiveAfterDel = (GeoLocationService.EffectiveCommuteOrigin) getResp.getBody().get("effectiveOrigin");
        assertNotNull(effectiveAfterDel);
        assertEquals(GeoLocationService.ORIGIN_SOURCE_PREFERRED_DISTRICT, effectiveAfterDel.source());

        // 5. GET 传入草稿意向商圈列表时跳过无法识别的自定义商圈，返回实际生效的意向区（与排序一致）
        ResponseEntity<Map<String, Object>> draftPreviewResp = controller.getCommuteOrigin("南宁", null, "自定义未知商圈,青秀区");
        assertEquals(200, draftPreviewResp.getStatusCode().value());
        var draftEffective = (GeoLocationService.EffectiveCommuteOrigin) draftPreviewResp.getBody().get("effectiveOrigin");
        assertNotNull(draftEffective);
        assertEquals(GeoLocationService.ORIGIN_SOURCE_PREFERRED_DISTRICT, draftEffective.source());
        assertEquals("青秀区", draftEffective.label());

        when(configService.getConfigValue(GeoLocationService.CONFIG_KEY_COMMUTE_ORIGINS))
                .thenThrow(new IllegalStateException("测试数据库读取失败"));
        var unavailable = controller.getCommuteOrigin("南宁", null, null);
        assertEquals(503, unavailable.getStatusCode().value());
        assertEquals(Boolean.FALSE, unavailable.getBody().get("success"));
    }

    private static BossJobDataEntity distanceJob(long id, String title, String location, Double lng) {
        BossJobDataEntity job = makeJob(id, "z" + id, "测试公司", title, "10-15K", "未投递");
        job.setLocation(location);
        if (lng != null) {
            job.setLongitude(lng);
            job.setLatitude(22.81);
        }
        return job;
    }

    private static RecommendationPagedResult distancePage(BossRecommendationService service, String keyword, int page,
                                                            int size, GeoLocationService.GeoPoint origin) {
        return service.listPlatformRecommendations("zhilian", null, "南宁", null, null, null, null, keyword,
                false, null, "DEFAULT", false, false, false, false, "distance", page, size, null, null, null, null, null,
                null, null, null, false, origin);
    }

    private static PlatformJobAdapter stubAdapter(String platform, List<BossJobDataEntity> jobs) {
        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        List<CanonicalJob> canonicals = jobs.stream().map(e -> {
            CanonicalJob c = CanonicalJob.fromBossEntity(e);
            c.setPlatform(platform);
            return c;
        }).toList();
        when(adapter.platform()).thenReturn(platform);
        when(adapter.capabilities()).thenReturn(PlatformCapabilities.builder()
                .platform(platform).displayName(ScoringModels.platformLabel(platform))
                .shortLabel(ScoringModels.platformShortLabel(platform)).scoringEnabled(true).build());
        when(adapter.listAllJobs()).thenReturn(canonicals);
        for (CanonicalJob c : canonicals) {
            when(adapter.getJobById(c.getId())).thenReturn(c);
        }
        when(adapter.getBlackCompanies()).thenReturn(Collections.emptySet());
        when(adapter.getBlackJobs()).thenReturn(Collections.emptySet());
        when(adapter.getBlackRecruiters()).thenReturn(Collections.emptySet());
        return adapter;
    }

    private static BossJobDataEntity makeJob(Long id, String encId, String company, String jobName, String salary, String deliveryStatus) {
        BossJobDataEntity e = new BossJobDataEntity();
        e.setId(id);
        e.setEncryptId(encId);
        e.setCompanyName(company);
        e.setJobName(jobName);
        e.setSalary(salary);
        e.setDeliveryStatus(deliveryStatus);
        e.setFirstSeenAt(LocalDateTime.now().minusDays(1));
        e.setLastSeenAt(LocalDateTime.now());
        return e;
    }

    private static BossOptionEntity makeBossOpt(String type, String name, String code) {
        BossOptionEntity opt = new BossOptionEntity();
        opt.setType(type);
        opt.setName(name);
        opt.setCode(code);
        return opt;
    }
}
