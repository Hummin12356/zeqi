package com.zeqi.application.scoring.service;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 岗位地理坐标与商圈解析服务（方案 C：双模渐进式 + 0-Key 保底 + 高德 Web 服务 Key 缓存增强）。
 * <p>
 * 坐标解析优先级：
 * 1. Boss 采集原生坐标（boss_data.longitude/latitude, geo_source=BOSS_RAW）或已回填的高德坐标（AMAP_GEOCODE）；
 * 2. 本地 SQLite geo_cache 持久化缓存命中（同一地址只调一次高德，永久复用）；
 * 3. 0-Key 内置国内主要城市及主城区 GCJ-02 中心坐标兜底（诚实标记 DISTRICT_ESTIMATE / CITY_ESTIMATE，绝不冒充楼栋精确定位）。
 * <p>
 * 关键工程约束：
 * - 普通大盘读取（resolveForJob）绝对不发任何外网请求，保证看板查询毫秒级响应；
 * - 只有用户主动点击「补全历史坐标」或输入常驻地检索时，才会在已配置 AMAP_WEB_KEY 的前提下请求高德 API 并永久落库缓存。
 */
@Slf4j
@Service
public class GeoLocationService {

    public static final String CONFIG_KEY_AMAP_WEB_KEY = "AMAP_WEB_KEY";
    public static final String CONFIG_KEY_COMMUTE_ORIGINS = "USER_COMMUTE_ORIGINS_JSON";

    public static final String PRECISION_EXACT = "EXACT";
    public static final String PRECISION_DISTRICT_ESTIMATE = "DISTRICT_ESTIMATE";
    public static final String PRECISION_CITY_ESTIMATE = "CITY_ESTIMATE";
    public static final String PRECISION_NONE = "NONE";

    public static final String SOURCE_BOSS_RAW = "BOSS_RAW";
    public static final String SOURCE_AMAP_GEOCODE = "AMAP_GEOCODE";
    public static final String SOURCE_AMAP_ESTIMATED = "AMAP_ESTIMATED";
    public static final String SOURCE_DISTRICT_FALLBACK = "DISTRICT_FALLBACK";
    public static final String SOURCE_CITY_FALLBACK = "CITY_FALLBACK";

    public static final String ORIGIN_SOURCE_USER_MANUAL = "USER_MANUAL";
    public static final String ORIGIN_SOURCE_MAP_PICK = "MAP_PICK";
    public static final String ORIGIN_SOURCE_PREFERRED_DISTRICT = "PREFERRED_DISTRICT";
    public static final String ORIGIN_SOURCE_HOME_CITY = "HOME_CITY";

    private static final double NEAREST_CITY_MAX_KM = 120.0;
    private static final double CROSS_CITY_OVERRIDE_MIN_KM = 35.0;
    private static final Set<String> WILDCARD_CITIES = Set.of(
            "全国", "不限", "全部", "不限城市", "海外", "远程", "线上", "其他", "未知"
    );

    private static final String AMAP_GEOCODE_URL = "https://restapi.amap.com/v3/geocode/geo";

    private static final Pattern PARENS_TAIL_PATTERN = Pattern.compile("[（(][^）)]*(?:旁边|对面|附近|隔壁|楼下|入口|出口)[^）)]*[）)]");
    private static final Pattern BUILDING_TAIL_CUT_PATTERN = Pattern.compile(
            "(?:[-—\\s]*[A-Za-z0-9一二三四五六七八九十]+(?:号楼|栋|座|单元|期|区))?(?:\\d+|[一二三四五六七八九十百]+)(?:楼|层|F|f|室|号房|房|号).*$"
    );
    private static final Pattern BUILDING_BLOCK_CUT_PATTERN = Pattern.compile(
            "[-—\\s]*[A-Za-z]\\d*(?:座|栋|号楼|幢)(?:[-—\\s]*\\d+.*)?$"
    );
    private static final Pattern BUILDING_CORE_PATTERN = Pattern.compile(
            "([\\u4e00-\\u9fa5A-Za-z0-9（）()]{2,20}?(?:国际中心|世纪中心|总部基地|总部大厦|商务中心|金融中心|科技大厦|科技园|产业园|软件园|创意园|数智公园|创业园|信息港|现代城|航洋城|万象城|万达广场|商业广场|购物中心|广场|大厦|中心|大楼|商厦|写字楼|园区|基地|城|谷|港|汇|湾|阁))"
    );
    private static final Pattern CITY_SPLIT_PATTERN = Pattern.compile("[·•・/|\\s,，-]+");

    public record GeoPoint(double lng, double lat) {}

    public record GeoCacheRecord(
            String queryKey,
            String cityHint,
            Double longitude,
            Double latitude,
            String formattedAddress,
            String district,
            String businessDistrict,
            String geoSource,
            String status
    ) {}

    public record ResolvedGeo(
            Double longitude,
            Double latitude,
            String precision,
            String geoSource,
            String businessDistrict,
            String buildingName
    ) {
        public boolean hasCoordinate() {
            return longitude != null && latitude != null;
        }
    }

    public record AmapGeocodeResult(
            boolean success,
            Double longitude,
            Double latitude,
            String formattedAddress,
            String district,
            String businessDistrict,
            String level,
            String message
    ) {}

    public record BackfillSummary(
            boolean success,
            boolean needAmapKey,
            int totalMissing,
            int resolvedFromCache,
            int resolvedFromAmap,
            int failedCount,
            int remainingUnresolved,
            String message
    ) {}

    public record OriginResolveResult(
            boolean success,
            Double longitude,
            Double latitude,
            String label,
            String precision,
            String source,
            String message
    ) {}

    public record SavedCommuteOrigin(
            String city,
            double lng,
            double lat,
            String label,
            String query,
            String precision,
            String source,
            String updatedAt
    ) {}

    public record CommuteOriginStoreSnapshot(
            String defaultCity,
            Map<String, SavedCommuteOrigin> byCity
    ) {
        public static CommuteOriginStoreSnapshot empty() {
            return new CommuteOriginStoreSnapshot("", Collections.emptyMap());
        }
    }

    public record EffectiveCommuteOrigin(
            String city,
            double lng,
            double lat,
            String label,
            String query,
            String precision,
            String source,
            boolean estimated
    ) {
        public GeoPoint toGeoPoint() {
            return new GeoPoint(lng, lat);
        }

        public ScoringModels.CommuteOriginSummaryDto toSummaryDto() {
            return ScoringModels.CommuteOriginSummaryDto.builder()
                    .city(city)
                    .label(label)
                    .query(query)
                    .precision(precision)
                    .source(source)
                    .estimated(estimated)
                    .build();
        }
    }

    public record CommuteOriginSaveResult(
            boolean success,
            SavedCommuteOrigin saved,
            CommuteOriginStoreSnapshot store,
            String message
    ) {}

    public record CommuteOriginClearResult(
            boolean success,
            CommuteOriginStoreSnapshot store,
            String message
    ) {}

    private static final Map<String, GeoPoint> CITY_CENTERS = buildCityCenters();
    private static final Map<String, GeoPoint> DISTRICT_CENTERS = buildDistrictCenters();

    private final DataSource dataSource;
    private final ConfigService configService;
    private final BossService bossService;
    private final HttpClient httpClient;
    private final Object originWriteLock = new Object();
    private volatile CommuteOriginStoreSnapshot inMemoryOriginStore = CommuteOriginStoreSnapshot.empty();

    @Autowired
    public GeoLocationService(
            @Autowired(required = false) DataSource dataSource,
            @Autowired(required = false) ConfigService configService,
            @Autowired(required = false) BossService bossService
    ) {
        this(
                dataSource,
                configService,
                bossService,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build()
        );
    }

    public GeoLocationService(
            DataSource dataSource,
            ConfigService configService,
            BossService bossService,
            HttpClient httpClient
    ) {
        this.dataSource = dataSource;
        this.configService = configService;
        this.bossService = bossService;
        this.httpClient = httpClient;
    }

    /**
     * 判断当前环境配置是否已填写高德 Web 服务 Key。
     */
    public boolean isAmapKeyConfigured() {
        String key = getConfiguredAmapKey();
        return key != null && !key.isBlank();
    }

    public String getConfiguredAmapKey() {
        if (configService == null) return null;
        try {
            String v = configService.getConfigValue(CONFIG_KEY_AMAP_WEB_KEY);
            return v != null && !v.isBlank() ? v.trim() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 批量加载本地 geo_cache 缓存，供市场洞察大盘单次内存查表，避免 N+1 查询。
     */
    public Map<String, GeoCacheRecord> loadAllCache() {
        if (dataSource == null) return Collections.emptyMap();
        Map<String, GeoCacheRecord> map = new HashMap<>();
        String sql = "SELECT query_key, city_hint, longitude, latitude, formatted_address, district, business_district, geo_source, status FROM geo_cache";
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                String qk = rs.getString(1);
                if (qk == null || qk.isBlank()) continue;
                Double lng = rs.getObject(3) != null ? rs.getDouble(3) : null;
                Double lat = rs.getObject(4) != null ? rs.getDouble(4) : null;
                map.put(qk, new GeoCacheRecord(
                        qk,
                        rs.getString(2),
                        lng,
                        lat,
                        rs.getString(5),
                        rs.getString(6),
                        rs.getString(7),
                        rs.getString(8),
                        rs.getString(9)
                ));
            }
        } catch (Exception e) {
            log.debug("读取 geo_cache 失败（可能尚未建表）: {}", e.getMessage());
        }
        return map;
    }

