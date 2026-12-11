"use client"

import { memo, useCallback, useEffect, useLayoutEffect, useRef, useState } from "react"
import { createSSEWithBackoff } from "@/lib/sse"
import { API_BASE } from "@/lib/api"
import { getPlatformDescriptor, type PlatformId } from "@/lib/platforms"
import { Button } from "@/components/ui/button"
import { Tooltip } from "@/components/ui/tooltip"
import {
  AlertTriangle,
  CheckCircle2,
  ChevronDown,
  Clock,
  History,
  Loader2,
  Radar,
  Terminal,
} from "lucide-react"

export interface RunHistoryItem {
  mode: string
  triggerSource: string
  status: string
  startedAt: string
  finishedAt: string
  durationSeconds: number
  scannedCount: number
  newJobCount: number
  qualifiedNewJobCount: number
  deliveredCount: number
  summaryMessage: string
}

export interface MonitorStatus {
  monitorEnabled: boolean
  autoGreet: boolean
  isRunning: boolean
  stopping?: boolean
  currentTaskMode?: string
  currentTriggerSource?: string
  currentStartedAt?: string | null
  runningSeconds?: number
  currentProgressMessage?: string | null
  currentProgressCurrent?: number | null
  currentProgressTotal?: number | null
  isLoggedIn: boolean
  bossLoginChecked?: boolean
  bossSavedSession?: boolean
  browserRunning?: boolean
  pausedByRisk: boolean
  pauseReason?: string | null
  riskVerifyUrl?: string | null
  pausedByWaterline?: boolean
  pendingQueueCount?: number
  waterlineLimit?: number
  waterlineResumeAt?: number
  lastScanAt?: string | null
  nextScanAt?: string | null
  lastScannedCount: number
  lastNewJobCount: number
  lastQualifiedNewJobCount: number
  lastDeliveredCount: number
  lastMessage?: string | null
  lastRun?: RunHistoryItem | null
  recentRuns?: RunHistoryItem[]
  todayDeliveredCount: number
  todayDetailFetchCount?: number
  todayDetailRemaining?: number
  inRiskCooldown?: boolean
  dailyGreetLimit: number
  monitorMaxScan?: number
  fullMaxScan?: number
  monitorDetailClickLimit?: number
  fullDetailClickLimit?: number
  effectiveMonitorDetailClickLimit?: number
  effectiveFullDetailClickLimit?: number
  fullRefreshExisting?: boolean
  monitorDailyDetailLimit?: number
  monitorDetailCooldownHours?: number
  monitorRescanGrades?: string[]
  monitorPreferLatestSort?: boolean
  activeHours?: string
  intervalMinutes?: number
  activeTrackId?: number | null
  activeTrackName?: string | null
  activeTrackIndex?: number | null
  totalActiveTracks?: number | null
  plannedTrackNames?: string[]
}

interface LiveLogEntry {
  id: number
  time: string
  type: string
  message: string
}

function formatDuration(sec: number): string {
  const s = Math.max(0, Math.floor(sec))
  const m = Math.floor(s / 60)
  const r = s % 60
  if (m >= 60) {
    const h = Math.floor(m / 60)
    const rm = m % 60
    return `${h}小时${rm}分${r}秒`
  }
  if (m > 0) return `${m}分${String(r).padStart(2, "0")}秒`
  return `${r}秒`
}

function formatClockElapsed(sec: number): string {
  const s = Math.max(0, Math.floor(sec))
  const m = Math.floor(s / 60)
  const r = s % 60
  return `${String(m).padStart(2, "0")}:${String(r).padStart(2, "0")}`
}

function formatModeLabel(mode?: string, autoGreet?: boolean): string {
  if (mode === "MONITOR_SCAN") return "增量快扫"
  if (mode === "FULL_DELIVERY") return autoGreet ? "深度投递" : "深度建库"
  if (mode === "SINGLE_DELIVER") return "单条打招呼"
  return "采集任务"
}

function formatTimeShort(dt?: string | null): string {
  if (!dt) return "-"
  return dt.length >= 19 ? dt.slice(11, 19) : dt
}

function formatTimeHHMM(dt?: string | null): string {
  if (!dt) return "-"
  return dt.length >= 16 ? dt.slice(11, 16) : dt
}

function extractTrackScope(summary?: string | null): string | null {
  if (!summary) return null
  const match = summary.match(/岗位：([^）·]+)/)
  return match ? match[1].trim() : null
}

