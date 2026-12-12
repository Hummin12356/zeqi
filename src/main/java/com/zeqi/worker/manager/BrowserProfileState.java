package com.zeqi.worker.manager;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.worker.manager.BrowserLauncherResolver.ResolvedBrowser;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 内核资料目录的归属和各平台凭证的同步时间。 */
final class BrowserProfileState {
    private static final String OWNER_FILE = ".zeqi-engine-owner";
    private static final String SYNC_FILE = ".zeqi-cookie-sync-meta.json";
    private static final String BUNDLED_PROFILE = "browser-data-bundled";
    private static final Set<String> PROFILE_DIRS = Set.of(
            "browser-data", BUNDLED_PROFILE, "browser-data-chrome", "browser-data-edge",
            "browser-data-chromium", "browser-data-custom");
    private static final Pattern CUSTOM_PROFILE = Pattern.compile("browser-data-custom-[0-9a-f]{16}");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Long>> TIMESTAMPS = new TypeReference<>() {};

    private BrowserProfileState() {}

    static Path profileDirectory(ZeQiRuntimeProperties runtime, ResolvedBrowser browser, boolean claimLegacy)
            throws IOException {
        // 本机自用改造：Ego Lite 直接用它自己的默认资料目录。
        // 目的是"只保留一个浏览器身份"——择栖和你日常用的是同一个窗口、同一份登录态，
        // 不再另开一份 ZeQi 专属 profile（否则会出现两个 Ego Lite 窗口）。
        Path egoHome = resolveEgoLiteHome();
        if (egoHome != null && isEgoLite(browser)) {
            Files.createDirectories(egoHome);
            return egoHome;
        }

        Path legacy = runtime.resolveBrowserDataDir();
        String engine = browser.profileDirName();
        boolean bundled = "browser-data".equals(engine);
        if (!bundled && !Files.isDirectory(legacy)) {
            return runtime.resolveDataRoot().resolve(engine);
        }

        Path ownerFile = legacy.resolve(OWNER_FILE);
        if (Files.notExists(ownerFile)) {
            if (!claimLegacy) {
                return legacy;
            }
            Files.createDirectories(legacy);
            try {
                // 必须在尝试启动前登记，失败回退的另一个内核也不能使用已被打开过的目录。
                Files.writeString(ownerFile, engine, StandardOpenOption.CREATE_NEW);
            } catch (FileAlreadyExistsException ignored) {
                // 另一个启动已记录归属，下面按已记录值选目录。
            }
        }
        String owner = Files.readString(ownerFile).trim();
        if (engine.equals(owner)) {
            return legacy;
        }
        return runtime.resolveDataRoot().resolve(bundled ? BUNDLED_PROFILE : engine);
    }

    static List<String> existingProfileNames(Path dataRoot) throws IOException {
        if (Files.notExists(dataRoot)) {
            return List.of();
        }
        try (var directories = Files.list(dataRoot)) {
            return directories.filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .filter(name -> PROFILE_DIRS.contains(name) || CUSTOM_PROFILE.matcher(name).matches())
                    .toList();
        }
    }

    static Long syncTimestamp(Path profileDir, String platform) throws IOException {
        return readTimestamps(profileDir.resolve(SYNC_FILE)).get(platform);
    }

    static void recordSyncTimestamp(Path profileDir, String platform, long timestamp) throws IOException {
        Path target = profileDir.resolve(SYNC_FILE);
        Map<String, Long> timestamps = readTimestamps(target);
        if (timestamps.getOrDefault(platform, -1L) >= timestamp) {
            return;
        }
        timestamps.put(platform, timestamp);
        Path temp = Files.createTempFile(profileDir, ".zeqi-cookie-sync-", ".tmp");
        try {
            JSON.writeValue(temp.toFile(), timestamps);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static Map<String, Long> readTimestamps(Path file) throws IOException {
        if (Files.notExists(file)) {
            return new LinkedHashMap<>();
        }
        return JSON.readValue(file.toFile(), TIMESTAMPS);
    }

    /** 可执行文件名里带 ego 的，按 Ego Lite 处理。 */
    private static boolean isEgoLite(ResolvedBrowser browser) {
        try {
            Path executable = browser.executablePath();
            if (executable == null || executable.getFileName() == null) {
                return false;
            }
            return executable.getFileName().toString().toLowerCase(java.util.Locale.ROOT).contains("ego");
        } catch (Exception e) {
            return false;
        }
    }

    /** Ego Lite 自己的默认资料目录（macOS）。 */
    private static Path resolveEgoLiteHome() {
        String home = System.getProperty("user.home");
        if (home == null || home.isBlank()) {
            return null;
        }
        return Path.of(home, "Library", "Application Support", "Citro Labs", "ego lite");
    }
}