    /**
     * 零外网解析单条 Boss 岗位坐标与楼宇/商圈标签。
     */
    public ResolvedGeo resolveForJob(
            BossJobDataEntity job,
            Map<String, GeoCacheRecord> cacheMap
    ) {
        if (job == null) {
            return new ResolvedGeo(null, null, PRECISION_NONE, null, null, null);
        }
        // M5 防漂移红线：海外国家/地区岗位立即返回 PRECISION_NONE，不调高德、不落国内城中心、不污染国内商圈地图
        if (isOverseasJobLocation(job)) {
            return new ResolvedGeo(null, null, PRECISION_NONE, null, null, null);
        }
        String city = normalizeCityName(extractCity(job.getLocation(), job.getCompanyAddress()));
        String district = MarketInsightService.extractDistrict(job);
        String building = extractBuildingOrLandmark(job.getCompanyAddress(), city, district);
        String biz = nonBlank(job.getBusinessDistrict());

        // 1. 优先使用岗位自身存储的精准坐标（Boss 原生或高德回填）
        if (isValidChinaCoord(job.getLongitude(), job.getLatitude())) {
            String src = nonBlank(job.getGeoSource());
            if (src == null) src = SOURCE_BOSS_RAW;
            return new ResolvedGeo(job.getLongitude(), job.getLatitude(),
                    SOURCE_AMAP_ESTIMATED.equals(src) ? PRECISION_DISTRICT_ESTIMATE : PRECISION_EXACT, src, biz, building);
        }

        // 2. 查本地 geo_cache 持久化缓存
        String address = safe(job.getCompanyAddress());
        if (!address.isEmpty() && cacheMap != null && !cacheMap.isEmpty()) {
            GeoCacheRecord cached = cacheMap.get(buildQueryKey(city, address));
            if (cached == null && !building.isEmpty()) {
                cached = cacheMap.get(buildQueryKey(city, buildCleanBuildingQuery(city, district, building)));
            }
            if (cached != null && ("OK".equals(cached.status()) || "ESTIMATED".equals(cached.status()))
                    && isValidChinaCoord(cached.longitude(), cached.latitude())) {
                String cachedBiz = biz != null ? biz : nonBlank(cached.businessDistrict());
                return new ResolvedGeo(
                        cached.longitude(),
                        cached.latitude(),
                        "ESTIMATED".equals(cached.status()) ? PRECISION_DISTRICT_ESTIMATE : PRECISION_EXACT,
                        nonBlank(cached.geoSource()) != null ? cached.geoSource() : SOURCE_AMAP_GEOCODE,
                        cachedBiz,
                        building
                );
            }
        }

        // 3. 0-Key 内置行政区中心点保底
        if (district != null && !district.isBlank() && !"未标注区域".equals(district)) {
            GeoPoint dp = lookupDistrictCenter(city, district);
            if (dp != null) {
                return new ResolvedGeo(dp.lng(), dp.lat(), PRECISION_DISTRICT_ESTIMATE, SOURCE_DISTRICT_FALLBACK, biz, building);
            }
        }

        // 4. 0-Key 内置城市中心点保底
        GeoPoint cp = lookupCityCenter(city);
        if (cp != null) {
            return new ResolvedGeo(cp.lng(), cp.lat(), PRECISION_CITY_ESTIMATE, SOURCE_CITY_FALLBACK, biz, building);
        }

        return new ResolvedGeo(null, null, PRECISION_NONE, null, biz, building);
    }

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    /**
     * 主动批量补全缺失精准坐标的岗位（先命中本地 geo_cache，未命中再调用高德 Web 服务 API 并永久缓存）。
     */
    public BackfillSummary backfillMissingJobCoordinates(Set<Long> selectedJobIds) {
        return backfillMissingJobCoordinates(ScoringModels.PLATFORM_BOSS, selectedJobIds);
    }

