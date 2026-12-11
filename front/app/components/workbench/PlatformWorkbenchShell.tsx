'use client'

import { ReactNode, useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import Link from 'next/link'
import { createPortal } from 'react-dom'
import {
  BiBarChart,
  BiBrain,
  BiChevronDown,
  BiCog,
  BiHistory,
  BiListUl,
  BiLogOut,
  BiPlay,
  BiRadar,
  BiStop,
} from 'react-icons/bi'
import { ExternalLink, Loader2, MapPin } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Tooltip } from '@/components/ui/tooltip'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { API_BASE } from '@/lib/api'
import { effectiveDetailClickLimit, formatScanQuotaPhrase } from '@/lib/collection-limits'
import { getPlatformDescriptor, normalizePlatformId, type PlatformId } from '@/lib/platforms'
import { resolveWorkbenchLocation } from '@/lib/track-location'
import { createSSEWithBackoff } from '@/lib/sse'
import AnalysisContent, {
  type BossFilterState,
  DEFAULT_BOSS_FILTER,
  type JobListSort,
  readJobFilterParams,
} from '@/app/boss/analysis/AnalysisContent'
import AiAdvisorPanel from '@/app/boss/analysis/AiAdvisorPanel'
import BossMissionControlBar, { type MonitorStatus } from '@/app/boss/components/BossMissionControlBar'
import TrackFilterBar from '@/app/components/TrackFilterBar'
import PlatformBoundTracksCard from '@/app/components/PlatformBoundTracksCard'
import PlatformExpectationsCard from '@/app/components/PlatformExpectationsCard'
import CommercialPlatformTour from '@/app/components/workbench/CommercialPlatformTour'
import {
  FloatingTabBar,
  FloatingTopBar,
  FLOATING_SECONDARY_BTN_CLASS,
  floatingTabButtonClass,
} from '@/app/components/FloatingTopBar'
import type { JobTrack } from '@/app/preferences/components/job-track-types'

export type WorkbenchView = 'charts' | 'jobs' | 'advisor' | 'config'

export interface PlatformWorkbenchShellProps {
  platform: PlatformId
  /** 品牌图标（9x9 容器） */
  brandIcon: ReactNode
  /** 是否已开启自动投递 */
  autoDeliverEnabled: boolean
  /** 每日投递上限（展示于模式提示） */
  dailyDeliverLimit?: number
  /** 是否开启定时增量监控 */
  monitorEnabled?: boolean
  /** 定时监控间隔分钟数 */
  monitorIntervalMinutes?: number
  /** 每关键词快扫上限 */
  monitorMaxScan?: number
  /** 深度建库每关键词上限 */
  fullMaxScan?: number
  /** 快扫单轮详情上限 */
  monitorDetailClickLimit?: number
  /** 深度建库单轮详情上限 */
  fullDetailClickLimit?: number
  /** 全模式共享每日详情上限 */
  monitorDailyDetailLimit?: number
  /** 配置保存成功递增序号（用于即时优先使用刚保存的模式并刷新监控快照，避免旧快照竞态） */
  configSavedSeq?: number
  /** 是否开启平台自选期望推荐流 */
  enableExpectFeed?: boolean
  /** 是否开启辅助关键词补搜 */
  enableKeywordSearch?: boolean
  /** 已保存平台级关键词，可独立于求职方向采集 */
  hasPlatformKeywords?: boolean
  /** 切换平台自选期望推荐流 */
  onChangeEnableExpectFeed?: (enabled: boolean) => void
  /** 切换辅助关键词补搜 */
  onChangeEnableKeywordSearch?: (enabled: boolean) => void
  /** 首次同步期望自动启用推荐流后的刷新回调 */
  onExpectationsAutoEnabled?: () => void
  /** 点击定时监控状态或「去配置」时回调（供平台页切回监控子页签） */
  onOpenMonitorConfig?: () => void
  /** 嵌入「参与采集」吸顶条右侧的保存配置操作按钮（替代冗余的独立配置顶栏） */
  renderConfigSaveAction?: (ctx: { triggerMonitorRefresh: () => void }) => ReactNode
  /** 平台级目标城市（如央国企采集城市，或商业平台在方向未设城市时的兜底城市） */
  targetCities?: string[]
  /** 手动拉取成功启动后的回调（供央国企在首次拉取自动开启定时巡检后同步配置态） */
  onScanStarted?: (data: Record<string, unknown>) => void
  /** 可选：挂载平台专属浮层（如央国企首次进入遮罩引导弹窗） */
  renderOverlay?: (ctx: {
    locationLabel: string
    triggerScanNow: () => void
    openConfig: () => void
    openJobs: () => void
  }) => ReactNode
  renderMonitorNotice?: (ctx: {
    monitorStatus: MonitorStatus | null
    triggerMonitorRefresh: () => void
  }) => ReactNode
  /** 配置面板渲染函数 */
  renderConfigPanel: (ctx: {
    monitorStatus: MonitorStatus | null
    openMonitorSectionSignal: number
    triggerDataRefresh: () => void
    triggerMonitorRefresh: () => void
    boundTracks: JobTrack[]
  }) => ReactNode
}

