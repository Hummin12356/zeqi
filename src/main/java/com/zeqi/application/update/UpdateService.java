package com.zeqi.application.update;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.controller.SystemLifecycleController;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.update.UpdateModels.ComponentDiffItem;
import com.zeqi.application.update.UpdateModels.InstalledComponent;
import com.zeqi.application.update.UpdateModels.InstalledManifest;
import com.zeqi.application.update.UpdateModels.LastUpdateOutcome;
import com.zeqi.application.update.UpdateModels.ManifestComponent;
import com.zeqi.application.update.UpdateModels.PendingUpdateDescriptor;
import com.zeqi.application.update.UpdateModels.StagedComponent;
import com.zeqi.application.update.UpdateModels.UpdateManifest;
import com.zeqi.application.update.UpdateModels.UpdateState;
import com.zeqi.application.update.UpdateModels.UpdateStatusDto;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.service.Job51JobService;
import com.zeqi.worker.service.LiepinJobService;
import com.zeqi.worker.service.ZhilianJobService;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * 择栖（ZeQi）桌面端自更新核心服务。
 * <p>
 * 负责：
 * <ol>
 *     <li>拉取并验证 GitHub Releases / 镜像源上的 {@code update-manifest.json} 与 Ed25519 签名；</li>
 *     <li>按组件 SHA-256 做状态收敛比对，支持任意历史版本一步直达最新版；</li>
 *     <li>多源镜像回退 + HTTP Range 断点续传下载至 {@code data/.updater/staging/<ver>/}；</li>
 *     <li>应用更新前检查活跃抓岗/AI 任务、通过 SQLite {@code VACUUM INTO} 热备数据库（保留最近 5 份）；</li>
 *     <li>写入 {@code data/.updater/pending-update.json} 并以退出码 {@code 42} 交由 Tauri 桌面壳安全原子替换。</li>
 * </ol>
 */
@Slf4j
@Service
public class UpdateService {

    public static final String UPDATER_DIR_NAME = ".updater";
    public static final String STAGING_DIR_NAME = "staging";
    public static final String BACKUPS_DIR_NAME = "backups";
    public static final String INSTALLED_MANIFEST_FILE = "installed-manifest.json";
    public static final String PENDING_UPDATE_FILE = "pending-update.json";
    public static final String LAST_OUTCOME_FILE = "last-outcome.json";
    public static final String LAST_CHECK_FILE = "last-check.txt";
    public static final int MAX_PRE_UPDATE_BACKUPS = 5;

    static final Set<String> ALLOWED_FILE_TARGETS = Set.of(
            "app/zeqi.jar",
            "app/template/zeqi.db"
    );
    static final Set<String> ALLOWED_DIR_TARGETS = Set.of(
            "runtime/patchright-driver",
            "runtime/jre",
            "runtime/node"
    );
    static final Set<String> ALLOWED_LEGAL_ENTRIES = Set.of(
            "LICENSE",
            "NOTICE",
            "THIRD_PARTY_NOTICES.md"
    );
    static final Set<String> ALLOWED_SHELL_TARGETS = Set.of("ZeQi.exe");

    private static final DateTimeFormatter BACKUP_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final ZeQiRuntimeProperties runtimeProperties;
    private final ObjectProvider<BuildProperties> buildPropertiesProvider;
    private final ObjectProvider<ConfigService> configServiceProvider;
    private final ObjectProvider<PlatformMonitorCoordinator> monitorCoordinatorProvider;
    private final ObjectProvider<JobAnalysisQueueService> aiQueueServiceProvider;
    private final ObjectProvider<BossJobService> bossJobServiceProvider;
    private final ObjectProvider<LiepinJobService> liepinJobServiceProvider;
    private final ObjectProvider<ZhilianJobService> zhilianJobServiceProvider;
    private final ObjectProvider<Job51JobService> job51JobServiceProvider;
    private final DataSource dataSource;
    private final String fallbackVersion;

    private final PublicKey trustPublicKey;
    private final UpdateMirrorDownloader downloader;
    private final IntConsumer exitTrigger;
    private final Supplier<String> busyReasonSupplierOverride;
    private final Path workDirOverride;

