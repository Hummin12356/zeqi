package com.zeqi.worker.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.mapper.BossConfigMapper;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.boss.Boss;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.utils.Bot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BossMonitorFeatureTest {

    @TempDir
    Path tempDir;

    @Test
    void migratesMonitorAndAutoGreetColumnsSafelyWithDefaults() throws Exception {
        SQLiteDataSource source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + tempDir.resolve("monitor_test.db"));
        BossService service = new BossService(null, null, null, null, null, source);

        try (var conn = source.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE boss_config (id INTEGER PRIMARY KEY, say_hi TEXT)");
            stmt.execute("INSERT INTO boss_config VALUES (1, '你好')");

            service.ensureRepeatChatColumn();
            try (var rs = stmt.executeQuery(
                    "SELECT auto_greet, monitor_enabled, monitor_interval_minutes, monitor_active_hours, monitor_max_scan, daily_greet_limit, "
                            + "monitor_detail_click_limit, monitor_daily_detail_limit, monitor_detail_cooldown_hours, monitor_rescan_grades, monitor_prefer_latest_sort "
                            + "FROM boss_config WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
                assertEquals(0, rs.getInt(2));
                assertEquals(30, rs.getInt(3));
                assertEquals("09:00-21:00", rs.getString(4));
                assertEquals(40, rs.getInt(5));
                assertEquals(30, rs.getInt(6));
                assertEquals(15, rs.getInt(7));
                assertEquals(150, rs.getInt(8));
                assertEquals(24, rs.getInt(9));
                assertEquals("S,A", rs.getString(10));
                assertEquals(0, rs.getInt(11));
            }

            // 重复迁移保持幂等，不覆盖用户修改
            stmt.execute("UPDATE boss_config SET auto_greet = 1, monitor_enabled = 1, monitor_interval_minutes = 45, daily_greet_limit = 50, "
                    + "monitor_detail_click_limit = 30, monitor_daily_detail_limit = 260, monitor_detail_cooldown_hours = 12, "
                    + "monitor_rescan_grades = 'S,A,B', monitor_prefer_latest_sort = 1 WHERE id = 1");
            service.ensureRepeatChatColumn();
            try (var rs = stmt.executeQuery(
                    "SELECT auto_greet, monitor_enabled, monitor_interval_minutes, daily_greet_limit, "
                            + "monitor_detail_click_limit, monitor_daily_detail_limit, monitor_detail_cooldown_hours, monitor_rescan_grades, monitor_prefer_latest_sort "
                            + "FROM boss_config WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertEquals(1, rs.getInt(2));
                assertEquals(45, rs.getInt(3));
                assertEquals(50, rs.getInt(4));
                assertEquals(30, rs.getInt(5));
                assertEquals(260, rs.getInt(6));
                assertEquals(12, rs.getInt(7));
                assertEquals("S,A,B", rs.getString(8));
                assertEquals(1, rs.getInt(9));
            }
        }
    }

    @Test
    void loadBossConfigAppliesSafeLowerBounds() {
        BossConfigMapper mapper = mock(BossConfigMapper.class);
        BossConfigEntity entity = new BossConfigEntity();
        entity.setAutoGreet(0);
        entity.setMonitorEnabled(1);
        entity.setMonitorIntervalMinutes(2); // 过小会被兜底到 10
        entity.setMonitorActiveHours("09:30-20:30");
        entity.setMonitorMaxScan(1); // 过小会被兜底到 5
        entity.setMonitorDetailClickLimit(0); // 过小会被兜底到 2
        entity.setMonitorDailyDetailLimit(-5); // 过小会被兜底到 2
        entity.setMonitorDetailCooldownHours(0); // 过小会被兜底到 1
        entity.setMonitorRescanGrades("b, s, a, invalid");
        entity.setMonitorPreferLatestSort(1);
        entity.setDailyGreetLimit(0); // 过小会被兜底到 1
        when(mapper.selectOne(any())).thenReturn(entity);

        BossService service = new BossService(null, null, mapper, null, null, null);
        BossConfig cfg = service.loadBossConfig();
        assertFalse(cfg.getAutoGreet());
        assertTrue(cfg.getMonitorEnabled());
        assertEquals(10, cfg.getMonitorIntervalMinutes());
        assertEquals("09:30-20:30", cfg.getMonitorActiveHours());
        assertEquals(5, cfg.getMonitorMaxScan());
        assertEquals(2, cfg.getMonitorDetailClickLimit());
        assertEquals(2, cfg.getMonitorDailyDetailLimit());
        assertEquals(1, cfg.getMonitorDetailCooldownHours());
        assertEquals(List.of("S", "A", "B"), cfg.getMonitorRescanGrades());
        assertTrue(cfg.getMonitorPreferLatestSort());
        assertEquals(1, cfg.getDailyGreetLimit());
    }

    @Test
    void rescanGradesAndRiskCooldownBudgetBehaveConsistently() {
        assertEquals(List.of("S", "A"), BossConfig.parseRescanGrades(null));
        assertEquals(List.of(), BossConfig.parseRescanGrades(""));
        assertEquals(List.of(), BossConfig.parseRescanGrades("NONE"));
        assertEquals(List.of("S", "A", "B"), BossConfig.parseRescanGrades("b, a, S, a"));
        assertEquals(List.of("S", "B"), BossConfig.parseRescanGrades("[\"b\", \"s\"]"));
        assertEquals(List.of("S", "A"), BossConfig.parseRescanGrades("unknown-token"));
        assertNull(BossConfig.normalizeRescanGradesForStorage(null));
        assertEquals("NONE", BossConfig.normalizeRescanGradesForStorage(""));
        assertEquals("S,A,B", BossConfig.normalizeRescanGradesForStorage("b,a,s"));

        assertEquals(15, BossJobService.resolveEffectivePerRunDetailLimit(15, false));
        assertEquals(7, BossJobService.resolveEffectivePerRunDetailLimit(15, true));
        assertEquals(20, BossJobService.resolveEffectivePerRunDetailLimit(40, true));
        assertEquals(5, BossJobService.resolveEffectivePerRunDetailLimit(8, true));
        assertEquals(3, BossJobService.resolveEffectivePerRunDetailLimit(3, true));
        assertEquals(0, BossJobService.resolveEffectivePerRunDetailLimit(0, true));
    }

    @Test
    void manualScanRejectsAChangedGreetingSwitchBeforeStartingAWorker() {
        PlaywrightManager browser = mock(PlaywrightManager.class);
        when(browser.getBossPage()).thenReturn(mock(com.microsoft.playwright.Page.class));
        when(browser.isLoggedIn("boss")).thenReturn(true);
        ConfigService configService = mock(ConfigService.class);
        BossConfig config = new BossConfig();
        config.setAutoGreet(true);
        when(configService.getBossConfig()).thenReturn(config);
        var service = new BossJobService(browser, configService, mock(BossService.class), mock(PlatformRiskCooldown.class), null, null, null);
        var scheduler = new BossMonitorScheduler(configService, null, service, browser);

        assertFalse(service.autoGreetingModeMatches(false));
        assertEquals(BossJobService.AUTO_GREETING_CHANGED, scheduler.triggerScanNow(null, null, false).get("message"));
        assertNull(service.executeMonitorScan(null, "MANUAL", null, false));
        assertEquals("FAILED", service.getLastRun().status());
        assertTrue(service.getLastRun().summaryMessage().contains(BossJobService.AUTO_GREETING_CHANGED));
    }

    @Test
    void forcedPureCollectionDisablesGreetingOnlyOnTheWorkerConfig() {
        PlaywrightManager browser = mock(PlaywrightManager.class);
        when(browser.getBossPage()).thenReturn(mock(com.microsoft.playwright.Page.class));
        when(browser.isLoggedIn("boss")).thenReturn(true);
        ConfigService configService = mock(ConfigService.class);
        when(configService.getBossConfig()).thenAnswer(call -> {
            var config = new BossConfig();
            config.setAutoGreet(true);
            return config;
        });
        var worker = mock(Boss.class);
        @SuppressWarnings("unchecked")
        var workers = (org.springframework.beans.factory.ObjectProvider<Boss>) mock(org.springframework.beans.factory.ObjectProvider.class);
        when(workers.getObject()).thenReturn(worker);
        var service = new BossJobService(browser, configService, mock(BossService.class),
                mock(PlatformRiskCooldown.class), workers, null, null);

        service.executeMonitorScan(null, "MANUAL", null, null, true);

        var runConfig = org.mockito.ArgumentCaptor.forClass(BossConfig.class);
        verify(worker).setConfig(runConfig.capture());
        assertFalse(runConfig.getValue().getAutoGreet());
        assertTrue(configService.getBossConfig().getAutoGreet());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void serviceRecordsRiskBeforeLoginExpiryAndEmitsTerminalLoginEventAfterHistory(boolean risk) {
        PlaywrightManager browser = mock(PlaywrightManager.class);
        when(browser.getBossPage()).thenReturn(mock(com.microsoft.playwright.Page.class));
        when(browser.isLoggedIn("boss")).thenReturn(true);
        var summary = new Boss.RunSummary(Boss.ExecutionMode.MONITOR_SCAN,
                3, 1, 0, 0, risk, false, List.of()).withLoginExpired(true);
        when(browser.callTrackingLoginExpiry(eq("boss"), any(), any())).thenReturn(summary);
        ConfigService configService = mock(ConfigService.class);
        when(configService.getBossConfig()).thenReturn(new BossConfig());
        @SuppressWarnings("unchecked")
        var workers = (org.springframework.beans.factory.ObjectProvider<Boss>) mock(org.springframework.beans.factory.ObjectProvider.class);
        when(workers.getObject()).thenReturn(mock(Boss.class));
        PlatformRiskCooldown cooldown = mock(PlatformRiskCooldown.class);
        var service = new BossJobService(browser, configService, mock(BossService.class),
                cooldown, workers, null, null);
        List<JobProgressMessage> events = new ArrayList<>();

        assertEquals(summary, service.executeMonitorScan(event -> {
            if ("login_expired".equals(event.getType())) {
                assertEquals("LOGIN_EXPIRED", service.getLastRun().status());
            }
            events.add(event);
        }, "MANUAL"));
        assertEquals(risk ? "RISK_PAUSED" : "LOGIN_EXPIRED", service.getLastRun().status());
        assertEquals(!risk, events.stream().anyMatch(event -> "login_expired".equals(event.getType())));
        if (risk) {
            verify(cooldown).recordPause(eq("boss"), any());
        } else {
            verify(cooldown, never()).recordPause(any(), any());
        }
        verify(browser, never()).trySyncRotatedCookies(any(), any());
    }

    @Test
    void schedulerDoesNotScheduleAnotherScanWhenBothRiskAndLoginExpiryAreReported() {
        PlaywrightManager browser = mock(PlaywrightManager.class);
        when(browser.ensureLoggedInOrWake("boss")).thenReturn(true);
        ConfigService configService = mock(ConfigService.class);
        BossConfig cfg = new BossConfig();
        cfg.setMonitorEnabled(true);
        when(configService.getBossConfig()).thenReturn(cfg);
        BossJobService service = mock(BossJobService.class);
        when(service.executeMonitorScan(any(), eq("MANUAL"))).thenReturn(
                new Boss.RunSummary(Boss.ExecutionMode.MONITOR_SCAN, 1, 1, 0, 0, true, false, List.of())
                        .withLoginExpired(true));
        BossMonitorScheduler scheduler = new BossMonitorScheduler(configService, mock(BossService.class), service, browser);
        scheduler.setNextScanAtForTest(LocalDateTime.now().plusMinutes(1));

        assertEquals(true, scheduler.triggerScanNow(null).get("success"));
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (ReflectionTestUtils.getField(scheduler, "nextScanAt") != null) {
                Thread.sleep(10);
            }
        });
        assertEquals(true, scheduler.getStatusSnapshot().get("pausedByRisk"));
    }

    @Test
    void bossStopKeepsTheBrowserSlotUntilTheCurrentRunExits() throws Exception {
        PlaywrightManager browser = mock(PlaywrightManager.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(browser).ensurePlatformReady("boss");
        BossService data = mock(BossService.class);
        when(data.getBossJobById(11L)).thenReturn(new BossJobDataEntity());
        var service = new BossJobService(browser, null, data, mock(PlatformRiskCooldown.class), null, null, null);
        var coordinator = new PlatformMonitorCoordinator();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "monitorCoordinator", coordinator);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var run = executor.submit(() -> service.executeMonitorScan(null, "SCHEDULED"));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                service.stopDelivery();
                assertTrue(service.isStopping());
                assertNull(service.executeMonitorScan(null));
                assertEquals(false, service.deliverSingleJob(11L).get("success"));
                assertFalse(coordinator.tryAcquireBrowserSlot("liepin"));
            } finally {
                release.countDown();
            }
            assertNull(run.get(5, TimeUnit.SECONDS));
        }
        assertFalse(service.isRunning());
        assertFalse(service.isStopping());
        assertTrue(coordinator.tryAcquireBrowserSlot("liepin"));
        verify(browser).ensurePlatformReady("boss");
    }

    @Test
    void activeHoursSupportsDaytimeCrossMidnightAndFallback() {
        assertTrue(BossMonitorScheduler.isWithinActiveHours("09:00-21:00", LocalTime.of(9, 0)));
        assertTrue(BossMonitorScheduler.isWithinActiveHours("09:00-21:00", LocalTime.of(15, 30)));
        assertTrue(BossMonitorScheduler.isWithinActiveHours("09:00-21:00", LocalTime.of(21, 0)));
        assertFalse(BossMonitorScheduler.isWithinActiveHours("09:00-21:00", LocalTime.of(8, 59)));
        assertFalse(BossMonitorScheduler.isWithinActiveHours("09:00-21:00", LocalTime.of(22, 0)));

        // 跨午夜
        assertTrue(BossMonitorScheduler.isWithinActiveHours("22:00-02:00", LocalTime.of(23, 30)));
        assertTrue(BossMonitorScheduler.isWithinActiveHours("22:00-02:00", LocalTime.of(1, 15)));
        assertFalse(BossMonitorScheduler.isWithinActiveHours("22:00-02:00", LocalTime.of(12, 0)));

        // 非法或空格式兜底允许
        assertTrue(BossMonitorScheduler.isWithinActiveHours("", LocalTime.of(3, 0)));
        assertTrue(BossMonitorScheduler.isWithinActiveHours("invalid", LocalTime.of(3, 0)));
    }

    @Test
    void computeNextDelayAppliesJitterAndMinimumInterval() {
        assertEquals(1530L, BossMonitorScheduler.computeNextDelaySeconds(30, 0.0)); // 30*60*0.85
        assertEquals(2070L, BossMonitorScheduler.computeNextDelaySeconds(30, 1.0)); // 30*60*1.15
        assertEquals(510L, BossMonitorScheduler.computeNextDelaySeconds(3, 0.0));   // clamp to 10m * 0.85
    }

    @Test
    void botBuildsValidJsonForSpecialCharsAndTruncatesLongMarkdown() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String raw = "包含\"双引号\"、\\反斜杠\n和换行符";
        JsonNode textNode = mapper.readTree(Bot.buildTextPayload(raw));
        assertEquals("text", textNode.get("msgtype").asText());
        assertEquals(raw, textNode.get("text").get("content").asText());

        String longMarkdown = "岗位信息测试".repeat(500);
        String payload = Bot.buildMarkdownPayload(longMarkdown);
        JsonNode mdNode = mapper.readTree(payload);
        assertEquals("markdown", mdNode.get("msgtype").asText());
        String content = mdNode.get("markdown").get("content").asText();
        assertTrue(content.getBytes(StandardCharsets.UTF_8).length <= 3900);
        assertTrue(content.contains("截断"));
    }

    @Test
    void monitorStatusMergesUnifiedRunHistoryAcrossFullDeliveryAndMonitorScan() {
        ConfigService configService = mock(ConfigService.class);
        BossConfig cfg = new BossConfig();
        cfg.setAutoGreet(false);
        cfg.setMonitorEnabled(true);
        cfg.setMonitorIntervalMinutes(30);
        cfg.setMonitorMaxScan(40);
        cfg.setMonitorDetailClickLimit(25);
        cfg.setMonitorDailyDetailLimit(220);
        cfg.setMonitorDetailCooldownHours(12);
        cfg.setMonitorRescanGrades(List.of("S", "A", "B"));
        cfg.setMonitorPreferLatestSort(true);
        cfg.setDailyGreetLimit(25);
        when(configService.getBossConfig()).thenReturn(cfg);

        BossService bossService = mock(BossService.class);
        when(bossService.countTodayDeliveredJobs()).thenReturn(2);
        when(bossService.countTodayDetailFetches()).thenReturn(19);

        PlaywrightManager pm = mock(PlaywrightManager.class);
        when(pm.isLoggedIn("boss")).thenReturn(true);

        BossJobService jobService = new BossJobService(pm, configService, bossService, mock(PlatformRiskCooldown.class), null, null, null);
        jobService.recordRunHistory(new BossJobService.RunHistoryItem(
                "MONITOR_SCAN", "SCHEDULED", "COMPLETED",
                "2026-11-25 22:00:00", "2026-11-25 22:01:12", 72L,
                40, 5, 3, 0, "增量快扫完成：扫描 40 条，新发现 5 条"
        ));
        jobService.recordRunHistory(new BossJobService.RunHistoryItem(
                "FULL_DELIVERY", "MANUAL", "COMPLETED",
                "2026-11-25 23:10:00", "2026-11-25 23:13:20", 200L,
                120, 18, 10, 0, "全量采集完成：扫描 120 条，新发现 18 条"
        ));

        BossMonitorScheduler scheduler = new BossMonitorScheduler(configService, bossService, jobService, pm);
        Map<String, Object> snap = scheduler.getStatusSnapshot();

        assertEquals("2026-11-25 23:13:20", snap.get("lastScanAt"), "全量采集结果也应同步为最新一次扫描记录");
        assertEquals(120, snap.get("lastScannedCount"));
        assertEquals(18, snap.get("lastNewJobCount"));
        assertEquals(40, snap.get("monitorMaxScan"));
        assertEquals(19, snap.get("todayDetailFetchCount"));
        assertEquals(25, snap.get("monitorDetailClickLimit"));
        assertEquals(220, snap.get("monitorDailyDetailLimit"));
        assertEquals(12, snap.get("monitorDetailCooldownHours"));
        assertEquals(List.of("S", "A", "B"), snap.get("monitorRescanGrades"));
        assertEquals(true, snap.get("monitorPreferLatestSort"));
        assertEquals("IDLE", snap.get("currentTaskMode"));

        BossJobService.RunHistoryItem lastRun = (BossJobService.RunHistoryItem) snap.get("lastRun");
        assertNotNull(lastRun);
        assertEquals("FULL_DELIVERY", lastRun.mode());
        assertEquals(200L, lastRun.durationSeconds());

        @SuppressWarnings("unchecked")
        List<BossJobService.RunHistoryItem> recent = (List<BossJobService.RunHistoryItem>) snap.get("recentRuns");
        assertEquals(2, recent.size());
        assertEquals("FULL_DELIVERY", recent.get(0).mode());
        assertEquals("MONITOR_SCAN", recent.get(1).mode());
    }

    @Test
    void scheduledTickWakesSavedBossSessionInsteadOfSkippingAsLoggedOut() throws Exception {
        ConfigService configService = mock(ConfigService.class);
        BossConfig cfg = new BossConfig();
        cfg.setMonitorEnabled(true);
        cfg.setMonitorActiveHours("00:00-23:59");
        cfg.setMonitorIntervalMinutes(30);
        when(configService.getBossConfig()).thenReturn(cfg);

        BossService bossService = mock(BossService.class);
        BossJobService jobService = mock(BossJobService.class);
        when(jobService.isRunning()).thenReturn(false);

        CountDownLatch scanStarted = new CountDownLatch(1);
        when(jobService.executeMonitorScan(any(), eq("SCHEDULED"))).thenAnswer(inv -> {
            scanStarted.countDown();
            return null;
        });

        PlaywrightManager pm = mock(PlaywrightManager.class);
        when(pm.isLoggedIn("boss")).thenReturn(false);
        when(pm.ensureLoggedInOrWake("boss")).thenReturn(true);

        BossMonitorScheduler scheduler = new BossMonitorScheduler(configService, bossService, jobService, pm);
        scheduler.setNextScanAtForTest(LocalDateTime.now().minusSeconds(5));

        scheduler.tick();

        verify(pm).ensureLoggedInOrWake("boss");
        assertTrue(scanStarted.await(3, TimeUnit.SECONDS), "重启后存在已保存会话时，定时监控应自动唤醒并执行扫描");
    }
}