export default function PlatformWorkbenchShell({
  platform,
  brandIcon,
  autoDeliverEnabled,
  dailyDeliverLimit = 30,
  monitorEnabled = false,
  monitorIntervalMinutes = 30,
  monitorMaxScan = 40,
  fullMaxScan = 120,
  monitorDetailClickLimit = 25,
  fullDetailClickLimit = 60,
  monitorDailyDetailLimit = 150,
  configSavedSeq = 0,
  enableExpectFeed = false,
  enableKeywordSearch = true,
  hasPlatformKeywords = false,
  onChangeEnableExpectFeed,
  onChangeEnableKeywordSearch,
  onExpectationsAutoEnabled,
  onOpenMonitorConfig,
  renderConfigSaveAction,
  targetCities,
  onScanStarted,
  renderOverlay,
  renderConfigPanel,
  renderMonitorNotice,
}: PlatformWorkbenchShellProps) {
  const desc = getPlatformDescriptor(platform)

  const [activeView, setActiveView] = useState<WorkbenchView>(desc.requiresLogin ? 'charts' : 'jobs')
  const [jobSort, setJobSort] = useState<JobListSort>('score')
  const [isLoggedIn, setIsLoggedIn] = useState(!desc.requiresLogin)
  const [hasSavedSession, setHasSavedSession] = useState(false)
  const [checkingLogin, setCheckingLogin] = useState(desc.requiresLogin)
  const [syncingPlatforms, setSyncingPlatforms] = useState<PlatformId[]>([])
  const onExpectationsAutoEnabledRef = useRef(onExpectationsAutoEnabled)
  onExpectationsAutoEnabledRef.current = onExpectationsAutoEnabled
  const [openingLogin, setOpeningLogin] = useState(false)
  const [isDelivering, setIsDelivering] = useState(false)
  const [stoppingTask, setStoppingTask] = useState(false)
  const [scanningNow, setScanningNow] = useState(false)
  const [runMode, setRunMode] = useState<'monitor' | 'full' | 'single'>('monitor')
  const [monitorStatus, setMonitorStatus] = useState<MonitorStatus | null>(null)
  const [monitorRefreshSeq, setMonitorRefreshSeq] = useState(0)
  const [dataRefreshSeq, setDataRefreshSeq] = useState(0)
  const [historyToggleSignal, setHistoryToggleSignal] = useState(0)
  const [openMonitorSectionSignal, setOpenMonitorSectionSignal] = useState(0)
  const [missionMeta, setMissionMeta] = useState<{ recentRunCount: number; liveLogCount: number }>({
    recentRunCount: 0,
    liveLogCount: 0,
  })
  const [advisorFocusJobId, setAdvisorFocusJobId] = useState<number | null>(null)
  const [jobsFocusJobId, setJobsFocusJobId] = useState<number | null>(null)
  const [advisorPoolMeta, setAdvisorPoolMeta] = useState<{ total: number; active: number }>({
    total: 0,
    active: 0,
  })
  const [jobsGradesIntent, setJobsGradesIntent] = useState<{
    grades: string[]
    seq: number
    observationFilter?: 'DEFAULT' | 'ALL'
  } | null>(null)
  const [sharedFilters, setSharedFilters] = useState<BossFilterState>(DEFAULT_BOSS_FILTER)
  const [platformTracks, setPlatformTracks] = useState<JobTrack[]>([])
  const [boundTracks, setBoundTracks] = useState<JobTrack[]>([])
  const [inheritedDefaultTracks, setInheritedDefaultTracks] = useState(false)
  const [requestedTrackId, setSelectedTrackId] = useState<number | null>(null)
  const selectedTrackId = boundTracks.find((track) => track.id === requestedTrackId)?.id ?? null
  const trackStorageKey = `zeqi:selected-track:${platform}`

  const handleSelectTrack = useCallback(
    (tid: number | null) => {
      setSelectedTrackId(tid)
      try {
        window.localStorage.setItem(trackStorageKey, tid != null ? String(tid) : 'all')
      } catch {}
    },
    [trackStorageKey]
  )

  const [notice, setNotice] = useState<{ success: boolean; tone?: 'success' | 'info' | 'error'; text: string } | null>(null)
  const [showLogoutDialog, setShowLogoutDialog] = useState(false)
  const [loggingOut, setLoggingOut] = useState(false)
  const [showAccountMenu, setShowAccountMenu] = useState(false)
  const [accountMenuPos, setAccountMenuPos] = useState<{ top: number; left: number } | null>(null)
  const accountMenuRef = useRef<HTMLDivElement>(null)
  const accountDropdownRef = useRef<HTMLDivElement>(null)

  const [showRunMenu, setShowRunMenu] = useState(false)
  const [runMenuPos, setRunMenuPos] = useState<{ top: number; right: number } | null>(null)
  const runMenuRef = useRef<HTMLDivElement>(null)
  const runDropdownRef = useRef<HTMLDivElement>(null)

  const lastLoginSignalRef = useRef(-Infinity)
  const configSavedAtRef = useRef(-Infinity)
  const taskStartedAtRef = useRef(-Infinity)
  const stopRequestedAtRef = useRef(-Infinity)
  const seenRunningRef = useRef(false)
  const lastRunFinishedBeforeLaunchRef = useRef<string | null>(null)
  const launchVerifyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null)
  const [preferFreshSavedConfig, setPreferFreshSavedConfig] = useState(false)

  const triggerMonitorRefresh = useCallback(() => setMonitorRefreshSeq((n) => n + 1), [])
  const triggerDataRefresh = useCallback(() => setDataRefreshSeq((n) => n + 1), [])

  useEffect(() => {
    return () => {
      if (launchVerifyTimerRef.current) {
        clearTimeout(launchVerifyTimerRef.current)
      }
    }
  }, [])

  const markTaskLaunched = useCallback(() => {
    taskStartedAtRef.current = performance.now()
    seenRunningRef.current = false
    stopRequestedAtRef.current = -Infinity
    lastRunFinishedBeforeLaunchRef.current = monitorStatus?.lastRun?.finishedAt ?? null
    setIsDelivering(true)
    triggerMonitorRefresh()
    if (launchVerifyTimerRef.current) {
      clearTimeout(launchVerifyTimerRef.current)
    }
    // 短任务可能在首次轮询前瞬间完成，1.5s 后做一次兜底校验，杜绝顶栏永久卡在「停止任务」
    launchVerifyTimerRef.current = setTimeout(() => {
      triggerMonitorRefresh()
    }, 1500)
  }, [monitorStatus?.lastRun?.finishedAt, triggerMonitorRefresh])

  // 配置保存成功后：立即优先信任刚保存的模式并触发一次新的监控快照同步，杜绝保存后秒点开扫读到旧快照
  useEffect(() => {
    if (configSavedSeq <= 0) return
    configSavedAtRef.current = performance.now()
    setPreferFreshSavedConfig(true)
    triggerMonitorRefresh()
  }, [configSavedSeq, triggerMonitorRefresh])

  // 解析 URL 深度直达参数（与 Boss 页签对齐）
  useEffect(() => {
    if (typeof window === 'undefined') return
    const params = new URLSearchParams(window.location.search)
    const tab = params.get('tab')
    if (tab === 'charts' || tab === 'jobs' || tab === 'advisor' || tab === 'config') {
      setActiveView(tab)
    }
    const trackIdParam = params.get('trackId')
    if (trackIdParam) {
      const parsedTid = Number(trackIdParam)
      if (Number.isFinite(parsedTid) && parsedTid > 0) {
        setSelectedTrackId(parsedTid)
      }
    } else {
      try {
        const saved = window.localStorage.getItem(trackStorageKey)
        if (saved && /^\d+$/.test(saved)) {
          const parsedTid = Number(saved)
          if (Number.isFinite(parsedTid) && parsedTid > 0) {
            setSelectedTrackId(parsedTid)
          }
        }
      } catch {}
    }
    const jobIdParam = params.get('jobId')
    if (jobIdParam) {
      const parsedId = Number(jobIdParam)
      if (Number.isFinite(parsedId) && parsedId > 0) {
        if (tab === 'advisor') {
          setAdvisorFocusJobId(parsedId)
        } else {
          if (!tab) setActiveView('jobs')
          setJobsFocusJobId(parsedId)
        }
      }
    }
    const grades = (params.get('grades') ?? '').split(',')
      .map((grade) => grade.trim().toUpperCase())
      .filter((grade) => ['S', 'A', 'B', 'C', 'D'].includes(grade))
    const observationFilter = params.get('observationFilter') === 'ALL' ? 'ALL' : undefined
    if (grades.length || observationFilter) {
      setJobsGradesIntent({ grades, observationFilter, seq: Date.now() })
    }
    const filterParams = readJobFilterParams(params)
    if (Object.keys(filterParams).length) {
      setSharedFilters((prev) => ({ ...prev, ...filterParams }))
    }
  }, [trackStorageKey])

  // 加载挂载到本平台的求职岗位列表（供顶部岗位胶囊与配置区多轨挂载卡使用）
  useEffect(() => {
    let cancelled = false
    fetch(`${API_BASE}/api/tracks/platform/${platform}`, { cache: 'no-store' })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (!cancelled && data?.success) {
          setPlatformTracks(Array.isArray(data.tracks) ? data.tracks : [])
          setBoundTracks(Array.isArray(data.boundTracks) ? data.boundTracks : [])
          setInheritedDefaultTracks(Boolean(data.inheritedDefault))
        }
      })
      .catch(() => {})
    return () => {
      cancelled = true
    }
  }, [platform, dataRefreshSeq])

  // 轻量同步「AI 参谋」顶栏角标计数（按平台 + 当前岗位过滤）
  useEffect(() => {
    let cancelled = false
    const qs = selectedTrackId != null ? `?trackId=${selectedTrackId}` : ''
    fetch(`${API_BASE}/api/scoring/${platform}/advisor/pool${qs}`, { cache: 'no-store' })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (!cancelled && data?.success) {
          setAdvisorPoolMeta({
            total: Number(data.counts?.total ?? 0),
            active: Number(data.queueSummary?.activeTotal ?? data.counts?.active ?? 0),
          })
        }
      })
      .catch(() => {})
    return () => {
      cancelled = true
    }
  }, [platform, dataRefreshSeq, selectedTrackId])

  // 订阅统一登录状态 SSE（免登录公开源跳过登录态拦截）
  useEffect(() => {
    if (!desc.requiresLogin) {
      setIsLoggedIn(true)
      setHasSavedSession(false)
      setCheckingLogin(false)
      return
    }
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') {
      setCheckingLogin(false)
      return
    }
    let hasConnectedOnce = false
    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      onError: () => setCheckingLogin(false),
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            // 标签页在后台断线重连后补读可能错过的方向变更；首次建连由首屏 effect 负责，不重复触发。
            if (hasConnectedOnce) {
              triggerDataRefresh()
              triggerMonitorRefresh()
            }
            hasConnectedOnce = true
            try {
              const data = JSON.parse(event.data)
              if (Array.isArray(data.syncingPlatforms)) {
                setSyncingPlatforms(
                  Array.from(new Set(data.syncingPlatforms.map((p: unknown) => normalizePlatformId(String(p)))))
                )
              }
              const loggedIn = Boolean(data[`${desc.sseKey}LoggedIn`])
              const saved = Boolean(data[`${desc.sseKey}SavedSession`])
              const checked = data[`${desc.sseKey}Checked`]
              lastLoginSignalRef.current = performance.now()
              setIsLoggedIn(loggedIn)
              setHasSavedSession(saved)
              setCheckingLogin(checked === false && !loggedIn && !saved)
            } catch {
              setCheckingLogin(false)
            }
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              if (data.platform === desc.apiPrefix || data.platform === platform) {
                lastLoginSignalRef.current = performance.now()
                const loggedIn = Boolean(data.isLoggedIn)
                setIsLoggedIn(loggedIn)
                if (typeof data.savedSession === 'boolean') {
                  setHasSavedSession(data.savedSession)
                } else if (loggedIn) {
                  setHasSavedSession(true)
                }
                setCheckingLogin(false)
                triggerMonitorRefresh()
              }
            } catch {}
          },
        },
        {
          name: 'expectations-syncing',
          handler: (event) => {
            try {
              const payload = JSON.parse(event.data)
              if (!payload?.platform) return
              const pid = normalizePlatformId(String(payload.platform))
              setSyncingPlatforms((prev) =>
                payload.syncing
                  ? prev.includes(pid) ? prev : [...prev, pid]
                  : prev.filter((item) => item !== pid)
              )
            } catch {}
          },
        },
        {
          name: 'expectations-synced',
          handler: (event) => {
            try {
              const sync = JSON.parse(event.data)
              const pid = sync?.platform ? normalizePlatformId(String(sync.platform)) : null
              if (pid) {
                setSyncingPlatforms((prev) => prev.filter((item) => item !== pid))
              }
              if (sync.status === 'SUCCESS' || sync.status === 'EMPTY') triggerDataRefresh()
              if (pid === platform) {
                if (sync.autoEnabledNow) {
                  onExpectationsAutoEnabledRef.current?.()
                }
                triggerMonitorRefresh()
              }
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })
    return () => client.close()
  }, [desc.apiPrefix, desc.sseKey, platform, triggerDataRefresh, triggerMonitorRefresh])

  const syncAccountMenuPos = useCallback(() => {
    const rect = accountMenuRef.current?.getBoundingClientRect()
    if (!rect) return
    setAccountMenuPos({
      top: rect.bottom + 8,
      left: Math.max(12, Math.min(window.innerWidth - 252, rect.left)),
    })
  }, [])

  const syncRunMenuPos = useCallback(() => {
    const rect = runMenuRef.current?.getBoundingClientRect()
    if (!rect) return
    setRunMenuPos({
      top: rect.bottom + 8,
      right: Math.max(12, window.innerWidth - rect.right),
    })
  }, [])

  // 下拉菜单位置与外部点击关闭
  useLayoutEffect(() => {
    if (!showAccountMenu) {
      setAccountMenuPos(null)
      return
    }
    syncAccountMenuPos()
    const handleOutside = (e: MouseEvent) => {
      const target = e.target as Node
      if (!accountMenuRef.current?.contains(target) && !accountDropdownRef.current?.contains(target)) {
        setShowAccountMenu(false)
      }
    }
    const handleEsc = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setShowAccountMenu(false)
    }
    document.addEventListener('mousedown', handleOutside)
    document.addEventListener('keydown', handleEsc)
    window.addEventListener('resize', syncAccountMenuPos)
    window.addEventListener('scroll', syncAccountMenuPos, true)
    return () => {
      document.removeEventListener('mousedown', handleOutside)
      document.removeEventListener('keydown', handleEsc)
      window.removeEventListener('resize', syncAccountMenuPos)
      window.removeEventListener('scroll', syncAccountMenuPos, true)
    }
  }, [showAccountMenu, syncAccountMenuPos])

  useLayoutEffect(() => {
    if (!showRunMenu) {
      setRunMenuPos(null)
      return
    }
    syncRunMenuPos()
    const handleOutside = (e: MouseEvent) => {
      const target = e.target as Node
      if (!runMenuRef.current?.contains(target) && !runDropdownRef.current?.contains(target)) {
        setShowRunMenu(false)
      }
    }
    const handleEsc = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setShowRunMenu(false)
    }
    document.addEventListener('mousedown', handleOutside)
    document.addEventListener('keydown', handleEsc)
    window.addEventListener('resize', syncRunMenuPos)
    window.addEventListener('scroll', syncRunMenuPos, true)
    return () => {
      document.removeEventListener('mousedown', handleOutside)
      document.removeEventListener('keydown', handleEsc)
      window.removeEventListener('resize', syncRunMenuPos)
      window.removeEventListener('scroll', syncRunMenuPos, true)
    }
  }, [showRunMenu, syncRunMenuPos])

  const syncMonitorStatus = useCallback(
    (status: MonitorStatus, requestStartedAt: number, snapshotChanged: boolean) => {
      // 忽略在最近一次保存配置之前发出的过期轮询快照，避免覆盖刚保存的新模式
      if (requestStartedAt >= configSavedAtRef.current) {
        if (snapshotChanged || configSavedAtRef.current > 0) setMonitorStatus(status)
        configSavedAtRef.current = 0
        setPreferFreshSavedConfig(false)
      }
      if (desc.requiresLogin && requestStartedAt >= lastLoginSignalRef.current) {
        const logged = Boolean(status.isLoggedIn)
        const s = status as unknown as Record<string, unknown>
        const saved = Boolean(s.savedSession ?? s[`${desc.sseKey}SavedSession`])
        const checked = s.loginChecked ?? s[`${desc.sseKey}LoginChecked`]
        setIsLoggedIn(logged)
        setHasSavedSession(saved)
        if (logged || saved || checked !== false) {
          setCheckingLogin(false)
        }
      }
      // 同步运行态：一旦确认服务端运行中则保持 true；若启动后出现新的完成记录或已过 1.2s 宽限仍为空闲，立即收敛为 false
      if (requestStartedAt < Math.max(taskStartedAtRef.current, stopRequestedAtRef.current)) return
      if (status.isRunning) {
        seenRunningRef.current = true
        setIsDelivering(true)
        if (status.stopping) setStoppingTask(true)
      } else {
        const finishedNow = status.lastRun?.finishedAt ?? null
        const hasNewFinishedRun = Boolean(finishedNow && finishedNow !== lastRunFinishedBeforeLaunchRef.current)
        if (seenRunningRef.current || hasNewFinishedRun || requestStartedAt >= taskStartedAtRef.current + 1200) {
          seenRunningRef.current = false
          stopRequestedAtRef.current = -Infinity
          setIsDelivering(false)
          setStoppingTask(false)
        }
      }
    },
    [desc.sseKey]
  )

  const handleOpenLogin = async () => {
    try {
      setOpeningLogin(true)
      setNotice(null)
      const res = await fetch(`${API_BASE}/api/${desc.apiPrefix}/login`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      const isCancelled = Boolean(data.cancelled)
      setNotice({
        success: Boolean(res.ok && data.success),
        tone: isCancelled ? 'info' : res.ok && data.success ? 'success' : 'error',
        text: data.message || (res.ok ? `已打开 ${desc.displayName} 登录页，请在受控浏览器完成扫码` : '打开登录页失败，请稍后重试'),
      })
      if (data.alreadyLoggedIn) {
        setIsLoggedIn(true)
        setHasSavedSession(true)
      }
      triggerMonitorRefresh()
    } catch {
      setNotice({ success: false, text: `触发 ${desc.displayName} 登录失败，请检查后端服务状态` })
    } finally {
      setOpeningLogin(false)
    }
  }

  const handleLogout = async () => {
    if (loggingOut) return
    setLoggingOut(true)
    try {
      const res = await fetch(`${API_BASE}/api/${desc.apiPrefix}/logout`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && data.success)
      if (ok) {
        setIsLoggedIn(false)
        setHasSavedSession(false)
      }
      setShowLogoutDialog(false)
      setNotice({
        success: ok,
        text: data.message || (ok ? `已退出 ${desc.displayName} 并清除本机登录状态` : '退出登录失败，请稍后重试'),
      })
      triggerMonitorRefresh()
    } catch {
      setShowLogoutDialog(false)
      setNotice({ success: false, text: '退出登录失败，请检查网络连接' })
    } finally {
      setLoggingOut(false)
    }
  }

  // 顶栏展示与执行模式优先以最新已生效快照为准；配置刚保存瞬间优先用刚保存的新值，等待新一轮快照追上
  const monitorRecord = monitorStatus as unknown as Record<string, unknown> | null
  const effectiveAutoDeliver =
    !preferFreshSavedConfig && typeof monitorRecord?.autoDeliver === 'boolean'
      ? Boolean(monitorRecord.autoDeliver)
      : autoDeliverEnabled
  const effectiveDailyLimit =
    !preferFreshSavedConfig && typeof monitorRecord?.dailyDeliverLimit === 'number'
      ? Number(monitorRecord.dailyDeliverLimit)
      : dailyDeliverLimit

  const canStartScan = (trackId?: number | null) => {
    if (!desc.requiresLogin) return true
    const hasEnabledTrack = boundTracks.some((track) => track.enabled && (trackId == null || track.id === trackId))
    if (!desc.overseas) return hasEnabledTrack
    return enableExpectFeed || (enableKeywordSearch && (hasEnabledTrack || (trackId == null && hasPlatformKeywords)))
  }
  const scanSetupNotice = desc.overseas
    ? '请先在平台配置开启采集来源，并配置关键词或同步平台自选期望。'
    : `请先在「采集方向设置」为${desc.displayName}启用要采集的方向。`

  const handleScanNow = async (explicitTrackId?: number | null) => {
    setShowRunMenu(false)
    const hasTrack = typeof explicitTrackId === 'number' && explicitTrackId > 0
    if (!canStartScan(hasTrack ? explicitTrackId : null)) {
      setNotice({ success: false, text: scanSetupNotice })
      return
    }
    try {
      setScanningNow(true)
      setNotice(null)
      const res = await fetch(`${API_BASE}/api/${desc.apiPrefix}/monitor/scan-now`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          autoDeliver: effectiveAutoDeliver,
          ...(hasTrack ? { trackId: explicitTrackId } : {}),
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setStoppingTask(false)
        setNotice({ success: true, text: data.message || `已启动 ${desc.displayName} 增量快扫` })
        markTaskLaunched()
        onScanStarted?.(data)
      } else {
        setNotice({ success: false, text: data.message || '启动增量快扫失败' })
      }
    } catch {
      setNotice({ success: false, text: '启动增量快扫失败，请检查后端连接' })
    } finally {
      setScanningNow(false)
    }
  }

  const handleStartFull = async (explicitTrackId?: number | null) => {
    setShowRunMenu(false)
    const hasTrack = typeof explicitTrackId === 'number' && explicitTrackId > 0
    if (!canStartScan(hasTrack ? explicitTrackId : null)) {
      setNotice({ success: false, text: scanSetupNotice })
      return
    }
    try {
      setNotice(null)
      const res = await fetch(`${API_BASE}/api/${desc.apiPrefix}/start`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          autoDeliver: effectiveAutoDeliver,
          ...(hasTrack ? { trackId: explicitTrackId } : {}),
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setStoppingTask(false)
        setNotice({
          success: true,
          text: data.message || `已启动 ${desc.displayName} ${effectiveAutoDeliver ? '全量采集并投递' : '全量纯采集'}`,
        })
        markTaskLaunched()
        onScanStarted?.(data)
      } else {
        setIsDelivering(false)
        setNotice({ success: false, text: data.message || '启动全量任务失败' })
      }
    } catch {
      setIsDelivering(false)
      setNotice({ success: false, text: '启动任务失败，请检查后端连接' })
    }
  }

  const handleStopTask = async () => {
    if (stoppingTask) return
    stopRequestedAtRef.current = performance.now()
    setStoppingTask(true)
    try {
      const res = await fetch(`${API_BASE}/api/${desc.apiPrefix}/stop`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setNotice({
          success: true,
          text: data.message || '已发送停止指令，正在安全中止当前扫描…',
        })
        triggerMonitorRefresh()
        window.setTimeout(triggerMonitorRefresh, 600)
      } else {
        stopRequestedAtRef.current = -Infinity
        setIsDelivering(false)
        setStoppingTask(false)
        setNotice({
          success: false,
          text: data.message || '当前没有运行中的任务',
        })
        triggerMonitorRefresh()
      }
    } catch {
      stopRequestedAtRef.current = -Infinity
      setStoppingTask(false)
      setNotice({ success: false, text: '停止任务请求失败' })
      triggerMonitorRefresh()
    }
  }

  const handleOpenScheduleConfig = () => {
    setShowRunMenu(false)
    setActiveView('config')
    setOpenMonitorSectionSignal((n) => n + 1)
    onOpenMonitorConfig?.()
  }

  const handleNavigateFromChartsToJobs = useCallback(
    (intent: {
      location?: string
      keyword?: string
      grades?: string[]
      filters?: BossFilterState
      observationFilter?: 'DEFAULT' | 'ALL'
    }) => {
      if (intent.filters) {
        setSharedFilters(intent.filters)
      } else if (intent.location || intent.keyword) {
        setSharedFilters((prev) => ({
          ...prev,
          ...(intent.location ? { location: intent.location } : {}),
          ...(intent.keyword ? { keyword: intent.keyword } : {}),
        }))
      }
      if (intent.grades || intent.observationFilter) {
        setJobsGradesIntent({
          grades: intent.grades ?? [],
          seq: Date.now(),
          observationFilter: intent.observationFilter,
        })
      }
      setActiveView('jobs')
    },
    []
  )

  const headerLocation = resolveWorkbenchLocation({
    platform,
    boundTracks,
    selectedTrackId,
    fallbackCities: targetCities,
    isOpenPublicPlatform: !desc.requiresLogin,
    isOverseasPlatform: Boolean(desc.overseas),
  })
  const locationHref = selectedTrackId != null ? `/preferences?trackId=${selectedTrackId}` : '/preferences'

  return (
    <div className="space-y-3.5">
      {/* 无框通透顶栏：左 平台身份态 | 中 居中悬浮白底胶囊 4-Tab | 右 核心扫描操作 + 记录 */}
      <FloatingTopBar
        left={
          <div data-tour-anchor="platform-identity" className="inline-flex items-center gap-2 min-w-0">
            {brandIcon}
            <div className="min-w-0">
              <div className="flex flex-wrap items-center gap-2">
                <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight">
                  {desc.displayName}
                </h1>
                {!desc.requiresLogin ? (
                  <Tooltip
                    content={
                      desc.overseas
                        ? '免登录公开海外招聘源，零账号风控，按需使用受控浏览器采集'
                        : '公开官方招聘数据源，免登录、零账号风控，不占用浏览器槽位'
                    }
                  >
                    <span className="inline-flex items-center gap-1.5 rounded-full border border-teal-500/35 bg-white/85 dark:bg-teal-500/15 px-2.5 py-0.5 text-[11px] font-medium text-teal-700 dark:text-teal-300">
                      <span className="h-1.5 w-1.5 rounded-full bg-teal-500" />
                      免登录 · 公开源
                    </span>
                  </Tooltip>
                ) : checkingLogin ? (
                  <span className="inline-flex items-center gap-1.5 rounded-full border border-slate-200 dark:border-white/10 bg-white/80 dark:bg-white/10 px-2.5 py-0.5 text-[11px] text-muted-foreground">
                    <span className="h-1.5 w-1.5 rounded-full bg-slate-400 animate-pulse" />
                    检查登录
                  </span>
                ) : isLoggedIn || hasSavedSession ? (
                  <div ref={accountMenuRef} className="relative inline-flex">
                    <Tooltip
                      content={
                        isLoggedIn
                          ? '点击打开采集页、核对登录状态或退出登录'
                          : `已检测到本地缓存的 ${desc.displayName} 登录凭证，点击可唤醒采集页校验或清空 Cookie`
                      }
                    >
                      <button
                        type="button"
                        aria-expanded={showAccountMenu}
                        onClick={() => {
                          if (!showAccountMenu) syncAccountMenuPos()
                          setShowAccountMenu((v) => !v)
                        }}
                        className={`inline-flex items-center gap-1.5 rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-all cursor-pointer ${
                          isLoggedIn
                            ? 'border-emerald-500/35 bg-white/85 dark:bg-emerald-500/15 hover:bg-emerald-50 dark:hover:bg-emerald-500/25 hover:border-emerald-500/55 text-emerald-700 dark:text-emerald-300 shadow-[0_1px_2px_rgba(16,185,129,0.08)]'
                            : 'border-teal-500/35 bg-white/85 dark:bg-teal-500/15 hover:bg-teal-50 dark:hover:bg-teal-500/25 hover:border-teal-500/55 text-teal-700 dark:text-teal-300 shadow-[0_1px_2px_rgba(20,184,166,0.08)]'
                        }`}
                      >
                        <span
                          className={`h-1.5 w-1.5 rounded-full ${
                            isLoggedIn ? 'bg-emerald-500' : 'bg-teal-500'
                          }`}
                        />
                        {openingLogin
                          ? '唤醒浏览器中…'
                          : isLoggedIn
                          ? '已登录'
                          : '已存凭证'}
                        <BiChevronDown className={`text-xs opacity-80 transition-transform ${showAccountMenu ? 'rotate-180' : ''}`} />
                      </button>
                    </Tooltip>
                    {showAccountMenu && accountMenuPos && typeof document !== 'undefined' && createPortal(
                      <div
                        ref={accountDropdownRef}
                        style={{ top: `${accountMenuPos.top}px`, left: `${accountMenuPos.left}px` }}
                        className="fixed z-[9999] w-60 origin-top-left rounded-xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#1a2130] shadow-xl p-1.5 space-y-1 animate-in fade-in zoom-in-95 duration-150"
                      >
                        <div className="px-2.5 py-1.5 border-b border-slate-100 dark:border-white/10">
                          <div className="text-xs font-semibold text-foreground flex items-center gap-1.5">
                            <span className={`h-2 w-2 rounded-full ${isLoggedIn ? 'bg-emerald-500' : 'bg-teal-500'}`} />
                            {isLoggedIn ? `${desc.shortLabel} 账号在线` : '本地凭证待命（休眠中）'}
                          </div>
                          <div className="text-[11px] text-muted-foreground mt-0.5">
                            {isLoggedIn
                              ? effectiveAutoDeliver
                                ? `自动投递 · 上限 ${effectiveDailyLimit}/日`
                                : '纯采集模式（不自动投递简历）'
                              : '采集时自动唤醒，或点击下方打开查验'}
                          </div>
                        </div>
                        <button
                          type="button"
                          disabled={openingLogin || isDelivering}
                          onClick={() => {
                            setShowAccountMenu(false)
                            void handleOpenLogin()
                          }}
                          className="w-full flex items-center gap-2 rounded-lg px-2.5 py-1.5 text-xs font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-50 dark:hover:bg-teal-950/40 disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
                        >
                          {openingLogin ? (
                            <Loader2 className="h-3.5 w-3.5 animate-spin shrink-0" />
                          ) : (
                            <ExternalLink className="h-3.5 w-3.5 shrink-0" />
                          )}
                          <span className="truncate">
                            {isDelivering
                              ? '采集运行中（请切至浏览器）'
                              : isLoggedIn
                              ? '打开 / 切回采集页'
                              : '唤醒浏览器并校验登录'}
                          </span>
                        </button>
                        <button
                          type="button"
                          onClick={() => {
                            setShowAccountMenu(false)
                            setShowLogoutDialog(true)
                          }}
                          className="w-full flex items-center gap-2 rounded-lg px-2.5 py-1.5 text-xs font-medium text-rose-600 dark:text-rose-400 hover:bg-rose-50 dark:hover:bg-rose-950/40 transition-colors"
                        >
                          <BiLogOut className="text-sm shrink-0" />
                          退出登录并清空 Cookie
                        </button>
                      </div>,
                      document.body
                    )}
                  </div>
                ) : (
                  <button
                    type="button"
                    onClick={handleOpenLogin}
                    disabled={openingLogin}
                    className="inline-flex items-center gap-1.5 rounded-full border border-amber-500/40 bg-amber-500/12 hover:bg-amber-500/20 hover:border-amber-500/60 text-amber-800 dark:text-amber-300 px-2.5 py-0.5 text-[11px] font-medium shadow-[0_1px_2px_rgba(245,158,11,0.08)] transition-all cursor-pointer"
                  >
                    <span className="h-1.5 w-1.5 rounded-full bg-amber-500" />
                    {openingLogin ? '打开登录中…' : '未登录 · 点击扫码'}
                  </button>
                )}
              </div>

              <div className="flex flex-wrap items-center gap-x-2 gap-y-0.5 mt-0.5 text-[11px] text-muted-foreground">
                <Tooltip content={headerLocation.tooltip}>
                  {!desc.requiresLogin || desc.overseas ? (
                    <button
                      type="button"
                      onClick={() => {
                        setActiveView('config')
                        if (typeof window !== 'undefined') window.scrollTo({ top: 0, behavior: 'smooth' })
                      }}
                      className={`inline-flex items-center gap-0.5 transition-colors cursor-pointer ${
                        headerLocation.hasExplicitCity
                          ? 'font-medium text-slate-700 dark:text-slate-200 hover:text-[#008483] dark:hover:text-[#2dd4bf]'
                          : 'text-muted-foreground hover:text-[#008483] dark:hover:text-[#2dd4bf]'
                      }`}
                    >
                      <MapPin className="h-3 w-3 text-[#008483] dark:text-[#2dd4bf] shrink-0" />
                      <span className="max-w-[140px] truncate">{headerLocation.label}</span>
                    </button>
                  ) : (
                    <Link
                      href={locationHref}
                      className={`inline-flex items-center gap-0.5 transition-colors ${
                        headerLocation.hasExplicitCity
                          ? 'font-medium text-slate-700 dark:text-slate-200 hover:text-[#008483] dark:hover:text-[#2dd4bf]'
                          : 'text-muted-foreground hover:text-[#008483] dark:hover:text-[#2dd4bf]'
                      }`}
                    >
                      <MapPin className="h-3 w-3 text-[#008483] dark:text-[#2dd4bf] shrink-0" />
                      <span className="max-w-[140px] truncate">{headerLocation.label}</span>
                    </Link>
                  )}
                </Tooltip>
                <span className="opacity-40">·</span>
                <span>{effectiveAutoDeliver ? `自动投递 (${effectiveDailyLimit}/日)` : '纯采集模式'}</span>
                {desc.supportsMonitor && (
                  <>
                    <span className="opacity-40">·</span>
                    <Tooltip content="点击管理定时增量监控计划">
                      <button
                        type="button"
                        onClick={handleOpenScheduleConfig}
                        className={`inline-flex items-center gap-1 transition-colors cursor-pointer ${
                          monitorStatus?.pausedByRisk
                            ? 'rounded-full bg-amber-500/15 px-2 py-0.2 font-medium text-amber-800 dark:text-amber-300'
                            : monitorStatus?.pausedByWaterline
                            ? 'rounded-full bg-sky-500/15 px-2 py-0.2 font-medium text-sky-800 dark:text-sky-300'
                            : monitorStatus?.monitorEnabled || monitorEnabled
                            ? 'rounded-full bg-[#00BEBD]/15 px-2 py-0.2 font-medium text-[#008483] dark:text-[#2dd4bf]'
                            : 'hover:text-[#008483] dark:hover:text-[#2dd4bf]'
                        }`}
                      >
                        {monitorStatus?.pausedByRisk ? (
                          <>
                            <span className="h-1.5 w-1.5 rounded-full bg-amber-500" />
                            监控风控暂停
                          </>
                        ) : monitorStatus?.pausedByWaterline ? (
                          <>
                            <span className="h-1.5 w-1.5 rounded-full bg-sky-500" />
                            待处理达水位（{monitorStatus.pendingQueueCount ?? 0}/{monitorStatus.waterlineLimit ?? 120}）
                          </>
                        ) : monitorStatus?.monitorEnabled || monitorEnabled ? (
                          <>
                            <span className="h-1.5 w-1.5 rounded-full bg-[#00BEBD] animate-pulse" />
                            定时每 {monitorStatus?.intervalMinutes ?? monitorIntervalMinutes} 分
                            {monitorStatus?.nextScanAt ? ` · 下次 ${monitorStatus.nextScanAt.slice(11, 16)}` : ''}
                          </>
                        ) : (
                          '定时未开'
                        )}
                      </button>
                    </Tooltip>
                  </>
                )}
                {monitorStatus?.lastRun && (
                  <>
                    <span className="opacity-40 hidden 2xl:inline">·</span>
                    <Tooltip content="点击展开最近执行记录与实时日志">
                      <button
                        type="button"
                        onClick={() => setHistoryToggleSignal((n) => n + 1)}
                        className="hidden 2xl:inline hover:text-foreground transition-colors tabular-nums cursor-pointer"
                      >
                        上次 {monitorStatus.lastRun.finishedAt?.slice(11, 16) || '-'}（扫 {monitorStatus.lastRun.scannedCount} / 新 {monitorStatus.lastRun.newJobCount}）
                      </button>
                    </Tooltip>
                  </>
                )}
              </div>
            </div>
          </div>
        }
        center={
          <FloatingTabBar ariaLabel={`${desc.displayName}主视图切换`}>
            <button
              type="button"
              role="tab"
              aria-selected={activeView === 'charts'}
              onClick={() => setActiveView('charts')}
              className={floatingTabButtonClass(activeView === 'charts', 'teal')}
            >
              <BiBarChart className="text-base" />
              <span>数据洞察</span>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={activeView === 'jobs'}
              onClick={() => setActiveView('jobs')}
              className={floatingTabButtonClass(activeView === 'jobs', 'teal')}
            >
              <BiListUl className="text-base" />
              <span>岗位列表</span>
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={activeView === 'advisor'}
              onClick={() => setActiveView('advisor')}
              className={floatingTabButtonClass(activeView === 'advisor', 'violet')}
            >
              <BiBrain className="text-base" />
              <span>AI 参谋</span>
              {advisorPoolMeta.active > 0 ? (
                <Tooltip content={`队列运行中 ${advisorPoolMeta.active} 项`}>
                  <span className="inline-flex h-2 w-2 rounded-full bg-violet-500 animate-pulse" />
                </Tooltip>
              ) : advisorPoolMeta.total > 0 ? (
                <span className="rounded-full bg-violet-500/15 text-violet-700 dark:text-violet-300 px-1.5 py-0.2 text-[10.5px] font-bold tabular-nums">
                  {advisorPoolMeta.total}
                </span>
              ) : null}
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={activeView === 'config'}
              onClick={() => setActiveView('config')}
              className={floatingTabButtonClass(activeView === 'config', 'teal')}
            >
              <BiCog className="text-base" />
              <span>平台配置</span>
              {(monitorEnabled || autoDeliverEnabled) && (
                <Tooltip content="已启用定时监控或自动投递">
                  <span className="h-1.5 w-1.5 rounded-full bg-[#00BEBD]" />
                </Tooltip>
              )}
            </button>
          </FloatingTabBar>
        }
        right={
          <>
          {desc.requiresLogin && checkingLogin ? (
            <Button size="sm" disabled className="h-9 rounded-full px-3.5 text-xs">
              <BiPlay className="mr-1" /> 检查登录…
            </Button>
          ) : desc.requiresLogin && !isLoggedIn && !hasSavedSession ? (
            <div data-tour-anchor="platform-fetch" className="inline-flex">
              <Button
                onClick={handleOpenLogin}
                disabled={openingLogin}
                size="sm"
                className="h-9 rounded-full bg-primary hover:bg-primary/90 text-primary-foreground px-4 text-xs shadow-sm"
              >
                <BiPlay className="mr-1 text-sm" /> {openingLogin ? '正在打开…' : `去登录 ${desc.shortLabel}`}
              </Button>
            </div>
          ) : isDelivering ? (
            <Button
              onClick={handleStopTask}
              disabled={stoppingTask}
              size="sm"
              className={`h-9 rounded-full text-white px-4 text-xs shadow-sm ${
                stoppingTask
                  ? 'bg-amber-500 hover:bg-amber-500 cursor-wait opacity-90'
                  : 'bg-rose-500 hover:bg-rose-600'
              }`}
            >
              {stoppingTask ? (
                <>
                  <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" /> 停止中…
                </>
              ) : (
                <>
                  <BiStop className="mr-1 text-sm" /> 停止任务
                </>
              )}
            </Button>
          ) : desc.supportsMonitor ? (() => {
            const activeBoundTracks = boundTracks.filter((t) => t.enabled)
            const activeTrackNames = activeBoundTracks.map((t) => t.name)
            const activeSelectedTrack = activeBoundTracks.find((t) => t.id === selectedTrackId)
            const effectiveRunMode = runMode === 'single' && !activeSelectedTrack ? 'monitor' : runMode
            const fullActionShort = effectiveAutoDeliver ? '深度投递' : '深度建库'
            const inRiskCooldown = Boolean(monitorStatus?.inRiskCooldown)
            const effectiveMonitorDetail = effectiveDetailClickLimit(monitorDetailClickLimit, inRiskCooldown)
            const effectiveFullDetail = effectiveDetailClickLimit(fullDetailClickLimit, inRiskCooldown)
            const todayDetailUsed = monitorStatus?.todayDetailFetchCount ?? 0
            const todayDetailRemaining = Math.max(0, monitorDailyDetailLimit - todayDetailUsed)
            const monitorScanHint = formatScanQuotaPhrase(monitorMaxScan, activeTrackNames.length)
            const fullScanHint = formatScanQuotaPhrase(fullMaxScan, activeTrackNames.length)
            const needsTrackSetup = !canStartScan(effectiveRunMode === 'single' ? activeSelectedTrack?.id : null)
            const primaryLabel = scanningNow
              ? '启动中…'
              : needsTrackSetup
              ? desc.overseas ? '设置采集来源' : '设置采集方向'
              : !desc.requiresLogin
              ? effectiveRunMode === 'full'
                ? '全量巡检'
                : '立即拉取'
              : effectiveRunMode === 'single' && activeSelectedTrack
              ? `单扫 · ${activeSelectedTrack.name}`
              : activeTrackNames.length === 0
              ? effectiveRunMode === 'full' ? fullActionShort : '增量快扫'
              : effectiveRunMode === 'full'
              ? activeTrackNames.length === 1
                ? `${effectiveAutoDeliver ? '深投' : '深度'} · ${activeTrackNames[0]}`
                : `${fullActionShort} (${activeTrackNames.length}轨)`
              : activeTrackNames.length === 1
              ? `快扫 · ${activeTrackNames[0]}`
              : `增量快扫 (${activeTrackNames.length}轨)`
            const targetHint =
              effectiveRunMode === 'single' && activeSelectedTrack
                ? `单轨定向快扫「${activeSelectedTrack.name}」 · `
                : activeTrackNames.length === 1
                ? `目标岗位：${activeTrackNames[0]} · `
                : activeTrackNames.length > 1
                ? `轮转扫描 ${activeTrackNames.length} 轨：${activeTrackNames.join('、')} · `
                : ''
            const primaryTooltip = needsTrackSetup
              ? scanSetupNotice
              : !desc.requiresLogin
              ? '立即从已订阅的央国企公开数据源低频拉取最新岗位与公告（免登录、不占浏览器）'
              : effectiveRunMode === 'full'
              ? `${targetHint}点击开始${effectiveAutoDeliver ? '深度采集并投递' : '深度建库采集'} · ${fullScanHint} · 详情上限 ${effectiveFullDetail}/轮`
              : `${targetHint}点击开始增量快扫 · ${monitorScanHint} · 自动去重刷新 · 低风控`
            const handlePrimaryClick = () => {
              if (needsTrackSetup) {
                setActiveView('config')
              } else if (effectiveRunMode === 'full') {
                void handleStartFull()
              } else if (effectiveRunMode === 'single' && activeSelectedTrack) {
                void handleScanNow(activeSelectedTrack.id)
              } else {
                void handleScanNow()
              }
            }
            return (
            <div ref={runMenuRef} data-tour-anchor="platform-fetch" className="relative inline-flex items-center">
              <div
                className={`inline-flex h-9 items-stretch rounded-full shadow-sm overflow-hidden transition-colors ${
                  effectiveRunMode === 'full'
                    ? 'bg-emerald-700 dark:bg-emerald-600 text-white'
                    : 'bg-primary text-primary-foreground'
                }`}
              >
                <Tooltip content={primaryTooltip}>
                  <button
                    type="button"
                    disabled={scanningNow}
                    onClick={handlePrimaryClick}
                    className="inline-flex h-full items-center gap-1.5 pl-3.5 pr-2.5 text-xs font-semibold hover:bg-black/10 transition-colors disabled:opacity-60 cursor-pointer"
                  >
                    {effectiveRunMode === 'full' ? (
                      <BiPlay className="text-base shrink-0" />
                    ) : (
                      <BiRadar className={`text-sm shrink-0 ${scanningNow ? 'animate-spin' : ''}`} />
                    )}
                    <span className="max-w-[116px] truncate">{primaryLabel}</span>
                  </button>
                </Tooltip>
                <span className="w-px bg-current opacity-25 my-2" />
                <button
                  type="button"
                  aria-label="切换扫描与采集模式"
                  aria-expanded={showRunMenu}
                  onClick={() => {
                    if (!showRunMenu) syncRunMenuPos()
                    setShowRunMenu((v) => !v)
                  }}
                  className="inline-flex items-center justify-center px-2 hover:bg-black/10 transition-colors cursor-pointer"
                >
                  <BiChevronDown className={`text-base transition-transform ${showRunMenu ? 'rotate-180' : ''}`} />
                </button>
              </div>

              {showRunMenu && runMenuPos && typeof document !== 'undefined' && createPortal(
                !desc.requiresLogin ? (
                  <div
                    ref={runDropdownRef}
                    style={{ top: `${runMenuPos.top}px`, right: `${runMenuPos.right}px` }}
                    className="fixed z-[9999] w-80 origin-top-right rounded-2xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#1a2130] shadow-2xl p-2 space-y-1.5 animate-in fade-in zoom-in-95 duration-150"
                  >
                    <div className="px-2.5 pt-0.5 pb-1 text-[11px] text-muted-foreground">
                      免登录公开源 · 无需区分深度建库与增量快扫
                    </div>

                    <button
                      type="button"
                      onClick={() => {
                        setRunMode('monitor')
                        setShowRunMenu(false)
                        void handleScanNow()
                      }}
                      className="w-full text-left rounded-xl p-2.5 transition-colors border border-teal-500/50 bg-teal-500/[0.08] hover:bg-teal-500/15"
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-sm font-semibold text-foreground flex items-center gap-1.5">
                          <BiRadar className="text-teal-600 dark:text-teal-400" />
                          立即巡检全部已订阅源
                        </span>
                        <span className="rounded-full bg-teal-600 text-white px-2 py-0.5 text-[10.5px] font-medium shrink-0">
                          首次 / 日常通用
                        </span>
                      </div>
                      <p className="mt-1 text-xs text-muted-foreground leading-relaxed">
                        纯 HTTP 一次性拉全已勾选的央国企官网与省市国资委公告，自动去重、0-Key 评分并沉降过期岗位，不启动浏览器。
                      </p>
                    </button>

                    <button
                      type="button"
                      onClick={handleOpenScheduleConfig}
                      className="w-full text-left rounded-xl p-2.5 transition-colors border border-transparent hover:bg-slate-100/80 dark:hover:bg-white/10"
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-sm font-semibold text-foreground flex items-center gap-1.5">
                          <BiCog className="text-slate-600 dark:text-slate-300" />
                          配置关注城市、官方源与定时巡检
                        </span>
                      </div>
                      <p className="mt-1 text-xs text-muted-foreground leading-relaxed">
                        增选省国资委、央企银行官网、添加自定义源，或导入外部 Excel/CSV 招聘表。
                      </p>
                    </button>

                    <div className="flex items-center justify-between pt-1.5 px-2.5 border-t border-slate-100 dark:border-white/10 text-[11px] text-muted-foreground">
                      <span>
                        已订阅源：{typeof monitorRecord?.subscribedSourceCount === 'number' ? Number(monitorRecord.subscribedSourceCount) : '-'} 个 · 定时：
                        {monitorStatus?.monitorEnabled || monitorEnabled ? `每 ${Math.round((monitorStatus?.intervalMinutes ?? monitorIntervalMinutes) / 60)} 小时` : '未开启'}
                      </span>
                      <button
                        type="button"
                        onClick={handleOpenScheduleConfig}
                        className="text-blue-600 dark:text-blue-400 hover:underline font-medium"
                      >
                        去配置 →
                      </button>
                    </div>
                  </div>
                ) : (
                <div
                  ref={runDropdownRef}
                  style={{ top: `${runMenuPos.top}px`, right: `${runMenuPos.right}px` }}
                  className="fixed z-[9999] w-80 origin-top-right rounded-2xl border border-[#d7e0ec] dark:border-white/[0.14] bg-white dark:bg-[#1a2130] shadow-2xl p-2 space-y-1.5 animate-in fade-in zoom-in-95 duration-150"
                >
                  <div className="px-2.5 pt-0.5 pb-1 text-[11px] text-muted-foreground">
                    选择采集模式后，点击顶部主按钮开始执行
                  </div>

                  {activeSelectedTrack && (
                    <button
                      type="button"
                      onClick={() => {
                        setRunMode('single')
                        setShowRunMenu(false)
                      }}
                      className={`w-full text-left rounded-xl p-2.5 transition-colors border ${
                        effectiveRunMode === 'single'
                          ? 'border-teal-500/60 bg-teal-500/10'
                          : 'border-teal-500/20 bg-teal-500/[0.04] hover:bg-teal-500/10'
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-sm font-semibold text-foreground flex items-center gap-1.5 truncate">
                          <BiRadar className="text-teal-600 dark:text-teal-400 shrink-0" />
                          <span className="truncate">仅快扫「{activeSelectedTrack.name}」</span>
                        </span>
                        <span className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium shrink-0 ${
                          effectiveRunMode === 'single'
                            ? 'bg-teal-600 text-white'
                            : 'bg-teal-500/15 text-teal-700 dark:text-teal-300'
                        }`}>
                          {effectiveRunMode === 'single' ? '✓ 当前模式' : '单轨定向'}
                        </span>
                      </div>
                      <p className="mt-1 text-xs text-muted-foreground leading-relaxed">
                        仅按当前选中的求职岗位关键词执行本轮增量快扫，不轮转其他岗位。
                      </p>
                    </button>
                  )}

                  <button
                    type="button"
                    onClick={() => {
                      setRunMode('monitor')
                      setShowRunMenu(false)
                    }}
                    className={`w-full text-left rounded-xl p-2.5 transition-colors border ${
                      effectiveRunMode === 'monitor'
                        ? 'border-blue-500/60 bg-blue-500/10'
                        : 'border-transparent hover:bg-blue-500/10 hover:border-blue-500/30'
                    }`}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-sm font-semibold text-foreground flex items-center gap-1.5">
                        <BiRadar className="text-blue-600 dark:text-blue-400" />
                        {activeTrackNames.length > 1 ? `轮转增量快扫（${activeTrackNames.length} 轨）` : '增量快扫'}
                      </span>
                      <span className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium shrink-0 ${
                        effectiveRunMode === 'monitor'
                          ? 'bg-blue-600 text-white'
                          : 'bg-blue-500/15 text-blue-700 dark:text-blue-300'
                      }`}>
                        {effectiveRunMode === 'monitor' ? '✓ 当前模式' : '日常推荐 · 低风控'}
                      </span>
                    </div>
                    <p className="mt-1 text-xs text-muted-foreground leading-relaxed">
                      {activeTrackNames.length > 0 ? `本轮扫描：${activeTrackNames.join('、')} · ` : ''}
                      {monitorScanHint}，老岗自动去重刷新在招时长与薪资异动，详情上限 {effectiveMonitorDetail}/轮{inRiskCooldown ? '（风控冷却减半）' : ''} · 今日剩余 {todayDetailRemaining}/{monitorDailyDetailLimit}。
                    </p>
                  </button>

                  <button
                    type="button"
                    onClick={() => {
                      setRunMode('full')
                      setShowRunMenu(false)
                    }}
                    className={`w-full text-left rounded-xl p-2.5 transition-colors border ${
                      effectiveRunMode === 'full'
                        ? 'border-emerald-500/60 bg-emerald-50/90 dark:bg-emerald-950/40'
                        : 'border-transparent hover:bg-emerald-50/80 dark:hover:bg-emerald-950/35 hover:border-emerald-500/30'
                    }`}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-sm font-semibold text-foreground flex items-center gap-1.5">
                        <BiPlay className="text-emerald-600 dark:text-emerald-400" />
                        {effectiveAutoDeliver ? '深度采集并投递' : '深度建库采集'}{activeTrackNames.length > 1 ? `（${activeTrackNames.length} 轨）` : ''}
                      </span>
                      <span className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium shrink-0 ${
                        effectiveRunMode === 'full'
                          ? 'bg-emerald-600 text-white'
                          : 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                      }`}>
                        {effectiveRunMode === 'full' ? '✓ 当前模式' : '首次建库 / 补全'}
                      </span>
                    </div>
                    <p className="mt-1 text-xs text-muted-foreground leading-relaxed">
                      {activeTrackNames.length > 0 ? `本轮采集：${activeTrackNames.join('、')} · ` : ''}
                      {fullScanHint}，仅对新岗与缺 JD 老岗按预算补抓详情（上限 {effectiveFullDetail}/轮{inRiskCooldown ? ' · 冷却减半' : ''} · 今日剩余 {todayDetailRemaining}/{monitorDailyDetailLimit}，{effectiveAutoDeliver ? '已开启自动投递' : '纯采集不投递'}）。
                    </p>
                  </button>

                  <div className="flex items-center justify-between pt-1.5 px-2.5 border-t border-slate-100 dark:border-white/10 text-[11px] text-muted-foreground">
                    <span>自动投递开关：{effectiveAutoDeliver ? '已开启' : '已关闭（纯采集）'}</span>
                    <button
                      type="button"
                      onClick={handleOpenScheduleConfig}
                      className="text-blue-600 dark:text-blue-400 hover:underline font-medium"
                    >
                      去配置 →
                    </button>
                  </div>
                </div>
                ),
                document.body
              )}
            </div>
            )
          })() : (
            <Button
              onClick={() => void handleStartFull()}
              size="sm"
              className="h-9 rounded-full bg-primary hover:bg-primary/90 text-primary-foreground px-4 text-xs shadow-sm"
            >
              <BiPlay className="mr-1 text-sm" /> {effectiveAutoDeliver ? '开始采集投递' : '开始纯采集'}
            </Button>
          )}

          {desc.supportsMonitor && (
            <Tooltip content="查看最近扫描执行记录与实时日志">
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => setHistoryToggleSignal((n) => n + 1)}
                className={`h-9 px-2.5 xl:px-3 text-xs gap-1.5 ${FLOATING_SECONDARY_BTN_CLASS}`}
              >
                <BiHistory className="text-base text-slate-500 dark:text-slate-400" />
                <span className="hidden xl:inline">记录</span>
                {missionMeta.recentRunCount > 0 && (
                  <span className="rounded-full bg-slate-100 dark:bg-white/10 px-1.5 py-0.2 text-[10.5px] tabular-nums text-foreground">
                    {missionMeta.recentRunCount}
                  </span>
                )}
              </Button>
            </Tooltip>
          )}
          </>
        }
      />

      {/* 轻量通知条 */}
      {notice && (
        <div
          className={`flex items-center justify-between gap-2 rounded-xl border px-3.5 py-2 text-xs ${
            notice.tone === 'info'
              ? 'border-amber-500/35 bg-amber-500/10 text-amber-900 dark:text-amber-200'
              : notice.success
              ? 'border-emerald-500/35 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200'
              : 'border-rose-500/35 bg-rose-500/10 text-rose-800 dark:text-rose-200'
          }`}
        >
          <span>{notice.text}</span>
          <button
            type="button"
            onClick={() => setNotice(null)}
            className="text-xs opacity-70 hover:opacity-100 shrink-0"
          >
            关闭
          </button>
        </div>
      )}

      {/* 登录后自动同步自选方向过渡态 */}
      {syncingPlatforms.length > 0 && (
        <div
          role="status"
          aria-live="polite"
          className="flex items-center gap-2 rounded-xl border border-[#00BEBD]/35 bg-[#00BEBD]/[0.07] px-3.5 py-2 text-xs text-teal-900 dark:text-teal-200"
        >
          <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
          <span>
            {syncingPlatforms.includes(platform)
              ? `已登录 ${desc.displayName}，正在自动同步平台自选方向，完成后页面将自动更新…`
              : `正在同步 ${syncingPlatforms.map((p) => getPlatformDescriptor(p).displayName).join('、')} 的自选方向，完成后方向列表将自动更新…`}
          </span>
        </div>
      )}

      {/* 实时任务掌控条（空闲态 0 占位） */}
      {desc.supportsMonitor && (
        <BossMissionControlBar
          platform={platform}
          refreshTrigger={monitorRefreshSeq}
          stopping={stoppingTask}
          fallbackTrackNames={boundTracks.filter((t) => t.enabled).map((t) => t.name)}
          hideIdleBar
          historyToggleSignal={historyToggleSignal}
          onMetaSync={setMissionMeta}
          runningHint={isDelivering}
          onStatusSync={syncMonitorStatus}
          onTaskCompleted={() => {
            triggerDataRefresh()
            triggerMonitorRefresh()
          }}
          onResumeScan={() => void handleScanNow()}
          onOpenLogin={desc.requiresLogin ? () => void handleOpenLogin() : undefined}
          onOpenScheduleConfig={handleOpenScheduleConfig}
        />
      )}

      {(() => {
        const visibleTracks = boundTracks.filter((t) => !t.baselineOnly)
        const directionBarProps = {
          platform,
          tracks: boundTracks,
          selectedTrackId,
          onSelect: handleSelectTrack,
          activeScanningTrackId: monitorStatus?.activeTrackId ?? null,
          boundTrackIds: boundTracks.filter((t) => t.enabled).map((t) => t.id),
          alwaysShow: true,
          emptyLabel: !desc.requiresLogin
            ? '全城浏览（未限定方向，按默认简历打分；也可点右侧关联方向）'
            : undefined,
          onOpenCollectionConfig: () => {
            setActiveView('config')
            if (typeof window !== 'undefined') window.scrollTo({ top: 0, behavior: 'smooth' })
          },
        }
        const embeddedDirectionBar = <TrackFilterBar embedded {...directionBarProps} />

        return (
          <>
            {activeView === 'advisor' && <TrackFilterBar {...directionBarProps} />}

            {/* 4 个统一主视图 */}
            {activeView === 'charts' && (
              <AnalysisContent
                platform={platform}
                viewMode="charts"
                selectedTrackId={selectedTrackId}
                availableTracks={visibleTracks}
                onSelectTrack={handleSelectTrack}
                directionBarSlot={embeddedDirectionBar}
                filters={sharedFilters}
                onFiltersChange={setSharedFilters}
                onNavigateToJobs={handleNavigateFromChartsToJobs}
                externalRefreshSignal={dataRefreshSeq}
              />
            )}

            {activeView === 'jobs' && (
              <AnalysisContent
                platform={platform}
                viewMode="jobs"
                jobSort={jobSort}
                onJobSortChange={setJobSort}
                onOpenCommuteMap={() => setActiveView('charts')}
                selectedTrackId={selectedTrackId}
                directionBarSlot={embeddedDirectionBar}
                filters={sharedFilters}
                onFiltersChange={setSharedFilters}
                onDataMutated={triggerMonitorRefresh}
                externalGradesIntent={jobsGradesIntent}
                externalRefreshSignal={dataRefreshSeq}
                focusJobId={jobsFocusJobId}
                onFocusJobConsumed={() => setJobsFocusJobId(null)}
                onTriggerScanNow={!desc.requiresLogin ? () => void handleScanNow() : undefined}
                onOpenConfig={
                  !desc.requiresLogin
                    ? () => {
                        setActiveView('config')
                        if (typeof window !== 'undefined') window.scrollTo({ top: 0, behavior: 'smooth' })
                      }
                    : undefined
                }
                emptyLocationSummary={!desc.requiresLogin ? headerLocation.label : undefined}
              />
            )}
          </>
        )
      })()}

      {activeView === 'advisor' && (
        <AiAdvisorPanel
          platform={platform}
          selectedTrackId={selectedTrackId}
          focusJobId={advisorFocusJobId}
          onFocusConsumed={() => setAdvisorFocusJobId(null)}
          externalRefreshSignal={dataRefreshSeq}
          onNavigateToJobs={() => setActiveView('jobs')}
          onDataMutated={() => {
            triggerMonitorRefresh()
            triggerDataRefresh()
          }}
          onPoolCountSync={setAdvisorPoolMeta}
        />
      )}

      {renderMonitorNotice?.({ monitorStatus, triggerMonitorRefresh })}

      {activeView === 'config' && (
        <div className="space-y-4">
          {onChangeEnableExpectFeed && onChangeEnableKeywordSearch ? (
            <PlatformExpectationsCard
              platform={platform}
              platformLabel={desc.displayName}
              tracks={platformTracks}
              boundTracks={boundTracks}
              isRunning={isDelivering}
              enableExpectFeed={enableExpectFeed}
              enableKeywordSearch={enableKeywordSearch}
              onChangeEnableExpectFeed={onChangeEnableExpectFeed}
              onChangeEnableKeywordSearch={onChangeEnableKeywordSearch}
              onAutoEnabled={() => {
                onExpectationsAutoEnabledRef.current?.()
                triggerMonitorRefresh()
              }}
              onTracksMutated={() => {
                triggerMonitorRefresh()
                triggerDataRefresh()
              }}
              onBindingsUpdated={(nextAll, nextBound) => {
                setPlatformTracks(nextAll)
                setBoundTracks(nextBound)
              }}
              onScanSingleTrack={desc.supportsMonitor ? (tid) => void handleScanNow(tid) : undefined}
              saveButtonSlot={renderConfigSaveAction?.({ triggerMonitorRefresh })}
              refreshTrigger={monitorRefreshSeq}
              autoSyncing={syncingPlatforms.includes(platform)}
            />
          ) : (
            <PlatformBoundTracksCard
              platform={platform}
              platformLabel={desc.displayName}
              allTracks={platformTracks}
              boundTracks={boundTracks}
              inheritedDefault={inheritedDefaultTracks}
              allowEmptySelection={!desc.requiresLogin || Boolean(desc.overseas)}
              isRunning={isDelivering}
              sticky={Boolean(renderConfigSaveAction)}
              rightSlot={renderConfigSaveAction?.({ triggerMonitorRefresh })}
              onBindingsUpdated={(nextAll, nextBound) => {
                setPlatformTracks(nextAll)
                setBoundTracks(nextBound)
                setInheritedDefaultTracks(false)
              }}
              onScanSingleTrack={desc.supportsMonitor ? (tid) => void handleScanNow(tid) : undefined}
            />
          )}
          {renderConfigPanel({
            monitorStatus,
            openMonitorSectionSignal,
            triggerDataRefresh,
            triggerMonitorRefresh,
            boundTracks,
          })}
        </div>
      )}

      {/* 退出登录确认弹框 */}
      <ConfirmDialog
        open={showLogoutDialog}
        onClose={() => setShowLogoutDialog(false)}
        onConfirm={handleLogout}
        tone="danger"
        icon={<BiLogOut className="h-[18px] w-[18px]" />}
        title={`退出 ${desc.displayName} 登录？`}
        description="仅清除本地登录 Cookie，已采集岗位与跟进记录不受影响。"
        confirmLabel="确认退出"
        loading={loggingOut}
        loadingLabel="退出中..."
      />

      {desc.requiresLogin && (
        <CommercialPlatformTour
          enabled={!checkingLogin && activeView !== 'config'}
          platformName={desc.displayName}
          isLoggedInOrSaved={isLoggedIn || hasSavedSession}
          onOpenConfig={() => {
            setActiveView('config')
            if (typeof window !== 'undefined') window.scrollTo({ top: 0, behavior: 'smooth' })
          }}
        />
      )}

      {renderOverlay?.({
        locationLabel: headerLocation.label,
        triggerScanNow: () => {
          setActiveView('jobs')
          void handleScanNow()
        },
        openConfig: () => {
          setActiveView('config')
          if (typeof window !== 'undefined') window.scrollTo({ top: 0, behavior: 'smooth' })
        },
        openJobs: () => setActiveView('jobs'),
      })}
    </div>
  )
}
