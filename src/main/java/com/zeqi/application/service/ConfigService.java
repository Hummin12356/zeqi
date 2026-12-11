package com.zeqi.application.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.entity.ConfigEntity;
import com.zeqi.application.mapper.ConfigMapper;
import com.zeqi.application.scoring.service.AiAdvisorService;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.manager.BrowserLauncherResolver;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserEngineMode;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserProxyMode;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import com.zeqi.worker.zhilian.ZhilianConfig;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置服务类
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConfigService {
    public static final String DISCLAIMER_CURRENT_VERSION = "v1";
    public static final String KEY_DISCLAIMER_ACCEPTED_VERSION = "DISCLAIMER_ACCEPTED_VERSION";
    public static final String KEY_DISCLAIMER_ACCEPTED_AT = "DISCLAIMER_ACCEPTED_AT";
    public static final String KEY_BROWSER_ENGINE_MODE = "BROWSER_ENGINE_MODE";
    public static final String KEY_BROWSER_CUSTOM_PATH = "BROWSER_CUSTOM_PATH";
    public static final String KEY_BROWSER_PROXY_MODE = "BROWSER_PROXY_MODE";
    public static final BrowserSettingsSnapshot DEFAULT_BROWSER_SETTINGS =
            new BrowserSettingsSnapshot(BrowserEngineMode.BUNDLED_FIRST, "", BrowserProxyMode.DIRECT);

    public record BrowserSettingsSnapshot(BrowserEngineMode engineMode, String customPath, BrowserProxyMode proxyMode) {}

    private final ConfigMapper configMapper;
    private final LiepinService liepinService;
    private final BossService bossService;
    private final ZhilianService zhilianService;
    private final Job51Service job51Service;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @PostConstruct
    public void syncRuntimePolicyFlags() {
        try {
            CollectionLimitPolicy.setUnrestrictedPlatformLimitsEnabled(
                    Boolean.TRUE.equals(getPlatformLimitsMode().get("unrestricted")));
        } catch (Exception e) {
            CollectionLimitPolicy.setUnrestrictedPlatformLimitsEnabled(false);
            log.debug("初始化运行期外站上限模式失败（忽略并保持默认安全上限）: {}", e.getMessage());
        }
    }

    private static boolean isTruthyFlag(String raw) {
        if (raw == null) return false;
        String trimmed = raw.trim();
        return "1".equals(trimmed) || "true".equalsIgnoreCase(trimmed);
    }

    private void lockConfigWrites() {
        configMapper.update(null, new UpdateWrapper<ConfigEntity>().setSql("id = id").apply("1 = 0"));
    }

    /**
     * 获取所有配置（以Map形式返回）
     * @return 配置Map，key为config_key，value为config_value
     */
    public Map<String, String> getAllConfigsAsMap() {
        List<ConfigEntity> configs = configMapper.selectList(null);
        Map<String, String> configMap = new HashMap<>();

        for (ConfigEntity config : configs) {
            configMap.put(config.getConfigKey(), config.getConfigValue());
        }

        return configMap;
    }

    /**
     * 获取所有配置
     * @return 配置列表
     */
    public List<ConfigEntity> getAllConfigs() {
        return configMapper.selectList(null);
    }

    /**
     * 根据配置键获取配置
     * @param configKey 配置键
     * @return 配置实体
     */
    public ConfigEntity getConfigByKey(String configKey) {
        LambdaQueryWrapper<ConfigEntity> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ConfigEntity::getConfigKey, configKey);
        return configMapper.selectOne(queryWrapper);
    }

    /**
     * 根据分类获取配置列表
     * @param category 分类
     * @return 配置列表
     */
    public List<ConfigEntity> getConfigsByCategory(String category) {
        LambdaQueryWrapper<ConfigEntity> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ConfigEntity::getCategory, category);
        return configMapper.selectList(queryWrapper);
    }

    /**
     * 根据配置键获取配置值（可能为null）
     * @param configKey 配置键
     * @return 配置值或null
     */
    public String getConfigValue(String configKey) {
        ConfigEntity entity = getConfigByKey(configKey);
        return entity != null ? entity.getConfigValue() : null;
    }

    /**
     * 根据配置键获取必填配置值（缺失或空则抛异常）
     * @param configKey 配置键
     * @return 配置值（非空）
     * @throws IllegalStateException 当配置缺失或空白时抛出
     */
    public String requireConfigValue(String configKey) {
        String value = getConfigValue(configKey);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少必要配置: " + configKey);
        }
        return value;
    }

    /**
     * 获取AI调用所需的基础配置（BASE_URL, API_KEY, MODEL）
     * @return 配置Map，包含 BASE_URL, API_KEY, MODEL 键
     */
    public Map<String, String> getAiConfigs() {
        Map<String, String> gateway = getAiGatewaySettings();
        for (String key : List.of("BASE_URL", "API_KEY", "MODEL")) {
            String value = gateway.get(key);
            if (value == null || value.isBlank()) throw new IllegalStateException("缺少必要配置: " + key);
        }
        return gateway;
    }

    public Map<String, String> getAiGatewaySettings() {
        return getConfigValues(List.of("BASE_URL", "API_KEY", "MODEL"));
    }

    private Map<String, String> getConfigValues(List<String> keys) {
        Map<String, String> values = new HashMap<>();
        for (ConfigEntity item : configMapper.selectList(new LambdaQueryWrapper<ConfigEntity>()
                .in(ConfigEntity::getConfigKey, keys))) {
            values.put(item.getConfigKey(), item.getConfigValue());
        }
        return values;
    }

    /**
     * 批量更新配置，键不存在时自动新增
     * @param configMap 配置Map，key为config_key，value为config_value
     * @return 成功写入的配置数量
     */
    public int batchUpdateConfigs(Map<String, String> configMap) {
        return batchUpdateConfigs(configMap, null);
    }

    /** 带 afterCommit 的保存要求整批写入成功，再在写锁内应用运行配置。 */
    public int batchUpdateConfigs(Map<String, String> configMap, Runnable afterCommit) {
        configMap.keySet().forEach(key -> validateConfigKey(key, afterCommit != null));
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockConfigWrites,
                () -> {
                    validateAiGatewayUpdate(configMap);
                    int updateCount = 0;

                    for (Map.Entry<String, String> entry : configMap.entrySet()) {
                        if (upsertConfig(entry.getKey(), entry.getValue())) {
                            updateCount++;
                        } else if (afterCommit != null) {
                            throw new IllegalStateException("未能完整保存设置，请重试");
                        } else if ("BASE_URL".equals(entry.getKey()) || "API_KEY".equals(entry.getKey())) {
                            throw new IllegalStateException("无法保存完整的大模型网关配置");
                        }
                    }

                    return updateCount;
                },
                afterCommit == null ? null : updated -> afterCommit.run()
        );
    }

    private static void validateConfigKey(String key, boolean advisorPolicySave) {
        String limitsPrefix = CollectionLimitPolicy.CFG_UNRESTRICTED_PLATFORM_LIMITS;
        if (key != null && key.regionMatches(true, 0, limitsPrefix, 0, limitsPrefix.length())) {
            throw new IllegalArgumentException("请从外站采集与投递安全上限设置切换模式");
        }
        if (AiAdvisorService.CFG_CONCURRENCY.equals(key) && !advisorPolicySave) {
            throw new IllegalArgumentException("请从 AI 参谋策略设置调整并发数");
        }
        if (KEY_BROWSER_ENGINE_MODE.equalsIgnoreCase(key)
                || KEY_BROWSER_CUSTOM_PATH.equalsIgnoreCase(key)
                || KEY_BROWSER_PROXY_MODE.equalsIgnoreCase(key)) {
            throw new IllegalArgumentException("请从系统设置的「采集浏览器与网络」面板修改浏览器与代理配置");
        }
    }

    /**
     * 更新单个配置，键不存在时自动新增
     * @param configKey 配置键
     * @param configValue 配置值
     * @return 是否写入成功
     */
    public boolean updateConfig(String configKey, String configValue) {
        validateConfigKey(configKey, false);
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockConfigWrites,
                () -> {
                    if ("BASE_URL".equals(configKey)) validateAiGatewayUpdate(Map.of(configKey, configValue));
                    return upsertConfig(configKey, configValue);
                }
        );
    }

    private void validateAiGatewayUpdate(Map<String, String> changes) {
        if (!changes.containsKey("BASE_URL")) return;
        String nextUrl = changes.get("BASE_URL");
        if (nextUrl == null) throw new IllegalArgumentException("API Base URL 必须是字符串");
        if (!nextUrl.isBlank()) AiService.gatewayOrigin(nextUrl);
        Map<String, String> saved = getAiGatewaySettings();
        String savedKey = saved.get("API_KEY");
        String nextKey = changes.get("API_KEY");
        if (savedKey != null && !savedKey.isBlank() && !AiService.sameGatewayOrigin(nextUrl, saved.get("BASE_URL")) && nextKey == null) {
            throw new IllegalArgumentException("网关地址已变更，请一并提交要使用的 API Key，或明确清空");
        }
    }

    /**
     * 写入一个配置项：存在则更新，不存在则新增。
     * <p>
     * 这里必须是 upsert 而不是单纯的 update。config 表里的键（BASE_URL、API_KEY、
     * MODEL、HOOK_URL、BOT_IS_SEND）原先依赖数据库文件预先带好，一旦某个键不存在，
     * 旧实现只打一行 warn 就返回 false，接口在前端看来是保存成功了，实际一个字都没
     * 落库，而读取侧 requireConfigValue 会持续抛"缺少必要配置"——用户根本查不出原因。
     * 新增配置键时同样会踩这个坑：老用户的库里没有那一行，写入就静默失败。
     */
    private boolean upsertConfig(String configKey, String configValue) {
        if (configKey == null || configKey.isBlank()) {
            log.warn("配置键为空，跳过写入");
            return false;
        }

        ConfigEntity config = getConfigByKey(configKey);

        if (config != null) {
            config.setConfigValue(configValue);
            config.setUpdatedAt(LocalDateTime.now());
            if (configMapper.updateById(config) > 0) {
                log.info("更新配置: {}", configKey);
                return true;
            }
            log.warn("更新配置失败: {}", configKey);
            return false;
        }

        ConfigEntity created = new ConfigEntity();
        created.setConfigKey(configKey);
        created.setConfigValue(configValue);
        created.setConfigType("string");
        created.setCategory("custom");
        created.setDescription("由配置接口自动创建");
        created.setCreatedAt(LocalDateTime.now());
        created.setUpdatedAt(LocalDateTime.now());

        if (configMapper.insert(created) > 0) {
            log.info("配置键不存在，已自动创建: {}", configKey);
            return true;
        }
        log.warn("创建配置失败: {}", configKey);
        return false;
    }

    /**
     * 创建新配置
     * @param config 配置实体
     * @return 是否创建成功
     */
    public boolean createConfig(ConfigEntity config) {
        validateConfigKey(config.getConfigKey(), false);
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockConfigWrites,
                () -> {
                    config.setCreatedAt(LocalDateTime.now());
                    config.setUpdatedAt(LocalDateTime.now());

                    int result = configMapper.insert(config);

                    if (result > 0) {
                        log.info("创建配置成功: {} = {}", config.getConfigKey(), config.getConfigValue());
                        return true;
                    }

                    return false;
                }
        );
    }

    /**
     * 统一入口：从专表 liepin_config 读取并构建 LiepinConfig
     */
    public LiepinConfig getLiepinConfig() {
        return liepinService.loadLiepinConfig();
    }

    /**
     * 统一入口：从专表 boss_config 读取并构建 BossConfig
     */
    public BossConfig getBossConfig() {
        return bossService.loadBossConfig();
    }

    /**
     * 统一入口：从专表 zhilian_config 读取并构建 ZhilianConfig
     */
    public ZhilianConfig getZhilianConfig() {
        return zhilianService.loadZhilianConfig();
    }

    /**
     * 统一入口：从专表 job51_config 读取并构建 Job51Config
     */
    public Job51Config getJob51Config() {
        return job51Service.loadJob51Config();
    }

    /**
     * 查询首次启动使用须知与免责声明的确认状态。
     */
    public Map<String, Object> getDisclaimerStatus() {
        String acceptedVersion = getConfigValue(KEY_DISCLAIMER_ACCEPTED_VERSION);
        String acceptedAt = getConfigValue(KEY_DISCLAIMER_ACCEPTED_AT);
        boolean accepted = DISCLAIMER_CURRENT_VERSION.equals(acceptedVersion);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requiredVersion", DISCLAIMER_CURRENT_VERSION);
        out.put("acceptedVersion", acceptedVersion);
        out.put("accepted", accepted);
        out.put("acceptedAt", accepted ? acceptedAt : null);
        return out;
    }

    /**
     * 原子记录用户已阅读并知晓当前版本的使用须知与免责声明。
     */
    public Map<String, Object> acceptDisclaimer(String requestedVersion) {
        String version = (requestedVersion == null || requestedVersion.isBlank())
                ? DISCLAIMER_CURRENT_VERSION
                : requestedVersion.trim();
        if (!DISCLAIMER_CURRENT_VERSION.equals(version)) {
            throw new IllegalArgumentException("免责声明版本已更新，请刷新页面查看最新声明后再确认");
        }
        String acceptedAt = LocalDateTime.now().withNano(0).toString();
        int updated = batchUpdateConfigs(Map.of(
                KEY_DISCLAIMER_ACCEPTED_VERSION, version,
                KEY_DISCLAIMER_ACCEPTED_AT, acceptedAt
        ));
        if (updated < 2) {
            throw new IllegalStateException("保存免责声明确认记录失败");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requiredVersion", DISCLAIMER_CURRENT_VERSION);
        out.put("acceptedVersion", version);
        out.put("accepted", true);
        out.put("acceptedAt", acceptedAt);
        return out;
    }

    /**
     * 查询外站采集/投递安全上限是否已由用户显式解除（默认关闭，保护普通求职者账号）。
     */
    public Map<String, Object> getPlatformLimitsMode() {
        Map<String, String> saved = getConfigValues(List.of(
                CollectionLimitPolicy.CFG_UNRESTRICTED_PLATFORM_LIMITS,
                CollectionLimitPolicy.CFG_UNRESTRICTED_PLATFORM_LIMITS_ACK_AT));
        String acknowledgedAt = saved.get(CollectionLimitPolicy.CFG_UNRESTRICTED_PLATFORM_LIMITS_ACK_AT);
        boolean unrestricted = isTruthyFlag(saved.get(CollectionLimitPolicy.CFG_UNRESTRICTED_PLATFORM_LIMITS))
                && acknowledgedAt != null && !acknowledgedAt.isBlank();
        return platformLimitsMode(unrestricted, acknowledgedAt);
    }

    private static Map<String, Object> platformLimitsMode(boolean unrestricted, String acknowledgedAt) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unrestricted", unrestricted);
        out.put("acknowledgedAt", unrestricted ? acknowledgedAt : null);
        return out;
    }

    /**
     * 切换外站采集/投递安全上限解除状态：开启时必须显式确认高风险告知，关闭后立即恢复默认安全护栏。
     */
    public Map<String, Object> updatePlatformLimitsMode(boolean unrestricted, boolean acknowledgedRisk) {
        if (unrestricted && !acknowledgedRisk) {
            throw new IllegalArgumentException("解除外站采集与投递安全上限前，请先阅读并勾选确认高风险提示");
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockConfigWrites,
                () -> {
                    String now = LocalDateTime.now().withNano(0).toString();
                    if ((unrestricted && !upsertConfig(CollectionLimitPolicy.CFG_UNRESTRICTED_PLATFORM_LIMITS_ACK_AT, now))
                            || !upsertConfig(CollectionLimitPolicy.CFG_UNRESTRICTED_PLATFORM_LIMITS, unrestricted ? "1" : "0")) {
                        throw new IllegalStateException("未能保存安全上限模式，请重试");
                    }
                    return platformLimitsMode(unrestricted, now);
                },
                saved -> {
                    CollectionLimitPolicy.setUnrestrictedPlatformLimitsEnabled(unrestricted);
                    log.warn("外站采集/投递安全上限模式已切换: unrestricted={}", unrestricted);
                }
        );
    }

    public BrowserSettingsSnapshot getBrowserSettingsSnapshot() {
        Map<String, String> saved = getConfigValues(
                List.of(KEY_BROWSER_ENGINE_MODE, KEY_BROWSER_CUSTOM_PATH, KEY_BROWSER_PROXY_MODE));
        String path = saved.get(KEY_BROWSER_CUSTOM_PATH);
        return new BrowserSettingsSnapshot(
                BrowserEngineMode.parse(saved.get(KEY_BROWSER_ENGINE_MODE)),
                path == null ? "" : path.trim(),
                BrowserProxyMode.parse(saved.get(KEY_BROWSER_PROXY_MODE)));
    }

    /**
     * 仅保存本次提交的字段。在写事务内读取其余字段，避免覆盖其他窗口刚保存的设置。
     */
    public void updateBrowserSettings(BrowserEngineMode engineMode, String customPath, BrowserProxyMode proxyMode) {
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::lockConfigWrites,
                () -> {
                    BrowserSettingsSnapshot saved = getBrowserSettingsSnapshot();
                    BrowserEngineMode nextMode = engineMode != null ? engineMode : saved.engineMode();
                    boolean updatePath = customPath != null && !customPath.isBlank();
                    String nextPath = updatePath ? customPath : saved.customPath();
                    if (updatePath || engineMode == BrowserEngineMode.CUSTOM) {
                        nextPath = BrowserLauncherResolver.validateCustomBrowserPath(nextPath).toString();
                    }
                    if ((engineMode != null && !upsertConfig(KEY_BROWSER_ENGINE_MODE, nextMode.name()))
                            || (updatePath && !upsertConfig(KEY_BROWSER_CUSTOM_PATH, nextPath))
                            || (proxyMode != null && !upsertConfig(KEY_BROWSER_PROXY_MODE, proxyMode.name()))) {
                        throw new IllegalStateException("未能保存浏览器与代理配置，请重试");
                    }
                    return null;
                }
        );
    }
}
