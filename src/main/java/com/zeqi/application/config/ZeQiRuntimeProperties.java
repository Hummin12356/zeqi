package com.zeqi.application.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 择栖（ZeQi）统一运行时路径、运行模式与浏览器行为配置。
 * <p>
 * 同一套后端代码同时支撑三种形态：
 * <ul>
 *     <li>{@link RunMode#DEV}：本地开发运行（默认兼容现有 ./db、./browser-data、./data/boss/resume、./target/logs）</li>
 *     <li>{@link RunMode#DESKTOP}：Tauri 2 等桌面壳托管运行（所有用户数据收敛到 ZEQI_DATA_DIR，窗口由桌面壳负责）</li>
 *     <li>{@link RunMode#SERVER}：NAS / Docker 无头常驻服务（单卷挂载 ZEQI_DATA_DIR，不弹本地浏览器窗口）</li>
 * </ul>
 */
@Data
@Component
@ConfigurationProperties(prefix = "zeqi")
public class ZeQiRuntimeProperties {

    public enum RunMode {
        DEV,
        DESKTOP,
        SERVER;

        public static RunMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return DEV;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "desktop", "tauri" -> DESKTOP;
                case "server", "nas", "docker", "headless" -> SERVER;
                default -> DEV;
            };
        }
    }

    /** 运行模式：dev | desktop | server */
    private String runMode = "dev";

    /**
     * 统一用户数据根目录（对应环境变量 ZEQI_DATA_DIR）。
     * 留空时保持开发态默认目录布局，避免破坏现有本地数据。
     */
    private String dataDir = "";

    /**
     * 便携运行时根目录（对应环境变量 ZEQI_RUNTIME_DIR），
     * 约定子目录：jre/、node/、patchright-driver/、chrome/。
     */
    private String runtimeDir = "";

    private BrowserProperties browser = new BrowserProperties();

    private StaticServerProperties staticServer = new StaticServerProperties();

    private UpdateProperties update = new UpdateProperties();

    @Data
    public static class BrowserProperties {
        /** 显式指定的浏览器可执行文件路径（最高优先级） */
        private String executable = "";

        /** DEV 模式下主界面窗口是否优先以 Chrome/Edge --app= 独立无地址栏窗口打开 */
        private boolean uiAppWindow = true;

        /** DEV 模式下应用就绪后是否自动打开主界面（DESKTOP / SERVER 模式下强制跳过） */
        private boolean autoOpenUi = true;

        /** 是否在应用启动时即拉起抓岗自动化浏览器（默认 false，改为按需懒启动） */
        private boolean eagerInit = false;
    }

    @Data
    public static class StaticServerProperties {
        /** 是否额外监听 6866 端口提供静态页（默认 false，统一走 9527 单端口） */
        private boolean extraPortEnabled = false;
    }

    @Data
    public static class UpdateProperties {
        /** 是否启用内置版本检查与自更新接口 */
        private boolean enabled = true;

        /** 启动后是否延迟静默检查更新（默认 true，6 小时节流且失败不打扰） */
        private boolean autoCheck = true;

        /** 静默检查最小间隔（小时） */
        private int checkIntervalHours = 6;

        /** 更新清单固定入口（默认 GitHub Releases latest） */
        private String manifestUrl = "https://github.com/banbanzhige/zeqi/releases/latest/download/update-manifest.json";

        /** 更新清单 Ed25519 签名固定入口 */
        private String manifestSigUrl = "https://github.com/banbanzhige/zeqi/releases/latest/download/update-manifest.json.sig";

        /** 可选备用清单镜像前缀列表（用于国内加速回退） */
        private List<String> manifestMirrors = new ArrayList<>();

        /** 由桌面壳通过 ZEQI_SHELL_VERSION 注入的当前 ZeQi.exe 外壳版本 */
        private String shellVersion = "";

        /** 由支持停机交接的桌面壳注入。缺失时只提供检查和手动下载。 */
        private int updaterProtocol;
    }

    public RunMode getResolvedRunMode() {
        return RunMode.parse(runMode);
    }

    public boolean hasExplicitDataDir() {
        return dataDir != null && !dataDir.isBlank();
    }

    public Path resolveWorkDir() {
        return Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    public Path resolveDataRoot() {
        if (hasExplicitDataDir()) {
            return Paths.get(dataDir.trim()).toAbsolutePath().normalize();
        }
        return resolveWorkDir();
    }

    /** 首次安装的默认 Chromium 资料目录，也是旧版所有内核共用的资料目录。 */
    public Path resolveBrowserDataDir() {
        return resolveDataRoot().resolve("browser-data").toAbsolutePath().normalize();
    }

    /** 内核默认目录。运行中的目录还取决于旧资料目录的内核归属。 */
    public Path resolveBrowserDataDir(com.zeqi.worker.manager.BrowserLauncherResolver.BrowserSource source) {
        String dirName = source != null
                ? source.getProfileDirName()
                : com.zeqi.worker.manager.BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME.getProfileDirName();
        return resolveDataRoot().resolve(dirName).toAbsolutePath().normalize();
    }

    /** DEV 模式 --app= 主界面独立窗口的专用轻量 profile（与抓岗 browser-data 严格隔离，避免锁冲突） */
    public Path resolveUiBrowserProfileDir() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("ui-profile").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("browser-ui-data").toAbsolutePath().normalize();
    }

    /** Boss 上传图片简历存储目录 */
    public Path resolveBossResumeDir() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("boss").resolve("resume").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("data").resolve("boss").resolve("resume").toAbsolutePath().normalize();
    }

    /** 用户上传简历母版存储根目录（与 Boss 图片简历目录同级隔离，不进 JAR） */
    public Path resolveResumeDir() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("resumes").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("data").resolve("resumes").toAbsolutePath().normalize();
    }

    /** 一手情报粘贴/上传截图本地存储目录 */
    public Path resolveIntelImageDir() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("intel-images").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("data").resolve("intel-images").toAbsolutePath().normalize();
    }

    /** SQLite 数据库文件路径 */
    public Path resolveDbFile() {
        return resolveDataRoot().resolve("db").resolve("zeqi.db").toAbsolutePath().normalize();
    }

    /** 日志文件路径 */
    public Path resolveLogFile() {
        if (hasExplicitDataDir()) {
            return resolveDataRoot().resolve("logs").resolve("zeqi.log").toAbsolutePath().normalize();
        }
        return resolveWorkDir().resolve("target").resolve("logs").resolve("zeqi.log").toAbsolutePath().normalize();
    }

    /** 桌面壳启动日志路径（仅 Tauri 桌面壳存在，开发态/脚本/Docker 下按存在性可选读取） */
    public Path resolveLauncherLogFile() {
        Path logParent = resolveLogFile().getParent();
        if (logParent != null) {
            return logParent.resolve("launcher.log").toAbsolutePath().normalize();
        }
        return resolveDataRoot().resolve("logs").resolve("launcher.log").toAbsolutePath().normalize();
    }

    /**
     * 按优先级返回便携运行时根目录候选列表：
     * 1. 显式配置的 zeqi.runtime-dir / ZEQI_RUNTIME_DIR
     * 2. 工作目录下的 ./runtime
     * 3. 工作目录父目录下的 ../runtime（适配 ZeQi/app/zeqi.jar 布局）
     */
    public List<Path> resolveRuntimeDirCandidates() {
        Set<Path> candidates = new LinkedHashSet<>();
        if (runtimeDir != null && !runtimeDir.isBlank()) {
            candidates.add(Paths.get(runtimeDir.trim()).toAbsolutePath().normalize());
        }
        Path workDir = resolveWorkDir();
        candidates.add(workDir.resolve("runtime").normalize());
        Path parent = workDir.getParent();
        if (parent != null) {
            candidates.add(parent.resolve("runtime").normalize());
        }
        return new ArrayList<>(candidates);
    }
}