    public BackfillSummary backfillMissingJobCoordinates(String platform, Set<Long> selectedJobIds) {
        String p = ScoringModels.normalizePlatform(platform);
        if (isOverseasPlatform(p, adapterRegistry)) {
            return new BackfillSummary(true, false, 0, 0, 0, 0, 0, "海外招聘平台岗位不进入国内高德地图定位");
        }
        boolean useAdapter = adapterRegistry != null && adapterRegistry.find(p).isPresent();
        if (!useAdapter && (bossService == null || !ScoringModels.PLATFORM_BOSS.equals(p))) {
            return new BackfillSummary(false, false, 0, 0, 0, 0, 0, ScoringModels.platformLabel(p) + " 服务未就绪");
        }
        String amapKey = getConfiguredAmapKey();
        List<BossJobDataEntity> allJobs = useAdapter
                ? adapterRegistry.listScoringViews(p)
                : bossService.listAllBossJobs();
        if (allJobs == null || allJobs.isEmpty()) {
            return new BackfillSummary(true, false, 0, 0, 0, 0, 0, "当前暂无岗位数据");
        }

        List<BossJobDataEntity> missingJobs = new ArrayList<>();
        for (BossJobDataEntity job : allJobs) {
            if (job == null || job.getId() == null
                    || (selectedJobIds != null && !selectedJobIds.contains(job.getId()))) continue;
            if (isOverseasJobLocation(job)) continue;
            if (isValidChinaCoord(job.getLongitude(), job.getLatitude())
                    && !SOURCE_AMAP_ESTIMATED.equals(job.getGeoSource())) continue;
            if (safe(job.getCompanyAddress()).isEmpty()) continue;
            missingJobs.add(job);
        }

        if (missingJobs.isEmpty()) {
            return new BackfillSummary(true, false, 0, 0, 0, 0, 0, "所有包含办公地址的岗位均已完成精准定位");
        }

        Map<String, GeoCacheRecord> cacheMap = new HashMap<>(loadAllCache());
        int fromCache = 0;
        int fromAmap = 0;
        int failed = 0;

        // 按标准化地址分组，同一地址只调一次高德 API
        Map<String, List<BossJobDataEntity>> groupedByQuery = new LinkedHashMap<>();
        for (BossJobDataEntity job : missingJobs) {
            String city = normalizeCityName(extractCity(job.getLocation(), job.getCompanyAddress()));
            String qk = buildQueryKey(city, job.getCompanyAddress());
            groupedByQuery.computeIfAbsent(qk, k -> new ArrayList<>()).add(job);
        }

        boolean hasKey = amapKey != null && !amapKey.isBlank();
        int remainingWithoutKey = 0;
        boolean madeNetworkCall = false;

        for (Map.Entry<String, List<BossJobDataEntity>> entry : groupedByQuery.entrySet()) {
            String queryKey = entry.getKey();
            List<BossJobDataEntity> jobs = entry.getValue();
            BossJobDataEntity sample = jobs.get(0);
            String city = normalizeCityName(extractCity(sample.getLocation(), sample.getCompanyAddress()));
            String district = MarketInsightService.extractDistrict(sample);
            String rawAddress = safe(sample.getCompanyAddress());
            String building = extractBuildingOrLandmark(rawAddress, city, district);

            GeoCacheRecord cached = cacheMap.get(queryKey);
            if (cached != null && "OK".equalsIgnoreCase(cached.status())
                    && isValidChinaCoord(cached.longitude(), cached.latitude())) {
                for (BossJobDataEntity j : jobs) {
                    String src = nonBlank(cached.geoSource()) != null ? cached.geoSource() : SOURCE_AMAP_GEOCODE;
                    boolean ok = useAdapter
                            ? adapterRegistry.getRequired(p).updateGeoFields(j.getId(), cached.longitude(), cached.latitude(), cached.businessDistrict(), src)
                            : bossService.updateBossJobGeoById(j.getId(), j.getCompanyAddress(), cached.longitude(), cached.latitude(), cached.businessDistrict(), src);
                    if (ok) {
                        fromCache++;
                    }
                }
                continue;
            }

            if (!hasKey) {
                remainingWithoutKey += jobs.size();
                continue;
            }

            // 礼貌限速，确保远低于高德个人免费 3 QPS 限制
            if (madeNetworkCall) {
                try {
                    Thread.sleep(350);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            madeNetworkCall = true;

            AmapGeocodeResult geo = geocodeWithBuildingFallback(amapKey, rawAddress, city, district, building);
            if (geo.success() && isValidChinaCoord(geo.longitude(), geo.latitude())) {
                boolean coarse = isCoarseAmapLevel(geo.level());
                String source = coarse ? SOURCE_AMAP_ESTIMATED : SOURCE_AMAP_GEOCODE;
                GeoCacheRecord saved = new GeoCacheRecord(
                        queryKey, city, geo.longitude(), geo.latitude(),
                        geo.formattedAddress(), geo.district(), geo.businessDistrict(),
                        source, coarse ? "ESTIMATED" : "OK"
                );
                upsertGeoCache(saved);
                cacheMap.put(queryKey, saved);
                for (BossJobDataEntity j : jobs) {
                    boolean ok = useAdapter
                            ? adapterRegistry.getRequired(p).updateGeoFields(j.getId(), geo.longitude(), geo.latitude(), geo.businessDistrict(), source)
                            : bossService.updateBossJobGeoById(j.getId(), j.getCompanyAddress(), geo.longitude(), geo.latitude(), geo.businessDistrict(), source);
                    if (ok) {
                        fromAmap++;
                    }
                }
            } else {
                // 若是 Key 无效或配额超限，立即中止循环避免无意义重试
                if (geo.message() != null && (geo.message().contains("INVALID_USER_KEY")
                        || geo.message().contains("DAILY_QUERY_OVER_LIMIT")
                        || geo.message().contains("USERKEY_PLAT_NOMATCH"))) {
                    return new BackfillSummary(
                            false, false, missingJobs.size(), fromCache, fromAmap,
                            missingJobs.size() - fromCache - fromAmap,
                            missingJobs.size() - fromCache - fromAmap,
                            "高德 Key 校验失败：" + geo.message() + "（请确认申请的是「Web服务」类型的 Key）"
                    );
                }
                failed += jobs.size();
            }
        }

        if (!hasKey && remainingWithoutKey > 0) {
            String msg = fromCache > 0
                    ? String.format("已从本地缓存回填 %d 条岗位，另有 %d 条需在「环境配置」填写免费高德 Web 服务 Key 后解析", fromCache, remainingWithoutKey)
                    : String.format("当前未配置高德 Web 服务 Key（已有 %d 条历史岗位待精准定位），可在「环境配置」免费填写，或执行一次快扫自动补全原生坐标", remainingWithoutKey);
            return new BackfillSummary(false, true, missingJobs.size(), fromCache, 0, 0, remainingWithoutKey, msg);
        }

        int remaining = Math.max(0, missingJobs.size() - fromCache - fromAmap);
        String msg = String.format("精准坐标补全完成：新增高德解析 %d 岗，本地缓存命中 %d 岗%s",
                fromAmap, fromCache, failed > 0 ? String.format("，%d 岗地址暂未解析到楼栋（保持区级兜底）", failed) : "");
        return new BackfillSummary(true, false, missingJobs.size(), fromCache, fromAmap, failed, remaining, msg);
    }

    /**
     * 解析用户输入的常驻地 / 通勤参考点坐标（支持高德精准解析 + 0-Key 行政区/城市兜底）。
     */
    public void clearLegacyOriginCache(String address, String city) {
        if (dataSource == null || bossService == null || safe(address).isEmpty()) return;
        String requestedCity = normalizeCityName(city);
        String cleanAddress = safe(address);
        String requestedKey = buildQueryKey(requestedCity, cleanAddress);
        java.util.Set<String> workplaceKeys = new java.util.HashSet<>();
        for (BossJobDataEntity job : bossService.listAllBossJobs()) {
            String jobAddress = safe(job.getCompanyAddress());
            if (jobAddress.isEmpty()) continue;
            String jobCity = normalizeCityName(extractCity(job.getLocation(), jobAddress));
            workplaceKeys.add(buildQueryKey(jobCity, jobAddress));
            String district = MarketInsightService.extractDistrict(job);
            String building = extractBuildingOrLandmark(jobAddress, jobCity, district);
            if (!building.isEmpty()) {
                workplaceKeys.add(buildQueryKey(jobCity, buildCleanBuildingQuery(jobCity, district, building)));
            }
        }
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(dataSource);
        for (GeoCacheRecord cached : loadAllCache().values()) {
            boolean matchesOrigin = requestedKey.equals(cached.queryKey())
                    || (cleanAddress.equals(safe(cached.formattedAddress()))
                        && requestedCity.equals(normalizeCityName(cached.cityHint())));
            if (matchesOrigin && !workplaceKeys.contains(cached.queryKey())) {
                jdbc.update("DELETE FROM geo_cache WHERE query_key = ?", cached.queryKey());
            }
        }
    }

    public OriginResolveResult geocodeOriginAddress(String address, String cityHint) {
        String cleanAddr = safe(address);
        String explicitAddrCity = findKnownCityInText(cleanAddr);
        String city = !explicitAddrCity.isEmpty() ? explicitAddrCity : extractDomesticCity(cityHint);
        if (cleanAddr.isEmpty()) {
            return new OriginResolveResult(false, null, null, null, PRECISION_NONE, null, "请输入常驻地或商圈名称");
        }

        String amapKey = getConfiguredAmapKey();
        if (amapKey != null && !amapKey.isBlank()) {
            AmapGeocodeResult geo = callAmapGeocode(amapKey, cleanAddr, city);
            if (geo.success() && isValidChinaCoord(geo.longitude(), geo.latitude())) {
                boolean coarse = isCoarseAmapLevel(geo.level());
                return new OriginResolveResult(
                        true, geo.longitude(), geo.latitude(),
                        nonBlank(geo.formattedAddress()) != null ? geo.formattedAddress() : cleanAddr,
                        coarse ? PRECISION_DISTRICT_ESTIMATE : PRECISION_EXACT,
                        coarse ? SOURCE_AMAP_ESTIMATED : SOURCE_AMAP_GEOCODE,
                        coarse ? "高德返回区域级位置" : "高德精准定位成功"
                );
            }
        }

        // 3. 0-Key 兜底：优先在目标城市内匹配内置行政区，若未命中则仅允许唯一区名跨城匹配（避免「高新区」等重名区跨城误落）
        GeoPoint districtMatch = !city.isEmpty()
                ? lookupDistrictCenterInCity(city, cleanAddr)
                : null;
        if (districtMatch == null && explicitAddrCity.isEmpty()) {
            districtMatch = lookupUniqueDistrictCenter(cleanAddr);
        }
        if (districtMatch != null) {
            return new OriginResolveResult(
                    true, districtMatch.lng(), districtMatch.lat(),
                    cleanAddr, PRECISION_DISTRICT_ESTIMATE, SOURCE_DISTRICT_FALLBACK,
                    "0-Key 模式下已定位到该区域中心（也可直接在地图上点击任意位置设为精准常驻点）"
            );
        }
        GeoPoint cityMatch = lookupCityCenter(cleanAddr);
        if (cityMatch != null) {
            return new OriginResolveResult(
                    true, cityMatch.lng(), cityMatch.lat(),
                    cleanAddr, PRECISION_CITY_ESTIMATE, SOURCE_CITY_FALLBACK,
                    "0-Key 模式下已定位到该城市中心（也可直接在地图上点击任意位置设为精准常驻点）"
            );
        }

        String tip = (amapKey == null || amapKey.isBlank())
                ? "未匹配到内置区域名。你可直接点击「图上选点」在地图上点选精准位置，或在「环境配置」填写免费高德 Web 服务 Key 解析任意地址"
                : "高德暂未解析到该地址，请补充城市/区名，或直接在地图上点击「图上选点」";
        return new OriginResolveResult(false, null, null, null, PRECISION_NONE, null, tip);
    }

    // ==================== T-39：统一常驻点 SQLite 持久化与四级静默降级 ====================

    /**
     * 读取持久化在 SQLite config 表（USER_COMMUTE_ORIGINS_JSON）的按城市常驻点映射。
     */
    public CommuteOriginStoreSnapshot loadCommuteOriginStore() {
        if (configService == null) {
            return inMemoryOriginStore;
        }
        return parseCommuteOriginStoreJson(configService.getConfigValue(CONFIG_KEY_COMMUTE_ORIGINS));
    }

    /**
     * 保存用户手动输入或地图点选的常驻点（按标准化城市键独立存储，单城零负担、多城不串城；确认落库后才返回成功）。
     */
    public CommuteOriginSaveResult saveUserCommuteOrigin(
            String cityHint,
            double lng,
            double lat,
            String label,
            String query,
            String precision,
            String source
    ) {
        return saveUserCommuteOrigin(cityHint, lng, lat, label, query, precision, source, false);
    }

    public CommuteOriginSaveResult saveUserCommuteOrigin(
            String cityHint,
            double lng,
            double lat,
            String label,
            String query,
            String precision,
            String source,
            boolean onlyIfAbsent
    ) {
        if (!isValidChinaCoord(lng, lat)) {
            return new CommuteOriginSaveResult(false, null, null, "常驻点坐标无效或超出国内范围");
        }
        String cleanLabel = safe(label);
        String cleanQuery = safe(query);
        if (cleanLabel.isEmpty()) {
            cleanLabel = !cleanQuery.isEmpty() ? cleanQuery : "地图自选位置";
        }
        if (cleanQuery.isEmpty()) {
            cleanQuery = cleanLabel;
        }
        String normPrecision = normalizeOriginPrecision(precision);
        String normSource = ORIGIN_SOURCE_MAP_PICK.equalsIgnoreCase(safe(source))
                ? ORIGIN_SOURCE_MAP_PICK : ORIGIN_SOURCE_USER_MANUAL;
        String cityKey = resolveCityKeyForOrigin(cityHint, cleanLabel, cleanQuery, lng, lat);

        SavedCommuteOrigin saved = new SavedCommuteOrigin(
                cityKey,
                lng,
                lat,
                cleanLabel,
                cleanQuery,
                normPrecision,
                normSource,
                LocalDateTime.now().toString()
        );

        synchronized (originWriteLock) {
            CommuteOriginStoreSnapshot current;
            try {
                current = loadCommuteOriginStore();
            } catch (RuntimeException e) {
                log.warn("读取常驻点配置失败: {}", e.getClass().getSimpleName());
                return new CommuteOriginSaveResult(false, null, null, "读取本地常驻点失败，请稍后重试");
            }
            SavedCommuteOrigin existing = current.byCity().get(cityKey);
            if (onlyIfAbsent && existing != null) {
                return new CommuteOriginSaveResult(true, existing, current, "已保留该城市的常驻点");
            }
            Map<String, SavedCommuteOrigin> nextMap = new LinkedHashMap<>(current.byCity());
            nextMap.put(cityKey, saved);
            String nextDefaultCity = (!onlyIfAbsent || current.byCity().isEmpty()) && !cityKey.isEmpty()
                    ? cityKey : current.defaultCity();
            if (nextDefaultCity.isEmpty() && !nextMap.isEmpty()) {
                nextDefaultCity = nextMap.keySet().iterator().next();
            }
            CommuteOriginStoreSnapshot nextStore = new CommuteOriginStoreSnapshot(
                    nextDefaultCity,
                    Collections.unmodifiableMap(nextMap)
            );
            if (!persistCommuteOriginStoreLocked(nextStore)) {
                return new CommuteOriginSaveResult(false, null, current, "写入本地数据库失败，请稍后重试");
            }
            return new CommuteOriginSaveResult(true, saved, nextStore, "已保存常驻出发点");
        }
    }

    /**
     * 地址解析与清除按写操作串行执行，期间其他窗口仍可读取数据库中已保存的点。
     */
    public CommuteOriginSaveResult resolveAndSaveOriginAddress(String address, String cityHint) {
        String cleanAddr = safe(address);
        if (cleanAddr.isEmpty()) {
            return new CommuteOriginSaveResult(false, null, null, "请输入常驻地、小区或地铁站名称");
        }
        synchronized (originWriteLock) {
            OriginResolveResult resolved = geocodeOriginAddress(cleanAddr, cityHint);
            if (!resolved.success() || !isValidChinaCoord(resolved.longitude(), resolved.latitude())) {
                return new CommuteOriginSaveResult(false, null, null, resolved.message());
            }
            String label = nonBlank(resolved.label()) != null ? resolved.label() : cleanAddr;
            CommuteOriginSaveResult savedResult = saveUserCommuteOrigin(
                    cityHint,
                    resolved.longitude(),
                    resolved.latitude(),
                    label,
                    cleanAddr,
                    resolved.precision(),
                    ORIGIN_SOURCE_USER_MANUAL
            );
            if (!savedResult.success()) {
                return savedResult;
            }
            return new CommuteOriginSaveResult(true, savedResult.saved(), savedResult.store(), resolved.message());
        }
    }

    /**
     * 清除指定城市的用户手动常驻点（仅操作常驻点配置表，绝不删改共享 geo_cache 岗位地址缓存；确认落库后返回成功）。
     */
    public CommuteOriginClearResult clearUserCommuteOrigin(String cityHint) {
        String targetCity = extractDomesticCity(cityHint);
        if (!safe(cityHint).isEmpty() && targetCity.isEmpty()) {
            return new CommuteOriginClearResult(false, null, "无法识别要清除常驻点的城市");
        }
        synchronized (originWriteLock) {
            CommuteOriginStoreSnapshot current;
            try {
                current = loadCommuteOriginStore();
            } catch (RuntimeException e) {
                log.warn("读取常驻点配置失败: {}", e.getClass().getSimpleName());
                return new CommuteOriginClearResult(false, null, "读取本地常驻点失败，请稍后重试");
            }
            Map<String, SavedCommuteOrigin> nextMap = new LinkedHashMap<>(current.byCity());
            if (cityHint != null) {
                nextMap.remove(targetCity);
            } else {
                if (!current.defaultCity().isEmpty() && nextMap.containsKey(current.defaultCity())) {
                    nextMap.remove(current.defaultCity());
                } else if (nextMap.containsKey("")) {
                    nextMap.remove("");
                } else if (nextMap.size() == 1) {
                    String soleKey = nextMap.keySet().iterator().next();
                    nextMap.remove(soleKey);
                }
            }
            String nextDefaultCity = current.defaultCity();
            if (nextDefaultCity.isEmpty() || !nextMap.containsKey(nextDefaultCity)) {
                nextDefaultCity = nextMap.isEmpty() ? "" : nextMap.keySet().iterator().next();
            }
            CommuteOriginStoreSnapshot nextStore = new CommuteOriginStoreSnapshot(
                    nextDefaultCity,
                    Collections.unmodifiableMap(nextMap)
            );
            if (!persistCommuteOriginStoreLocked(nextStore)) {
                return new CommuteOriginClearResult(false, current, "清除常驻出发点失败，请稍后重试");
            }
            return new CommuteOriginClearResult(true, nextStore, "已清除手动设置的常驻出发点");
        }
    }

    /**
     * 解析当前查询条件下实际生效的通勤起点（严格按四级降级链，绝不跨城串用）：
     * 1. 用户为目标城市保存的手动/地图点选起点（USER_MANUAL / MAP_PICK）
     * 2. （预留）已核实稳定的平台精细常驻点
     * 3. 当前求职意向中的意向区/商圈中心（PREFERRED_DISTRICT / DISTRICT_ESTIMATE）
     * 4. 目标城市市中心兜底（HOME_CITY / CITY_ESTIMATE）
     */
    public EffectiveCommuteOrigin resolveEffectiveCommuteOrigin(
            String locationFilter,
            ScoringModels.PreferenceProfileDto profile
    ) {
        CommuteOriginStoreSnapshot store;
        try {
            store = loadCommuteOriginStore();
        } catch (RuntimeException e) {
            log.debug("读取距离排序起点失败: {}", e.getClass().getSimpleName());
            return null;
        }
        return resolveEffectiveCommuteOrigin(locationFilter, profile, store);
    }

    public EffectiveCommuteOrigin resolveEffectiveCommuteOrigin(
            String locationFilter,
            ScoringModels.PreferenceProfileDto profile,
            CommuteOriginStoreSnapshot store
    ) {
        if (locationFilter != null && !locationFilter.isBlank()
                && OverseasLocationCatalog.isOverseasLocation(locationFilter, null)) {
            return null;
        }
        String filterCity = extractDomesticCity(locationFilter);
        String profileCity = profile != null ? extractDomesticCity(profile.getHomeCity()) : "";
        String defaultStoreCity = extractDomesticCity(store.defaultCity());
        String targetCity = !filterCity.isEmpty() ? filterCity
                : (!profileCity.isEmpty() ? profileCity : defaultStoreCity);

        // Level 1：用户手动保存或图上点选的常驻点（明确有目标城市时仅命中该城键；空城市键仅用于未限定城市视图）
        SavedCommuteOrigin saved = null;
        if (!targetCity.isEmpty()) {
            saved = store.byCity().get(targetCity);
        } else if (!store.byCity().isEmpty()) {
            if (!store.defaultCity().isEmpty()) {
                saved = store.byCity().get(store.defaultCity());
            }
            if (saved == null && store.byCity().containsKey("")) {
                saved = store.byCity().get("");
            }
            if (saved == null && store.byCity().size() == 1) {
                saved = store.byCity().values().iterator().next();
            }
        }
        if (saved != null && isValidChinaCoord(saved.lng(), saved.lat())) {
            boolean estimated = !PRECISION_EXACT.equals(saved.precision());
            return new EffectiveCommuteOrigin(
                    saved.city(),
                    saved.lng(),
                    saved.lat(),
                    saved.label(),
                    saved.query(),
                    saved.precision(),
                    saved.source(),
                    estimated
            );
        }

        // Level 3：静默降级至求职意向中的意向商圈 / 行政区（仅当目标城市与意向城市一致或意向城市未填时生效）
        if (!targetCity.isEmpty() && profile != null && profile.getPreferredDistricts() != null
                && !profile.getPreferredDistricts().isEmpty()
                && (profileCity.isEmpty() || targetCity.equals(profileCity))) {
            for (String rawDistrict : profile.getPreferredDistricts()) {
                String district = safe(rawDistrict);
                if (district.isEmpty()) continue;
                GeoPoint dp = lookupDistrictCenterInCity(targetCity, district);
                if (dp != null) {
                    return new EffectiveCommuteOrigin(
                            targetCity,
                            dp.lng(),
                            dp.lat(),
                            district,
                            district,
                            PRECISION_DISTRICT_ESTIMATE,
                            ORIGIN_SOURCE_PREFERRED_DISTRICT,
                            true
                    );
                }
            }
        }

        // Level 4：静默降级至目标城市中心点（0-Key 粗排）
        if (!targetCity.isEmpty()) {
            GeoPoint cp = lookupCityCenter(targetCity);
            if (cp != null) {
                return new EffectiveCommuteOrigin(
                        targetCity,
                        cp.lng(),
                        cp.lat(),
                        targetCity + "市中心",
                        targetCity,
                        PRECISION_CITY_ESTIMATE,
                        ORIGIN_SOURCE_HOME_CITY,
                        true
                );
            }
        }
        return null;
    }

    private boolean persistCommuteOriginStoreLocked(CommuteOriginStoreSnapshot snapshot) {
        if (configService == null) {
            this.inMemoryOriginStore = snapshot;
            return true;
        }
        JSONObject root = new JSONObject();
        root.put("defaultCity", safe(snapshot.defaultCity()));
        JSONObject byCityObj = new JSONObject();
        for (Map.Entry<String, SavedCommuteOrigin> entry : snapshot.byCity().entrySet()) {
            SavedCommuteOrigin o = entry.getValue();
            if (o == null || !isValidChinaCoord(o.lng(), o.lat())) continue;
            JSONObject item = new JSONObject();
            item.put("city", safe(o.city()));
            item.put("lng", o.lng());
            item.put("lat", o.lat());
            item.put("label", safe(o.label()));
            item.put("query", safe(o.query()));
            item.put("precision", normalizeOriginPrecision(o.precision()));
            item.put("source", ORIGIN_SOURCE_MAP_PICK.equalsIgnoreCase(safe(o.source()))
                    ? ORIGIN_SOURCE_MAP_PICK : ORIGIN_SOURCE_USER_MANUAL);
            if (!safe(o.updatedAt()).isEmpty()) {
                item.put("updatedAt", o.updatedAt());
            }
            byCityObj.put(entry.getKey(), item);
        }
        root.put("byCity", byCityObj);
        boolean ok;
        try {
            ok = configService.updateConfig(CONFIG_KEY_COMMUTE_ORIGINS, root.toString());
        } catch (Exception e) {
            log.warn("写入常驻点配置异常: {}", e.getMessage());
            return false;
        }
        return ok;
    }

    static CommuteOriginStoreSnapshot parseCommuteOriginStoreJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return CommuteOriginStoreSnapshot.empty();
        }
        JSONObject root = new JSONObject(raw.trim());
        JSONObject byCityObj = root.getJSONObject("byCity");
        Map<String, SavedCommuteOrigin> byCity = new LinkedHashMap<>();
        for (String rawKey : byCityObj.keySet()) {
            JSONObject item = byCityObj.getJSONObject(rawKey);
            double lng = item.optDouble("lng", Double.NaN);
            double lat = item.optDouble("lat", Double.NaN);
            if (!isValidChinaCoord(lng, lat)) {
                throw new IllegalArgumentException("已保存的常驻点坐标无效");
            }
            String cityKey = normalizeCityName(nonBlank(item.optString("city", null)) != null
                    ? item.optString("city", "") : rawKey);
            String label = safe(item.optString("label", ""));
            String query = safe(item.optString("query", ""));
            if (label.isEmpty()) label = !query.isEmpty() ? query : "已保存常驻点";
            if (query.isEmpty()) query = label;
            String precision = normalizeOriginPrecision(item.optString("precision", PRECISION_EXACT));
            String source = ORIGIN_SOURCE_MAP_PICK.equalsIgnoreCase(item.optString("source", ""))
                    ? ORIGIN_SOURCE_MAP_PICK : ORIGIN_SOURCE_USER_MANUAL;
            String updatedAt = safe(item.optString("updatedAt", ""));
            byCity.put(cityKey, new SavedCommuteOrigin(cityKey, lng, lat, label, query, precision, source, updatedAt));
        }
        String defaultCity = normalizeCityName(root.optString("defaultCity", ""));
        if (defaultCity.isEmpty() || !byCity.containsKey(defaultCity)) {
            defaultCity = byCity.isEmpty() ? "" : byCity.keySet().iterator().next();
        }
        return new CommuteOriginStoreSnapshot(defaultCity, Collections.unmodifiableMap(byCity));
    }

