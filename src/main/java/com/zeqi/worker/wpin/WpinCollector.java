package com.zeqi.worker.wpin;

import com.microsoft.playwright.Page;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.OverseasLocationCatalog;
import com.zeqi.application.scoring.service.OverseasRiskTagDetector;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.application.wpin.dto.WpinModels.WpinConfigDto;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * M6：外聘网（https://www.wpinjobs.com）登录后受控浏览器采集器。
 * <p>
 * 严格遵循反风控与合规边界：
 * 1. 基于已登录受控浏览器会话采集，严禁介入站内聊天、自动投递或期望同步；
 * 2. 列表页分页提取主列表容器（`J_allListBox > J_jobsList`，严格屏蔽右侧“紧急招聘/推荐职位”侧栏污染），老岗已有完整 JD 时仅做列表层观测刷新（0 详情请求，不改 updated_at）；
 * 3. 首跳建立同源会话后，后续列表分页与详情页优先走页内同源只读 `fetch`（零静态资源加载，速度提升 5~8 倍且更低请求噪声），异常时自动回退标准页面导航；
 * 4. 检测到阿里云 WAF 滑块验证（AliyunCaptcha / CF_APP_WAF / 访问验证）或登录跳转立即暂停并引导人工处理，绝不尝试绕过 CAPTCHA。
 */
@Slf4j
@Component
public class WpinCollector {

    public static final String BASE_URL = "https://www.wpinjobs.com";
    public static final String LIST_URL_TEMPLATE = BASE_URL + "/home/jobs/jobs_list.htm";
    private static final int MAX_LIST_PAGES_PER_KEYWORD = 5;
    private static final int MAX_LOCATION_TEXT_LENGTH = 100;

