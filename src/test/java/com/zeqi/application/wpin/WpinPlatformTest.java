package com.zeqi.application.wpin;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import com.zeqi.application.scoring.dto.PlatformExpectationModels;
import com.zeqi.application.scoring.dto.PlatformResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.wpin.dto.WpinModels.WpinConfigDto;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.WpinPlatformJobAdapter;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.application.wpin.controller.WpinController;
import com.zeqi.application.wpin.entity.WpinConfigEntity;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.mapper.WpinConfigMapper;
import com.zeqi.application.wpin.mapper.WpinJobMapper;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import com.zeqi.worker.wpin.WpinCollector;
import com.zeqi.worker.wpin.WpinMonitorScheduler;
import com.zeqi.worker.wpin.WpinPlatformFeedProvider;
import com.zeqi.worker.wpin.WpinPlatformResumeProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class WpinPlatformTest {

    @Test
    void savesAllThirtyTargetRegionsAndRejectsOversizedUpdates() {
        var mapper = mock(WpinConfigMapper.class);
        var stored = new AtomicReference<WpinConfigEntity>();
        when(mapper.selectById(WpinService.CONFIG_ROW_ID)).thenAnswer(call -> stored.get());
        when(mapper.insert(any(WpinConfigEntity.class))).thenAnswer(call -> {
            stored.set(call.getArgument(0));
            return 1;
        });
        var service = new WpinService(null, mapper, null);
        var controller = new WpinController();
        ReflectionTestUtils.setField(controller, "wpinService", service);
        List<String> oversized = IntStream.rangeClosed(1, 31).mapToObj(i -> "示例地区" + i).toList();
        List<String> allowed = oversized.subList(0, 30);

        var saved = controller.saveConfig(WpinConfigDto.builder().targetRegions(allowed).build());
        assertEquals(200, saved.getStatusCode().value());
        assertEquals(allowed, service.getConfig().getTargetRegions());

        var rejected = controller.saveConfig(WpinConfigDto.builder().targetRegions(oversized).build());
        assertEquals(400, rejected.getStatusCode().value());
        assertEquals(false, rejected.getBody().get("success"));
        assertEquals(allowed, service.getConfig().getTargetRegions());
        verify(mapper, never()).updateById(any(WpinConfigEntity.class));
    }

    @Test
    void collectionPreservesEnglishLocationAndOnlyFallsBackToTitleWithoutWorkplace() {
        String html = """
                <div class="J_jobsList">
                  <div class="td-j-name"><a href="/jobs/jobs-show-88411-.htm">驻迪拜运营</a></div>
                  <div class="td-j-c">示例企业</div>
                </div>
                <div class="J_jobsList">
                  <div class="td-j-name"><a href="/jobs/jobs-show-88412-.htm">香港市场运营</a></div>
                  <div class="td-j-d">Asia/Southeast Asia/Vietnam</div>
                </div>
                """;
        var cards = WpinCollector.parseListPageHtml(html);
        assertEquals(2, cards.size());
        assertEquals("Asia/Southeast Asia/Vietnam", cards.get(1).getLocation());
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(WpinCollector.class,
                "matchesTargetRegions", cards.get(0), List.of("迪拜")));
        assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(WpinCollector.class,
                "matchesTargetRegions", cards.get(1), List.of("中国香港")));
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(WpinCollector.class,
                "matchesTargetRegions", cards.get(1), List.of("东南亚")));
    }

    @Test
    void parsesWpinListAndDetailHtmlAndDetectsAliyunWafSlider() {
        String listHtml = """
                <div class="J_jobsList">
                  <div class="td-j-name"><a href="/jobs/jobs-show-88412-.htm">驻越南生产经理</a></div>
                  <div class="td-j-c"><a href="/company/company-show-501-.htm">海辰新能源科技</a></div>
                  <div class="td-j-w">20000以上/月</div>
                  <div class="td-j-d">越南·胡志明</div>
                  <div class="td-j-info">5-10年 | 本科 | 包食宿 | 往返机票</div>
                  <div class="td-j-t">2026-12-08</div>
                </div>
                <div class="J_jobsList">
                  <div class="td-j-name"><a href="/jobs/jobs-show-88413-.htm">驻迪拜大客户销售</a></div>
                  <div class="td-j-c"><a href="/company/company-show-502-.htm">中东云联贸易</a></div>
                  <div class="td-j-w">$3500-5000/月</div>
                  <div class="td-j-d">阿联酋·迪拜</div>
                  <div class="td-j-info">3-5年 | 大专 | 境外保险</div>
                  <div class="td-j-t">2026-12-07</div>
                </div>
                """;
        List<WpinCollector.WpinCardDraft> cards = WpinCollector.parseListPageHtml(listHtml);
        assertEquals(2, cards.size());
        assertEquals("88412", cards.get(0).getExternalJobId());
        assertEquals("驻越南生产经理", cards.get(0).getJobName());
        assertEquals("海辰新能源科技", cards.get(0).getCompanyName());
        assertEquals("20000以上/月", cards.get(0).getSalary());
        assertEquals("越南", cards.get(0).getCountryRegion());
        assertEquals("https://www.wpinjobs.com/jobs/jobs-show-88412-.htm", cards.get(0).getSourceUrl());
        assertTrue(cards.get(0).getWelfareTags().contains("包食宿"));

        assertEquals("88413", cards.get(1).getExternalJobId());
        assertEquals("$3500-5000/月", cards.get(1).getSalary());
        assertEquals("阿联酋", cards.get(1).getCountryRegion());

        String detailHtml = """
                <html><body>
                <div class="wage">20000~30000/月</div>
                <p>工作国家：柬埔寨·金边</p>
                <p>所属行业：新能源制造</p>
                <p>公司规模：500-999人</p>
                <div class="describe_txt">
                  负责海外工厂日常生产排程与质量管理，公司办理正规工签，提供包食宿、境外保险、往返机票报销与带薪回国休假。
                </div>
                </body></html>
                """;
        WpinCollector.WpinDetailDraft detail = WpinCollector.parseDetailPageHtml(detailHtml, "https://www.wpinjobs.com/jobs/jobs-show-88412-.htm");
        assertTrue(detail.getJobDescription().contains("正规工签"));
        assertEquals("柬埔寨", detail.getCountryRegion());
        assertEquals("正规工签", detail.getVisaSupport());
        assertTrue(detail.getWelfareTags().contains("包食宿"));
        assertTrue(detail.getWelfareTags().contains("境外保险"));

        // 阿里云 WAF 滑块页识别
        assertTrue(WpinCollector.isAliyunWafOrSliderPage(
                "https://www.wpinjobs.com/jobs/jobs-show-88412-.htm",
                "访问验证",
                "<script>window.AliyunCaptcha = { scene: 'CF_APP_WAF' };</script>"
        ));
        assertFalse(WpinCollector.isAliyunWafOrSliderPage(
                "https://www.wpinjobs.com/jobs/jobs-show-88412-.htm",
                "驻越南生产经理_外聘网",
                detailHtml
        ));
    }

    @Test
    void adapterCapabilitiesIsolationAndRescanPreservesUpdatedAt() throws Exception {
        WpinPlatformJobAdapter adapter = new WpinPlatformJobAdapter(null, null);
        PlatformCapabilities cap = adapter.capabilities();
        assertEquals(ScoringModels.PLATFORM_WPIN, cap.getPlatform());
        assertEquals(PlatformCapabilities.DELIVERY_ONE_CLICK_APPLY, cap.getDeliveryMode());
        assertTrue(cap.isRequiresLogin());
        assertTrue(cap.isSupportsExpectationsSync());
        assertTrue(cap.isSupportsSingleDeliver());
        assertTrue(cap.isHasHrActiveStatus());
        assertTrue(cap.isOverseas());
        assertFalse(cap.isOptInByDefault());

        // 完整对齐商业平台：wpin 已纳入沟通与投递进展同步平台列表
        assertTrue(PlatformCommSyncService.ALL_PLATFORMS.contains(ScoringModels.PLATFORM_WPIN));

        // 复扫老岗严禁修改 updated_at
        WpinJobMapper mapper = mock(WpinJobMapper.class);
        LocalDateTime originalUpdatedAt = LocalDateTime.of(2026, 12, 1, 9, 0);
        WpinJobEntity existing = new WpinJobEntity();
        existing.setId(7L);
        existing.setJobKey("wpin:88412");
        existing.setExternalJobId("88412");
        existing.setJobName("驻越南生产经理");
        existing.setCompanyName("海辰新能源");
        existing.setSeenCount(2);
        existing.setUpdatedAt(originalUpdatedAt);
        when(mapper.selectOne(any())).thenReturn(existing);
        when(mapper.update(isNull(), any())).thenReturn(1);

        WpinService service = new WpinService(mapper, null, null);
        WpinJobEntity incoming = new WpinJobEntity();
        incoming.setExternalJobId("88412");
        incoming.setJobName("驻越南生产经理");
        incoming.setCompanyName("海辰新能源");
        incoming.setLocation("越南·胡志明");
        incoming.setSalary("20000以上/月");

        WpinService.UpsertOutcome outcome = service.upsertJob(incoming, false, List.of(1L), "生产经理");
        assertFalse(outcome.insertedNew());
        assertEquals(3, outcome.entity().getSeenCount());
        assertEquals(originalUpdatedAt, outcome.entity().getUpdatedAt(), "复扫老岗绝不能修改 updated_at");

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<WpinJobEntity>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper.class);
        verify(mapper).update(isNull(), captor.capture());
        String sqlSet = captor.getValue().getSqlSet();
        assertNotNull(sqlSet);
        assertFalse(sqlSet.contains("updated_at"), "SQL UPDATE 子句绝不能包含 updated_at: " + sqlSet);

        // REL-01 模板库白名单审计：4 张新增个人业务表绝不能在 BuildCleanTemplateDb 保留白名单中
        String buildCleanSrc = Files.readString(Path.of("scripts/BuildCleanTemplateDb.java"));
        assertFalse(buildCleanSrc.contains("\"job_feedback_log\""), "job_feedback_log 不得入模板库白名单");
        assertFalse(buildCleanSrc.contains("\"comm_reply_draft\""), "comm_reply_draft 不得入模板库白名单");
        assertFalse(buildCleanSrc.contains("\"wpin_data\""), "wpin_data 不得入模板库白名单");
        assertFalse(buildCleanSrc.contains("\"wpin_config\""), "wpin_config 不得入模板库白名单");

        CanonicalJob canonical = WpinPlatformJobAdapter.toCanonical(existing);
        assertEquals(ScoringModels.PLATFORM_WPIN, canonical.getPlatform());
        assertEquals("wpin:88412", canonical.getJobKey());
    }
    @Test
    void migratesExistingWpinRowsAndEnablesObservationActions(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("wpin.db"));
        try (var connection = dataSource.getConnection(); var sql = connection.createStatement()) {
            sql.execute("""
                    CREATE TABLE wpin_data (
                        id INTEGER PRIMARY KEY, job_key TEXT, country_region TEXT, last_seen_at TEXT,
                        observation_status TEXT, user_ignored INTEGER, user_archived INTEGER, updated_at TEXT
                    )
                    """);
            sql.execute("""
                    INSERT INTO wpin_data (id, job_key, observation_status, user_ignored, user_archived, updated_at)
                    VALUES (1, 'wpin:1', 'ACTIVE', 0, 0, '2026-12-08T12:00:00')
                    """);
        }
        var initializer = new ScoringSchemaInitializer(dataSource);
        initializer.ensureSchema();
        initializer.ensureSchema();

        var adapter = new WpinPlatformJobAdapter(null, dataSource);
        assertTrue(adapter.updateObservationStatus(1L, "IGNORED"));
        assertTrue(adapter.updateObservationStatus(1L, "CLOSED_CONFIRMED"));
        assertTrue(adapter.updateObservationStatus(1L, "ACTIVE"));
        try (var connection = dataSource.getConnection(); var sql = connection.createStatement();
             var row = sql.executeQuery("SELECT recruitment_status, user_ignored, user_archived, updated_at FROM wpin_data WHERE id = 1")) {
            assertTrue(row.next());
            assertNull(row.getString("recruitment_status"));
            assertEquals(0, row.getInt("user_ignored"));
            assertEquals(0, row.getInt("user_archived"));
            assertEquals("2026-12-08T12:00:00", row.getString("updated_at"));
        }
    }

    @Test
    void sharedKeywordKeepsBothTracks() {
        JobTrackMapper tracks = mock(JobTrackMapper.class);
        JobTrackEntity first = new JobTrackEntity();
        first.setId(7L);
        first.setPlatformsJson("[\"wpin\"]");
        first.setSearchKeywordsJson("[\"项目经理\"]");
        JobTrackEntity second = new JobTrackEntity();
        second.setId(8L);
        second.setPlatformsJson("[\"wpin\"]");
        second.setSearchKeywordsJson("[\"项目经理\"]");
        when(tracks.selectList(any())).thenReturn(List.of(first, second));

        WpinService service = new WpinService(null, null, tracks);
        assertEquals(List.of(new WpinService.KeywordTask("项目经理", List.of(7L, 8L))),
                service.resolveKeywordTasks(null));
        assertEquals(List.of(new WpinService.KeywordTask("项目经理", List.of(8L))),
                service.resolveKeywordTasks(8L));
    }

    @Test
    void duplicateDetailsShareOneAttemptAndFailuresSpendBudget() {
        var browser = mock(PlaywrightManager.class);
        var service = mock(WpinService.class);
        Page page = mock(Page.class);
        stubNavigation(page);
        when(browser.ensureLoggedInOrWake(ScoringModels.PLATFORM_WPIN)).thenReturn(true);
        when(browser.callWithReadOnlyTab(eq(ScoringModels.PLATFORM_WPIN), any())).thenAnswer(invocation -> {
            Function<Page, WpinCollector.CollectionResult> action = invocation.getArgument(1);
            return action.apply(page);
        });
        when(service.getConfig()).thenReturn(WpinConfigDto.builder().detailBudgetPerRun(2).dailyDetailBudget(2).build());
        when(service.reserveDetailAttempt(2)).thenReturn(true);
        when(service.resolveKeywordTasks(null)).thenReturn(List.of(
                new WpinService.KeywordTask("生产", List.of(7L)), new WpinService.KeywordTask("制造", List.of(8L))));
        when(service.upsertJob(any(), eq(false), anyList(), anyString()))
                .thenAnswer(invocation -> new WpinService.UpsertOutcome(invocation.getArgument(0), false));
        when(page.content()).thenReturn("""
                <div class="J_jobsList">
                  <a href="/jobs/jobs-show-42-.htm">海外生产经理</a>
                  <div class="td-j-w">20K</div>
                </div>
                """);
        when(page.evaluate(anyString(), eq(WpinCollector.BASE_URL + "/jobs/jobs-show-42-.htm")))
                .thenThrow(new PlaywrightException("fixture timed out"));
        WpinCollector collector = new WpinCollector();
        ReflectionTestUtils.setField(collector, "playwrightManager", browser);
        ReflectionTestUtils.setField(collector, "wpinService", service);

        var result = collector.executeCollection(null, () -> false, null);
        assertEquals(2, result.getScannedCount());
        assertEquals(0, result.getDetailFetchedCount());
        verify(page, times(1)).evaluate(anyString(), eq(WpinCollector.BASE_URL + "/jobs/jobs-show-42-.htm"));
        verify(page, never()).navigate(contains("/jobs/jobs-show-42-"), any(Page.NavigateOptions.class));
        verify(service).reserveDetailAttempt(2);

        var detail = WpinCollector.parseDetailPageHtml("<p>带领3000人团队</p>", null);
        assertNull(detail.getSalary());
    }

    @Test
    void lightweightWpinStatusHydratesPersistedRiskCooldownOnceAfterRestart() {
        WpinService service = mock(WpinService.class);
        WpinCollector collector = mock(WpinCollector.class);
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        when(cooldown.isActive(eq(ScoringModels.PLATFORM_WPIN), any())).thenReturn(true);

        WpinMonitorScheduler scheduler = new WpinMonitorScheduler(service, collector);
        ReflectionTestUtils.setField(scheduler, "platformRiskCooldown", cooldown);

        assertEquals(Boolean.TRUE, scheduler.getStatusSnapshot(false).get("pausedByRisk"));
        assertEquals(Boolean.TRUE, scheduler.getStatusSnapshot(false).get("pausedByRisk"));
        verify(cooldown, times(1)).isActive(eq(ScoringModels.PLATFORM_WPIN), any());

        scheduler.resumeFromRisk();
        assertEquals(Boolean.FALSE, scheduler.getStatusSnapshot(false).get("pausedByRisk"));
        verify(cooldown).clear(ScoringModels.PLATFORM_WPIN);
    }

    @Test
    void parsesRealWpinjobsDomSelectorsAndPaginationUrl() {
        String realListHtml = """
                <div class="J_jobsList yli" data-jid="111075">
                  <div class="td2 link_blue"><a class="line_substring" href="/jobs/jobs-show-111075-.htm">驻外销售</a></div>
                  <div class="td3 link_gray6"><a class="line_substring" href="/company/company-show-50487-.htm">泉州市鼎竹进出口有限责任公司</a></div>
                  <div class="td4">10000-20000元/月</div>
                  <div class="detail"><div class="ltx"><div class="txt font_gray6">
                    <label>可协助办理工作签证</label><span>|</span>学历：大专<span>|</span>经验：1-3年<span>|</span>地点：非洲/东非/卢旺达
                  </div></div></div>
                </div>
                """;
        var cards = WpinCollector.parseListPageHtml(realListHtml);
        assertEquals(1, cards.size());
        assertEquals("111075", cards.get(0).getExternalJobId());
        assertEquals("驻外销售", cards.get(0).getJobName());
        assertEquals("泉州市鼎竹进出口有限责任公司", cards.get(0).getCompanyName());
        assertEquals("10000-20000元/月", cards.get(0).getSalary());
        assertTrue(cards.get(0).getLocation().contains("卢旺达"));
        assertEquals("卢旺达", cards.get(0).getCountryRegion());

        String realDetailHtml = """
                <div class="jobstit">
                  <div class="jobname">驻外销售</div>
                  <div class="wage CNY">10000-20000元/月</div>
                  <div class="lab"><div class="li">可协助办理工作签证</div></div>
                </div>
                <div class="item">
                  <div class="add"><span>工作地点</span>非洲/东非/卢旺达</div>
                </div>
                <div class="describe">
                  <div class="tit">职位描述</div>
                  <div class="txt">负责东非市场客户开发与驻外渠道维护，提供往返机票与包食宿。</div>
                  <div class="txt">联系我时请说明是在外聘网看到的，谢谢！</div>
                </div>
                <div class="cominfo">
                  <div class="info"><span>性质</span>民营</div>
                  <div class="info"><span>行业</span>贸易/进出口</div>
                  <div class="info"><span>规模</span>100-499人</div>
                </div>
                """;
        var detail = WpinCollector.parseDetailPageHtml(realDetailHtml, "https://www.wpinjobs.com/jobs/jobs-show-111075-.htm");
        assertTrue(detail.getJobDescription().contains("负责东非市场客户开发"));
        assertFalse(detail.getJobDescription().contains("联系我时请说明"));
        assertEquals("卢旺达", detail.getCountryRegion());
        assertEquals("可协助办理工作签证", detail.getVisaSupport());
        assertEquals("民营", detail.getCompanyNature());
        assertEquals("贸易/进出口", detail.getIndustry());
        assertEquals("100-499人", detail.getCompanyScale());
        assertEquals("https://www.wpinjobs.com/jobs/jobs-list".replace("jobs-list", "jobs_list/page/2.htm"),
                WpinCollector.buildListUrl(null, 2));
        assertTrue(WpinCollector.buildListUrl("销售", 2).contains("?key="));
    }

    @Test
    void refusesPaginationOutsideWpinCollectionPaths() {
        for (String href : List.of("//example.invalid/jobs/jobs_list.htm", "http://www.wpinjobs.com/jobs/jobs_list.htm",
                "/personal/resume_list.htm", "https://www.wpinjobs.com.example.invalid/jobs/jobs_list.htm",
                "/jobs/%2e%2e/personal/resume_list.htm")) {
            String pager = "<div class='qspage'><a href='" + href + "'>下一页</a></div>";
            assertNull(WpinCollector.parseNextPageUrl(pager, 2), href);
        }
    }

    @Test
    void listParserIsolatesMainListFromSidebarAndSanitizesLocationAndHighlight() {
        String realPageHtml = """
                <div class="listb J_allListBox">
                  <div class="J_jobsList yli" data-jid="123634">
                    <div class="td2 link_blue"><a href="/jobs/jobs-show-123634-.htm">火电<u class="highlight">运维工程师</u></a></div>
                    <div class="td3 link_gray6"><a href="/company/company-show-501-.htm">北京华科众合科技有限公司</a></div>
                    <div class="td4">18000-24000元/月</div>
                    <div class="td5"><span id="r_time">9分钟前</span></div>
                    <div class="detail">
                      <div class="ltx">
                        <div class="txt font_gray6">
                          <label>可协助办理工作签证</label><span>|</span>学历：大专<span>|</span>经验：3-5年<span>|</span>地点：非洲/东非/乌干达
                        </div>
                        <div class="dlabs">1.用户培训，重点内容包括基础操作培训，乌干达:公司内部用户部门</div>
                      </div>
                      <div class="rbtn"><div class="deliver">投递简历</div><div class="favorites">收藏</div></div>
                    </div>
                  </div>
                  <div class="J_jobsList yli" data-jid="109941">
                    <div class="td2 link_blue"><a href="/jobs/jobs-show-109941-.htm">IT<u class="highlight">运维工程师</u></a></div>
                    <div class="td3 link_gray6"><a href="/company/company-show-502-.htm">北京东方新港湾石油技术有限公司</a></div>
                    <div class="td4">35000-44000元/月</div>
                    <div class="td5">2026-12-08</div>
                    <div class="detail">
                      <div class="ltx">
                        <div class="txt font_gray6">
                          <label>可协助办理工作签证</label><span>|</span>学历：本科<span>|</span>经验：3-5年<span>|</span>地点：亚洲/西亚/伊拉克
                        </div>
                        <div class="dlabs"><div class="dl">包食宿</div><div class="dl">报销机票</div><div class="dl">有中餐</div></div>
                      </div>
                      <div class="rbtn"><div class="deliver">投递简历</div><div class="favorites">收藏</div></div>
                    </div>
                  </div>
                  <div class="J_jobsList yli" data-jid="123030">
                    <div class="td2 link_blue"><a href="/jobs/jobs-show-123030-.htm">服务器<u class="highlight">运维工程师</u></a></div>
                    <div class="td3 link_gray6"><a href="/company/company-show-503-.htm">BEIJING XINGYOU SARL</a></div>
                    <div class="td4">45000-50000元/月</div>
                    <div class="detail"><div class="ltx"><div class="txt font_gray6">地点：非洲/中非/乍得</div></div></div>
                  </div>
                </div>
                <div class="qspage">
                  <span class="current">1</span>
                  <a href="/jobs/jobs_list/key/%E8%BF%90%E7%BB%B4/page/2.htm">2</a>
                  <a href="/jobs/jobs_list/key/%E8%BF%90%E7%BB%B4/page/2.htm">下一页</a>
                </div>
                <div class="pr">
                  <div class="lisbox">
                    <div class="eyl">
                      <a href="/jobs/jobs-show-999999-.htm">侧栏紧急招聘</a>
                      <div class="city substring">10000-20000元/月</div>
                    </div>
                  </div>
                </div>
                """;
        var cards = WpinCollector.parseListPageHtml(realPageHtml);
        assertEquals(3, cards.size(), "不得抓入右侧紧急招聘侧栏卡片");
        assertEquals("火电运维工程师", cards.get(0).getJobName());
        assertEquals("非洲/东非/乌干达", cards.get(0).getLocation());
        assertEquals("乌干达", cards.get(0).getCountryRegion());
        assertEquals("可协助办理工作签证", cards.get(0).getVisaSupport());
        assertEquals("9分钟前", cards.get(0).getPublishedAt());

        assertEquals("IT运维工程师", cards.get(1).getJobName());
        assertEquals("亚洲/西亚/伊拉克", cards.get(1).getLocation());
        assertEquals("伊拉克", cards.get(1).getCountryRegion());
        assertTrue(cards.get(1).getWelfareTags().contains("报销机票"));
        assertTrue(cards.get(1).getWelfareTags().contains("有中餐"));

        assertEquals("非洲/中非/乍得", cards.get(2).getLocation());
        assertEquals("乍得", cards.get(2).getCountryRegion());

        assertEquals("https://www.wpinjobs.com/jobs/jobs_list/key/%E8%BF%90%E7%BB%B4/page/2.htm",
                WpinCollector.parseNextPageUrl(realPageHtml, 2));
        assertNull(WpinCollector.parseNextPageUrl("<div class=\"qspage\"><span class=\"current\">2</span><a class=\"unable\">下一页</a></div>", 3));

        // 空列表页即便右侧栏存在紧急招聘也必须返回 0 条
        String emptyListWithSidebar = """
                <div class="listb J_allListBox">
                  <div class="list_empty_group"><div class="sorry_box">对不起，没有找到符合您条件的职位！</div></div>
                </div>
                <div class="pr"><div class="eyl"><a href="/jobs/jobs-show-999999-.htm">侧栏岗位</a><div class="city">10000-20000元/月</div></div></div>
                """;
        assertTrue(WpinCollector.parseListPageHtml(emptyListWithSidebar).isEmpty());

        // 历史脏数据清洗自愈（直接修复展示与 CanonicalJob）
        assertEquals("非洲/东非/乌干达", WpinCollector.sanitizeLocation("非洲/东非/乌干达 1.用户培训，重点内容包括基础操作"));
        assertEquals("亚洲/西亚/伊拉克", WpinCollector.sanitizeLocation("亚洲/西亚/伊拉克 环境好 包食宿 投递简历 收藏"));
        assertNull(WpinCollector.sanitizeLocation("10000-20000元/月"));

        WpinJobEntity dirtyEntity = new WpinJobEntity();
        dirtyEntity.setId(9L);
        dirtyEntity.setExternalJobId("109941");
        dirtyEntity.setLocation("亚洲/西亚/伊拉克 环境好 包食宿 投递简历 收藏");
        dirtyEntity.setCountryRegion("亚洲/西亚/伊拉克 环境好");
        dirtyEntity.setCompanyNature("外商独资");
        var dirtyCanonical = WpinPlatformJobAdapter.toCanonical(dirtyEntity);
        assertEquals("亚洲/西亚/伊拉克", dirtyCanonical.getLocation());
        assertEquals("外商独资", dirtyCanonical.getCompanyNature());
        assertEquals("外商独资", dirtyCanonical.getFinancingStage());
    }

    @Test
    void fastInPageFetchCollectsDetailsWithoutExtraNavigationsAndRespectsWaf() {
        var browser = mock(PlaywrightManager.class);
        var service = mock(WpinService.class);
        Page page = mock(Page.class);
        stubNavigation(page);
        when(browser.ensureLoggedInOrWake(ScoringModels.PLATFORM_WPIN)).thenReturn(true);
        when(browser.callWithReadOnlyTab(eq(ScoringModels.PLATFORM_WPIN), any())).thenAnswer(invocation -> {
            Function<Page, WpinCollector.CollectionResult> action = invocation.getArgument(1);
            return action.apply(page);
        });
        when(service.getConfig()).thenReturn(WpinConfigDto.builder().detailBudgetPerRun(5).maxJobsPerKeyword(20).dailyDetailBudget(10).build());
        when(service.reserveDetailAttempt(10)).thenReturn(true);
        when(service.resolveKeywordTasks(null)).thenReturn(List.of(new WpinService.KeywordTask("运维", List.of(1L))));
        when(service.upsertJob(any(), eq(false), anyList(), anyString()))
                .thenAnswer(invocation -> new WpinService.UpsertOutcome(invocation.getArgument(0), true));
        when(page.url()).thenReturn("https://www.wpinjobs.com/home/jobs/jobs_list.htm?key=%E8%BF%90%E7%BB%B4");
        when(page.title()).thenReturn("外聘网职位列表");
        when(page.content()).thenReturn("""
                <div class="listb J_allListBox">
                  <div class="J_jobsList yli" data-jid="120079">
                    <div class="td2"><a href="/jobs/jobs-show-120079-.htm">售后工程师</a></div>
                    <div class="td3"><a href="/company/company-show-57044-.htm">COLA ENERGY</a></div>
                    <div class="td4">17000-23000元/月</div>
                    <div class="detail"><div class="ltx"><div class="txt font_gray6">地点：非洲/西非/尼日利亚</div></div></div>
                  </div>
                </div>
                """);
        when(page.evaluate(anyString(), eq("https://www.wpinjobs.com/jobs/jobs-show-120079-.htm"))).thenReturn(java.util.Map.of(
                "ok", true,
                "statusCode", 200,
                "finalUrl", "https://www.wpinjobs.com/jobs/jobs-show-120079-.htm",
                "html", """
                        <html><head><title>售后工程师_外聘网</title></head><body>
                        <div class="jobstit">
                          <div class="time"><div class="timebg">2026-12-08</div></div>
                          <div class="wage CNY">17000-23000元/月</div>
                          <div class="lab"><div class="li">可协助办理工作签证</div><div class="li">报销机票</div><div class="li">有保姆</div></div>
                        </div>
                        <div class="item">
                          <div class="itemli"><span>学历要求</span>本科</div>
                          <div class="itemli"><span>工作经验</span>3-5年</div>
                          <div class="add"><span>工作地点</span>非洲/西非/尼日利亚</div>
                        </div>
                        <div class="describe"><div class="tit">职位描述</div><div class="txt">负责尼日利亚光伏储能项目运维和现场售后支持。</div></div>
                        <div class="cominfo"><div class="info"><span>行业</span>电力/水利/新能源</div><div class="info"><span>规模</span>100-499人</div></div>
                        </body></html>
                        """
        ));

        WpinCollector collector = new WpinCollector();
        ReflectionTestUtils.setField(collector, "playwrightManager", browser);
        ReflectionTestUtils.setField(collector, "wpinService", service);

        var result = collector.executeCollection(null, () -> false, null);
        assertEquals(1, result.getScannedCount());
        assertEquals(1, result.getDetailFetchedCount());
        assertFalse(result.isRiskPaused());
        // 详情页走页内同源 fetch，不再额外调用 page.navigate 打开详情页
        verify(page, times(1)).navigate(contains("jobs_list"), any(Page.NavigateOptions.class));
        verify(page, never()).navigate(contains("jobs-show-120079"), any(Page.NavigateOptions.class));
        verify(service).reserveDetailAttempt(10);
        ArgumentCaptor<WpinJobEntity> detailPatchCaptor = ArgumentCaptor.forClass(WpinJobEntity.class);
        verify(service).upsertJob(detailPatchCaptor.capture(), eq(true), anyList(), isNull());
        assertEquals("可协助办理工作签证", detailPatchCaptor.getValue().getVisaSupport());
        assertTrue(detailPatchCaptor.getValue().getWelfareTagsJson().contains("报销机票"));
        assertTrue(detailPatchCaptor.getValue().getWelfareTagsJson().contains("有保姆"));
        assertEquals("2026-12-08", detailPatchCaptor.getValue().getPublishedAt());
    }

    @Test
    void parsesSingleQuotedPaginationHrActivityExpectationsFavoritesResumeAndCommProgress() {
        // 1. 实机 SSR 单引号分页链接
        String singleQuotePager = "<div class='qspage'><a class='unable'>上一页</a><span class='current'>1</span>"
                + "<a href='/jobs/jobs_list/key/%E8%BF%90%E7%BB%B4%E5%B7%A5%E7%A8%8B%E5%B8%88/page/2.htm'>2</a>"
                + "<a href='/jobs/jobs_list/key/%E8%BF%90%E7%BB%B4%E5%B7%A5%E7%A8%8B%E5%B8%88/page/2.htm'>下一页</a></div>";
        assertEquals("https://www.wpinjobs.com/jobs/jobs_list/key/%E8%BF%90%E7%BB%B4%E5%B7%A5%E7%A8%8B%E5%B8%88/page/2.htm",
                WpinCollector.parseNextPageUrl(singleQuotePager, 2));

        // 2. 详情页企业活跃度（企业最近登录时间 + 简历处理率）
        String today = java.time.LocalDate.now().toString();
        String statsHtml = """
                <div class="statistics">
                  <div class="stli"><div class="slitit">85%%</div><div class="slitxthelp">简历处理率</div></div>
                  <div class="stli last"><div class="slitit">%s</div><div class="slitxt">企业最近登录时间</div></div>
                </div>
                """.formatted(today);
        assertEquals("今日活跃 · 处理率 85%", WpinCollector.extractHrActiveStatus(statsHtml));

        // 3. 个人中心求职意向同步（实机 DOM #positionJobintention）
        String resumeEditHtml = """
                <div id="positionJobintention" class="J_itemsbox">
                  <div class="items">
                    <table class="b_table">
                      <tr><td>期望职位：</td><td><span data-sub="intention_jobs" title="运维工程师,国内电商运营">运维工程师,国内电商运营</span></td></tr>
                      <tr><td>工作地区：</td><td><span data-sub="district" title="新加坡">新加坡</span></td></tr>
                      <tr><td>期望薪资：</td><td><span data-sub="wage" title="20000-30000元/月">20000-30000元/月</span></td></tr>
                    </table>
                  </div>
                </div>
                """;
        var expectations = WpinPlatformFeedProvider.parseExpectationsFromResumeEditHtml(
                resumeEditHtml, "816227");
        assertEquals(2, expectations.size());
        assertEquals("wpin:816227:运维工程师:新加坡", expectations.get(0).expectId());
        assertEquals("运维工程师", expectations.get(0).positionName());
        assertEquals("新加坡", expectations.get(0).cityName());
        assertEquals("wpin:816227:国内电商运营:新加坡", expectations.get(1).expectId());
        assertEquals("国内电商运营", expectations.get(1).positionName());

        // 4. 收藏夹同步解析
        String favHtml = """
                <div class="favorites_th"></div>
                <div class="favorites_list J_hoverbut">
                  <div class="td1"><a href="/jobs/jobs-show-120079-.htm">售后工程师</a></div>
                  <div class="td2"><a href="/company/company-show-57044-.htm">COLA ENERGY</a></div>
                  <div class="td3">非洲/西非/尼日利亚</div>
                  <div class="td4">17000-23000元/月</div>
                </div>
                """;
        var favs = WpinPlatformFeedProvider.parseFavoritesHtml(favHtml);
        assertEquals(1, favs.size());
        assertEquals("120079", favs.get(0).externalJobKey());
        assertEquals("非洲/西非/尼日利亚", favs.get(0).location());
        assertFalse(favs.get(0).platformClosed());

        // 5. 在线简历同步解析
        String resumeShowHtml = """
                <div class="resume_show">
                  <div>基本信息：本科 · 5年工作经验</div>
                  <div>求职意向：海外运维工程师 · 东南亚/非洲</div>
                  <div>工作经历：2021.03 - 至今 负责海外光伏电站与机房基础设施运维管理，熟悉网络、Linux 与设备故障排查。</div>
                </div>
                """;
        String md = WpinPlatformResumeProvider.parseResumeShowHtmlToMarkdown(resumeShowHtml, "我的简历20261207");
        assertNotNull(md);
        assertTrue(md.contains("海外运维工程师"));
        assertTrue(md.contains("光伏电站"));

        // 6. 面试与 Offer 进展同步解析（面试邀请 / 已申请反馈 / 谁在关注我）
        String interviewHtml = """
                <div class="interview_list_th"></div>
                <div class="interview_list J_hoverbut">
                  <a href="/jobs/jobs-show-114876-.htm">数据中心运维工程师</a>
                  <a href="/company/company-show-1001-.htm">华科众合</a>
                  <span class="font_yellow">未查看</span> 2026-12-08 14:30
                </div>
                """;
        var interviews = PlaywrightPlatformCommFetcher.parseWpinInterviewHtml(interviewHtml);
        assertEquals(1, interviews.size());
        assertEquals(PlatformCommSyncService.COMM_INTERVIEW_INVITED, interviews.get(0).commStatus());
        assertEquals(1, interviews.get(0).unreadCount());

        String applyHtml = """
                <div class="apply_jobs_list_th"></div>
                <div class="apply_jobs_list J_hoverbut">
                  <a href="/jobs/jobs-show-120079-.htm">售后工程师</a>
                  <a href="/company/company-show-57044-.htm">COLA ENERGY</a>
                  <span>合适</span> 2026-12-08 10:00
                </div>
                """;
        var applies = PlaywrightPlatformCommFetcher.parseWpinApplyHtml(applyHtml);
        assertEquals(1, applies.size());
        assertEquals(PlatformCommSyncService.COMM_INTERESTED, applies.get(0).commStatus());
        assertEquals(0, applies.get(0).unreadCount());
    }

    @Test
    void singleDeliverVerifiesAjaxReceiptAndRejectsIncompleteResume() {
        var browser = mock(PlaywrightManager.class);
        var service = mock(WpinService.class);
        Page page = mock(Page.class);
        stubNavigation(page);
        when(browser.ensureLoggedInOrWake(ScoringModels.PLATFORM_WPIN)).thenReturn(true);
        when(browser.callWithReadOnlyTab(eq(ScoringModels.PLATFORM_WPIN), any())).thenAnswer(invocation -> {
            Function<Page, WpinCollector.SingleDeliverResult> action = invocation.getArgument(1);
            return action.apply(page);
        });
        when(page.url()).thenReturn("https://www.wpinjobs.com/jobs/jobs-show-114876-.htm");
        when(page.title()).thenReturn("运维工程师_外聘网");
        when(page.content()).thenReturn("<html><body><div class=\"app apply_jobs\">申请职位</div></body></html>");

        WpinCollector collector = new WpinCollector();
        ReflectionTestUtils.setField(collector, "playwrightManager", browser);
        ReflectionTestUtils.setField(collector, "wpinService", service);

        WpinJobEntity job = new WpinJobEntity();
        job.setId(5L);
        job.setExternalJobId("114876");
        job.setSourceUrl("https://www.wpinjobs.com/jobs/jobs-show-114876-.htm");
        when(service.markDelivered(5L)).thenReturn(true);

        // 1. 确认投递成功
        when(page.evaluate(anyString(), eq("114876"))).thenReturn(java.util.Map.of(
                "ok", true, "statusCode", 200, "text", "{\"status\":1,\"msg\":\"申请成功\"}",
                "finalUrl", WpinCollector.BASE_URL + "/ajax_personal/resume_apply.htm?jid=114876",
                "json", java.util.Map.of("status", 1, "msg", "申请成功")
        ));
        var ok = collector.deliverSingleJob(job);
        assertTrue(ok.success());
        assertEquals("已投递", ok.deliveryStatus());
        verify(service).markDelivered(5L);

        // 2. 简历完整度不足（data.rid != null）严格拒绝且不标已投递
        when(page.evaluate(anyString(), eq("114876"))).thenReturn(java.util.Map.of(
                "ok", true, "statusCode", 200, "text", "{\"status\":1,\"data\":{\"rid\":\"816227\",\"html\":\"请完善简历\"}}",
                "finalUrl", WpinCollector.BASE_URL + "/ajax_personal/resume_apply.htm?jid=114876",
                "json", java.util.Map.of("status", 1, "data", java.util.Map.of("rid", "816227", "html", "请完善简历"))
        ));
        var incomplete = collector.deliverSingleJob(job);
        assertFalse(incomplete.success());
        assertTrue(incomplete.message().contains("完整度不足"));
        verify(service, times(1)).markDelivered(5L);

        String apply = WpinCollector.BASE_URL + "/ajax_personal/resume_apply.htm?jid=114876";
        when(page.evaluate(anyString(), eq("114876"))).thenReturn(
                applyResponse(apply, 503, Map.of("status", 1, "msg", "申请成功")),
                Map.of("ok", false, "statusCode", 0, "text", ""),
                applyResponse(apply, 200, Map.of("status", 1)),
                applyResponse(apply, 200, Map.of("status", 1, "msg", "尚未投递成功")),
                applyResponse(apply, 200, Map.of("status", 0, "msg", "您已经申请过该职位，请勿重复申请！")),
                applyResponse(apply, 200, Map.of("status", 1, "msg", "申请成功")));
        for (int i = 0; i < 4; i++) {
            var uncertain = collector.deliverSingleJob(job);
            assertFalse(uncertain.success());
            assertTrue(uncertain.unconfirmed());
        }
        verify(service, times(1)).markDelivered(5L);
        verify(service, never()).syncAlreadyDelivered(anyLong());

        when(service.syncAlreadyDelivered(5L)).thenReturn(true);
        var historical = collector.deliverSingleJob(job);
        assertTrue(historical.success());
        assertTrue(historical.alreadyApplied());
        verify(service).syncAlreadyDelivered(5L);
        verify(service, times(1)).markDelivered(5L);

        when(service.markDelivered(5L)).thenReturn(false);
        var unsaved = collector.deliverSingleJob(job);
        assertFalse(unsaved.success());
        assertTrue(unsaved.unconfirmed());
    }

    @Test
    void wpinHistoricalDeliveryWritePreservesDeliveryAndUpdateTimestamps() {
        WpinJobMapper mapper = mock(WpinJobMapper.class);
        when(mapper.update(isNull(), any())).thenReturn(1);
        WpinService service = new WpinService(mapper, null, null);
        assertTrue(service.syncAlreadyDelivered(5L));
        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<WpinJobEntity>> write =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper.class);
        verify(mapper).update(isNull(), write.capture());
        String columns = write.getValue().getSqlSet();
        assertTrue(columns.contains("delivery_status="));
        assertTrue(columns.contains("delivered_at_unknown="));
        assertFalse(columns.contains("delivered_at="));
        assertFalse(columns.contains("updated_at="));
    }

    @Test
    void upsertJobRescanReopensClosedJobWithoutTouchingUpdatedAt() {
        WpinJobMapper mapper = mock(WpinJobMapper.class);
        WpinJobEntity existing = new WpinJobEntity();
        existing.setId(42L);
        existing.setExternalJobId("114876");
        existing.setJobKey("wpin:114876");
        existing.setJobName("海外运维工程师");
        existing.setCompanyName("华科众合");
        existing.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        existing.setRecruitmentStatus("已关闭");
        existing.setClosedAt(LocalDateTime.of(2026, 12, 1, 10, 0));
        existing.setSeenCount(2);
        when(mapper.selectOne(any())).thenReturn(existing);
        when(mapper.update(isNull(), any())).thenReturn(1);

        WpinService service = new WpinService(mapper, null, null);
        WpinJobEntity incoming = new WpinJobEntity();
        incoming.setExternalJobId("114876");
        incoming.setJobName("海外运维工程师");
        incoming.setCompanyName("华科众合");

        var outcome = service.upsertJob(incoming, false, List.of(), "运维工程师");
        assertFalse(outcome.insertedNew());
        assertEquals(BossService.OBS_ACTIVE, outcome.entity().getObservationStatus());
        assertNull(outcome.entity().getRecruitmentStatus());
        assertNull(outcome.entity().getClosedAt());

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<WpinJobEntity>> write =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper.class);
        verify(mapper).update(isNull(), write.capture());
        String columns = write.getValue().getSqlSet();
        assertTrue(columns.contains("observation_status="));
        assertTrue(columns.contains("recruitment_status="));
        assertTrue(columns.contains("closed_at="));
        assertFalse(columns.contains("updated_at="));
    }

    @Test
    void expectationsReadAllResumePidsAndIncompleteReadsKeepStableIds() {
        PlaywrightManager browser = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        stubAuthenticatedTab(browser, page);
        when(page.content()).thenReturn("<a href='/personal/jobs_matching_list/jobcategory/gndsyy.htm'>国内电商运营</a>");
        String list = WpinPlatformFeedProvider.WPIN_RESUME_LIST_URL;
        when(page.evaluate(anyString(), eq(list))).thenReturn(htmlResponse(list, 200, """
                <a href='/personal/resume_edit/pid/121.htm'>第一份</a>
                <a href='/personal/resume_edit/pid/122.htm'>第二份</a>
                <a href='/personal/resume_edit/pid/123.htm'>第三份</a>
                <a href='/personal/resume_edit/pid/124.htm'>第四份</a>
                """));
        for (int pid = 121; pid <= 124; pid++) {
            String url = WpinCollector.BASE_URL + "/personal/resume_edit/pid/" + pid + ".htm";
            String jobs = pid == 121 ? "运维工程师,国内电商运营" : "项目经理";
            when(page.evaluate(anyString(), eq(url))).thenReturn(htmlResponse(url, pid == 124 ? 503 : 200, intentPage(jobs)));
        }
        WpinPlatformFeedProvider provider = new WpinPlatformFeedProvider(browser);
        var partial = provider.detectExpectations(ScoringModels.PLATFORM_WPIN);
        assertEquals(PlatformExpectationModels.STATUS_SUCCESS, partial.status());
        assertFalse(partial.authoritativeComplete());
        assertEquals(4, partial.expectations().size());
        assertNull(partial.expectations().get(0).matchingFeedPath());
        assertTrue(partial.expectations().get(1).matchingFeedPath().endsWith("/gndsyy.htm"));

        String first = WpinCollector.BASE_URL + "/personal/resume_edit/pid/121.htm";
        String fourth = WpinCollector.BASE_URL + "/personal/resume_edit/pid/124.htm";
        when(page.evaluate(anyString(), eq(first))).thenReturn(htmlResponse(first, 200, intentPage("国内电商运营,运维工程师")));
        when(page.evaluate(anyString(), eq(fourth))).thenReturn(htmlResponse(fourth, 200, intentPage("项目经理")));
        var complete = provider.detectExpectations(ScoringModels.PLATFORM_WPIN);
        assertTrue(complete.authoritativeComplete());
        assertEquals(5, complete.expectations().size());
        assertEquals(partial.expectations().get(1), complete.expectations().get(0));
        assertEquals(partial.expectations().get(0), complete.expectations().get(1));
        assertEquals("wpin:124:项目经理:新加坡", complete.expectations().getLast().expectId());

        when(page.evaluate(anyString(), eq(fourth))).thenReturn(htmlResponse(fourth, 200, "<div id='positionJobintention'>维护中</div>"));
        assertFalse(provider.detectExpectations(ScoringModels.PLATFORM_WPIN).authoritativeComplete());
    }

    @Test
    void onlineResumeRequiresValidPagesAndAnActualResumeBody() {
        PlaywrightManager browser = mock(PlaywrightManager.class);
        Page page = mock(Page.class);
        stubAuthenticatedTab(browser, page);
        when(page.content()).thenReturn("<a href='/resume/resume-show-121.htm'>我的简历</a>");

        String resumeBody = "<p>求职意向：海外运维项目经理</p><p>工作经历：负责工业设备运维，熟悉设备安全检修与海外现场项目交接。"
                + "负责跨国团队的设备维护、备件管理、现场技术支持及定期培训计划。</p>";
        String validResume = "<div id='resume_show' class='panel'>" + resumeBody + "</div>";
        assertNull(WpinPlatformResumeProvider.parseResumeShowHtmlToMarkdown(resumeBody, "站点维护公告"));
        assertNull(WpinPlatformResumeProvider.parseResumeShowHtmlToMarkdown("<div class='mainbox'><p>站点维护中</p></div>" + resumeBody, "错误页"));
        assertNotNull(WpinPlatformResumeProvider.parseResumeShowHtmlToMarkdown(validResume, "我的简历"));

        String show = WpinCollector.BASE_URL + "/resume/resume-show-121.htm";
        String edit = WpinCollector.BASE_URL + "/personal/resume_edit/pid/121.htm";
        when(page.evaluate(anyString(), eq(show))).thenReturn(htmlResponse(show, 502, validResume));
        when(page.evaluate(anyString(), eq(edit))).thenReturn(htmlResponse(edit, 503, validResume));
        WpinPlatformResumeProvider provider = new WpinPlatformResumeProvider(browser);
        var failure = provider.fetchOnlineResume(ScoringModels.PLATFORM_WPIN);
        assertEquals(PlatformResumeModels.STATUS_ERROR, failure.status());
        assertNull(failure.rawText());

        when(page.evaluate(anyString(), eq(show))).thenReturn(htmlResponse(WpinCollector.BASE_URL + "/members/login.htm", 200, validResume));
        assertEquals(PlatformResumeModels.STATUS_NOT_LOGGED_IN, provider.fetchOnlineResume(ScoringModels.PLATFORM_WPIN).status());
        verify(browser).invalidateWpinLogin();

        when(page.evaluate(anyString(), eq(show))).thenReturn(htmlResponse(show, 200, validResume));
        assertEquals(PlatformResumeModels.STATUS_SUCCESS, provider.fetchOnlineResume(ScoringModels.PLATFORM_WPIN).status());
    }

    @Test
    void wpinMonitorSchedulerMarksLoginExpiredBroadcastsSseAndSkipsCommSyncOnManualRun() throws Exception {
        WpinService wpinService = mock(WpinService.class);
        when(wpinService.getConfig()).thenReturn(WpinConfigDto.builder().monitorEnabled(false).build());
        WpinCollector collector = mock(WpinCollector.class);
        when(collector.executeCollection(isNull(), eq(false), any(), any())).thenReturn(
                WpinCollector.CollectionResult.builder()
                        .scannedCount(0)
                        .newJobCount(0)
                        .detailFetchedCount(0)
                        .riskPaused(false)
                        .loginExpired(true)
                        .summaryMessage("外聘网登录态已失效，请重新登录后再启动采集。")
                        .build()
        );
        PlaywrightManager browser = mock(PlaywrightManager.class);
        when(browser.isLoggedIn(ScoringModels.PLATFORM_WPIN)).thenReturn(true);
        var commAutoSync = mock(com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler.class);
        var notificationRhythm = mock(com.zeqi.application.notification.service.NotificationRhythmService.class);

        WpinMonitorScheduler scheduler = new WpinMonitorScheduler(wpinService, collector);
        ReflectionTestUtils.setField(scheduler, "playwrightManager", browser);
        ReflectionTestUtils.setField(scheduler, "commAutoSyncScheduler", commAutoSync);
        ReflectionTestUtils.setField(scheduler, "notificationRhythmService", notificationRhythm);

        var terminalEvents = new java.util.concurrent.CopyOnWriteArrayList<com.zeqi.worker.dto.JobProgressMessage>();
        var statusSeenAtEvent = new AtomicReference<String>();
        scheduler.setDefaultProgressBroadcaster(msg -> {
            if ("login_expired".equals(msg.getType())) {
                var lastRun = (com.zeqi.worker.service.BossJobService.RunHistoryItem)
                        scheduler.getStatusSnapshot(false).get("lastRun");
                statusSeenAtEvent.set(lastRun != null ? lastRun.status() : null);
                terminalEvents.add(msg);
            }
        });

        assertTrue(scheduler.runNowAsync(null, "MANUAL", false));
        long deadline = System.currentTimeMillis() + 5000L;
        while (scheduler.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(scheduler.isRunning());
        assertEquals(1, terminalEvents.size(), "外聘网掉线必须广播 login_expired 终态 SSE");
        assertEquals("LOGIN_EXPIRED", statusSeenAtEvent.get(), "广播终态 SSE 时最近一次执行记录应已落为 LOGIN_EXPIRED");
        verify(commAutoSync, never()).notifyScanCompleted(anyString());
        verify(notificationRhythm, never()).onPlatformAlertAsync(anyString(), anyString(), anyString());
    }

    private static void stubAuthenticatedTab(PlaywrightManager browser, Page page) {
        stubNavigation(page);
        when(browser.isLoggedIn(ScoringModels.PLATFORM_WPIN)).thenReturn(true);
        when(browser.callWithReadOnlyTab(eq(ScoringModels.PLATFORM_WPIN), any())).thenAnswer(invocation -> {
            Function<Page, Object> action = invocation.getArgument(1);
            return action.apply(page);
        });
    }

    private static Map<String, Object> applyResponse(String url, int status, Map<String, Object> json) {
        return Map.of("ok", status == 200, "statusCode", status, "finalUrl", url, "text", "", "json", json);
    }

    private static Map<String, Object> htmlResponse(String url, int status, String html) {
        return Map.of("ok", status == 200, "statusCode", status, "finalUrl", url, "html", html);
    }

    private static String intentPage(String positions) {
        return "<div id='positionJobintention'><div class='items'><span data-sub='intention_jobs'>" + positions
                + "</span><span data-sub='district'>新加坡</span></div></div>";
    }

    private static void stubNavigation(Page page) {
        Response response = mock(Response.class);
        when(response.ok()).thenReturn(true);
        when(response.status()).thenReturn(200);
        AtomicReference<String> url = new AtomicReference<>(WpinCollector.BASE_URL);
        when(page.navigate(anyString(), any(Page.NavigateOptions.class))).thenAnswer(invocation -> {
            url.set(invocation.getArgument(0));
            return response;
        });
        when(page.url()).thenAnswer(invocation -> url.get());
    }

}