    private static String normalizeOriginPrecision(String precision) {
        String p = safe(precision).toUpperCase(Locale.ROOT);
        if (PRECISION_DISTRICT_ESTIMATE.equals(p)) return PRECISION_DISTRICT_ESTIMATE;
        if (PRECISION_CITY_ESTIMATE.equals(p)) return PRECISION_CITY_ESTIMATE;
        return PRECISION_EXACT;
    }

    static String resolveCityKeyForOrigin(String cityHint, String label, String query, double lng, double lat) {
        String hintCity = extractDomesticCity(cityHint);
        String textCity = findKnownCityInText(label);
        if (textCity.isEmpty()) {
            textCity = findKnownCityInText(query);
        }
        if (!textCity.isEmpty()) {
            if (hintCity.isEmpty() || textCity.equals(hintCity)) {
                return textCity;
            }
            GeoPoint hintCenter = CITY_CENTERS.get(hintCity);
            GeoPoint textCenter = CITY_CENTERS.get(textCity);
            if (hintCenter == null || (textCenter != null
                    && straightLineKm(lng, lat, textCenter.lng(), textCenter.lat())
                    < straightLineKm(lng, lat, hintCenter.lng(), hintCenter.lat()))) {
                return textCity;
            }
        }
        if (!hintCity.isEmpty()) {
            GeoPoint hintCenter = CITY_CENTERS.get(hintCity);
            if (hintCenter == null) {
                return hintCity;
            }
            double distHint = straightLineKm(lng, lat, hintCenter.lng(), hintCenter.lat());
            String nearest = findNearestKnownCity(lng, lat, NEAREST_CITY_MAX_KM);
            if (!nearest.isEmpty() && !nearest.equals(hintCity)) {
                GeoPoint nearestCenter = CITY_CENTERS.get(nearest);
                double distNearest = nearestCenter != null
                        ? straightLineKm(lng, lat, nearestCenter.lng(), nearestCenter.lat()) : Double.MAX_VALUE;
                // 明显更贴近另一已知城市中心（如深圳背景下点到东莞市中心），直接归属该城防覆盖原城
                if (distHint > NEAREST_CITY_MAX_KM
                        || (distHint > CROSS_CITY_OVERRIDE_MIN_KM && distNearest < distHint * 0.5)) {
                    return nearest;
                }
            }
            if (distHint > NEAREST_CITY_MAX_KM) {
                // 坐标远离提示城市且未落入其他内置城市，不冒充提示城市避免污染已有城市常驻点
                return "";
            }
            return hintCity;
        }
        return findNearestKnownCity(lng, lat, NEAREST_CITY_MAX_KM);
    }

