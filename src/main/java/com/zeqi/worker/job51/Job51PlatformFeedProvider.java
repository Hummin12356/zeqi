package com.zeqi.worker.job51;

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
 * T-18B（P2-B）：51job（前程无忧）只读「自选求职意向探测」与「我的收藏拉取」实现。
 * <p>
 * 已按真实 2026 51job 端校准：
 * 1. 收藏夹入口为 https://www.51job.com/userset/my_collection?lang=c（兼容 i.51job.com 回退）；
 * 2. 兼容 51job 独有的 {"status":"1","resultbody":{...}} 响应封包；
 * 3. 访问 PlaywrightManager 时统一映射为 "51job" 键；严禁在重定向首页/404 时误抓推荐岗。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class Job51PlatformFeedProvider implements PlatformExpectationProvider, PlatformFavoriteSyncer {

    private static final String DOMAIN = "51job.com";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern JOB51_HTML_ID_PATTERN = Pattern.compile("/(\\d+)\\.html");
    private static final Pattern JOB51_QUERY_ID_PATTERN = Pattern.compile("[?&](?:jobId|jobid|cjobid)=(\\d+)");

    public static final String JOB51_MYJOB_URL = "https://we.51job.com/pc/my/myjob";
    public static final String JOB51_MODERN_RESUME_URL = "https://we.51job.com/pc/my/resume";
    public static final String JOB51_RESUME_URL = "https://i.51job.com/resume/standard_resume.php?lang=c";
    public static final String JOB51_COLLECTION_URL = "https://www.51job.com/userset/my_collection?lang=c";
    public static final String JOB51_LEGACY_COLLECTION_URL = "https://i.51job.com/userset/my_collection.php?lang=c";

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Override
    public boolean supportsExpectationDetection(String platform) {
        return ScoringModels.PLATFORM_JOB51.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public boolean supportsFavoriteSync(String platform) {
        return ScoringModels.PLATFORM_JOB51.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public ExpectationDetectionResult detectExpectations(String platform) {
        if (playwrightManager == null) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_ERROR, "浏览器管理器未就绪");
        }
        String key = PlatformWebReadUtils.toManagerPlatformKey(ScoringModels.PLATFORM_JOB51);
        if (!playwrightManager.isLoggedIn(key) && !playwrightManager.hasSavedSession(key)) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_NOT_LOGGED_IN,
                    "请先登录 51job 后再同步自选求职意向");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(key, this::detectJob51ExpectationsInTab);
        } catch (Exception e) {
            log.warn("51job 只读探测自选求职意向失败: {}", e.getMessage());
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_ERROR,
                    "探测 51job 自选意向失败，请确认登录状态后重试");
        }
    }

    @Override
    public FavoriteListFetchResult fetchFavoriteList(String platform) {
        if (playwrightManager == null) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_ERROR, "浏览器管理器未就绪");
        }
        String key = PlatformWebReadUtils.toManagerPlatformKey(ScoringModels.PLATFORM_JOB51);
        if (!playwrightManager.isLoggedIn(key) && !playwrightManager.hasSavedSession(key)) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_NOT_LOGGED_IN,
                    "请先登录 51job 后再同步收藏岗位");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(key, this::fetchJob51FavoritesInTab);
        } catch (Exception e) {
            log.warn("51job 只读拉取收藏岗位失败: {}", e.getMessage());
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_ERROR,
                    "读取 51job 收藏列表失败，请确认登录状态后重试");
        }
    }

    // ==================== Tab 内只读探测 ====================

    private ExpectationDetectionResult detectJob51ExpectationsInTab(Page page) {
        List<CapturedJson> capturedPayloads = new CopyOnWriteArrayList<>();
        page.onRequestFinished(req -> {
            try {
                Response resp = req.response();
                if (resp != null && PlatformWebReadUtils.isAllowedHost(resp.url(), List.of(DOMAIN))) {
                    PlatformWebReadUtils.captureJsonBodySafe(resp, capturedPayloads, payload -> {
                        if (playwrightManager != null) {
                            playwrightManager.recordConsumedPlatformApiResponse("51job", payload.url(), payload.body());
                        }
                    });
                }
            } catch (Exception ignored) {}
        });

        // 优先访问「我的51Job」首页（2026 真实自选求职意向标签页，如「网店店长(南宁)」「国内电商运营(南宁)」）
        page.navigate(JOB51_MYJOB_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        PlatformWebReadUtils.waitUntil(page, () -> hasNonEmptyExpectation(capturedPayloads)
                || !extractMyJobExpectationTabsFromDom(page).isEmpty()
                || isJob51Verify(page) || isJob51Login(page), 8_500);

        if (isJob51Verify(page)) {
            recordRisk();
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_RISK_PAUSED,
                    "探测 51job 自选意向时触发安全验证，已暂停保护账号");
        }
        if (isJob51Login(page)) {
            if (playwrightManager != null) playwrightManager.markLoginExpired("51job");
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_NOT_LOGGED_IN,
                    "51job 登录态已失效，请重新登录");
        }

        ExpectationSnapshot parsed = readExpectationSnapshot(capturedPayloads);
        if ((parsed == null || parsed.isEmpty()) && !PlatformWebReadUtils.isPageNotFound(page)) {
            List<DetectedExpectation> fromTabs = extractMyJobExpectationTabsFromDom(page);
            if (!fromTabs.isEmpty()) parsed = new ExpectationSnapshot(fromTabs, false);
        }
        if (parsed == null || parsed.isEmpty()) {
            logMyJobExpectationDiagnostics(page, capturedPayloads);
            // 二级入口：现代 SPA 简历页
            page.navigate(JOB51_MODERN_RESUME_URL, new Page.NavigateOptions()
                    .setTimeout(25_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            PlatformWebReadUtils.waitUntil(page, () -> hasNonEmptyExpectation(capturedPayloads)
                    || isJob51Verify(page) || isJob51Login(page), 7_500);
            if (isJob51Verify(page)) {
                recordRisk();
                return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_RISK_PAUSED,
                        "探测 51job 自选意向时触发安全验证，已暂停保护账号");
            }
            if (isJob51Login(page)) {
                if (playwrightManager != null) playwrightManager.markLoginExpired("51job");
                return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_NOT_LOGGED_IN,
                        "51job 登录态已失效，请重新登录");
            }
            ExpectationSnapshot fromResumeJson = readExpectationSnapshot(capturedPayloads);
            if (fromResumeJson != null && (!fromResumeJson.isEmpty() || parsed == null)) parsed = fromResumeJson;
        }
        if ((parsed == null || parsed.isEmpty()) && !PlatformWebReadUtils.isPageNotFound(page)) {
            List<DetectedExpectation> fromDom = extractExpectationsFromDom(page);
            if (!fromDom.isEmpty()) parsed = new ExpectationSnapshot(fromDom, false);
        }
        if (parsed == null || parsed.isEmpty()) {
            // 若落地在 51job 简历中心，尝试发现并进入在线简历编辑/详情页读取求职意向
            String discoveredResume = PlatformWebReadUtils.discoverNavUrl(
                    page, List.of("在线简历", "standard", "resume/edit", "resume/detail"), List.of("51job.com"));
            if (discoveredResume != null && !discoveredResume.equalsIgnoreCase(PlatformWebReadUtils.safePageUrl(page))) {
                try {
                    page.navigate(discoveredResume, new Page.NavigateOptions()
                            .setTimeout(20_000)
                            .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                    PlatformWebReadUtils.waitUntil(page, () -> hasNonEmptyExpectation(capturedPayloads)
                            || isJob51Verify(page) || isJob51Login(page), 6_000);
                    if (isJob51Verify(page)) {
                        recordRisk();
                        return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_RISK_PAUSED,
                                "探测 51job 自选意向时触发安全验证，已暂停保护账号");
                    }
                    if (!isJob51Login(page)) {
                        ExpectationSnapshot inner = readExpectationSnapshot(capturedPayloads);
                        if (inner != null && (!inner.isEmpty() || parsed == null)) parsed = inner;
                        if ((parsed == null || parsed.isEmpty()) && !PlatformWebReadUtils.isPageNotFound(page)) {
                            List<DetectedExpectation> innerDom = extractExpectationsFromDom(page);
                            if (!innerDom.isEmpty()) parsed = new ExpectationSnapshot(innerDom, false);
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        if (parsed == null || parsed.isEmpty()) {
            try {
                page.navigate(JOB51_RESUME_URL, new Page.NavigateOptions()
                        .setTimeout(20_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                PlatformWebReadUtils.waitUntil(page, () -> hasNonEmptyExpectation(capturedPayloads)
                        || isJob51Verify(page) || isJob51Login(page), 6_000);
                if (isJob51Verify(page)) {
                    recordRisk();
                    return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_RISK_PAUSED,
                            "探测 51job 自选意向时触发安全验证，已暂停保护账号");
                }
                if (isJob51Login(page)) {
                    if (playwrightManager != null) playwrightManager.markLoginExpired("51job");
                    return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_NOT_LOGGED_IN,
                            "51job 登录态已失效，请重新登录");
                }
                ExpectationSnapshot legacy = readExpectationSnapshot(capturedPayloads);
                if (legacy != null && (!legacy.isEmpty() || parsed == null)) parsed = legacy;
                if ((parsed == null || parsed.isEmpty()) && !PlatformWebReadUtils.isPageNotFound(page)) {
                    List<DetectedExpectation> fromLegacyDom = extractExpectationsFromDom(page);
                    if (!fromLegacyDom.isEmpty()) parsed = new ExpectationSnapshot(fromLegacyDom, false);
                }
            } catch (Exception ignored) {}
        }

        if (parsed == null || (parsed.isEmpty() && !parsed.authoritativeComplete())) {
            log.info("51job 自选求职意向未确认（落地页={}，捕获接口={}）",
                    PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)),
                    PlatformWebReadUtils.summarizeApiPaths(capturedPayloads));
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_ERROR,
                    "未能确认 51job 求职意向，请确认 51job 简历已填写求职意向后重试");
        }
        if (parsed.isEmpty()) {
            return ExpectationDetectionResult.success(ScoringModels.PLATFORM_JOB51,
                    "当前账号暂未配置 51job 求职意向", List.of(), true);
        }
        log.info("51job 自选求职意向探测完成（落地页={}）：共 {} 条",
                PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)), parsed.items().size());
        return ExpectationDetectionResult.success(
                ScoringModels.PLATFORM_JOB51,
                "已从 51job 同步 " + parsed.items().size() + " 条自选求职意向",
                parsed.items(), parsed.authoritativeComplete()
        );
    }

    private FavoriteListFetchResult fetchJob51FavoritesInTab(Page page) {
        List<CapturedJson> capturedPayloads = new CopyOnWriteArrayList<>();
        page.onRequestFinished(req -> {
            try {
                Response resp = req.response();
                if (resp != null && PlatformFeedSnapshots.isFavoriteListUrl(resp.url(), DOMAIN)) {
                    PlatformWebReadUtils.captureJsonBodySafe(resp, capturedPayloads, payload -> {
                        if (playwrightManager != null) {
                            playwrightManager.recordConsumedPlatformApiResponse("51job", payload.url(), payload.body());
                        }
                    });
                }
            } catch (Exception ignored) {}
        });

        page.navigate(JOB51_COLLECTION_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        PlatformWebReadUtils.waitUntil(page, () -> hasValidFavoritePayload(capturedPayloads)
                || hasCollectionDom(page)
                || isExplicitEmptyCollectionDom(page)
                || isJob51Verify(page) || isJob51Login(page), 9_000);

        if (isJob51Verify(page)) {
            recordRisk();
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_RISK_PAUSED,
                    "读取 51job 收藏列表时触发安全验证，已暂停保护账号");
        }
        if (isJob51Login(page)) {
            if (playwrightManager != null) playwrightManager.markLoginExpired("51job");
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_NOT_LOGGED_IN,
                    "51job 登录态已失效，请重新登录");
        }

        // 若现代页 404 或未确认，再回退旧版收藏路径
        if (!hasValidFavoritePayload(capturedPayloads) && !hasCollectionDom(page) && !isExplicitEmptyCollectionDom(page)) {
            try {
                page.navigate(JOB51_LEGACY_COLLECTION_URL, new Page.NavigateOptions()
                        .setTimeout(20_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                PlatformWebReadUtils.waitUntil(page, () -> hasValidFavoritePayload(capturedPayloads)
                        || hasCollectionDom(page)
                        || isExplicitEmptyCollectionDom(page)
                        || isJob51Verify(page) || isJob51Login(page), 6_000);
                if (isJob51Verify(page)) {
                    recordRisk();
                    return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_RISK_PAUSED,
                            "读取 51job 收藏列表时触发安全验证，已暂停保护账号");
                }
                if (isJob51Login(page)) {
                    if (playwrightManager != null) playwrightManager.markLoginExpired("51job");
                    return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_NOT_LOGGED_IN,
                            "51job 登录态已失效，请重新登录");
                }
            } catch (Exception ignored) {}
        }

        FavoriteSnapshot snapshot = PlatformFeedSnapshots.readCapturedFavorites(
                capturedPayloads, Job51PlatformFeedProvider::parseFavoriteResponse);

        List<PlatformFavoriteItem> items = snapshot.items();
        boolean explicitEmptyDom = false;
        if (items.isEmpty() && !snapshot.confirmedApiOk() && isJob51CollectionPage(page)
                && !PlatformWebReadUtils.isPageNotFound(page)) {
            items = extractFavoritesFromDom(page);
            explicitEmptyDom = items.isEmpty() && isExplicitEmptyCollectionDom(page);
        }

        if (!snapshot.confirmedApiOk() && items.isEmpty() && (!explicitEmptyDom || snapshot.truncated())) {
            log.info("51job 收藏列表未确认（落地页={}，捕获接口={}）",
                    PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)),
                    PlatformWebReadUtils.summarizeApiPaths(capturedPayloads));
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_JOB51, STATUS_ERROR,
                    "未能确认 51job 收藏列表，请确认收藏页可访问后重试");
        }
        return new FavoriteListFetchResult(
                ScoringModels.PLATFORM_JOB51,
                STATUS_SUCCESS,
                "已读取 51job 收藏列表共 " + items.size() + " 条",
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

    private static ExpectationSnapshot readExpectationSnapshot(List<CapturedJson> payloads) {
        return PlatformFeedSnapshots.bestExpectation(payloads, Job51PlatformFeedProvider::parseExpectationResponse);
    }

    public static ExpectationSnapshot parseExpectationResponse(CapturedJson payload) {
        if (!PlatformWebReadUtils.isAllowedHost(payload.url(), List.of(DOMAIN))) return null;
        return parseExpectationSnapshot(payload.body(), payload.url(), PlatformFeedSnapshots.isExpectationListUrl(payload.url(), DOMAIN));
    }

    private static ExpectationSnapshot parseExpectationSnapshot(String json, String url, boolean dedicatedEndpoint) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!validJob51Response(root)) return null;
            JsonNode data = unwrapJob51Body(root);
            if (data.isObject() && !PlatformWebReadUtils.validBusinessEnvelope(
                    data, Set.of("0", "1", "200"), "status", Set.of("1", "200", "ok"), false)) return null;
            List<JsonNode> arrays = new ArrayList<>();
            collectExpectArrays(data, arrays, 0);
            ExpectationSnapshot snapshot = PlatformFeedSnapshots.parseExpectationLists(root, data, url, arrays,
                    dedicatedEndpoint, Job51PlatformFeedProvider::parseSingleExpectNode);
            if (snapshot != null && (!snapshot.isEmpty() || snapshot.authoritativeComplete())) return snapshot;
            JsonNode single = findNestedObject(data,
                    List.of("jobIntention", "intention", "expectInfo", "careerObjective", "jobintent", "expect"), 0);
            DetectedExpectation item = parseSingleExpectNode(single);
            return item == null ? snapshot : new ExpectationSnapshot(List.of(item), false);
        } catch (Exception e) {
            return null;
        }
    }

    private static JsonNode findNestedObject(JsonNode node, List<String> keys, int depth) {
        if (node == null || !node.isObject() || depth > 3) return null;
        for (String k : keys) {
            JsonNode hit = PlatformWebReadUtils.getFieldIgnoreCase(node, k);
            if (hit != null && hit.isObject() && !hit.isEmpty()) return hit;
        }
        for (String wrapper : List.of("resume", "resumeInfo", "resumeDetail", "detail", "data", "resultbody")) {
            JsonNode child = PlatformWebReadUtils.getFieldIgnoreCase(node, wrapper);
            if (child != null && child.isObject()) {
                JsonNode nested = findNestedObject(child, keys, depth + 1);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private static void collectExpectArrays(JsonNode node, List<JsonNode> out, int depth) {
        if (node == null || depth > 3) return;
        if (!node.isObject()) return;
        for (String k : List.of("intentionList", "intention_list", "expectList", "expect_list",
                "jobIntentionList", "job_intention_list", "expectations", "intentions",
                "jobintentList", "job_intent_list", "intentList", "intent_list", "expectJobs", "expect_jobs")) {
            JsonNode arr = PlatformWebReadUtils.getFieldIgnoreCase(node, k);
            if (arr != null && arr.isArray()) out.add(arr);
        }
        for (String nested : List.of("resume", "resumeInfo", "resumeDetail", "detail", "data", "resultbody", "userInfo", "personInfo")) {
            JsonNode child = PlatformWebReadUtils.getFieldIgnoreCase(node, nested);
            if (child != null && child.isObject()) collectExpectArrays(child, out, depth + 1);
        }
    }

    private static DetectedExpectation parseSingleExpectNode(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        String positionName = PlatformWebReadUtils.firstText(node,
                "positionName", "position_name", "jobTitle", "job_title", "expectPosition", "expect_position",
                "funtypeName", "funtype_name", "expectJob", "expect_job",
                "jobName", "job_name", "expectJobName", "expect_job_name", "position", "funtype", "title");
        if (positionName == null || positionName.isBlank()) {
            JsonNode arr = PlatformWebReadUtils.firstArray(node, "funtypeList", "positionList", "expectJobs", "positions");
            List<String> names = PlatformWebReadUtils.extractStringList(arr, "name", "label", "funtypeName", "value");
            if (!names.isEmpty()) positionName = names.getFirst();
        }
        if (positionName == null || positionName.isBlank()) return null;

        String cityName = PlatformWebReadUtils.firstText(node,
                "jobAreaName", "job_area_name", "cityName", "city_name", "workCity", "work_city",
                "jobArea", "job_area", "city", "areaName", "area_name", "location", "expectArea", "expect_area");
        String cityCode = PlatformWebReadUtils.firstText(node,
                "jobAreaCode", "job_area_code", "cityCode", "city_code", "areaCode", "area_code");
        String salaryDesc = PlatformWebReadUtils.firstText(node,
                "salaryDesc", "salary_desc", "expectSalary", "expect_salary",
                "salaryName", "salary_name", "salary", "expectSalaryText", "providesalary");
        Integer minK = PlatformWebReadUtils.parseOptionalPositiveInt(node, "minSalary", "min_salary", "salaryMin", "lowSalary");
        Integer maxK = PlatformWebReadUtils.parseOptionalPositiveInt(node, "maxSalary", "max_salary", "salaryMax", "highSalary");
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
        String expectId = PlatformWebReadUtils.firstText(node, "intentionId", "intention_id", "expectId", "expect_id", "id");
        if (expectId == null || expectId.isBlank()) {
            expectId = "job51:" + positionName.trim() + "@" + (cityName != null ? cityName.trim() : "all");
        }
        String label = PlatformWebReadUtils.buildExpectLabel(positionName, cityName, salaryDesc);
        return new DetectedExpectation(
                expectId.trim(),
                label,
                positionName.trim(),
                PlatformWebReadUtils.firstText(node, "funtypeCode", "funtype_code", "positionCode", "position_code"),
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
        FavoriteApiPage p = parseFavoriteApiPage(json);
        return p != null ? p.items() : List.of();
    }

    private static FavoriteApiPage parseFavoriteApiPage(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !validJob51Response(root)) return null;
            JsonNode data = unwrapJob51Body(root);
            if (data.isObject() && !PlatformWebReadUtils.validBusinessEnvelope(
                    data, Set.of("0", "1", "200"), "status", Set.of("1", "200", "ok"), false)) return null;
            JsonNode arr = null;
            if (data.isArray()) {
                arr = data;
            } else if (data.isObject()) {
                JsonNode jobObj = PlatformWebReadUtils.getFieldIgnoreCase(data, "job");
                if (jobObj != null && jobObj.isObject() && jobObj.has("items") && jobObj.get("items").isArray()) {
                    arr = jobObj.get("items");
                }
                if (arr == null) {
                    for (String k : List.of("collectList", "collectionList", "favoriteList", "items", "jobList", "list", "records")) {
                        JsonNode cand = PlatformWebReadUtils.getFieldIgnoreCase(data, k);
                        if (cand != null && cand.isArray()) {
                            arr = cand;
                            break;
                        }
                    }
                }
            }
            if (arr == null || !arr.isArray()) return null;

            List<PlatformFavoriteItem> items = new ArrayList<>();
            for (JsonNode node : arr) {
                if (node == null || !node.isObject()) continue;
                String url = PlatformWebReadUtils.firstText(node, "jobHref", "jobUrl", "job_href", "url");
                String jobId = PlatformWebReadUtils.firstText(node, "jobId", "jobid", "cjobid", "id");
                if ((jobId == null || !jobId.matches("\\d+")) && url != null) {
                    jobId = extractJob51IdFromUrl(url);
                }
                if (jobId == null || !jobId.matches("\\d+")) continue;
                if (url == null || url.isBlank()) {
                    url = "https://jobs.51job.com/all/" + jobId + ".html";
                }
                String title = PlatformWebReadUtils.firstNonEmptyLine(
                        PlatformWebReadUtils.firstText(node, "jobName", "jobname", "jobTitle", "title"));
                String company = PlatformWebReadUtils.firstNonEmptyLine(
                        PlatformWebReadUtils.firstText(node, "companyName", "fullCompanyName", "coname", "coName", "company"));
                String salary = PlatformWebReadUtils.firstText(node, "provideSalaryString", "providesalary", "salary", "salaryDesc");
                String area = PlatformWebReadUtils.firstText(node, "jobAreaString", "workArea", "workarea", "jobArea", "cityName");
                String exp = PlatformWebReadUtils.firstText(node, "workYearString", "workYear", "workyear", "experience");
                String deg = PlatformWebReadUtils.firstText(node, "degreeString", "degree", "education");
                String ind = PlatformWebReadUtils.firstText(node, "companyIndustryType1Str", "industry", "companyIndustry");
                String scale = PlatformWebReadUtils.firstText(node, "companySizeString", "companySize", "companyScale");
                String stage = PlatformWebReadUtils.firstText(node, "companyTypeString", "companyType", "financingStage");
                String hrName = PlatformWebReadUtils.firstText(node, "hrName", "contactName");
                String hrPos = PlatformWebReadUtils.firstText(node, "hrPosition", "hrTitle");
                String hrActive = PlatformWebReadUtils.firstText(node, "hrActiveStatusGreen", "hrActiveStatus", "hrActiveText");
                List<String> tags = PlatformWebReadUtils.extractStringList(
                        PlatformWebReadUtils.firstArray(node, "jobTags", "jobTagsForOrder", "welfare", "tags"),
                        "name", "label");
                Boolean closed = job51ClosedStatus(node);

                items.add(new PlatformFavoriteItem(
                        jobId, null,
                        PlatformWebReadUtils.firstNonBlank(title, "51job收藏岗位"),
                        PlatformWebReadUtils.firstNonBlank(company, "未知公司"),
                        salary, area, exp, deg, ind, scale, stage,
                        hrName, hrPos, hrActive,
                        url,
                        PlatformWebReadUtils.joinLabelsJson(tags),
                        Boolean.TRUE.equals(closed), Boolean.FALSE.equals(closed)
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

    private static Boolean job51ClosedStatus(JsonNode node) {
        Boolean expired = PlatformWebReadUtils.explicitBoolean(PlatformWebReadUtils.getFieldIgnoreCase(node, "isExpired"));
        if (expired == null) expired = PlatformWebReadUtils.explicitBoolean(PlatformWebReadUtils.getFieldIgnoreCase(node, "isExpire"));
        String status = PlatformWebReadUtils.firstText(node, "jobStatus", "statusDesc", "expireText");
        if (status != null && status.matches(".*(?:暂停|下线|过期|失效|关闭).*")) return true;
        if ("在招".equals(status) || "招聘中".equals(status)) return false;
        return expired;
    }

    private void logMyJobExpectationDiagnostics(Page page, List<CapturedJson> capturedPayloads) {
        try {
            List<String> apiShapes = new ArrayList<>();
            for (CapturedJson cap : capturedPayloads) {
                String path = PlatformWebReadUtils.stripQueryForLog(cap.url());
                if (path.contains("dictionary") || path.contains("sync-search-his") || path.contains("uninterested-reason")) {
                    continue;
                }
                apiShapes.add(path + "=" + PlatformWebReadUtils.summarizeJsonKeysForLog(cap.body()));
                if (apiShapes.size() >= 15) break;
            }
            Object domDiag = page.evaluate("""
                    () => {
                      const norm = (s) => (s || '').replace(/[^\\u4e00-\\u9fa5A-Za-z0-9]/g, '');
                      const bodyText = document.body?.innerText || '';
                      const allEls = Array.from(document.querySelectorAll('a, button, span, div, li, p, label, em, i, b, h2, h3, h4'));
                      const addHits = [];
                      const bracketHits = [];
                      for (const el of allEls) {
                        const r = el.getBoundingClientRect();
                        if (!r || r.width <= 0 || r.height <= 0) continue;
                        const raw = (el.innerText || el.textContent || '').replace(/[\\uE000-\\uF8FF]/g, '').replace(/\\s+/g, ' ').trim();
                        if (!raw || raw.length > 50) continue;
                        if (norm(raw) === '添加求职意向' && addHits.length < 5) {
                          addHits.push(el.tagName.toLowerCase() + '@' + Math.round(r.left) + ',' + Math.round(r.top) + ',' + Math.round(r.width) + 'x' + Math.round(r.height) + ':len=' + raw.length);
                        }
                        if (r.top < 460 && r.height <= 80 && r.width <= 380 && /[（(][^（）()]{2,12}[)）]/.test(raw) && bracketHits.length < 10) {
                          bracketHits.push(el.tagName.toLowerCase() + '@' + Math.round(r.left) + ',' + Math.round(r.top) + ',' + Math.round(r.width) + 'x' + Math.round(r.height) + ':ch=' + (el.children ? el.children.length : 0) + ':len=' + raw.length);
                        }
                      }
                      return {
                        vw: window.innerWidth,
                        vh: window.innerHeight,
                        hasIntentionPhrase: bodyText.includes('添加求职意向') || bodyText.includes('求职意向'),
                        addHits,
                        bracketHits
                      };
                    }
                    """);
            log.info("51job myjob 诊断（落地页={}，dom={}，接口结构={}）",
                    PlatformWebReadUtils.stripQueryForLog(PlatformWebReadUtils.safePageUrl(page)),
                    domDiag,
                    apiShapes);
        } catch (Exception ignored) {}
    }

    private List<DetectedExpectation> extractMyJobExpectationTabsFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const out = [];
                      const seen = new Set();
                      const norm = (s) => (s || '').replace(/[^\\u4e00-\\u9fa5A-Za-z0-9]/g, '');
                      const cleanLabel = (s) => (s || '')
                        .replace(/[\\uE000-\\uF8FF]/g, '')
                        .replace(/\\s+/g, ' ')
                        .trim()
                        .replace(/\\s*([（(])\\s*/g, '$1')
                        .replace(/\\s*([)）])\\s*/g, '$1');
                      const tabRe = /^.+?[（(][^（）()]{2,12}[)）]$/;
                      // 按「添加求职意向」按钮所在同一水平行（垂直中心 ±32px 且位于按钮左侧）定位自选意向标签，
                      // 去除图标字形后匹配，兼容任意标签/外层容器，同时严格避开下方推荐岗位卡片与右侧个人卡片
                      const allEls = Array.from(document.querySelectorAll('a, button, span, div, li, p, label, em, i, b, h2, h3, h4'));
                      const addCandidates = allEls.filter(el => {
                        const rawText = el.innerText || el.textContent || '';
                        if (norm(rawText) !== '添加求职意向') return false;
                        const r = el.getBoundingClientRect();
                        return r && r.width > 0 && r.height > 0 && r.height <= 80;
                      });
                      if (addCandidates.length === 0) return [];
                      addCandidates.sort((a, b) => {
                        const ra = a.getBoundingClientRect();
                        const rb = b.getBoundingClientRect();
                        return (ra.width * ra.height) - (rb.width * rb.height);
                      });
                      const addBtn = addCandidates[0];
                      const addRect = addBtn.getBoundingClientRect();
                      const addMidY = addRect.top + addRect.height / 2;
                      const matchedEls = [];
                      for (const el of allEls) {
                        if (el === addBtn || el.contains(addBtn) || addBtn.contains(el)) continue;
                        const r = el.getBoundingClientRect();
                        if (!r || r.width <= 0 || r.height <= 0 || r.height > 80 || r.width > 360) continue;
                        const midY = r.top + r.height / 2;
                        if (Math.abs(midY - addMidY) > 32) continue;
                        if (r.right > addRect.left + 24) continue;
                        const t = cleanLabel(el.innerText || el.textContent || '');
                        if (!t || t.length < 4 || t.length > 36) continue;
                        if (/添加求职意向|搜索职位|升级VIP|编辑简历|我的申请|我的收藏/.test(t)) continue;
                        if (tabRe.test(t)) {
                          matchedEls.push({ el, left: r.left, text: t });
                        }
                      }
                      // 若父子节点同时命中，只保留最内层节点并按从左到右去重输出
                      const leaves = matchedEls.filter(item =>
                        !matchedEls.some(other => other !== item && item.el.contains(other.el))
                      );
                      leaves.sort((a, b) => a.left - b.left);
                      for (const h of leaves) {
                        if (seen.has(h.text)) continue;
                        seen.add(h.text);
                        out.push(h.text);
                        if (out.length >= 6) break;
                      }
                      return out;
                    }
                    """);
            if (!(raw instanceof List<?> list)) return List.of();
            return parseMyJobExpectationTabLabels(list);
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 解析 51job「我的51Job」自选求职意向标签文本（如「网店店长(南宁)」-> positionName=网店店长, cityName=南宁）。 */
    public static List<DetectedExpectation> parseMyJobExpectationTabLabels(List<?> rawLabels) {
        if (rawLabels == null || rawLabels.isEmpty()) return List.of();
        Pattern tabPattern = Pattern.compile("^(.+?)[（(]([^（）()]{2,12})[)）]$");
        Map<String, DetectedExpectation> dedup = new LinkedHashMap<>();
        for (Object o : rawLabels) {
            if (o == null) continue;
            String text = o.toString().trim();
            Matcher m = tabPattern.matcher(text);
            if (!m.matches()) continue;
            String pos = m.group(1).trim();
            String city = m.group(2).trim();
            if (pos.length() < 2 || pos.length() > 28 || city.matches(".*\\d.*")) continue;
            String expectId = "job51:" + pos + "@" + city;
            dedup.putIfAbsent(expectId, new DetectedExpectation(
                    expectId,
                    PlatformWebReadUtils.buildExpectLabel(pos, city, null),
                    pos, null, city, null, null, null, null
            ));
        }
        return new ArrayList<>(dedup.values());
    }

    private List<DetectedExpectation> extractExpectationsFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const out = [];
                      const seen = new Set();
                      const containers = document.querySelectorAll(
                        '#intention, [id*="intent"], [class*="intention"], [class*="expect"], .box_m'
                      );
                      for (const box of containers) {
                        const text = (box.innerText || '').trim();
                        if (!text || text.length < 4 || !/求职意向|期望职位|职能/.test(text)) continue;
                        const posMatch = text.match(/(?:职能|职位|期望职位)[：:\\s]+([^\\n\\r]{2,30})/);
                        const cityMatch = text.match(/(?:地点|城市|工作地点)[：:\\s]+([^\\n\\r]{2,20})/);
                        const salMatch = text.match(/(?:期望薪资|薪资)[：:\\s]+([^\\n\\r]{2,24})/);
                        if (posMatch && posMatch[1]) {
                          const key = posMatch[1].trim() + '|' + (cityMatch ? cityMatch[1].trim() : '');
                          if (!seen.has(key)) {
                            seen.add(key);
                            out.push({
                              position: posMatch[1].trim(),
                              city: cityMatch ? cityMatch[1].trim() : '',
                              salary: salMatch ? salMatch[1].trim() : ''
                            });
                          }
                        }
                        if (out.length >= 6) break;
                      }
                      return out;
                    }
                    """);
            if (!(raw instanceof List<?> list)) return List.of();
            List<DetectedExpectation> out = new ArrayList<>();
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                String pos = str(m.get("position"));
                if (pos == null || pos.length() < 2 || pos.length() > 35) continue;
                String city = str(m.get("city"));
                String salText = str(m.get("salary"));
                int[] sal = PlatformWebReadUtils.parseSalaryKRange(salText);
                String salDesc = sal != null ? sal[0] + "-" + sal[1] + "K" : salText;
                out.add(new DetectedExpectation(
                        "job51:" + pos + "@" + (city != null ? city : "all"),
                        PlatformWebReadUtils.buildExpectLabel(pos, city, salDesc),
                        pos, null, city, null, salDesc,
                        sal != null ? sal[0] : null,
                        sal != null ? sal[1] : null
                ));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<PlatformFavoriteItem> extractFavoritesFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const out = [];
                      const seen = new Set();
                      const links = document.querySelectorAll('a[href*="jobs.51job.com/"], a[href*="/pc/jobdetail"], a[href*="jobId="], a[href*="jobid="]');
                      for (const a of links) {
                        const href = a.href || a.getAttribute('href') || '';
                        const m1 = href.match(/\\/(\\d+)\\.html/);
                        const m2 = href.match(/[?&](?:jobId|jobid|cjobid)=(\\d+)/i);
                        const id = m1 ? m1[1] : (m2 ? m2[1] : '');
                        if (!id || seen.has(id)) continue;
                        seen.add(id);
                        const row = a.closest('.e, [class*="item"], [class*="card"], li, tr') || a.parentElement;
                        const text = row ? (row.innerText || '') : (a.innerText || '');
                        const compEl = row ? row.querySelector('.gs a, .cname, [class*="company"], [class*="comp"]') : null;
                        const salEl = row ? row.querySelector('.xz, .sal, [class*="salary"]') : null;
                        const areaEl = row ? row.querySelector('.dq, [class*="area"], [class*="city"]') : null;
                        const closed = /暂停招聘|职位已下线|职位已过期|已失效/.test(text);
                        out.push({
                          key: id,
                          title: (a.innerText || a.getAttribute('title') || '').trim(),
                          company: compEl ? (compEl.innerText || '').trim() : '',
                          salary: salEl ? (salEl.innerText || '').trim() : '',
                          area: areaEl ? (areaEl.innerText || '').trim() : '',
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
                        PlatformWebReadUtils.firstNonBlank(title, "51job收藏岗位"),
                        PlatformWebReadUtils.firstNonBlank(company, "未知公司"),
                        str(m.get("salary")), str(m.get("area")),
                        null, null, null, null, null, null, null, null,
                        PlatformWebReadUtils.firstNonBlank(str(m.get("url")), "https://jobs.51job.com/all/" + key + ".html"),
                        null,
                        Boolean.TRUE.equals(m.get("closed"))
                ));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static boolean isJob51CollectionPage(Page page) {
        return PlatformFeedSnapshots.isFavoriteListUrl(PlatformWebReadUtils.safePageUrl(page), DOMAIN);
    }

    private boolean hasCollectionDom(Page page) {
        if (!isJob51CollectionPage(page)) return false;
        // 必须命中带真实数字岗位 ID 的收藏链接，严禁把导航栏里的 jobs.51job.com 首页链接误判为列表已渲染
        return !extractFavoritesFromDom(page).isEmpty();
    }

    private static boolean isExplicitEmptyCollectionDom(Page page) {
        if (!isJob51CollectionPage(page)) return false;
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

    static JsonNode unwrapJob51Body(JsonNode root) {
        if (root == null || !root.isObject()) return root;
        JsonNode rb = PlatformWebReadUtils.getFieldIgnoreCase(root, "resultbody");
        if (rb != null && (rb.isObject() || rb.isArray())) return rb;
        JsonNode data = PlatformWebReadUtils.getFieldIgnoreCase(root, "data");
        if (data != null && (data.isObject() || data.isArray())) return data;
        JsonNode result = PlatformWebReadUtils.getFieldIgnoreCase(root, "result");
        if (result != null && (result.isObject() || result.isArray())) return result;
        return root;
    }

    static boolean validJob51Response(JsonNode root) {
        return PlatformWebReadUtils.validBusinessEnvelope(root, Set.of("0", "1", "200"), "status", Set.of("1", "200", "ok"), true);
    }

    private static String extractJob51IdFromUrl(String url) {
        if (url == null) return null;
        Matcher m1 = JOB51_HTML_ID_PATTERN.matcher(url);
        if (m1.find()) return m1.group(1);
        Matcher m2 = JOB51_QUERY_ID_PATTERN.matcher(url);
        if (m2.find()) return m2.group(1);
        return null;
    }

    private static boolean isJob51Verify(Page page) {
        String url = PlatformWebReadUtils.safePageUrl(page);
        if (PlatformWebReadUtils.isCommonVerificationUrl(url)) return true;
        try {
            return page.locator("p.waf-nc-title:visible, #nc_1_n1z:visible, .nc-container:visible, iframe[src*='captcha']:visible").count() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isJob51Login(Page page) {
        String url = PlatformWebReadUtils.safePageUrl(page);
        if (url.isBlank()) return false;
        try {
            URI uri = URI.create(url);
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
            return "login.51job.com".equals(host) || "passport.51job.com".equals(host)
                    || path.contains("/login") || path.contains("/signin");
        } catch (Exception e) {
            return false;
        }
    }

    private void recordRisk() {
        if (platformRiskCooldown != null) {
            platformRiskCooldown.recordPause(ScoringModels.PLATFORM_JOB51, Instant.now());
        }
    }

    private static String str(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
