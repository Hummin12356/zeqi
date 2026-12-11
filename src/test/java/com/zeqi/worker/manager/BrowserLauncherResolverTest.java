package com.zeqi.worker.manager;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.CookieEntity;
import com.zeqi.application.service.CookieService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BrowserLauncherResolverTest {

    @TempDir
    Path tempDir;

    @Test
    void browserPriorityPrefersExplicitOverBundledOverSystemChromeOverEdge() throws Exception {
        Path runtimeDir = tempDir.resolve("runtime");
        Path explicitExe = createFakeFile(tempDir.resolve("custom").resolve("my-chrome.exe"));
        Path bundledExe = createFakeFile(runtimeDir.resolve("chrome").resolve("chrome.exe"));
        Path programFiles = tempDir.resolve("ProgramFiles");
        Path programFilesX86 = tempDir.resolve("ProgramFilesX86");
        Path systemChrome = createFakeFile(programFiles.resolve("Google/Chrome/Application/chrome.exe"));
        Path systemEdge = createFakeFile(programFilesX86.resolve("Microsoft/Edge/Application/msedge.exe"));

        Map<String, String> env = Map.of(
                // 刻意使用 Windows System.getenv() 真实混合大小写键名，验证大小写不敏感匹配
                "ProgramFiles", programFiles.toString(),
                "ProgramFiles(x86)", programFilesX86.toString()
        );

        // 1. 显式配置优先级最高
        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setRuntimeDir(runtimeDir.toString());
        props.getBrowser().setExecutable(explicitExe.toString());

        Optional<BrowserLauncherResolver.ResolvedBrowser> r1 = BrowserLauncherResolver.resolveBrowser(props, "Windows 11", env);
        assertTrue(r1.isPresent());
        assertEquals(BrowserLauncherResolver.BrowserSource.EXPLICIT, r1.get().source());
        assertEquals(explicitExe.normalize(), r1.get().executablePath());

        // 2. 显式路径不存在时自动回退到内置便携 Chrome
        props.getBrowser().setExecutable(tempDir.resolve("missing.exe").toString());
        Optional<BrowserLauncherResolver.ResolvedBrowser> r2 = BrowserLauncherResolver.resolveBrowser(props, "Windows 11", env);
        assertTrue(r2.isPresent());
        assertEquals(BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, r2.get().source());
        assertEquals(bundledExe.normalize(), r2.get().executablePath());

        // 3. 删除内置便携 Chrome 后回退到宿主机 Chrome
        Files.delete(bundledExe);
        props.getBrowser().setExecutable("");
        Optional<BrowserLauncherResolver.ResolvedBrowser> r3 = BrowserLauncherResolver.resolveBrowser(props, "Windows 11", env);
        assertTrue(r3.isPresent());
        assertEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME, r3.get().source());
        assertEquals(systemChrome.normalize(), r3.get().executablePath());

        // 4. 删除宿主机 Chrome 后兜底系统 Edge
        Files.delete(systemChrome);
        Optional<BrowserLauncherResolver.ResolvedBrowser> r4 = BrowserLauncherResolver.resolveBrowser(props, "Windows 11", env);
        assertTrue(r4.isPresent());
        assertEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_EDGE, r4.get().source());
        assertEquals(systemEdge.normalize(), r4.get().executablePath());

        // 5. 全部缺失时返回 empty，不抛异常
        Files.delete(systemEdge);
        Optional<BrowserLauncherResolver.ResolvedBrowser> r5 = BrowserLauncherResolver.resolveBrowser(props, "Windows 11", env);
        assertTrue(r5.isEmpty());
    }

    @Test
    void supportsPortableAppsChromeBinLayoutAndLinuxBundledChrome() throws Exception {
        Path runtimeWin = tempDir.resolve("runtime-win");
        Path portableAppsChrome = createFakeFile(runtimeWin.resolve("chrome/App/Chrome-bin/chrome.exe"));
        ZeQiRuntimeProperties winProps = new ZeQiRuntimeProperties();
        winProps.setRuntimeDir(runtimeWin.toString());

        Optional<BrowserLauncherResolver.ResolvedBrowser> winResolved =
                BrowserLauncherResolver.resolveBrowser(winProps, "Windows 10", Map.of());
        assertTrue(winResolved.isPresent());
        assertEquals(BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, winResolved.get().source());
        assertEquals(portableAppsChrome.normalize(), winResolved.get().executablePath());

        Path runtimeLinux = tempDir.resolve("runtime-linux");
        Path linuxChrome = createFakeFile(runtimeLinux.resolve("chrome/chrome"));
        ZeQiRuntimeProperties linuxProps = new ZeQiRuntimeProperties();
        linuxProps.setRuntimeDir(runtimeLinux.toString());

        Optional<BrowserLauncherResolver.ResolvedBrowser> linuxResolved =
                BrowserLauncherResolver.resolveBrowser(linuxProps, "Linux", Map.of());
        assertTrue(linuxResolved.isPresent());
        assertEquals(BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, linuxResolved.get().source());
        assertEquals(linuxChrome.normalize(), linuxResolved.get().executablePath());
    }

    @Test
    void resolvesBundledPatchrightDriverAndNodeBeforeHostPath() throws Exception {
        Path runtimeDir = tempDir.resolve("runtime");
        Path driverCli = createFakeFile(runtimeDir.resolve("patchright-driver/package/cli.js"));
        Path bundledNode = createFakeFile(runtimeDir.resolve("node/node.exe"));
        Path pathDir = tempDir.resolve("host-bin");
        Path hostNode = createFakeFile(pathDir.resolve("node.exe"));

        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setRuntimeDir(runtimeDir.toString());

        Optional<Path> driver = BrowserLauncherResolver.resolvePatchrightDriver(props);
        assertTrue(driver.isPresent());
        assertEquals(driverCli.getParent().getParent().normalize(), driver.get());

        // 优先使用 runtime/node/node.exe，不受宿主 PATH 干扰（刻意使用 Windows 常见 "Path" 混合大小写键名）
        Optional<Path> node = BrowserLauncherResolver.resolveNodeExecutable(
                props, "Windows 11", Map.of("Path", pathDir.toString())
        );
        assertTrue(node.isPresent());
        assertEquals(bundledNode.normalize(), node.get());

        // 若无内置 node，则回退宿主 PATH
        Files.delete(bundledNode);
        Optional<Path> fallbackNode = BrowserLauncherResolver.resolveNodeExecutable(
                props, "Windows 11", Map.of("Path", pathDir.toString())
        );
        assertTrue(fallbackNode.isPresent());
        assertEquals(hostNode.normalize(), fallbackNode.get());
    }

    @Test
    void playwrightManagerLazyStandbyStateIsCleanAndSafeWithoutBrowser() throws Exception {
        ZeQiRuntimeProperties isolated = new ZeQiRuntimeProperties();
        isolated.setDataDir(tempDir.resolve("fresh-user").toString());
        PlaywrightManager pm = new PlaywrightManager();
        var runtimeField = PlaywrightManager.class.getDeclaredField("runtimeProperties");
        runtimeField.setAccessible(true);
        runtimeField.set(pm, isolated);
        var cookies = mock(CookieService.class);
        var cookieField = PlaywrightManager.class.getDeclaredField("cookieService");
        cookieField.setAccessible(true);
        cookieField.set(pm, cookies);

        try {
            assertFalse(pm.isInitialized());
            assertFalse(pm.isPlatformReady("boss"));
            assertFalse(pm.isLoggedIn("boss"));
            assertFalse(pm.hasSavedSession("boss"), "全新用户无 Cookie 且无 browser-data 时应为未存凭证");
            assertTrue(pm.isLoginChecked("boss"), "懒启动待命状态下不应让前端永久卡在“检测中”转圈");
            assertTrue(pm.getActivePlatforms().isEmpty());

            // 其他平台打开后也会创建共享的 Cookies 文件，只有 BOSS 自己的有效凭证才可唤醒。
            createFakeFile(isolated.resolveBrowserDataDir().resolve("Default/Network/Cookies"));
            assertFalse(pm.hasSavedSession("boss"));
            CookieEntity bossSession = new CookieEntity();
            bossSession.setCookieValue("""
                    [{"name":"bst","value":"test-session","domain":".zhipin.com","path":"/"}]
                    """);
            when(cookies.getCookieByPlatform("boss")).thenReturn(bossSession);
            assertTrue(pm.hasSavedSession("boss"));

            when(cookies.clearCookieByPlatform("boss", "manual logout")).thenReturn(true);
            assertDoesNotThrow(() -> pm.logout("boss"));
            assertFalse(pm.hasSavedSession("boss"), "主动退出登录后不再视为已存凭证");
            assertDoesNotThrow(() -> pm.saveCookiesToDb("boss", "noop"));
        } finally {
            assertDoesNotThrow(pm::destroy);
        }
    }

    @Test
    void hasValidPersistedCookiesRejectsAnonymousTrackingCookiesAndAcceptsAuthTokens() {
        PlaywrightManager pm = new PlaywrightManager();
        long future = (System.currentTimeMillis() / 1000L) + 86_400L;
        long past = (System.currentTimeMillis() / 1000L) - 86_400L;

        // 智联：仅含匿名访客/统计 Cookie 时绝不误判为已存凭证；必须含未过期的 at 或 rt
        String zhilianTrackingOnly = """
                [
                  {"name":"x-zp-client-id","value":"anon-1","domain":".zhaopin.com","path":"/","expires":%d},
                  {"name":"sensorsdata2015jssdkcross","value":"track","domain":".zhaopin.com","path":"/","expires":%d},
                  {"name":"Hm_lvt_7fa4effa","value":"123","domain":".zhaopin.com","path":"/","expires":%d}
                ]
                """.formatted(future, future, future);
        assertFalse(pm.hasValidPersistedCookies("zhilian", zhilianTrackingOnly));
        String zhilianExpiredAt = """
                [{"name":"at","value":"tok","domain":".zhaopin.com","path":"/","expires":%d}]
                """.formatted(past);
        assertFalse(pm.hasValidPersistedCookies("zhilian", zhilianExpiredAt));
        String zhilianValidAt = """
                [{"name":"at","value":"tok","domain":".zhaopin.com","path":"/","expires":%d}]
                """.formatted(future);
        assertTrue(pm.hasValidPersistedCookies("zhilian", zhilianValidAt));

        // 猎聘：仅含 __uuid / 统计 Cookie 不算登录；含 lt_auth 才算已存凭证
        String liepinTrackingOnly = """
                [{"name":"__uuid","value":"u1","domain":".liepin.com","path":"/","expires":%d}]
                """.formatted(future);
        assertFalse(pm.hasValidPersistedCookies("liepin", liepinTrackingOnly));
        String liepinValidAuth = """
                [{"name":"lt_auth","value":"enc-token","domain":".liepin.com","path":"/","expires":%d}]
                """.formatted(future);
        assertTrue(pm.hasValidPersistedCookies("liepin", liepinValidAuth));

        // 51job：仅含 guid 或匿名语言设置 51job=cenglish%3D0 不算登录；含 cusername/userid/ps 才算已存凭证
        String job51TrackingOnly = """
                [
                  {"name":"guid","value":"g1","domain":".51job.com","path":"/","expires":%d},
                  {"name":"51job","value":"cenglish%%3D0","domain":".51job.com","path":"/","expires":%d}
                ]
                """.formatted(future, future);
        assertFalse(pm.hasValidPersistedCookies("51job", job51TrackingOnly));
        String job51ValidAuth = """
                [{"name":"51job","value":"cusername%%3Dalice%%26userid%%3D1001","domain":".51job.com","path":"/","expires":%d}]
                """.formatted(future);
        assertTrue(pm.hasValidPersistedCookies("51job", job51ValidAuth));
    }

    @Test
    void resolveBrowserCandidatesSupportsSystemFirstLockedModesAndPerEngineProfiles() throws Exception {
        Path runtimeDir = tempDir.resolve("runtime-modes");
        Path explicitExe = createFakeFile(tempDir.resolve("explicit/chrome.exe"));
        Path bundledExe = createFakeFile(runtimeDir.resolve("chrome/chrome.exe"));
        Path programFiles = tempDir.resolve("PF");
        Path programFilesX86 = tempDir.resolve("PF86");
        Path systemChrome = createFakeFile(programFiles.resolve("Google/Chrome/Application/chrome.exe"));
        Path systemEdge = createFakeFile(programFilesX86.resolve("Microsoft/Edge/Application/msedge.exe"));
        Path customBrave = createFakeFile(tempDir.resolve("custom-dir/brave.exe"));

        Map<String, String> env = Map.of(
                "ProgramFiles", programFiles.toString(),
                "ProgramFiles(x86)", programFilesX86.toString()
        );
        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setDataDir(tempDir.resolve("user-data").toString());
        props.setRuntimeDir(runtimeDir.toString());

        // BUNDLED_FIRST: BUNDLED_CHROME > SYSTEM_CHROME > SYSTEM_EDGE
        var bundledFirst = BrowserLauncherResolver.resolveBrowserCandidates(
                props, BrowserLauncherResolver.BrowserEngineMode.BUNDLED_FIRST, "", "Windows 11", env);
        assertEquals(3, bundledFirst.size());
        assertEquals(BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, bundledFirst.get(0).source());
        assertEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME, bundledFirst.get(1).source());
        assertEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_EDGE, bundledFirst.get(2).source());

        // SYSTEM_FIRST: SYSTEM_CHROME > SYSTEM_EDGE > BUNDLED_CHROME
        var systemFirst = BrowserLauncherResolver.resolveBrowserCandidates(
                props, BrowserLauncherResolver.BrowserEngineMode.SYSTEM_FIRST, "", "Windows 11", env);
        assertEquals(3, systemFirst.size());
        assertEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME, systemFirst.get(0).source());
        assertEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_EDGE, systemFirst.get(1).source());
        assertEquals(BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, systemFirst.get(2).source());

        // 环境变量显式路径在 SYSTEM_FIRST 下依然居首
        props.getBrowser().setExecutable(explicitExe.toString());
        var withExplicit = BrowserLauncherResolver.resolveBrowserCandidates(
                props, BrowserLauncherResolver.BrowserEngineMode.SYSTEM_FIRST, "", "Windows 11", env);
        assertEquals(BrowserLauncherResolver.BrowserSource.EXPLICIT, withExplicit.get(0).source());
        props.getBrowser().setExecutable("");

        // 锁定模式仅返回指定内核
        var onlyChrome = BrowserLauncherResolver.resolveBrowserCandidates(
                props, BrowserLauncherResolver.BrowserEngineMode.SYSTEM_CHROME, "", "Windows 11", env);
        assertEquals(1, onlyChrome.size());
        assertEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME, onlyChrome.get(0).source());

        var onlyEdge = BrowserLauncherResolver.resolveBrowserCandidates(
                props, BrowserLauncherResolver.BrowserEngineMode.SYSTEM_EDGE, "", "Windows 11", env);
        assertEquals(1, onlyEdge.size());
        assertEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_EDGE, onlyEdge.get(0).source());

        var customMode = BrowserLauncherResolver.resolveBrowserCandidates(
                props, BrowserLauncherResolver.BrowserEngineMode.CUSTOM, customBrave.toString(), "Windows 11", env);
        assertEquals(1, customMode.size());
        assertEquals(BrowserLauncherResolver.BrowserSource.CUSTOM, customMode.get(0).source());
        assertEquals(customBrave.toRealPath(), customMode.get(0).executablePath());

        // 按内核隔离 Profile 目录（全部收敛在 dataDir 下，内置沿用原 browser-data）
        assertEquals(tempDir.resolve("user-data/browser-data").normalize(),
                props.resolveBrowserDataDir(BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME));
        assertEquals(tempDir.resolve("user-data/browser-data-chrome").normalize(),
                props.resolveBrowserDataDir(BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME));
        assertEquals(tempDir.resolve("user-data/browser-data-edge").normalize(),
                props.resolveBrowserDataDir(BrowserLauncherResolver.BrowserSource.SYSTEM_EDGE));
        assertEquals(tempDir.resolve("user-data/browser-data-custom").normalize(),
                props.resolveBrowserDataDir(BrowserLauncherResolver.BrowserSource.CUSTOM));

        // 删掉内置后 BUNDLED_FIRST 自动回退本机 Chrome；删掉本机 Chrome/Edge 后 SYSTEM_FIRST 回退内置
        Files.delete(bundledExe);
        var noBundled = BrowserLauncherResolver.resolveBrowserCandidates(
                props, BrowserLauncherResolver.BrowserEngineMode.BUNDLED_FIRST, "", "Windows 11", env);
        assertEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME, noBundled.get(0).source());

        createFakeFile(bundledExe);
        Files.delete(systemChrome);
        Files.delete(systemEdge);
        var noSystem = BrowserLauncherResolver.resolveBrowserCandidates(
                props, BrowserLauncherResolver.BrowserEngineMode.SYSTEM_FIRST, "", "Windows 11", env);
        assertEquals(1, noSystem.size());
        assertEquals(BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, noSystem.get(0).source());
    }

    @Test
    void validateCustomBrowserPathEnforcesAllowlistAcrossWindowsMacAndLinux() throws Exception {
        Path winChrome = createFakeFile(tempDir.resolve("win/chrome.exe"));
        Path winBad = createFakeFile(tempDir.resolve("win/powershell.exe"));
        assertEquals(winChrome.toRealPath(),
                BrowserLauncherResolver.validateCustomBrowserPath(winChrome.toString(), "Windows 11"));
        assertThrows(IllegalArgumentException.class,
                () -> BrowserLauncherResolver.validateCustomBrowserPath(winBad.toString(), "Windows 11"));
        assertThrows(IllegalArgumentException.class,
                () -> BrowserLauncherResolver.validateCustomBrowserPath(tempDir.resolve("missing/chrome.exe").toString(), "Windows 11"));

        // macOS 支持传 .app 应用包自动定位 Contents/MacOS/Google Chrome
        Path macAppDir = tempDir.resolve("mac/Google Chrome.app");
        Path macBinary = createFakeFile(macAppDir.resolve("Contents/MacOS/Google Chrome"));
        macBinary.toFile().setExecutable(true);
        assertEquals(macBinary.toRealPath(),
                BrowserLauncherResolver.validateCustomBrowserPath(macAppDir.toString(), "Mac OS X"));
        Path macBad = createFakeFile(tempDir.resolve("mac/sh"));
        assertThrows(IllegalArgumentException.class,
                () -> BrowserLauncherResolver.validateCustomBrowserPath(macBad.toString(), "Mac OS X"));

        // Linux 支持 google-chrome / chromium
        Path linuxChromium = createFakeFile(tempDir.resolve("linux/chromium"));
        linuxChromium.toFile().setExecutable(true);
        assertEquals(linuxChromium.toRealPath(),
                BrowserLauncherResolver.validateCustomBrowserPath(linuxChromium.toString(), "Linux"));
        Path linuxBad = createFakeFile(tempDir.resolve("linux/bash"));
        assertThrows(IllegalArgumentException.class,
                () -> BrowserLauncherResolver.validateCustomBrowserPath(linuxBad.toString(), "Linux"));
        assertThrows(IllegalArgumentException.class,
                () -> BrowserLauncherResolver.validateCustomBrowserPath("\"", "Windows 11"));
    }

    @Test
    void browserLinksAreValidatedAndGroupedByTheirActualTarget() throws Exception {
        Path installed = createFakeFile(tempDir.resolve("installed/chrome.exe"));
        Path otherProgram = createFakeFile(tempDir.resolve("installed/other-tool.exe"));
        try {
            Files.createSymbolicLink(tempDir.resolve("linked-installation"), installed.getParent());
            Files.createSymbolicLink(tempDir.resolve("browser-entry.exe"), installed);
            Files.createSymbolicLink(tempDir.resolve("chrome.exe"), otherProgram);
        } catch (UnsupportedOperationException | FileSystemException e) {
            assumeTrue(false, "当前测试环境无法创建符号链接");
        }

        Path linkedPath = tempDir.resolve("linked-installation/chrome.exe");
        assertEquals(installed.toRealPath(), BrowserLauncherResolver.validateCustomBrowserPath(linkedPath.toString(), "Windows 11"));
        Path entry = tempDir.resolve("browser-entry.exe");
        assertEquals(installed.toRealPath(), BrowserLauncherResolver.validateCustomBrowserPath(entry.toString(), "Windows 11"));
        assertThrows(IllegalArgumentException.class,
                () -> BrowserLauncherResolver.validateCustomBrowserPath(tempDir.resolve("chrome.exe").toString(), "Windows 11"));
        assertEquals(new BrowserLauncherResolver.ResolvedBrowser(BrowserLauncherResolver.BrowserSource.CUSTOM, installed).profileDirName(),
                new BrowserLauncherResolver.ResolvedBrowser(BrowserLauncherResolver.BrowserSource.EXPLICIT, entry).profileDirName());
    }

    @Test
    void legacyProfileStaysWithFirstEngineAndCustomPathsStayIsolated() throws Exception {
        var runtime = new ZeQiRuntimeProperties();
        runtime.setDataDir(tempDir.toString());
        Path legacy = Files.createDirectory(runtime.resolveBrowserDataDir());
        var edge = new BrowserLauncherResolver.ResolvedBrowser(
                BrowserLauncherResolver.BrowserSource.SYSTEM_EDGE, tempDir.resolve("msedge.exe"));
        var bundled = new BrowserLauncherResolver.ResolvedBrowser(
                BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, tempDir.resolve("runtime/chrome.exe"));
        assertEquals(legacy, BrowserProfileState.profileDirectory(runtime, edge, true));
        assertEquals(tempDir.resolve("browser-data-bundled"), BrowserProfileState.profileDirectory(runtime, bundled, true));
        assertEquals(legacy, BrowserProfileState.profileDirectory(runtime, edge, true));
        assertNotEquals(edge.profileDirName(), new BrowserLauncherResolver.ResolvedBrowser(
                BrowserLauncherResolver.BrowserSource.CUSTOM, tempDir.resolve("portable/msedge.exe")).profileDirName());
        var portableChrome = new BrowserLauncherResolver.ResolvedBrowser(
                BrowserLauncherResolver.BrowserSource.CUSTOM, createFakeFile(tempDir.resolve("portable/chrome.exe")));
        var secondChrome = new BrowserLauncherResolver.ResolvedBrowser(
                BrowserLauncherResolver.BrowserSource.EXPLICIT, createFakeFile(tempDir.resolve("beta/chrome.exe")));
        assertNotEquals(BrowserLauncherResolver.BrowserSource.SYSTEM_CHROME.getProfileDirName(), portableChrome.profileDirName());
        assertNotEquals(portableChrome.profileDirName(), secondChrome.profileDirName());
        assertTrue(portableChrome.profileDirName().matches("browser-data-custom-[0-9a-f]{16}"));
    }

    private static Path createFakeFile(Path path) throws Exception {
        Files.createDirectories(path.getParent());
        return Files.writeString(path, "stub");
    }
}