    static String extractDomesticCity(String raw) {
        String s = safe(raw);
        if (s.isEmpty() || OverseasLocationCatalog.isOverseasLocation(s, null)) {
            return "";
        }
        String[] tokens = CITY_SPLIT_PATTERN.split(s);
        Set<String> matchedKnownCities = new LinkedHashSet<>();
        for (String tok : tokens) {
            String norm = normalizeCityName(tok);
            if (!norm.isEmpty() && CITY_CENTERS.containsKey(norm)) {
                matchedKnownCities.add(norm);
            }
        }
        if (matchedKnownCities.size() > 1) {
            // 多城市筛选字符串（如「南宁,深圳」）不强行绑定某一城
            return "";
        }
        if (matchedKnownCities.size() == 1) {
            return matchedKnownCities.iterator().next();
        }
        String first = tokens.length > 0 ? normalizeCityName(tokens[0]) : "";
        if (first.isEmpty() || WILDCARD_CITIES.contains(first)) {
            return "";
        }
        if (first.endsWith("区") || first.endsWith("县") || first.endsWith("镇") || first.endsWith("街道")) {
            return "";
        }
        return first;
    }

    private static String findKnownCityInText(String text) {
        String s = safe(text);
        if (s.isEmpty()) return "";
        for (String cityName : CITY_CENTERS.keySet()) {
            if (s.contains(cityName)) {
                return cityName;
            }
        }
        return "";
    }

    private static String findNearestKnownCity(double lng, double lat, double maxKm) {
        String bestCity = "";
        double bestDist = maxKm;
        for (Map.Entry<String, GeoPoint> entry : CITY_CENTERS.entrySet()) {
            GeoPoint center = entry.getValue();
            double d = straightLineKm(lng, lat, center.lng(), center.lat());
            if (d <= bestDist) {
                bestDist = d;
                bestCity = entry.getKey();
            }
        }
        return bestCity;
    }

    public static GeoPoint lookupDistrictCenterInCity(String city, String districtOrQuery) {
        String c = normalizeCityName(city);
        String q = safe(districtOrQuery);
        if (c.isEmpty() || q.isEmpty()) return null;
        GeoPoint exact = DISTRICT_CENTERS.get(c + ":" + q);
        if (exact != null) return exact;
        for (Map.Entry<String, GeoPoint> e : DISTRICT_CENTERS.entrySet()) {
            if (e.getKey().startsWith(c + ":")) {
                String distName = e.getKey().substring(c.length() + 1);
                if (q.contains(distName) || distName.contains(q)) {
                    return e.getValue();
                }
            }
        }
        return null;
    }