    private static final Pattern JOB_LINK_PATTERN = Pattern.compile(
            "(?:https?://www\\.wpinjobs\\.com)?(/jobs/jobs-show-(\\d+)-\\.htm)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern JOB_BLOCK_SPLIT_PATTERN = Pattern.compile(
            "(?i)<div[^>]*class=[\"'][^\"']*(?:J_jobsList|jobs_list_item|job-item)[^\"']*[\"'][^>]*>"
    );
    private static final Pattern MAIN_LIST_BOX_PATTERN = Pattern.compile(
            "(?i)<div[^>]*class=[\"'][^\"']*\\bJ_allListBox\\b[^\"']*[\"'][^>]*>"
    );
    private static final Pattern MAIN_LIST_END_PATTERN = Pattern.compile(
            "(?i)<div[^>]*class=[\"'][^\"']*(?:\\bqspage\\b|\\bpr\\b|\\blisbox\\b)[^\"']*[\"'][^>]*>|<!--\\s*右侧"
    );
    private static final Pattern QSPAGE_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*\\bqspage\\b[^\"']*[\"'][^>]*>(.*?)</div>"
    );
    private static final Pattern DL_TAG_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*\\bdl\\b[^\"']*[\"'][^>]*>(.*?)</div>"
    );
    private static final Pattern LAB_LI_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*\\bli\\b[^\"']*[\"'][^>]*>(.*?)</div>"
    );
    private static final Pattern LOCATION_NOISE_TAIL_PATTERN = Pattern.compile(
            "(?:投递简历|收藏|岗位职责|职位描述|任职要求|职责描述|工作内容|【岗位|1\\.|1、|包食宿|包吃住|五险一金|年终奖|环境好|管理规范|报销签证|境外保险).*$"
    );
    private static final Pattern ALIYUN_WAF_PATTERN = Pattern.compile(
            "(?i)AliyunCaptcha|CF_APP_WAF|aliyun-waf|nc_1_n1z|captcha-verify|访问验证|滑动验证|请完成安全验证|请按住滑块"
    );
    private static final Pattern SUCCESSFUL_APPLICATION_RECEIPT = Pattern.compile("(?:投递|申请)成功(?!率|案例|指南|教程)");
    private static final Pattern HISTORICAL_APPLICATION_RECEIPT = Pattern.compile(
            "(?:已经|已)(?:投递|申请)(?:过|了)?(?:(?:此|该|本)(?:职位|岗位|工作))?(?=[\\s。！!，,；;]|$)|^重复申请[。！!]?$"
    );
    private static final Pattern NEGATED_APPLICATION_RECEIPT = Pattern.compile(
            "(?:未(?:能|曾)?|尚未|没有|无法|不能|不曾|不是|是否|如果|如已|确认)(?:成功|已|已经)?(?:投递|申请)|(?:投递|申请)(?:未成功|没有成功|失败|成功吗|成功[？?])"
    );
    private static final String SALARY_AMOUNT = "\\d+(?:,\\d{3})*(?:\\.\\d+)?";
    private static final String SALARY_RANGE = SALARY_AMOUNT + "(?:\\s*[Kk万千元]?\\s*[-~～至]\\s*" + SALARY_AMOUNT + ")?";
    private static final String SALARY_CURRENCY = "(?:[A-Za-z]{3}|US\\$|HK\\$|[SAC]\\$|[$€£¥￥])";
    private static final String SALARY_UNIT = "(?:[Kk](?![a-zA-Z])|万(?:元)?|千(?:元)?|美元|美金|欧元|新币|港币|迪拉姆|元|[/每][月年])";
    private static final Pattern SALARY_TEXT_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9])" + SALARY_CURRENCY + "\\s*" + SALARY_RANGE + "\\s*[Kk]?"
                    + "|" + SALARY_RANGE + "\\s*(?:" + SALARY_UNIT + "|\\b[A-Za-z]{3}\\b)"
                    + "(?:\\s*(?:以上|起|\\+))?(?:\\s*[/每][月年])?|面议"
    );
    private static final Pattern EXPERIENCE_PATTERN = Pattern.compile(
            "经验不限|不限经验|无需经验|应届生|1年以[内下]|(?<![0-9])(?:1[0-5]|[1-9])(?:\\s*[-~～至]\\s*(?:1[0-5]|[1-9]))?\\s*年(?:以[上下]|及以上|以内)?(?:经验)?"
    );
    private static final Pattern DEGREE_PATTERN = Pattern.compile(
            "学历不限|不限学历|博士|硕士|研究生|本科|大专|专科|高中|中专|职高"
    );

    private static final List<String> WELFARE_KEYWORDS = List.of(
            "包吃住", "包食宿", "包住", "包吃", "提供住宿", "往返机票", "机票报销",
            "境外保险", "海外保险", "商业保险", "五险一金", "国内社保", "驻外补贴",
            "海外补贴", "高温补贴", "带薪回国休假", "带薪年假", "年终奖", "探亲假", "正规工签"
    );
    private static final List<String> VISA_KEYWORDS = List.of(
            "可协助办理工作签证", "协助办理工作签证", "办理工作签", "正规工签", "公司办签",
            "提供工作签证", "工作签证", "工签", "商务签转工签", "签证报销"
    );

    @Autowired(required = false)
    private PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private WpinService wpinService;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WpinCardDraft {
        private String externalJobId;
        private String jobName;
        private String companyName;
        private String salary;
        private String location;
        private String countryRegion;
        private boolean locationInferredFromTitle;
        private String experience;
        private String degree;
        private String publishedAt;
        private String sourceUrl;
        private String visaSupport;
        @Builder.Default
        private List<String> welfareTags = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class WpinDetailDraft {
        private String jobDescription;
        private String salary;
        private String location;
        private String countryRegion;
        private String experience;
        private String degree;
        private String industry;
        private String companyScale;
        private String companyNature;
        private String companyAddress;
        private String publishedAt;
        private String hrActiveStatus;
        private String visaSupport;
        @Builder.Default
        private List<String> welfareTags = new ArrayList<>();
        @Builder.Default
        private List<String> jobLabels = new ArrayList<>();
    }

    public record SingleDeliverResult(
            boolean success,
            boolean alreadyApplied,
            String deliveryStatus,
            String message,
            boolean unconfirmed,
            boolean loginExpired,
            boolean riskPaused
    ) {
        public SingleDeliverResult(boolean success, boolean alreadyApplied, String deliveryStatus, String message) {
            this(success, alreadyApplied, deliveryStatus, message, false, false, false);
        }
    }

    private record ScanTask(
            String keyword,
            String directStartUrl,
            List<Long> trackIds,
            String sourceType,
            String sourceExpectId,
            String sourceExpectLabel
    ) {}

    private record FetchedPage(WpinReadPage response, boolean viaFetch) {}

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CollectionResult {
        private int scannedCount;
        private int newJobCount;
        private int detailFetchedCount;
        private boolean riskPaused;
        private boolean loginExpired;
        private String riskVerifyUrl;
        private String summaryMessage;
    }

    /**
     * 阿里云 WAF / 滑块页面判定（纯只读检测，绝不尝试自动破解或绕过 CAPTCHA）。
     */
    public static boolean isAliyunWafOrSliderPage(String url, String title, String html) {
        String combined = (url != null ? url : "") + "\n" + (title != null ? title : "") + "\n"
                + (html != null ? html.substring(0, Math.min(html.length(), 12000)) : "");
        return ALIYUN_WAF_PATTERN.matcher(combined).find();
    }

    /**
     * 解析外聘网 74CMS / ThinkPHP 列表页 HTML，提取基础岗位卡片（纯 Java 无外部 HTML 解析依赖）。
     * 严格限定在主列表容器 `J_allListBox` 内提取，避免右侧“紧急招聘 / 推荐职位”侧栏卡片污染数据。
     */
    public static List<WpinCardDraft> parseListPageHtml(String html) {
        if (html == null || html.isBlank()) return List.of();
        String scopeHtml = extractMainListScope(html);
        if (scopeHtml.isBlank()) return List.of();

        Map<String, WpinCardDraft> dedup = new LinkedHashMap<>();

        // 策略 1：按 J_jobsList 卡片块切分，结构化提取标题/公司/薪资/地区/经验/学历/签证/福利
        String[] blocks = JOB_BLOCK_SPLIT_PATTERN.split(scopeHtml);
        if (blocks.length > 1) {
            for (int i = 1; i < blocks.length; i++) {
                String block = blocks[i];
                if (block.length() > 6000) block = block.substring(0, 6000);
                WpinCardDraft card = parseSingleListBlock(block);
                if (card != null && isNonBlank(card.getExternalJobId())) {
                    dedup.putIfAbsent(card.getExternalJobId(), card);
                }
            }
        }

        // 策略 2：若页面改版导致 class 名变化（且非空列表提示页），按 /jobs/jobs-show-{id}-.htm 链接上下文兜底提取
        if (dedup.isEmpty() && !scopeHtml.contains("list_empty_group")) {
            Matcher m = JOB_LINK_PATTERN.matcher(scopeHtml);
            while (m.find()) {
                String rel = m.group(1);
                String jid = m.group(2);
                if (dedup.containsKey(jid)) continue;
                int start = Math.max(0, m.start() - 200);
                int end = Math.min(scopeHtml.length(), m.end() + 1400);
                String slice = scopeHtml.substring(start, end);
                WpinCardDraft card = parseSingleListBlock(slice);
                if (card != null) {
                    if (!isNonBlank(card.getExternalJobId())) card.setExternalJobId(jid);
                    if (!isNonBlank(card.getSourceUrl())) card.setSourceUrl(BASE_URL + rel);
                    dedup.put(jid, card);
                }
            }
        }
        return new ArrayList<>(dedup.values());
    }

    /**
     * 截取出主列表容器区域，剔除右侧“紧急招聘 / 推荐职位”侧栏（侧栏把薪资写在 class="city" 节点里）。
     */
    private static String extractMainListScope(String html) {
        Matcher boxMatcher = MAIN_LIST_BOX_PATTERN.matcher(html);
        if (boxMatcher.find()) {
            int start = boxMatcher.start();
            Matcher endMatcher = MAIN_LIST_END_PATTERN.matcher(html);
            int end = html.length();
            if (endMatcher.find(boxMatcher.end())) {
                end = endMatcher.start();
            }
            String slice = html.substring(start, end);
            if (slice.contains("list_empty_group") && !JOB_BLOCK_SPLIT_PATTERN.matcher(slice).find()) {
                return "";
            }
            return slice;
        }
        if (html.contains("list_empty_group") && !JOB_BLOCK_SPLIT_PATTERN.matcher(html).find()) {
            return "";
        }
        return html;
    }

    /**
     * 解析分页条 `.qspage` 中的下一页真实链接（ThinkPHP 路径形式 `/jobs/jobs_list/key/.../page/2.htm`）。
     * 返回 null 表示页面已明确到达最后一页（无下一页链接）；返回空串表示页面不含 `.qspage` 分页条，可回退构造 URL。
     */
    public static String parseNextPageUrl(String html, int nextPageNo) {
        if (!isNonBlank(html)) return "";
        Matcher m = QSPAGE_PATTERN.matcher(html);
        if (!m.find()) return "";
        String pagerHtml = m.group(1);
        String nextHref = firstMatchGroup(pagerHtml,
                "(?is)<a[^>]*href=[\"']([^\"']+)[\"'][^>]*>\\s*下一页\\s*</a>",
                "(?is)<a[^>]*href=[\"']([^\"']+)[\"'][^>]*>\\s*" + nextPageNo + "\\s*</a>");
        if (!isNonBlank(nextHref)) {
            return null;
        }
        return resolveCollectionUrl(unescapeEntities(nextHref.trim()));
    }

    static String resolveCollectionUrl(String raw) {
        if (!isNonBlank(raw)) return null;
        try {
            String resolved = URI.create(BASE_URL + "/").resolve(raw).toString();
            return isCollectionUrl(resolved) ? resolved : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isCollectionUrl(String url) {
        String path = WpinReadPage.sameOriginPath(url);
        return path != null && (path.startsWith("/home/jobs/") || path.startsWith("/jobs/")
                || path.equals("/personal/jobs_matching_list.htm") || path.startsWith("/personal/jobs_matching_list/"));
    }

    /**
     * 清洗外聘网地点文本：剔除误吞的职位描述、福利标签与“投递简历/收藏”按钮残片，并拒绝把薪资误当成地点。
     */
    public static String sanitizeLocation(String raw) {
        if (!isNonBlank(raw)) return null;
        String cleaned = cleanText(raw)
                .replaceAll("^(?:工作地点|工作国家|驻外地点|地点)[：:\\s]*", "")
                .replaceAll("\\s*(?:投递简历|收藏)\\s*", " ")
                .trim();
        if (!isNonBlank(cleaned)) return null;

        // 保留 Southeast Asia、Democratic Republic of the Congo 等包含空格的地点段。
        cleaned = LOCATION_NOISE_TAIL_PATTERN.matcher(cleaned).replaceAll("").trim();
        cleaned = cleaned.replaceAll("[|/，,·：:；;]+$", "").trim();
        if (!isNonBlank(cleaned) || isRecognizedSalary(cleaned)) {
            return null;
        }
        if (cleaned.length() > MAX_LOCATION_TEXT_LENGTH) {
            String region = OverseasLocationCatalog.extractRegionLabel(cleaned, null);
            return isNonBlank(region) ? region : cleaned.substring(0, MAX_LOCATION_TEXT_LENGTH).trim();
        }
        return cleaned;
    }

    private static WpinCardDraft parseSingleListBlock(String rawBlock) {
        // 先剔除右侧“投递简历 / 收藏”按钮块，避免按钮文案混入任何字段
        String block = rawBlock.replaceAll("(?is)<div[^>]*class=\"[^\"]*\\brbtn\\b[^\"]*\"[^>]*>.*$", "");
        Matcher linkMatcher = JOB_LINK_PATTERN.matcher(block);
        if (!linkMatcher.find()) return null;
        String relPath = linkMatcher.group(1);
        String jid = linkMatcher.group(2);
        String sourceUrl = BASE_URL + relPath;

        String jobName = firstMatchGroup(block,
                "(?is)<a[^>]*href=\"[^\"]*jobs-show-" + Pattern.quote(jid) + "-\\.htm[^\"]*\"[^>]*>(.*?)</a>");
        jobName = cleanText(jobName);
        if (!isNonBlank(jobName)) return null;

        String companyName = cleanText(firstMatchGroup(block,
                "(?is)<a[^>]*href=\"[^\"]*company-show-\\d+-\\.htm[^\"]*\"[^>]*>(.*?)</a>",
                "(?is)<(?:div|span|p)[^>]*class=\"[^\"]*(?:td-j-c|company|comp-name)[^\"]*\"[^>]*>(.*?)</(?:div|span|p)>"));
        String salary = cleanText(firstMatchGroup(block,
                "(?is)<(?:div|span|p)[^>]*class=\"[^\"]*(?:td-j-w|wage|salary|\\btd4\\b)[^\"]*\"[^>]*>(.*?)</(?:div|span|p)>"));
        String publishedAt = cleanText(firstMatchGroup(block,
                "(?is)<(?:div|span|p)[^>]*class=\"[^\"]*(?:td-j-t|time|date|\\btd5\\b)[^\"]*\"[^>]*>(.*?)</(?:div|span|p)>"));

        // 分离提取元信息行（.txt），避免跨块吞字
        String metaHtml = firstMatchGroup(block,
                "(?is)<div[^>]*class=\"[^\"]*\\btxt\\b[^\"]*\"[^>]*>(.*?)</div>");

        // 地点优先从原始 HTML 的「地点：...」中提取（遇到 '<'、换行或 '|' 即停，绝不吞入下游 .dlabs / JD 简介）
        String metaScope = isNonBlank(metaHtml) ? metaHtml : block;
        String locationRaw = firstMatchGroup(metaScope,
                "(?is)地点[：:]\\s*([^<\\r\\n|]{2," + MAX_LOCATION_TEXT_LENGTH + "})");
        if (!isNonBlank(locationRaw)) {
            locationRaw = firstMatchGroup(block,
                    "(?is)<(?:div|span|p)[^>]*class=\"[^\"]*(?:td-j-d|district|area|loc)[^\"]*\"[^>]*>(.*?)</(?:div|span|p)>");
        }
        String location = sanitizeLocation(locationRaw);

        String cleanMeta = cleanText(metaScope);
        String plain = cleanText(block);
        if (!isNonBlank(salary)) {
            salary = findSalary(plain);
        }

        // 列表层签证标签（如 <label>可协助办理工作签证</label>）
        String visaSupport = cleanText(firstMatchGroup(metaScope, "(?is)<label[^>]*>(.*?)</label>"));
        if (!isNonBlank(visaSupport) || (!visaSupport.contains("签") && !visaSupport.contains("工签"))) {
            visaSupport = null;
            for (String vk : VISA_KEYWORDS) {
                if (cleanMeta.contains(vk)) {
                    visaSupport = vk;
                    break;
                }
            }
        }

        String exp = cleanText(firstMatchGroup(metaScope, "(?is)经验[：:]\\s*([^<\\r\\n|]{2,16})"));
        if (!isNonBlank(exp)) exp = matchFirst(EXPERIENCE_PATTERN, cleanMeta);
        if (!isNonBlank(exp)) exp = matchFirst(EXPERIENCE_PATTERN, plain);

        String deg = cleanText(firstMatchGroup(metaScope, "(?is)学历[：:]\\s*([^<\\r\\n|]{2,12})"));
        if (!isNonBlank(deg)) deg = matchFirst(DEGREE_PATTERN, cleanMeta);
        if (!isNonBlank(deg)) deg = matchFirst(DEGREE_PATTERN, plain);

        String region = OverseasLocationCatalog.extractRegionLabel(location, isNonBlank(location) ? null : jobName);
        boolean locationInferredFromTitle = !isNonBlank(location) && isNonBlank(region);
        if (locationInferredFromTitle) {
            location = region;
        }

        // 合并 .dlabs 内的真实站点福利标签（<div class="dl">包食宿</div> 等）与关键词词表
        LinkedHashSet<String> welfares = new LinkedHashSet<>();
        Matcher dlMatcher = DL_TAG_PATTERN.matcher(block);
        while (dlMatcher.find()) {
            String tag = cleanText(dlMatcher.group(1));
            if (tag.length() >= 2 && tag.length() <= 14) {
                welfares.add(tag);
            }
        }
        welfares.addAll(extractKeywords(plain, WELFARE_KEYWORDS));

        return WpinCardDraft.builder()
                .externalJobId(jid)
                .jobName(jobName)
                .companyName(companyName)
                .salary(salary)
                .location(location)
                .countryRegion(region != null ? region : location)
                .locationInferredFromTitle(locationInferredFromTitle)
                .experience(exp)
                .degree(deg)
                .publishedAt(isNonBlank(publishedAt) ? publishedAt : null)
                .sourceUrl(sourceUrl)
                .visaSupport(visaSupport)
                .welfareTags(new ArrayList<>(welfares))
                .build();
    }

    /**
     * 解析外聘网详情页 HTML，提取完整 JD、签证支持、包食宿/保险福利与海外地区。
     */
    public static WpinDetailDraft parseDetailPageHtml(String html, String url) {
        if (html == null || html.isBlank()) return WpinDetailDraft.builder().build();

        String descHtml = firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\bdescribe\\b[^\"']*[\"'][^>]*>.*?<div[^>]*class=[\"'][^\"']*\\btxt\\b[^\"']*[\"'][^>]*>(.*?)</div>",
                "(?is)<div[^>]*class=[\"'][^\"']*(?:describe_txt|job_desc|jobs_content|detail-content)[^\"']*[\"'][^>]*>(.*?)</div>",
                "(?is)<section[^>]*class=[\"'][^\"']*(?:job-desc|detail)[^\"']*[\"'][^>]*>(.*?)</section>");
        String desc = cleanMultilineText(descHtml)
                .replaceAll("(?m)^\\s*联系我时请说明是在外聘网看到的.*$", "")
                .trim();
        String plain = cleanText(html);
        if (!isNonBlank(desc) || desc.length() < 20) {
            // 兜底提取「职位描述/岗位职责」附近正文
            Matcher m = Pattern.compile("(?:职位描述|岗位职责|任职要求)[：:\\s]*(.{30,2200})").matcher(plain);
            if (m.find()) {
                desc = m.group(1)
                        .replaceAll("联系我时请说明是在外聘网看到的.*$", "")
                        .trim();
            }
        }

        String salary = cleanText(firstMatchGroup(html,
                "(?is)<(?:div|span|p)[^>]*class=[\"'][^\"']*(?:wage|salary)[^\"']*[\"'][^>]*>(.*?)</(?:div|span|p)>"));
        if (!isRecognizedSalary(salary)) salary = findSalary(plain);

        String locationRaw = firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\badd\\b[^\"']*[\"'][^>]*>\\s*<span[^>]*>\\s*(?:工作地点|工作国家|驻外地点)\\s*</span>(.*?)</div>",
                "(?is)(?:工作地点|工作国家|驻外地点)[：:\\s]*</[^>]+>\\s*<[^>]+>(.*?)</",
                "(?is)<span[^>]*>\\s*(?:工作地点|工作国家|驻外地点)\\s*</span>([^<\\r\\n|]{2," + MAX_LOCATION_TEXT_LENGTH + "})",
                "(?is)(?:工作地点|工作国家|驻外地点)[：:\\s]*([^\\r\\n<|]{2," + MAX_LOCATION_TEXT_LENGTH + "})");
        String location = sanitizeLocation(locationRaw);

        String industry = cleanText(firstMatchGroup(html,
                "(?is)<span[^>]*>\\s*(?:所属行业|行业)\\s*</span>([^<\\r\\n|]{2,30})",
                "(?is)(?:所属行业|行业)[：:\\s]*</[^>]+>\\s*<[^>]+>(.*?)</",
                "(?is)(?:所属行业)[：:\\s]*([^\\r\\n<|]{2,30})"));
        String scale = cleanText(firstMatchGroup(html,
                "(?is)<span[^>]*>\\s*(?:公司规模|规模)\\s*</span>([^<\\r\\n|]{2,25})",
                "(?is)(?:公司规模|规模)[：:\\s]*</[^>]+>\\s*<[^>]+>(.*?)</",
                "(?is)(?:公司规模)[：:\\s]*([^\\r\\n<|]{2,25})"));
        String companyNature = cleanText(firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\binfo\\b[^\"']*[\"'][^>]*>\\s*<span[^>]*>\\s*(?:企业性质|公司性质|性质)\\s*</span>([^<\\r\\n|]{2,20})",
                "(?is)<span[^>]*>\\s*(?:企业性质|公司性质|性质)\\s*</span>([^<\\r\\n|]{2,20})",
                "(?is)(?:企业性质|公司性质)[：:\\s]*([^\\r\\n<|]{2,20})"));
        String workNature = cleanText(firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\bitemli\\b[^\"']*[\"'][^>]*>\\s*<span[^>]*>\\s*工作性质\\s*</span>([^<\\r\\n]{2,12})</div>"));
        String jobCategory = cleanText(firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\bitemli\\b[^\"']*[\"'][^>]*>\\s*<span[^>]*>\\s*职位类别\\s*</span>([^<\\r\\n]{2,24})</div>"));
        String ageReq = cleanText(firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\bitemli\\b[^\"']*[\"'][^>]*>\\s*<span[^>]*>\\s*年龄要求\\s*</span>([^<\\r\\n]{2,16})</div>"));
        String addr = cleanText(firstMatchGroup(html,
                "(?is)(?:上班地址|工作地址|公司地址)[：:\\s]*</[^>]+>\\s*<[^>]+>(.*?)</",
                "(?is)(?:上班地址|工作地址)[：:\\s]*([^\\r\\n<|]{3,80})"));
        String publishedAt = cleanText(firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\btimebg\\b[^\"']*[\"'][^>]*>\\s*(\\d{4}-\\d{2}-\\d{2})\\s*</div>"));

        String exp = cleanText(firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\bitemli\\b[^\"']*[\"'][^>]*>\\s*<span[^>]*>\\s*工作经验\\s*</span>([^<\\r\\n]{2,16})</div>"));
        if (!isNonBlank(exp)) exp = matchFirst(EXPERIENCE_PATTERN, plain);
        String deg = cleanText(firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\bitemli\\b[^\"']*[\"'][^>]*>\\s*<span[^>]*>\\s*学历要求\\s*</span>([^<\\r\\n]{2,12})</div>"));
        if (!isNonBlank(deg)) deg = matchFirst(DEGREE_PATTERN, plain);

        String region = OverseasLocationCatalog.extractRegionLabel(location, isNonBlank(location) ? addr : (addr + " " + plain));
        if (!isNonBlank(location) && isNonBlank(region)) location = region;

        // 提取详情页 .jobstit .lab 内的所有真实福利/签证标签（避免嵌套 </div> 提前截断）
        String visa = null;
        LinkedHashSet<String> welfares = new LinkedHashSet<>();
        LinkedHashSet<String> detailLabels = new LinkedHashSet<>();
        String labHtml = firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\blab\\b[^\"']*[\"'][^>]*>((?:\\s*<div[^>]*class=[\"'][^\"']*\\bli\\b[^\"']*[\"'][^>]*>.*?</div>)+)");
        if (isNonBlank(labHtml)) {
            Matcher liMatcher = LAB_LI_PATTERN.matcher(labHtml);
            while (liMatcher.find()) {
                String tag = cleanText(liMatcher.group(1));
                if (!isNonBlank(tag)) continue;
                if (visa == null && (tag.contains("签证") || tag.contains("工签"))) {
                    visa = tag;
                } else if (tag.length() >= 2 && tag.length() <= 14) {
                    welfares.add(tag);
                }
            }
        }
        welfares.addAll(extractKeywords(plain, WELFARE_KEYWORDS));
        if (isNonBlank(workNature) && !"全职".equals(workNature) && workNature.length() <= 8) {
            detailLabels.add(workNature);
        }
        if (isNonBlank(jobCategory) && !isGenericPlaceholder(jobCategory) && jobCategory.length() <= 20) {
            detailLabels.add(jobCategory);
        }
        if (isNonBlank(ageReq) && !isGenericPlaceholder(ageReq) && ageReq.length() <= 14) {
            detailLabels.add(ageReq);
        }
        if (visa == null) {
            for (String vk : VISA_KEYWORDS) {
                if (plain.contains(vk)) {
                    visa = vk;
                    break;
                }
            }
        }

        // 提取详情页 <div class="statistics"> 企业最近登录时间与简历处理率 -> hrActiveStatus
        String hrActiveStatus = extractHrActiveStatus(html);

        return WpinDetailDraft.builder()
                .jobDescription(desc)
                .salary(salary)
                .location(location)
                .countryRegion(region != null ? region : location)
                .experience(exp)
                .degree(deg)
                .industry(industry)
                .companyScale(scale)
                .companyNature(isNonBlank(companyNature) ? companyNature : null)
                .companyAddress(addr)
                .publishedAt(isNonBlank(publishedAt) ? publishedAt : null)
                .hrActiveStatus(hrActiveStatus)
                .visaSupport(visa)
                .welfareTags(new ArrayList<>(welfares))
                .jobLabels(new ArrayList<>(detailLabels))
                .build();
    }

    private static boolean isGenericPlaceholder(String value) {
        if (!isNonBlank(value)) return true;
        String v = value.trim();
        return v.equals("不限") || v.equals("其他") || v.equals("其它") || v.equals("若干") || v.equals("若干人") || v.equals("无");
    }

    public static String extractHrActiveStatus(String html) {
        if (!isNonBlank(html)) return null;
        String lastLogin = cleanText(firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\bslitit\\b[^\"']*[\"'][^>]*>\\s*(\\d{4}-\\d{2}-\\d{2})\\s*</div>\\s*<div[^>]*class=[\"'][^\"']*\\bslitxt\\b[^\"']*[\"'][^>]*>\\s*企业最近登录时间"));
        String rate = cleanText(firstMatchGroup(html,
                "(?is)<div[^>]*class=[\"'][^\"']*\\bslitit\\b[^\"']*[\"'][^>]*>\\s*(\\d+%)\\s*</div>\\s*<div[^>]*class=[\"'][^\"']*\\bslitxthelp\\b[^\"']*[\"'][^>]*>.*?简历处理率"));
        String label = null;
        if (isNonBlank(lastLogin)) {
            try {
                LocalDate dt = LocalDate.parse(lastLogin);
                long days = ChronoUnit.DAYS.between(dt, LocalDate.now());
                if (days <= 0) {
                    label = "今日活跃";
                } else if (days <= 3) {
                    label = "近3日活跃";
                } else if (days <= 7) {
                    label = "本周活跃";
                } else if (days <= 30) {
                    label = "本月活跃";
                } else if (days <= 180) {
                    label = "超30天前登录 " + lastLogin;
                } else {
                    label = "半年前登录 " + lastLogin;
                }
            } catch (Exception ignored) {
                label = "企业登录 " + lastLogin;
            }
        }
        if (isNonBlank(rate) && !"0%".equals(rate)) {
            label = isNonBlank(label) ? (label + " · 处理率 " + rate) : ("简历处理率 " + rate);
        }
        return label;
    }

    public CollectionResult executeCollection(
            Long explicitTrackId,
            BooleanSupplier stopRequested,
            Consumer<JobProgressMessage> progressSink
    ) {
        return executeCollection(explicitTrackId, false, stopRequested, progressSink);
    }

    public CollectionResult executeCollection(
            Long explicitTrackId,
            boolean fullMode,
            BooleanSupplier stopRequested,
            Consumer<JobProgressMessage> progressSink
    ) {
        if (playwrightManager == null || wpinService == null) {
            return CollectionResult.builder()
                    .summaryMessage("外聘网采集服务或浏览器管理器未就绪")
                    .build();
        }
        WpinConfigDto cfg = wpinService.getConfig();
        List<ScanTask> scanTasks = buildScanTasks(cfg, explicitTrackId);
        if (scanTasks.isEmpty()) {
            return CollectionResult.builder().summaryMessage("请先开启「平台自选期望推荐流」或「关键词搜索」并配置采集方向").build();
        }
        List<String> targetRegions = cfg.getTargetRegions() != null ? cfg.getTargetRegions() : List.of();
        int perTaskCap = fullMode
                ? cfg.getFullMaxScan()
                : Math.min(Math.max(10, cfg.getMonitorMaxScan()), Math.max(10, cfg.getMaxJobsPerKeyword()));
        int perRunDetailCap = cfg.getDetailBudgetPerRun();
        int dailyDetailCap = cfg.getDailyDetailBudget();

        if (!playwrightManager.ensureLoggedInOrWake(ScoringModels.PLATFORM_WPIN)) {
            return CollectionResult.builder()
                    .loginExpired(true)
                    .summaryMessage("请先登录外聘网账号后再启动采集")
                    .build();
        }
        emitProgress(progressSink,
                fullMode ? "正在启动外聘网深度全量采集..." : "正在使用已登录受控浏览器快速扫描外聘网...",
                0, scanTasks.size());

        return playwrightManager.callWithReadOnlyTab(ScoringModels.PLATFORM_WPIN, page -> {
            int scanned = 0;
            int newlyInserted = 0;
            int detailFetched = 0;
            boolean riskPaused = false;
            boolean loginExpired = false;
            boolean listReadFailed = false;
            String riskVerifyUrl = null;
            Map<String, WpinJobEntity> needDetails = new LinkedHashMap<>();
            Set<Long> scannedTrackIds = new LinkedHashSet<>();
            boolean scannedUnbound = false;
            boolean sessionBootstrapped = false;

            for (int kwIdx = 0; kwIdx < scanTasks.size(); kwIdx++) {
                if (stopRequested != null && stopRequested.getAsBoolean()) break;
                ScanTask task = scanTasks.get(kwIdx);
                int kwScanned = 0;
                String nextListUrl = isNonBlank(task.directStartUrl())
                        ? task.directStartUrl()
                        : buildListUrl(task.keyword(), 1);
                String taskLabel = isNonBlank(task.sourceExpectLabel())
                        ? ("自选期望·" + task.sourceExpectLabel())
                        : (isNonBlank(task.keyword()) ? task.keyword() : "最新综合出海岗");
                int maxListPages = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                        ? Math.max(MAX_LIST_PAGES_PER_KEYWORD, Math.min(500, (perTaskCap + 9) / 10 + 2))
                        : MAX_LIST_PAGES_PER_KEYWORD;
                for (int pageNo = 1; pageNo <= maxListPages; pageNo++) {
                    if (stopRequested != null && stopRequested.getAsBoolean()) break;
                    if (kwScanned >= perTaskCap) break;
                    if (!isNonBlank(nextListUrl)) break;

                    String listUrl = nextListUrl;
                    emitProgress(progressSink,
                            String.format("正在快速扫描外聘网列表（%s · 第 %d 页）...", taskLabel, pageNo),
                            kwIdx, scanTasks.size());

                    FetchedPage fetched = fetchPage(page, listUrl, sessionBootstrapped, 700, true);
                    sessionBootstrapped = true;

                    WpinReadPage response = fetched.response();
                    String currentUrl = response.finalUrl();
                    if (response.isRiskPage()) {
                        riskPaused = true;
                        riskVerifyUrl = currentUrl;
                        if (platformRiskCooldown != null) {
                            platformRiskCooldown.recordPause(ScoringModels.PLATFORM_WPIN, Instant.now());
                        }
                        log.warn("外聘网列表页触发阿里云滑块安全验证，立即暂停等待人工通过: {}", currentUrl);
                        break;
                    }
                    if (response.isLoginPage()) {
                        loginExpired = true;
                        playwrightManager.invalidateWpinLogin();
                        log.warn("外聘网列表页跳转到登录页，登录态已失效: {}", currentUrl);
                        break;
                    }
                    if (!response.isSuccess() || !isCollectionUrl(currentUrl)) {
                        listReadFailed = true;
                        break;
                    }

                    String html = response.html();
                    List<WpinCardDraft> cards = parseListPageHtml(html);
                    if (cards.isEmpty()) break;

                    for (WpinCardDraft card : cards) {
                        if (kwScanned >= perTaskCap) break;
                        if (!matchesTargetRegions(card, targetRegions)) continue;

                        String jobKey = "wpin:" + card.getExternalJobId();
                        WpinJobEntity existing = wpinService.findByJobKey(jobKey);
                        WpinJobEntity entity = toEntityFromCard(card);
                        entity.setSourceType(task.sourceType());
                        entity.setSourceExpectId(task.sourceExpectId());
                        entity.setSourceExpectLabel(task.sourceExpectLabel());
                        WpinService.UpsertOutcome outcome = wpinService.upsertJob(entity, false, task.trackIds(), task.keyword());
                        scanned++;
                        kwScanned++;
                        if (outcome.insertedNew()) newlyInserted++;
                        if (outcome.entity() != null) {
                            scannedTrackIds.addAll(task.trackIds());
                            scannedUnbound |= task.trackIds().isEmpty();
                        }

                        boolean alreadyHasJd = existing != null && isNonBlank(existing.getJobDescription())
                                && existing.getJobDescription().trim().length() >= 40;
                        boolean detailCooldownExpired = existing == null || existing.getLastDetailFetchedAt() == null
                                || existing.getLastDetailFetchedAt().isBefore(java.time.LocalDateTime.now().minusHours(24));
                        boolean needsMetadataRepair = existing != null && detailCooldownExpired && (
                                !isNonBlank(existing.getCompanyNature())
                                        || !isNonBlank(existing.getHrActiveStatus())
                                        || (isNonBlank(existing.getExperience())
                                        && existing.getExperience().matches(".*(?:19|20)\\d{2}\\s*年.*"))
                        );
                        if ((!alreadyHasJd || needsMetadataRepair) && outcome.entity() != null) {
                            needDetails.putIfAbsent(jobKey, outcome.entity());
                        }
                    }

                    if (cards.size() < 8) break;
                    String parsedNext = parseNextPageUrl(html, pageNo + 1);
                    if (parsedNext == null) {
                        // 分页条已明确到达最后一页
                        break;
                    }
                    nextListUrl = parsedNext.isEmpty()
                            ? (isNonBlank(task.directStartUrl()) ? null : buildListUrl(task.keyword(), pageNo + 1))
                            : parsedNext;
                    page.waitForTimeout(260);
                }
                if (riskPaused || loginExpired) break;
            }

            // 阶段 1 完成后立刻跑一次初筛重算，让页面在补全详情的同时马上呈现出已采列表岗位与分数
            if (scanned > 0 && !loginExpired) {
                rescoreCollectedTracks(scannedTrackIds, scannedUnbound);
            }

            // 阶段 2：优先走同源快速 fetch 批量补全缺少 JD 的详情页（遇阿里云 WAF 滑块或登录失效立即暂停）
            int detailCap = Math.min(perRunDetailCap, needDetails.size());
            if (!riskPaused && !loginExpired && detailCap > 0) {
                int detailAttempts = 0;
                for (WpinJobEntity target : needDetails.values()) {
                    if (detailAttempts >= detailCap || (stopRequested != null && stopRequested.getAsBoolean())) break;
                    if (target == null || !isCollectionUrl(target.getSourceUrl())) continue;
                    if (!wpinService.reserveDetailAttempt(dailyDetailCap)) break;

                    detailAttempts++;
                    emitProgress(progressSink,
                            String.format("正在批量补全外聘网岗位详情 (%d/%d)：%s", detailAttempts, detailCap, safe(target.getJobName())),
                            detailAttempts, detailCap);

                    FetchedPage detailFetchedPage = fetchPage(page, target.getSourceUrl(), sessionBootstrapped, 900, false);
                    WpinReadPage detailResponse = detailFetchedPage.response();
                    String detailUrl = detailResponse.finalUrl();
                    if (detailResponse.isRiskPage()) {
                        riskPaused = true;
                        riskVerifyUrl = detailUrl;
                        if (platformRiskCooldown != null) {
                            platformRiskCooldown.recordPause(ScoringModels.PLATFORM_WPIN, Instant.now());
                        }
                        log.warn("外聘网详情页触发阿里云 WAF 滑块验证，立即安全暂停并保留已采列表岗位: {}", detailUrl);
                        break;
                    }
                    if (detailResponse.isLoginPage()) {
                        loginExpired = true;
                        playwrightManager.invalidateWpinLogin();
                        log.warn("外聘网详情页跳转到登录页，登录态已失效: {}", detailUrl);
                        break;
                    }
                    if (!detailResponse.isSuccess() || !detailResponse.isAtPath(WpinReadPage.sameOriginPath(target.getSourceUrl()))) continue;

                    WpinDetailDraft detail = parseDetailPageHtml(detailResponse.html(), detailUrl);
                    WpinJobEntity patch = new WpinJobEntity();
                    patch.setExternalJobId(target.getExternalJobId());
                    patch.setJobKey(target.getJobKey());
                    patch.setJobName(target.getJobName());
                    patch.setCompanyName(target.getCompanyName());
                    patch.setSalary(detail.getSalary());
                    patch.setLocation(isNonBlank(detail.getLocation()) ? detail.getLocation() : target.getLocation());
                    patch.setCountryRegion(isNonBlank(detail.getCountryRegion()) ? detail.getCountryRegion() : target.getCountryRegion());
                    patch.setExperience(detail.getExperience());
                    patch.setDegree(detail.getDegree());
                    patch.setIndustry(detail.getIndustry());
                    patch.setCompanyScale(detail.getCompanyScale());
                    patch.setCompanyNature(detail.getCompanyNature());
                    patch.setCompanyAddress(detail.getCompanyAddress());
                    patch.setPublishedAt(detail.getPublishedAt());
                    patch.setHrActiveStatus(detail.getHrActiveStatus());
                    patch.setJobDescription(detail.getJobDescription());
                    patch.setVisaSupport(detail.getVisaSupport());
                    patch.setWelfareTagsJson(WpinService.writeJson(detail.getWelfareTags()));
                    if (detail.getJobLabels() != null && !detail.getJobLabels().isEmpty()) {
                        patch.setJobLabels(WpinService.writeJson(detail.getJobLabels()));
                    }
                    patch.setSourceUrl(target.getSourceUrl());

                    wpinService.upsertJob(patch, true, List.of(), null);
                    detailFetched++;
                    page.waitForTimeout(detailFetchedPage.viaFetch() ? 320 : 900);
                }
            }

            if (detailFetched > 0) {
                rescoreCollectedTracks(scannedTrackIds, scannedUnbound);
            }

            String summary;
            if (loginExpired) {
                summary = "外聘网登录态已失效，请重新登录后再启动采集。";
            } else if (riskPaused) {
                summary = String.format("本轮已保存 %d 个列表岗位（新增 %d / 补全详情 %d），遇到阿里云滑块安全验证已自动暂停，请在受控浏览器手动划过验证后点击「继续采集」。",
                        scanned, newlyInserted, detailFetched);
            } else if (listReadFailed) {
                summary = String.format("部分外聘网列表未能读取，本轮已保存 %d 个岗位（新增 %d / 补全详情 %d）。",
                        scanned, newlyInserted, detailFetched);
            } else {
                summary = String.format("外聘网采集完成：扫描 %d 岗（新增 %d 岗，补全详情 %d 岗）",
                        scanned, newlyInserted, detailFetched);
            }
            if (!loginExpired && !riskPaused) {
                playwrightManager.trySyncRotatedCookies(ScoringModels.PLATFORM_WPIN, "scan completed");
            }
            return CollectionResult.builder()
                    .scannedCount(scanned)
                    .newJobCount(newlyInserted)
                    .detailFetchedCount(detailFetched)
                    .riskPaused(riskPaused)
                    .loginExpired(loginExpired)
                    .riskVerifyUrl(riskVerifyUrl)
                    .summaryMessage(summary)
                    .build();
        });
    }

    private List<ScanTask> buildScanTasks(WpinConfigDto cfg, Long explicitTrackId) {
        List<ScanTask> tasks = new ArrayList<>();
        if (cfg.isEnableExpectFeed() && wpinService != null) {
            List<PlatformExpectationBindingEntity> expectations = wpinService.listActiveExpectations(explicitTrackId);
            for (PlatformExpectationBindingEntity exp : expectations) {
                if (exp == null) continue;
                String pos = isNonBlank(exp.getPositionName()) ? exp.getPositionName().trim() : "";
                String label = isNonBlank(exp.getExpectLabel()) ? exp.getExpectLabel().trim() : pos;
                List<Long> trackIds = exp.getTrackId() != null && exp.getTrackId() > 0 ? List.of(exp.getTrackId()) : List.of();
                String directUrl = matchingFeedUrl(exp.getMatchingFeedPath());
                if (directUrl == null && isNonBlank(exp.getExpectId()) && exp.getExpectId().startsWith("match:")) {
                    directUrl = matchingFeedUrl(exp.getExpectId().substring("match:".length()).trim());
                }
                if (isNonBlank(directUrl) || isNonBlank(pos)) {
                    String source = directUrl != null ? CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED : CanonicalJob.SOURCE_KEYWORD_SEARCH;
                    tasks.add(new ScanTask(pos, directUrl, trackIds, source,
                            exp.getExpectId(), label));
                }
            }
        }
        if (cfg.isEnableKeywordSearch()) {
            List<WpinService.KeywordTask> keywordTasks = wpinService.resolveKeywordTasks(explicitTrackId);
            for (WpinService.KeywordTask kt : keywordTasks) {
                tasks.add(new ScanTask(kt.keyword(), null, kt.trackIds(), CanonicalJob.SOURCE_KEYWORD_SEARCH, null, null));
            }
        }
        return tasks;
    }

    static String matchingFeedUrl(String raw) {
        String url = resolveCollectionUrl(raw);
        String path = WpinReadPage.sameOriginPath(url);
        return path != null && (path.equals("/personal/jobs_matching_list.htm") || path.startsWith("/personal/jobs_matching_list/"))
                ? url : null;
    }

    /**
     * 外聘网受控单岗一键投递（调用站内原生 `/ajax_personal/resume_apply.htm?jid={extId}` 并严格核验 JSON 回执，零盲猜）。
     */
    public SingleDeliverResult deliverSingleJob(WpinJobEntity job) {
        if (job == null || !safe(job.getExternalJobId()).matches("[0-9]{1,18}")) {
            return new SingleDeliverResult(false, false, "未投递", "岗位信息缺失或缺少外聘网外部 ID");
        }
        if (playwrightManager == null || wpinService == null) {
            return new SingleDeliverResult(false, false, "未投递", "浏览器管理器或外聘网服务未就绪");
        }
        if (!playwrightManager.ensureLoggedInOrWake(ScoringModels.PLATFORM_WPIN)) {
            return new SingleDeliverResult(false, false, "未投递", "请先登录外聘网账号后再投递简历", false, true, false);
        }
        String extId = job.getExternalJobId().trim();
        String detailPath = "/jobs/jobs-show-" + extId + "-.htm";
        try {
            return playwrightManager.callWithReadOnlyTab(ScoringModels.PLATFORM_WPIN, page -> {
                WpinReadPage detail = WpinReadPage.navigate(page, BASE_URL + detailPath, 800);
                if (detail.isRiskPage()) {
                    return riskPausedDelivery("外聘网触发阿里云滑块安全验证，已暂停投递，请先完成验证", false);
                }
                if (detail.isLoginPage()) return expiredDeliveryLogin(false);
                String html = detail.html();
                if (!detail.isSuccess() || !detail.isAtPath(detailPath)) {
                    return new SingleDeliverResult(false, false, "未投递", "未能读取外聘网岗位详情，请打开原页核对");
                }
                if (html.contains("该职位已关闭") || html.contains("该职位不存在") || html.contains("职位已下线")) {
                    if (job.getId() != null) wpinService.markJobClosedWithoutTouchingUpdatedAt(job.getId());
                    return new SingleDeliverResult(false, false, "未投递", "该外聘网岗位已关闭或下线，无法投递");
                }

                Object raw = page.evaluate("""
                        async (jid) => {
                          const controller = new AbortController();
                          const timer = setTimeout(() => controller.abort(), 12000);
                          try {
                            const response = await fetch('/ajax_personal/resume_apply.htm?jid=' + encodeURIComponent(jid), {
                              method: 'GET',
                              credentials: 'include',
                              mode: 'same-origin',
                              signal: controller.signal,
                              headers: {
                                'X-Requested-With': 'XMLHttpRequest',
                                'Accept': 'application/json, text/javascript, */*; q=0.01'
                              }
                            });
                            const text = await response.text();
                            let json = null;
                            try { json = JSON.parse(text); } catch (e) {}
                            return { ok: response.ok, statusCode: response.status, finalUrl: response.url, text, json };
                          } catch (e) {
                            return { ok: false, statusCode: 0, text: '' };
                          } finally {
                            clearTimeout(timer);
                          }
                        }
                        """, extId);

                if (!(raw instanceof Map<?, ?> respMap)) {
                    return unconfirmedDelivery("未能读取外聘网投递回执，请打开原页手动核对");
                }
                String text = respMap.get("text") instanceof String value ? value : "";
                String landing = respMap.get("finalUrl") instanceof String value ? value : "";
                boolean httpOk = Boolean.TRUE.equals(respMap.get("ok"))
                        && respMap.get("statusCode") instanceof Number number && number.intValue() == 200;
                if (isAliyunWafOrSliderPage(landing, "", text)) {
                    return riskPausedDelivery("投递时触发阿里云滑块安全验证，已自动暂停，请在原页核对结果", true);
                }
                if (WpinReadPage.isLoginPage(landing, text)) return expiredDeliveryLogin(!httpOk);
                if (!httpOk || !"/ajax_personal/resume_apply.htm".equals(WpinReadPage.sameOriginPath(landing))
                        || !(respMap.get("json") instanceof Map<?, ?> json)) {
                    return unconfirmedDelivery("外聘网未返回可确认的投递回执，请打开原页核对后再操作");
                }
                String apiStatus = String.valueOf(json.get("status"));
                String msg = json.get("msg") instanceof String value ? value.trim() : "";
                if (msg.contains("请先登录") || msg.contains("请重新登录") || msg.contains("登录态已失效")) {
                    return expiredDeliveryLogin(false);
                }
                Object dataObj = json.get("data");
                Map<?, ?> data = dataObj instanceof Map<?, ?> dataMap ? dataMap : Map.of();
                Object rid = data.get("rid");
                if (rid != null && isNonBlank(String.valueOf(rid))) {
                    return new SingleDeliverResult(false, false, "未投递",
                            "外聘网在线简历完整度不足，请先在外聘网完善在线简历后再投递");
                }
                if ("0".equals(apiStatus) && "1".equals(String.valueOf(dataObj))) {
                    return new SingleDeliverResult(false, false, "未投递",
                            isNonBlank(msg) ? msg : "请先在外聘网创建一份在线简历后再投递");
                }
                String dataHtml = data.get("html") instanceof String value ? value : "";
                String combinedMsg = (cleanText(msg) + " " + cleanText(dataHtml)).trim();
                if (NEGATED_APPLICATION_RECEIPT.matcher(combinedMsg).find()) {
                    return unconfirmedDelivery("外聘网投递回执需要核对，请打开原页确认");
                }
                if ("1".equals(apiStatus) && SUCCESSFUL_APPLICATION_RECEIPT.matcher(combinedMsg).find()) {
                    return wpinService.markDelivered(job.getId())
                            ? new SingleDeliverResult(true, false, "已投递", "已在外聘网投递简历")
                            : unconfirmedDelivery("外聘网已确认投递，本地记录未保存，请核对后再操作");
                }
                if (("0".equals(apiStatus) || "1".equals(apiStatus))
                        && HISTORICAL_APPLICATION_RECEIPT.matcher(combinedMsg).find()) {
                    return wpinService.syncAlreadyDelivered(job.getId())
                            ? new SingleDeliverResult(true, true, "已投递", "该岗位已投递过，已同步本地状态")
                            : unconfirmedDelivery("外聘网显示该岗位此前已投递，本地记录未保存，请核对后再操作");
                }
                return unconfirmedDelivery("外聘网投递回执需要核对，请打开原页确认");
            });
        } catch (Exception e) {
            log.warn("外聘网单岗投递异常 (jobId={}, extId={}): {}", job.getId(), extId, e.getMessage());
            return unconfirmedDelivery("外聘网投递未能确认，请打开原页核对后再操作");
        }
    }

    private SingleDeliverResult expiredDeliveryLogin(boolean unconfirmed) {
        playwrightManager.invalidateWpinLogin();
        return new SingleDeliverResult(false, false, "未投递", "外聘网登录态已失效，请重新登录后核对投递结果",
                unconfirmed, true, false);
    }

    private SingleDeliverResult riskPausedDelivery(String message, boolean unconfirmed) {
        if (platformRiskCooldown != null) {
            platformRiskCooldown.recordPause(ScoringModels.PLATFORM_WPIN, Instant.now());
        }
        return new SingleDeliverResult(false, false, "未投递", message, unconfirmed, false, true);
    }

    private static SingleDeliverResult unconfirmedDelivery(String message) {
        return new SingleDeliverResult(false, false, "未投递", message, true, false, false);
    }

    private void rescoreCollectedTracks(Set<Long> trackIds, boolean scannedUnbound) {
        if (preScreenScoringService == null) return;
        if (jobTrackService != null) {
            for (Long trackId : trackIds) {
                try {
                    preScreenScoringService.rescoreAllJobs(ScoringModels.PLATFORM_WPIN,
                            jobTrackService.getProfileForTrack(trackId), trackId);
                } catch (Exception e) {
                    log.debug("外聘网方向 {} 初筛重算失败: {}", trackId, e.getMessage());
                }
            }
        }
        if (scannedUnbound && preferenceProfileService != null) {
            try {
                preScreenScoringService.rescoreAllJobs(ScoringModels.PLATFORM_WPIN,
                        preferenceProfileService.getOrCreateActiveProfile());
            } catch (Exception e) {
                log.debug("外聘网默认方向初筛重算失败: {}", e.getMessage());
            }
        }
    }

    private static String findSalary(String text) {
        Matcher matcher = SALARY_TEXT_PATTERN.matcher(text);
        while (matcher.find()) {
            String candidate = matcher.group().trim();
            if (isRecognizedSalary(candidate)) return candidate;
        }
        return null;
    }

    private static boolean isRecognizedSalary(String salary) {
        if (!isNonBlank(salary)) return false;
        if (salary.contains("面议")) return true;
        BossService.StructuredSalary parsed = BossService.parseSalaryWithCurrency(salary);
        return parsed != null && parsed.minAmount() != null;
    }

    public static String buildListUrl(String keyword, int pageNo) {
        if (!isNonBlank(keyword)) {
            if (pageNo > 1) {
                return BASE_URL + "/jobs/jobs_list/page/" + pageNo + ".htm";
            }
            return LIST_URL_TEMPLATE;
        }
        StringBuilder sb = new StringBuilder(LIST_URL_TEMPLATE);
        sb.append("?key=").append(URLEncoder.encode(keyword.trim(), StandardCharsets.UTF_8));
        if (pageNo > 1) {
            sb.append("&page=").append(pageNo);
        }
        return sb.toString();
    }

    static boolean matchesTargetRegions(WpinCardDraft card, List<String> targetRegions) {
        boolean hasExplicitLocation = !card.isLocationInferredFromTitle();
        return OverseasLocationCatalog.matchesTargetRegions(
                hasExplicitLocation ? card.getLocation() : null,
                hasExplicitLocation ? card.getCountryRegion() : null,
                card.getJobName(), targetRegions);
    }

    private static WpinJobEntity toEntityFromCard(WpinCardDraft card) {
        WpinJobEntity e = new WpinJobEntity();
        e.setExternalJobId(card.getExternalJobId());
        e.setJobKey("wpin:" + card.getExternalJobId());
        e.setJobName(card.getJobName());
        e.setCompanyName(card.getCompanyName());
        e.setSalary(card.getSalary());
        e.setLocation(card.getLocation());
        e.setCountryRegion(card.getCountryRegion());
        e.setExperience(card.getExperience());
        e.setDegree(card.getDegree());
        e.setPublishedAt(card.getPublishedAt());
        e.setSourceUrl(card.getSourceUrl());
        e.setVisaSupport(card.getVisaSupport());
        e.setWelfareTagsJson(WpinService.writeJson(card.getWelfareTags()));
        return e;
    }

    private FetchedPage fetchPage(Page page, String targetUrl, boolean useFastFetch, int navigateWaitMs,
                                  boolean allowNavigationFallback) {
        if (!isCollectionUrl(targetUrl)) {
            return new FetchedPage(new WpinReadPage(false, 0, "", "", ""), false);
        }
        if (useFastFetch) {
            WpinReadPage fast = WpinReadPage.fetchInPage(page, targetUrl);
            if (fast.statusCode() != 0 || !allowNavigationFallback) {
                return new FetchedPage(fast, true);
            }
        }
        return new FetchedPage(WpinReadPage.navigate(page, targetUrl, navigateWaitMs), false);
    }

    private static void emitProgress(Consumer<JobProgressMessage> sink, String message, int current, int total) {
        if (sink == null) return;
        try {
            JobProgressMessage msg = new JobProgressMessage();
            msg.setType("PROGRESS");
            msg.setMessage(message);
            msg.setCurrent(current);
            msg.setTotal(total);
            sink.accept(msg);
        } catch (Exception ignored) {}
    }

    private static List<String> extractKeywords(String text, List<String> dict) {
        if (!isNonBlank(text)) return List.of();
        LinkedHashSet<String> found = new LinkedHashSet<>();
        for (String kw : dict) {
            if (text.contains(kw)) found.add(kw);
        }
        return new ArrayList<>(found);
    }

    private static String firstMatchGroup(String text, String... patterns) {
        if (!isNonBlank(text)) return null;
        for (String p : patterns) {
            Matcher m = Pattern.compile(p).matcher(text);
            if (m.find() && m.groupCount() >= 1) {
                String g = m.group(1);
                if (isNonBlank(g)) return g;
            }
        }
        return null;
    }

    private static String matchFirst(Pattern pattern, String text) {
        if (!isNonBlank(text)) return null;
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group().trim() : null;
    }

    private static String cleanText(String htmlFragment) {
        if (!isNonBlank(htmlFragment)) return "";
        String noScript = htmlFragment
                .replaceAll("(?is)<script[^>]*>.*?</script>", " ")
                .replaceAll("(?is)<style[^>]*>.*?</style>", " ")
                // 行内高亮/强调标签（如搜索高亮 <u class="highlight">运维工程师</u>）无缝剥离，避免中文词被插空格拆开
                .replaceAll("(?i)</?(?:u|em|b|strong|i|font|mark|small)\\b[^>]*>", "")
                .replaceAll("(?s)<[^>]+>", " ");
        return unescapeEntities(noScript).replaceAll("\\s+", " ").trim();
    }

    private static String cleanMultilineText(String htmlFragment) {
        if (!isNonBlank(htmlFragment)) return "";
        String withNewlines = htmlFragment
                .replaceAll("(?is)<script[^>]*>.*?</script>", "")
                .replaceAll("(?is)<style[^>]*>.*?</style>", "")
                .replaceAll("(?i)<(?:br|/p|/div|/li)\\s*/?>", "\n")
                .replaceAll("(?s)<[^>]+>", " ");
        return unescapeEntities(withNewlines)
                .replaceAll("[ \\t\\r]+", " ")
                .replaceAll("\\n{3,}", "\n\n")
                .trim();
    }

    private static String unescapeEntities(String s) {
        return s.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'");
    }

    private static String safe(String s) {
        return s != null ? s.trim() : "";
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }
}
