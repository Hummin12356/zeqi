package com.zeqi.application.controller;

import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.worker.utils.Bot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * 配置控制器
 * 提供配置管理的REST API接口
 */
@Slf4j
@RestController
@RequestMapping("/api/config")
@CrossOrigin(origins = "*")
public class ConfigController {

    @Autowired
    private ConfigService configService;

    @Autowired
    private Bot bot;

    @Autowired
    private AiService aiService;

    /**
     * 获取所有配置
     * @return 配置Map
     */
    @GetMapping
    public ResponseEntity<Map<String, Object>> getAllConfigs() {
        Map<String, Object> response = new HashMap<>();

        try {
            Map<String, String> configs = configService.getAllConfigsAsMap();
            configs.keySet().removeIf(ConfigService.KEY_BROWSER_CUSTOM_PATH::equalsIgnoreCase);

            response.put("success", true);
            response.put("data", configs);
            response.put("message", "获取配置成功");

            return ResponseEntity.ok(response);

        } catch (Exception e) {
            log.error("获取配置失败", e);
            response.put("success", false);
            response.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "读取配置失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 根据配置键获取单个配置
     * @param key 配置键
     * @return 配置值
     */
    @GetMapping("/{key}")
    public ResponseEntity<Map<String, Object>> getConfigByKey(@PathVariable String key) {
        if (ConfigService.KEY_BROWSER_CUSTOM_PATH.equalsIgnoreCase(key)) {
            return ResponseEntity.notFound().build();
        }
        Map<String, Object> response = new HashMap<>();

        try {
            var config = configService.getConfigByKey(key);

            if (config != null) {
                response.put("success", true);
                response.put("data", config);
                response.put("message", "获取配置成功");
                return ResponseEntity.ok(response);
            } else {
                response.put("success", false);
                response.put("message", "配置不存在");
                return ResponseEntity.notFound().build();
            }

        } catch (Exception e) {
            log.error("获取配置失败: {}", key, e);
            response.put("success", false);
            response.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "读取配置失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 批量更新配置
     * @param configMap 配置Map，key为config_key，value为config_value
     * @return 更新结果
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> batchUpdateConfigs(@RequestBody Map<String, String> configMap) {
        Map<String, Object> response = new HashMap<>();

        try {
            if (configMap == null || configMap.isEmpty()) {
                response.put("success", false);
                response.put("message", "配置数据不能为空");
                return ResponseEntity.badRequest().body(response);
            }

            int updateCount = configService.batchUpdateConfigs(configMap);
            bot.reloadConfig();

            response.put("success", true);
            response.put("message", "配置更新成功");
            response.put("updateCount", updateCount);

            log.info("批量更新配置成功，共更新 {} 项", updateCount);
            return ResponseEntity.ok(response);

        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("批量更新配置失败", e);
            response.put("success", false);
            response.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "保存配置失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 更新单个配置
     * @param key 配置键
     * @param requestBody 请求体包含value
     * @return 更新结果
     */
    @PutMapping("/{key}")
    public ResponseEntity<Map<String, Object>> updateConfig(
            @PathVariable String key,
            @RequestBody Map<String, String> requestBody) {

        Map<String, Object> response = new HashMap<>();

        try {
            String value = requestBody.get("value");

            if (value == null) {
                response.put("success", false);
                response.put("message", "配置值不能为空");
                return ResponseEntity.badRequest().body(response);
            }

            boolean success = configService.updateConfig(key, value);

            if (success) {
                bot.reloadConfig();
                response.put("success", true);
                response.put("message", "配置更新成功");
                return ResponseEntity.ok(response);
            } else {
                response.put("success", false);
                response.put("message", "配置更新失败，配置键可能不存在");
                return ResponseEntity.badRequest().body(response);
            }

        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("更新配置失败: {}", key, e);
            response.put("success", false);
            response.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "保存配置失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 发送企业微信测试推送消息
     */
    @PostMapping("/bot/test")
    public ResponseEntity<Map<String, Object>> testBotPush(@RequestBody(required = false) Map<String, String> body) {
        Map<String, Object> response = new HashMap<>();
        String hookUrl = body != null ? body.get("hookUrl") : null;
        Bot.PushResult result = bot.sendTestMessage(hookUrl);
        response.put("success", result.success());
        response.put("message", result.message());
        return result.success() ? ResponseEntity.ok(response) : ResponseEntity.badRequest().body(response);
    }

    /**
     * 拉取 OpenAI 兼容网关可用模型列表（POST 传参，避免 API Key 暴露在 URL 查询串）
     */
    @PostMapping("/ai/models")
    public ResponseEntity<Map<String, Object>> fetchAiModels(@RequestBody(required = false) Map<String, String> body) {
        String baseUrl = body != null ? body.get("baseUrl") : null;
        String apiKey = body != null ? body.get("apiKey") : null;
        String aiProxy = body != null ? body.get("aiProxy") : null;
        Map<String, Object> result = aiService.fetchAvailableModels(baseUrl, apiKey, aiProxy);
        return Boolean.TRUE.equals(result.get("success"))
                ? ResponseEntity.ok(result)
                : ResponseEntity.badRequest().body(result);
    }

    /**
     * 测试 LLM API 连通性（兼容 OpenAI / DeepSeek / OneAPI / NewAPI / Ollama，支持推理强度校验）
     */
    @PostMapping("/ai/test")
    public ResponseEntity<Map<String, Object>> testAiConnection(@RequestBody(required = false) Map<String, String> body) {
        String baseUrl = body != null ? body.get("baseUrl") : null;
        String apiKey = body != null ? body.get("apiKey") : null;
        String model = body != null ? body.get("model") : null;
        String aiProxy = body != null ? body.get("aiProxy") : null;
        String reasoningEffort = body != null ? body.get("reasoningEffort") : null;
        Map<String, Object> result = aiService.testConnection(baseUrl, apiKey, model, aiProxy, reasoningEffort);
        return Boolean.TRUE.equals(result.get("success"))
                ? ResponseEntity.ok(result)
                : ResponseEntity.badRequest().body(result);
    }

    /**
     * 查询首次启动使用须知与免责声明确认状态
     */
    @GetMapping("/disclaimer")
    public ResponseEntity<Map<String, Object>> getDisclaimerStatus() {
        Map<String, Object> response = new HashMap<>();
        try {
            response.put("success", true);
            response.put("data", configService.getDisclaimerStatus());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("查询免责声明状态失败", e);
            response.put("success", false);
            response.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "读取使用须知状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 确认当前版本使用须知与免责声明
     */
    @PostMapping("/disclaimer/accept")
    public ResponseEntity<Map<String, Object>> acceptDisclaimer(@RequestBody(required = false) Map<String, String> body) {
        Map<String, Object> response = new HashMap<>();
        try {
            String version = body != null ? body.get("version") : null;
            response.put("success", true);
            response.put("message", "已记录使用须知与免责声明确认状态");
            response.put("data", configService.acceptDisclaimer(version));
            return ResponseEntity.ok(response);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("保存免责声明确认状态失败", e);
            response.put("success", false);
            response.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "保存确认状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 查询外站采集/投递安全上限解除状态
     */
    @GetMapping("/platform-limits-mode")
    public ResponseEntity<Map<String, Object>> getPlatformLimitsMode() {
        Map<String, Object> response = new HashMap<>();
        try {
            response.put("success", true);
            response.put("data", configService.getPlatformLimitsMode());
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("查询外站安全上限模式失败", e);
            response.put("success", false);
            response.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "读取安全上限模式失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 切换外站采集/投递安全上限解除状态（开启需显式确认风险）
     */
    @PostMapping("/platform-limits-mode")
    public ResponseEntity<Map<String, Object>> updatePlatformLimitsMode(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> response = new HashMap<>();
        try {
            boolean unrestricted = body != null && Boolean.TRUE.equals(body.get("unrestricted"));
            boolean acknowledgedRisk = body != null && Boolean.TRUE.equals(body.get("acknowledgedRisk"));
            Map<String, Object> data = configService.updatePlatformLimitsMode(unrestricted, acknowledgedRisk);
            response.put("success", true);
            response.put("data", data);
            response.put("message", unrestricted
                    ? "已解除外站采集与投递安全上限（高风险自负），底层的滑块/验证码熔断与串行停顿仍保持生效"
                    : "已恢复默认外站采集与投递安全上限保护");
            return ResponseEntity.ok(response);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("更新外站安全上限模式失败", e);
            response.put("success", false);
            response.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "保存安全上限模式失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    /**
     * 健康检查接口
     * @return 服务状态
     */
    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> healthCheck() {
        Map<String, Object> response = new HashMap<>();
        response.put("success", true);
        response.put("service", "ConfigController");
        response.put("status", "healthy");
        response.put("timestamp", System.currentTimeMillis());

        return ResponseEntity.ok(response);
    }
}