    private static GeoPoint lookupUniqueDistrictCenter(String districtOrQuery) {
        String q = safe(districtOrQuery);
        if (q.length() < 2) return null;
        GeoPoint matched = null;
        int matchCount = 0;
        for (Map.Entry<String, GeoPoint> e : DISTRICT_CENTERS.entrySet()) {
            String distName = e.getKey().substring(e.getKey().indexOf(':') + 1);
            if (distName.equals(q) || (q.length() >= 3 && (q.contains(distName) || distName.contains(q)))) {
                matched = e.getValue();
                matchCount++;
                if (matchCount > 1) return null;
            }
        }
        return matchCount == 1 ? matched : null;
    }

    public static double straightLineKm(double lng1, double lat1, double lng2, double lat2) {
        double lat1Rad = Math.toRadians(lat1);
        double lat2Rad = Math.toRadians(lat2);
        double halfLatDiff = Math.sin((lat2Rad - lat1Rad) / 2);
        double halfLngDiff = Math.sin(Math.toRadians(lng2 - lng1) / 2);
        double a = halfLatDiff * halfLatDiff
                + Math.cos(lat1Rad) * Math.cos(lat2Rad) * halfLngDiff * halfLngDiff;
        return 2 * 6371.0088 * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    /**
     * 测试高德 Web 服务 Key 是否可用（供「环境配置」页一键测试）。
     */
    public Map<String, Object> testAmapKey(String keyOverride) {
        String key = (keyOverride != null && !keyOverride.isBlank()) ? keyOverride.trim() : getConfiguredAmapKey();
        Map<String, Object> resp = new LinkedHashMap<>();
        if (key == null || key.isBlank()) {
            resp.put("success", false);
            resp.put("message", "请先输入高德 Web 服务 Key");
            return resp;
        }
        AmapGeocodeResult result = callAmapGeocode(key, "北京市朝阳区望京SOHO", "北京");
        if (result.success() && isValidChinaCoord(result.longitude(), result.latitude())) {
            resp.put("success", true);
            resp.put("message", "高德 Web 服务 Key 验证通过（已成功解析测试坐标）");
        } else {
            resp.put("success", false);
            String detail = result.message() != null ? result.message() : "未知错误";
            if (detail.contains("USERKEY_PLAT_NOMATCH")) {
                detail = "Key 平台类型不匹配（USERKEY_PLAT_NOMATCH），请在高德控制台选择「Web服务」类型 Key";
            } else if (detail.contains("INVALID_USER_KEY")) {
                detail = "Key 无效（INVALID_USER_KEY），请检查是否复制完整";
            }
            resp.put("message", "验证失败：" + detail);
        }
        return resp;
    }

    /**
     * 对高德地理编码做两级智能回退：
     * 先按清洗后的完整办公地址查询；若无结果或仅粗略落到市/区级，则提取核心写字楼名重查一次，提高写字楼命中率。
     */
    AmapGeocodeResult geocodeWithBuildingFallback(
            String amapKey,
            String rawAddress,
            String city,
            String district,
            String building
    ) {
        String cleanedFull = cleanAddressForGeocode(rawAddress);
        AmapGeocodeResult first = callAmapGeocode(amapKey, cleanedFull, city);
        if (first.success() && isValidChinaCoord(first.longitude(), first.latitude()) && !isCoarseAmapLevel(first.level())) {
            return first;
        }
        if (building != null && !building.isBlank()) {
            String buildingQuery = buildCleanBuildingQuery(city, district, building);
            if (!buildingQuery.equals(cleanedFull)) {
                AmapGeocodeResult second = callAmapGeocode(amapKey, buildingQuery, city);
                if (second.success() && isValidChinaCoord(second.longitude(), second.latitude())) {
                    return second;
                }
            }
        }
        return first;
    }

    AmapGeocodeResult callAmapGeocode(String amapKey, String address, String city) {
        if (amapKey == null || amapKey.isBlank() || address == null || address.isBlank()) {
            return new AmapGeocodeResult(false, null, null, null, null, null, null, "参数为空");
        }
        try {
            StringBuilder url = new StringBuilder(AMAP_GEOCODE_URL)
                    .append("?key=").append(URLEncoder.encode(amapKey.trim(), StandardCharsets.UTF_8))
                    .append("&address=").append(URLEncoder.encode(address.trim(), StandardCharsets.UTF_8));
            if (city != null && !city.isBlank()) {
                url.append("&city=").append(URLEncoder.encode(city.trim(), StandardCharsets.UTF_8));
            }
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url.toString()))
                    .timeout(Duration.ofSeconds(8))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200 || response.body() == null || response.body().isBlank()) {
                return new AmapGeocodeResult(false, null, null, null, null, null, null, "HTTP " + response.statusCode());
            }
            return parseAmapGeocodeJson(response.body());
        } catch (Exception e) {
            log.debug("高德地理编码请求异常: {}", e.getClass().getSimpleName());
            return new AmapGeocodeResult(false, null, null, null, null, null, null, e.getMessage());
        }
    }

    static AmapGeocodeResult parseAmapGeocodeJson(String jsonBody) {
        try {
            JSONObject root = new JSONObject(jsonBody);
            String status = root.optString("status", "0");
            if (!"1".equals(status)) {
                String info = root.optString("info", "AMAP_ERROR");
                return new AmapGeocodeResult(false, null, null, null, null, null, null, info);
            }
            JSONArray geocodes = root.optJSONArray("geocodes");
            if (geocodes == null || geocodes.isEmpty()) {
                return new AmapGeocodeResult(false, null, null, null, null, null, null, "NO_RESULT");
            }
            JSONObject first = geocodes.optJSONObject(0);
            if (first == null) {
                return new AmapGeocodeResult(false, null, null, null, null, null, null, "NO_RESULT");
            }
            String locStr = first.optString("location", "");
            String[] parts = locStr.split(",");
            if (parts.length != 2) {
                return new AmapGeocodeResult(false, null, null, null, null, null, null, "INVALID_COORD");
            }
            double lng = Double.parseDouble(parts[0].trim());
            double lat = Double.parseDouble(parts[1].trim());
            if (!isValidChinaCoord(lng, lat)) {
                return new AmapGeocodeResult(false, null, null, null, null, null, null, "OUT_OF_CHINA_BOUNDS");
            }
            String formatted = optStringOrNull(first, "formatted_address");
            String district = optStringOrNull(first, "district");
            String level = optStringOrNull(first, "level");
            String biz = null;
            Object nbObj = first.opt("neighborhood");
            if (nbObj instanceof JSONObject nb) {
                biz = optStringOrNull(nb, "name");
            }
            if (biz == null) {
                Object bldObj = first.opt("building");
                if (bldObj instanceof JSONObject bld) {
                    biz = optStringOrNull(bld, "name");
                }
            }
            if (biz == null) {
                biz = optStringOrNull(first, "township");
            }
            return new AmapGeocodeResult(true, lng, lat, formatted, district, biz, level, "OK");
        } catch (Exception e) {
            return new AmapGeocodeResult(false, null, null, null, null, null, null, "PARSE_ERROR: " + e.getMessage());
        }
    }

    private void upsertGeoCache(GeoCacheRecord rec) {
        if (dataSource == null || rec == null || rec.queryKey() == null || rec.queryKey().isBlank()) return;
        String sql = "INSERT INTO geo_cache (query_key, city_hint, longitude, latitude, formatted_address, district, business_district, geo_source, status, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(query_key) DO UPDATE SET " +
                "city_hint = excluded.city_hint, " +
                "longitude = excluded.longitude, " +
                "latitude = excluded.latitude, " +
                "formatted_address = excluded.formatted_address, " +
                "district = excluded.district, " +
                "business_district = excluded.business_district, " +
                "geo_source = excluded.geo_source, " +
                "status = excluded.status, " +
                "updated_at = excluded.updated_at";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, rec.queryKey());
            ps.setString(2, rec.cityHint());
            if (rec.longitude() != null) ps.setDouble(3, rec.longitude());
            else ps.setNull(3, java.sql.Types.REAL);
            if (rec.latitude() != null) ps.setDouble(4, rec.latitude());
            else ps.setNull(4, java.sql.Types.REAL);
            ps.setString(5, rec.formattedAddress());
            ps.setString(6, rec.district());
            ps.setString(7, rec.businessDistrict());
            ps.setString(8, rec.geoSource() != null ? rec.geoSource() : SOURCE_AMAP_GEOCODE);
            ps.setString(9, rec.status() != null ? rec.status() : "OK");
            ps.setString(10, LocalDateTime.now().toString());
            ps.executeUpdate();
        } catch (Exception e) {
            log.warn("写入 geo_cache 失败 (key={}): {}", rec.queryKey(), e.getMessage());
        }
    }

    /**
     * 从完整写字楼地址提取简洁可读的楼宇/园区/商圈名（如「南宁青秀区龙光世纪中心-A座3701」->「龙光世纪中心」）。
     */
    public static String extractBuildingOrLandmark(String companyAddress, String city, String district) {
        String s = safe(companyAddress);
        if (s.isEmpty()) return "";
        s = PARENS_TAIL_PATTERN.matcher(s).replaceAll("").trim();

        // 去掉开头的省/市/区前缀
        if (city != null && !city.isBlank()) {
            String c = normalizeCityName(city);
            if (s.startsWith(c + "市")) s = s.substring(c.length() + 1).trim();
            else if (s.startsWith(c)) s = s.substring(c.length()).trim();
        }
        if (district != null && !district.isBlank() && !"未标注区域".equals(district)) {
            if (s.startsWith(district)) {
                s = s.substring(district.length()).trim();
            }
        }
        s = s.replaceFirst("^[·•・/|\\s,，-]+", "").trim();

        // 优先命中常见楼宇/园区/广场词尾
        Matcher core = BUILDING_CORE_PATTERN.matcher(s);
        if (core.find()) {
            String matched = core.group(1).trim();
            if (matched.length() >= 3) {
                return matched;
            }
        }

        // 回退：裁掉楼层、室号、A座/B栋后缀
        String cut = BUILDING_TAIL_CUT_PATTERN.matcher(s).replaceFirst("").trim();
        cut = BUILDING_BLOCK_CUT_PATTERN.matcher(cut).replaceFirst("").trim();
        cut = cut.replaceFirst("[-—\\s,，]+$", "").trim();
        if (cut.length() > 18) {
            cut = cut.substring(0, 18);
        }
        return !cut.isEmpty() ? cut : (s.length() > 18 ? s.substring(0, 18) : s);
    }

    public static String cleanAddressForGeocode(String rawAddress) {
        String s = safe(rawAddress);
        s = PARENS_TAIL_PATTERN.matcher(s).replaceAll("").trim();
        return s.replaceAll("\\s+", " ");
    }

    private static String buildCleanBuildingQuery(String city, String district, String building) {
        StringBuilder sb = new StringBuilder();
        if (city != null && !city.isBlank()) sb.append(normalizeCityName(city));
        if (district != null && !district.isBlank() && !"未标注区域".equals(district)) sb.append(district);
        if (building != null && !building.isBlank()) sb.append(building);
        return sb.toString().trim();
    }

    public static String buildQueryKey(String city, String address) {
        return normalizeCityName(city) + "|" + safe(address).replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    public static boolean isValidChinaCoord(Double lng, Double lat) {
        if (lng == null || lat == null) return false;
        if (!Double.isFinite(lng) || !Double.isFinite(lat)) return false;
        return lng >= 73.0 && lng <= 136.0 && lat >= 3.0 && lat <= 54.0;
    }

    public static GeoPoint lookupDistrictCenter(String city, String districtOrQuery) {
        String q = safe(districtOrQuery);
        if (q.isEmpty()) return null;
        String c = normalizeCityName(city);

        // 1. 精确匹配「城市:区」
        if (!c.isEmpty()) {
            GeoPoint exact = DISTRICT_CENTERS.get(c + ":" + q);
            if (exact != null) return exact;
            for (Map.Entry<String, GeoPoint> e : DISTRICT_CENTERS.entrySet()) {
                if (e.getKey().startsWith(c + ":")) {
                    String distName = e.getKey().substring(c.length() + 1);
                    if (q.contains(distName) || distName.contains(q)) {
                        return e.getValue();
                    }
                }
            }
        }
        // 2. 跨城市按唯一区名匹配（长度 >= 2 避免单字误命中）
        if (q.length() >= 2) {
            for (Map.Entry<String, GeoPoint> e : DISTRICT_CENTERS.entrySet()) {
                String distName = e.getKey().substring(e.getKey().indexOf(':') + 1);
                if (distName.equals(q) || (q.length() >= 3 && (q.contains(distName) || distName.contains(q)))) {
                    return e.getValue();
                }
            }
        }
        return null;
    }

    public static GeoPoint lookupCityCenter(String cityRaw) {
        String c = normalizeCityName(cityRaw);
        if (c.isEmpty()) return null;
        GeoPoint exact = CITY_CENTERS.get(c);
        if (exact != null) return exact;
        for (Map.Entry<String, GeoPoint> e : CITY_CENTERS.entrySet()) {
            if (c.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return null;
    }

    public static String extractCity(String location, String companyAddress) {
        String loc = safe(location);
        if (!loc.isEmpty()) {
            String first = CITY_SPLIT_PATTERN.split(loc, 2)[0].trim();
            if (!first.isEmpty()) return normalizeCityName(first);
        }
        String addr = safe(companyAddress);
        for (String cityName : CITY_CENTERS.keySet()) {
            if (addr.contains(cityName)) return cityName;
        }
        return "";
    }

    static boolean isKnownDomesticCity(String location) {
        String city = extractCity(location, null);
        return CITY_CENTERS.containsKey(city)
                || CITY_CENTERS.keySet().stream().anyMatch(known -> city.startsWith(known + "市"));
    }

    static boolean isOverseasJobLocation(BossJobDataEntity job) {
        String location = job.getLocation();
        String address = job.getCompanyAddress();
        if (OverseasLocationCatalog.isOverseasLocation(location, null)) return true;
        if (isKnownDomesticCity(location) || (isValidChinaCoord(job.getLongitude(), job.getLatitude())
                && CITY_CENTERS.containsKey(extractCity(null, address)))) {
            return false;
        }
        return OverseasLocationCatalog.isOverseasLocation(location, address);
    }

    static boolean isOverseasPlatform(String platform, PlatformJobAdapterRegistry registry) {
        return ScoringModels.PLATFORM_WPIN.equals(platform)
                || registry != null && registry.find(platform)
                .map(adapter -> adapter.capabilities())
                .map(capabilities -> capabilities.isOverseas()).orElse(false);
    }

    public static String normalizeCityName(String raw) {
        String s = safe(raw);
        if (s.endsWith("市") && s.length() > 1) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static boolean isCoarseAmapLevel(String level) {
        if (level == null || level.isBlank()) return false;
        return "省".equals(level) || "市".equals(level) || "区县".equals(level);
    }

    private static String optStringOrNull(JSONObject obj, String key) {
        if (obj == null || !obj.has(key)) return null;
        Object val = obj.opt(key);
        if (val == null || val == JSONObject.NULL) return null;
        if (val instanceof JSONArray arr) {
            return arr.isEmpty() ? null : nonBlank(arr.optString(0, null));
        }
        return nonBlank(String.valueOf(val));
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String nonBlank(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static Map<String, GeoPoint> buildCityCenters() {
        Map<String, GeoPoint> m = new LinkedHashMap<>();
        // 直辖市与一线
        m.put("北京", new GeoPoint(116.4074, 39.9042));
        m.put("上海", new GeoPoint(121.4737, 31.2304));
        m.put("广州", new GeoPoint(113.2644, 23.1291));
        m.put("深圳", new GeoPoint(114.0579, 22.5431));
        m.put("天津", new GeoPoint(117.2009, 39.0842));
        m.put("重庆", new GeoPoint(106.5516, 29.5630));
        // 新一线与重点省会
        m.put("杭州", new GeoPoint(120.1551, 30.2741));
        m.put("成都", new GeoPoint(104.0665, 30.5723));
        m.put("南京", new GeoPoint(118.7969, 32.0603));
        m.put("武汉", new GeoPoint(114.3054, 30.5931));
        m.put("西安", new GeoPoint(108.9398, 34.3416));
        m.put("苏州", new GeoPoint(120.5853, 31.2989));
        m.put("长沙", new GeoPoint(112.9388, 28.2282));
        m.put("郑州", new GeoPoint(113.6254, 34.7466));
        m.put("青岛", new GeoPoint(120.3826, 36.0671));
        m.put("宁波", new GeoPoint(121.5440, 29.8683));
        m.put("合肥", new GeoPoint(117.2272, 31.8206));
        m.put("厦门", new GeoPoint(118.0894, 24.4798));
        m.put("福州", new GeoPoint(119.2965, 26.0745));
        m.put("济南", new GeoPoint(117.1201, 36.6512));
        m.put("大连", new GeoPoint(121.6147, 38.9140));
        m.put("沈阳", new GeoPoint(123.4315, 41.8057));
        m.put("昆明", new GeoPoint(102.8329, 24.8801));
        m.put("南宁", new GeoPoint(108.3665, 22.8170));
        m.put("贵阳", new GeoPoint(106.6302, 26.6477));
        m.put("海口", new GeoPoint(110.1999, 20.0440));
        m.put("哈尔滨", new GeoPoint(126.5350, 45.8038));
        m.put("长春", new GeoPoint(125.3235, 43.8171));
        m.put("太原", new GeoPoint(112.5489, 37.8706));
        m.put("南昌", new GeoPoint(115.8582, 28.6829));
        m.put("石家庄", new GeoPoint(114.5149, 38.0423));
        m.put("兰州", new GeoPoint(103.8343, 36.0611));
        m.put("银川", new GeoPoint(106.2309, 38.4872));
        m.put("西宁", new GeoPoint(101.7782, 36.6171));
        m.put("呼和浩特", new GeoPoint(111.7492, 40.8426));
        m.put("乌鲁木齐", new GeoPoint(87.6168, 43.8256));
        m.put("拉萨", new GeoPoint(91.1409, 29.6456));
        // 经济强市与常见二线
        m.put("无锡", new GeoPoint(120.3119, 31.4912));
        m.put("佛山", new GeoPoint(113.1214, 23.0215));
        m.put("东莞", new GeoPoint(113.7518, 23.0207));
        m.put("珠海", new GeoPoint(113.5767, 22.2707));
        m.put("中山", new GeoPoint(113.3928, 22.5176));
        m.put("惠州", new GeoPoint(114.4162, 23.1118));
        m.put("温州", new GeoPoint(120.6994, 27.9943));
        m.put("常州", new GeoPoint(119.9741, 31.8112));
        m.put("嘉兴", new GeoPoint(120.7555, 30.7461));
        m.put("金华", new GeoPoint(119.6474, 29.0791));
        m.put("绍兴", new GeoPoint(120.5802, 30.0303));
        m.put("南通", new GeoPoint(120.8943, 31.9802));
        m.put("泉州", new GeoPoint(118.6757, 24.8741));
        m.put("烟台", new GeoPoint(121.4479, 37.4638));
        m.put("徐州", new GeoPoint(117.2841, 34.2058));
        m.put("柳州", new GeoPoint(109.4281, 24.3264));
        m.put("桂林", new GeoPoint(110.2902, 25.2736));
        m.put("北海", new GeoPoint(109.1199, 21.4813));
        return Collections.unmodifiableMap(m);
    }

    private static Map<String, GeoPoint> buildDistrictCenters() {
        Map<String, GeoPoint> m = new LinkedHashMap<>();
        // 南宁主城区（GCJ-02）
        m.put("南宁:青秀区", new GeoPoint(108.3917, 22.8154));
        m.put("南宁:良庆区", new GeoPoint(108.3746, 22.7429));
        m.put("南宁:西乡塘区", new GeoPoint(108.3065, 22.8328));
        m.put("南宁:江南区", new GeoPoint(108.2732, 22.7812));
        m.put("南宁:兴宁区", new GeoPoint(108.3669, 22.8535));
        m.put("南宁:邕宁区", new GeoPoint(108.4865, 22.7563));
        m.put("南宁:武鸣区", new GeoPoint(108.2747, 23.1584));
        m.put("南宁:高新区", new GeoPoint(108.2686, 22.8559));
        m.put("南宁:经开区", new GeoPoint(108.2994, 22.7460));
        m.put("南宁:五象新区", new GeoPoint(108.3824, 22.7536));
        // 北京
        m.put("北京:海淀区", new GeoPoint(116.2981, 39.9599));
        m.put("北京:朝阳区", new GeoPoint(116.4431, 39.9215));
        m.put("北京:东城区", new GeoPoint(116.4164, 39.9284));
        m.put("北京:西城区", new GeoPoint(116.3659, 39.9123));
        m.put("北京:丰台区", new GeoPoint(116.2870, 39.8584));
        m.put("北京:昌平区", new GeoPoint(116.2312, 40.2207));
        m.put("北京:大兴区", new GeoPoint(116.3414, 39.7269));
        m.put("北京:通州区", new GeoPoint(116.6564, 39.9099));
        m.put("北京:石景山区", new GeoPoint(116.2229, 39.9056));
        m.put("北京:顺义区", new GeoPoint(116.6546, 40.1303));
        // 上海
        m.put("上海:浦东新区", new GeoPoint(121.5444, 31.2215));
        m.put("上海:徐汇区", new GeoPoint(121.4365, 31.1885));
        m.put("上海:闵行区", new GeoPoint(121.3817, 31.1128));
        m.put("上海:静安区", new GeoPoint(121.4472, 31.2279));
        m.put("上海:黄浦区", new GeoPoint(121.4844, 31.2317));
        m.put("上海:长宁区", new GeoPoint(121.4246, 31.2204));
        m.put("上海:杨浦区", new GeoPoint(121.5260, 31.2595));
        m.put("上海:普陀区", new GeoPoint(121.3956, 31.2495));
        m.put("上海:虹口区", new GeoPoint(121.5051, 31.2646));
        m.put("上海:嘉定区", new GeoPoint(121.2653, 31.3756));
        m.put("上海:松江区", new GeoPoint(121.2277, 31.0322));
        // 深圳
        m.put("深圳:南山区", new GeoPoint(113.9304, 22.5333));
        m.put("深圳:福田区", new GeoPoint(114.0550, 22.5215));
        m.put("深圳:宝安区", new GeoPoint(113.8831, 22.5533));
        m.put("深圳:龙华区", new GeoPoint(114.0366, 22.6967));
        m.put("深圳:龙岗区", new GeoPoint(114.2469, 22.7210));
        m.put("深圳:罗湖区", new GeoPoint(114.1317, 22.5484));
        m.put("深圳:光明区", new GeoPoint(113.9359, 22.7489));
        m.put("深圳:坪山区", new GeoPoint(114.3463, 22.6908));
        // 广州
        m.put("广州:天河区", new GeoPoint(113.3612, 23.1246));
        m.put("广州:海珠区", new GeoPoint(113.3174, 23.0838));
        m.put("广州:越秀区", new GeoPoint(113.2668, 23.1290));
        m.put("广州:黄埔区", new GeoPoint(113.4597, 23.1064));
        m.put("广州:番禺区", new GeoPoint(113.3842, 22.9377));
        m.put("广州:白云区", new GeoPoint(113.2728, 23.1579));
        m.put("广州:荔湾区", new GeoPoint(113.2442, 23.1259));
        m.put("广州:南沙区", new GeoPoint(113.5250, 22.8017));
        // 杭州
        m.put("杭州:余杭区", new GeoPoint(120.0080, 30.2738));
        m.put("杭州:滨江区", new GeoPoint(120.2119, 30.2084));
        m.put("杭州:西湖区", new GeoPoint(120.1303, 30.2596));
        m.put("杭州:拱墅区", new GeoPoint(120.1419, 30.3197));
        m.put("杭州:上城区", new GeoPoint(120.1692, 30.2426));
        m.put("杭州:萧山区", new GeoPoint(120.2645, 30.1851));
        m.put("杭州:钱塘区", new GeoPoint(120.4858, 30.3168));
        // 成都
        m.put("成都:高新区", new GeoPoint(104.0657, 30.5567));
        m.put("成都:武侯区", new GeoPoint(104.0431, 30.6423));
        m.put("成都:锦江区", new GeoPoint(104.0835, 30.6561));
        m.put("成都:青羊区", new GeoPoint(104.0616, 30.6739));
        m.put("成都:成华区", new GeoPoint(104.1019, 30.6599));
        m.put("成都:金牛区", new GeoPoint(104.0512, 30.6913));
        m.put("成都:双流区", new GeoPoint(103.9237, 30.5744));
        m.put("成都:天府新区", new GeoPoint(104.0757, 30.4494));
        // 武汉
        m.put("武汉:洪山区", new GeoPoint(114.3437, 30.4999));
        m.put("武汉:东湖高新区", new GeoPoint(114.4167, 30.4832));
        m.put("武汉:武昌区", new GeoPoint(114.3160, 30.5539));
        m.put("武汉:江汉区", new GeoPoint(114.2709, 30.6015));
        m.put("武汉:江岸区", new GeoPoint(114.3094, 30.6000));
        m.put("武汉:汉阳区", new GeoPoint(114.2184, 30.5539));
        // 南京
        m.put("南京:建邺区", new GeoPoint(118.7316, 32.0036));
        m.put("南京:雨花台区", new GeoPoint(118.7789, 31.9920));
        m.put("南京:江宁区", new GeoPoint(118.8399, 31.9526));
        m.put("南京:鼓楼区", new GeoPoint(118.7697, 32.0663));
        m.put("南京:玄武区", new GeoPoint(118.7977, 32.0486));
        m.put("南京:秦淮区", new GeoPoint(118.7982, 32.0111));
        // 西安
        m.put("西安:雁塔区", new GeoPoint(108.9487, 34.2225));
        m.put("西安:高新区", new GeoPoint(108.8825, 34.2248));
        m.put("西安:碑林区", new GeoPoint(108.9342, 34.2307));
        m.put("西安:未央区", new GeoPoint(108.9468, 34.2929));
        m.put("西安:长安区", new GeoPoint(108.9068, 34.1585));
        // 苏州
        m.put("苏州:工业园区", new GeoPoint(120.7209, 31.3263));
        m.put("苏州:高新区", new GeoPoint(120.5515, 31.3025));
        m.put("苏州:姑苏区", new GeoPoint(120.6196, 31.2994));
        m.put("苏州:吴中区", new GeoPoint(120.6321, 31.2623));
        m.put("苏州:相城区", new GeoPoint(120.6424, 31.3689));
        // 重庆
        m.put("重庆:渝北区", new GeoPoint(106.6307, 29.7182));
        m.put("重庆:江北区", new GeoPoint(106.5743, 29.6066));
        m.put("重庆:渝中区", new GeoPoint(106.5690, 29.5528));
        m.put("重庆:南岸区", new GeoPoint(106.6445, 29.5013));
        m.put("重庆:九龙坡区", new GeoPoint(106.5107, 29.5023));
        // 长沙
        m.put("长沙:岳麓区", new GeoPoint(112.9313, 28.2351));
        m.put("长沙:开福区", new GeoPoint(112.9862, 28.2558));
        m.put("长沙:雨花区", new GeoPoint(113.0357, 28.1354));
        m.put("长沙:芙蓉区", new GeoPoint(113.0318, 28.1844));
        m.put("长沙:天心区", new GeoPoint(112.9899, 28.1127));
        return Collections.unmodifiableMap(m);
    }
}