function statusBadge(status: string) {
  switch (status) {
    case "COMPLETED":
      return { text: "已完成", cls: "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300" }
    case "STOPPED":
      return { text: "已手动停止", cls: "bg-slate-500/15 text-slate-700 dark:text-slate-300" }
    case "LOGIN_EXPIRED":
      return { text: "登录已失效", cls: "bg-amber-500/15 text-amber-700 dark:text-amber-300" }
    case "RISK_PAUSED":
      return { text: "安全验证暂停", cls: "bg-amber-500/15 text-amber-700 dark:text-amber-300" }
    default:
      return { text: "异常结束", cls: "bg-red-500/15 text-red-700 dark:text-red-300" }
  }
}

interface BossMissionControlBarProps {
  platform?: PlatformId
  refreshTrigger: number
  /** 外部顶栏已点击停止但后端尚在安全收尾时的过渡态 */
  stopping?: boolean
  /** 后端尚未回报具体轨道时的兜底启用岗位名列表 */
  fallbackTrackNames?: string[]
  runningHint?: boolean
  onStatusSync?: (status: MonitorStatus, requestStartedAt: number, snapshotChanged: boolean) => void
  onTaskCompleted?: (lastRun: RunHistoryItem | null) => void
  onResumeScan: () => void
  onOpenLogin?: () => void
  onOpenScheduleConfig: () => void
  /** 方案 A 极简模式：空闲态不渲染常驻待命条（0 占位），仅运行中/风控暂停或外部触发查看记录时展开 */
  hideIdleBar?: boolean
  /** 递增信号：外部顶栏「记录」按钮点击时切换历史记录/日志面板 */
  historyToggleSignal?: number
  /** 向父顶栏同步执行记录条数与日志条数（仅数量变化时触发） */
  onMetaSync?: (meta: { recentRunCount: number; liveLogCount: number }) => void
}

