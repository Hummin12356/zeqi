package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.dto.ScoringModels;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Phase 5：跨平台定时监控调度协调器与公共骨架工具。
 * <p>
 * 负责：
 * 1. 全局浏览器抓取互斥协调（同一时刻最多允许 1 个平台执行自动抓岗，避免多平台定时任务并发抢占浏览器与 SQLite 写锁）；
 * 2. 提供统一的静默时段判定与 ±15% 随机抖动间隔计算，供 Boss / 智联 / 猎聘 / 51job 监控调度器复用。
 */
@Slf4j
@Component
public class PlatformMonitorCoordinator {

    private static final DateTimeFormatter HHMM_FMT = DateTimeFormatter.ofPattern("H:mm");
    private final AtomicReference<String> activeBrowserPlatform = new AtomicReference<>(null);
    private final AtomicReference<ActiveTrackInfo> activeTrackInfo = new AtomicReference<>(null);
    private boolean maintenanceFrozen;
    private boolean browserMaintenanceLocked;
    private int foregroundBrowserOperations;
    private int activeAnalysisTasks;

    public record ActiveTrackInfo(String platform, Long trackId, String trackName) {}

    /**
     * 尝试占用全局自动化抓取槽位。
     *
     * @param platform 平台标识（boss / zhilian / liepin / job51）
     * @return true 表示成功占用；false 表示另一平台正在执行抓岗任务
     */
    public synchronized boolean tryAcquireBrowserSlot(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        return !maintenanceFrozen && !browserMaintenanceLocked && activeBrowserPlatform.compareAndSet(null, p);
    }

    /**
     * 浏览器维护锁（例如切换内核/代理安全重启或主动体检）：仅与浏览器抓取槽位互斥，不阻塞 AI 分析任务。
     */
    public synchronized boolean tryAcquireBrowserMaintenanceLock() {
        if (maintenanceFrozen || browserMaintenanceLocked || activeBrowserPlatform.get() != null
                || foregroundBrowserOperations != 0) {
            return false;
        }
        browserMaintenanceLocked = true;
        return true;
    }

    public synchronized void releaseBrowserMaintenanceLock() {
        browserMaintenanceLocked = false;
    }

    public synchronized boolean isBrowserMaintenanceLocked() {
        return browserMaintenanceLocked;
    }

    /** 手动登录与打开原页可与采集共存，并在操作结束前阻止浏览器维护。 */
    public synchronized boolean tryBeginForegroundBrowserOperation() {
        if (maintenanceFrozen || browserMaintenanceLocked) {
            return false;
        }
        foregroundBrowserOperations++;
        return true;
    }

    public synchronized void endForegroundBrowserOperation() {
        foregroundBrowserOperations--;
    }

    public synchronized boolean tryAcquireAnalysisSlot() {
        if (maintenanceFrozen) return false;
        activeAnalysisTasks++;
        return true;
    }

    public synchronized void releaseAnalysisSlot() {
        activeAnalysisTasks--;
    }

    public synchronized boolean tryFreezeMaintenance() {
        if (maintenanceFrozen || browserMaintenanceLocked || activeBrowserPlatform.get() != null
                || foregroundBrowserOperations != 0 || activeAnalysisTasks != 0) return false;
        maintenanceFrozen = true;
        return true;
    }

    public synchronized boolean isMaintenanceFrozen() {
        return maintenanceFrozen;
    }

    public synchronized void unfreezeMaintenance() {
        maintenanceFrozen = false;
    }

    /**
     * 更新当前占用槽位正在轮转执行的求职岗位（供首页与平台顶栏展示实时轮转进度）。
     */
    public void setActiveTrack(String platform, Long trackId, String trackName) {
        String p = ScoringModels.normalizePlatform(platform);
        if (p.equals(activeBrowserPlatform.get())) {
            activeTrackInfo.set(trackId != null ? new ActiveTrackInfo(p, trackId, trackName) : null);
        }
    }

    public ActiveTrackInfo getActiveTrackInfo() {
        String current = activeBrowserPlatform.get();
        ActiveTrackInfo info = activeTrackInfo.get();
        if (current == null || info == null || !current.equals(info.platform())) {
            return null;
        }
        return info;
    }

    /**
     * 释放当前平台占用的自动化抓取槽位。
     */
    public synchronized void releaseBrowserSlot(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        activeTrackInfo.updateAndGet(track -> track != null && p.equals(track.platform()) ? null : track);
        activeBrowserPlatform.compareAndSet(p, null);
    }

    /**
     * 返回当前正在占用自动化抓取槽位的平台名（空闲时返回 null）。
     */
    public String getActiveBrowserPlatform() {
        return activeBrowserPlatform.get();
    }

    public boolean isAnotherPlatformRunning(String platform) {
        String current = activeBrowserPlatform.get();
        if (current == null) return false;
        return !current.equals(ScoringModels.normalizePlatform(platform));
    }

    public Map<String, Object> getCoordinatorSnapshot() {
        Map<String, Object> snap = new LinkedHashMap<>();
        String active = activeBrowserPlatform.get();
        ActiveTrackInfo track = getActiveTrackInfo();
        snap.put("busy", active != null);
        snap.put("activePlatform", active);
        snap.put("activePlatformLabel", active != null ? ScoringModels.platformLabel(active) : null);
        snap.put("activeTrackId", track != null ? track.trackId() : null);
        snap.put("activeTrackName", track != null ? track.trackName() : null);
        return snap;
    }

    /**
     * 判断当前时间是否处于允许监控运行的活跃时段（格式 HH:mm-HH:mm，支持跨午夜及常见全角/波浪/短破折号分隔符）。
     * 非空但格式无效的时段字符串按安全静默（false）处理，避免误放行全天自动执行。
     */
    public static boolean isWithinActiveHours(String range, LocalTime now) {
        if (range == null || range.isBlank() || now == null) return true;
        String normalized = range.trim()
                .replace('：', ':')
                .replace('–', '-')
                .replace('—', '-')
                .replace('－', '-')
                .replace('～', '-')
                .replace('~', '-')
                .replace("至", "-");
        String[] parts = normalized.split("-");
        if (parts.length != 2) {
            log.warn("无法解析活跃时段配置 '{}'，保守视为静默时段", range);
            return false;
        }
        try {
            LocalTime start = LocalTime.parse(parts[0].trim(), HHMM_FMT);
            LocalTime end = LocalTime.parse(parts[1].trim(), HHMM_FMT);
            if (!start.isAfter(end)) {
                return !now.isBefore(start) && !now.isAfter(end);
            }
            return !now.isBefore(start) || !now.isAfter(end);
        } catch (Exception e) {
            log.warn("活跃时段配置 '{}' 格式非法（{}），保守视为静默时段", range, e.getMessage());
            return false;
        }
    }

    /**
     * 计算带 ±15% 随机抖动的下一次监控触发时间（最低 5 分钟）。
     */
    public static LocalDateTime computeNextJitteredRun(LocalDateTime now, Integer intervalMinutes) {
        int base = intervalMinutes != null && intervalMinutes >= 5 ? intervalMinutes : 30;
        double jitter = ThreadLocalRandom.current().nextDouble(0.85, 1.15);
        long delaySeconds = Math.max(300L, Math.round(base * 60.0 * jitter));
        return (now != null ? now : LocalDateTime.now()).plusSeconds(delaySeconds);
    }
}
