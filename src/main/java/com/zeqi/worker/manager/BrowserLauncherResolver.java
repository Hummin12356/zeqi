package com.zeqi.worker.manager;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 跨平台浏览器与 Patchright 运行时解析器。
 * <p>
 * 浏览器优先级链（抓岗自动化与独立 --app= 桌面窗共用）：
 * <ol>
 *     <li>显式指定：{@code zeqi.browser.executable} / {@code ZEQI_BROWSER_EXECUTABLE}</li>
 *     <li>内置便携 Chrome：{@code <runtime>/chrome/chrome.exe}（以及常见绿色解压布局）</li>
 *     <li>宿主机已安装的正式版 Google Chrome</li>
 *     <li>兜底系统浏览器：Windows/macOS Microsoft Edge 或 Linux Chromium</li>
 * </ol>
 */
@Slf4j
public final class BrowserLauncherResolver {

    public enum BrowserSource {
        EXPLICIT("环境变量指定浏览器", "browser-data-custom"),
        BUNDLED_CHROME("内置开源 Chromium", "browser-data"),
        SYSTEM_CHROME("本机 Google Chrome", "browser-data-chrome"),
        SYSTEM_EDGE("系统 Microsoft Edge", "browser-data-edge"),
        SYSTEM_CHROMIUM("系统 Chromium", "browser-data-chromium"),
        CUSTOM("自定义路径浏览器", "browser-data-custom");

        private final String label;
        private final String profileDirName;

        BrowserSource(String label, String profileDirName) {
            this.label = label;
            this.profileDirName = profileDirName;
        }

        public String getLabel() {
            return label;
        }

        public String getProfileDirName() {
            return profileDirName;
        }
    }

    public enum BrowserEngineMode {
        BUNDLED_FIRST("内置浏览器优先（默认）", false),
        SYSTEM_FIRST("本机 Chrome / Edge 优先（兼容兜底）", false),
        SYSTEM_CHROME("仅使用本机 Google Chrome", true),
        SYSTEM_EDGE("仅使用系统 Microsoft Edge", true),
        CUSTOM("使用自定义浏览器路径", true);

        private final String label;
        private final boolean lockedMode;

        BrowserEngineMode(String label, boolean lockedMode) {
            this.label = label;
            this.lockedMode = lockedMode;
        }

        public String getLabel() {
            return label;
        }

        public boolean isLockedMode() {
            return lockedMode;
        }

