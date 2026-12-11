package com.zeqi.application.controller;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.ConfigService.BrowserSettingsSnapshot;
import com.zeqi.worker.manager.BrowserLauncherResolver;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserEngineMode;
import com.zeqi.worker.manager.BrowserLauncherResolver.BrowserProxyMode;
import com.zeqi.worker.manager.BrowserLauncherResolver.DetectedBrowser;
import com.zeqi.worker.manager.BrowserLauncherResolver.ResolvedBrowser;
import com.zeqi.worker.manager.PlaywrightManager;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 采集浏览器内核切换、网络代理模式与安全重启管理接口（强制本机回环访问）。
 */
@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/browser")
public class BrowserSettingsController {

    private final ConfigService configService;
    private final PlaywrightManager playwrightManager;
    private final ZeQiRuntimeProperties runtimeProperties;

    @Autowired
    public BrowserSettingsController(
            ConfigService configService,
            PlaywrightManager playwrightManager,
            @Autowired(required = false) ZeQiRuntimeProperties runtimeProperties
    ) {
        this.configService = configService;
        this.playwrightManager = playwrightManager;
        this.runtimeProperties = runtimeProperties != null ? runtimeProperties : new ZeQiRuntimeProperties();
    }

    @GetMapping("/settings")
    public ResponseEntity<Map<String, Object>> getBrowserSettings(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "采集浏览器与代理设置仅允许本机访问");
        return ResponseEntity.ok(buildSettingsPayload());
    }

    @PutMapping("/settings")
    public ResponseEntity<Map<String, Object>> updateBrowserSettings(
            HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        LocalAccessGuard.requireLocalAccess(request, "采集浏览器与代理设置仅允许本机修改");
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "请求体不能为空"
            ));
        }

        String rawEngineMode = body.get("engineMode") != null ? String.valueOf(body.get("engineMode")) : null;
        String rawProxyMode = body.get("proxyMode") != null ? String.valueOf(body.get("proxyMode")) : null;
        String rawCustomPath = body.get("customPath") != null ? String.valueOf(body.get("customPath")).trim() : "";

        BrowserEngineMode engineMode = parseStrictEngineMode(rawEngineMode);
        if (rawEngineMode != null && !rawEngineMode.isBlank() && engineMode == null) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "不支持的浏览器内核模式：" + rawEngineMode
            ));
        }
        BrowserProxyMode proxyMode = parseStrictProxyMode(rawProxyMode);
        if (rawProxyMode != null && !rawProxyMode.isBlank() && proxyMode == null) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "不支持的代理模式：" + rawProxyMode
            ));
        }

        if (engineMode == BrowserEngineMode.SYSTEM_CHROME || engineMode == BrowserEngineMode.SYSTEM_EDGE) {
            var expectedSource = engineMode == BrowserEngineMode.SYSTEM_CHROME
                    ? BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME
                    : BrowserLauncherResolver.BrowserSource.SYSTEM_EDGE;
            boolean hasMatch = BrowserLauncherResolver.detectAvailableBrowsers(runtimeProperties).stream()
                    .anyMatch(browser -> browser.available() && browser.source() == expectedSource);
            if (!hasMatch) {
                return ResponseEntity.badRequest().body(Map.of(
                        "success", false,
                        "message", "当前电脑未检测到「" + engineMode.getLabel() + "」，建议选择「内置浏览器优先」或「本机 Chrome / Edge 优先」"
                ));
            }
        }

        try {
            configService.updateBrowserSettings(engineMode, rawCustomPath, proxyMode);
            Map<String, Object> payload = buildSettingsPayload();
            @SuppressWarnings("unchecked")
            Map<String, Object> runtime = (Map<String, Object>) payload.get("runtime");
            boolean restartRequired = runtime != null && Boolean.TRUE.equals(runtime.get("pendingApply"));
            payload.put("restartRequired", restartRequired);
            payload.put("message", restartRequired
                    ? "已保存设置。采集浏览器正在运行中，点击「安全重启采集浏览器」后立即切换生效（不会丢失账号与数据）。"
                    : "已保存设置，将在下次启动采集浏览器时自动生效。");
            return ResponseEntity.ok(payload);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("保存采集浏览器配置失败: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "保存浏览器配置失败")
            ));
        }
    }

    @PostMapping("/restart")
    public ResponseEntity<Map<String, Object>> restartBrowser(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "重启采集浏览器仅允许本机调用");
        try {
            PlaywrightManager.RestartBrowserResult result = playwrightManager.restartBrowserIfIdle();
            Map<String, Object> payload = buildSettingsPayload();
            payload.put("restarted", result.restarted());
            payload.put("wasRunning", result.wasRunning());
            payload.put("message", result.message());
            return ResponseEntity.ok(payload);
        } catch (IllegalStateException e) {
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", false);
            resp.put("busy", true);
            resp.put("message", e.getMessage());
            return ResponseEntity.status(HttpStatus.CONFLICT).body(resp);
        } catch (Exception e) {
            log.error("重启采集浏览器失败: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "重启采集浏览器失败")
            ));
        }
    }

    Map<String, Object> buildSettingsPayload() {
        BrowserSettingsSnapshot settings = configService.getBrowserSettingsSnapshot();
        BrowserEngineMode engineMode = settings.engineMode();
        String customPath = settings.customPath();
        BrowserProxyMode proxyMode = settings.proxyMode();
        String osFamily = BrowserLauncherResolver.detectOsFamily();

        String envExplicitRaw = runtimeProperties.getBrowser() != null
                ? runtimeProperties.getBrowser().getExecutable()
                : "";
        boolean envOverrideActive = false;
        String envOverridePath = "";
        if (envExplicitRaw != null && !envExplicitRaw.isBlank()) {
            try {
                Path p = Paths.get(envExplicitRaw.trim()).toAbsolutePath().normalize();
                if (Files.isRegularFile(p)) {
                    envOverrideActive = true;
                    envOverridePath = p.toString();
                }
            } catch (Exception ignored) {
            }
        }

        List<DetectedBrowser> detected = BrowserLauncherResolver.detectAvailableBrowsers(runtimeProperties);
        List<Map<String, Object>> detectedList = new ArrayList<>();
        for (DetectedBrowser item : detected) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("source", item.source().name());
            m.put("label", item.label());
            m.put("available", item.available());
            m.put("path", item.executablePath() != null ? item.executablePath().toString() : null);
            m.put("profileDirName", item.profileDirName());
            detectedList.add(m);
        }

        List<ResolvedBrowser> nextCandidates = BrowserLauncherResolver.resolveBrowserCandidates(
                runtimeProperties, engineMode, customPath
        );
        ResolvedBrowser preferredNext = nextCandidates.isEmpty() ? null : nextCandidates.get(0);

        PlaywrightManager.ActiveBrowserSession session = playwrightManager.getActiveBrowserSession();
        ResolvedBrowser active = session != null ? session.browser() : null;
        String busyReason = playwrightManager.getBrowserBusyReason();
        boolean pendingApply = session != null && !settings.equals(session.launchConfigSnapshot());

        Map<String, Object> runtime = new LinkedHashMap<>();
        runtime.put("running", session != null);
        runtime.put("activeSource", active != null ? active.source().name() : null);
        runtime.put("activeLabel", active != null ? active.source().getLabel() : null);
        runtime.put("activePath", active != null && active.executablePath() != null ? active.executablePath().toString() : null);
        runtime.put("activeVersion", session != null ? session.version() : null);
        runtime.put("activeProxyMode", session != null ? session.proxyMode().name() : null);
        runtime.put("activeProfileDirName", session != null ? session.profileDir().getFileName().toString() : null);
        runtime.put("fellBack", session != null && session.fellBack());
        runtime.put("preferredNextSource", preferredNext != null ? preferredNext.source().name() : null);
        runtime.put("preferredNextLabel", preferredNext != null ? preferredNext.source().getLabel() : null);
        runtime.put("preferredNextProfileDirName", preferredNext != null
                ? playwrightManager.previewBrowserProfileDirName(preferredNext) : null);
        runtime.put("pendingApply", pendingApply);
        runtime.put("busy", busyReason != null);
        runtime.put("busyReason", busyReason);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("engineMode", engineMode.name());
        out.put("engineModeLabel", engineMode.getLabel());
        out.put("customPath", customPath);
        out.put("proxyMode", proxyMode.name());
        out.put("proxyModeLabel", proxyMode.getLabel());
        out.put("osFamily", osFamily);
        out.put("runMode", runtimeProperties.getResolvedRunMode().name());
        out.put("customPathExample", customPathExampleForOs(osFamily));
        out.put("envOverrideActive", envOverrideActive);
        out.put("envOverridePath", envOverridePath);
        out.put("detectedBrowsers", detectedList);
        out.put("runtime", runtime);
        return out;
    }

    private static String customPathExampleForOs(String osFamily) {
        return switch (osFamily) {
            case "macos" -> "/Applications/Google Chrome.app 或 /Applications/Microsoft Edge.app";
            case "linux" -> "/usr/bin/google-chrome 或 /usr/bin/chromium";
            default -> "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe";
        };
    }

    private static BrowserEngineMode parseStrictEngineMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        for (BrowserEngineMode m : BrowserEngineMode.values()) {
            if (m.name().equalsIgnoreCase(raw.trim())) {
                return m;
            }
        }
        return null;
    }

    private static BrowserProxyMode parseStrictProxyMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        for (BrowserProxyMode m : BrowserProxyMode.values()) {
            if (m.name().equalsIgnoreCase(raw.trim())) {
                return m;
            }
        }
        return null;
    }
}
