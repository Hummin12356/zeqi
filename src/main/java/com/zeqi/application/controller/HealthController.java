package com.zeqi.application.controller;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 系统健康检查与版本信息控制器
 */
@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
public class HealthController {

    private final ObjectProvider<BuildProperties> buildPropertiesProvider;
    private final ObjectProvider<ZeQiRuntimeProperties> runtimePropertiesProvider;
    private final String fallbackVersion;
    private final String appName;
    private final String appSlogan;

    @Autowired(required = false)
    private ApplicationAvailability availability;

    public HealthController(
            ObjectProvider<BuildProperties> buildPropertiesProvider,
            String fallbackVersion,
            String appName,
            String appSlogan
    ) {
        this(buildPropertiesProvider, null, fallbackVersion, appName, appSlogan);
    }

    @Autowired
    public HealthController(
            ObjectProvider<BuildProperties> buildPropertiesProvider,
            ObjectProvider<ZeQiRuntimeProperties> runtimePropertiesProvider,
            @Value("${spring.info.app.version:1.1.8}") String fallbackVersion,
            @Value("${spring.info.app.name:择栖}") String appName,
            @Value("${spring.info.app.slogan:良禽择善木而栖}") String appSlogan
    ) {
        this.buildPropertiesProvider = buildPropertiesProvider;
        this.runtimePropertiesProvider = runtimePropertiesProvider;
        this.fallbackVersion = fallbackVersion;
        this.appName = appName;
        this.appSlogan = appSlogan;
    }

    /**
     * 健康检查接口（同时返回当前构建版本号、运行模式与品牌元信息，供前端与 Tauri 桌面壳就绪探测读取）
     *
     * @return 健康状态与版本元数据
     */
    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        BuildProperties build = buildPropertiesProvider != null
                ? buildPropertiesProvider.getIfAvailable()
                : null;
        ZeQiRuntimeProperties runtimeProps = runtimePropertiesProvider != null
                ? runtimePropertiesProvider.getIfAvailable()
                : null;
        String version = (build != null && build.getVersion() != null && !build.getVersion().isBlank())
                ? build.getVersion()
                : fallbackVersion;
        Instant buildTime = build != null ? build.getTime() : null;
        String runMode = runtimeProps != null
                ? runtimeProps.getResolvedRunMode().name()
                : ZeQiRuntimeProperties.RunMode.DEV.name();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "UP");
        response.put("timestamp", System.currentTimeMillis());
        response.put("service", "ZeQi");
        response.put("brand", appName);
        response.put("slogan", appSlogan);
        response.put("version", version);
        response.put("runMode", runMode);
        response.put("ready", availability == null || availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC);
        if (buildTime != null) {
            response.put("buildTime", buildTime.toString());
        }
        return ResponseEntity.ok(response);
    }
}
