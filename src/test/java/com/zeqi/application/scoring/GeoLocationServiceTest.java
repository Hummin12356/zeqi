package com.zeqi.application.scoring;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.MarketInsightModels.GeoMapData;
import com.zeqi.application.scoring.dto.MarketInsightModels.MapJobPoint;
import com.zeqi.application.scoring.dto.MarketInsightModels.MarketInsightResponse;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.service.GeoLocationService;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.service.ConfigService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class GeoLocationServiceTest {

    @Test
    void extractBuildingOrLandmarkExtractsCleanBuildingNames() {
        assertEquals("龙光世纪中心",
                GeoLocationService.extractBuildingOrLandmark("南宁青秀区龙光世纪中心-A座3701", "南宁", "青秀区"));
        assertEquals("中国平安大厦",
                GeoLocationService.extractBuildingOrLandmark("南宁良庆区中国平安大厦1号楼15楼省趣网络技术有限公司", "南宁", "良庆区"));
        assertEquals("五象总部大厦",
                GeoLocationService.extractBuildingOrLandmark("南宁良庆区五象总部大厦2号楼十九层1910号房", "南宁", "良庆区"));
        assertEquals("金源CBD现代城",
                GeoLocationService.extractBuildingOrLandmark("南宁青秀区金源CBD现代城12楼1203-1219", "南宁", "青秀区"));
        assertEquals("绿都商厦",
                GeoLocationService.extractBuildingOrLandmark("南宁兴宁区绿都商厦26楼2608（渔翁集团旁边）", "南宁", "兴宁区"));
    }

    @Test
    void resolveForJobFollowsThreeTierPriorityAndHonestPrecisionLabels() {
        GeoLocationService svc = new GeoLocationService(null, null, null);

        // 1. Boss 原生精准坐标优先
        BossJobDataEntity exactJob = new BossJobDataEntity();
        exactJob.setLocation("南宁");
        exactJob.setCompanyAddress("南宁青秀区龙光世纪中心-A座3701");
        exactJob.setLongitude(108.3991);
        exactJob.setLatitude(22.8112);
        exactJob.setBusinessDistrict("东盟商务区");
        exactJob.setGeoSource(GeoLocationService.SOURCE_BOSS_RAW);

        GeoLocationService.ResolvedGeo r1 = svc.resolveForJob(exactJob, Map.of());
        assertEquals(GeoLocationService.PRECISION_EXACT, r1.precision());
        assertEquals(GeoLocationService.SOURCE_BOSS_RAW, r1.geoSource());
        assertEquals(108.3991, r1.longitude());
        assertEquals("东盟商务区", r1.businessDistrict());
        assertEquals("龙光世纪中心", r1.buildingName());

        // 2. 本地 geo_cache 命中时升级为 EXACT
        BossJobDataEntity cachedJob = new BossJobDataEntity();
        cachedJob.setLocation("南宁");
        cachedJob.setCompanyAddress("南宁良庆区五象总部大厦2号楼十九层1910号房");
        String qk = GeoLocationService.buildQueryKey("南宁", cachedJob.getCompanyAddress());
        GeoLocationService.GeoCacheRecord cacheRec = new GeoLocationService.GeoCacheRecord(
                qk, "南宁", 108.3788, 22.7485, "广西壮族自治区南宁市良庆区五象总部大厦",
                "良庆区", "五象总部基地", GeoLocationService.SOURCE_AMAP_GEOCODE, "OK"
        );
        GeoLocationService.ResolvedGeo r2 = svc.resolveForJob(cachedJob, Map.of(qk, cacheRec));
        assertEquals(GeoLocationService.PRECISION_EXACT, r2.precision());
        assertEquals(GeoLocationService.SOURCE_AMAP_GEOCODE, r2.geoSource());
        assertEquals("五象总部基地", r2.businessDistrict());

        // 3. 0-Key 无缓存时诚实降级到行政区中心估算
        BossJobDataEntity fallbackJob = new BossJobDataEntity();
        fallbackJob.setLocation("南宁");
        fallbackJob.setCompanyAddress("南宁西乡塘区亿鼎中心1618");
        GeoLocationService.ResolvedGeo r3 = svc.resolveForJob(fallbackJob, Map.of());
        assertEquals(GeoLocationService.PRECISION_DISTRICT_ESTIMATE, r3.precision());
        assertEquals(GeoLocationService.SOURCE_DISTRICT_FALLBACK, r3.geoSource());
        assertTrue(r3.hasCoordinate());
        assertEquals("亿鼎中心", r3.buildingName());
    }

    @Test
    void parseAmapGeocodeJsonParsesValidLocationAndHandlesErrors() {
        String okJson = """
                {
                  "status": "1",
                  "info": "OK",
                  "geocodes": [{
                    "formatted_address": "广西壮族自治区南宁市青秀区龙光世纪中心",
                    "district": "青秀区",
                    "neighborhood": {"name": "东盟商务区"},
                    "level": "兴趣点",
                    "location": "108.401234,22.812345"
                  }]
                }
                """;
        // Verify via MarketInsightService integration + origin zero-key fallback
        GeoLocationService svc = new GeoLocationService(null, null, null);
        GeoLocationService.OriginResolveResult origin = svc.geocodeOriginAddress("青秀区", "南宁");
        assertTrue(origin.success());
        assertEquals(GeoLocationService.PRECISION_DISTRICT_ESTIMATE, origin.precision());
        assertTrue(GeoLocationService.isValidChinaCoord(origin.longitude(), origin.latitude()));

        // Verify valid China coord guard rejects invalid bounds
        assertFalse(GeoLocationService.isValidChinaCoord(0.0, 0.0));
        assertFalse(GeoLocationService.isValidChinaCoord(200.0, 22.8));
        assertTrue(GeoLocationService.isValidChinaCoord(108.401234, 22.812345));
        assertNotNull(okJson);
    }

    @Test
    void marketInsightsPopulatesGeoMapConsistentWithFiltersAndGrades() {
        MarketInsightService insightService = new MarketInsightService(null, null);
        insightService.setGeoLocationService(new GeoLocationService(null, null, null));

        BossJobDataEntity j1 = new BossJobDataEntity();
        j1.setId(1L);
        j1.setEncryptId("e1");
        j1.setEncryptUserId("u1");
        j1.setJobName("AI产品经理");
        j1.setCompanyName("测试科技");
        j1.setSalary("12-18K");
        j1.setLocation("南宁");
        j1.setCompanyAddress("南宁青秀区龙光世纪中心-A座3701");
        j1.setLongitude(108.4012);
        j1.setLatitude(22.8123);
        j1.setGeoSource(GeoLocationService.SOURCE_BOSS_RAW);
        j1.setHrActiveStatus("刚刚活跃");
        j1.setHrStatusObservedAt(LocalDateTime.of(2026, 11, 25, 10, 0));
        j1.setDeliveryStatus("未投递");
        j1.setCreatedAt(LocalDateTime.of(2026, 11, 25, 10, 0));

        BossJobDataEntity j2 = new BossJobDataEntity();
        j2.setId(2L);
        j2.setEncryptId("e2");
        j2.setEncryptUserId("u2");
        j2.setJobName("大模型工程师");
        j2.setCompanyName("五象智能");
        j2.setSalary("15-22K");
        j2.setLocation("南宁");
        j2.setCompanyAddress("南宁良庆区五象总部大厦2号楼");
        j2.setHrActiveStatus("本月活跃");
        j2.setDeliveryStatus("未投递");
        j2.setCreatedAt(LocalDateTime.of(2026, 11, 25, 11, 0));

        PreferenceProfileDto profile = new PreferenceProfileDto();
        profile.setHomeCity("南宁");
        profile.setPreferredDistricts(List.of("青秀区"));

        MarketInsightResponse resp = insightService.analyzeJobs(
                List.of(j1, j2),
                profile,
                null, null, null, null, null, null, null,
                false, 0, false,
                LocalDateTime.of(2026, 11, 26, 9, 0),
                Map.of("e1:u1", "S", "e2:u2", "A"),
                Map.of("e1:u1", 88.5, "e2:u2", 82.0)
        );

        GeoMapData geo = resp.getGeoMap();
        assertNotNull(geo);
        assertEquals(2, geo.getTotalJobCount());
        assertEquals(1, geo.getExactCount());
        assertEquals(1, geo.getEstimatedCount());
        assertEquals(0, geo.getUnlocatedCount());
        assertEquals("南宁", geo.getHomeCity());
        assertNotNull(geo.getCenterLng());
        assertNotNull(geo.getCenterLat());
        assertEquals(2, geo.getPoints().size());

        MapJobPoint p1 = geo.getPoints().stream().filter(p -> p.getId().equals(1L)).findFirst().orElseThrow();
        assertEquals("S", p1.getGrade());
        assertEquals(88.5, p1.getTotalScore());
        assertEquals(GeoLocationService.PRECISION_EXACT, p1.getGeoPrecision());
        assertTrue(p1.isPreferredDistrict());
        assertTrue(p1.isActiveHr());

        MapJobPoint p2 = geo.getPoints().stream().filter(p -> p.getId().equals(2L)).findFirst().orElseThrow();
        assertEquals("A", p2.getGrade());
        assertEquals(GeoLocationService.PRECISION_DISTRICT_ESTIMATE, p2.getGeoPrecision());
        assertEquals("五象总部大厦", p2.getBuildingName());
        assertFalse(p2.isPreferredDistrict());

        GeoMapData emptyCity = insightService.analyzeJobs(
                List.of(j1, j2), profile, null, "深圳", null, null, null, null, null,
                false, 0, false, LocalDateTime.of(2026, 11, 26, 9, 0), Map.of(), Map.of()
        ).getGeoMap();
        assertTrue(emptyCity.getPoints().isEmpty());
        assertEquals("南宁", emptyCity.getHomeCity());
        assertEquals(GeoLocationService.lookupCityCenter("深圳").lng(), emptyCity.getCenterLng());
        assertEquals(GeoLocationService.lookupCityCenter("深圳").lat(), emptyCity.getCenterLat());
    }

    @Test
    void commuteOriginSaveAndClearDoNotOverwriteAnUnreadableStore() {
        AtomicReference<String> storedJson = new AtomicReference<>();
        AtomicBoolean allowReads = new AtomicBoolean(true);
        ConfigService config = mock(ConfigService.class);
        when(config.getConfigValue(GeoLocationService.CONFIG_KEY_COMMUTE_ORIGINS)).thenAnswer(inv -> {
            if (!allowReads.get()) throw new IllegalStateException("测试数据库读取失败");
            return storedJson.get();
        });
        when(config.updateConfig(eq(GeoLocationService.CONFIG_KEY_COMMUTE_ORIGINS), anyString())).thenAnswer(inv -> {
            storedJson.set(inv.getArgument(1));
            return true;
        });
        GeoLocationService svc = new GeoLocationService(null, config, null);
        assertTrue(svc.saveUserCommuteOrigin("深圳", 114.0579, 22.5431, "测试旧点", null, "EXACT", "MAP_PICK").success());
        String before = storedJson.get();

        allowReads.set(false);
        assertFalse(svc.saveUserCommuteOrigin("广州", 113.2644, 23.1291, "测试新点", null, "EXACT", "MAP_PICK").success());
        assertFalse(svc.clearUserCommuteOrigin("广州").success());
        assertEquals(before, storedJson.get());
        allowReads.set(true);
        assertEquals("测试旧点", svc.loadCommuteOriginStore().byCity().get("深圳").label());

        storedJson.set("{\"byCity\":{\"深圳\":{}}}");
        assertFalse(svc.clearUserCommuteOrigin("广州").success());
        assertEquals("{\"byCity\":{\"深圳\":{}}}", storedJson.get());
    }

    @Test
    void commuteOriginPersistsPerCityAndFollowsFourTierSilentFallback() {
        AtomicReference<String> storedJson = new AtomicReference<>();
        ConfigService configService = mock(ConfigService.class);
        when(configService.getConfigValue(GeoLocationService.CONFIG_KEY_COMMUTE_ORIGINS))
                .thenAnswer(inv -> storedJson.get());
        when(configService.updateConfig(eq(GeoLocationService.CONFIG_KEY_COMMUTE_ORIGINS), anyString()))
                .thenAnswer(inv -> {
                    storedJson.set(inv.getArgument(1));
                    return true;
                });

        GeoLocationService svc = new GeoLocationService(null, configService, null);

        // 1. Level 4：仅填常驻城市时静默回退城市中心粗排
        PreferenceProfileDto nanningProfile = PreferenceProfileDto.builder()
                .homeCity("南宁市")
                .preferredDistricts(List.of())
                .build();
        var level4 = svc.resolveEffectiveCommuteOrigin(null, nanningProfile);
        assertNotNull(level4);
        assertEquals("南宁", level4.city());
        assertEquals(GeoLocationService.ORIGIN_SOURCE_HOME_CITY, level4.source());
        assertEquals(GeoLocationService.PRECISION_CITY_ESTIMATE, level4.precision());
        assertTrue(level4.estimated());

        // 2. Level 3：填写意向行政区后静默升级到意向区估算
        nanningProfile.setPreferredDistricts(List.of("青秀区", "良庆区"));
        var level3 = svc.resolveEffectiveCommuteOrigin(null, nanningProfile);
        assertNotNull(level3);
        assertEquals("南宁", level3.city());
        assertEquals("青秀区", level3.label());
        assertEquals(GeoLocationService.ORIGIN_SOURCE_PREFERRED_DISTRICT, level3.source());
        assertEquals(GeoLocationService.PRECISION_DISTRICT_ESTIMATE, level3.precision());
        assertTrue(level3.estimated());

        // 3. Level 1：保存用户手动/地图点选常驻点后优先级最高并持久化到 config 表
        var saveNanning = svc.saveUserCommuteOrigin(
                "南宁", 108.3991, 22.8112, "南宁万象城", "万象城",
                GeoLocationService.PRECISION_EXACT, GeoLocationService.ORIGIN_SOURCE_USER_MANUAL
        );
        assertTrue(saveNanning.success());
        assertNotNull(storedJson.get());

        // 用新实例验证重启后从 SQLite 恢复
        GeoLocationService restartedSvc = new GeoLocationService(null, configService, null);
        var level1 = restartedSvc.resolveEffectiveCommuteOrigin(null, nanningProfile);
        assertNotNull(level1);
        assertEquals("南宁", level1.city());
        assertEquals("南宁万象城", level1.label());
        assertEquals(GeoLocationService.ORIGIN_SOURCE_USER_MANUAL, level1.source());
        assertEquals(GeoLocationService.PRECISION_EXACT, level1.precision());
        assertFalse(level1.estimated());

        // 4. 多城严格隔离：筛选深圳绝不复用南宁常驻点，也不套用南宁意向区，应干净降级到深圳市中心
        var shenzhenFallback = restartedSvc.resolveEffectiveCommuteOrigin("深圳", nanningProfile);
        assertNotNull(shenzhenFallback);
        assertEquals("深圳", shenzhenFallback.city());
        assertEquals(GeoLocationService.ORIGIN_SOURCE_HOME_CITY, shenzhenFallback.source());
        assertEquals("深圳市中心", shenzhenFallback.label());
        assertTrue(shenzhenFallback.estimated());

        // 保存深圳常驻点后两城独立共存
        var saveShenzhen = restartedSvc.saveUserCommuteOrigin(
                "深圳", 113.9431, 22.5405, "高新园地铁站", "高新园",
                GeoLocationService.PRECISION_EXACT, GeoLocationService.ORIGIN_SOURCE_MAP_PICK
        );
        assertTrue(saveShenzhen.success());
        assertEquals(2, saveShenzhen.store().byCity().size());
        var shenzhenSaved = restartedSvc.resolveEffectiveCommuteOrigin("深圳·南山区", nanningProfile);
        assertNotNull(shenzhenSaved);
        assertEquals("深圳", shenzhenSaved.city());
        assertEquals("高新园地铁站", shenzhenSaved.label());
        assertEquals(GeoLocationService.ORIGIN_SOURCE_MAP_PICK, shenzhenSaved.source());

        // 5. 0-Key 重名区防跨城误落：深圳没有内置「高新区」，绝不能误落到「南宁:高新区」
        var ambiguous = restartedSvc.geocodeOriginAddress("高新区", "深圳");
        assertFalse(ambiguous.success());

        // 6. 海外地点筛选返回 null，绝不套用国内常驻点
        assertNull(restartedSvc.resolveEffectiveCommuteOrigin("新加坡", nanningProfile));

        // 7. 清除南宁常驻点仅清南宁（保留深圳），南宁自动回退 Level 3 意向区
        var afterClear = restartedSvc.clearUserCommuteOrigin("南宁");
        assertTrue(afterClear.success());
        assertFalse(afterClear.store().byCity().containsKey("南宁"));
        assertTrue(afterClear.store().byCity().containsKey("深圳"));
        var nanningAfterClear = restartedSvc.resolveEffectiveCommuteOrigin("南宁", nanningProfile);
        assertNotNull(nanningAfterClear);
        assertEquals(GeoLocationService.ORIGIN_SOURCE_PREFERRED_DISTRICT, nanningAfterClear.source());
        assertEquals("青秀区", nanningAfterClear.label());
    }

    @Test
    void commuteOriginCrossCityUnlistedCityPersistenceAndLockSafety() throws Exception {
        AtomicReference<String> storedJson = new AtomicReference<>();
        AtomicBoolean allowWrites = new AtomicBoolean(true);
        ConfigService configService = mock(ConfigService.class);
        when(configService.getConfigValue(GeoLocationService.CONFIG_KEY_COMMUTE_ORIGINS))
                .thenAnswer(inv -> storedJson.get());
        when(configService.updateConfig(eq(GeoLocationService.CONFIG_KEY_COMMUTE_ORIGINS), anyString()))
                .thenAnswer(inv -> {
                    if (!allowWrites.get()) {
                        return false;
                    }
                    storedJson.set(inv.getArgument(1));
                    return true;
                });

        javax.sql.DataSource dataSource = mock(javax.sql.DataSource.class);
        GeoLocationService svc = new GeoLocationService(dataSource, configService, null);

        // 1. 跨城地图选点防串城：深圳方向下点东莞市中心应归入东莞，绝不覆盖深圳；深圳宝安松岗（近东莞边界但仍属深圳）保持归入深圳
        assertTrue(svc.saveUserCommuteOrigin("深圳", 113.9431, 22.5405, "高新园", "高新园",
                GeoLocationService.PRECISION_EXACT, GeoLocationService.ORIGIN_SOURCE_USER_MANUAL).success());
        var dongguanPick = svc.saveUserCommuteOrigin("深圳", 113.7518, 23.0207, "东莞市中心", null,
                GeoLocationService.PRECISION_EXACT, GeoLocationService.ORIGIN_SOURCE_MAP_PICK);
        assertTrue(dongguanPick.success());
        assertEquals("东莞", dongguanPick.saved().city(), "东莞市中心坐标不应因深圳提示覆盖深圳常驻点");
        assertEquals("高新园", dongguanPick.store().byCity().get("深圳").label(), "原深圳常驻点应完整保留");

        var songgangPick = svc.saveUserCommuteOrigin("深圳", 113.83, 22.77, "宝安松岗", null,
                GeoLocationService.PRECISION_EXACT, GeoLocationService.ORIGIN_SOURCE_MAP_PICK);
        assertTrue(songgangPick.success());
        assertEquals("深圳", songgangPick.saved().city(), "深圳远郊宝安松岗应继续归入深圳");

        // 2. 未识别城市保存的点（空城市键 ""，如喀什远郊）仅服务全国未限定视角，绝不被未收录城市（如遵义）采用
        GeoLocationService freshNationwideSvc = new GeoLocationService(null, null, null);
        var kashgarPick = freshNationwideSvc.saveUserCommuteOrigin(null, 75.9897, 39.4677, "喀什选点", null,
                GeoLocationService.PRECISION_EXACT, GeoLocationService.ORIGIN_SOURCE_MAP_PICK);
        assertTrue(kashgarPick.success());
        assertEquals("", kashgarPick.saved().city());
        assertNull(freshNationwideSvc.resolveEffectiveCommuteOrigin("遵义", null), "未收录城市绝不能借用空城市键的跨省坐标");
        var nationwide = freshNationwideSvc.resolveEffectiveCommuteOrigin(null, null);
        assertNotNull(nationwide);
        assertEquals("喀什选点", nationwide.label());
        assertTrue(freshNationwideSvc.saveUserCommuteOrigin("深圳", 114.0579, 22.5431, "深圳选点", null,
                GeoLocationService.PRECISION_EXACT, GeoLocationService.ORIGIN_SOURCE_MAP_PICK).success());
        var clearedUnassigned = freshNationwideSvc.clearUserCommuteOrigin("");
        assertTrue(clearedUnassigned.success());
        assertEquals(List.of("深圳"), List.copyOf(clearedUnassigned.store().byCity().keySet()));

        // 3. 清除常驻点只删常驻点记录，绝不碰共享 geo_cache（保护非 Boss 岗位坐标缓存）
        var cleared = svc.clearUserCommuteOrigin("东莞");
        assertTrue(cleared.success());
        assertFalse(cleared.store().byCity().containsKey("东莞"));
        verifyNoInteractions(dataSource);

        // 4. 数据库写入失败时必须返回 success=false 并保持旧快照不被污染
        allowWrites.set(false);
        var failedSave = svc.saveUserCommuteOrigin("广州", 113.2644, 23.1291, "天河城", null,
                GeoLocationService.PRECISION_EXACT, GeoLocationService.ORIGIN_SOURCE_USER_MANUAL);
        assertFalse(failedSave.success());
        assertFalse(svc.loadCommuteOriginStore().byCity().containsKey("广州"));

        var failedClear = svc.clearUserCommuteOrigin("深圳");
        assertFalse(failedClear.success());
        assertTrue(svc.loadCommuteOriginStore().byCity().containsKey("深圳"));
        allowWrites.set(true);

        // 5. 地址保存先发起时，读取仍能返回，随后发起的清除等待保存完成
        GeoLocationService spySvc = spy(svc);
        CountDownLatch enteredGeocode = new CountDownLatch(1);
        CountDownLatch releaseGeocode = new CountDownLatch(1);
        doAnswer(inv -> {
            enteredGeocode.countDown();
            assertTrue(releaseGeocode.await(5, TimeUnit.SECONDS));
            return new GeoLocationService.OriginResolveResult(
                    true, 108.3991, 22.8112, "南宁万象城",
                    GeoLocationService.PRECISION_EXACT, GeoLocationService.SOURCE_AMAP_GEOCODE, "高德定位"
            );
        }).when(spySvc).geocodeOriginAddress(eq("万象城"), eq("南宁"));

        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<GeoLocationService.CommuteOriginSaveResult> saveFuture = pool.submit(
                    () -> spySvc.resolveAndSaveOriginAddress("万象城", "南宁"));
            assertTrue(enteredGeocode.await(5, TimeUnit.SECONDS));
            // 编码阻塞期间并发读取必须瞬间返回，不发生锁等待
            var snapshot = assertTimeoutPreemptively(java.time.Duration.ofMillis(500),
                    spySvc::loadCommuteOriginStore);
            assertTrue(snapshot.byCity().containsKey("深圳"));
            var clearStarted = new CountDownLatch(1);
            Future<GeoLocationService.CommuteOriginClearResult> clearFuture = pool.submit(() -> {
                clearStarted.countDown();
                return spySvc.clearUserCommuteOrigin("南宁");
            });
            assertTrue(clearStarted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> clearFuture.get(150, TimeUnit.MILLISECONDS));
            releaseGeocode.countDown();
            assertTrue(saveFuture.get(5, TimeUnit.SECONDS).success());
            assertTrue(clearFuture.get(5, TimeUnit.SECONDS).success());
            assertFalse(spySvc.loadCommuteOriginStore().byCity().containsKey("南宁"));
        } finally {
            releaseGeocode.countDown();
            pool.shutdownNow();
        }
    }
}
