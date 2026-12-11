package com.zeqi.worker.zhilian;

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
 * T-18B（P2-B）：智联招聘只读「自选求职期望探测」与「收藏岗位列表拉取」实现。
 * <p>
 * 严格遵循：
 * 1. 基于 PlaywrightManager.callWithReadOnlyTab 短生命周期只读标签页，零写操作；
 * 2. 全量同站点 JSON 抓包（onRequestFinished，限容限长）优先，等待真实业务数据而非首个元数据 JSON；
 * 3. 严格过滤「在线简历」等非求职意向元信息，收藏 DOM 兜底严格核验落地路径在收藏页。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ZhilianPlatformFeedProvider implements PlatformExpectationProvider, PlatformFavoriteSyncer {

    private static final String DOMAIN = "zhaopin.com";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern ZHILIAN_DETAIL_ID_PATTERN = Pattern.compile("/jobdetail/([A-Za-z0-9_-]+)\\.html?");
    private static final int FAVORITE_MAX_PAGES = 3;
    private static final Set<String> NON_EXPECTATION_TITLES = Set.of(
            "在线简历", "中文简历", "英文简历", "默认简历", "我的简历", "附件简历", "标准简历", "个人简历",
            "期望职位", "期望行业", "期望城市", "工作性质", "期望薪资", "期望月薪", "到岗时间", "求职状态", "求职类型"
    );

    public static final String ZHILIAN_RESUME_URL = "https://i.zhaopin.com/resume";
    public static final String ZHILIAN_JOBS_URL = "https://www.zhaopin.com/jobs/";
    public static final String ZHILIAN_COLLECTION_URL = "https://i.zhaopin.com/position/collect";

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Override
    public boolean supportsExpectationDetection(String platform) {
        return ScoringModels.PLATFORM_ZHILIAN.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public boolean supportsFavoriteSync(String platform) {
        return ScoringModels.PLATFORM_ZHILIAN.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public ExpectationDetectionResult detectExpectations(String platform) {
        if (playwrightManager == null) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_ERROR, "浏览器管理器未就绪");
        }
        String key = PlatformWebReadUtils.toManagerPlatformKey(ScoringModels.PLATFORM_ZHILIAN);
        if (!playwrightManager.isLoggedIn(key) && !playwrightManager.hasSavedSession(key)) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_NOT_LOGGED_IN,
                    "请先登录智联招聘后再同步自选求职期望");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(key, this::detectZhilianExpectationsInTab);
        } catch (Exception e) {
            log.warn("智联只读探测自选求职期望失败: {}", e.getMessage());
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_ERROR,
                    "探测智联自选期望失败，请确认登录状态后重试");
        }
    }

    @Override
    public FavoriteListFetchResult fetchFavoriteList(String platform) {
        if (playwrightManager == null) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_ERROR, "浏览器管理器未就绪");
        }
        String key = PlatformWebReadUtils.toManagerPlatformKey(ScoringModels.PLATFORM_ZHILIAN);
        if (!playwrightManager.isLoggedIn(key) && !playwrightManager.hasSavedSession(key)) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_NOT_LOGGED_IN,
                    "请先登录智联招聘后再同步收藏岗位");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(key, this::fetchZhilianFavoritesInTab);
        } catch (Exception e) {
            log.warn("智联只读拉取收藏列表失败: {}", e.getMessage());
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_ERROR,
                    "读取智联收藏列表失败，请确认登录状态后重试");
        }
    }

    // ==================== Tab 内只读探测 ====================

    private ExpectationDetectionResult detectZhilianExpectationsInTab(Page page) {
        List<CapturedJson> capturedPayloads = new CopyOnWriteArrayList<>();
        page.onRequestFinished(req -> {
            try {
                Response resp = req.response();
                if (resp != null && PlatformWebReadUtils.isAllowedHost(resp.url(), List.of(DOMAIN))) {
                    PlatformWebReadUtils.captureJsonBodySafe(resp, capturedPayloads, payload -> {
                        if (playwrightManager != null) {
                            playwrightManager.recordConsumedPlatformApiResponse("zhilian", payload.url(), payload.body());
                        }
                    });
                }
            } catch (Exception ignored) {}
        });

        page.navigate(ZHILIAN_RESUME_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        PlatformWebReadUtils.waitUntil(page, () -> hasNonEmptyExpectation(capturedPayloads)
                || isZhilianVerify(page) || isZhilianLogin(page), 9_000);

        if (isZhilianVerify(page)) {
            recordRisk();
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_RISK_PAUSED,
                    "探测智联自选期望时遇到安全验证，已暂停保护账号");
        }
        if (isZhilianLogin(page)) {
            if (playwrightManager != null) playwrightManager.markLoginExpired("zhilian");
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_NOT_LOGGED_IN,
                    "智联招聘登录态已失效，请重新登录");
        }

        ExpectationSnapshot parsed = readExpectationSnapshot(capturedPayloads);
        if (parsed == null || parsed.isEmpty()) {
            List<DetectedExpectation> fromResumeDom = extractExpectationsFromDom(page);
            if (!fromResumeDom.isEmpty()) parsed = new ExpectationSnapshot(fromResumeDom, false);
        }
        // 二级入口：访问智联推荐/岗位页捕获求职期望 Tab
        if (parsed == null || parsed.isEmpty()) {
            try {
                page.navigate(ZHILIAN_JOBS_URL, new Page.NavigateOptions()
                        .setTimeout(20_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                PlatformWebReadUtils.waitUntil(page, () -> hasNonEmptyExpectation(capturedPayloads)
                        || isZhilianVerify(page) || isZhilianLogin(page), 5_500);
                if (isZhilianVerify(page)) {
                    recordRisk();
                    return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_RISK_PAUSED,
                            "探测智联自选期望时遇到安全验证，已暂停保护账号");
                }
                if (isZhilianLogin(page)) {
                    if (playwrightManager != null) playwrightManager.markLoginExpired("zhilian");
                    return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_NOT_LOGGED_IN,
                            "智联招聘登录态已失效，请重新登录");
                }
                ExpectationSnapshot secondSnap = readExpectationSnapshot(capturedPayloads);
                if (secondSnap != null && (!secondSnap.isEmpty() || parsed == null)) {
                    parsed = secondSnap;
                }
                if (parsed == null || parsed.isEmpty()) {
                    List<DetectedExpectation> fromJobsDom = extractExpectationsFromDom(page);
                    if (!fromJobsDom.isEmpty()) parsed = new ExpectationSnapshot(fromJobsDom, false);
                }
            } catch (Exception ignored) {}
        }

        if (parsed == null || (parsed.isEmpty() && !parsed.authoritativeComplete())) {
            log.info("智联自选求职期望未确认（落地页={}，捕获接口={}）",
                    PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)),
                    PlatformWebReadUtils.summarizeApiPaths(capturedPayloads));
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_ERROR,
                    "未能确认智联自选求职期望，请稍后重试或确认智联在线简历已填写求职意向");
        }
        if (parsed.isEmpty()) {
            return ExpectationDetectionResult.success(ScoringModels.PLATFORM_ZHILIAN,
                    "当前账号暂未配置智联求职意向", List.of(), true);
        }
        log.info("智联自选求职期望探测完成（落地页={}）：共 {} 条",
                PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)), parsed.items().size());
        return ExpectationDetectionResult.success(
                ScoringModels.PLATFORM_ZHILIAN,
                "已从智联招聘同步 " + parsed.items().size() + " 条自选求职意向",
                parsed.items(), parsed.authoritativeComplete()
        );
    }

    private FavoriteListFetchResult fetchZhilianFavoritesInTab(Page page) {
        List<CapturedJson> capturedPayloads = new CopyOnWriteArrayList<>();
        page.onRequestFinished(req -> {
            try {
                Response resp = req.response();
                if (resp != null && PlatformFeedSnapshots.isFavoriteListUrl(resp.url(), DOMAIN)) {
                    PlatformWebReadUtils.captureJsonBodySafe(resp, capturedPayloads, payload -> {
                        if (playwrightManager != null) {
                            playwrightManager.recordConsumedPlatformApiResponse("zhilian", payload.url(), payload.body());
                        }
                    });
                }
            } catch (Exception ignored) {}
        });

        page.navigate(ZHILIAN_COLLECTION_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        PlatformWebReadUtils.waitUntil(page, () -> hasValidFavoritePayload(capturedPayloads)
                || isExplicitEmptyCollectionDom(page)
                || isZhilianVerify(page) || isZhilianLogin(page), 9_000);

        if (isZhilianVerify(page)) {
            recordRisk();
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_RISK_PAUSED,
                    "读取智联收藏列表时遇到安全验证，已暂停保护账号");
        }
        if (isZhilianLogin(page)) {
            if (playwrightManager != null) playwrightManager.markLoginExpired("zhilian");
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_NOT_LOGGED_IN,
                    "智联招聘登录态已失效，请重新登录");
        }

        FavoriteSnapshot snapshot = PlatformFeedSnapshots.readCapturedFavorites(
                capturedPayloads, ZhilianPlatformFeedProvider::parseFavoriteResponse);

        if (snapshot.items().isEmpty() && !snapshot.confirmedApiOk()) {
            snapshot = fetchFavoritePages(page);
            if (isZhilianVerify(page)) {
                recordRisk();
                return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_RISK_PAUSED,
                        "读取智联收藏列表时遇到安全验证，已暂停保护账号");
            }
            if (isZhilianLogin(page)) {
                if (playwrightManager != null) playwrightManager.markLoginExpired("zhilian");
                return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_NOT_LOGGED_IN,
                        "智联招聘登录态已失效，请重新登录");
            }
        }

        List<PlatformFavoriteItem> items = snapshot.items();
        boolean explicitEmptyDom = false;
        if (items.isEmpty() && !snapshot.confirmedApiOk() && isZhilianCollectionPage(page)
                && !PlatformWebReadUtils.isPageNotFound(page)) {
            items = extractFavoritesFromDom(page);
            explicitEmptyDom = items.isEmpty() && isExplicitEmptyCollectionDom(page);
        }

        if (!snapshot.confirmedApiOk() && items.isEmpty() && (!explicitEmptyDom || snapshot.truncated())) {
            log.info("智联收藏列表未确认（落地页={}，捕获接口={}）",
                    PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)),
                    PlatformWebReadUtils.summarizeApiPaths(capturedPayloads));
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_ZHILIAN, STATUS_ERROR,
                    "未能确认智联收藏列表，请确认收藏页可访问后重试");
        }
        return new FavoriteListFetchResult(
                ScoringModels.PLATFORM_ZHILIAN,
                STATUS_SUCCESS,
                "已读取智联收藏列表共 " + items.size() + " 条",
                items,
                snapshot.truncated(),
                snapshot.confirmedApiOk()
        );
    }

    private FavoriteSnapshot fetchFavoritePages(Page page) {
        for (String endpoint : List.of("https://fe-api.zhaopin.com/c/i/user/collect/list",
                "https://i.zhaopin.com/api/position/collect")) {
            Map<String, PlatformFavoriteItem> items = new LinkedHashMap<>();
            Integer reportedTotal = null;
            boolean completeRows = true;
            boolean truncated = false;
            boolean sawResponse = false;
            int maxPages = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                    ? 50 : FAVORITE_MAX_PAGES;
            for (int index = 1; index <= maxPages; index++) {
                String url = endpoint + "?pageIndex=" + index + "&pageSize=20";
                List<CapturedJson> payloads = PlatformWebReadUtils.fetchCandidateJsonInPage(page, List.of(url));
                if (isZhilianVerify(page) || isZhilianLogin(page)) break;
                FavoriteApiPage current = payloads.isEmpty() ? null : parseFavoriteResponse(payloads.getFirst());
                if (current == null) break;
                sawResponse = true;
                if (reportedTotal == null) reportedTotal = current.total();
                else if (current.total() != null && !reportedTotal.equals(current.total())) completeRows = false;
                completeRows &= current.allRowsParsed();
                int before = items.size();
                current.items().forEach(item -> items.putIfAbsent(item.externalJobKey(), item));
                completeRows &= items.size() - before == current.items().size();
                truncated = current.hasMoreThan(items.size()) || (reportedTotal != null && reportedTotal > items.size());
                if (completeRows && !truncated && current.confirmsEnd(items.size(), true)) {
                    return new FavoriteSnapshot(List.copyOf(items.values()), false, true);
                }
                if (!truncated || before == items.size() || index == maxPages) break;
                page.waitForTimeout(500);
            }
            if (sawResponse || isZhilianVerify(page) || isZhilianLogin(page)) {
                return new FavoriteSnapshot(List.copyOf(items.values()), truncated, false);
            }
        }
        return new FavoriteSnapshot(List.of(), false, false);
    }

    // ==================== 纯函数 JSON / DOM 解析器（支持单测覆盖） ====================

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

    private static ExpectationSnapshot readExpectationSnapshot(List<CapturedJson> payloads) {
        return PlatformFeedSnapshots.bestExpectation(payloads, ZhilianPlatformFeedProvider::parseExpectationResponse);
    }

    public static ExpectationSnapshot parseExpectationResponse(CapturedJson payload) {
        if (!PlatformWebReadUtils.isAllowedHost(payload.url(), List.of(DOMAIN))) return null;
        return parseExpectationSnapshot(payload.body(), payload.url(), PlatformFeedSnapshots.isExpectationListUrl(payload.url(), DOMAIN));
    }

    private static ExpectationSnapshot parseExpectationSnapshot(String json, String url, boolean dedicatedEndpoint) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!validZhilianResponse(root)) return null;
            JsonNode data = unwrapData(root);
            if (data == null) return null;
            List<JsonNode> arrays = new ArrayList<>();
            collectExpectationArrays(data, arrays, 0);
            ExpectationSnapshot snapshot = PlatformFeedSnapshots.parseExpectationLists(root, data, url, arrays,
                    dedicatedEndpoint, ZhilianPlatformFeedProvider::parseSingleExpectationNode);
            if (snapshot != null && (!snapshot.isEmpty() || snapshot.authoritativeComplete())) return snapshot;
            JsonNode single = findNestedObject(data,
                    List.of("jobIntention", "expectInfo", "intention", "careerObjective", "purpose"), 0);
            DetectedExpectation item = parseSingleExpectationNode(single);
            return item == null ? snapshot : new ExpectationSnapshot(List.of(item), false);
        } catch (Exception e) {
            return null;
        }
    }

    private static JsonNode findNestedObject(JsonNode node, List<String> targetKeys, int depth) {
        if (node == null || !node.isObject() || depth > 3) return null;
        for (String key : targetKeys) {
            JsonNode hit = PlatformWebReadUtils.getFieldIgnoreCase(node, key);
            if (hit != null && hit.isObject() && !hit.isEmpty()) return hit;
        }
        for (String wrapper : List.of("resume", "resumeDetail", "resumeContent", "userResume", "detail", "base")) {
            JsonNode child = PlatformWebReadUtils.getFieldIgnoreCase(node, wrapper);
            if (child != null && child.isObject()) {
                JsonNode nested = findNestedObject(child, targetKeys, depth + 1);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private static void collectExpectationArrays(JsonNode node, List<JsonNode> explicitOut, int depth) {
        if (node == null || depth > 3) return;
        if (!node.isObject()) return;
        for (String key : List.of("intentionList", "expectList", "jobExpectList", "jobIntentionList",
                "jobExpectations", "expectations", "jobIntentions", "purposes", "expectInfoList",
                "desiredPositions", "jobTargets", "preferredPositions", "careerIntentions", "jobIntents")) {
            JsonNode arr = PlatformWebReadUtils.getFieldIgnoreCase(node, key);
            if (arr != null && arr.isArray()) {
                explicitOut.add(arr);
            }
        }
        for (String nested : List.of("resume", "resumeDetail", "resumeContent", "userResume", "detail")) {
            JsonNode child = PlatformWebReadUtils.getFieldIgnoreCase(node, nested);
            if (child != null && child.isObject()) {
                collectExpectationArrays(child, explicitOut, depth + 1);
            }
        }
    }

    private static DetectedExpectation parseSingleExpectationNode(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        String positionName = PlatformWebReadUtils.firstText(node,
                "positionName", "jobTitle", "jobTypeName", "expectJobName", "expectPositionName",
                "subJobTypeName", "intentionJobName", "expectPosition", "desiredPosition", "title");
        if ((positionName == null || positionName.isBlank()) && PlatformWebReadUtils.firstArray(node, "jobTypes", "jobTypeList", "expectJobTypes") != null) {
            List<String> names = PlatformWebReadUtils.extractStringList(
                    PlatformWebReadUtils.firstArray(node, "jobTypes", "jobTypeList", "expectJobTypes"),
                    "name", "label", "jobTypeName", "subJobTypeName");
            if (!names.isEmpty()) positionName = names.getFirst();
        }
        if (positionName == null || positionName.isBlank()) return null;
        String trimmedPos = positionName.trim();
        if (NON_EXPECTATION_TITLES.contains(trimmedPos) || trimmedPos.length() < 2 || trimmedPos.length() > 40) {
            return null;
        }

        String expectId = PlatformWebReadUtils.firstText(node, "intentionId", "expectId", "id");
        String positionCode = PlatformWebReadUtils.firstText(node, "jobTypeCode", "positionCode", "subJobTypeCode");
        String cityName = PlatformWebReadUtils.firstText(node, "cityName", "workCityName", "workCity", "city", "locationName");
        String cityCode = PlatformWebReadUtils.firstText(node, "cityCode", "cityId", "workCityCode");
        String salaryDesc = PlatformWebReadUtils.firstText(node, "salaryDesc", "salaryName", "expectSalary", "salary");

        Integer minK = PlatformWebReadUtils.parseOptionalPositiveInt(node, "minSalary", "salaryMin", "lowSalary");
        Integer maxK = PlatformWebReadUtils.parseOptionalPositiveInt(node, "maxSalary", "salaryMax", "highSalary");
        if (minK != null && minK >= 1000) minK = Math.round(minK / 1000f);
        if (maxK != null && maxK >= 1000) maxK = Math.round(maxK / 1000f);
        if ((minK == null || maxK == null) && salaryDesc != null) {
            int[] parsed = PlatformWebReadUtils.parseSalaryKRange(salaryDesc);
            if (parsed != null) {
                if (minK == null) minK = parsed[0];
                if (maxK == null) maxK = parsed[1];
            }
        }
        if ((salaryDesc == null || salaryDesc.isBlank()) && minK != null && maxK != null) {
            salaryDesc = minK + "-" + maxK + "K";
        }
        if (expectId == null || expectId.isBlank()) {
            expectId = "zhilian:" + trimmedPos + "@" + (cityName != null ? cityName.trim() : "all");
        }
        String label = PlatformWebReadUtils.buildExpectLabel(trimmedPos, cityName, salaryDesc);
        return new DetectedExpectation(
                expectId.trim(),
                label,
                trimmedPos,
                positionCode,
                cityName != null && !cityName.matches("\\d+") ? cityName.trim() : null,
                cityCode != null && cityCode.matches("\\d+") ? cityCode : null,
                salaryDesc,
                minK,
                maxK
        );
    }

    public static FavoriteApiPage parseFavoriteResponse(CapturedJson payload) {
        return PlatformFeedSnapshots.isFavoriteListUrl(payload.url(), DOMAIN) ? parseFavoriteApiPage(payload.body()) : null;
    }

    public static List<PlatformFavoriteItem> parseFavoritesFromJson(String json) {
        FavoriteApiPage page = parseFavoriteApiPage(json);
        return page != null ? page.items() : List.of();
    }

    private static FavoriteApiPage parseFavoriteApiPage(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !validZhilianResponse(root)) return null;
            JsonNode data = unwrapData(root);
            if (data == null) return null;
            JsonNode arr = null;
            if (data.isArray()) {
                arr = data;
            } else if (data.isObject()) {
                for (String k : List.of("collectList", "favoriteList", "collectionList", "jobList", "results", "list", "items")) {
                    JsonNode cand = PlatformWebReadUtils.getFieldIgnoreCase(data, k);
                    if (cand != null && cand.isArray()) {
                        arr = cand;
                        break;
                    }
                }
            }
            if (arr == null || !arr.isArray()) return null;

            List<PlatformFavoriteItem> items = new ArrayList<>();
            for (JsonNode raw : arr) {
                if (raw == null || !raw.isObject()) continue;
                JsonNode node = raw.has("position") && raw.get("position").isObject() ? raw.get("position") : raw;
                String jobKey = PlatformWebReadUtils.firstText(node, "jobNumber", "positionNumber", "number", "jobId");
                String url = PlatformWebReadUtils.firstText(node, "positionUrl", "positionURL", "jobUrl", "url");
                if ((jobKey == null || jobKey.isBlank()) && url != null) {
                    Matcher m = ZHILIAN_DETAIL_ID_PATTERN.matcher(url);
                    if (m.find()) jobKey = m.group(1);
                }
                if (jobKey == null || !jobKey.matches("[A-Za-z0-9_-]{1,128}")) continue;
                if (url == null || url.isBlank()) {
                    url = "https://www.zhaopin.com/jobdetail/" + jobKey.trim() + ".htm";
                }
                String jobName = PlatformWebReadUtils.firstText(node, "jobName", "positionName", "name", "title");
                String companyName = PlatformWebReadUtils.firstText(node, "companyName", "orgName");
                if (companyName == null && node.has("company") && node.get("company").isObject()) {
                    companyName = PlatformWebReadUtils.firstText(node.get("company"), "name", "companyName");
                }
                String salary = PlatformWebReadUtils.firstText(node, "salary60", "salaryReal", "salary");
                String city = PlatformWebReadUtils.firstText(node, "workCity", "cityName", "city");
                String district = PlatformWebReadUtils.firstText(node, "cityDistrict", "district");
                String location = (city != null && district != null && !city.contains(district))
                        ? city + "·" + district : PlatformWebReadUtils.firstNonBlank(city, district);
                String exp = PlatformWebReadUtils.firstText(node, "workingExp", "workExp", "experience");
                String deg = PlatformWebReadUtils.firstText(node, "education", "eduLevel", "degree");
                String industry = PlatformWebReadUtils.firstText(node, "industryName", "industry");
                String scale = PlatformWebReadUtils.firstText(node, "companySize", "companyScale");
                String financing = PlatformWebReadUtils.firstText(node, "propertyName", "financingStage");
                JsonNode staff = PlatformWebReadUtils.firstObject(node, "staffCard", "staff", "hr");
                String hrName = staff != null ? PlatformWebReadUtils.firstText(staff, "staffName", "name", "hrName") : null;
                String hrPos = staff != null ? PlatformWebReadUtils.firstText(staff, "hrJob", "staffTitle", "title") : null;
                String hrActive = staff != null ? PlatformWebReadUtils.firstText(staff, "hrStateInfo", "activeDesc", "activeStatus") : null;
                List<String> tags = PlatformWebReadUtils.extractStringList(
                        PlatformWebReadUtils.firstArray(node, "jobSkillTags", "welfareTagList", "skillLabel", "tags"),
                        "name", "value", "label");
                Boolean entryClosed = zhilianClosedStatus(raw);
                Boolean detailClosed = zhilianClosedStatus(node);
                boolean closed = Boolean.TRUE.equals(entryClosed) || Boolean.TRUE.equals(detailClosed);
                boolean active = !closed && (Boolean.FALSE.equals(entryClosed) || Boolean.FALSE.equals(detailClosed));

                items.add(new PlatformFavoriteItem(
                        jobKey.trim(), null,
                        PlatformWebReadUtils.firstNonBlank(jobName, "智联收藏岗位"),
                        PlatformWebReadUtils.firstNonBlank(companyName, "未知公司"),
                        salary, location, exp, deg, industry, scale, financing,
                        hrName, hrPos, hrActive,
                        url,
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

    private static Boolean zhilianClosedStatus(JsonNode node) {
        String status = PlatformWebReadUtils.firstText(node, "statusDesc", "positionStatusName", "offlineReason");
        if (status != null && status.matches(".*(?:下线|停止|过期|关闭|失效).*")) return true;
        Boolean offline = PlatformWebReadUtils.explicitBoolean(node.get("isOffline"));
        Boolean active = PlatformWebReadUtils.explicitBoolean(node.get("positionStatus"));
        if (Boolean.TRUE.equals(offline) || Boolean.FALSE.equals(active)) return true;
        if ("在招".equals(status) || "招聘中".equals(status) || Boolean.TRUE.equals(active)) return false;
        return offline;
    }

    private List<DetectedExpectation> extractExpectationsFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const out = [];
                      const seen = new Set();
                      const sel = '[class*="intention"] [class*="item"], [class*="expect"] [class*="item"], [class*="purpose"] [class*="item"]';
                      const nodes = Array.from(document.querySelectorAll(sel));
                      for (const el of nodes) {
                        // 跳过嵌套子字段节点（防止把同一条意向里的薪资/城市/行业拆成多条伪期望）
                        if (el.parentElement && el.parentElement.closest(sel)) continue;
                        const lines = (el.innerText || '').split(/\\r?\\n/)
                          .map(s => s.replace(/\\s+/g, ' ').trim())
                          .filter(s => s.length > 0 && !/^(编辑|删除|添加|新增|修改|全职|兼职|实习)$/.test(s));
                        const joined = lines.join(' | ');
                        if (!joined || joined.length < 2 || joined.length > 140 || seen.has(joined)) continue;
                        if (/^(添加|新增|编辑|管理|全部|推荐|求职意向|在线简历|中文简历|英文简历)/.test(joined)) continue;
                        seen.add(joined);
                        out.push(lines);
                        if (out.length >= 8) break;
                      }
                      return out;
                    }
                    """);
            if (!(raw instanceof List<?> list)) return List.of();
            return parseDomExpectationRows(list);
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * 过滤掉纯薪资、纯城市、纯行业列表等子字段碎片，按整行卡片还原智联自选求职意向（支持单测覆盖）。
     */
    public static List<DetectedExpectation> parseDomExpectationRows(List<?> rows) {
        if (rows == null || rows.isEmpty()) return List.of();
        Map<String, DetectedExpectation> dedup = new LinkedHashMap<>();
        for (Object o : rows) {
            List<String> tokens = new ArrayList<>();
            if (o instanceof List<?> sub) {
                for (Object item : sub) {
                    if (item != null && !item.toString().isBlank()) tokens.add(item.toString().trim());
                }
            } else if (o instanceof String s && !s.isBlank()) {
                for (String p : s.split("[|\\r\\n]+")) {
                    if (!p.isBlank()) tokens.add(p.trim());
                }
            }
            if (tokens.isEmpty()) continue;

            String pos = null;
            String city = null;
            int[] sal = null;
            for (String tk : tokens) {
                String clean = tk.trim();
                if (clean.isEmpty()) continue;
                int[] maybeSal = PlatformWebReadUtils.parseSalaryKRange(clean);
                if (maybeSal != null) {
                    if (sal == null) sal = maybeSal;
                    // 若该段本身就是纯薪资（如 "6000-10000元/月"），不作为职位名
                    if (clean.matches("^\\d+(?:\\.\\d+)?\\s*[-~—至]\\s*\\d+(?:\\.\\d+)?\\s*(?:元|k|K|千|万|w|W).*")) {
                        continue;
                    }
                    // 同一行拼着「数据分析师 6000-10000元/月」时剥离薪资后取职位名
                    String stripped = clean.replaceAll("\\d+(?:\\.\\d+)?\\s*[-~—至]\\s*\\d+(?:\\.\\d+)?\\s*(?:元|k|K|千|万|w|W)(?:/月)?.*", "").trim();
                    if (pos == null && isLikelyPositionToken(stripped)) {
                        pos = stripped;
                    }
                    continue;
                }
                if (isLikelyIndustryToken(clean)) continue;
                if (pos == null) {
                    if (isLikelyPositionToken(clean)) pos = clean;
                } else if (city == null && clean.length() >= 2 && clean.length() <= 6
                        && !clean.matches(".*\\d.*") && !clean.contains("、") && !clean.contains("/")) {
                    city = clean;
                }
            }
            // 单列碎片如果既无职位特征又像纯城市/纯行业，直接跳过
            if (pos == null || (tokens.size() == 1 && isLikelyCityOnlyToken(pos))) continue;
            String salDesc = sal != null ? sal[0] + "-" + sal[1] + "K" : null;
            String expectId = "zhilian:" + pos + "@" + (city != null ? city : "all");
            dedup.putIfAbsent(expectId, new DetectedExpectation(
                    expectId,
                    PlatformWebReadUtils.buildExpectLabel(pos, city, salDesc),
                    pos, null, city, null, salDesc,
                    sal != null ? sal[0] : null,
                    sal != null ? sal[1] : null
            ));
        }
        return new ArrayList<>(dedup.values());
    }

    private static boolean isLikelyPositionToken(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.length() < 2 || t.length() > 30) return false;
        if (NON_EXPECTATION_TITLES.contains(t)) return false;
        if (t.startsWith("请选择") || t.startsWith("请输入") || t.startsWith("请填写")
                || t.contains("如：") || t.matches(".*\\b\\d+/\\d+\\b.*")) {
            return false;
        }
        if (t.matches("^\\d+(?:\\.\\d+)?\\s*[-~—至].*")) return false;
        if (isLikelyIndustryToken(t)) return false;
        return !t.matches("^(月|年|全职|兼职|实习|不限|面议|在职|离职).*");
    }

    private static boolean isLikelyIndustryToken(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.contains("、") || t.contains("IT服务") || t.contains("产业互联网")) return true;
        return t.matches("^(互联网电商|电子商务|互联网|计算机软件|软件服务|电子技术|金融|教育培训|房地产|制造业|快消|物流|零售|医疗健康|广告传媒)$");
    }

    private static boolean isLikelyCityOnlyToken(String s) {
        if (s == null) return false;
        String t = s.trim();
        return t.length() <= 3 && t.matches("^(北京|上海|广州|深圳|杭州|成都|武汉|南京|西安|重庆|苏州|天津|长沙|郑州|东莞|青岛|沈阳|宁波|昆明|合肥|佛山|福州|厦门|济南|无锡|南宁|贵阳|太原|石家庄|哈尔滨|长春|南昌|海口|兰州|银川|西宁|拉萨|呼和浩特|乌鲁木齐)市?$");
    }

    private List<PlatformFavoriteItem> extractFavoritesFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const out = [];
                      const seen = new Set();
                      const links = document.querySelectorAll('a[href*="/jobdetail/"], a[href*="jobs.zhaopin.com/"]');
                      for (const a of links) {
                        const href = a.href || a.getAttribute('href') || '';
                        const m = href.match(/\\/(?:jobdetail\\/)?([A-Za-z0-9_-]+)\\.html?/i);
                        if (!m || seen.has(m[1])) continue;
                        seen.add(m[1]);
                        const card = a.closest('[class*="item"], [class*="card"], li, tr') || a.parentElement;
                        const text = card ? (card.innerText || '') : (a.innerText || '');
                        const salMatch = text.match(/\\d+(?:\\.\\d+)?\\s*[-~—至]\\s*\\d+(?:\\.\\d+)?\\s*[kK千万wW]/);
                        const closed = /职位已下线|已停止招聘|已过期|职位已关闭/.test(text);
                        const compEl = card ? card.querySelector('[class*="company"], [class*="org"]') : null;
                        out.push({
                          key: m[1],
                          title: (a.innerText || '').trim(),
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
                if (key == null) continue;
                String title = PlatformWebReadUtils.firstNonEmptyLine(str(m.get("title")));
                String company = PlatformWebReadUtils.firstNonEmptyLine(str(m.get("company")));
                out.add(new PlatformFavoriteItem(
                        key, null,
                        PlatformWebReadUtils.firstNonBlank(title, "智联收藏岗位"),
                        PlatformWebReadUtils.firstNonBlank(company, "未知公司"),
                        str(m.get("salary")), null, null, null, null, null, null, null, null, null,
                        PlatformWebReadUtils.firstNonBlank(str(m.get("url")), "https://www.zhaopin.com/jobdetail/" + key + ".htm"),
                        null,
                        Boolean.TRUE.equals(m.get("closed"))
                ));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static boolean isZhilianCollectionPage(Page page) {
        return PlatformFeedSnapshots.isFavoriteListUrl(PlatformWebReadUtils.safePageUrl(page), DOMAIN);
    }

    private static boolean isExplicitEmptyCollectionDom(Page page) {
        if (!isZhilianCollectionPage(page)) return false;
        try {
            Object raw = page.evaluate("""
                    () => {
                      const text = document.body?.innerText || '';
                      return /暂无收藏|还没有收藏|没有收藏的职位|收藏夹为空/.test(text);
                    }
                    """);
            return Boolean.TRUE.equals(raw);
        } catch (Exception e) {
            return false;
        }
    }

    private static JsonNode unwrapData(JsonNode root) {
        return PlatformWebReadUtils.unwrapDataEnvelope(root, Set.of("0", "200"), "status", Set.of("0", "1", "200", "ok"));
    }

    private static boolean validZhilianResponse(JsonNode root) {
        return PlatformWebReadUtils.validBusinessEnvelope(root, Set.of("0", "200"), "status", Set.of("0", "1", "200", "ok"), true);
    }

    private static boolean isZhilianVerify(Page page) {
        String url = PlatformWebReadUtils.safePageUrl(page);
        if (PlatformWebReadUtils.isCommonVerificationUrl(url)) return true;
        try {
            return page.locator(".nc-container:visible, #nc_1_n1z:visible, .geetest_panel:visible, iframe[src*='captcha']:visible").count() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isZhilianLogin(Page page) {
        String url = PlatformWebReadUtils.safePageUrl(page);
        if (url.isBlank()) return false;
        try {
            URI uri = URI.create(url);
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
            return "passport.zhaopin.com".equals(host) || "login.zhaopin.com".equals(host)
                    || path.contains("/login") || path.contains("/signin");
        } catch (Exception e) {
            return false;
        }
    }

    private void recordRisk() {
        if (platformRiskCooldown != null) {
            platformRiskCooldown.recordPause(ScoringModels.PLATFORM_ZHILIAN, Instant.now());
        }
    }

    private static String str(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
