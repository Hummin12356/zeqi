package com.zeqi.worker.liepin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import static com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformExpectationProvider;
import com.zeqi.application.scoring.service.PlatformFavoriteSyncer;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.PlatformFeedSnapshots;
import com.zeqi.worker.utils.PlatformFeedSnapshots.ExpectationSnapshot;
import com.zeqi.worker.utils.PlatformFeedSnapshots.FavoriteApiPage;
import com.zeqi.worker.utils.PlatformFeedSnapshots.FavoriteSnapshot;
import com.zeqi.worker.utils.PlatformWebReadUtils;
import com.zeqi.worker.utils.PlatformWebReadUtils.CapturedJson;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * T-18B（P2-B）：猎聘只读「自选求职期望探测」与「收藏职位列表拉取」实现。
 * <p>
 * 已按真实 2026 猎聘 C 端校准：
 * 1. 自选求职期望入口优先使用 https://c.liepin.com/resume/edit（原 /resume/home 已 404），兼容 api-batch/parallel 批量解包，并以 https://www.liepin.com/zhaopin/ 与个人中心导航发现兜底；
 * 2. 收藏夹入口为 https://c.liepin.com/job/record/favorite，严禁在重定向首页时误抓推荐岗；
 * 3. 职位 ID 优先对齐 Liepin.java 主键口径（JSON jobId 或 job_id 查询参数），确保老岗去重与补抓精准命中；
 * 4. c.liepin.com 冷启短暂 SSO 跳回容错、loginBackUrl 失效识别与风控冷却联动。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LiepinPlatformFeedProvider implements PlatformExpectationProvider, PlatformFavoriteSyncer {

    private static final String DOMAIN = "liepin.com";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern LIEPIN_JOB_ID_PATTERN = Pattern.compile("/job/(\\d+)\\.shtml");
    private static final Pattern LIEPIN_QUERY_JOB_ID_PATTERN = Pattern.compile("[?&](?:job_id|jobId)=(\\d+)");
    private static final Pattern LOGIN_BACK_URL_QUERY_PATTERN = Pattern.compile("(?i)(?:^|&)loginbackurl=");
    private static final Pattern DOM_EXPECT_NOISE_PREFIX = Pattern.compile(
            "^(?:添加|新增|编辑|管理|全部|推荐|保存|取消|删除|请选择|求职意向|期望职位|期望城市|期望薪资|期望行业|期望地点|工作性质|工作类型|到岗时间|求职状态)");
    private static final Set<String> NON_CITY_TOKENS = Set.of(
            "面议", "薪资面议", "不限", "全职", "兼职", "实习", "校招", "社招",
            "随时到岗", "离职", "在职", "月内到岗", "一周内", "必填", "选填");
    private static final Set<String> NOISE_API_HOSTS = Set.of(
            "statistic.liepin.com", "api-wanda.liepin.com", "api-im.liepin.com",
            "tlog.liepin.com", "log.liepin.com");
    private static final int LOGIN_SETTLE_POLLS = 10;

    public static final String LIEPIN_RESUME_URL = "https://c.liepin.com/resume/edit";
    public static final String LIEPIN_ZHAOPIN_URL = "https://www.liepin.com/zhaopin/";
    public static final String LIEPIN_FAVORITE_URL = "https://c.liepin.com/job/record/favorite";
    private static final String LIEPIN_NAV_ANCHOR_URL = "https://c.liepin.com/";
    private static final List<String> LIEPIN_EXPECTATION_ENTRY_URLS = List.of(
            LIEPIN_RESUME_URL,
            LIEPIN_ZHAOPIN_URL
    );

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Override
    public boolean supportsExpectationDetection(String platform) {
        return ScoringModels.PLATFORM_LIEPIN.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public boolean supportsFavoriteSync(String platform) {
        return ScoringModels.PLATFORM_LIEPIN.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public ExpectationDetectionResult detectExpectations(String platform) {
        if (playwrightManager == null) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_ERROR, "浏览器管理器未就绪");
        }
        String key = PlatformWebReadUtils.toManagerPlatformKey(ScoringModels.PLATFORM_LIEPIN);
        if (!playwrightManager.isLoggedIn(key) && !playwrightManager.hasSavedSession(key)) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_NOT_LOGGED_IN,
                    "请先登录猎聘后再同步自选求职期望");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(key, this::detectLiepinExpectationsInTab);
        } catch (Exception e) {
            log.warn("猎聘只读探测自选求职期望失败: {}", e.getMessage());
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_ERROR,
                    "探测猎聘自选期望失败，请确认登录状态后重试");
        }
    }

    @Override
    public FavoriteListFetchResult fetchFavoriteList(String platform) {
        if (playwrightManager == null) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_ERROR, "浏览器管理器未就绪");
        }
        String key = PlatformWebReadUtils.toManagerPlatformKey(ScoringModels.PLATFORM_LIEPIN);
        if (!playwrightManager.isLoggedIn(key) && !playwrightManager.hasSavedSession(key)) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_NOT_LOGGED_IN,
                    "请先登录猎聘后再同步收藏职位");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(key, this::fetchLiepinFavoritesInTab);
        } catch (Exception e) {
            log.warn("猎聘只读拉取收藏职位失败: {}", e.getMessage());
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_ERROR,
                    "读取猎聘收藏职位失败，请确认登录状态后重试");
        }
    }

    // ==================== Tab 内只读探测 ====================

    private ExpectationDetectionResult detectLiepinExpectationsInTab(Page page) {
        List<CapturedJson> capturedPayloads = new CopyOnWriteArrayList<>();
        Set<String> observedApiPaths = Collections.synchronizedSet(new LinkedHashSet<>());
        page.onRequestFinished(req -> {
            try {
                Response resp = req.response();
                if (resp != null && isExpectationCandidateResponseUrl(resp.url())) {
                    String path = PlatformWebReadUtils.stripQueryForLog(resp.url());
                    if (!path.isBlank() && observedApiPaths.size() < 24) {
                        observedApiPaths.add(path);
                    }
                    PlatformWebReadUtils.captureJsonBodySafe(resp, capturedPayloads, payload -> {
                        if (playwrightManager != null) {
                            playwrightManager.recordConsumedPlatformApiResponse("liepin", payload.url(), payload.body());
                        }
                    });
                }
            } catch (Exception ignored) {}
        });

        LinkedList<String> candidates = new LinkedList<>(LIEPIN_EXPECTATION_ENTRY_URLS);
        Set<String> tried = new HashSet<>();
        List<ExpectationSnapshot> pageSnapshots = new ArrayList<>();
        ExpectationSnapshot parsed = null;

        while (true) {
            if (candidates.isEmpty()) {
                if (tried.contains(LIEPIN_NAV_ANCHOR_URL)
                        || (parsed != null && parsed.authoritativeComplete())) break;
                candidates.add(LIEPIN_NAV_ANCHOR_URL);
            }
            String targetUrl = candidates.pollFirst();
            if (targetUrl == null || !tried.add(targetUrl)) continue;

            capturedPayloads.clear();
            try {
                page.navigate(targetUrl, new Page.NavigateOptions()
                        .setTimeout(LIEPIN_RESUME_URL.equals(targetUrl) ? 25_000 : 20_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            } catch (com.microsoft.playwright.PlaywrightException e) {
                if (isLiepinVerify(page)) {
                    recordRisk();
                    return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_RISK_PAUSED,
                            "探测猎聘自选期望时遇到安全验证，已暂停保护账号");
                }
                if (waitForStableLiepinLoginRedirect(page)) {
                    if (playwrightManager != null) playwrightManager.markLoginExpired("liepin");
                    return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_NOT_LOGGED_IN,
                            "猎聘登录态已失效，请重新登录");
                }
                log.debug("猎聘自选期望候选入口导航失败（{}），尝试下一入口",
                        PlatformWebReadUtils.stripQueryForLog(targetUrl));
                continue;
            }

            long waitMs = LIEPIN_RESUME_URL.equals(targetUrl) ? 7_500L : 6_000L;
            java.util.concurrent.atomic.AtomicInteger loginPolls = new java.util.concurrent.atomic.AtomicInteger(0);
            PlatformWebReadUtils.waitUntil(page, () -> {
                if (hasNonEmptyExpectation(capturedPayloads)
                        || PlatformWebReadUtils.isPageNotFound(page)
                        || isLiepinVerify(page)) {
                    return true;
                }
                if (isLiepinLogin(page)) {
                    return loginPolls.incrementAndGet() >= LOGIN_SETTLE_POLLS;
                }
                loginPolls.set(0);
                return false;
            }, waitMs);

            if (isLiepinVerify(page)) {
                recordRisk();
                return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_RISK_PAUSED,
                        "探测猎聘自选期望时遇到安全验证，已暂停保护账号");
            }
            if (isLiepinLogin(page)) {
                if (playwrightManager != null) playwrightManager.markLoginExpired("liepin");
                return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_NOT_LOGGED_IN,
                        "猎聘登录态已失效，请重新登录");
            }

            ExpectationSnapshot candidate = readExpectationSnapshot(capturedPayloads);
            boolean pageNotFound = PlatformWebReadUtils.isPageNotFound(page);
            if ((candidate == null || candidate.isEmpty()) && !pageNotFound) {
                List<DetectedExpectation> fromDom = extractExpectationsFromDom(page);
                if (!fromDom.isEmpty()) candidate = new ExpectationSnapshot(fromDom, false);
            }
            if (candidate != null) {
                pageSnapshots.add(candidate);
                parsed = combinePageExpectations(pageSnapshots);
                if (!parsed.isEmpty()) break;
            }

            if (LIEPIN_NAV_ANCHOR_URL.equals(targetUrl) && !pageNotFound) {
                String navResume = PlatformWebReadUtils.discoverNavUrl(
                        page,
                        List.of("在线简历", "我的简历", "编辑简历", "求职意向", "/resume"),
                        List.of(DOMAIN));
                if (navResume != null && !tried.contains(navResume)) {
                    candidates.add(navResume);
                }
            }
        }

        if (parsed == null || (parsed.isEmpty() && !parsed.authoritativeComplete())) {
            log.info("猎聘自选求职期望未确认（落地页={}，捕获接口={}）",
                    PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)),
                    observedApiPaths);
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_ERROR,
                    "未能确认猎聘自选期望列表，请确认猎聘简历已配置求职意向后重试");
        }
        if (parsed.isEmpty()) {
            return ExpectationDetectionResult.success(ScoringModels.PLATFORM_LIEPIN,
                    "当前账号暂未配置猎聘求职意向", List.of(), true);
        }
        log.info("猎聘自选求职期望探测完成（落地页={}）：共 {} 条",
                PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)), parsed.items().size());
        return ExpectationDetectionResult.success(
                ScoringModels.PLATFORM_LIEPIN,
                "已从猎聘同步 " + parsed.items().size() + " 条自选求职意向",
                parsed.items(), parsed.authoritativeComplete()
        );
    }

    private FavoriteListFetchResult fetchLiepinFavoritesInTab(Page page) {
        List<CapturedJson> capturedPayloads = new CopyOnWriteArrayList<>();
        page.onRequestFinished(req -> {
            try {
                Response resp = req.response();
                if (resp != null && PlatformFeedSnapshots.isFavoriteListUrl(resp.url(), DOMAIN)) {
                    PlatformWebReadUtils.captureJsonBodySafe(resp, capturedPayloads, payload -> {
                        if (playwrightManager != null) {
                            playwrightManager.recordConsumedPlatformApiResponse("liepin", payload.url(), payload.body());
                        }
                    });
                }
            } catch (Exception ignored) {}
        });

        page.navigate(LIEPIN_FAVORITE_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        PlatformWebReadUtils.waitUntil(page, () -> hasValidFavoritePayload(capturedPayloads)
                || isExplicitEmptyFavoriteDom(page)
                || isLiepinVerify(page), 9_000);

        if (isLiepinVerify(page)) {
            recordRisk();
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_RISK_PAUSED,
                    "读取猎聘收藏职位时遇到安全验证，已暂停保护账号");
        }
        if (isLiepinLogin(page)) {
            if (playwrightManager != null) playwrightManager.markLoginExpired("liepin");
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_NOT_LOGGED_IN,
                    "猎聘登录态已失效，请重新登录");
        }

        FavoriteSnapshot snapshot = PlatformFeedSnapshots.readCapturedFavorites(
                capturedPayloads, LiepinPlatformFeedProvider::parseFavoriteResponse);

        List<PlatformFavoriteItem> items = snapshot.items();
        boolean explicitEmptyDom = false;
        if (items.isEmpty() && !snapshot.confirmedApiOk() && isLiepinFavoritePage(page)
                && !PlatformWebReadUtils.isPageNotFound(page)) {
            items = extractFavoritesFromDom(page);
            explicitEmptyDom = items.isEmpty() && isExplicitEmptyFavoriteDom(page);
        }

        if (!snapshot.confirmedApiOk() && items.isEmpty() && (!explicitEmptyDom || snapshot.truncated())) {
            log.info("猎聘收藏列表未确认（落地页={}，捕获接口={}）",
                    PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)),
                    PlatformWebReadUtils.summarizeApiPaths(capturedPayloads));
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_LIEPIN, STATUS_ERROR,
                    "未能确认猎聘收藏列表，请确认收藏页可访问后重试");
        }
        return new FavoriteListFetchResult(
                ScoringModels.PLATFORM_LIEPIN,
                STATUS_SUCCESS,
                "已读取猎聘收藏职位共 " + items.size() + " 条",
                items,
                snapshot.truncated(),
                snapshot.confirmedApiOk()
        );
    }

    // ==================== 纯函数 JSON / DOM 解析器（支持单测） ====================

    public static List<DetectedExpectation> parseExpectationsFromJson(String json) {
        ExpectationSnapshot snapshot = parseExpectationSnapshot(json, null, false);
        return snapshot != null ? snapshot.items() : List.of();
    }

    private static boolean hasNonEmptyExpectation(List<CapturedJson> payloads) {
        ExpectationSnapshot snapshot = readExpectationSnapshot(payloads);
        return snapshot != null && !snapshot.isEmpty();
    }

    private static boolean hasValidFavoritePayload(List<CapturedJson> payloads) {
        return payloads.stream().anyMatch(payload -> parseFavoriteResponse(payload) != null);
    }

    static ExpectationSnapshot combinePageExpectations(List<ExpectationSnapshot> pageSnapshots) {
        return PlatformFeedSnapshots.bestExpectation(pageSnapshots, snapshot -> snapshot);
    }

    private static ExpectationSnapshot readExpectationSnapshot(List<CapturedJson> payloads) {
        return PlatformFeedSnapshots.bestExpectation(payloads, LiepinPlatformFeedProvider::parseExpectationResponse);
    }

    public static ExpectationSnapshot parseExpectationResponse(CapturedJson payload) {
        if (!PlatformWebReadUtils.isAllowedHost(payload.url(), List.of(DOMAIN))) return null;
        boolean dedicated = PlatformFeedSnapshots.isExpectationListUrl(payload.url(), DOMAIN)
                || isLiepinExpectationApiUrl(payload.url());
        return parseExpectationSnapshot(payload.body(), payload.url(), dedicated);
    }

    static boolean isExpectationCandidateResponseUrl(String rawUrl) {
        if (!PlatformWebReadUtils.isAllowedHost(rawUrl, List.of(DOMAIN))) return false;
        try {
            URI uri = URI.create(rawUrl.trim());
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            if (NOISE_API_HOSTS.contains(host) || host.startsWith("static.") || host.startsWith("img.")) {
                return false;
            }
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
            return !path.contains("standardtlog")
                    && !path.contains("/tlog")
                    && !path.contains("baizhong.op")
                    && !path.contains("superchat")
                    && !path.contains("im.get-")
                    && !path.contains("socket.get-")
                    && !path.contains("enter-scene.batch-get")
                    && !path.contains("resume-complete-flag")
                    && !path.contains("get-intention-tips");
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isLiepinExpectationApiUrl(String rawUrl) {
        return isLiepinExpectationApiPath(PlatformWebReadUtils.platformPath(rawUrl, DOMAIN));
    }

    private static boolean isLiepinExpectationApiPath(String lowerPath) {
        if (lowerPath == null || lowerPath.isEmpty() || lowerPath.contains("tips")) return false;
        return lowerPath.contains("get-valid-expect-info")
                || lowerPath.contains("get-expect-info")
                || lowerPath.contains("get-expect-list")
                || lowerPath.contains("expect-job-list")
                || lowerPath.contains("res-expect");
    }

    private static ExpectationSnapshot parseExpectationSnapshot(String json, String url, boolean dedicatedEndpoint) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            return parseExpectationSnapshotNode(root, url, dedicatedEndpoint, 0);
        } catch (Exception e) {
            return null;
        }
    }

    private static ExpectationSnapshot parseExpectationSnapshotNode(
            JsonNode root, String url, boolean dedicatedEndpoint, int depth) {
        if (root == null || depth > 3 || !validLiepinResponse(root)) return null;
        JsonNode data = unwrapData(root);
        if (data == null) return null;

        List<JsonNode> arrays = new ArrayList<>();
        collectExpectArrays(data, arrays, 0);
        ExpectationSnapshot snapshot = PlatformFeedSnapshots.parseExpectationLists(root, data, url, arrays,
                dedicatedEndpoint, LiepinPlatformFeedProvider::parseSingleExpectNode);
        if (snapshot != null && (!snapshot.isEmpty() || snapshot.authoritativeComplete())) return snapshot;

        List<DetectedExpectation> singles = new ArrayList<>();
        collectSingleExpects(data, singles, 0);
        if (singles.isEmpty() && dedicatedEndpoint && data.isObject()) {
            DetectedExpectation direct = parseSingleExpectNode(data);
            if (direct != null) singles.add(direct);
        }
        if (!singles.isEmpty()) {
            Map<String, DetectedExpectation> dedup = new LinkedHashMap<>();
            for (DetectedExpectation item : singles) dedup.putIfAbsent(item.expectId(), item);
            return new ExpectationSnapshot(List.copyOf(dedup.values()), false);
        }

        // 兼容猎聘 api-batch/parallel 批量打包响应（data 为子响应数组或按接口名映射的子响应对象）
        if (depth < 3) {
            List<ExpectationSnapshot> batchSnapshots = new ArrayList<>();
            if (data.isArray()) {
                for (JsonNode child : data) {
                    if (child != null && child.isObject() && validLiepinResponse(child)) {
                        ExpectationSnapshot sub = parseExpectationSnapshotNode(child, url, false, depth + 1);
                        if (sub != null) batchSnapshots.add(sub);
                    }
                }
            } else if (data.isObject()) {
                for (var entry : data.properties()) {
                    JsonNode child = entry.getValue();
                    if (child != null && child.isObject() && validLiepinResponse(child)) {
                        boolean subDedicated = entry.getKey() != null
                                && isLiepinExpectationApiPath(entry.getKey().toLowerCase(Locale.ROOT));
                        ExpectationSnapshot sub = parseExpectationSnapshotNode(child, url, subDedicated, depth + 1);
                        if (sub != null) batchSnapshots.add(sub);
                    }
                }
            }
            if (!batchSnapshots.isEmpty()) {
                ExpectationSnapshot bestBatch = PlatformFeedSnapshots.bestExpectation(batchSnapshots, s -> s);
                if (bestBatch != null && (!bestBatch.isEmpty() || snapshot == null)) {
                    return new ExpectationSnapshot(bestBatch.items(), false);
                }
            }
        }
        return snapshot;
    }

    private static void collectExpectArrays(JsonNode node, List<JsonNode> out, int depth) {
        if (node == null || depth > 3) return;
        if (!node.isObject()) return;
        for (String k : List.of("expectList", "jobExpectList", "expectJobs", "expectations",
                "intentionList", "resExpects", "resExpectList", "expectJobList",
                "validExpectList", "expectInfoList", "jobExpects", "expectJobInfos")) {
            JsonNode arr = PlatformWebReadUtils.getFieldIgnoreCase(node, k);
            if (arr != null && arr.isArray()) out.add(arr);
        }
        for (String nested : List.of("resume", "resumeInfo", "resumeDetail", "userInfo", "resDetail",
                "expectData", "expectInfo", "resExpectInfo", "intentionInfo", "result")) {
            JsonNode child = PlatformWebReadUtils.getFieldIgnoreCase(node, nested);
            if (child != null && child.isObject()) collectExpectArrays(child, out, depth + 1);
        }
    }

    private static void collectSingleExpects(JsonNode node, List<DetectedExpectation> out, int depth) {
        if (node == null || depth > 3 || !node.isObject()) return;
        for (String key : List.of("expectInfo", "jobExpect", "intention", "resExpect",
                "validExpectInfo", "currentExpect", "expectJob")) {
            JsonNode obj = PlatformWebReadUtils.getFieldIgnoreCase(node, key);
            if (obj != null && obj.isObject()) {
                DetectedExpectation item = parseSingleExpectNode(obj);
                if (item != null) out.add(item);
            }
        }
        for (String nested : List.of("resume", "resumeInfo", "resumeDetail", "userInfo", "resDetail",
                "expectData", "resExpectInfo", "intentionInfo", "result")) {
            JsonNode child = PlatformWebReadUtils.getFieldIgnoreCase(node, nested);
            if (child != null && child.isObject()) collectSingleExpects(child, out, depth + 1);
        }
    }

    private static DetectedExpectation parseSingleExpectNode(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        String positionName = PlatformWebReadUtils.firstText(node,
                "jobTitle", "expectJobTitle", "positionName", "jobTitleName", "expectPosition",
                "expectJobName", "expectTitle", "expectJob", "title");
        if (positionName == null || positionName.isBlank()) {
            JsonNode titles = PlatformWebReadUtils.firstArray(node,
                    "jobTitles", "expectJobTitles", "jobTitleList", "expectJobTitleList",
                    "expectJobTitleNames", "jobTitleNames", "expectPositions");
            List<String> names = PlatformWebReadUtils.extractStringList(titles, "name", "title", "label");
            if (!names.isEmpty()) positionName = names.getFirst();
        }
        if (positionName == null || positionName.isBlank()) return null;

        String expectId = PlatformWebReadUtils.firstText(node, "expectId", "id");
        ExpectationCity city = parseExpectationCity(node);
        String salaryDesc = PlatformWebReadUtils.firstText(node,
                "salaryDesc", "expectSalary", "expectSalaryShow", "salaryShow", "salaryText", "salary");
        Integer minK = PlatformWebReadUtils.parseOptionalPositiveInt(node,
                "expectSalaryLower", "expectSalaryLow", "expectSalaryMin", "minSalary", "lowSalary", "salaryLower");
        Integer maxK = PlatformWebReadUtils.parseOptionalPositiveInt(node,
                "expectSalaryUpper", "expectSalaryHigh", "expectSalaryMax", "maxSalary", "highSalary", "salaryUpper");
        if (minK != null && minK >= 1000) minK = Math.round(minK / 1000f);
        if (maxK != null && maxK >= 1000) maxK = Math.round(maxK / 1000f);
        if ((minK == null || maxK == null) && salaryDesc != null) {
            int[] range = PlatformWebReadUtils.parseSalaryKRange(salaryDesc);
            if (range != null) {
                if (minK == null) minK = range[0];
                if (maxK == null) maxK = range[1];
            }
        }
        if ((salaryDesc == null || salaryDesc.isBlank()) && minK != null && maxK != null) {
            salaryDesc = minK + "-" + maxK + "K";
        }
        if (expectId == null || expectId.isBlank()) {
            String cityKey = city.name() != null ? city.name() : Objects.requireNonNullElse(city.code(), "all");
            expectId = "liepin:" + positionName.trim() + "@" + cityKey;
        }
        String label = PlatformWebReadUtils.buildExpectLabel(positionName, city.name(), salaryDesc);
        return new DetectedExpectation(
                expectId.trim(),
                label,
                positionName.trim(),
                PlatformWebReadUtils.firstText(node, "jobTitleCode", "positionCode"),
                city.name(),
                city.code(),
                salaryDesc,
                minK,
                maxK
        );
    }

    private record ExpectationCity(String name, String code) {
        private static final ExpectationCity EMPTY = new ExpectationCity(null, null);

        private ExpectationCity {
            if (code != null && !code.matches("\\d+")) code = null;
            if (name != null && name.matches("\\d+")) {
                if (code == null) code = name;
                name = null;
            }
        }

        private boolean hasValue() {
            return name != null || code != null;
        }
    }

    private static ExpectationCity parseExpectationCity(JsonNode node) {
        ExpectationCity direct = new ExpectationCity(
                PlatformWebReadUtils.firstText(node, "dqName", "expectDqName", "cityName", "expectCityName",
                        "expectCity", "dq", "workCity", "city"),
                PlatformWebReadUtils.firstText(node, "dqCode", "expectDqCode", "cityCode", "expectCityCode", "dqId"));
        if (direct.hasValue()) return direct;

        for (String key : List.of("expectDqList", "dqList", "cityList", "cities")) {
            JsonNode entries = PlatformWebReadUtils.firstArray(node, key);
            if (entries == null) continue;
            for (JsonNode entry : entries) {
                ExpectationCity city = parseCityEntry(entry);
                if (city.hasValue()) return city;
            }
        }

        // 并行数组按同一索引取值，避免独立跳过空字段后拼接到不同城市。
        for (String prefix : List.of("dq", "expectDq")) {
            JsonNode names = PlatformWebReadUtils.firstArray(node, prefix + "Names");
            JsonNode codes = PlatformWebReadUtils.firstArray(node, prefix + "Codes");
            int count = Math.max(names != null ? names.size() : 0, codes != null ? codes.size() : 0);
            for (int i = 0; i < count; i++) {
                ExpectationCity fromNames = parseCityEntry(names != null ? names.get(i) : null);
                ExpectationCity fromCodes = parseCityEntry(codes != null ? codes.get(i) : null);
                String name = fromNames.name() != null ? fromNames.name() : fromCodes.name();
                String code = fromNames.code() != null ? fromNames.code() : fromCodes.code();
                ExpectationCity city = new ExpectationCity(name, code);
                if (city.hasValue()) return city;
            }
        }
        return ExpectationCity.EMPTY;
    }

    private static ExpectationCity parseCityEntry(JsonNode entry) {
        if (entry == null) return ExpectationCity.EMPTY;
        if (entry.isObject()) {
            return new ExpectationCity(
                    PlatformWebReadUtils.firstText(entry, "name", "dqName", "cityName", "label"),
                    PlatformWebReadUtils.firstText(entry, "code", "dqCode", "cityCode", "value"));
        }
        if (entry.isTextual() || entry.isIntegralNumber()) {
            String text = entry.asText().trim();
            if (!text.isEmpty()) return new ExpectationCity(text, null);
        }
        return ExpectationCity.EMPTY;
    }

    public static FavoriteApiPage parseFavoriteResponse(CapturedJson payload) {
        return PlatformFeedSnapshots.isFavoriteListUrl(payload.url(), DOMAIN) ? parseFavoriteApiPage(payload.body()) : null;
    }

    public static List<PlatformFavoriteItem> parseFavoritesFromJson(String json) {
        FavoriteApiPage p = parseFavoriteApiPage(json);
        return p != null ? p.items() : List.of();
    }

    private static FavoriteApiPage parseFavoriteApiPage(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !validLiepinResponse(root)) return null;
            JsonNode data = unwrapData(root);
            if (data == null) return null;
            JsonNode arr = null;
            if (data.isArray()) {
                arr = data;
            } else if (data.isObject()) {
                for (String k : List.of("favoriteJobList", "favoriteJobs", "jobFavoriteList",
                        "collectList", "favoriteList", "jobCardList", "jobList", "list", "items", "records")) {
                    JsonNode cand = PlatformWebReadUtils.getFieldIgnoreCase(data, k);
                    if (cand != null && cand.isArray()) {
                        arr = cand;
                        break;
                    }
                }
            }
            if (arr == null || !arr.isArray()) return null;

            List<PlatformFavoriteItem> items = new ArrayList<>();
            for (JsonNode rawCard : arr) {
                if (rawCard == null || !rawCard.isObject()) continue;
                JsonNode card = rawCard.has("jobCard") && rawCard.get("jobCard").isObject() ? rawCard.get("jobCard") : rawCard;
                JsonNode job = card.has("job") && card.get("job").isObject() ? card.get("job")
                        : (card.has("jobInfo") && card.get("jobInfo").isObject() ? card.get("jobInfo") : card);
                JsonNode comp = card.has("comp") && card.get("comp").isObject() ? card.get("comp")
                        : (card.has("compInfo") && card.get("compInfo").isObject() ? card.get("compInfo") : card);
                JsonNode recruiter = card.has("recruiter") && card.get("recruiter").isObject() ? card.get("recruiter") : card;

                String link = PlatformWebReadUtils.firstText(job, "link", "jobUrl", "pcUrl", "url");
                String jobId = extractCanonicalLiepinJobId(PlatformWebReadUtils.firstText(job, "jobId", "ejobId", "id"), link);
                if (jobId == null || !jobId.matches("\\d+")) continue;
                if (link == null || link.isBlank()) {
                    link = "https://www.liepin.com/job/" + jobId + ".shtml";
                }
                String title = PlatformWebReadUtils.firstNonEmptyLine(
                        PlatformWebReadUtils.firstText(job, "title", "jobTitle", "jobName"));
                String compName = PlatformWebReadUtils.firstNonEmptyLine(
                        PlatformWebReadUtils.firstText(comp, "compName", "companyName"));
                String salary = PlatformWebReadUtils.firstText(job, "salary", "jobSalary", "salaryShow");
                String dq = PlatformWebReadUtils.firstText(job, "dq", "jobArea", "cityName", "dqName");
                String exp = PlatformWebReadUtils.firstText(job, "requireWorkYears", "workYears", "experience");
                String edu = PlatformWebReadUtils.firstText(job, "requireEduLevel", "eduLevel", "degree");
                String ind = PlatformWebReadUtils.firstText(comp, "compIndustry", "industry");
                String scale = PlatformWebReadUtils.firstText(comp, "compScale", "companyScale");
                String stage = PlatformWebReadUtils.firstText(comp, "compStage", "financingStage");
                String hrName = PlatformWebReadUtils.firstText(recruiter, "recruiterName", "hrName");
                String hrTitle = PlatformWebReadUtils.firstText(recruiter, "recruiterTitle", "hrTitle");
                String hrActive = PlatformWebReadUtils.firstText(recruiter, "activeText", "imShowText");
                List<String> tags = PlatformWebReadUtils.extractStringList(job.get("labels"), "name", "label");
                Boolean jobClosed = liepinClosedStatus(job);
                Boolean cardClosed = liepinClosedStatus(card);
                boolean closed = Boolean.TRUE.equals(jobClosed) || Boolean.TRUE.equals(cardClosed);
                boolean active = !closed && (Boolean.FALSE.equals(jobClosed) || Boolean.FALSE.equals(cardClosed));

                items.add(new PlatformFavoriteItem(
                        jobId, null,
                        PlatformWebReadUtils.firstNonBlank(title, "猎聘收藏岗位"),
                        PlatformWebReadUtils.firstNonBlank(compName, "未知公司"),
                        salary, dq, exp, edu, ind, scale, stage,
                        hrName, hrTitle, hrActive,
                        link,
                        PlatformWebReadUtils.joinLabelsJson(tags),
                        closed, active
                ));
            }
            if (!arr.isEmpty() && items.isEmpty()) return null;
            FavoriteApiPage snapshot = PlatformFeedSnapshots.favoritePage(root, data, arr, items);
            if (arr.isEmpty() && !snapshot.confirmsEnd(0, true) && !snapshot.hasMoreThan(0)) return null;
            return snapshot;
        } catch (Exception e) {
            return null;
        }
    }

    public static String extractCanonicalLiepinJobId(String rawJsonId, String href) {
        if (rawJsonId != null && rawJsonId.trim().matches("\\d+")) {
            return rawJsonId.trim();
        }
        if (href != null && !href.isBlank()) {
            Matcher qm = LIEPIN_QUERY_JOB_ID_PATTERN.matcher(href);
            if (qm.find()) return qm.group(1);
            Matcher pm = LIEPIN_JOB_ID_PATTERN.matcher(href);
            if (pm.find()) return pm.group(1);
        }
        return null;
    }

    private static Boolean liepinClosedStatus(JsonNode node) {
        String status = PlatformWebReadUtils.firstText(node, "jobStatusText", "statusDesc", "offlineText");
        if (status != null && status.matches(".*(?:下线|暂停|失效|关闭).*")) return true;
        if (Boolean.TRUE.equals(PlatformWebReadUtils.explicitBoolean(node.get("deleted")))) return true;
        Boolean active = PlatformWebReadUtils.explicitBoolean(node.get("jobStatus"));
        if (active != null) return !active;
        if ("在招".equals(status) || "招聘中".equals(status)) return false;
        return null;
    }

    private List<DetectedExpectation> extractExpectationsFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const out = [];
                      const seen = new Set();
                      const nodes = document.querySelectorAll(
                        '[class*="expect"] [class*="item"], [class*="intention"] [class*="item"], [data-selector*="expect"]'
                      );
                      for (const el of nodes) {
                        const t = (el.innerText || '').replace(/\\s+/g, ' ').trim();
                        if (!t || t.length < 2 || t.length > 80 || seen.has(t)) continue;
                        if (/^(添加|新增|编辑|管理|全部|推荐)/.test(t)) continue;
                        seen.add(t);
                        out.push(t);
                        if (out.length >= 12) break;
                      }
                      return out;
                    }
                    """);
            if (!(raw instanceof List<?> list)) return List.of();
            List<String> lines = new ArrayList<>();
            for (Object o : list) {
                if (o instanceof String line && !line.isBlank()) lines.add(line);
            }
            return parseDomExpectationLines(lines);
        } catch (Exception e) {
            return List.of();
        }
    }

    public static List<DetectedExpectation> parseDomExpectationLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) return List.of();
        List<DetectedExpectation> out = new ArrayList<>();
        Set<String> seenIds = new LinkedHashSet<>();
        for (String raw : lines) {
            if (raw == null) continue;
            String line = raw.replaceAll("\\s+", " ").trim();
            if (line.length() < 2 || line.length() > 80) continue;
            if (DOM_EXPECT_NOISE_PREFIX.matcher(line).find()) continue;
            String[] parts = line.split("[·|｜/\\s]+");
            String pos = parts.length > 0 ? parts[0].trim() : line;
            if (pos.length() < 2 || pos.length() > 30 || DOM_EXPECT_NOISE_PREFIX.matcher(pos).find()) continue;
            if (NON_CITY_TOKENS.contains(pos) || pos.matches(".*\\d+\\s*[-~—至]\\s*\\d+.*")) continue;
            int[] sal = PlatformWebReadUtils.parseSalaryKRange(line);
            String city = null;
            if (parts.length > 1) {
                String cand = parts[1].trim();
                if (!cand.isEmpty() && cand.length() <= 12 && !cand.matches(".*\\d.*")
                        && !NON_CITY_TOKENS.contains(cand) && !DOM_EXPECT_NOISE_PREFIX.matcher(cand).find()) {
                    city = cand;
                }
            }
            String salDesc = sal != null ? sal[0] + "-" + sal[1] + "K" : null;
            String expectId = "liepin:" + pos + "@" + (city != null ? city : "all");
            if (!seenIds.add(expectId)) continue;
            out.add(new DetectedExpectation(
                    expectId,
                    PlatformWebReadUtils.buildExpectLabel(pos, city, salDesc),
                    pos, null, city, null, salDesc,
                    sal != null ? sal[0] : null,
                    sal != null ? sal[1] : null
            ));
            if (out.size() >= 6) break;
        }
        return out;
    }

    private List<PlatformFavoriteItem> extractFavoritesFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const out = [];
                      const seen = new Set();
                      const links = document.querySelectorAll('a[href*="/job/"]');
                      for (const a of links) {
                        const href = a.href || a.getAttribute('href') || '';
                        if (href.includes('c_pc_home_page') || href.includes('pc_hp_mix')) continue;
                        const qm = href.match(/[?&](?:job_id|jobId)=(\\d+)/i);
                        const pm = href.match(/\\/job\\/(\\d+)\\.shtml/i);
                        const id = qm ? qm[1] : (pm ? pm[1] : '');
                        if (!id || seen.has(id)) continue;
                        seen.add(id);
                        const card = a.closest('[class*="card"], [class*="item"], li, tr') || a.parentElement;
                        const text = card ? (card.innerText || '') : (a.innerText || '');
                        const salMatch = text.match(/\\d+(?:\\.\\d+)?\\s*[-~—至]\\s*\\d+(?:\\.\\d+)?\\s*[kK千万wW](?:·\\d+薪)?/);
                        const closed = /职位已下线|该职位已暂停|职位已关闭/.test(text);
                        const titleEl = card ? card.querySelector('[class*="job-title"], [class*="title"], h3, h4') : null;
                        const compEl = card ? card.querySelector('[class*="company-name"], [class*="company"], [class*="comp-name"]') : null;
                        out.push({
                          key: id,
                          title: (titleEl?.innerText || a.innerText || '').trim(),
                          company: compEl ? (compEl.innerText || '').trim() : '',
                          salary: salMatch ? salMatch[0] : '',
                          url: href,
                          closed
                        });
                        if (out.length >= 60) break;
                      }
                      return out;
                    }
                    """);
            if (!(raw instanceof List<?> list)) return List.of();
            List<PlatformFavoriteItem> out = new ArrayList<>();
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                String key = str(m.get("key"));
                if (key == null || !key.matches("\\d+")) continue;
                String title = PlatformWebReadUtils.firstNonEmptyLine(str(m.get("title")));
                String company = PlatformWebReadUtils.firstNonEmptyLine(str(m.get("company")));
                out.add(new PlatformFavoriteItem(
                        key, null,
                        PlatformWebReadUtils.firstNonBlank(title, "猎聘收藏岗位"),
                        PlatformWebReadUtils.firstNonBlank(company, "未知公司"),
                        str(m.get("salary")), null, null, null, null, null, null, null, null, null,
                        PlatformWebReadUtils.firstNonBlank(str(m.get("url")), "https://www.liepin.com/job/" + key + ".shtml"),
                        null,
                        Boolean.TRUE.equals(m.get("closed"))
                ));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static boolean isLiepinFavoritePage(Page page) {
        return PlatformFeedSnapshots.isFavoriteListUrl(PlatformWebReadUtils.safePageUrl(page), DOMAIN);
    }

    private static boolean isExplicitEmptyFavoriteDom(Page page) {
        if (!isLiepinFavoritePage(page)) return false;
        try {
            Object raw = page.evaluate("""
                    () => {
                      const text = document.body?.innerText || '';
                      return /暂无收藏|还没有收藏|没有收藏的职位|空空如也|快去收藏/.test(text);
                    }
                    """);
            return Boolean.TRUE.equals(raw);
        } catch (Exception e) {
            return false;
        }
    }

    private static JsonNode unwrapData(JsonNode root) {
        return PlatformWebReadUtils.unwrapDataEnvelope(root, Set.of("0", "200"), "flag", Set.of("1"));
    }

    private static boolean validLiepinResponse(JsonNode root) {
        return PlatformWebReadUtils.validBusinessEnvelope(root, Set.of("0", "200"), "flag", Set.of("1"), true);
    }

    private static boolean isLiepinVerify(Page page) {
        String url = PlatformWebReadUtils.safePageUrl(page);
        if (PlatformWebReadUtils.isCommonVerificationUrl(url)) return true;
        try {
            return page.locator(".geetest_panel:visible, .nc-container:visible, [class*='captcha-modal']:visible, iframe[src*='captcha']:visible, iframe[src*='turing']:visible").count() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean waitForStableLiepinLoginRedirect(Page page) {
        if (!isLiepinLogin(page)) return false;
        java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger(0);
        PlatformWebReadUtils.waitUntil(page, () -> !isLiepinLogin(page) || polls.incrementAndGet() >= LOGIN_SETTLE_POLLS, 2_500);
        return isLiepinLogin(page);
    }

    static boolean isLiepinLoginUrl(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            URI uri = URI.create(url.trim());
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
            if ("passport.liepin.com".equals(host) || path.equals("/login") || path.startsWith("/login/")
                    || path.contains("/signin")) {
                return true;
            }
            String rawQuery = uri.getRawQuery();
            return ("www.liepin.com".equals(host) || "liepin.com".equals(host))
                    && (path.isEmpty() || "/".equals(path))
                    && rawQuery != null && LOGIN_BACK_URL_QUERY_PATTERN.matcher(rawQuery).find();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isLiepinLogin(Page page) {
        return isLiepinLoginUrl(PlatformWebReadUtils.safePageUrl(page));
    }

    private void recordRisk() {
        if (platformRiskCooldown != null) {
            platformRiskCooldown.recordPause(ScoringModels.PLATFORM_LIEPIN, Instant.now());
        }
    }

    private static String str(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
