package com.zeqi.worker.boss;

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
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.manager.PlaywrightManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * T-18（P2-A）：Boss 直聘只读「自选求职期望探测」与「感兴趣/收藏列表拉取」实现。
 * <p>
 * 严格遵循：
 * 1. 全程基于 PlaywrightManager.callWithReadOnlyTab 短生命周期只读标签页，绝不修改平台期望或发起沟通；
 * 2. 多候选网络抓包优先 + 同源只读接口探测 + 页面 DOM 解析兜底，抵御前端改版；
 * 3. 命中登录失效或安全验证立即优雅退回，保护账号安全。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BossPlatformFeedProvider implements PlatformExpectationProvider, PlatformFavoriteSyncer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SALARY_K_PATTERN = Pattern.compile("(\\d{1,3})\\s*[-~—至]\\s*(\\d{1,3})\\s*[kK千]?");
    private static final Pattern DETAIL_ID_PATTERN = Pattern.compile("/job_detail/([A-Za-z0-9_-]+)\\.html");
    private static final int FAVORITE_MAX_PAGES = 3;

    public static final String BOSS_RECOMMEND_URL = "https://www.zhipin.com/web/geek/jobs";
    public static final String BOSS_JOBS_URL = "https://www.zhipin.com/web/geek/jobs";
    /** Boss 个人中心（含「感兴趣」收藏标签页，真实接口 /wapi/zprelation/interaction/geekGetJob?tag=4&isActive=true） */
    public static final String BOSS_COLLECT_URL = "https://www.zhipin.com/web/geek/recommend";

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Override
    public boolean supportsExpectationDetection(String platform) {
        return ScoringModels.PLATFORM_BOSS.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public boolean supportsFavoriteSync(String platform) {
        return ScoringModels.PLATFORM_BOSS.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public ExpectationDetectionResult detectExpectations(String platform) {
        if (playwrightManager == null) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_ERROR, "浏览器管理器未就绪");
        }
        if (!playwrightManager.isLoggedIn("boss") && !playwrightManager.hasSavedSession("boss")) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_NOT_LOGGED_IN, "请先登录 Boss 直聘后再同步自选求职期望");
        }
        try {
            return playwrightManager.callWithReadOnlyTab("boss", this::detectBossExpectationsInTab);
        } catch (Exception e) {
            log.warn("Boss 只读探测自选求职期望失败: {}", e.getMessage());
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_ERROR, "探测 Boss 自选期望失败，请确认登录状态后重试");
        }
    }

    @Override
    public FavoriteListFetchResult fetchFavoriteList(String platform) {
        if (playwrightManager == null) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_ERROR, "浏览器管理器未就绪");
        }
        if (!playwrightManager.isLoggedIn("boss") && !playwrightManager.hasSavedSession("boss")) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_NOT_LOGGED_IN, "请先登录 Boss 直聘后再同步收藏岗位");
        }
        try {
            return playwrightManager.callWithReadOnlyTab("boss", this::fetchBossFavoritesInTab);
        } catch (Exception e) {
            log.warn("Boss 只读拉取收藏列表失败: {}", e.getMessage());
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_ERROR, "读取 Boss 感兴趣/收藏列表失败，请确认登录状态后重试");
        }
    }

    // ==================== Tab 内只读探测逻辑 ====================

    private ExpectationDetectionResult detectBossExpectationsInTab(Page page) {
        List<String> capturedPayloads = new CopyOnWriteArrayList<>();
        page.onResponse((Response resp) -> {
            try {
                String url = resp.url();
                if (resp.status() == 200 && url != null && isExpectationCandidateUrl(url)) {
                    String body = resp.text();
                    if (playwrightManager != null) {
                        playwrightManager.recordConsumedPlatformApiResponse(ScoringModels.PLATFORM_BOSS, url, body);
                    }
                    if (parseExpectationSnapshot(body) != null) {
                        capturedPayloads.add(body);
                    }
                }
            } catch (Exception ignored) {}
        });

        page.navigate(BOSS_RECOMMEND_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        waitUntil(page, () -> !capturedPayloads.isEmpty() || isBossSecurityVerify(page) || isBossLoginPage(page) || hasExpectDom(page), 7_000);

        if (isBossSecurityVerify(page)) {
            if (platformRiskCooldown != null) platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now());
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_RISK_PAUSED, "探测自选期望时遇到安全验证，已暂停保护账号");
        }
        if (isBossLoginPage(page)) {
            if (playwrightManager != null) playwrightManager.markLoginExpired("boss");
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_NOT_LOGGED_IN, "Boss 直聘登录态已失效，请重新登录");
        }

        List<DetectedExpectation> parsed = readExpectationSnapshot(capturedPayloads);
        if (parsed == null) {
            List<String> directBodies = fetchCandidateJsonInPage(page, List.of(
                    "/wapi/zpgeek/pc/recommend/expect/list.json",
                    "/wapi/zpgeek/geek/getJobExpectList.json",
                    "/wapi/zpgeek/geek/expect/list.json",
                    "/wapi/zpgeek/pc/job/expect/list.json"
            ));
            parsed = readExpectationSnapshot(directBodies);
        }
        if (isBossSecurityVerify(page)) {
            if (platformRiskCooldown != null) platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now());
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_RISK_PAUSED,
                    "探测自选期望时遇到安全验证，已暂停保护账号");
        }
        if (isBossLoginPage(page)) {
            if (playwrightManager != null) playwrightManager.markLoginExpired("boss");
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_NOT_LOGGED_IN,
                    "Boss 直聘登录态已失效，请重新登录");
        }
        boolean authoritativeComplete = parsed != null;
        if (parsed == null) {
            List<DetectedExpectation> fromDom = extractExpectationsFromDom(page);
            if (!fromDom.isEmpty()) parsed = fromDom;
        }
        if (parsed == null) {
            return ExpectationDetectionResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_ERROR,
                    "未能确认 Boss 自选期望列表，请稍后重试");
        }
        if (parsed.isEmpty()) {
            return ExpectationDetectionResult.success(ScoringModels.PLATFORM_BOSS,
                    "当前账号暂未配置 Boss 自选求职期望", List.of(), true);
        }
        log.info("Boss 自选求职期望探测完成（落地页={}）：共探测到 {} 条", safePageUrl(page), parsed.size());
        return ExpectationDetectionResult.success(
                ScoringModels.PLATFORM_BOSS,
                "已从 Boss 直聘同步 " + parsed.size() + " 条自选求职期望",
                parsed, authoritativeComplete
        );
    }

    private FavoriteListFetchResult fetchBossFavoritesInTab(Page page) {
        List<String> capturedPayloads = new CopyOnWriteArrayList<>();
        page.onResponse((Response resp) -> {
            try {
                String url = resp.url();
                if (resp.status() == 200 && url != null && isFavoriteCandidateUrl(url)) {
                    String body = resp.text();
                    if (playwrightManager != null) {
                        playwrightManager.recordConsumedPlatformApiResponse(ScoringModels.PLATFORM_BOSS, url, body);
                    }
                    if (body != null && body.startsWith("{")) {
                        capturedPayloads.add(body);
                    }
                }
            } catch (Exception ignored) {}
        });

        page.navigate(BOSS_COLLECT_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        waitUntil(page, () -> isBossSecurityVerify(page) || isBossLoginPage(page) || hasFavoriteDom(page), 7_000);

        if (isBossSecurityVerify(page)) {
            if (platformRiskCooldown != null) platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now());
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_RISK_PAUSED, "读取收藏列表时遇到安全验证，已暂停保护账号");
        }
        if (isBossLoginPage(page)) {
            if (playwrightManager != null) playwrightManager.markLoginExpired("boss");
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_NOT_LOGGED_IN, "Boss 直聘登录态已失效，请重新登录");
        }

        Map<String, PlatformFavoriteItem> dedup = new LinkedHashMap<>();
        boolean confirmedApiOk = false;
        boolean truncated = false;
        boolean readApiPage = false;

        // 策略 1（实机校准主路径）：同源只读请求 /wapi/zprelation/interaction/geekGetJob?page=N&tag=4&isActive=true
        // 注意：Boss 实测 tag=4 代表“我感兴趣的/收藏”，且必须带 isActive=true（否则返回空），响应数组字段为 zpData.cardList
        int maxPages = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                ? 50 : FAVORITE_MAX_PAGES;
        for (int p = 1; p <= maxPages; p++) {
            String apiUrl = "/wapi/zprelation/interaction/geekGetJob?page=" + p + "&tag=4&isActive=true";
            List<String> bodies = fetchCandidateJsonInPage(page, List.of(apiUrl));
            if (isBossSecurityVerify(page)) {
                if (platformRiskCooldown != null) platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now());
                return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_RISK_PAUSED,
                        "读取收藏列表时遇到安全验证，已暂停保护账号");
            }
            if (isBossLoginPage(page)) {
                if (playwrightManager != null) playwrightManager.markLoginExpired("boss");
                return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_NOT_LOGGED_IN,
                        "Boss 直聘登录态已失效，请重新登录");
            }
            FavoriteApiPage result = bodies.isEmpty() ? null : parseFavoriteApiPage(bodies.getFirst());
            if (result == null) break;
            readApiPage = true;
            int before = dedup.size();
            for (PlatformFavoriteItem item : result.items()) {
                dedup.putIfAbsent(favoriteKey(item), item);
            }
            if (dedup.size() == before && (!result.items().isEmpty() || Boolean.TRUE.equals(result.hasMore()))) {
                break;
            }
            if (Boolean.FALSE.equals(result.hasMore())) {
                confirmedApiOk = true;
                truncated = false;
                break;
            }
            if (!Boolean.TRUE.equals(result.hasMore())) break;
            truncated = true;
            if (p < maxPages) page.waitForTimeout(500);
        }

        boolean favoriteTabClicked = false;
        // 策略 2（交互标签兜底）：点击个人中心「感兴趣」标签触发原生 XHR（只读列表页，绝不触碰任何聊天会话）
        if (!readApiPage && dedup.isEmpty()) {
            capturedPayloads.clear();
            try {
                Object clicked = page.evaluate("""
                    () => {
                      const spans = Array.from(document.querySelectorAll('span, div, a, li'));
                      const target = spans.find(el => {
                        const t = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim();
                        return /^感兴趣(\\s+\\d+)?$/.test(t) && el.children.length <= 2;
                      });
                      if (!target) return false;
                      target.click();
                      return true;
                    }
                    """);
                if (Boolean.TRUE.equals(clicked)) {
                    favoriteTabClicked = true;
                    waitUntil(page, () -> !capturedPayloads.isEmpty() || isBossSecurityVerify(page), 5_000);
                    if (isBossSecurityVerify(page)) {
                        if (platformRiskCooldown != null) platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now());
                        return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_RISK_PAUSED, "读取收藏列表时遇到安全验证，已暂停保护账号");
                    }
                    for (PlatformFavoriteItem item : parseFavoritesFromPayloads(capturedPayloads)) {
                        dedup.putIfAbsent(favoriteKey(item), item);
                    }
                }
            } catch (Exception ignored) {}
        }

        // 策略 3：仅在进入收藏标签后读取页面卡片。
        if (favoriteTabClicked && dedup.isEmpty()) {
            for (PlatformFavoriteItem item : extractFavoritesFromDom(page)) {
                dedup.putIfAbsent(favoriteKey(item), item);
            }
        }

        log.info("Boss 只读拉取感兴趣/收藏列表完成（落地页={}，接口确认={}）：共 {} 条",
                safePageUrl(page), confirmedApiOk, dedup.size());
        if (!readApiPage && dedup.isEmpty()) {
            return FavoriteListFetchResult.ofError(ScoringModels.PLATFORM_BOSS, STATUS_ERROR,
                    "未能确认 Boss 收藏列表，请稍后重试");
        }
        return new FavoriteListFetchResult(
                ScoringModels.PLATFORM_BOSS,
                STATUS_SUCCESS,
                "已读取 Boss 收藏/感兴趣列表共 " + dedup.size() + " 条",
                new ArrayList<>(dedup.values()),
                truncated,
                confirmedApiOk
        );
    }

    // ==================== 纯函数 JSON / DOM 解析器（支持单测覆盖） ====================

    public static List<DetectedExpectation> parseExpectationsFromPayloads(List<String> payloads) {
        List<DetectedExpectation> snapshot = readExpectationSnapshot(payloads);
        return snapshot != null ? snapshot : List.of();
    }

    private static List<DetectedExpectation> readExpectationSnapshot(List<String> payloads) {
        if (payloads == null) return null;
        List<DetectedExpectation> emptySnapshot = null;
        for (String payload : payloads) {
            List<DetectedExpectation> snapshot = parseExpectationSnapshot(payload);
            if (snapshot == null) continue;
            if (!snapshot.isEmpty()) return snapshot;
            emptySnapshot = snapshot;
        }
        return emptySnapshot;
    }

    public static List<DetectedExpectation> parseExpectationsFromJson(String json) {
        List<DetectedExpectation> snapshot = parseExpectationSnapshot(json);
        return snapshot != null ? snapshot : List.of();
    }

    private static List<DetectedExpectation> parseExpectationSnapshot(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !businessSucceeded(root)) return null;
            JsonNode data = root.has("zpData") ? root.get("zpData") : root;
            for (String key : List.of("expectList", "jobExpectList", "expectPositionList", "geekExpectList")) {
                JsonNode array = data.path(key);
                if (!array.isArray()) continue;
                Map<String, DetectedExpectation> expectations = new LinkedHashMap<>();
                for (JsonNode item : array) {
                    DetectedExpectation parsed = parseSingleExpectationNode(item);
                    if (parsed == null) return null;
                    if (expectations.putIfAbsent(parsed.expectId(), parsed) != null) return null;
                }
                return new ArrayList<>(expectations.values());
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean businessSucceeded(JsonNode root) {
        JsonNode code = root.path("code");
        return (code.isIntegralNumber() && code.canConvertToInt() && code.intValue() == 0)
                || (code.isTextual() && "0".equals(code.textValue()));
    }

    private static DetectedExpectation parseSingleExpectationNode(JsonNode node) {
        if (node == null || !node.isObject()) return null;
        String expectId = firstText(node, "encryptExpectId", "expectId", "id");
        String positionName = firstText(node, "positionName", "expectPositionName", "position", "jobName", "name");
        String positionCode = firstText(node, "positionCode", "position", "expectPosition");
        String cityName = firstText(node, "locationName", "cityName", "city", "location");
        String cityCode = firstText(node, "location", "cityCode", "locationCode");
        String salaryDesc = firstText(node, "salaryDesc", "salary");

        Integer minK = parseOptionalPositiveInt(node, "lowSalary", "salaryLow", "minSalary");
        Integer maxK = parseOptionalPositiveInt(node, "highSalary", "salaryHigh", "maxSalary");
        if (minK != null && minK > 500) minK = Math.round(minK / 1000f);
        if (maxK != null && maxK > 500) maxK = Math.round(maxK / 1000f);
        if ((minK == null || maxK == null) && salaryDesc != null) {
            int[] parsedRange = parseSalaryKRange(salaryDesc);
            if (parsedRange != null) {
                if (minK == null) minK = parsedRange[0];
                if (maxK == null) maxK = parsedRange[1];
            }
        }
        if ((salaryDesc == null || salaryDesc.isBlank()) && minK != null && maxK != null) {
            salaryDesc = minK + "-" + maxK + "K";
        }
        if (positionName == null || positionName.isBlank()) {
            return null;
        }
        if (expectId == null || expectId.isBlank()) {
            // 无显式 expectId 时用 positionCode/positionName + cityCode/cityName 生成稳定逻辑 ID
            expectId = "pos:" + positionName.trim() + "@" + (cityName != null ? cityName.trim() : "all");
        }
        if (cityCode != null && !cityCode.matches("\\d+")) {
            cityCode = null;
        }
        if (positionCode != null && !positionCode.matches("\\d+")) {
            positionCode = null;
        }
        String label = buildExpectLabel(positionName, cityName, salaryDesc);
        return new DetectedExpectation(
                expectId.trim(),
                label,
                positionName.trim(),
                positionCode,
                cityName != null && !cityName.matches("\\d+") ? cityName.trim() : null,
                cityCode,
                salaryDesc != null ? salaryDesc.trim() : null,
                minK,
                maxK
        );
    }

    public static List<PlatformFavoriteItem> parseFavoritesFromPayloads(List<String> payloads) {
        if (payloads == null || payloads.isEmpty()) return List.of();
        Map<String, PlatformFavoriteItem> out = new LinkedHashMap<>();
        for (String payload : payloads) {
            for (PlatformFavoriteItem item : parseFavoritesFromJson(payload)) {
                out.putIfAbsent(favoriteKey(item), item);
            }
        }
        return new ArrayList<>(out.values());
    }

    public static List<PlatformFavoriteItem> parseFavoritesFromJson(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null) return List.of();
            if (root.has("code") && root.path("code").asInt(0) != 0) {
                return List.of();
            }
            JsonNode zpData = root.has("zpData") ? root.get("zpData") : root;
            if (zpData == null || zpData.isNull()) return List.of();

            List<JsonNode> arrays = new ArrayList<>();
            for (String key : List.of("cardList", "jobList", "list", "collectList", "interestList", "data")) {
                JsonNode candidate = zpData.get(key);
                if (candidate != null && candidate.isArray()) {
                    arrays.add(candidate);
                }
            }
            if (zpData.isArray()) {
                arrays.add(zpData);
            }

            Map<String, PlatformFavoriteItem> out = new LinkedHashMap<>();
            for (JsonNode arr : arrays) {
                for (JsonNode raw : arr) {
                    JsonNode job = raw.has("jobInfo") && raw.get("jobInfo").isObject() ? raw.get("jobInfo") : raw;
                    String eid = firstText(job, "encryptJobId", "encryptId", "jobId");
                    if (eid == null || eid.isBlank()) {
                        String url = firstText(job, "jobUrl", "pcUrl", "url");
                        if (url != null) {
                            Matcher m = DETAIL_ID_PATTERN.matcher(url);
                            if (m.find()) eid = m.group(1);
                        }
                    }
                    if (eid == null || eid.isBlank()) continue;
                    String uid = firstText(job, "encryptBossId", "encryptUserId", "bossId");
                    String jobName = firstText(job, "jobName", "title", "positionName");
                    String companyName = firstText(job, "brandName", "companyName", "compName");
                    String salary = firstText(job, "salaryDesc", "salary");
                    String city = firstText(job, "cityName", "locationName");
                    String district = firstText(job, "areaDistrict", "businessDistrict");
                    String location = (city != null && district != null && !city.contains(district))
                            ? city + "·" + district
                            : (city != null ? city : district);
                    String exp = firstText(job, "jobExperience", "experienceName");
                    String deg = firstText(job, "jobDegree", "degreeName");
                    String industry = firstText(job, "brandIndustry", "industryName");
                    String scale = firstText(job, "brandScaleName", "scaleName");
                    String stage = firstText(job, "brandStageName", "stageName");
                    String hrName = firstText(job, "bossName", "hrName");
                    String hrTitle = firstText(job, "bossTitle", "hrPosition");
                    String hrActive = firstText(job, "activeTimeDesc", "hrActiveStatus", "activeInfo");
                    if ((hrActive == null || hrActive.isBlank()) && job.path("online").asBoolean(false)) {
                        hrActive = "在线";
                    }
                    String jobUrl = firstText(job, "jobUrl", "pcUrl");
                    if (jobUrl == null || jobUrl.isBlank()) {
                        jobUrl = "https://www.zhipin.com/job_detail/" + eid.trim() + ".html";
                    } else if (jobUrl.startsWith("/")) {
                        jobUrl = "https://www.zhipin.com" + jobUrl;
                    }
                    List<String> rawLabels = new ArrayList<>();
                    for (String lk : List.of("skills", "welfareList", "jobLabels")) {
                        JsonNode ln = job.get(lk);
                        if (ln != null && ln.isArray()) {
                            for (JsonNode t : ln) {
                                String s = t.asText("").trim();
                                if (!s.isEmpty() && !rawLabels.contains(s)) rawLabels.add(s);
                            }
                        }
                    }
                    if ((location == null || location.isBlank()) && !rawLabels.isEmpty()) {
                        JsonNode jLabels = job.get("jobLabels");
                        if (jLabels != null && jLabels.isArray() && !jLabels.isEmpty()) {
                            String firstLabel = jLabels.get(0).asText("").trim();
                            if (!firstLabel.isEmpty()
                                    && !firstLabel.matches(".*(经验|年以内|\\d+-\\d+年|应届|在校|本科|大专|硕士|博士|学历|天/周|个月).*")) {
                                location = firstLabel;
                            }
                        }
                    }
                    List<String> cleanedLabels = Boss.cleanBossJobLabels(rawLabels, city != null ? city : location, exp, deg);
                    String labelsJson = cleanedLabels.isEmpty() ? null : new org.json.JSONArray(cleanedLabels).toString();
                    boolean platformClosed = (job.has("jobValidStatus") && job.path("jobValidStatus").asInt(1) != 1)
                            || job.path("invalidStatus").asInt(0) == 1
                            || (job.has("jobStatus") && job.path("jobStatus").asInt(1) == 0);
                    out.putIfAbsent(BossService.buildBossJobKey(eid, uid, null), new PlatformFavoriteItem(
                            eid.trim(), uid, jobName, companyName, salary, location,
                            exp, deg, industry, scale, stage, hrName, hrTitle, hrActive, jobUrl, labelsJson,
                            platformClosed
                    ));
                }
            }
            return new ArrayList<>(out.values());
        } catch (Exception e) {
            return List.of();
        }
    }

    // ==================== 页面辅助 ====================

    @SuppressWarnings("unchecked")
    private List<DetectedExpectation> extractExpectationsFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                () => {
                  const selectors = [
                    '.expect-list a, .expect-list li, .expect-item',
                    '.recommend-expect-list a, .recommend-expect-list li',
                    '.job-recommend-expect a, .job-recommend-expect li',
                    '[ka*="expect_item"], [ka*="job_expect"], [data-expect-id]'
                  ];
                  const seen = new Set();
                  const out = [];
                  for (const sel of selectors) {
                    for (const el of document.querySelectorAll(sel)) {
                      const text = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim();
                      if (!text || text.length < 2 || text.length > 60) continue;
                      if (/^(添加|新增|管理|编辑|求职期望|全部|推荐|最新)$/.test(text)) continue;
                      const href = el.getAttribute('href') || '';
                      const dataId = el.getAttribute('data-expect-id') || el.getAttribute('data-id') || '';
                      let expectId = dataId;
                      if (!expectId && href) {
                        const m = href.match(/[?&]expectId=([^&]+)/);
                        if (m) expectId = decodeURIComponent(m[1]);
                      }
                      const key = expectId || text;
                      if (seen.has(key)) continue;
                      seen.add(key);
                      out.push({ expectId, text });
                    }
                  }
                  return out.slice(0, 12);
                }
                """);
            if (!(raw instanceof List<?> list)) return List.of();
            List<DetectedExpectation> out = new ArrayList<>();
            for (Object obj : list) {
                if (!(obj instanceof Map<?, ?> map)) continue;
                String text = map.get("text") != null ? String.valueOf(map.get("text")).trim() : "";
                String expectId = map.get("expectId") != null ? String.valueOf(map.get("expectId")).trim() : "";
                if (text.isEmpty()) continue;
                String[] parts = text.split("[·•・|（）()\\s]+");
                String posName = parts.length > 0 ? parts[0].trim() : text;
                String cityName = parts.length > 1 && !parts[1].matches(".*\\d.*") ? parts[1].trim() : null;
                int[] salary = parseSalaryKRange(text);
                String salaryDesc = salary != null ? salary[0] + "-" + salary[1] + "K" : null;
                if (expectId.isEmpty()) {
                    expectId = "dom:" + posName + "@" + (cityName != null ? cityName : "all");
                }
                out.add(new DetectedExpectation(
                        expectId,
                        buildExpectLabel(posName, cityName, salaryDesc),
                        posName,
                        null,
                        cityName,
                        null,
                        salaryDesc,
                        salary != null ? salary[0] : null,
                        salary != null ? salary[1] : null
                ));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private List<PlatformFavoriteItem> extractFavoritesFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                () => {
                  const cards = document.querySelectorAll('li.job-card-box, .job-card-wrapper, .collect-job-item, li.item-boss');
                  const out = [];
                  for (const card of cards) {
                    const link = card.querySelector('a[href*="/job_detail/"]');
                    const href = link ? (link.getAttribute('href') || '') : '';
                    const m = href.match(/\\/job_detail\\/([A-Za-z0-9_-]+)\\.html/);
                    if (!m) continue;
                    const txt = (sel) => {
                      const el = card.querySelector(sel);
                      return el ? (el.innerText || el.textContent || '').trim() : '';
                    };
                    out.push({
                      externalJobKey: m[1],
                      jobName: txt('a.job-name, .job-name, .job-title'),
                      companyName: txt('.company-name, span.boss-name, .comp-name'),
                      salary: txt('.job-salary, .salary'),
                      location: txt('.company-location, .job-area'),
                      hrName: txt('.boss-name, .hr-name'),
                      jobUrl: href.startsWith('http') ? href : ('https://www.zhipin.com' + href)
                    });
                  }
                  return out.slice(0, 100);
                }
                """);
            if (!(raw instanceof List<?> list)) return List.of();
            List<PlatformFavoriteItem> out = new ArrayList<>();
            for (Object obj : list) {
                if (!(obj instanceof Map<?, ?> map)) continue;
                String key = map.get("externalJobKey") != null ? String.valueOf(map.get("externalJobKey")).trim() : "";
                if (key.isEmpty()) continue;
                out.add(new PlatformFavoriteItem(
                        key,
                        null,
                        strVal(map, "jobName"),
                        strVal(map, "companyName"),
                        strVal(map, "salary"),
                        strVal(map, "location"),
                        null, null, null, null, null,
                        strVal(map, "hrName"),
                        null, null,
                        strVal(map, "jobUrl"),
                        null
                ));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private List<String> fetchCandidateJsonInPage(Page page, List<String> urls) {
        List<String> bodies = new ArrayList<>();
        for (String url : urls) {
            try {
                Object res = page.evaluate("""
                    async (targetUrl) => {
                      const ctrl = new AbortController();
                      const timer = setTimeout(() => ctrl.abort(), 4000);
                      try {
                        const r = await fetch(targetUrl, { credentials: 'include', signal: ctrl.signal });
                        if (!r.ok) return '';
                        const txt = await r.text();
                        return txt && txt.trim().startsWith('{') ? txt : '';
                      } catch (e) {
                        return '';
                      } finally {
                        clearTimeout(timer);
                      }
                    }
                    """, url);
                if (res instanceof String s && !s.isBlank()) {
                    bodies.add(s);
                }
            } catch (Exception ignored) {}
        }
        return bodies;
    }

    private static boolean isExpectationCandidateUrl(String url) {
        return url.contains("/wapi/zpgeek/pc/recommend/expect")
                || url.contains("/wapi/zpgeek/geek/getJobExpectList")
                || url.contains("/wapi/zpgeek/geek/expect")
                || url.contains("/wapi/zpgeek/pc/job/expect")
                || url.contains("/wapi/zpgeek/pc/recommend/job/list");
    }

    private static boolean isFavoriteCandidateUrl(String url) {
        if (url.contains("/wapi/zprelation/interaction/geekGetJob")) {
            return url.contains("tag=4") || url.contains("tag%3D4");
        }
        return url.contains("/wapi/zpgeek/job/collect")
                || url.contains("/wapi/zpgeek/geek/collect")
                || url.contains("/wapi/zpgeek/job/interest")
                || url.contains("/wapi/zpgeek/user/collect");
    }

    private record FavoriteApiPage(List<PlatformFavoriteItem> items, Boolean hasMore) {}

    private static FavoriteApiPage parseFavoriteApiPage(String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            if (root == null || !businessSucceeded(root)) return null;
            JsonNode data = root.path("zpData");
            for (String key : List.of("cardList", "jobList", "list")) {
                JsonNode array = data.path(key);
                if (!array.isArray()) continue;
                List<PlatformFavoriteItem> items = parseFavoritesFromJson(json);
                if (items.size() < array.size()) return null;
                JsonNode hasMore = data.path("hasMore");
                return new FavoriteApiPage(items, hasMore.isBoolean() ? hasMore.booleanValue() : null);
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String favoriteKey(PlatformFavoriteItem item) {
        return BossService.buildBossJobKey(item.externalJobKey(), item.encryptUserId(), null);
    }

    private static String safePageUrl(Page page) {
        try {
            return page != null && page.url() != null ? page.url() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean hasExpectDom(Page page) {
        try {
            Object ok = page.evaluate("() => Boolean(document.querySelector('.expect-list, .expect-item, .recommend-expect-list, [data-expect-id], li.job-card-box'))");
            return Boolean.TRUE.equals(ok);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean hasFavoriteDom(Page page) {
        try {
            Object ok = page.evaluate("() => Boolean(document.querySelector('.side-entry2-inner-interest, .sider-recommend-tab, li.job-card-box, .collect-job-item, .empty-box, .no-data'))");
            return Boolean.TRUE.equals(ok);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isBossSecurityVerify(Page page) {
        try {
            String url = page.url();
            if (url == null) return false;
            return url.contains("/web/user/safe/verify-slider")
                    || url.contains("/web/passport/zp/verify")
                    || url.contains("/web/passport/zp/security")
                    || url.contains("security-check");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean isBossLoginPage(Page page) {
        try {
            String url = page.url();
            if (url == null) return false;
            return url.contains("/web/user/") && !url.contains("verify-slider");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void waitUntil(Page page, java.util.function.BooleanSupplier cond, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            page.waitForTimeout(250);
        }
    }

    private static String firstText(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode v = node.get(key);
            if (v != null && !v.isNull()) {
                String s = v.asText("").trim();
                if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) return s;
            }
        }
        return null;
    }

    private static Integer parseOptionalPositiveInt(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode v = node.get(key);
            if (v != null && v.isNumber()) {
                int n = v.asInt(0);
                if (n > 0) return n;
            } else if (v != null && v.isTextual()) {
                try {
                    int n = Integer.parseInt(v.asText("").replaceAll("[^0-9]", ""));
                    if (n > 0) return n;
                } catch (Exception ignored) {}
            }
        }
        return null;
    }

    public static int[] parseSalaryKRange(String raw) {
        if (raw == null || raw.isBlank()) return null;
        Matcher m = SALARY_K_PATTERN.matcher(raw);
        if (!m.find()) return null;
        try {
            int low = Integer.parseInt(m.group(1));
            int high = Integer.parseInt(m.group(2));
            if (low > 500) low = Math.round(low / 1000f);
            if (high > 500) high = Math.round(high / 1000f);
            if (low > 0 && high >= low && high <= 300) {
                return new int[]{low, high};
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String buildExpectLabel(String posName, String cityName, String salaryDesc) {
        StringBuilder sb = new StringBuilder(posName.trim());
        if (cityName != null && !cityName.isBlank()) {
            sb.append(" · ").append(cityName.trim());
        }
        if (salaryDesc != null && !salaryDesc.isBlank()) {
            sb.append(" · ").append(salaryDesc.trim());
        }
        return sb.toString();
    }

    private static String strVal(Map<?, ?> map, String key) {
        Object v = map.get(key);
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }
}