const BossMissionControlBar = memo(function BossMissionControlBar({
  platform = "boss",
  refreshTrigger,
  stopping = false,
  runningHint = false,
  fallbackTrackNames = [],
  onStatusSync,
  onTaskCompleted,
  onResumeScan,
  onOpenLogin,
  onOpenScheduleConfig,
  hideIdleBar = false,
  historyToggleSignal = 0,
  onMetaSync,
}: BossMissionControlBarProps) {
  const platformDesc = getPlatformDescriptor(platform)
  const [status, setStatus] = useState<MonitorStatus | null>(null)
  const [elapsedSeconds, setElapsedSeconds] = useState<number>(0)
  const [liveMessage, setLiveMessage] = useState<string>("")
  const [liveCurrent, setLiveCurrent] = useState<number | null>(null)
  const [liveTotal, setLiveTotal] = useState<number | null>(null)
  const [liveLogs, setLiveLogs] = useState<LiveLogEntry[]>([])
  const [showLogs, setShowLogs] = useState(false)
  const [showHistory, setShowHistory] = useState(false)
  const [lastHistorySignal, setLastHistorySignal] = useState(historyToggleSignal)

  const lastJsonRef = useRef<string>("")
  const latestPlatformRef = useRef(platform)
  const lastAppliedRequestRef = useRef(-Infinity)
  const statusInFlightRef = useRef(false)
  const prevRunningRef = useRef<boolean | null>(null)
  const previousRunKeyRef = useRef<string | null>(null)
  const logSeqRef = useRef<number>(0)
  const logContainerRef = useRef<HTMLDivElement | null>(null)
  const onStatusSyncRef = useRef(onStatusSync)
  const onTaskCompletedRef = useRef(onTaskCompleted)
  const onMetaSyncRef = useRef(onMetaSync)

  // 外部顶栏「记录」按钮切换历史记录面板
  if (historyToggleSignal !== lastHistorySignal) {
    const next = !showHistory
    setLastHistorySignal(historyToggleSignal)
    setShowHistory(next)
    if (next) setShowLogs(false)
  }

  useLayoutEffect(() => {
    latestPlatformRef.current = platform
    onStatusSyncRef.current = onStatusSync
    onTaskCompletedRef.current = onTaskCompleted
    onMetaSyncRef.current = onMetaSync
  }, [platform, onStatusSync, onTaskCompleted, onMetaSync])

  const fetchStatus = useCallback((signal?: AbortSignal) => {
    const requestStartedAt = performance.now()
    return fetch(`${API_BASE}/api/${platformDesc.apiPrefix}/monitor/status`, { signal }).then(async (res) => {
      if (!res.ok) return
      const text = await res.text()
      const data: MonitorStatus = JSON.parse(text)
      if (signal?.aborted || platform !== latestPlatformRef.current || requestStartedAt < lastAppliedRequestRef.current) return
      lastAppliedRequestRef.current = requestStartedAt
      const runningNow = Boolean(data.isRunning)

      // 忽略 runningSeconds 每秒抖动，避免空闲态无意义重渲染
      const stableSnapshot = JSON.stringify({ ...data, runningSeconds: runningNow ? data.runningSeconds : 0 })
      const changed = stableSnapshot !== lastJsonRef.current
      if (changed) {
        lastJsonRef.current = stableSnapshot
        setStatus(data)
      }
      onStatusSyncRef.current?.(data, requestStartedAt, changed)

      const previousRunning = prevRunningRef.current
      if (runningNow) {
        setElapsedSeconds(data.runningSeconds ?? 0)
        if (data.currentProgressMessage) {
          setLiveMessage((prev) => {
            if (!prev || previousRunning !== true) return data.currentProgressMessage || ""
            if (data.stopping && !prev.includes("停止")) return data.currentProgressMessage || prev
            return prev
          })
        } else if (previousRunning !== true) {
          setLiveMessage("")
        }
        if (data.currentProgressCurrent != null && data.currentProgressTotal != null) {
          setLiveCurrent(data.currentProgressCurrent)
          setLiveTotal(data.currentProgressTotal)
        }
      }

      const runKey = data.lastRun ? JSON.stringify(data.lastRun) : null
      const completedRunChanged = runKey !== null && runKey !== previousRunKeyRef.current
      previousRunKeyRef.current = runKey
      prevRunningRef.current = runningNow
      if (completedRunChanged || (previousRunning === true && !runningNow)) {
        if (!runningNow) {
          setLiveCurrent(null)
          setLiveTotal(null)
        }
        // 短任务可能在两次轮询之间结束，完成记录也需要触发数据刷新。
        onTaskCompletedRef.current?.(data.lastRun ?? null)
      }
    }).catch((e) => {
      if (!signal?.aborted) console.debug(`fetch ${platform} monitor status failed:`, e)
    })
  }, [platform, platformDesc.apiPrefix])

  // 初始拉取 + 外部主动触发（点击开始/停止/保存后立即同步）
  useEffect(() => {
    const controller = new AbortController()
    void fetchStatus(controller.signal)
    return () => controller.abort()
  }, [fetchStatus, refreshTrigger])

  // 定时兜底轮询：停止中 1s 一次以最快收敛，运行中 4s 一次，空闲 20s 一次（防并发堆叠 + JSON diff 保护）
  const isRunning = Boolean(status?.isRunning)
  const isStopping = isRunning && Boolean(stopping || status?.stopping)
  useEffect(() => {
    const intervalMs = isStopping || stopping ? 1000 : isRunning ? 4000 : runningHint ? 1200 : 20_000
    const controller = new AbortController()
    const timer = setInterval(() => {
      if (statusInFlightRef.current) return
      statusInFlightRef.current = true
      void fetchStatus(controller.signal).finally(() => {
        statusInFlightRef.current = false
      })
    }, intervalMs)
    return () => {
      controller.abort()
      clearInterval(timer)
      statusInFlightRef.current = false
    }
  }, [fetchStatus, isRunning, isStopping, runningHint, stopping])

  // 仅在运行中启动 1 秒计时器，完全隔离在本组件内，绝不触发图表或列表重渲染
  useEffect(() => {
    if (!isRunning) return
    const tick = setInterval(() => {
      setElapsedSeconds((prev) => prev + 1)
    }, 1000)
    return () => clearInterval(tick)
  }, [isRunning])

  // 按需直连 /api/${platformDesc.apiPrefix}/stream SSE：仅任务运行/启动/停止中才占用连接槽，空闲页释放给导航与资源加载
  const needProgressStream = isRunning || runningHint || stopping
  useEffect(() => {
    if (!needProgressStream) return
    if (typeof window === "undefined" || typeof EventSource === "undefined") return
    const client = createSSEWithBackoff(`${API_BASE}/api/${platformDesc.apiPrefix}/stream`, {
      listeners: [
        {
          name: "progress",
          handler: (event) => {
            try {
              const pm = JSON.parse(event.data) as {
                type?: string
                message?: string
                current?: number | null
                total?: number | null
                timestamp?: number
              }
              const msg = (pm.message || "").trim()
              if (!msg) return
              const now = pm.timestamp ? new Date(pm.timestamp) : new Date()
              const timeStr = `${String(now.getHours()).padStart(2, "0")}:${String(now.getMinutes()).padStart(2, "0")}:${String(now.getSeconds()).padStart(2, "0")}`
              const entry: LiveLogEntry = {
                id: ++logSeqRef.current,
                time: timeStr,
                type: pm.type || "info",
                message: msg,
              }
              setLiveLogs((prev) => {
                // 新任务第一条消息时重置旧日志，保持本轮日志清爽
                const reset =
                  msg.includes("检查浏览器状态") ||
                  msg.startsWith("开始增量快扫") ||
                  msg.startsWith("开始全量") ||
                  msg.startsWith("开始深度")
                const base = reset ? [] : prev
                const next = [...base, entry]
                return next.length > 120 ? next.slice(next.length - 120) : next
              })
              setLiveMessage(msg)
              if (pm.current != null && pm.total != null) {
                setLiveCurrent(pm.current)
                setLiveTotal(pm.total)
              }

              const isTerminal =
                pm.type === "success" ||
                pm.type === "error" ||
                pm.type === "login_expired" ||
                msg.includes("任务已手动停止") ||
                msg.includes("遇安全验证暂停") ||
                msg.includes("遇访问验证暂停")
              if (isTerminal) {
                setTimeout(() => fetchStatus(), 250)
              } else if (prevRunningRef.current !== true) {
                // 例如定时监控在后台启动时，立刻同步运行态
                fetchStatus()
              }
            } catch (e) {
              console.debug("parse boss progress SSE failed:", e)
            }
          },
        },
        { name: "ping", handler: () => {} },
        { name: "connected", handler: () => {} },
      ],
    })
    return () => client.close()
  }, [fetchStatus, needProgressStream, platformDesc.apiPrefix])

  // 实时日志展开时自动滚到底部
  useEffect(() => {
    if (showLogs && logContainerRef.current) {
      logContainerRef.current.scrollTop = logContainerRef.current.scrollHeight
    }
  }, [liveLogs, showLogs])

  const lastRun = status?.lastRun ?? null
  const recentRuns = status?.recentRuns ?? []

  // 仅在记录数或日志数变化时同步给父顶栏，避免无意义重渲染
  useEffect(() => {
    onMetaSyncRef.current?.({
      recentRunCount: recentRuns.length,
      liveLogCount: liveLogs.length,
    })
  }, [recentRuns.length, liveLogs.length])

  const pct =
    liveCurrent != null && liveTotal != null && liveTotal > 0
      ? Math.min(100, Math.round((liveCurrent / liveTotal) * 100))
      : null

  const showLoginExpiredBanner =
    !isRunning &&
    !status?.pausedByRisk &&
    status?.isLoggedIn === false &&
    lastRun?.status === "LOGIN_EXPIRED"

  const hasVisibleContent =
    isRunning ||
    Boolean(status?.pausedByRisk) ||
    showLoginExpiredBanner ||
    !hideIdleBar ||
    showLogs ||
    showHistory

  if (!hasVisibleContent) {
    return null
  }

  return (
    <div className="space-y-2">
      {/* 风控暂停提示 */}
      {status?.pausedByRisk && !isRunning && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3.5 py-2 text-xs text-amber-800 dark:text-amber-300">
          <div className="flex items-center gap-2 min-w-0">
            <AlertTriangle className="h-4 w-4 shrink-0" />
            <span className="truncate">
              {status.pauseReason || `监控已因 ${platformDesc.shortLabel} 安全验证自动暂停，请在受控 Chrome 完成滑块后恢复。`}
            </span>
          </div>
          <Button
            type="button"
            size="sm"
            variant="outline"
            onClick={onResumeScan}
            className="h-7 px-2.5 text-xs border-amber-500/50 text-amber-800 dark:text-amber-200 hover:bg-amber-500/20 shrink-0"
          >
            完成验证 · 立即恢复快扫
          </Button>
        </div>
      )}

      {/* 登录态失效提示（最近一轮任务因掉线中止且当前仍未重新登录时常驻提醒，重新登录后自动消失） */}
      {showLoginExpiredBanner && (
        <div
          role="alert"
          className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3.5 py-2 text-xs text-amber-800 dark:text-amber-300"
        >
          <div className="flex items-center gap-2 min-w-0">
            <AlertTriangle className="h-4 w-4 shrink-0" />
            <span className="truncate">
              {lastRun?.summaryMessage || `${platformDesc.displayName} 登录态已失效，请重新登录后再启动采集。`}
            </span>
          </div>
          {onOpenLogin && (
            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={onOpenLogin}
              className="h-7 px-2.5 text-xs border-amber-500/50 text-amber-800 dark:text-amber-200 hover:bg-amber-500/20 shrink-0"
            >
              去登录 {platformDesc.shortLabel}
            </Button>
          )}
        </div>
      )}

      {/* 主控制状态条（hideIdleBar 模式下空闲态完全静默 0 占位；停止键统一收敛在顶栏，避免双停止键冲突） */}
      {isRunning ? (
        <div
          className={`overflow-hidden rounded-xl border bg-white dark:bg-[#171d29] shadow-[0_1px_2px_rgba(15,23,42,0.06),0_4px_12px_rgba(15,23,42,0.03)] dark:shadow-[0_2px_8px_rgba(0,0,0,0.35)] transition-colors ${
            isStopping ? "border-amber-500/50" : "border-[#00BEBD]/40"
          }`}
        >
          {/* 顶部进度细条 */}
          <div className={`h-1 w-full overflow-hidden ${isStopping ? "bg-amber-500/15" : "bg-[#00BEBD]/15"}`}>
            {pct != null && !isStopping ? (
              <div
                className="h-full bg-gradient-to-r from-[#00BEBD] to-sky-500 transition-all duration-300"
                style={{ width: `${pct}%` }}
              />
            ) : (
              <div
                className={`h-full w-1/3 animate-pulse ${
                  isStopping
                    ? "bg-gradient-to-r from-amber-400 to-orange-500"
                    : "bg-gradient-to-r from-[#00BEBD] to-sky-500"
                }`}
              />
            )}
          </div>

          <div className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2 text-xs">
            <div className="flex flex-wrap items-center gap-2 min-w-0 flex-1">
              {isStopping ? (
                <span className="inline-flex items-center gap-1.5 rounded-full bg-amber-500/15 text-amber-700 dark:text-amber-300 px-2.5 py-0.5 font-semibold shrink-0">
                  <Loader2 className="h-3 w-3 animate-spin" />
                  正在停止…
                </span>
              ) : (
                <span className="inline-flex items-center gap-1.5 rounded-full bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf] px-2.5 py-0.5 font-semibold shrink-0">
                  <span className="h-2 w-2 rounded-full bg-[#00BEBD] animate-ping" />
                  {formatModeLabel(status?.currentTaskMode, status?.autoGreet)}中
                  {status?.currentTriggerSource === "SCHEDULED" && "（定时）"}
                </span>
              )}

              {(() => {
                const isScanTask = status?.currentTaskMode !== "SINGLE_DELIVER"
                const planned =
                  status?.plannedTrackNames && status.plannedTrackNames.length > 0
                    ? status.plannedTrackNames
                    : isScanTask
                    ? fallbackTrackNames
                    : []
                const activeName = status?.activeTrackName || planned[0] || null
                const totalTracks = status?.totalActiveTracks ?? (planned.length > 0 ? planned.length : null)
                const trackIdx = status?.activeTrackIndex ?? (activeName ? 1 : null)
                if (!activeName) return null
                const remaining =
                  totalTracks && totalTracks > 1 && trackIdx && planned.length > trackIdx
                    ? planned.slice(trackIdx)
                    : []
                const trackTooltip =
                  remaining.length > 0
                    ? `当前正在扫描「${activeName}」（第 ${trackIdx}/${totalTracks} 轨），后续待扫：${remaining.join("、")}`
                    : `当前正在扫描求职岗位「${activeName}」`
                return (
                  <Tooltip content={trackTooltip}>
                    <span className="inline-flex items-center gap-1.5 rounded-full border border-teal-500/35 bg-teal-500/10 text-teal-800 dark:text-teal-200 px-2.5 py-0.5 font-semibold shrink-0 max-w-[260px]">
                      <Radar className={`h-3 w-3 shrink-0 ${isStopping ? "" : "animate-spin"}`} />
                      <span className="truncate">
                        {totalTracks && totalTracks > 1 && trackIdx
                          ? `第 ${trackIdx}/${totalTracks} 轨 · ${activeName}`
                          : `正在扫描：${activeName}`}
                      </span>
                      {remaining.length > 0 && (
                        <span className="text-[10.5px] font-normal text-teal-700/80 dark:text-teal-300/80 shrink-0 hidden sm:inline">
                          · 待扫 {remaining.length} 轨
                        </span>
                      )}
                    </span>
                  </Tooltip>
                )
              })()}

              <span className="inline-flex items-center gap-1 text-muted-foreground tabular-nums shrink-0">
                <Clock className="h-3.5 w-3.5" />
                {status?.currentStartedAt ? `${formatTimeShort(status.currentStartedAt)} 开始` : "刚启动"}
                {" · 已耗时 "}
                <strong className="text-foreground">{formatClockElapsed(elapsedSeconds)}</strong>
              </span>

              {pct != null && (
                <span className="rounded bg-blue-500/15 text-blue-700 dark:text-blue-300 px-1.5 py-0.5 font-semibold tabular-nums shrink-0">
                  {liveCurrent} / {liveTotal} ({pct}%)
                </span>
              )}

              <Tooltip content={liveMessage || undefined}>
                <span className="truncate text-slate-700 dark:text-slate-200 min-w-0">
                  {isStopping
                    ? liveMessage && liveMessage.includes("停止")
                      ? liveMessage
                      : "收到停止指令，正在安全中止当前步骤..."
                    : liveMessage || status?.currentProgressMessage || "正在执行中..."}
                </span>
              </Tooltip>
            </div>

            <div className="flex items-center gap-1.5 shrink-0">
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => {
                  setShowLogs((v) => !v)
                  setShowHistory(false)
                }}
                className="h-7 px-2.5 text-xs"
              >
                <Terminal className="mr-1 h-3.5 w-3.5" />
                实时日志 ({liveLogs.length})
                <ChevronDown className={`ml-0.5 h-3 w-3 transition-transform ${showLogs ? "rotate-180" : ""}`} />
              </Button>
            </div>
          </div>
        </div>
      ) : !hideIdleBar ? (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] px-3.5 py-2 text-xs shadow-[0_1px_2px_rgba(15,23,42,0.05)]">
          <div className="flex flex-wrap items-center gap-x-3 gap-y-1 min-w-0">
            <span className="inline-flex items-center gap-1.5 font-medium text-slate-700 dark:text-slate-200 shrink-0">
              {lastRun?.status === "COMPLETED" ? (
                <CheckCircle2 className="h-3.5 w-3.5 text-emerald-500" />
              ) : (
                <span className="h-2 w-2 rounded-full bg-slate-400" />
              )}
              {lastRun ? "空闲" : "待命"}
            </span>

            <span className="text-slate-300 dark:text-white/20">|</span>

            {lastRun ? (
              <span className="text-muted-foreground flex flex-wrap items-center gap-x-1.5 gap-y-0.5">
                <span>
                  上次 <strong className="text-foreground font-medium">{formatModeLabel(lastRun.mode, status?.autoGreet)}</strong>
                  {lastRun.triggerSource === "SCHEDULED" ? "(定时)" : ""}
                </span>
                <span className="tabular-nums">
                  {formatTimeHHMM(lastRun.startedAt)}→{formatTimeHHMM(lastRun.finishedAt)}
                </span>
                <span className="tabular-nums">（耗时 {formatDuration(lastRun.durationSeconds)}）</span>
                <span>·</span>
                <span className="tabular-nums text-foreground">
                  扫 {lastRun.scannedCount} / 新 {lastRun.newJobCount} / 投 {lastRun.deliveredCount}
                </span>
                {lastRun.status !== "COMPLETED" && (
                  <span className={`rounded px-1.5 py-0.5 text-[10.5px] font-medium ${statusBadge(lastRun.status).cls}`}>
                    {statusBadge(lastRun.status).text}
                  </span>
                )}
              </span>
            ) : (
              <span className="text-muted-foreground">
                本次启动后尚未执行扫描 · 点右上角「增量快扫」快速刷新最新岗位
              </span>
            )}

            <span className="text-slate-300 dark:text-white/20 hidden md:inline">|</span>

            <Tooltip content="前往平台配置调整定时监控与自动打招呼开关">
              <button
                type="button"
                onClick={onOpenScheduleConfig}
                className="inline-flex items-center gap-1 text-muted-foreground hover:text-blue-600 dark:hover:text-blue-400 transition-colors"
              >
                <Radar className={`h-3.5 w-3.5 ${status?.monitorEnabled ? "text-[#00BEBD]" : "text-slate-400"}`} />
                {status?.monitorEnabled ? (
                  <span>
                    定时监控：<strong className="text-foreground">每{status.intervalMinutes ?? 30}分</strong>
                    {status.nextScanAt ? ` · 下次 ${formatTimeHHMM(status.nextScanAt)}` : ""}
                  </span>
                ) : (
                  <span>定时监控：未开启（点击设置）</span>
                )}
              </button>
            </Tooltip>
          </div>

          <div className="flex items-center gap-1.5 shrink-0">
            {liveLogs.length > 0 && (
              <button
                type="button"
                onClick={() => {
                  setShowLogs((v) => !v)
                  setShowHistory(false)
                }}
                className="inline-flex items-center gap-1 rounded-lg border border-slate-200 dark:border-white/15 px-2 py-1 text-[11px] text-muted-foreground hover:text-foreground hover:bg-slate-100/80 dark:hover:bg-white/10 transition-colors"
              >
                <Terminal className="h-3 w-3" />
                上次日志 ({liveLogs.length})
              </button>
            )}
            <button
              type="button"
              onClick={() => {
                setShowHistory((v) => !v)
                setShowLogs(false)
              }}
              className={`inline-flex items-center gap-1 rounded-lg border px-2 py-1 text-[11px] transition-colors ${
                showHistory
                  ? "border-blue-500/50 bg-blue-500/10 text-blue-700 dark:text-blue-300"
                  : "border-slate-200 dark:border-white/15 text-muted-foreground hover:text-foreground hover:bg-slate-100/80 dark:hover:bg-white/10"
              }`}
            >
              <History className="h-3 w-3" />
              执行记录 ({recentRuns.length})
              <ChevronDown className={`h-3 w-3 transition-transform ${showHistory ? "rotate-180" : ""}`} />
            </button>
          </div>
        </div>
      ) : null}

      {/* 展开：实时日志抽屉 */}
      {showLogs && (
        <div className="rounded-xl border border-[#d7e0ec] dark:border-white/[0.12] bg-slate-950 text-slate-100 px-3.5 py-2.5 text-[11.5px] font-mono shadow-md">
          <div className="flex items-center justify-between pb-1.5 mb-1.5 border-b border-white/10 text-[11px] text-slate-400">
            <div className="flex items-center gap-2">
              <span>任务实时执行日志</span>
              <button
                type="button"
                onClick={() => {
                  setShowLogs(false)
                  setShowHistory(true)
                }}
                className="rounded px-1.5 py-0.5 text-[10.5px] bg-white/10 text-slate-200 hover:bg-white/20"
              >
                切回执行记录 ({recentRuns.length})
              </button>
            </div>
            <button type="button" onClick={() => setShowLogs(false)} className="hover:text-white">
              收起
            </button>
          </div>
          <div ref={logContainerRef} className="max-h-44 overflow-y-auto space-y-1 pr-1">
            {liveLogs.length === 0 ? (
              <div className="text-slate-500 py-2">暂无日志输出，等待任务步骤推送...</div>
            ) : (
              liveLogs.map((log) => (
                <div key={log.id} className="flex items-start gap-2 leading-5">
                  <span className="text-slate-500 shrink-0 tabular-nums">{log.time}</span>
                  <span
                    className={
                      log.type === "error"
                        ? "text-red-400"
                        : log.type === "warning" || log.type === "login_expired"
                        ? "text-amber-300"
                        : log.type === "success"
                        ? "text-emerald-400 font-semibold"
                        : log.type === "progress"
                        ? "text-cyan-300"
                        : "text-slate-200"
                    }
                  >
                    {log.message}
                  </span>
                </div>
              ))
            )}
          </div>
        </div>
      )}

      {/* 展开：最近执行历史抽屉 */}
      {showHistory && (
        <div className="rounded-xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] px-3.5 py-2.5 text-xs shadow-[0_1px_2px_rgba(15,23,42,0.06),0_4px_12px_rgba(15,23,42,0.03)] dark:shadow-[0_2px_8px_rgba(0,0,0,0.35)]">
          <div className="flex flex-wrap items-center justify-between gap-2 pb-2 mb-2 border-b border-slate-200/80 dark:border-white/10">
            <div className="flex items-center gap-2">
              <span className="font-semibold text-foreground">最近执行记录</span>
              <span className="text-[11px] text-muted-foreground hidden sm:inline">增量快扫 / 深度建库 / 定时监控统一归档</span>
            </div>
            <div className="flex items-center gap-2">
              {liveLogs.length > 0 && (
                <button
                  type="button"
                  onClick={() => {
                    setShowHistory(false)
                    setShowLogs(true)
                  }}
                  className="inline-flex items-center gap-1 rounded-lg border border-[#d7e0ec] dark:border-white/15 px-2 py-0.5 text-[11px] text-muted-foreground hover:text-foreground hover:bg-slate-50 dark:hover:bg-white/[0.06]"
                >
                  <Terminal className="h-3 w-3" />
                  查看上次日志 ({liveLogs.length})
                </button>
              )}
              <button
                type="button"
                onClick={onOpenScheduleConfig}
                className="text-[11px] text-[#008483] dark:text-[#2dd4bf] hover:underline font-medium"
              >
                {status?.monitorEnabled ? `定时每${status.intervalMinutes ?? 30}分` : "配置定时监控"}
              </button>
              <button type="button" onClick={() => setShowHistory(false)} className="text-muted-foreground hover:text-foreground">
                收起
              </button>
            </div>
          </div>
          {recentRuns.length === 0 ? (
            <div className="py-4 text-center text-muted-foreground">
              本次服务启动后暂无已完成记录；启动一次「增量快扫」或「深度建库」后将自动记录起止时间与结果。
            </div>
          ) : (
            <div className="overflow-x-auto">
              <table className="w-full text-left border-collapse">
                <thead>
                  <tr className="border-b border-slate-200/80 dark:border-white/10 text-[11px] text-muted-foreground">
                    <th className="py-1.5 pr-3 font-medium">模式</th>
                    <th className="py-1.5 pr-3 font-medium">采集岗位</th>
                    <th className="py-1.5 pr-3 font-medium">开始 → 结束</th>
                    <th className="py-1.5 pr-3 font-medium">耗时</th>
                    <th className="py-1.5 pr-3 font-medium">扫描 / 新岗 / 符合 / 打招呼</th>
                    <th className="py-1.5 font-medium">状态</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-100 dark:divide-white/5">
                  {recentRuns.map((run, idx) => {
                    const badge = statusBadge(run.status)
                    const trackScope = extractTrackScope(run.summaryMessage)
                    return (
                      <tr
                        key={`${run.startedAt}-${idx}`}
                        title={run.summaryMessage || undefined}
                        className="hover:bg-slate-50/70 dark:hover:bg-white/5"
                      >
                        <td className="py-1.5 pr-3 font-medium whitespace-nowrap">
                          {formatModeLabel(run.mode, status?.autoGreet)}
                          <span className="ml-1 text-[10px] text-muted-foreground">
                            {run.triggerSource === "SCHEDULED" ? "定时" : "手动"}
                          </span>
                        </td>
                        <td className="py-1.5 pr-3 whitespace-nowrap">
                          {trackScope ? (
                            <span className="inline-flex items-center gap-1 rounded-full bg-teal-500/10 text-teal-800 dark:text-teal-200 border border-teal-500/25 px-2 py-0.5 text-[10.5px] font-medium max-w-[180px] truncate">
                              {trackScope}
                            </span>
                          ) : (
                            <span className="text-muted-foreground">-</span>
                          )}
                        </td>
                        <td className="py-1.5 pr-3 tabular-nums text-muted-foreground whitespace-nowrap">
                          {run.startedAt} → {formatTimeShort(run.finishedAt)}
                        </td>
                        <td className="py-1.5 pr-3 tabular-nums whitespace-nowrap">
                          {formatDuration(run.durationSeconds)}
                        </td>
                        <td className="py-1.5 pr-3 tabular-nums whitespace-nowrap">
                          {run.scannedCount} / <strong className="text-emerald-600 dark:text-emerald-400">{run.newJobCount}</strong> / {run.qualifiedNewJobCount} / {run.deliveredCount}
                        </td>
                        <td className="py-1.5 whitespace-nowrap">
                          <div className="inline-flex items-center gap-1.5">
                            <span className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium ${badge.cls}`}>
                              {badge.text}
                            </span>
                            {run.summaryMessage?.includes("详情保护上限") && (
                              <span
                                title={run.summaryMessage}
                                className="rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 border border-amber-500/30 px-2 py-0.5 text-[10px] font-medium"
                              >
                                {run.summaryMessage.includes("今日详情保护上限")
                                  ? "今日详情额度不足 · 明日可续采"
                                  : "已达详情保护上限 · 断点待续采"}
                              </span>
                            )}
                          </div>
                        </td>
                      </tr>
                    )
                  })}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}
    </div>
  )
})

export default BossMissionControlBar