        public static BrowserEngineMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return BUNDLED_FIRST;
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            for (BrowserEngineMode mode : values()) {
                if (mode.name().equals(normalized)) {
                    return mode;
                }
            }
            return BUNDLED_FIRST;
        }
    }

    public enum BrowserProxyMode {
        DIRECT("直连（默认）"),
        SYSTEM("跟随系统代理");

        private final String label;

        BrowserProxyMode(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }

        public static BrowserProxyMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return DIRECT;
            }
            String normalized = raw.trim().toUpperCase(Locale.ROOT);
            for (BrowserProxyMode mode : values()) {
                if (mode.name().equals(normalized)) {
                    return mode;
                }
            }
            return DIRECT;
        }
    }

    public record ResolvedBrowser(BrowserSource source, Path executablePath) {
        public String describe() {
            return source.getLabel() + " (" + executablePath + ")";
        }

        public String profileDirName() {
            if (source != BrowserSource.CUSTOM && source != BrowserSource.EXPLICIT) {
                return source.getProfileDirName();
            }
            Path canonical = executablePath.toAbsolutePath().normalize();
            try {
                canonical = executablePath.toRealPath();
            } catch (IOException ignored) {
                // 路径消失时仍可稳定生成目录名，启动前另行校验。
            }
            String identity = canonical.toString();
            if ("windows".equals(detectOsFamily())) {
                identity = identity.toLowerCase(Locale.ROOT);
            }
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
                return "browser-data-custom-" + HexFormat.of().formatHex(digest, 0, 8);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("无法识别浏览器资料目录", e);
            }
        }
    }

    public record DetectedBrowser(
            BrowserSource source,
            String label,
            boolean available,
            Path executablePath,
            String profileDirName
    ) {
    }

    private static final Set<String> ALLOWED_WINDOWS_EXECUTABLES = Set.of(
            "chrome.exe",
            "msedge.exe",
            "chromium.exe",
            "ungoogled-chromium.exe",
            "brave.exe",
            "vivaldi.exe",
            "chrome-beta.exe",
            "msedge-beta.exe"
    );

    private static final Set<String> ALLOWED_MAC_EXECUTABLES = Set.of(
            "google chrome",
            "google chrome beta",
            "google chrome canary",
            "microsoft edge",
            "microsoft edge beta",
            "chromium",
            "brave browser",
            "vivaldi",
            // 本机自用扩展：Ego Lite 是 Chromium 内核壳，需要配合 CDP 接管方式启动
            "ego lite"
    );

    private static final Set<String> ALLOWED_LINUX_EXECUTABLES = Set.of(
            "chrome",
            "google-chrome",
            "google-chrome-stable",
            "google-chrome-beta",
            "microsoft-edge",
            "microsoft-edge-stable",
            "microsoft-edge-beta",
            "chromium",
            "chromium-browser",
            "ungoogled-chromium",
            "brave",
            "brave-browser",
            "vivaldi",
            "vivaldi-stable"
    );

    private BrowserLauncherResolver() {
    }

    public static String detectOsFamily() {
        return detectOsFamily(System.getProperty("os.name", ""));
    }

    public static String detectOsFamily(String osName) {
        String lower = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (lower.contains("win")) {
            return "windows";
        }
        if (lower.contains("mac")) {
            return "macos";
        }
        return "linux";
    }

    public static Optional<ResolvedBrowser> resolveBrowser(ZeQiRuntimeProperties props) {
        return resolveBrowser(
                props,
                System.getProperty("os.name", ""),
                System.getenv()
        );
    }

    static Optional<ResolvedBrowser> resolveBrowser(
            ZeQiRuntimeProperties props,
            String osName,
            Map<String, String> env
    ) {
        return resolveBrowserCandidates(props, BrowserEngineMode.BUNDLED_FIRST, null, osName, env)
                .stream()
                .findFirst();
    }

    public static List<ResolvedBrowser> resolveBrowserCandidates(
            ZeQiRuntimeProperties props,
            BrowserEngineMode mode,
            String customPath
    ) {
        return resolveBrowserCandidates(
                props,
                mode,
                customPath,
                System.getProperty("os.name", ""),
                System.getenv()
        );
    }

    static List<ResolvedBrowser> resolveBrowserCandidates(
            ZeQiRuntimeProperties props,
            BrowserEngineMode mode,
            String customPath,
            String osName,
            Map<String, String> env
    ) {
        ZeQiRuntimeProperties effective = props != null ? props : new ZeQiRuntimeProperties();
        BrowserEngineMode effectiveMode = mode != null ? mode : BrowserEngineMode.BUNDLED_FIRST;
        String osFamily = detectOsFamily(osName);
        boolean isWindows = "windows".equals(osFamily);
        boolean isMac = "macos".equals(osFamily);

        List<ResolvedBrowser> result = new ArrayList<>();
        Set<Path> seenPaths = new LinkedHashSet<>();

        // 1. 环境变量显式配置始终保持最高优先级（兼容 Docker / 脚本 / 进阶覆盖）
        String explicit = effective.getBrowser() != null ? effective.getBrowser().getExecutable() : null;
        if (explicit != null && !explicit.isBlank()) {
            try {
                Path explicitPath = Paths.get(explicit.trim()).toAbsolutePath().normalize();
                if (explicitPath.toFile().isFile()) {
                    addCandidate(result, seenPaths, BrowserSource.EXPLICIT, explicitPath);
                } else {
                    log.warn("显式配置的浏览器可执行文件不存在，将自动尝试下一优先级: {}", explicitPath);
                }
            } catch (Exception e) {
                log.warn("显式配置的浏览器路径格式无效，将自动尝试下一优先级: {}", e.getMessage());
            }
        }

        switch (effectiveMode) {
            case BUNDLED_FIRST -> {
                findFirstBundledChrome(effective, isWindows, isMac)
                        .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.BUNDLED_CHROME, p));
                findFirstSystemChrome(isWindows, isMac, env)
                        .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.SYSTEM_CHROME, p));
                findFirstSystemEdge(isWindows, isMac, env)
                        .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.SYSTEM_EDGE, p));
                findFirstSystemChromium(isWindows, isMac, env)
                        .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.SYSTEM_CHROMIUM, p));
            }
            case SYSTEM_FIRST -> {
                findFirstSystemChrome(isWindows, isMac, env)
                        .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.SYSTEM_CHROME, p));
                findFirstSystemEdge(isWindows, isMac, env)
                        .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.SYSTEM_EDGE, p));
                findFirstBundledChrome(effective, isWindows, isMac)
                        .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.BUNDLED_CHROME, p));
                findFirstSystemChromium(isWindows, isMac, env)
                        .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.SYSTEM_CHROMIUM, p));
            }
            case SYSTEM_CHROME -> findFirstSystemChrome(isWindows, isMac, env)
                    .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.SYSTEM_CHROME, p));
            case SYSTEM_EDGE -> findFirstSystemEdge(isWindows, isMac, env)
                    .ifPresent(p -> addCandidate(result, seenPaths, BrowserSource.SYSTEM_EDGE, p));
            case CUSTOM -> {
                if (customPath != null && !customPath.isBlank()) {
                    try {
                        Path validated = validateCustomBrowserPath(customPath, osName);
                        addCandidate(result, seenPaths, BrowserSource.CUSTOM, validated);
                    } catch (IllegalArgumentException e) {
                        log.warn("自定义浏览器路径校验未通过: {}", e.getMessage());
                    }
                }
            }
        }
        return result;
    }

    public static List<DetectedBrowser> detectAvailableBrowsers(ZeQiRuntimeProperties props) {
        return detectAvailableBrowsers(props, System.getProperty("os.name", ""), System.getenv());
    }

    static List<DetectedBrowser> detectAvailableBrowsers(
            ZeQiRuntimeProperties props,
            String osName,
            Map<String, String> env
    ) {
        ZeQiRuntimeProperties effective = props != null ? props : new ZeQiRuntimeProperties();
        String osFamily = detectOsFamily(osName);
        boolean isWindows = "windows".equals(osFamily);
        boolean isMac = "macos".equals(osFamily);

        List<DetectedBrowser> out = new ArrayList<>();
        Optional<Path> bundled = findFirstBundledChrome(effective, isWindows, isMac);
        out.add(toDetected(BrowserSource.BUNDLED_CHROME, bundled.orElse(null)));

        Optional<Path> chrome = findFirstSystemChrome(isWindows, isMac, env);
        out.add(toDetected(BrowserSource.SYSTEM_CHROME, chrome.orElse(null)));

        Optional<Path> edge = findFirstSystemEdge(isWindows, isMac, env);
        out.add(toDetected(BrowserSource.SYSTEM_EDGE, edge.orElse(null)));

        Optional<Path> chromium = findFirstSystemChromium(isWindows, isMac, env);
        if (!isWindows || chromium.isPresent()) {
            out.add(toDetected(BrowserSource.SYSTEM_CHROMIUM, chromium.orElse(null)));
        }
        return out;
    }

    /**
     * 校验用户手动填写的自定义浏览器可执行文件路径，防止任意可执行文件注入；
     * 跨平台支持 Windows (.exe)、macOS (.app 应用包或 Contents/MacOS 可执行文件) 与 Linux 二进制。
     */
    public static Path validateCustomBrowserPath(String rawPath) {
        return validateCustomBrowserPath(rawPath, System.getProperty("os.name", ""));
    }

    static Path validateCustomBrowserPath(String rawPath, String osName) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("请输入自定义浏览器的完整可执行文件路径");
        }
        String trimmed = rawPath.trim();
        if (trimmed.length() >= 2 && ((trimmed.startsWith("\"") && trimmed.endsWith("\""))
                || (trimmed.startsWith("'") && trimmed.endsWith("'")))) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty() || trimmed.indexOf('\0') >= 0 || trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("自定义浏览器路径包含非法字符");
        }
        String osFamily = detectOsFamily(osName);
        Path path;
        try {
            path = Paths.get(trimmed).toRealPath();
            if ("macos".equals(osFamily) && Files.isDirectory(path)
                    && path.getFileName() != null
                    && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".app")) {
                path = resolveMacAppBundleExecutable(path).toRealPath();
            }
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("自定义浏览器路径格式无效", e);
        } catch (IOException | SecurityException e) {
            throw new IllegalArgumentException("无法读取自定义浏览器文件，请检查路径和权限", e);
        }

        // Windows 的 NIO 文件类型检查会排除带 WOF 等存储重解析属性的普通文件。
        if (!path.toFile().isFile()) {
            throw new IllegalArgumentException("请选择真实的浏览器可执行文件");
        }
        if (!"windows".equals(osFamily) && !Files.isExecutable(path)) {
            throw new IllegalArgumentException("自定义浏览器文件没有执行权限");
        }

        Path fileName = path.getFileName();
        String lowerName = fileName == null ? "" : fileName.toString().toLowerCase(Locale.ROOT);
        Set<String> allowlist = switch (osFamily) {
            case "windows" -> ALLOWED_WINDOWS_EXECUTABLES;
            case "macos" -> ALLOWED_MAC_EXECUTABLES;
            default -> ALLOWED_LINUX_EXECUTABLES;
        };
        if (!allowlist.contains(lowerName)) {
            throw new IllegalArgumentException("仅允许选择 Chromium 系浏览器可执行文件（如 Chrome、Edge、Chromium、Brave 等）");
        }
        return path;
    }

    private static Path resolveMacAppBundleExecutable(Path appBundleDir) {
        Path macOsDir = appBundleDir.resolve("Contents").resolve("MacOS");
        if (!Files.isDirectory(macOsDir)) {
            throw new IllegalArgumentException("所选 .app 应用包缺少 Contents/MacOS 可执行目录");
        }
        List<String> knownMacBinaries = List.of(
                "Google Chrome",
                "Google Chrome Beta",
                "Google Chrome Canary",
                "Microsoft Edge",
                "Microsoft Edge Beta",
                "Chromium",
                "Brave Browser",
                "Vivaldi",
                "ego lite"
        );
        for (String candidate : knownMacBinaries) {
            Path bin = macOsDir.resolve(candidate);
            if (Files.isRegularFile(bin)) {
                return bin.toAbsolutePath().normalize();
            }
        }
        throw new IllegalArgumentException("未能从该 .app 应用包中识别出受支持的 Chromium 系浏览器可执行文件");
    }

    private static void addCandidate(
            List<ResolvedBrowser> target,
            Set<Path> seenPaths,
            BrowserSource source,
            Path path
    ) {
        Path normalized = path.toAbsolutePath().normalize();
        if (seenPaths.add(normalized)) {
            target.add(new ResolvedBrowser(source, normalized));
        }
    }

    private static DetectedBrowser toDetected(BrowserSource source, Path path) {
        return new DetectedBrowser(
                source,
                source.getLabel(),
                path != null,
                path,
                source.getProfileDirName()
        );
    }

    private static Optional<Path> findFirstBundledChrome(
            ZeQiRuntimeProperties effective,
            boolean isWindows,
            boolean isMac
    ) {
        for (Path runtimeDir : effective.resolveRuntimeDirCandidates()) {
            for (Path candidate : bundledChromeCandidates(runtimeDir, isWindows, isMac)) {
                if (Files.isRegularFile(candidate)) {
                    return Optional.of(candidate.toAbsolutePath().normalize());
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<Path> findFirstSystemChrome(boolean isWindows, boolean isMac, Map<String, String> env) {
        for (Path candidate : systemChromeCandidates(isWindows, isMac, env)) {
            if (Files.isRegularFile(candidate)) {
                return Optional.of(candidate.toAbsolutePath().normalize());
            }
        }
        return Optional.empty();
    }

    private static Optional<Path> findFirstSystemEdge(boolean isWindows, boolean isMac, Map<String, String> env) {
        for (Path candidate : systemEdgeCandidates(isWindows, isMac, env)) {
            if (Files.isRegularFile(candidate)) {
                return Optional.of(candidate.toAbsolutePath().normalize());
            }
        }
        return Optional.empty();
    }

    private static Optional<Path> findFirstSystemChromium(boolean isWindows, boolean isMac, Map<String, String> env) {
        for (Path candidate : systemChromiumCandidates(isWindows, isMac, env)) {
            if (Files.isRegularFile(candidate)) {
                return Optional.of(candidate.toAbsolutePath().normalize());
            }
        }
        return Optional.empty();
    }

    /**
     * 解析 Patchright driver 目录（要求目录内存在 package/cli.js）。
     * 优先检查便携 runtime/patchright-driver，再兼容 Gradle 开发态 build/patchright-driver。
     */
    public static Optional<Path> resolvePatchrightDriver(ZeQiRuntimeProperties props) {
        ZeQiRuntimeProperties effective = props != null ? props : new ZeQiRuntimeProperties();
        Set<Path> candidates = new LinkedHashSet<>();

        for (Path runtimeDir : effective.resolveRuntimeDirCandidates()) {
            candidates.add(runtimeDir.resolve("patchright-driver"));
        }

        Path workDir = effective.resolveWorkDir();
        candidates.add(workDir.resolve("build").resolve("patchright-driver"));
        candidates.add(workDir.resolve("patchright-driver"));
        Path parent = workDir.getParent();
        if (parent != null) {
            candidates.add(parent.resolve("build").resolve("patchright-driver"));
        }

        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve("package").resolve("cli.js"))) {
                return Optional.of(candidate.toAbsolutePath().normalize());
            }
        }
        return Optional.empty();
    }

    /**
     * 解析 Node.js 可执行文件：优先使用便携 runtime/node/，再回退宿主 PATH。
     */
    public static Optional<Path> resolveNodeExecutable(ZeQiRuntimeProperties props) {
        return resolveNodeExecutable(props, System.getProperty("os.name", ""), System.getenv());
    }

    static Optional<Path> resolveNodeExecutable(
            ZeQiRuntimeProperties props,
            String osName,
            Map<String, String> env
    ) {
        ZeQiRuntimeProperties effective = props != null ? props : new ZeQiRuntimeProperties();
        boolean isWindows = osName != null && osName.toLowerCase(Locale.ROOT).contains("win");
        String exeName = isWindows ? "node.exe" : "node";

        // 1. 环境变量显式指定（Windows 环境变量键大小写不敏感）
        String explicitNode = getEnvIgnoreCase(env, "PLAYWRIGHT_NODEJS_PATH");
        if (explicitNode != null && !explicitNode.isBlank()) {
            Path p = Paths.get(explicitNode.trim()).toAbsolutePath().normalize();
            if (Files.isRegularFile(p)) {
                return Optional.of(p);
            }
        }

        // 2. 内置便携 runtime/node
        for (Path runtimeDir : effective.resolveRuntimeDirCandidates()) {
            List<Path> bundledCandidates = isWindows
                    ? List.of(
                            runtimeDir.resolve("node").resolve("node.exe"),
                            runtimeDir.resolve("node.exe"))
                    : List.of(
                            runtimeDir.resolve("node").resolve("bin").resolve("node"),
                            runtimeDir.resolve("node").resolve("node"));
            for (Path candidate : bundledCandidates) {
                if (Files.isRegularFile(candidate)) {
                    return Optional.of(candidate.toAbsolutePath().normalize());
                }
            }
        }

        // 3. 宿主机 PATH（Windows 上 System.getenv() 键名常为 "Path" 而非 "PATH"）
        String pathEnv = getEnvIgnoreCase(env, "PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String entry : pathEnv.split(File.pathSeparator)) {
                if (entry == null || entry.isBlank()) {
                    continue;
                }
                try {
                    Path candidate = Paths.get(entry.trim()).resolve(exeName);
                    if (Files.isRegularFile(candidate)) {
                        return Optional.of(candidate.toAbsolutePath().normalize());
                    }
                } catch (Exception ignored) {
                    // PATH 中可能包含非法字符，忽略该条目
                }
            }
        }
        return Optional.empty();
    }

    private static List<Path> bundledChromeCandidates(Path runtimeDir, boolean isWindows, boolean isMac) {
        if (isWindows) {
            return List.of(
                    runtimeDir.resolve("chrome").resolve("chrome.exe"),
                    runtimeDir.resolve("chrome").resolve("Application").resolve("chrome.exe"),
                    runtimeDir.resolve("chrome").resolve("App").resolve("Chrome-bin").resolve("chrome.exe")
            );
        }
        if (isMac) {
            return List.of(
                    runtimeDir.resolve("chrome").resolve("Google Chrome.app")
                            .resolve("Contents").resolve("MacOS").resolve("Google Chrome"),
                    runtimeDir.resolve("chrome").resolve("chrome")
            );
        }
        return List.of(
                runtimeDir.resolve("chrome").resolve("chrome"),
                runtimeDir.resolve("chrome").resolve("google-chrome")
        );
    }

    private static List<Path> systemChromeCandidates(boolean isWindows, boolean isMac, Map<String, String> env) {
        Set<Path> list = new LinkedHashSet<>();
        if (isWindows) {
            addIfBasePresent(list, env, "ProgramFiles", "Google", "Chrome", "Application", "chrome.exe");
            addIfBasePresent(list, env, "ProgramFiles(x86)", "Google", "Chrome", "Application", "chrome.exe");
            addIfBasePresent(list, env, "LOCALAPPDATA", "Google", "Chrome", "Application", "chrome.exe");
            // 若调用方传入精简环境变量未含 ProgramFiles，仍保留标准默认安装盘符兜底
            if (env == null || env.isEmpty()) {
                list.add(Paths.get("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"));
                list.add(Paths.get("C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe"));
            }
        } else if (isMac) {
            list.add(Paths.get("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"));
            addIfBasePresent(list, env, "HOME", "Applications", "Google Chrome.app", "Contents", "MacOS", "Google Chrome");
        } else {
            list.add(Paths.get("/usr/bin/google-chrome"));
            list.add(Paths.get("/usr/bin/google-chrome-stable"));
            list.add(Paths.get("/opt/google/chrome/chrome"));
        }
        return new ArrayList<>(list);
    }

    private static List<Path> systemEdgeCandidates(boolean isWindows, boolean isMac, Map<String, String> env) {
        Set<Path> list = new LinkedHashSet<>();
        if (isWindows) {
            addIfBasePresent(list, env, "ProgramFiles(x86)", "Microsoft", "Edge", "Application", "msedge.exe");
            addIfBasePresent(list, env, "ProgramFiles", "Microsoft", "Edge", "Application", "msedge.exe");
            addIfBasePresent(list, env, "LOCALAPPDATA", "Microsoft", "Edge", "Application", "msedge.exe");
            if (env == null || env.isEmpty()) {
                list.add(Paths.get("C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe"));
                list.add(Paths.get("C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe"));
            }
        } else if (isMac) {
            list.add(Paths.get("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"));
            addIfBasePresent(list, env, "HOME", "Applications", "Microsoft Edge.app", "Contents", "MacOS", "Microsoft Edge");
        } else {
            list.add(Paths.get("/usr/bin/microsoft-edge"));
            list.add(Paths.get("/usr/bin/microsoft-edge-stable"));
        }
        return new ArrayList<>(list);
    }

    private static List<Path> systemChromiumCandidates(boolean isWindows, boolean isMac, Map<String, String> env) {
        Set<Path> list = new LinkedHashSet<>();
        if (isMac) {
            list.add(Paths.get("/Applications/Chromium.app/Contents/MacOS/Chromium"));
            addIfBasePresent(list, env, "HOME", "Applications", "Chromium.app", "Contents", "MacOS", "Chromium");
        } else if (!isWindows) {
            list.add(Paths.get("/usr/bin/chromium"));
            list.add(Paths.get("/usr/bin/chromium-browser"));
            list.add(Paths.get("/snap/bin/chromium"));
        }
        return new ArrayList<>(list);
    }

    private static void addIfBasePresent(Set<Path> target, Map<String, String> env, String envKey, String... subPaths) {
        String base = getEnvIgnoreCase(env, envKey);
        if (base == null || base.isBlank()) {
            return;
        }
        Path p = Paths.get(base.trim());
        for (String sub : subPaths) {
            p = p.resolve(sub);
        }
        target.add(p.normalize());
    }

    /**
     * Windows 上 {@link System#getenv()} 返回的 Map 按精确大小写匹配键（如 "ProgramFiles"、"Path"），
     * 这里统一按大小写不敏感查找，避免因 "PROGRAMFILES" vs "ProgramFiles" 漏查。
     */
    static String getEnvIgnoreCase(Map<String, String> env, String targetKey) {
        if (env == null || targetKey == null) {
            return null;
        }
        String direct = env.get(targetKey);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(targetKey)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