    private final ExecutorService downloadExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "zeqi-updater-download");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService startupScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "zeqi-updater-startup");
        t.setDaemon(true);
        return t;
    });

    private final Object lock = new Object();
    private UpdateState state = UpdateState.IDLE;
    private UpdateManifest latestManifest;
    private byte[] latestManifestRawBytes;
    private String latestManifestSignatureBase64;
    private List<ComponentDiffItem> changedComponents = new ArrayList<>();
    private Map<String, ManifestComponent> pendingManifestComponents = new LinkedHashMap<>();
    private List<StagedComponent> stagedComponents = new ArrayList<>();
    private boolean shellUpgradeRequired;
    private boolean shellUpgradeOptional;
    private long totalDownloadBytes;
    private long downloadedBytes;
    private String currentFile;
    private String checkedAt;
    private String errorMessage;
    private long operationSeq;
    private long statusRevision;
    private final long serverStartedAt = System.currentTimeMillis();
    private UpdateMirrorDownloader.Transfer activeTransfer;

    @Autowired
    public UpdateService(
            ZeQiRuntimeProperties runtimeProperties,
            ObjectProvider<BuildProperties> buildPropertiesProvider,
            ObjectProvider<ConfigService> configServiceProvider,
            ObjectProvider<PlatformMonitorCoordinator> monitorCoordinatorProvider,
            ObjectProvider<JobAnalysisQueueService> aiQueueServiceProvider,
            ObjectProvider<BossJobService> bossJobServiceProvider,
            ObjectProvider<LiepinJobService> liepinJobServiceProvider,
            ObjectProvider<ZhilianJobService> zhilianJobServiceProvider,
            ObjectProvider<Job51JobService> job51JobServiceProvider,
            ConfigurableApplicationContext applicationContext,
            DataSource dataSource,
            @Value("${spring.info.app.version:1.1.8}") String fallbackVersion
    ) {
        this.runtimeProperties = runtimeProperties;
        this.buildPropertiesProvider = buildPropertiesProvider;
        this.configServiceProvider = configServiceProvider;
        this.monitorCoordinatorProvider = monitorCoordinatorProvider;
        this.aiQueueServiceProvider = aiQueueServiceProvider;
        this.bossJobServiceProvider = bossJobServiceProvider;
        this.liepinJobServiceProvider = liepinJobServiceProvider;
        this.zhilianJobServiceProvider = zhilianJobServiceProvider;
        this.job51JobServiceProvider = job51JobServiceProvider;
        this.dataSource = dataSource;
        this.fallbackVersion = fallbackVersion;
        this.trustPublicKey = UpdateTrustAnchor.productionPublicKey();
        this.downloader = new UpdateMirrorDownloader(false);
        this.exitTrigger = code -> SystemLifecycleController.scheduleGracefulExit(applicationContext, code);
        this.busyReasonSupplierOverride = null;
        this.workDirOverride = null;
    }

    /**
     * 单元测试专用构造函数（允许注入测试公钥、工作目录、本地回环 HTTP 下载器、退出钩子与忙碌检测器）。
     */
    UpdateService(
            ZeQiRuntimeProperties runtimeProperties,
            Path workDirOverride,
            String currentVersion,
            PublicKey trustPublicKey,
            UpdateMirrorDownloader downloader,
            IntConsumer exitTrigger,
            Supplier<String> busyReasonSupplierOverride
    ) {
        this(runtimeProperties, workDirOverride, currentVersion, trustPublicKey, downloader,
                exitTrigger, busyReasonSupplierOverride, null);
    }

    UpdateService(
            ZeQiRuntimeProperties runtimeProperties,
            Path workDirOverride,
            String currentVersion,
            PublicKey trustPublicKey,
            UpdateMirrorDownloader downloader,
            IntConsumer exitTrigger,
            Supplier<String> busyReasonSupplierOverride,
            DataSource dataSource
    ) {
        this.runtimeProperties = runtimeProperties;
        this.buildPropertiesProvider = null;
        this.configServiceProvider = null;
        this.monitorCoordinatorProvider = null;
        this.aiQueueServiceProvider = null;
        this.bossJobServiceProvider = null;
        this.liepinJobServiceProvider = null;
        this.zhilianJobServiceProvider = null;
        this.job51JobServiceProvider = null;
        this.dataSource = dataSource;
        this.fallbackVersion = currentVersion;
        this.trustPublicKey = trustPublicKey;
        this.downloader = downloader;
        this.exitTrigger = exitTrigger;
        this.busyReasonSupplierOverride = busyReasonSupplierOverride;
        this.workDirOverride = workDirOverride != null ? workDirOverride.toAbsolutePath().normalize() : null;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!isAutoCheckEnabled()) {
            return;
        }
        startupScheduler.schedule(() -> {
            try {
                if (!isAutoCheckEnabled() || !shouldRunScheduledCheck()) {
                    return;
                }
                checkForUpdates(false);
            } catch (Exception e) {
                log.debug("启动静默检查更新跳过: {}", e.getMessage());
            }
        }, 15, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void shutdownExecutors() {
        UpdateMirrorDownloader.Transfer transfer;
        synchronized (lock) {
            transfer = activeTransfer;
        }
        if (transfer != null) transfer.cancel();
        downloadExecutor.shutdownNow();
        startupScheduler.shutdownNow();
    }

    public UpdateStatusDto getStatus() {
        synchronized (lock) {
            return buildStatusDtoLocked();
        }
    }

    /**
     * 检查远程更新清单并计算组件差异。
     */
    public UpdateStatusDto checkForUpdates(boolean manual) {
        if (!runtimeProperties.getUpdate().isEnabled()) {
            synchronized (lock) {
                state = UpdateState.IDLE;
                errorMessage = "当前环境已禁用内置检查更新";
                return buildStatusDtoLocked();
            }
        }
        UpdateState previous;
        synchronized (lock) {
            if (isOperationInProgress()) return buildStatusDtoLocked();
            previous = state;
            operationSeq++;
            state = UpdateState.CHECKING;
            errorMessage = null;
        }

        try {
            VerifiedManifest verified = fetchVerifiedManifest();
            byte[] manifestBytes = verified.bytes();
            String sigBase64 = verified.signature();
            UpdateManifest manifest = verified.manifest();
            recordLastCheckTimestamp();

            String currentVer = resolveCurrentVersion();
            String shellVer = resolveShellVersion(currentVer);
            int cmp = UpdateModels.compareVersions(manifest.getVersion(), currentVer);

            if (cmp <= 0) {
                synchronized (lock) {
                    latestManifest = manifest;
                    latestManifestRawBytes = manifestBytes;
                    latestManifestSignatureBase64 = sigBase64;
                    changedComponents = new ArrayList<>();
                    pendingManifestComponents = new LinkedHashMap<>();
                    stagedComponents = new ArrayList<>();
                    shellUpgradeRequired = false;
                    shellUpgradeOptional = false;
                    totalDownloadBytes = 0;
                    downloadedBytes = 0;
                    currentFile = null;
                    checkedAt = Instant.now().toString();
                    state = UpdateState.UP_TO_DATE;
                    errorMessage = null;
                    return buildStatusDtoLocked();
                }
            }

            InstalledManifest installed = readInstalledManifest();
            List<ComponentDiffItem> diffs = new ArrayList<>();
            Map<String, ManifestComponent> toDownload = new LinkedHashMap<>();
            long totalBytes = 0L;

            boolean needShell = isPortableLayout() && (!isAutoApplySupported()
                    || (manifest.getMinShellVersion() != null && !manifest.getMinShellVersion().isBlank()
                    && UpdateModels.compareVersions(shellVer, manifest.getMinShellVersion()) < 0));
            boolean optionalShell = false;

            for (Map.Entry<String, ManifestComponent> entry : manifest.getComponents().entrySet()) {
                String id = entry.getKey();
                ManifestComponent comp = entry.getValue();
                if ("shell-exe".equals(comp.getKind())) {
                    if (isComponentChanged(id, comp, installed, currentVer)) {
                        optionalShell = !needShell;
                    }
                    continue;
                }
                if (isComponentChanged(id, comp, installed, currentVer)) {
                    String fromVer = installed != null && installed.getComponents() != null && installed.getComponents().containsKey(id)
                            ? installed.getComponents().get(id).getVersion()
                            : currentVer;
                    diffs.add(ComponentDiffItem.builder()
                            .id(id)
                            .label(UpdateModels.componentDisplayLabel(id))
                            .kind(comp.getKind())
                            .target(comp.getTarget())
                            .fromVersion(fromVer)
                            .toVersion(comp.getVersion())
                            .size(comp.getSize())
                            .build());
                    toDownload.put(id, comp);
                    totalBytes += Math.max(0L, comp.getSize());
                }
            }

            // 检测是否已完整下载过当前目标版本
            List<StagedComponent> alreadyStaged = detectAlreadyStagedComponents(manifest.getVersion(), toDownload);

            synchronized (lock) {
                latestManifest = manifest;
                latestManifestRawBytes = manifestBytes;
                latestManifestSignatureBase64 = sigBase64;
                changedComponents = diffs;
                pendingManifestComponents = toDownload;
                shellUpgradeRequired = needShell;
                shellUpgradeOptional = optionalShell;
                totalDownloadBytes = totalBytes;
                currentFile = null;
                checkedAt = Instant.now().toString();
                errorMessage = null;

                if (!needShell && toDownload.isEmpty()) {
                    stagedComponents = new ArrayList<>();
                    downloadedBytes = 0L;
                    state = UpdateState.UP_TO_DATE;
                } else if (!needShell && alreadyStaged.size() == toDownload.size()) {
                    stagedComponents = alreadyStaged;
                    downloadedBytes = totalBytes;
                    state = hasPendingUpdateFor(manifest.getVersion())
                            ? UpdateState.SCHEDULED_NEXT_BOOT
                            : UpdateState.READY_TO_APPLY;
                } else {
                    stagedComponents = new ArrayList<>();
                    downloadedBytes = 0L;
                    state = UpdateState.AVAILABLE;
                }
                return buildStatusDtoLocked();
            }
        } catch (Exception e) {
            if (manual) {
                log.warn("检查更新失败: {}", e.getMessage());
            } else {
                log.debug("静默检查更新失败: {}", e.getMessage());
            }
            synchronized (lock) {
                checkedAt = Instant.now().toString();
                if (manual) {
                    state = UpdateState.ERROR;
                    errorMessage = "无法检查更新，请检查网络或代理设置。可在日志中查看详情。";
                } else {
                    state = previous;
                }
                return buildStatusDtoLocked();
            }
        }
    }

    /**
     * 启动异步下载变更组件。
     */
    public UpdateStatusDto startDownload() {
        synchronized (lock) {
            if (isOperationInProgress()) return buildStatusDtoLocked();
            if (!isAutoApplySupported() || shellUpgradeRequired) {
                throw new IllegalStateException("当前桌面壳无法应用该更新，请前往发布页下载完整包");
            }
            if (state == UpdateState.READY_TO_APPLY || state == UpdateState.SCHEDULED_NEXT_BOOT) {
                return buildStatusDtoLocked();
            }
            if (latestManifest == null || pendingManifestComponents.isEmpty()) {
                throw new IllegalStateException("请先检查更新，确认有可下载的新版本");
            }
            UpdateManifest manifest = latestManifest;
            var targets = new LinkedHashMap<>(pendingManifestComponents);
            var transfer = new UpdateMirrorDownloader.Transfer();
            long seq = ++operationSeq;
            activeTransfer = transfer;
            state = UpdateState.DOWNLOADING;
            downloadedBytes = 0;
            currentFile = null;
            errorMessage = null;
            stagedComponents = new ArrayList<>();
            try {
                downloadExecutor.submit(() -> runDownloadTask(manifest, targets, transfer, seq));
            } catch (RuntimeException e) {
                activeTransfer = null;
                state = UpdateState.AVAILABLE;
                throw e;
            }
            return buildStatusDtoLocked();
        }
    }

    public UpdateStatusDto cancelDownload() {
        UpdateMirrorDownloader.Transfer transfer;
        synchronized (lock) {
            transfer = activeTransfer;
        }
        // 关闭正在读取的流，等该任务退出后才允许重试并重新打开分片。
        if (transfer != null) transfer.cancel();
        return getStatus();
    }

    private boolean isOperationInProgress() {
        return state == UpdateState.CHECKING || state == UpdateState.DOWNLOADING || state == UpdateState.APPLYING;
    }

    public Map<String, Object> applyUpdate(String mode) throws IOException {
        if (!"NOW".equals(mode) && !"NEXT_BOOT".equals(mode)) {
            throw new IllegalArgumentException("请选择立即更新或下次启动时更新");
        }
        if (!isAutoApplySupported()) {
            throw new IllegalStateException("当前桌面壳无法自动替换，请前往发布页下载完整包");
        }
        boolean immediate = "NOW".equals(mode);
        PlatformMonitorCoordinator coordinator = monitorCoordinatorProvider != null ? monitorCoordinatorProvider.getIfAvailable() : null;
        UpdateManifest manifest;
        byte[] manifestBytes;
        String signature;
        List<StagedComponent> components;
        UpdateState previous;
        long seq;
        synchronized (lock) {
            if (shellUpgradeRequired) throw new IllegalStateException("本次更新需要新版桌面壳，请手动下载完整包");
            if (isOperationInProgress()) throw new BusyTaskException("已有更新操作在进行");
            if ((state != UpdateState.READY_TO_APPLY && state != UpdateState.SCHEDULED_NEXT_BOOT)
                    || latestManifest == null || stagedComponents.isEmpty()) {
                throw new IllegalStateException("请先下载并校验更新文件");
            }
            previous = state;
            seq = ++operationSeq;
            state = UpdateState.APPLYING;
            manifest = latestManifest;
            manifestBytes = latestManifestRawBytes;
            signature = latestManifestSignatureBase64;
            components = List.copyOf(stagedComponents);
        }

        boolean frozen = false;
        boolean handedOff = false;
        try {
            if (immediate && coordinator != null) {
                if (!coordinator.tryFreezeMaintenance()) {
                    throw new BusyTaskException("采集或 AI 任务正在执行，请等待完成后更新");
                }
                frozen = true;
            }
            String busy = resolveBusyReason();
            if (busy != null) throw new BusyTaskException(busy);

            if (!UpdateTrustAnchor.verifyEd25519Base64(trustPublicKey, manifestBytes, signature)) {
                throw new IOException("更新清单签名二次校验失败");
            }
            Path dataRoot = runtimeProperties.resolveDataRoot();
            Path stagingRoot = resolveUpdaterDir().resolve(STAGING_DIR_NAME);
            for (StagedComponent sc : components) {
                Path stagedFile = UpdatePaths.inside(stagingRoot, dataRoot.resolve(sc.getStagedRelativePath()));
                if (!Files.isRegularFile(stagedFile) || Files.size(stagedFile) != sc.getSize()
                        || !UpdateTrustAnchor.sha256Matches(UpdateTrustAnchor.sha256Hex(stagedFile), sc.getSha256())) {
                    throw new IOException("更新暂存文件校验失败: " + sc.getId());
                }
            }

            String currentVersion = resolveCurrentVersion();
            Path database = resolveActiveDatabasePath();
            Path backupPath = backupDatabase(currentVersion, database);
            Path absoluteData = UpdatePaths.checked(dataRoot);
            String databasePath = null;
            if (backupPath != null) {
                databasePath = database.startsWith(absoluteData)
                        ? absoluteData.relativize(database).toString().replace('\\', '/')
                        : database.toString();
            }

            var pending = PendingUpdateDescriptor.builder()
                    .schemaVersion(UpdateModels.SUPPORTED_SCHEMA_VERSION)
                    .fromVersion(currentVersion)
                    .targetVersion(manifest.getVersion())
                    .createdAt(Instant.now().toString())
                    .mode(mode)
                    .manifestBase64(Base64.getEncoder().encodeToString(manifestBytes))
                    .signatureBase64(signature)
                    .dbBackupPath(backupPath != null ? dataRoot.relativize(backupPath).toString().replace('\\', '/') : null)
                    .databasePath(databasePath)
                    .components(components)
                    .build();

            writeJsonAtomically(UpdatePaths.inside(dataRoot, resolvePendingUpdatePath()), pending);
            if (immediate) {
                exitTrigger.accept(UpdateTrustAnchor.EXIT_CODE_APPLY_UPDATE);
            }
            synchronized (lock) {
                if (!immediate) state = UpdateState.SCHEDULED_NEXT_BOOT;
                errorMessage = null;
            }
            handedOff = true;
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("success", true);
            result.put("mode", mode);
            result.put("targetVersion", manifest.getVersion());
            result.put("dbBackup", backupPath != null ? backupPath.getFileName().toString() : null);
            result.put("message", immediate
                    ? "正在重启并应用 v" + manifest.getVersion() + " 更新…"
                    : "已预约下次启动时更新至 v" + manifest.getVersion());
            return result;
        } finally {
            if (!handedOff) {
                if (frozen) coordinator.unfreezeMaintenance();
                synchronized (lock) {
                    if (seq == operationSeq) state = previous;
                }
                if (frozen) {
                    JobAnalysisQueueService queue = aiQueueServiceProvider != null ? aiQueueServiceProvider.getIfAvailable() : null;
                    if (queue != null) {
                        try {
                            queue.resumeDispatchAfterMaintenance();
                        } catch (RuntimeException e) {
                            log.warn("恢复 AI 队列调度失败", e);
                        }
                    }
                }
            }
        }
    }

    public void dismissLastOutcome() {
        try {
            Files.deleteIfExists(UpdatePaths.checked(resolveLastOutcomePath()));
        } catch (IOException e) {
            log.debug("清理上次更新结果提示失败: {}", e.getMessage());
        }
    }

    public UpdateStatusDto setAutoCheck(boolean enabled) {
        ConfigService config = configServiceProvider != null ? configServiceProvider.getIfAvailable() : null;
        if (config == null || !isAutoCheckConfigurable()) {
            throw new IllegalStateException("当前运行设置不允许修改自动检查");
        }
        synchronized (lock) {
            if (!config.updateConfig("UPDATE_AUTO_CHECK", Boolean.toString(enabled))) {
                throw new IllegalStateException("保存自动检查设置失败，请重试");
            }
            return buildStatusDtoLocked();
        }
    }

    private Path resolveActiveDatabasePath() throws IOException {
        if (dataSource == null) return UpdatePaths.checked(runtimeProperties.resolveDbFile());
        try (Connection connection = dataSource.getConnection();
             var statement = connection.createStatement();
             var rows = statement.executeQuery("PRAGMA database_list")) {
            while (rows.next()) {
                if ("main".equals(rows.getString("name"))) {
                    String name = rows.getString("file");
                    if (name != null && !name.isBlank()) return UpdatePaths.checked(Path.of(name));
                    break;
                }
            }
        } catch (java.sql.SQLException e) {
            throw new IOException("无法确认当前 SQLite 数据库文件", e);
        }
        throw new IOException("当前 SQLite 数据库没有可备份的文件");
    }

    Path backupDatabaseBeforeUpdate(String currentVersion) throws IOException {
        return backupDatabase(currentVersion, resolveActiveDatabasePath());
    }

    private Path backupDatabase(String currentVersion, Path sourceDb) throws IOException {
        if (!Files.isRegularFile(sourceDb)) {
            if (dataSource == null) return null;
            throw new IOException("当前数据库文件不存在，已暂缓更新");
        }
        UpdatePaths.checked(Path.of(sourceDb + "-wal"));
        UpdatePaths.checked(Path.of(sourceDb + "-shm"));
        Path backupDir = UpdatePaths.inside(runtimeProperties.resolveDataRoot(),
                runtimeProperties.resolveDataRoot().resolve(BACKUPS_DIR_NAME));
        Files.createDirectories(backupDir);

        String safeVer = UpdateModels.normalizeVersion(currentVersion).replaceAll("[^0-9A-Za-z._-]", "_");
        String ts = LocalDateTime.now().format(BACKUP_TS_FMT);
        Path target = UpdatePaths.inside(backupDir, backupDir.resolve("zeqi-pre-v" + safeVer + "-" + ts + "-" + UUID.randomUUID() + ".db"));
        Path temp = Files.createTempFile(backupDir, ".zeqi-pre-", ".tmp");
        try {
            String sourceUrl = "jdbc:sqlite:" + sourceDb.toUri().toASCIIString() + "?mode=ro";
            try (Connection conn = DriverManager.getConnection(sourceUrl);
                 PreparedStatement stmt = conn.prepareStatement("VACUUM INTO ?")) {
                stmt.setString(1, temp.toString().replace('\\', '/'));
                stmt.execute();
            }
            forceFile(temp);
            Files.move(UpdatePaths.checked(temp), UpdatePaths.checked(target), StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            throw new IOException("升级前热备本地数据库失败", e);
        } finally {
            Files.deleteIfExists(UpdatePaths.checked(temp));
        }
        rotatePreUpdateBackups(backupDir);
        return target;
    }

    private static void rotatePreUpdateBackups(Path backupDir) {
        try (Stream<Path> stream = Files.list(UpdatePaths.checked(backupDir))) {
            List<Path> backups = stream.filter(UpdateService::isOwnedBackup)
                    .sorted(Comparator.comparingLong(UpdateService::safeLastModified).reversed()
                            .thenComparing(p -> p.getFileName().toString(), Comparator.reverseOrder())).toList();
            for (Path backup : backups.stream().skip(MAX_PRE_UPDATE_BACKUPS).toList()) {
                UpdatePaths.checked(backup);
                if (Files.isDirectory(backup, LinkOption.NOFOLLOW_LINKS)) {
                    if (!isOwnedBackup(backup)) continue;
                    Files.deleteIfExists(UpdatePaths.inside(backup, backup.resolve("zeqi.db-wal")));
                    Files.deleteIfExists(UpdatePaths.inside(backup, backup.resolve("zeqi.db-shm")));
                    Files.deleteIfExists(UpdatePaths.inside(backup, backup.resolve("zeqi.db-journal")));
                    Files.deleteIfExists(UpdatePaths.inside(backup, backup.resolve("zeqi.db")));
                }
                Files.deleteIfExists(backup);
            }
        } catch (IOException e) {
            log.debug("清理旧版本数据库备份失败: {}", e.getMessage());
        }
    }

    private static boolean isOwnedBackup(Path path) {
        String name = path.getFileName().toString();
        if (!name.startsWith("zeqi-pre-v")) return false;
        try {
            UpdatePaths.checked(path);
            if (name.endsWith(".db")) return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
            if (!name.endsWith("-cutover") || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(path.resolve("zeqi.db"), LinkOption.NOFOLLOW_LINKS)) return false;
            try (Stream<Path> stream = Files.list(path)) {
                return stream.allMatch(file -> Set.of("zeqi.db", "zeqi.db-wal", "zeqi.db-shm", "zeqi.db-journal").contains(file.getFileName().toString())
                        && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS));
            }
        } catch (IOException e) {
            return false;
        }
    }

    private void runDownloadTask(
            UpdateManifest manifest, Map<String, ManifestComponent> targets,
            UpdateMirrorDownloader.Transfer transfer, long seq
    ) {
        Path dataRoot = runtimeProperties.resolveDataRoot();
        String safeVersion = UpdateModels.normalizeVersion(manifest.getVersion());
        Path stagingRoot = resolveUpdaterDir().resolve(STAGING_DIR_NAME);
        List<StagedComponent> completed = new ArrayList<>();
        long finished = 0;
        Exception failure = null;
        try {
            Path stage = UpdatePaths.inside(dataRoot, stagingRoot.resolve(safeVersion));
            Files.createDirectories(stage);
            String proxyUrl = resolveProxyUrl();
            for (Map.Entry<String, ManifestComponent> entry : targets.entrySet()) {
                transfer.checkCancelled();
                String id = entry.getKey();
                ManifestComponent comp = entry.getValue();
                Path dest = UpdatePaths.inside(stage, stage.resolve(sanitizeAssetFilename(comp.getAsset(), id)));
                long base = finished;
                synchronized (lock) {
                    if (seq == operationSeq) currentFile = UpdateModels.componentDisplayLabel(id);
                }
                downloader.downloadFileWithFallback(buildAssetCandidateUrls(manifest, comp), dest, comp.getSize(),
                        comp.getSha256(), proxyUrl, transfer, (downloaded, total) -> {
                            synchronized (lock) {
                                if (seq == operationSeq && !transfer.isCancelled()) downloadedBytes = base + downloaded;
                            }
                        });
                finished += comp.getSize();
                completed.add(StagedComponent.builder()
                        .id(id)
                        .kind(comp.getKind())
                        .target(comp.getTarget())
                        .stagedRelativePath(dataRoot.relativize(dest).toString().replace('\\', '/'))
                        .allowedEntries(comp.getAllowedEntries() != null ? List.copyOf(comp.getAllowedEntries()) : List.of())
                        .sha256(comp.getSha256().toLowerCase(Locale.ROOT))
                        .size(comp.getSize())
                        .version(comp.getVersion())
                        .build());
            }
        } catch (Exception e) {
            failure = e;
            if (!transfer.isCancelled()) log.warn("下载 v{} 失败: {}", manifest.getVersion(), e.getMessage());
        } finally {
            synchronized (lock) {
                if (seq == operationSeq && activeTransfer == transfer) {
                    activeTransfer = null;
                    currentFile = null;
                    if (transfer.isCancelled()) {
                        state = UpdateState.AVAILABLE;
                        downloadedBytes = 0;
                        errorMessage = null;
                    } else if (failure != null) {
                        state = UpdateState.ERROR;
                        errorMessage = "下载更新失败，请重试或前往发布页手动下载。";
                    } else {
                        stagedComponents = completed;
                        downloadedBytes = finished;
                        state = hasPendingUpdateFor(manifest.getVersion())
                                ? UpdateState.SCHEDULED_NEXT_BOOT : UpdateState.READY_TO_APPLY;
                        errorMessage = null;
                    }
                }
            }
        }
    }

    static void validateManifest(UpdateManifest manifest) throws IOException {
        if (manifest == null) {
            throw new IOException("更新清单为空");
        }
        if (manifest.getSchemaVersion() != UpdateModels.SUPPORTED_SCHEMA_VERSION) {
            throw new IOException("不支持的更新清单协议版本: " + manifest.getSchemaVersion());
        }
        if (!UpdateModels.isValidVersion(manifest.getVersion())) {
            throw new IOException("更新清单版本号格式非法: " + manifest.getVersion());
        }
        if (manifest.getMinShellVersion() != null && !manifest.getMinShellVersion().isBlank()
                && !UpdateModels.isValidVersion(manifest.getMinShellVersion())) {
            throw new IOException("更新清单最低壳版本号格式非法");
        }
        if (manifest.getComponents() == null || manifest.getComponents().isEmpty()) {
            throw new IOException("更新清单缺少组件列表");
        }
        Set<String> targets = new java.util.HashSet<>();
        Set<String> filenames = new java.util.HashSet<>();
        for (Map.Entry<String, ManifestComponent> entry : manifest.getComponents().entrySet()) {
            String id = entry.getKey();
            ManifestComponent comp = entry.getValue();
            if (comp == null || comp.getKind() == null || comp.getTarget() == null) {
                throw new IOException("组件定义不完整: " + id);
            }
            if (!UpdateTrustAnchor.isValidSha256Hex(comp.getSha256())) {
                throw new IOException("组件缺少有效 SHA-256: " + id);
            }
            if (comp.getSize() <= 0) {
                throw new IOException("组件体积非法: " + id);
            }
            validateTargetWhitelist(id, comp);
            List<String> componentTargets = ("zip-files".equals(comp.getKind()) || "zip-bundle".equals(comp.getKind()))
                    ? comp.getAllowedEntries() : List.of(comp.getTarget());
            for (String target : componentTargets) {
                if (!targets.add(target.toLowerCase(Locale.ROOT))) throw new IOException("更新清单含重复安装目标");
            }
            String filename = sanitizeAssetFilename(comp.getAsset(), id);
            if (filename.isBlank() || filename.equals(".") || filename.equals("..")
                    || !filenames.add(filename.toLowerCase(Locale.ROOT))) {
                throw new IOException("更新清单含无效或重复资产文件名");
            }
        }
    }

    static void validateTargetWhitelist(String id, ManifestComponent comp) throws IOException {
        String kind = comp.getKind();
        String target = comp.getTarget();
        if (target.contains("..") || target.startsWith("/") || target.contains(":")
                || target.equalsIgnoreCase("data") || target.toLowerCase(Locale.ROOT).startsWith("data/")) {
            throw new IOException("拒绝非法更新目标路径: " + target);
        }
        switch (kind) {
            case "file" -> {
                if (!ALLOWED_FILE_TARGETS.contains(target)) {
                    throw new IOException("文件组件路径不在白名单内 (" + id + "): " + target);
                }
            }
            case "zip-dir" -> {
                if (!ALLOWED_DIR_TARGETS.contains(target)) {
                    throw new IOException("目录组件路径不在白名单内 (" + id + "): " + target);
                }
            }
            case "zip-files" -> {
                if (!".".equals(target)) {
                    throw new IOException("zip-files 组件仅允许根目录白名单释放: " + target);
                }
                if (comp.getAllowedEntries() == null || comp.getAllowedEntries().isEmpty()) {
                    throw new IOException("zip-files 组件必须声明 allowedEntries 白名单: " + id);
                }
                for (String entryName : comp.getAllowedEntries()) {
                    if (!ALLOWED_LEGAL_ENTRIES.contains(entryName)) {
                        throw new IOException("zip-files 条目不在白名单内: " + entryName);
                    }
                }
            }
            case "zip-bundle" -> {
                if (!".".equals(target)) {
                    throw new IOException("zip-bundle 组件仅允许根目录白名单释放: " + target);
                }
                if (comp.getAllowedEntries() == null || comp.getAllowedEntries().isEmpty()) {
                    throw new IOException("zip-bundle 组件必须声明 allowedEntries 白名单: " + id);
                }
                for (String entryName : comp.getAllowedEntries()) {
                    if (entryName == null || !isAllowedBundleEntry(entryName)) {
                        throw new IOException("zip-bundle 条目不在白名单内: " + entryName);
                    }
                }
            }
            case "shell-exe" -> {
                if (!ALLOWED_SHELL_TARGETS.contains(target)) {
                    throw new IOException("外壳组件路径不在白名单内: " + target);
                }
            }
            default -> throw new IOException("未知的更新组件类型 (" + id + "): " + kind);
        }
    }

    private boolean isComponentChanged(
            String id, ManifestComponent comp, InstalledManifest installed, String currentAppVersion
    ) {
        InstalledComponent record = installed != null && installed.getComponents() != null
                ? installed.getComponents().get(id) : null;
        boolean hasDigest = record != null && UpdateTrustAnchor.isValidSha256Hex(record.getSha256());
        boolean matches = hasDigest && UpdateTrustAnchor.sha256Matches(record.getSha256(), comp.getSha256());
        Path workDir = resolveEffectiveWorkDir();
        try {
            return switch (comp.getKind()) {
                case "file", "shell-exe" -> {
                    Path file = UpdatePaths.inside(workDir, workDir.resolve(comp.getTarget()));
                    if (!Files.isRegularFile(file) || Files.size(file) != comp.getSize()) yield true;
                    if (matches && record.getSize() == Files.size(file)
                            && record.getLastModifiedMillis() == Files.getLastModifiedTime(file).toMillis()) yield false;
                    yield !UpdateTrustAnchor.sha256Matches(UpdateTrustAnchor.sha256Hex(file), comp.getSha256());
                }
                case "zip-dir" -> {
                    Path dir = UpdatePaths.inside(workDir, workDir.resolve(comp.getTarget()));
                    if (!isCompleteRuntime(dir, comp.getTarget())) yield true;
                    Path marker = UpdatePaths.inside(dir, dir.resolve(".version"));
                    if (hasDigest) {
                        // 若目录被手动换回旧驱动，版本标记也要与已装摘要的记录一致。
                        yield !matches || (Files.isRegularFile(marker) && comp.getVersion() != null
                                && !comp.getVersion().equals(Files.readString(marker).trim()));
                    }
                    yield !Files.isRegularFile(marker) || comp.getVersion() == null
                            || !comp.getVersion().equals(Files.readString(marker).trim());
                }
                case "zip-files" -> {
                    for (String name : comp.getAllowedEntries()) {
                        if (!Files.isRegularFile(UpdatePaths.inside(workDir, workDir.resolve(name)))) yield true;
                    }
                    yield hasDigest ? !matches : comp.getVersion() == null || !UpdateModels.isValidVersion(comp.getVersion())
                            || UpdateModels.compareVersions(comp.getVersion(), currentAppVersion) > 0;
                }
                case "zip-bundle" -> {
                    for (String entryName : comp.getAllowedEntries()) {
                        Path entryPath = UpdatePaths.inside(workDir, workDir.resolve(entryName));
                        if (ALLOWED_DIR_TARGETS.contains(entryName)) {
                            if (!isCompleteRuntime(entryPath, entryName)) yield true;
                        } else if (!Files.isRegularFile(entryPath)) {
                            yield true;
                        }
                    }
                    yield hasDigest ? !matches : comp.getVersion() == null || !UpdateModels.isValidVersion(comp.getVersion())
                            || UpdateModels.compareVersions(comp.getVersion(), currentAppVersion) > 0;
                }
                default -> true;
            };
        } catch (IOException e) {
            return true;
        }
    }

    private static boolean isAllowedBundleEntry(String entryName) {
        return ALLOWED_FILE_TARGETS.contains(entryName)
                || ALLOWED_LEGAL_ENTRIES.contains(entryName)
                || ALLOWED_DIR_TARGETS.contains(entryName);
    }

    private static boolean isCompleteRuntime(Path dir, String target) throws IOException {
        if (!Files.isDirectory(dir)) return false;
        String required = switch (target) {
            case "runtime/patchright-driver" -> "package/cli.js";
            case "runtime/jre" -> "bin/java.exe";
            case "runtime/node" -> "node.exe";
            default -> throw new IOException("未知运行时目录");
        };
        Path entry = UpdatePaths.inside(dir, dir.resolve(required));
        return Files.isRegularFile(entry) && Files.size(entry) > 0;
    }

    private List<StagedComponent> detectAlreadyStagedComponents(
            String targetVersion,
            Map<String, ManifestComponent> toDownload
    ) {
        if (toDownload.isEmpty()) {
            return List.of();
        }
        Path dataRoot = runtimeProperties.resolveDataRoot();
        String safeVersion = UpdateModels.normalizeVersion(targetVersion);
        Path stagingVersionDir = resolveUpdaterDir().resolve(STAGING_DIR_NAME).resolve(safeVersion);
        if (!Files.isDirectory(stagingVersionDir)) {
            return List.of();
        }

        List<StagedComponent> ready = new ArrayList<>();
        for (Map.Entry<String, ManifestComponent> entry : toDownload.entrySet()) {
            String id = entry.getKey();
            ManifestComponent comp = entry.getValue();
            String assetName = sanitizeAssetFilename(comp.getAsset(), id);
            try {
                Path stagedFile = UpdatePaths.inside(stagingVersionDir, stagingVersionDir.resolve(assetName));
                if (!Files.isRegularFile(stagedFile) || Files.size(stagedFile) != comp.getSize()
                        || !UpdateTrustAnchor.sha256Matches(UpdateTrustAnchor.sha256Hex(stagedFile), comp.getSha256())) {
                    return List.of();
                }
                ready.add(StagedComponent.builder()
                        .id(id)
                        .kind(comp.getKind())
                        .target(comp.getTarget())
                        .stagedRelativePath(dataRoot.relativize(stagedFile).toString().replace('\\', '/'))
                        .allowedEntries(comp.getAllowedEntries() != null ? new ArrayList<>(comp.getAllowedEntries()) : new ArrayList<>())
                        .sha256(comp.getSha256().toLowerCase(Locale.ROOT))
                        .size(Files.size(stagedFile))
                        .version(comp.getVersion())
                        .build());
            } catch (IOException e) {
                return List.of();
            }
        }
        return ready;
    }

    private record ManifestSource(String manifestUrl, String signatureUrl) {}
    private record VerifiedManifest(byte[] bytes, String signature, UpdateManifest manifest) {}

    private VerifiedManifest fetchVerifiedManifest() throws IOException {
        String manifestUrl = runtimeProperties.getUpdate().getManifestUrl();
        String sigUrl = runtimeProperties.getUpdate().getManifestSigUrl();
        if (manifestUrl == null || manifestUrl.isBlank() || sigUrl == null || sigUrl.isBlank()) {
            throw new IOException("更新清单或签名地址未配置");
        }
        manifestUrl = manifestUrl.trim();
        sigUrl = sigUrl.trim();
        Set<ManifestSource> sources = new LinkedHashSet<>();
        if (manifestUrl.startsWith("https://github.com/") && sigUrl.startsWith("https://github.com/")) {
            String custom = resolveConfiguredMirrorPrefix();
            if (custom != null) sources.add(new ManifestSource(applyMirrorPrefix(custom, manifestUrl), applyMirrorPrefix(custom, sigUrl)));
            List<String> mirrors = runtimeProperties.getUpdate().getManifestMirrors();
            for (String mirror : mirrors != null ? mirrors : List.<String>of()) {
                if (mirror != null && !mirror.isBlank()) {
                    String prefix = mirror.trim();
                    sources.add(new ManifestSource(applyMirrorPrefix(prefix, manifestUrl), applyMirrorPrefix(prefix, sigUrl)));
                }
            }
        }
        sources.add(new ManifestSource(manifestUrl, sigUrl));

        IOException failure = null;
        String proxyUrl = resolveProxyUrl();
        for (ManifestSource source : sources) {
            try {
                byte[] bytes = downloader.fetchBytes(source.manifestUrl(), UpdateMirrorDownloader.MAX_MANIFEST_BYTES, proxyUrl);
                byte[] sig = downloader.fetchBytes(source.signatureUrl(), UpdateMirrorDownloader.MAX_SIGNATURE_BYTES, proxyUrl);
                String signature = new String(sig, StandardCharsets.UTF_8).trim();
                if (!UpdateTrustAnchor.verifyEd25519Base64(trustPublicKey, bytes, signature)) {
                    throw new IOException("更新清单签名不匹配");
                }
                UpdateManifest manifest = MAPPER.readValue(bytes, UpdateManifest.class);
                validateManifest(manifest);
                return new VerifiedManifest(bytes, signature, manifest);
            } catch (IOException e) {
                if (Thread.currentThread().isInterrupted()) throw e;
                failure = e;
                log.debug("跳过未能验签或校验的更新源: {}", e.getMessage());
            }
        }
        throw new IOException("各更新源均未返回有效的签名清单", failure);
    }

    private List<String> buildAssetCandidateUrls(UpdateManifest manifest, ManifestComponent comp) {
        Set<String> urls = new LinkedHashSet<>();
        String tag = UpdateModels.formatTag(manifest.getVersion());
        String asset = comp.getAsset() != null ? comp.getAsset().trim() : "";
        String customMirror = resolveConfiguredMirrorPrefix();

        if (comp.getUrl() != null && !comp.getUrl().isBlank()) {
            String explicit = comp.getUrl().trim();
            if (customMirror != null && explicit.startsWith("https://github.com/")) {
                urls.add(applyMirrorPrefix(customMirror, explicit));
            }
            urls.add(explicit);
        }

        if (manifest.getMirrors() != null && !asset.isEmpty()) {
            for (String tpl : manifest.getMirrors()) {
                if (tpl == null || tpl.isBlank()) continue;
                String resolved = tpl.trim()
                        .replace("{tag}", tag)
                        .replace("{version}", UpdateModels.normalizeVersion(manifest.getVersion()))
                        .replace("{asset}", asset);
                if (customMirror != null && resolved.startsWith("https://github.com/")) {
                    urls.add(applyMirrorPrefix(customMirror, resolved));
                }
                urls.add(resolved);
            }
        }
        if (!asset.isEmpty() && urls.isEmpty()) {
            urls.add("https://github.com/banbanzhige/zeqi/releases/download/" + tag + "/" + asset);
        }
        return new ArrayList<>(urls);
    }

    private static String applyMirrorPrefix(String prefix, String rawGithubUrl) {
        String p = prefix.endsWith("/") ? prefix : (prefix + "/");
        return p + rawGithubUrl;
    }

    private String resolveConfiguredMirrorPrefix() {
        ConfigService cs = configServiceProvider != null ? configServiceProvider.getIfAvailable() : null;
        if (cs != null) {
            String v = cs.getConfigValue("UPDATE_MIRROR_PREFIX");
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        String env = System.getenv("ZEQI_UPDATE_MIRROR_PREFIX");
        return (env != null && !env.isBlank()) ? env.trim() : null;
    }

    private String resolveProxyUrl() {
        ConfigService cs = configServiceProvider != null ? configServiceProvider.getIfAvailable() : null;
        if (cs != null) {
            String v = cs.getConfigValue("AI_PROXY");
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        String env = System.getenv("AI_PROXY");
        return (env != null && !env.isBlank()) ? env.trim() : null;
    }

    private boolean isAutoCheckConfigurable() {
        return runtimeProperties.getUpdate().isEnabled() && runtimeProperties.getUpdate().isAutoCheck();
    }

    private boolean isAutoCheckEnabled() {
        if (!isAutoCheckConfigurable()) return false;
        ConfigService cs = configServiceProvider != null ? configServiceProvider.getIfAvailable() : null;
        if (cs != null) {
            String v = cs.getConfigValue("UPDATE_AUTO_CHECK");
            if ("false".equalsIgnoreCase(v) || "0".equals(v)) {
                return false;
            }
        }
        return true;
    }

    private boolean shouldRunScheduledCheck() {
        int hours = Math.max(1, runtimeProperties.getUpdate().getCheckIntervalHours());
        Path marker = resolveUpdaterDir().resolve(LAST_CHECK_FILE);
        if (!Files.isRegularFile(marker)) {
            return true;
        }
        try {
            Instant last = Instant.parse(Files.readString(marker, StandardCharsets.UTF_8).trim());
            return Duration.between(last, Instant.now()).toHours() >= hours;
        } catch (Exception e) {
            return true;
        }
    }

    private void recordLastCheckTimestamp() {
        try {
            Path dir = UpdatePaths.checked(resolveUpdaterDir());
            Files.createDirectories(dir);
            Files.writeString(UpdatePaths.inside(dir, dir.resolve(LAST_CHECK_FILE)), Instant.now().toString(),
                    StandardCharsets.UTF_8, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException ignored) {
            // non-fatal
        }
    }

    private boolean hasPendingUpdateFor(String targetVersion) {
        Path p = resolvePendingUpdatePath();
        if (!Files.isRegularFile(p)) {
            return false;
        }
        try {
            PendingUpdateDescriptor d = MAPPER.readValue(UpdatePaths.checked(p).toFile(), PendingUpdateDescriptor.class);
            return d != null && UpdateModels.normalizeVersion(targetVersion)
                    .equals(UpdateModels.normalizeVersion(d.getTargetVersion()));
        } catch (Exception e) {
            return false;
        }
    }

    private InstalledManifest readInstalledManifest() {
        Path p = resolveUpdaterDir().resolve(INSTALLED_MANIFEST_FILE);
        if (!Files.isRegularFile(p)) {
            return null;
        }
        try {
            return MAPPER.readValue(UpdatePaths.checked(p).toFile(), InstalledManifest.class);
        } catch (Exception e) {
            log.debug("读取本地已装组件清单失败（将按磁盘文件重算）: {}", e.getMessage());
            return null;
        }
    }

    private LastUpdateOutcome readLastOutcome() {
        Path p = resolveLastOutcomePath();
        if (!Files.isRegularFile(p)) {
            return null;
        }
        try {
            LastUpdateOutcome outcome = MAPPER.readValue(UpdatePaths.checked(p).toFile(), LastUpdateOutcome.class);
            if (outcome == null || outcome.getStatus() == null) return null;
            boolean backedUp = outcome.getMessage() != null && outcome.getMessage().contains("数据库备份保存在数据目录");
            String message = switch (outcome.getStatus()) {
                case "SUCCESS" -> "择栖已更新。";
                case "ROLLED_BACK" -> "上次更新未完成，已恢复原版本。";
                case "ERROR" -> "更新未完成，请查看本机启动日志。";
                default -> null;
            };
            if (message == null) return null;
            outcome.setFromVersion(UpdateModels.isValidVersion(outcome.getFromVersion()) ? outcome.getFromVersion() : null);
            outcome.setTargetVersion(UpdateModels.isValidVersion(outcome.getTargetVersion()) ? outcome.getTargetVersion() : null);
            outcome.setMessage(backedUp ? message + " 数据库备份保存在数据目录的 backups 文件夹。" : message);
            return outcome;
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isAutoApplySupported() {
        return isPortableLayout() && runtimeProperties.getUpdate().getUpdaterProtocol() == 1
                && UpdateModels.isValidVersion(runtimeProperties.getUpdate().getShellVersion());
    }

    private boolean isPortableLayout() {
        return runtimeProperties.getResolvedRunMode() == ZeQiRuntimeProperties.RunMode.DESKTOP
                && Files.isRegularFile(resolveEffectiveWorkDir().resolve("app").resolve("zeqi.jar"));
    }

    private Path resolveEffectiveWorkDir() {
        return workDirOverride != null ? workDirOverride : runtimeProperties.resolveWorkDir();
    }

    public String resolveCurrentVersion() {
        BuildProperties bp = buildPropertiesProvider != null ? buildPropertiesProvider.getIfAvailable() : null;
        if (bp != null && bp.getVersion() != null && !bp.getVersion().isBlank()) {
            return UpdateModels.normalizeVersion(bp.getVersion());
        }
        return UpdateModels.normalizeVersion(fallbackVersion);
    }

    public String resolveShellVersion(String currentVersion) {
        String configured = runtimeProperties.getUpdate().getShellVersion();
        if (configured != null && !configured.isBlank()) {
            return UpdateModels.normalizeVersion(configured);
        }
        return UpdateModels.normalizeVersion(currentVersion);
    }

    public String resolveBusyReason() {
        if (busyReasonSupplierOverride != null) {
            return busyReasonSupplierOverride.get();
        }
        PlatformMonitorCoordinator coordinator = monitorCoordinatorProvider != null
                ? monitorCoordinatorProvider.getIfAvailable()
                : null;
        if (coordinator != null && coordinator.getActiveBrowserPlatform() != null) {
            return "当前正在执行招聘平台采集任务（" + coordinator.getActiveBrowserPlatform() + "），请等待完成或先停止后再应用更新";
        }
        BossJobService boss = bossJobServiceProvider != null ? bossJobServiceProvider.getIfAvailable() : null;
        if (boss != null && boss.isRunning()) return "Boss 直聘采集任务正在运行中，请先停止或等待完成后再更新";
        LiepinJobService liepin = liepinJobServiceProvider != null ? liepinJobServiceProvider.getIfAvailable() : null;
        if (liepin != null && liepin.isRunning()) return "猎聘采集任务正在运行中，请先停止或等待完成后再更新";
        ZhilianJobService zhilian = zhilianJobServiceProvider != null ? zhilianJobServiceProvider.getIfAvailable() : null;
        if (zhilian != null && zhilian.isRunning()) return "智联招聘采集任务正在运行中，请先停止或等待完成后再更新";
        Job51JobService job51 = job51JobServiceProvider != null ? job51JobServiceProvider.getIfAvailable() : null;
        if (job51 != null && job51.isRunning()) return "51job 采集任务正在运行中，请先停止或等待完成后再更新";

        JobAnalysisQueueService aiQueue = aiQueueServiceProvider != null ? aiQueueServiceProvider.getIfAvailable() : null;
        if (aiQueue != null) {
            var summary = aiQueue.getQueueSummary();
            if (summary != null && summary.getRunning() > 0) {
                return "当前有 " + summary.getRunning() + " 个 AI 深度研判任务正在分析中，请稍候完成后再重启更新";
            }
        }
        return null;
    }

    private UpdateStatusDto buildStatusDtoLocked() {
        String curVer = resolveCurrentVersion();
        String shellVer = resolveShellVersion(curVer);
        boolean available = latestManifest != null
                && UpdateModels.compareVersions(latestManifest.getVersion(), curVer) > 0;
        int pct = 0;
        if (state == UpdateState.READY_TO_APPLY || state == UpdateState.SCHEDULED_NEXT_BOOT || state == UpdateState.APPLYING) {
            pct = 100;
        } else if (totalDownloadBytes > 0 && downloadedBytes > 0) {
            pct = (int) Math.min(99, (downloadedBytes * 100L) / totalDownloadBytes);
        }

        return UpdateStatusDto.builder()
                .state(state.name())
                .autoApplySupported(isAutoApplySupported())
                .runMode(runtimeProperties.getResolvedRunMode().name())
                .currentVersion(curVer)
                .shellVersion(shellVer)
                .latestVersion(latestManifest != null ? latestManifest.getVersion() : null)
                .updateAvailable(available)
                .shellUpgradeRequired(shellUpgradeRequired)
                .shellUpgradeOptional(shellUpgradeOptional)
                .minShellVersion(latestManifest != null ? latestManifest.getMinShellVersion() : null)
                .publishedAt(latestManifest != null ? latestManifest.getPublishedAt() : null)
                .releasePageUrl(latestManifest != null ? latestManifest.getReleasePageUrl() : null)
                .fullPackageUrl(latestManifest != null ? latestManifest.getFullPackageUrl() : null)
                .highlights(latestManifest != null && latestManifest.getHighlights() != null
                        ? new ArrayList<>(latestManifest.getHighlights())
                        : new ArrayList<>())
                .changedComponents(new ArrayList<>(changedComponents))
                .totalDownloadBytes(totalDownloadBytes)
                .downloadedBytes(downloadedBytes)
                .progressPercent(pct)
                .currentFile(currentFile)
                .checkedAt(checkedAt)
                .errorMessage(errorMessage)
                .busyReason(resolveBusyReason())
                .autoCheckEnabled(isAutoCheckEnabled())
                .autoCheckConfigurable(isAutoCheckConfigurable())
                .revision(++statusRevision)
                .serverStartedAt(serverStartedAt)
                .lastOutcome(readLastOutcome())
                .build();
    }

    private Path resolveUpdaterDir() {
        return runtimeProperties.resolveDataRoot().resolve(UPDATER_DIR_NAME);
    }

    private Path resolvePendingUpdatePath() {
        return resolveUpdaterDir().resolve(PENDING_UPDATE_FILE);
    }

    private Path resolveLastOutcomePath() {
        return resolveUpdaterDir().resolve(LAST_OUTCOME_FILE);
    }

    private static String sanitizeAssetFilename(String asset, String fallbackId) {
        String raw = (asset != null && !asset.isBlank()) ? asset.trim() : (fallbackId + ".bin");
        String leaf = Path.of(raw).getFileName().toString();
        return leaf.replaceAll("[^0-9A-Za-z._-]", "_");
    }

    private static void writeJsonAtomically(Path target, Object value) throws IOException {
        UpdatePaths.checked(target);
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), ".update-", ".tmp");
        try {
            Files.write(tmp, MAPPER.writeValueAsBytes(value), LinkOption.NOFOLLOW_LINKS);
            forceFile(tmp);
            Files.move(UpdatePaths.checked(tmp), UpdatePaths.checked(target),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(UpdatePaths.checked(tmp));
        }
    }

    private static void forceFile(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(UpdatePaths.checked(file), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private static long safeLastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    public static class BusyTaskException extends IllegalStateException {
        public BusyTaskException(String message) {
            super(message);
        }
    }
}
