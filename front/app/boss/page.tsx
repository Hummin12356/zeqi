'use client'

// Boss platform settings, delivery controls, and configuration persistence.

import { useState, useEffect, useLayoutEffect, useRef, useCallback } from 'react'
import Image from 'next/image'
import Link from 'next/link'
import { createSSEWithBackoff } from '@/lib/sse'
import { createPortal } from 'react-dom'
import { BiSave, BiPlay, BiStop, BiLogOut, BiImage, BiZoomIn, BiX, BiRadar, BiSlider, BiChevronDown, BiBarChart, BiListUl, BiHistory, BiCog, BiBrain } from 'react-icons/bi'
import { ExternalLink, FileText, Loader2, MapPin, Send } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { CollapsibleSection } from '@/components/ui/collapsible-section'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Switch } from '@/components/ui/switch'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import BossBrandLogo from '@/app/boss/components/BossBrandLogo'
import BossMissionControlBar, { MonitorStatus } from '@/app/boss/components/BossMissionControlBar'
import AnalysisContent, { type BossFilterState, DEFAULT_BOSS_FILTER, type JobListSort, readJobFilterParams } from '@/app/boss/analysis/AnalysisContent'
import AiAdvisorPanel from '@/app/boss/analysis/AiAdvisorPanel'
import TrackFilterBar, { type SyncedDirectionMeta } from '@/app/components/TrackFilterBar'
import PlatformExpectationsCard, { type ExpectationBindingItem } from '@/app/components/PlatformExpectationsCard'
import CommercialPlatformTour from '@/app/components/workbench/CommercialPlatformTour'
import CollectionBudgetPresetsBar from '@/app/components/CollectionBudgetPresetsBar'
import PendingQueueWaterlineControl from '@/app/components/PendingQueueWaterlineControl'
import ManualBatchDeliverLimitCard from '@/app/components/ManualBatchDeliverLimitCard'
import UnrestrictedPlatformLimitsCard, { usePlatformLimitsMode } from '@/app/components/UnrestrictedPlatformLimitsCard'
import type { JobTrack } from '@/app/preferences/components/job-track-types'
import { API_BASE } from '@/lib/api'
import { getPlatformDescriptor, mergeAutoEnabledExpectFeed, normalizePlatformId, type PlatformId } from '@/lib/platforms'
import { resolveWorkbenchLocation } from '@/lib/track-location'
import {
  COLLECTION_LIMIT_BOUNDS,
  clampInt,
  effectiveDetailClickLimit,
  effectiveLimitMax,
  formatScanQuotaPhrase,
  getCollectionLimitWarnings,
  normalizeCollectionLimits,
  normalizeWaterlineLimits,
  UNRESTRICTED_LIMIT_MAX,
} from '@/lib/collection-limits'
import { fetchBossResumePreview, type BossResumePreview } from './resume-preview'

interface BossConfig {
  id?: number
  debugger?: number
  waitTime?: number
  keywords?: string
  cityCode?: string
  industry?: string
  jobType?: string
  experience?: string
  degree?: string
  salary?: string
  scale?: string
  stage?: string
  sayHi?: string
  enableAi?: number
  sendImgResume?: number
  allowRepeatChat?: number
  repeatChatMessages?: string
  filterDeadHr?: number
  deadStatus?: string
  autoGreet?: number
  monitorEnabled?: number
  monitorIntervalMinutes?: number
  monitorActiveHours?: string
  monitorMaxScan?: number
  fullMaxScan?: number
  monitorDetailClickLimit?: number
  fullDetailClickLimit?: number
  fullRefreshExisting?: number
  monitorDailyDetailLimit?: number
  monitorDetailCooldownHours?: number
  monitorRescanGrades?: string
  monitorPreferLatestSort?: number
  dailyGreetLimit?: number
  manualBatchDeliverLimit?: number
  enableExpectFeed?: number
  enableKeywordSearch?: number
  pendingQueueLimit?: number
  pendingQueueResumeLimit?: number
  defaultResumeId?: number | null
}

interface BossOption {
  id: number
  type: string
  name: string
  code: string
  // 可选的排序字段（来自后端/数据库），用于前端排序显示
  sort_order?: number
  sortOrder?: number
}

interface ResumeImageInfo {
  exists: boolean
  fileName?: string
  contentType?: string
  size?: number
  updatedAt?: number
  previewUrl?: string
}

interface BossResumeOption {
  id: number
  title: string
  fileName: string
  fileExt: string
  hasImageResume?: boolean
  imageUrl?: string | null
  imageSize?: number | null
  roleTags?: string[]
  active?: boolean
}

function formatNextScanCountdown(nextScanAt?: string | null, nowMs?: number): string {
  if (!nextScanAt) return ''
  const parsed = Date.parse(nextScanAt.replace(' ', 'T'))
  if (!Number.isFinite(parsed)) return ''
  const diffSec = Math.round((parsed - (nowMs ?? Date.now())) / 1000)
  if (diffSec <= 15) return '即将执行'
  if (diffSec < 60) return `${diffSec}秒后`
  const mins = Math.ceil(diffSec / 60)
  if (mins < 60) return `约 ${mins} 分钟后`
  const h = Math.floor(mins / 60)
  const rm = mins % 60
  return rm > 0 ? `约 ${h} 小时 ${rm} 分后` : `约 ${h} 小时后`
}

const RESCAN_GRADE_OPTIONS = ['S', 'A', 'B', 'C', 'D'] as const

function parseRescanGrades(raw?: string | null): string[] {
  if (raw == null) return ['S', 'A']
  const s = raw.trim()
  if (!s || s.toUpperCase() === 'NONE') return []
  const cleaned = s.startsWith('[') && s.endsWith(']') ? s.slice(1, -1) : s
  const set = new Set(
    cleaned
      .split(/[,，、;；\s]+/)
      .map((t) => t.replace(/^"|"$/g, '').trim().toUpperCase())
      .filter((t) => (RESCAN_GRADE_OPTIONS as readonly string[]).includes(t))
  )
  if (set.size === 0) return ['S', 'A']
  return RESCAN_GRADE_OPTIONS.filter((g) => set.has(g))
}

export default function BossPage() {
  const [config, setConfig] = useState<BossConfig>({
    keywords: '',
    cityCode: '',
    industry: '',
    jobType: '',
    experience: '',
    degree: '',
    salary: '',
    scale: '',
    stage: '',
    sendImgResume: 0,
    allowRepeatChat: 0,
    filterDeadHr: 0,
    autoGreet: 0,
    monitorEnabled: 0,
    monitorIntervalMinutes: 30,
    monitorActiveHours: '09:00-21:00',
    monitorMaxScan: 40,
    fullMaxScan: 120,
    monitorDetailClickLimit: 25,
    fullDetailClickLimit: 60,
    fullRefreshExisting: 0,
    monitorDailyDetailLimit: 150,
    monitorDetailCooldownHours: 24,
    monitorRescanGrades: 'S,A',
    monitorPreferLatestSort: 0,
    dailyGreetLimit: 30,
    enableExpectFeed: 0,
    enableKeywordSearch: 1,
    pendingQueueLimit: 120,
    pendingQueueResumeLimit: 90,
  })
  const savedExpectFeedRef = useRef(config.enableExpectFeed)
  const applyAutoEnabledExpectFeed = useCallback(() => {
    const previousSaved = savedExpectFeedRef.current
    savedExpectFeedRef.current = 1
    setConfig((prev) => mergeAutoEnabledExpectFeed(prev, previousSaved))
  }, [])
  const { mode, unrestricted: unrestrictedLimits } = usePlatformLimitsMode()
  const allowHigherLimits = mode?.unrestricted !== false
  const [showMonitorAdvanced, setShowMonitorAdvanced] = useState(false)
  const [savedCollectionConfig, setSavedCollectionConfig] = useState(() => ({
    ...normalizeCollectionLimits({}, false),
    monitorPreferLatestSort: 0,
  }))
  const latestCollectionConfigSignalRef = useRef(-Infinity)
  const applySavedCollectionConfig = (source: Partial<BossConfig>, observedAt: number) => {
    if (observedAt < latestCollectionConfigSignalRef.current) return
    latestCollectionConfigSignalRef.current = observedAt
    setSavedCollectionConfig({
      ...normalizeCollectionLimits(source, false, true),
      monitorPreferLatestSort: source.monitorPreferLatestSort ?? 0,
    })
  }
  const [monitorStatus, setMonitorStatus] = useState<MonitorStatus | null>(null)
  const [effectiveAutoGreet, setEffectiveAutoGreet] = useState(false)
  const latestAutoGreetSignalRef = useRef(-Infinity)
  const applyEffectiveAutoGreet = useCallback((enabled: boolean, observedAt: number) => {
    if (observedAt < latestAutoGreetSignalRef.current) return
    latestAutoGreetSignalRef.current = observedAt
    setEffectiveAutoGreet(enabled)
  }, [])
  const lastLoginSignalRef = useRef(-Infinity)
  const [monitorRefreshSeq, setMonitorRefreshSeq] = useState(0)
  const [dataRefreshSeq, setDataRefreshSeq] = useState(0)
  const [showRunMenu, setShowRunMenu] = useState(false)
  const [runMenuPos, setRunMenuPos] = useState<{ top: number; right: number } | null>(null)
  const runMenuRef = useRef<HTMLDivElement>(null)
  const runDropdownRef = useRef<HTMLDivElement>(null)
  const [scanningNow, setScanningNow] = useState(false)
  const [runMode, setRunMode] = useState<'monitor' | 'full' | 'single'>('monitor')
  const [openingLogin, setOpeningLogin] = useState(false)
  // 融合顶栏中间 4 态紧凑分段：数据洞察 / 岗位列表 / AI 参谋（独立深度研判与备战工作台）/ 平台配置
  const [activeView, setActiveView] = useState<'charts' | 'jobs' | 'advisor' | 'config'>('charts')
  const [jobSort, setJobSort] = useState<JobListSort>('score')
  const [advisorFocusJobId, setAdvisorFocusJobId] = useState<number | null>(null)
  const [jobsFocusJobId, setJobsFocusJobId] = useState<number | null>(null)
  const [advisorPoolMeta, setAdvisorPoolMeta] = useState<{ total: number; active: number }>({ total: 0, active: 0 })
  const [historyToggleSignal, setHistoryToggleSignal] = useState(0)
  const [missionMeta, setMissionMeta] = useState<{ recentRunCount: number; liveLogCount: number }>({
    recentRunCount: 0,
    liveLogCount: 0,
  })
  const [showAccountMenu, setShowAccountMenu] = useState(false)
  const [accountMenuPos, setAccountMenuPos] = useState<{ top: number; left: number } | null>(null)
  const accountMenuRef = useRef<HTMLDivElement>(null)
  const accountDropdownRef = useRef<HTMLDivElement>(null)
  const [jobsGradesIntent, setJobsGradesIntent] = useState<{ grades: string[]; seq: number; observationFilter?: "DEFAULT" | "ALL" } | null>(null)
  const [sharedFilters, setSharedFilters] = useState<BossFilterState>(DEFAULT_BOSS_FILTER)
  const [platformTracks, setPlatformTracks] = useState<JobTrack[]>([])
  const [boundTracks, setBoundTracks] = useState<JobTrack[]>([])
  const [requestedTrackId, setSelectedTrackId] = useState<number | null>(null)
  const selectedTrackId = boundTracks.find((track) => track.id === requestedTrackId)?.id ?? null
  const [syncedMetaByTrackId, setSyncedMetaByTrackId] = useState<Record<number, SyncedDirectionMeta>>({})
  const [cityOptions, setCityOptions] = useState<BossOption[]>([])
  const [favoriteCount, setFavoriteCount] = useState<number>(0)

  const handleSelectTrack = useCallback((tid: number | null) => {
    setSelectedTrackId(tid)
    try {
      window.localStorage.setItem('zeqi:selected-track:boss', tid != null ? String(tid) : 'all')
    } catch {}
    if (tid === null) {
      setSharedFilters((prev) =>
        prev.sourceFilter === 'PLATFORM_FAVORITE' ? { ...prev, sourceFilter: '' } : prev
      )
    }
  }, [])

  // 支持从首页指挥台直达具体视图、预设筛选或平台配置（纯客户端读取 URL 参数，兼容 Next.js 静态导出）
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
        const saved = window.localStorage.getItem('zeqi:selected-track:boss')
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
    const subtab = params.get('subtab')
    if (subtab === 'blacklist') {
      window.location.replace('/env-config?tab=blacklist')
      return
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
      setDataRefreshSeq((n) => n + 1)
    }
  }, [])

  const handleNavigateFromChartsToJobs = useCallback((intent: { location?: string; keyword?: string; grades?: string[]; filters?: BossFilterState; observationFilter?: "DEFAULT" | "ALL" }) => {
    if (intent.filters || intent.keyword !== undefined || intent.location !== undefined) {
      setSharedFilters((prev) => ({
        ...prev,
        ...intent.filters,
        ...(intent.keyword !== undefined ? { keyword: intent.keyword ?? '' } : {}),
        ...(intent.location !== undefined ? { location: intent.location ?? '' } : {}),
      }))
    }
    if (intent.grades !== undefined || intent.observationFilter) {
      setJobsGradesIntent((prev) => ({ grades: intent.grades ?? [], observationFilter: intent.observationFilter, seq: (prev?.seq ?? 0) + 1 }))
    }
    setActiveView('jobs')
  }, [])

  const triggerMonitorRefresh = useCallback(() => {
    setMonitorRefreshSeq((n) => n + 1)
  }, [])

  const triggerDataRefresh = useCallback(() => {
    setDataRefreshSeq((n) => n + 1)
  }, [])

  const handleOpenScheduleConfig = useCallback(() => {
    setActiveView('config')
    setShowRunMenu(false)
  }, [])
  // 关键词显示用（无括号无引号，逗号分隔）
  const [keywordsDisplay, setKeywordsDisplay] = useState<string>('')
  // 多选选中的代码集合（按括号列表保存）
  const [selectedIndustry, setSelectedIndustry] = useState<string[]>([])
  const [selectedExperience, setSelectedExperience] = useState<string[]>([])
  const [selectedDegree, setSelectedDegree] = useState<string[]>([])
  const [selectedScale, setSelectedScale] = useState<string[]>([])
  const [selectedStage, setSelectedStage] = useState<string[]>([])
  const [selectedSalary, setSelectedSalary] = useState<string[]>([])
  const [loading, setLoading] = useState(true)
  const [savingConfig, setSavingConfig] = useState(false)
  const [isLoggedIn, setIsLoggedIn] = useState(false)
  const [hasSavedSession, setHasSavedSession] = useState(false)
  const [isDelivering, setIsDelivering] = useState(false)
  const [stoppingTask, setStoppingTask] = useState(false)
  const stopRequestedAtRef = useRef<number | null>(null)
  const taskStartedAtRef = useRef(-Infinity)
  const seenRunningRef = useRef(false)
  const [checkingLogin, setCheckingLogin] = useState(true)
  const [syncingPlatforms, setSyncingPlatforms] = useState<PlatformId[]>([])
  const [showLogoutDialog, setShowLogoutDialog] = useState(false)
  const [loggingOut, setLoggingOut] = useState(false)
  const [showSaveDialog, setShowSaveDialog] = useState(false)
  // title 可选：这个弹框既用于保存结果，也用于投递启动失败等提示
  const [saveResult, setSaveResult] = useState<{ success: boolean; message: string; title?: string } | null>(null)
  const [showLogoutResultDialog, setShowLogoutResultDialog] = useState(false)
  const [logoutResult, setLogoutResult] = useState<{ success: boolean; message: string } | null>(null)
  const [resumeImage, setResumeImage] = useState<ResumeImageInfo>({ exists: false })
  const [bossResumes, setBossResumes] = useState<BossResumeOption[]>([])
  const [resolvedResume, setResolvedResume] = useState<BossResumePreview | null>(null)
  const [savedDefaultResumeId, setSavedDefaultResumeId] = useState<number | null>(null)
  const [draftResumePreview, setDraftResumePreview] = useState<{
    id: number | null
    preview: BossResumePreview | null
    error?: string
  } | null>(null)
  const [resumeImageCacheBuster, setResumeImageCacheBuster] = useState<number>(() => Date.now())
  const [showResumePreview, setShowResumePreview] = useState(false)
  const [nowClockMs, setNowClockMs] = useState<number>(() => Date.now())

  // 加载挂载到 Boss 平台的求职方向列表与平台自选期望元信息（供顶部方向主控条与一体化配置主卡共用）
  useEffect(() => {
    let cancelled = false
    fetch(`${API_BASE}/api/tracks/platform/boss`, { cache: 'no-store' })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (!cancelled && data?.success) {
          setPlatformTracks(Array.isArray(data.tracks) ? data.tracks : [])
          setBoundTracks(Array.isArray(data.boundTracks) ? data.boundTracks : [])
        }
      })
      .catch(() => {})

    fetch(`${API_BASE}/api/platforms/boss/expectations`, { cache: 'no-store' })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (cancelled || !data) return
        const map: Record<number, SyncedDirectionMeta> = {}
        const list: ExpectationBindingItem[] = Array.isArray(data.expectations) ? data.expectations : []
        for (const item of list) {
          if (item.trackId != null && !item.removedOnPlatform && !item.dismissed && !map[item.trackId]) {
            map[item.trackId] = {
              platformLabel: 'Boss',
              expectLabel: item.expectLabel,
              cityName: item.cityName,
              salaryDesc: item.salaryDesc,
            }
          }
        }
        setSyncedMetaByTrackId(map)
      })
      .catch(() => {})

    const favQs = new URLSearchParams({ page: '1', size: '1' })
    if (selectedTrackId != null) favQs.set('trackId', String(selectedTrackId))
    fetch(`${API_BASE}/api/scoring/boss/recommendations?${favQs.toString()}`, { cache: 'no-store' })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (!cancelled && data?.sourceCounts) {
          setFavoriteCount(Number(data.sourceCounts.PLATFORM_FAVORITE ?? 0))
        }
      })
      .catch(() => {})

    return () => {
      cancelled = true
    }
  }, [dataRefreshSeq, selectedTrackId])

  // 轻量同步「AI 参谋」顶栏角标计数（即使当前不在 AI 参谋页也能感知已研判数与队列运行状态）
  useEffect(() => {
    const qs = selectedTrackId != null ? `?trackId=${selectedTrackId}` : ''
    fetch(`${API_BASE}/api/scoring/boss/advisor/pool${qs}`, { cache: 'no-store' })
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (data?.success) {
          setAdvisorPoolMeta({
            total: Number(data.counts?.total ?? 0),
            active: Number(data.queueSummary?.activeTotal ?? data.counts?.active ?? 0),
          })
        }
      })
      .catch(() => {})
  }, [dataRefreshSeq, selectedTrackId])

  // 仅在开启定时监控时每 30 秒刷新一次倒计时文本（轻量且不影响图表）
  useEffect(() => {
    if (!monitorStatus?.monitorEnabled) return
    setNowClockMs(Date.now())
    const timer = setInterval(() => setNowClockMs(Date.now()), 30000)
    return () => clearInterval(timer)
  }, [monitorStatus?.monitorEnabled, monitorStatus?.nextScanAt])

  useEffect(() => {
    if (!showResumePreview) return

    const previousOverflow = document.body.style.overflow
    const handleEscape = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setShowResumePreview(false)
    }
    document.body.style.overflow = 'hidden'
    document.addEventListener('keydown', handleEscape)
    return () => {
      document.body.style.overflow = previousOverflow
      document.removeEventListener('keydown', handleEscape)
    }
  }, [showResumePreview])

  const syncRunMenuPos = useCallback(() => {
    const rect = runMenuRef.current?.getBoundingClientRect()
    if (!rect) return
    setRunMenuPos({
      top: rect.bottom + 8,
      right: Math.max(12, window.innerWidth - rect.right),
    })
  }, [])

  const syncAccountMenuPos = useCallback(() => {
    const rect = accountMenuRef.current?.getBoundingClientRect()
    if (!rect) return
    setAccountMenuPos({
      top: rect.bottom + 8,
      left: Math.max(12, Math.min(window.innerWidth - 252, rect.left)),
    })
  }, [])

  useLayoutEffect(() => {
    if (!showRunMenu) {
      setRunMenuPos(null)
      return
    }
    syncRunMenuPos()
    const handlePointerDown = (event: MouseEvent) => {
      const target = event.target as Node
      if (
        !runMenuRef.current?.contains(target) &&
        !runDropdownRef.current?.contains(target)
      ) {
        setShowRunMenu(false)
      }
    }
    const handleEsc = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setShowRunMenu(false)
    }
    window.addEventListener('resize', syncRunMenuPos)
    window.addEventListener('scroll', syncRunMenuPos, true)
    document.addEventListener('mousedown', handlePointerDown)
    document.addEventListener('keydown', handleEsc)
    return () => {
      window.removeEventListener('resize', syncRunMenuPos)
      window.removeEventListener('scroll', syncRunMenuPos, true)
      document.removeEventListener('mousedown', handlePointerDown)
      document.removeEventListener('keydown', handleEsc)
    }
  }, [showRunMenu, syncRunMenuPos])

  // 账号状态下拉菜单定位与点击外部关闭
  useLayoutEffect(() => {
    if (!showAccountMenu) {
      setAccountMenuPos(null)
      return
    }
    syncAccountMenuPos()
    const handlePointerDown = (event: MouseEvent) => {
      const target = event.target as Node
      if (
        !accountMenuRef.current?.contains(target) &&
        !accountDropdownRef.current?.contains(target)
      ) {
        setShowAccountMenu(false)
      }
    }
    const handleEsc = (event: KeyboardEvent) => {
      if (event.key === 'Escape') setShowAccountMenu(false)
    }
    window.addEventListener('resize', syncAccountMenuPos)
    window.addEventListener('scroll', syncAccountMenuPos, true)
    document.addEventListener('mousedown', handlePointerDown)
    document.addEventListener('keydown', handleEsc)
    return () => {
      window.removeEventListener('resize', syncAccountMenuPos)
      window.removeEventListener('scroll', syncAccountMenuPos, true)
      document.removeEventListener('mousedown', handlePointerDown)
      document.removeEventListener('keydown', handleEsc)
    }
  }, [showAccountMenu, syncAccountMenuPos])

  const applyLoginStatus = useCallback((logged: boolean, observedAt: number, savedSession?: boolean) => {
    if (observedAt < lastLoginSignalRef.current) return
    lastLoginSignalRef.current = observedAt
    setIsLoggedIn(logged)
    if (logged) {
      setHasSavedSession(false)
    } else if (typeof savedSession === 'boolean') {
      setHasSavedSession(savedSession)
    }
    setCheckingLogin(false)
  }, [])

  useEffect(() => {
    const configAbortController = new AbortController()
    void fetchAllData(configAbortController.signal)

    // 确保在客户端环境且 EventSource 可用
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') {
      console.warn('EventSource 不可用，无法连接SSE')
      setCheckingLogin(false)
      return () => {
        configAbortController.abort()
      }
    }

    let hasConnectedOnce = false
    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      onOpen: () => {
        console.log('[SSE] 连接已打开')
      },
      onError: (e, attempt, delay) => {
        console.warn(`[SSE] 连接错误，准备第${attempt}次重连，延迟 ${delay}ms`, e)
        setCheckingLogin(false)
      },
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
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
              const logged = Boolean(data.bossLoggedIn)
              const checked = Boolean(data.bossChecked ?? logged)
              const savedSession = Boolean(data.bossSavedSession)
              if (checked || logged) {
                applyLoginStatus(logged, event.timeStamp, savedSession)
              }
            } catch (error) {
              console.error('[SSE] 解析连接消息失败:', error)
            }
          },
        },
        {
          name: 'login-status',
          handler: (event) => {
            try {
              const data = JSON.parse(event.data)
              if (data.platform === 'boss') {
                const logged = Boolean(data.isLoggedIn)
                applyLoginStatus(logged, event.timeStamp, logged ? false : Boolean(data.savedSession))
              }
            } catch (error) {
              console.error('[SSE] 解析登录状态消息失败:', error)
            }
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
              if (sync?.platform) {
                const pid = normalizePlatformId(String(sync.platform))
                setSyncingPlatforms((prev) => prev.filter((item) => item !== pid))
              }
              if (sync.status === 'SUCCESS' || sync.status === 'EMPTY') triggerDataRefresh()
              if (sync.platform === 'boss') {
                if (sync.autoEnabledNow) {
                  applyAutoEnabledExpectFeed()
                }
                triggerMonitorRefresh()
              }
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })

    // 兜底：若启动阶段 SSE 较久未收到检查结果，12 秒后结束检查中转圈，并交由 monitorStatus 实时同步
    const checkFallbackTimer = window.setTimeout(() => {
      setCheckingLogin(false)
    }, 12000)

    return () => {
      configAbortController.abort()
      window.clearTimeout(checkFallbackTimer)
      client.close()
    }
  }, [applyAutoEnabledExpectFeed, applyLoginStatus, triggerDataRefresh, triggerMonitorRefresh])

  // 与后端 /api/boss/monitor/status 交叉对齐登录态与停止过渡态（避免仅依赖 SSE 导致状态滞后）
  const syncMonitorStatus = useCallback((status: MonitorStatus, requestStartedAt: number, snapshotChanged: boolean) => {
    if (snapshotChanged) setMonitorStatus(status)
    if (typeof status.autoGreet === 'boolean') applyEffectiveAutoGreet(status.autoGreet, requestStartedAt)
    if (requestStartedAt > lastLoginSignalRef.current && (status.bossLoginChecked || status.isLoggedIn)) {
      applyLoginStatus(Boolean(status.isLoggedIn), requestStartedAt, Boolean(status.bossSavedSession))
    }
    if (requestStartedAt < taskStartedAtRef.current || requestStartedAt < (stopRequestedAtRef.current ?? -Infinity)) return
    if (status.isRunning) {
      seenRunningRef.current = true
      setIsDelivering(true)
      if (status.stopping) setStoppingTask(true)
    } else if (seenRunningRef.current || requestStartedAt >= taskStartedAtRef.current + 1200) {
      seenRunningRef.current = false
      stopRequestedAtRef.current = null
      setStoppingTask(false)
      setIsDelivering(false)
    }
  }, [applyEffectiveAutoGreet, applyLoginStatus])

  const fetchAllData = async (signal?: AbortSignal, limitsOnly = false) => {
    const requestStartedAt = performance.now()
    try {
      const response = await fetch(`${API_BASE}/api/boss/config`, { cache: 'no-store', signal })
      if (signal?.aborted) return
      const data = await response.json()
      if (signal?.aborted) return
      if (limitsOnly) {
        if (!response.ok || !data.config) throw new Error('读取采集和投递额度失败')
        applySavedCollectionConfig(data.config, requestStartedAt)
        setConfig((prev) => ({
          ...prev,
          ...normalizeCollectionLimits(data.config, false, true),
          dailyGreetLimit: data.config.dailyGreetLimit ?? COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.default,
          manualBatchDeliverLimit: data.config.manualBatchDeliverLimit ?? COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.default,
        }))
        return
      }

      const fetchedResumeImage: ResumeImageInfo = data.resumeImage?.exists
        ? data.resumeImage
        : { exists: false }
      const fetchedResumes: BossResumeOption[] = Array.isArray(data.resumes) ? data.resumes : []
      const fetchedResolved: BossResumePreview | null = data.resolvedResume ?? null
      setResumeImage(fetchedResumeImage)
      setBossResumes(fetchedResumes)
      setResolvedResume(fetchedResolved)
      setSavedDefaultResumeId(data.config?.defaultResumeId ?? null)
      setDraftResumePreview(null)
      setResumeImageCacheBuster(Date.now())

      if (data.config) {
        savedExpectFeedRef.current = data.config.enableExpectFeed
        applySavedCollectionConfig(data.config, requestStartedAt)
        applyEffectiveAutoGreet(Number(data.config.autoGreet ?? 0) === 1, requestStartedAt)
        // 规范化城市编码：后端可能返回单值或括号列表，此处取第一个值用于下拉回显
        const normalizeCityCode = (raw?: string): string => {
          if (!raw) return ''
          const list = parseListString(raw)
          if (list.length > 0) return list[0]
          return raw
        }
        // 规范化职位类型：后端可能返回单值或括号列表，此处取第一个值用于下拉回显
        const normalizeJobType = (raw?: string): string => {
          if (!raw) return ''
          const list = parseListString(raw)
          if (list.length > 0) return list[0]
          return raw
        }
        const normalizedDefaultResumeId =
          typeof data.config.defaultResumeId === 'number' && data.config.defaultResumeId > 0
            ? data.config.defaultResumeId
            : null
        const matchedExplicit = normalizedDefaultResumeId
          ? fetchedResumes.find((r) => r.id === normalizedDefaultResumeId) ?? null
          : null
        const initialHasImg = matchedExplicit
          ? Boolean(matchedExplicit.hasImageResume)
          : Boolean(fetchedResolved?.hasImage || fetchedResumeImage.exists)

        const safeBossLimits = normalizeCollectionLimits(data.config, false, true)
        setConfig({
          ...data.config,
          allowRepeatChat: data.config.allowRepeatChat ?? 0,
          repeatChatMessages: data.config.repeatChatMessages ?? '',
          cityCode: normalizeCityCode(data.config.cityCode),
          jobType: normalizeJobType(data.config.jobType),
          defaultResumeId: normalizedDefaultResumeId,
          // 没有配套图片简历时不能保留开启状态，否则开关会处于“开启但不可用”。
          sendImgResume: initialHasImg ? (data.config.sendImgResume ?? 0) : 0,
          autoGreet: data.config.autoGreet ?? 0,
          monitorEnabled: data.config.monitorEnabled ?? 0,
          monitorIntervalMinutes: clampInt(
            data.config.monitorIntervalMinutes,
            COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.default,
            COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.min,
            COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.max
          ),
          monitorActiveHours: data.config.monitorActiveHours ?? '09:00-21:00',
          ...safeBossLimits,
          monitorDetailCooldownHours: clampInt(
            data.config.monitorDetailCooldownHours,
            COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.default,
            COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.min,
            COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.max
          ),
          monitorRescanGrades: data.config.monitorRescanGrades ?? 'S,A',
          monitorPreferLatestSort: data.config.monitorPreferLatestSort ?? 0,
          dailyGreetLimit: data.config.dailyGreetLimit ?? COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.default,
          manualBatchDeliverLimit: data.config.manualBatchDeliverLimit ?? COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.default,
        })
        // 将后端存储的关键词（可能是 JSON 数组或括号列表）转为展示用逗号分隔文本
        const toDisplayKeywords = (raw?: string): string => {
          if (!raw) return ''
          const s = raw.trim()
          // 尝试作为 JSON 数组解析
          if (s.startsWith('[') && s.endsWith(']')) {
            try {
              const arr = JSON.parse(s)
              if (Array.isArray(arr)) {
                return arr.map((v) => String(v).trim()).filter((v) => v.length > 0).join(', ')
              }
            } catch {
              // 非严格 JSON，如 [a,b]，走拆括号与逗号分隔
              const inner = s.slice(1, -1)
              return inner
                .split(',')
                .map((v) => v.trim().replace(/^"|"$/g, ''))
                .filter((v) => v.length > 0)
                .join(', ')
            }
          }
          // 普通文本：直接返回，去掉多余空格
          return s
        }
        setKeywordsDisplay(toDisplayKeywords(data.config.keywords))
        // 解析括号列表为数组
        setSelectedIndustry(parseListString(data.config.industry))
        setSelectedExperience(parseListString(data.config.experience))
        setSelectedDegree(parseListString(data.config.degree))
        setSelectedScale(parseListString(data.config.scale))
        setSelectedStage(parseListString(data.config.stage))
        setSelectedSalary(parseListString(data.config.salary))
      }
      if (data.options) {
        // 城市排序：仅在后端提供 sortOrder 时按其排序；否则保留后端返回顺序
        const cityList = data.options.city || []
        const cityHasOrder = cityList.some((o: BossOption) => o.sortOrder != null || o.sort_order != null)
        let sortedCity = cityHasOrder
          ? [...cityList]
              .map((o, idx) => ({ o, idx }))
              .sort((a, b) => {
                const ar = a.o.sortOrder ?? a.o.sort_order
                const br = b.o.sortOrder ?? b.o.sort_order
                if (ar == null && br == null) return a.idx - b.idx // 都无排序，保持原序
                if (ar == null) return 1 // 无排序的排在已排序之后，保持原序
                if (br == null) return -1
                if (ar !== br) return ar - br
                return a.idx - b.idx // 稳定排序
              })
              .map(({ o }) => o)
          : cityList

        // 兜底：如果后端未返回『不限』（code='0'），前端补充一个，确保可选
        const hasUnlimitedCity = sortedCity.some((c: BossOption) => c.code === '0' || c.name === '不限')
        if (!hasUnlimitedCity) {
          sortedCity = [{ id: -1, type: 'city', name: '不限', code: '0', sortOrder: 0 }, ...sortedCity]
        }
        setCityOptions(sortedCity)

        // 将配置中的中文值映射为代码，用于UI显示与选择匹配
        const toCodes = (opts: BossOption[], items: string[]) => {
          const codeSet = new Set(opts.map(o => o.code))
          return items.map(it => {
            if (codeSet.has(it)) return it
            const byName = opts.find(o => o.name === it)
            return byName ? byName.code : it
          })
        }

        // 城市：若当前为中文名，转换为对应的 code 以在下拉中回显
        const currentCityRaw = data.config?.cityCode || ''
        const currentCityHead = (() => {
          const list = parseListString(currentCityRaw)
          return list.length > 0 ? list[0] : currentCityRaw
        })()
        const cityMatchByCode = sortedCity.find((c: BossOption) => c.code === currentCityHead)
        const cityMatchByName = sortedCity.find((c: BossOption) => c.name === currentCityHead)
        const normalizedCityCode = cityMatchByCode ? cityMatchByCode.code : (cityMatchByName ? cityMatchByName.code : '0')
        setConfig(prev => ({ ...prev, cityCode: normalizedCityCode }))

        // 职位类型：若当前为中文名，转换为对应的 code 以在下拉中回显
        const currentJobTypeRaw = data.config?.jobType || ''
        const currentJobTypeHead = (() => {
          const list = parseListString(currentJobTypeRaw)
          return list.length > 0 ? list[0] : currentJobTypeRaw
        })()
        const jobTypeMatchByCode = (data.options.jobType || []).find((t: BossOption) => t.code === currentJobTypeHead)
        const jobTypeMatchByName = (data.options.jobType || []).find((t: BossOption) => t.name === currentJobTypeHead)
        const normalizedJobType = jobTypeMatchByCode ? jobTypeMatchByCode.code : (jobTypeMatchByName ? jobTypeMatchByName.code : '')
        setConfig(prev => ({ ...prev, jobType: normalizedJobType }))

        // HR活跃过滤开关：后端为 0/1，前端直接回显为数字
        const normalizedFilterDeadHr = (data.config?.filterDeadHr ?? 0)
        setConfig(prev => ({ ...prev, filterDeadHr: normalizedFilterDeadHr }))

        // 兼容旧配置里的选项名称，统一转换为平台编码。
        setSelectedIndustry(toCodes(data.options.industry || [], parseListString(data.config?.industry)))
        setSelectedExperience(toCodes(data.options.experience || [], parseListString(data.config?.experience)))
        setSelectedDegree(toCodes(data.options.degree || [], parseListString(data.config?.degree)))
        setSelectedScale(toCodes(data.options.scale || [], parseListString(data.config?.scale)))
        setSelectedStage(toCodes(data.options.stage || [], parseListString(data.config?.stage)))
        setSelectedSalary(toCodes(data.options.salary || [], parseListString(data.config?.salary)))
      }
    } catch (error) {
      if (signal?.aborted || (error instanceof DOMException && error.name === 'AbortError')) return
      console.error('Failed to fetch data:', error)
    } finally {
      if (!signal?.aborted) {
        setLoading(false)
      }
    }
  }

  // 工具：解析括号列表字符串为数组，如 "[a,b]" 或 "a,b"
  const parseListString = (raw?: string): string[] => {
    if (!raw) return []
    let s = raw.trim()
    if (s.startsWith('[') && s.endsWith(']')) {
      s = s.slice(1, -1)
    }
    if (!s) return []
    return s
      .split(',')
      .map(v => v.trim().replace(/^"|"$/g, ''))
      .filter(v => v.length > 0)
  }

  // 工具：将数组转为括号列表字符串
  const toBracketList = (list: string[]): string => {
    if (!list || list.length === 0) return ''
    return `[${list.join(',')}]`
  }

  const handleSave = async (silent: boolean = false, overrides?: Partial<BossConfig>) => {
    if (savingConfig) return
    setSavingConfig(true)
    try {
      // 组装要保存的负载：多选使用括号列表
      const effectiveDefaultResumeId =
        overrides && 'defaultResumeId' in overrides ? overrides.defaultResumeId : config.defaultResumeId
      const mergedConfig: BossConfig = {
        ...config,
        ...(overrides || {}),
      }
      const safeBossLimits = normalizeCollectionLimits(mergedConfig, false, true)
      const safeWaterline = normalizeWaterlineLimits(
        mergedConfig.pendingQueueLimit,
        mergedConfig.pendingQueueResumeLimit
      )
      const payload: BossConfig = {
        ...mergedConfig,
        ...safeBossLimits,
        ...safeWaterline,
        monitorIntervalMinutes: clampInt(
          mergedConfig.monitorIntervalMinutes,
          COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.default,
          COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.min,
          COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.max
        ),
        monitorDetailCooldownHours: clampInt(
          mergedConfig.monitorDetailCooldownHours,
          COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.default,
          COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.min,
          COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.max
        ),
        dailyGreetLimit: clampInt(
          mergedConfig.dailyGreetLimit,
          COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.default,
          COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.min,
          UNRESTRICTED_LIMIT_MAX
        ),
        manualBatchDeliverLimit: clampInt(
          mergedConfig.manualBatchDeliverLimit,
          COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.default,
          COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.min,
          UNRESTRICTED_LIMIT_MAX
        ),
        // 显式传 0 表示清除 Boss 覆盖、恢复自动跟随「简历中心」全局默认
        defaultResumeId:
          effectiveDefaultResumeId && effectiveDefaultResumeId > 0 ? effectiveDefaultResumeId : 0,
        // 关键词：前端发送逗号分隔的纯文本，后端统一组装为 JSON 列表
        keywords: keywordsDisplay,
        industry: toBracketList(selectedIndustry),
        experience: toBracketList(selectedExperience),
        degree: toBracketList(selectedDegree),
        scale: toBracketList(selectedScale),
        stage: toBracketList(selectedStage),
        salary: toBracketList(selectedSalary),
      }
      const response = await fetch(`${API_BASE}/api/boss/config`, {
        method: 'PUT',
        headers: {
          'Content-Type': 'application/json',
        },
        body: JSON.stringify(payload),
      })

      if (response.ok) {
        const savedAt = performance.now()
        savedExpectFeedRef.current = payload.enableExpectFeed
        const saved: BossConfig | null = await response.json().catch(() => null)
        if (saved) applySavedCollectionConfig(saved, savedAt)
        applyEffectiveAutoGreet(payload.autoGreet === 1, savedAt)
        // 后台非阻塞同步 Cookie（扫描运行中由后端直接跳过并返回，绝不阻塞保存反馈）
        void fetch(`${API_BASE}/api/cookie/save?platform=boss`, {
          method: 'POST',
          signal: typeof AbortSignal !== 'undefined' && typeof AbortSignal.timeout === 'function'
            ? AbortSignal.timeout(2500)
            : undefined,
        }).catch((e) => {
          console.warn('保存 Cookie 失败（Boss）:', e)
        })

        void fetchAllData()
        triggerMonitorRefresh()
        if (!silent) {
          setSaveResult({
            success: true,
            message: isDelivering
              ? '配置已保存（将在下一轮扫描生效，不影响当前正在运行的采集任务）。'
              : '配置已保存。',
          })
          setShowSaveDialog(true)
        }
      } else {
        // 保存失败：不弹框，记录日志
        console.warn('保存失败：后端返回非 2xx 状态')
        if (!silent) {
          setSaveResult({ success: false, message: '保存失败：后端返回异常状态。' })
          setShowSaveDialog(true)
        }
      }
    } catch (error) {
      console.error('Failed to save config:', error)
      // 保存失败：不弹框
      if (!silent) {
        setSaveResult({ success: false, message: '保存失败：网络或服务异常。' })
        setShowSaveDialog(true)
      }
    } finally {
      setSavingConfig(false)
    }
  }

  const formatFileSize = (size?: number) => {
    if (size == null) return ''
    return size >= 1024 * 1024
      ? `${(size / 1024 / 1024).toFixed(2)} MB`
      : `${Math.max(1, Math.round(size / 1024))} KB`
  }

  const defaultResumeId = config.defaultResumeId ?? null
  const previewingDraft = defaultResumeId !== savedDefaultResumeId
  useEffect(() => {
    if (!previewingDraft) return
    const controller = new AbortController()
    fetchBossResumePreview({ defaultResumeId }, controller.signal)
      .then((preview) => {
        if (!controller.signal.aborted) setDraftResumePreview({ id: defaultResumeId, preview })
      })
      .catch((error) => {
        if (!controller.signal.aborted) setDraftResumePreview({ id: defaultResumeId, preview: null, error: error.message })
      })
    return () => controller.abort()
  }, [defaultResumeId, previewingDraft])
  const draftPreview = draftResumePreview?.id === defaultResumeId ? draftResumePreview : null
  const effectiveResume = previewingDraft ? draftPreview?.preview : resolvedResume
  const resumePreviewUrl = effectiveResume?.hasImage && effectiveResume.imageUrl
    ? `${API_BASE}${effectiveResume.imageUrl}?v=${resumeImageCacheBuster}`
    : null
  const imageSize = effectiveResume?.imageUrl
    ? bossResumes.find((r) => r.imageUrl === effectiveResume.imageUrl)?.imageSize
      ?? (resumeImage.previewUrl === effectiveResume.imageUrl ? resumeImage.size : undefined)
    : undefined
  const resumeSourceLabel = effectiveResume?.source === 'PLATFORM_DEFAULT' ? 'Boss 默认版本'
    : effectiveResume?.source === 'ACTIVE_RESUME' ? '简历中心全局默认'
    : '历史版本'

  const handleStartDelivery = async (explicitTrackId?: number | null) => {
    setShowRunMenu(false)
    const hasTrack = typeof explicitTrackId === 'number' && explicitTrackId > 0
    if (!boundTracks.some((track) => track.enabled && (!hasTrack || track.id === explicitTrackId))) {
      setSaveResult({
        success: false,
        title: '尚未选择采集方向',
        message: '请先在「采集方向设置」为 Boss直聘启用要采集的方向。',
      })
      setShowSaveDialog(true)
      return
    }
    try {
      taskStartedAtRef.current = Infinity
      seenRunningRef.current = false
      setStoppingTask(false)
      setIsDelivering(true)
      const response = await fetch(`${API_BASE}/api/boss/start`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ expectedAutoGreet: effectiveAutoGreet, ...(hasTrack ? { trackId: explicitTrackId } : {}) }),
      })
      const data = await response.json()

      if (data.success) {
        taskStartedAtRef.current = performance.now()
        triggerMonitorRefresh()
      } else {
        taskStartedAtRef.current = -Infinity
        triggerMonitorRefresh()
        console.warn('启动失败：', data.message)
        setSaveResult({ success: false, title: '启动失败', message: data.message || '启动投递失败，请查看后端日志' })
        setShowSaveDialog(true)
        setIsDelivering(false)
      }
    } catch (error) {
      taskStartedAtRef.current = -Infinity
      console.error('Failed to start delivery:', error)
      setSaveResult({
        success: false,
        title: '启动失败',
        message: `无法连接后端服务（${API_BASE}），请确认服务已启动`,
      })
      setShowSaveDialog(true)
      setIsDelivering(false)
    }
  }

  const handleOpenBossLogin = async () => {
    try {
      setOpeningLogin(true)
      const response = await fetch(`${API_BASE}/api/boss/login`, { method: 'POST' })
      const data = await response.json().catch(() => ({}))
      if (data.alreadyLoggedIn) {
        applyLoginStatus(true, performance.now())
        triggerMonitorRefresh()
      }
      setSaveResult({
        success: Boolean(data.success),
        title: data.cancelled
          ? '已取消登录'
          : !data.success
          ? '打开受控浏览器失败'
          : data.alreadyLoggedIn
          ? '已登录 Boss'
          : '请在受控浏览器扫码登录',
        message: data.message || '已打开 Boss 登录页，请前往任务栏独立的受控浏览器窗口扫码登录。',
      })
      setShowSaveDialog(true)
    } catch (error) {
      console.error('Failed to open Boss login:', error)
      setSaveResult({
        success: false,
        title: '打开登录页失败',
        message: `无法连接后端服务（${API_BASE}）`,
      })
      setShowSaveDialog(true)
    } finally {
      setOpeningLogin(false)
    }
  }

  const handleScanNow = async (explicitTrackId?: number | null) => {
    setShowRunMenu(false)
    const hasTrack = typeof explicitTrackId === 'number' && explicitTrackId > 0
    if (!boundTracks.some((track) => track.enabled && (!hasTrack || track.id === explicitTrackId))) {
      setSaveResult({
        success: false,
        title: '尚未选择采集方向',
        message: '请先在「采集方向设置」为 Boss直聘启用要采集的方向。',
      })
      setShowSaveDialog(true)
      return
    }
    try {
      setScanningNow(true)
      const response = await fetch(`${API_BASE}/api/boss/monitor/scan-now`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ expectedAutoGreet: effectiveAutoGreet, ...(hasTrack ? { trackId: explicitTrackId } : {}) }),
      })
      const data = await response.json()
      if (data.success) {
        taskStartedAtRef.current = performance.now()
        seenRunningRef.current = false
        setStoppingTask(false)
        setIsDelivering(true)
        triggerMonitorRefresh()
      } else {
        triggerMonitorRefresh()
        setSaveResult({ success: false, title: '扫描启动失败', message: data.message || '无法启动扫描，请检查登录状态' })
        setShowSaveDialog(true)
      }
    } catch (error) {
      console.error('Failed to trigger scan:', error)
      setSaveResult({ success: false, title: '扫描启动失败', message: `无法连接后端服务（${API_BASE}）` })
      setShowSaveDialog(true)
    } finally {
      setScanningNow(false)
    }
  }

  const handleStopDelivery = async () => {
    if (stoppingTask) return
    stopRequestedAtRef.current = performance.now()
    setStoppingTask(true)
    try {
      const response = await fetch(`${API_BASE}/api/boss/stop`, {
        method: 'POST',
      })
      const data = await response.json().catch(() => ({}))

      if (response.ok && data.success) {
        // 不提前置 isDelivering=false；保持「停止中…」直到后端确认任务彻底停稳
        triggerMonitorRefresh()
        window.setTimeout(triggerMonitorRefresh, 600)
      } else {
        console.warn('停止失败：', data.message)
        stopRequestedAtRef.current = null
        setIsDelivering(false)
        setStoppingTask(false)
        triggerMonitorRefresh()
      }
    } catch (error) {
      console.error('Failed to stop delivery:', error)
      stopRequestedAtRef.current = null
      setStoppingTask(false)
      triggerMonitorRefresh()
    }
  }

  const triggerLogout = async () => {
    if (loggingOut) return
    setLoggingOut(true)
    try {
      const response = await fetch(`${API_BASE}/api/boss/logout`, { method: 'POST' })
      const data = await response.json().catch(() => ({}))
      if (response.ok && data.success) {
        applyLoginStatus(false, performance.now(), false)
        setIsDelivering(false)
        setStoppingTask(false)
        setLogoutResult({
          success: true,
          message: data.message || '已退出登录并清除本机登录状态。',
        })
        setShowLogoutResultDialog(true)
      } else {
        console.warn('退出登录失败：', data.message)
        triggerMonitorRefresh()
        setLogoutResult({ success: false, message: `退出登录失败：${data.message || '服务返回异常。'}` })
        setShowLogoutResultDialog(true)
      }
    } catch (error) {
      console.error('Failed to logout:', error)
      setLogoutResult({ success: false, message: '退出登录失败：网络或服务异常。' })
      setShowLogoutResultDialog(true)
    } finally {
      setLoggingOut(false)
      setShowLogoutDialog(false)
    }
  }

  if (loading) {
    return <div className="flex items-center justify-center h-screen">加载中...</div>
  }

  const countdownText = formatNextScanCountdown(monitorStatus?.nextScanAt, nowClockMs)
  const selectedRescanGrades = parseRescanGrades(config.monitorRescanGrades)
  const collectionLimitWarnings = getCollectionLimitWarnings(config, unrestrictedLimits)
  const toggleRescanGrade = (grade: string) => {
    const exists = selectedRescanGrades.includes(grade)
    const next = exists
      ? selectedRescanGrades.filter((g) => g !== grade)
      : RESCAN_GRADE_OPTIONS.filter((g) => g === grade || selectedRescanGrades.includes(g))
    setConfig((prev) => ({
      ...prev,
      monitorRescanGrades: next.length === 0 ? 'NONE' : next.join(','),
    }))
  }

  const bossFallbackCity = (() => {
    const code = (config.cityCode || '').trim()
    if (!code || code === '0') return ''
    const matched = cityOptions.find((c) => c.code === code || c.name === code)
    return matched && matched.name !== '不限' ? matched.name : ''
  })()
  const headerLocation = resolveWorkbenchLocation({
    platform: 'boss',
    boundTracks,
    selectedTrackId,
    syncedMetaByTrackId,
    fallbackCities: bossFallbackCity ? [bossFallbackCity] : [],
  })
  const locationHref = selectedTrackId != null ? `/preferences?trackId=${selectedTrackId}` : '/preferences'

  return (
    <div className="space-y-3.5">
      {/* 无框通透顶栏：左 平台身份态 | 中 独立居中悬浮胶囊 Tab | 右 核心扫描操作 + 记录 */}
      <div className="flex flex-wrap lg:flex-nowrap items-center justify-between gap-x-2 xl:gap-x-3 gap-y-2 2xl:grid 2xl:grid-cols-[minmax(0,1fr)_auto_minmax(0,1fr)] 2xl:items-center px-0.5 py-0.5">
        {/* 左：品牌 + 账号态（点击已登录展开退出入口） + 轻量运行摘要 */}
        <div data-tour-anchor="platform-identity" className="flex items-center gap-2 min-w-0 shrink-0">
          <BossBrandLogo className="h-9 w-9 rounded-xl shadow-sm shrink-0" />
          <div className="min-w-0">
            <div className="flex flex-wrap items-center gap-2">
              <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight">
                Boss直聘
              </h1>
              {checkingLogin ? (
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
                        : '已检测到本地缓存的 Boss 登录凭证，点击可唤醒采集页校验或清空 Cookie'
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
                          {isLoggedIn ? 'Boss 账号在线' : '本地凭证待命（休眠中）'}
                        </div>
                        <div className="text-[11px] text-muted-foreground mt-0.5">
                          {isLoggedIn
                            ? effectiveAutoGreet
                              ? `自动打招呼 · 上限 ${config.dailyGreetLimit ?? 30}/日`
                              : '纯采集模式（不自动发消息）'
                            : '采集时自动唤醒，或点击下方打开查验'}
                        </div>
                      </div>
                      <button
                        type="button"
                        disabled={openingLogin || isDelivering}
                        onClick={() => {
                          setShowAccountMenu(false)
                          void handleOpenBossLogin()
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
                  onClick={handleOpenBossLogin}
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
              </Tooltip>
              <span className="opacity-40">·</span>
              <span>{effectiveAutoGreet ? `自动打招呼 (${config.dailyGreetLimit ?? 30}/日)` : '纯采集模式'}</span>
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
                      : monitorStatus?.monitorEnabled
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
                  ) : monitorStatus?.monitorEnabled ? (
                    <>
                      <span className="h-1.5 w-1.5 rounded-full bg-[#00BEBD] animate-pulse" />
                      定时每 {monitorStatus.intervalMinutes ?? config.monitorIntervalMinutes ?? 30} 分
                      {monitorStatus.nextScanAt ? ` · 下次 ${monitorStatus.nextScanAt.slice(11, 16)}` : ''}
                    </>
                  ) : (
                    '定时未开'
                  )}
                </button>
              </Tooltip>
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

        {/* 中：居中悬浮白底胶囊 Tab 导航条 */}
        <div
          role="tablist"
          aria-label="Boss直聘主视图切换"
          className="inline-flex max-w-full flex-wrap lg:flex-nowrap items-center gap-0.5 rounded-full bg-white/95 dark:bg-[#1a2232]/95 p-1 border border-[#d7e0ec]/90 dark:border-white/[0.12] shadow-[0_2px_10px_rgba(15,23,42,0.06),0_1px_2px_rgba(15,23,42,0.04)] dark:shadow-[0_4px_14px_rgba(0,0,0,0.4)] 2xl:justify-self-center"
        >
          <button
            type="button"
            role="tab"
            aria-selected={activeView === 'charts'}
            onClick={() => setActiveView('charts')}
            className={`inline-flex items-center gap-1 xl:gap-1.5 whitespace-nowrap rounded-full px-2 xl:px-3.5 py-1.5 text-[12px] xl:text-[13px] font-medium transition-all cursor-pointer ${
              activeView === 'charts'
                ? 'bg-[#00BEBD]/14 dark:bg-[#00BEBD]/20 text-[#007a79] dark:text-[#2dd4bf] font-semibold shadow-[inset_0_0_0_1px_rgba(0,190,189,0.22)]'
                : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-slate-100 hover:bg-slate-100/70 dark:hover:bg-white/[0.06]'
            }`}
          >
            <BiBarChart className="text-[15px] xl:text-base shrink-0" />
            <span>数据洞察</span>
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeView === 'jobs'}
            onClick={() => setActiveView('jobs')}
            className={`inline-flex items-center gap-1 xl:gap-1.5 whitespace-nowrap rounded-full px-2 xl:px-3.5 py-1.5 text-[12px] xl:text-[13px] font-medium transition-all cursor-pointer ${
              activeView === 'jobs'
                ? 'bg-[#00BEBD]/14 dark:bg-[#00BEBD]/20 text-[#007a79] dark:text-[#2dd4bf] font-semibold shadow-[inset_0_0_0_1px_rgba(0,190,189,0.22)]'
                : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-slate-100 hover:bg-slate-100/70 dark:hover:bg-white/[0.06]'
            }`}
          >
            <BiListUl className="text-[15px] xl:text-base shrink-0" />
            <span>岗位列表</span>
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeView === 'advisor'}
            onClick={() => setActiveView('advisor')}
            className={`inline-flex items-center gap-1 xl:gap-1.5 whitespace-nowrap rounded-full px-2 xl:px-3.5 py-1.5 text-[12px] xl:text-[13px] font-medium transition-all cursor-pointer ${
              activeView === 'advisor'
                ? 'bg-violet-500/14 dark:bg-violet-500/20 text-violet-700 dark:text-violet-300 font-semibold shadow-[inset_0_0_0_1px_rgba(139,92,246,0.22)]'
                : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-slate-100 hover:bg-slate-100/70 dark:hover:bg-white/[0.06]'
            }`}
          >
            <BiBrain className="text-[15px] xl:text-base shrink-0" />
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
            className={`inline-flex items-center gap-1 xl:gap-1.5 whitespace-nowrap rounded-full px-2 xl:px-3.5 py-1.5 text-[12px] xl:text-[13px] font-medium transition-all cursor-pointer ${
              activeView === 'config'
                ? 'bg-[#00BEBD]/14 dark:bg-[#00BEBD]/20 text-[#007a79] dark:text-[#2dd4bf] font-semibold shadow-[inset_0_0_0_1px_rgba(0,190,189,0.22)]'
                : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-slate-100 hover:bg-slate-100/70 dark:hover:bg-white/[0.06]'
            }`}
          >
            <BiCog className="text-[15px] xl:text-base shrink-0" />
            <span>平台配置</span>
            {(config.monitorEnabled === 1 || effectiveAutoGreet) && (
              <Tooltip content="已启用定时监控或自动打招呼">
                <span className="h-1.5 w-1.5 rounded-full bg-[#00BEBD]" />
              </Tooltip>
            )}
          </button>
        </div>

        {/* 右：核心运行操作 + 记录 */}
        <div className="flex items-center gap-1.5 xl:gap-2 shrink-0 flex-nowrap 2xl:justify-self-end">
          {checkingLogin ? (
            <Button size="sm" disabled className="h-9 rounded-xl px-3.5 text-xs">
              <BiPlay className="mr-1" /> 检查登录…
            </Button>
          ) : !isLoggedIn && !hasSavedSession ? (
            <div data-tour-anchor="platform-fetch" className="inline-flex">
              <Button
                onClick={handleOpenBossLogin}
                disabled={openingLogin}
                size="sm"
                className="h-9 rounded-xl bg-primary hover:bg-primary/90 text-primary-foreground px-3.5 text-xs shadow-sm"
              >
                <BiPlay className="mr-1 text-sm" /> {openingLogin ? '正在打开…' : '去登录 Boss'}
              </Button>
            </div>
          ) : isDelivering ? (
            <Button
              onClick={handleStopDelivery}
              disabled={stoppingTask}
              size="sm"
              className={`h-9 rounded-xl text-white px-3.5 text-xs shadow-sm ${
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
          ) : (() => {
            const activeBoundTracks = boundTracks.filter((t) => t.enabled)
            const activeTrackNames = activeBoundTracks.map((t) => t.name)
            const activeSelectedTrack = activeBoundTracks.find((t) => t.id === selectedTrackId)
            const effectiveRunMode = runMode === 'single' && !activeSelectedTrack ? 'monitor' : runMode
            const fullActionShort = effectiveAutoGreet ? '深度投递' : '深度建库'
            const inRiskCooldown = Boolean(monitorStatus?.inRiskCooldown)
            const dailyDetailCap = savedCollectionConfig.monitorDailyDetailLimit
            const effectiveMonitorDetail = effectiveDetailClickLimit(savedCollectionConfig.monitorDetailClickLimit, inRiskCooldown)
            const effectiveFullDetail = effectiveDetailClickLimit(savedCollectionConfig.fullDetailClickLimit, inRiskCooldown)
            const todayDetailRemaining = Math.max(0, dailyDetailCap - (monitorStatus?.todayDetailFetchCount ?? 0))
            const preferLatestSort = savedCollectionConfig.monitorPreferLatestSort === 1
            const monitorScanHint = formatScanQuotaPhrase(savedCollectionConfig.monitorMaxScan, activeTrackNames.length)
            const fullScanHint = formatScanQuotaPhrase(savedCollectionConfig.fullMaxScan, activeTrackNames.length)
            const fullRefreshHint = savedCollectionConfig.fullRefreshExisting === 1
              ? '按预算重刷老岗'
              : effectiveAutoGreet
              ? '按预算补抓详情并处理待投递岗位'
              : '跳过完整且未变动的老岗'
            const primaryLabel = scanningNow
              ? '启动中…'
              : activeTrackNames.length === 0
              ? '设置采集方向'
              : effectiveRunMode === 'single' && activeSelectedTrack
              ? `单扫 · ${activeSelectedTrack.name}`
              : effectiveRunMode === 'full'
              ? activeTrackNames.length === 1
                ? `${effectiveAutoGreet ? '深投' : '深度'} · ${activeTrackNames[0]}`
                : `${fullActionShort} (${activeTrackNames.length}方向)`
              : activeTrackNames.length === 1
              ? `快扫 · ${activeTrackNames[0]}`
              : `快扫 · ${activeTrackNames.length} 个方向`
            const targetHint =
              effectiveRunMode === 'single' && activeSelectedTrack
                ? `定向快扫「${activeSelectedTrack.name}」 · `
                : activeTrackNames.length === 1
                ? `目标方向：${activeTrackNames[0]} · `
                : activeTrackNames.length > 1
                ? `轮转扫描 ${activeTrackNames.length} 个方向：${activeTrackNames.join('、')} · `
                : ''
            const primaryTooltip =
              activeTrackNames.length === 0
                ? '前往平台配置启用采集方向'
                : effectiveRunMode === 'full'
                ? `${targetHint}点击开始${effectiveAutoGreet ? '深度采集并投递' : '深度建库采集'} · ${fullScanHint} · 详情上限 ${effectiveFullDetail}/轮 · 今日剩余 ${todayDetailRemaining}/${dailyDetailCap}`
                : `${targetHint}点击开始增量快扫 · ${monitorScanHint}${preferLatestSort ? ' · 优先最新排序' : ''} · 低风控`
            const primaryBgClass =
              effectiveRunMode === 'full'
                ? 'bg-emerald-700 dark:bg-emerald-600 text-white'
                : 'bg-primary text-primary-foreground'
            const handlePrimaryClick = () => {
              if (activeTrackNames.length === 0) {
                setActiveView('config')
              } else if (effectiveRunMode === 'full') {
                void handleStartDelivery()
              } else if (effectiveRunMode === 'single' && activeSelectedTrack) {
                void handleScanNow(activeSelectedTrack.id)
              } else {
                void handleScanNow()
              }
            }
            return (
            /* 分体下拉主按钮：点右侧箭头切换模式（不自动启动），点左侧主区才开始执行 */
            <div ref={runMenuRef} data-tour-anchor="platform-fetch" className="relative inline-flex items-center">
              <div className={`inline-flex h-9 items-stretch rounded-xl shadow-sm overflow-hidden transition-colors ${primaryBgClass}`}>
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
                        仅按当前选中的求职岗位关键词与城市执行本轮增量快扫，不轮转其他岗位。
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
                        ? 'border-[#00BEBD]/60 bg-[#00BEBD]/10'
                        : 'border-transparent hover:bg-[#00BEBD]/10 hover:border-[#00BEBD]/30'
                    }`}
                  >
                    <div className="flex items-center justify-between gap-2">
                      <span className="text-sm font-semibold text-foreground flex items-center gap-1.5">
                        <BiRadar className="text-[#00BEBD]" />
                        {activeTrackNames.length > 1 ? `轮转增量快扫（${activeTrackNames.length} 轨）` : '增量快扫'}
                      </span>
                      <span className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium shrink-0 ${
                        effectiveRunMode === 'monitor'
                          ? 'bg-[#00BEBD] text-white'
                          : 'bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf]'
                      }`}>
                        {effectiveRunMode === 'monitor' ? '✓ 当前模式' : '日常推荐 · 低风控'}
                      </span>
                    </div>
                    <p className="mt-1 text-xs text-muted-foreground leading-relaxed">
                      {activeTrackNames.length > 0 ? `本轮扫描：${activeTrackNames.join('、')} · ` : ''}
                      {monitorScanHint}{preferLatestSort ? '（优先尝试切「最新」排序）' : ''}，老岗零点击刷新，详情上限 {effectiveMonitorDetail}/轮{inRiskCooldown ? '（风控冷却减半）' : ''} · 今日剩余 {todayDetailRemaining}/{dailyDetailCap}；遇安全验证立即暂停保护账号。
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
                        <BiPlay className="text-emerald-600 dark:text-emerald-400" /> {effectiveAutoGreet ? '深度采集并投递' : '深度建库采集'}{activeTrackNames.length > 1 ? `（${activeTrackNames.length} 轨）` : ''}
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
                      {fullScanHint}，{fullRefreshHint}，详情上限 {effectiveFullDetail}/轮{inRiskCooldown ? '（冷却减半）' : ''} · 今日剩余 {todayDetailRemaining}/{dailyDetailCap}；首次遇验证最多等 5 分钟，同轮第 2 次自动熔断护号。
                    </p>
                  </button>

                  <div className="flex items-center justify-between pt-1.5 px-2.5 border-t border-slate-100 dark:border-white/10 text-[11px] text-muted-foreground">
                    <span>打招呼开关：{effectiveAutoGreet ? '已开启' : '已关闭（纯采集）'}</span>
                    <button
                      type="button"
                      onClick={handleOpenScheduleConfig}
                      className="text-[#008483] dark:text-[#2dd4bf] hover:underline font-medium"
                    >
                      去配置 →
                    </button>
                  </div>
                </div>,
                document.body
              )}
            </div>
            )
          })()}

          {/* 执行记录与实时日志开关 */}
          <Tooltip content="查看最近扫描执行记录与实时日志">
            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={() => setHistoryToggleSignal((n) => n + 1)}
              aria-label={missionMeta.recentRunCount > 0 ? `查看执行记录（${missionMeta.recentRunCount} 条）` : "查看执行记录"}
              className="h-9 rounded-full bg-white/90 dark:bg-[#1a2232]/90 border-[#d7e0ec]/90 dark:border-white/[0.12] shadow-xs px-2.5 xl:px-3 text-xs gap-1.5"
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
        </div>
      </div>

      {/* 登录后自动同步自选方向过渡态 */}
      {syncingPlatforms.length > 0 && (
        <div
          role="status"
          aria-live="polite"
          className="flex items-center gap-2 rounded-xl border border-[#00BEBD]/35 bg-[#00BEBD]/[0.07] px-3.5 py-2 text-xs text-teal-900 dark:text-teal-200"
        >
          <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
          <span>
            {syncingPlatforms.includes('boss')
              ? '已登录 Boss直聘，正在自动同步平台自选方向，完成后页面将自动更新…'
              : `正在同步 ${syncingPlatforms.map((p) => getPlatformDescriptor(p).displayName).join('、')} 的自选方向，完成后方向列表将自动更新…`}
          </span>
        </div>
      )}

      {/* 按需任务掌控条（独立隔离 SSE + 秒级计时：空闲态 0 占位，仅运行中 / 风控暂停 / 点「记录」时出现） */}
      <BossMissionControlBar
        refreshTrigger={monitorRefreshSeq}
        stopping={stoppingTask}
        fallbackTrackNames={boundTracks.filter((t) => t.enabled).map((t) => t.name)}
        hideIdleBar
        historyToggleSignal={historyToggleSignal}
        onMetaSync={setMissionMeta}
        runningHint={isDelivering}
        onStatusSync={syncMonitorStatus}
        onTaskCompleted={triggerDataRefresh}
        onResumeScan={() => void handleScanNow()}
        onOpenLogin={() => void handleOpenBossLogin()}
        onOpenScheduleConfig={handleOpenScheduleConfig}
      />

      {(() => {
        const visibleTracks = boundTracks.filter((t) => !t.baselineOnly)
        const directionBarProps = {
          platform: 'boss',
          tracks: boundTracks,
          selectedTrackId,
          onSelect: handleSelectTrack,
          activeScanningTrackId: monitorStatus?.activeTrackId ?? null,
          boundTrackIds: boundTracks.filter((t) => t.enabled).map((t) => t.id),
          platformSyncedMetaByTrackId: syncedMetaByTrackId,
          favoriteCount,
          favoriteActive: sharedFilters.sourceFilter === 'PLATFORM_FAVORITE',
          onToggleFavorite: () => {
            const turningOn = sharedFilters.sourceFilter !== 'PLATFORM_FAVORITE'
            setSharedFilters((prev) => ({
              ...prev,
              sourceFilter: turningOn ? 'PLATFORM_FAVORITE' : '',
            }))
            if (turningOn && activeView === 'advisor') {
              setActiveView('jobs')
            }
          },
          alwaysShow: true,
          onOpenCollectionConfig: () => {
            setActiveView('config')
            if (typeof window !== 'undefined') window.scrollTo({ top: 0, behavior: 'smooth' })
          },
        }
        const embeddedDirectionBar = <TrackFilterBar embedded {...directionBarProps} />

        return (
          <>
            {activeView === 'advisor' && <TrackFilterBar {...directionBarProps} />}

            {/* 主视图区：默认优先「数据洞察」，平级切换「岗位列表」与宽幅舒展的「平台配置」 */}
            {activeView === 'charts' && (
              <AnalysisContent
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
                viewMode="jobs"
                jobSort={jobSort}
                onJobSortChange={setJobSort}
                onOpenCommuteMap={() => setActiveView('charts')}
                selectedTrackId={selectedTrackId}
                directionBarSlot={embeddedDirectionBar}
                filters={sharedFilters}
                onFiltersChange={setSharedFilters}
                onDataMutated={() => {
                  triggerMonitorRefresh()
                  setDataRefreshSeq((n) => n + 1)
                }}
                externalGradesIntent={jobsGradesIntent}
                externalRefreshSignal={dataRefreshSeq}
                focusJobId={jobsFocusJobId}
                onFocusJobConsumed={() => setJobsFocusJobId(null)}
              />
            )}
          </>
        )
      })()}

      {activeView === 'advisor' && (
        <AiAdvisorPanel
          selectedTrackId={selectedTrackId}
          focusJobId={advisorFocusJobId}
          onFocusConsumed={() => setAdvisorFocusJobId(null)}
          externalRefreshSignal={dataRefreshSeq}
          onNavigateToJobs={() => setActiveView('jobs')}
          onDataMutated={() => {
            triggerMonitorRefresh()
            setDataRefreshSeq((n) => n + 1)
          }}
          onPoolCountSync={setAdvisorPoolMeta}
        />
      )}

      {activeView === 'config' && (
        <div className="space-y-4">
          <PlatformExpectationsCard
            platform="boss"
            platformLabel="Boss直聘"
            tracks={platformTracks}
            boundTracks={boundTracks}
            isRunning={isDelivering}
            enableExpectFeed={config.enableExpectFeed === 1}
            enableKeywordSearch={config.enableKeywordSearch !== 0}
            onChangeEnableExpectFeed={(enabled) =>
              setConfig((prev) => ({ ...prev, enableExpectFeed: enabled ? 1 : 0 }))
            }
            onChangeEnableKeywordSearch={(enabled) =>
              setConfig((prev) => ({ ...prev, enableKeywordSearch: enabled ? 1 : 0 }))
            }
            onAutoEnabled={() => {
              applyAutoEnabledExpectFeed()
              triggerMonitorRefresh()
            }}
            onTracksMutated={() => {
              triggerMonitorRefresh()
              setDataRefreshSeq((n) => n + 1)
            }}
            onBindingsUpdated={(nextAll, nextBound) => {
              setPlatformTracks(nextAll)
              setBoundTracks(nextBound)
              setDataRefreshSeq((n) => n + 1)
            }}
            onScanSingleTrack={(tid) => void handleScanNow(tid)}
            saveButtonSlot={
              <Button
                type="button"
                size="sm"
                disabled={savingConfig}
                onClick={() => handleSave(false)}
                className="h-8 shrink-0 rounded-lg px-3 text-xs font-semibold shadow-sm"
              >
                {savingConfig ? (
                  <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
                ) : (
                  <BiSave className="mr-1.5 text-sm" />
                )}
                {savingConfig ? '保存中…' : '保存配置'}
              </Button>
            }
            refreshTrigger={monitorRefreshSeq}
            autoSyncing={syncingPlatforms.includes('boss')}
          />

          <div className="space-y-4">
              {/* 卡片 1：定时增量监控（纯开关驱动折叠：关闭即静默收起排期参数） */}
              <Card className={config.monitorEnabled === 1 ? 'border-primary/45' : undefined}>
                <CardHeader className={config.monitorEnabled === 1 || monitorStatus?.pausedByRisk ? 'pb-3' : 'py-4'}>
                  <div className="flex items-center justify-between gap-4">
                    <CardTitle className="flex flex-wrap items-center gap-2 text-base">
                      <BiRadar className={config.monitorEnabled === 1 ? 'text-primary' : 'text-slate-400'} />
                      <span>定时增量监控（雷达采集）</span>
                      <InfoTip
                        maxWidth={340}
                        content="开启后按设定间隔自动巡检最新岗位并推送企微；关闭时仅保留顶部「增量快扫」手动触发，不占后台定时器。"
                      />
                      {monitorStatus?.pausedByRisk ? (
                        <span className="inline-flex items-center gap-1 rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2.5 py-0.5 text-[11px] font-semibold">
                          ⚠ 风控验证暂停
                        </span>
                      ) : monitorStatus?.monitorEnabled && config.monitorEnabled !== 1 ? (
                        <span className="inline-flex items-center rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2.5 py-0.5 text-[11px] font-semibold">
                          待保存关闭（当前仍运行）
                        </span>
                      ) : monitorStatus?.monitorEnabled ? (
                        <span className="inline-flex items-center gap-1.5 rounded-full bg-primary/12 text-primary px-2.5 py-0.5 text-[11px] font-semibold">
                          <span className="h-1.5 w-1.5 rounded-full bg-primary animate-pulse" />
                          运行待命中
                          {monitorStatus.nextScanAt
                            ? ` · 下次 ${monitorStatus.nextScanAt.slice(11, 16)}${countdownText ? `（${countdownText}）` : ''}`
                            : ''}
                        </span>
                      ) : config.monitorEnabled === 1 ? (
                        <span className="inline-flex items-center rounded-full bg-primary/10 text-primary px-2.5 py-0.5 text-[11px] font-medium">
                          待保存生效
                        </span>
                      ) : (
                        <span className="inline-flex items-center rounded-full bg-slate-100 dark:bg-white/10 text-muted-foreground px-2.5 py-0.5 text-[11px] font-medium">
                          已关闭 · 仅手动快扫
                        </span>
                      )}
                    </CardTitle>
                    <Switch
                      id="monitorEnabled"
                      checked={config.monitorEnabled === 1}
                      onCheckedChange={(checked) =>
                        setConfig(prev => ({ ...prev, monitorEnabled: checked ? 1 : 0 }))
                      }
                      aria-label="定时自动刷新监控"
                    />
                  </div>
                </CardHeader>
                {(config.monitorEnabled === 1 || monitorStatus?.pausedByRisk) && (
                  <CardContent className="space-y-4">
                    {monitorStatus?.pausedByRisk && (
                      <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/40 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-800 dark:text-amber-300">
                        <span>
                          ⚠️ {monitorStatus.pauseReason || '监控已因风控验证自动暂停，请在 Chrome 完成滑块后恢复。'}
                        </span>
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          onClick={() => void handleScanNow()}
                          className="h-7 px-2.5 text-xs border-amber-500/50 text-amber-800 dark:text-amber-200 hover:bg-amber-500/20"
                        >
                          完成验证 · 立即恢复扫描
                        </Button>
                      </div>
                    )}

                    {config.monitorEnabled === 1 && (
                      <>
                        {/* 排期状态条（手动立即快扫统一收口至顶部栏「增量快扫」按钮） */}
                        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-primary/25 bg-primary/[0.06] dark:bg-primary/10 px-3.5 py-2.5 text-xs">
                          <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-slate-700 dark:text-slate-200">
                            {monitorStatus?.monitorEnabled ? (
                              <>
                                <span>允许时段：<strong className="text-foreground">{monitorStatus.activeHours || config.monitorActiveHours || '09:00-21:00'}</strong></span>
                                <span className="opacity-40">·</span>
                                <span>上次扫描：<strong className="text-foreground">{monitorStatus.lastScanAt ? monitorStatus.lastScanAt.slice(11, 16) : '暂无'}</strong></span>
                                {monitorStatus.lastRun && (
                                  <span className="text-muted-foreground tabular-nums">
                                    （扫 {monitorStatus.lastRun.scannedCount} / 新 {monitorStatus.lastRun.newJobCount}）
                                  </span>
                                )}
                                <span className="opacity-40">·</span>
                                <span className="text-primary font-semibold">
                                  下次预计：{monitorStatus.nextScanAt ? `${monitorStatus.nextScanAt.slice(11, 16)}${countdownText ? `（${countdownText}）` : ''}` : '即将排期'}
                                </span>
                              </>
                            ) : (
                              <span className="text-primary">
                                已开启定时开关，点击上方「保存配置」后约 15 秒自动启动首轮定时巡检。
                              </span>
                            )}
                          </div>
                        </div>

                        {/* 定时排期核心参数 */}
                        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2">
                          <div className="space-y-1.5">
                            <div className="flex h-5 items-center gap-1.5">
                              <Label htmlFor="monitorIntervalMinutes">刷新间隔（分钟）</Label>
                              <InfoTip content="最低 10 分钟，自动加 ±15% 随机抖动以降低风控概率。" />
                            </div>
                            <Input
                              id="monitorIntervalMinutes"
                              type="number"
                              min={COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.min}
                              max={COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.max}
                              value={config.monitorIntervalMinutes ?? 30}
                              onChange={e => {
                                const v = Number(e.target.value)
                                if (Number.isFinite(v)) setConfig(prev => ({ ...prev, monitorIntervalMinutes: Math.max(0, Math.trunc(v)) }))
                              }}
                              onBlur={() =>
                                setConfig(prev => ({
                                  ...prev,
                                  monitorIntervalMinutes: clampInt(
                                    prev.monitorIntervalMinutes,
                                    30,
                                    COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.min,
                                    COLLECTION_LIMIT_BOUNDS.monitorIntervalMinutes.max
                                  ),
                                }))
                              }
                            />
                          </div>
                          <div className="space-y-1.5">
                            <div className="flex h-5 items-center gap-1.5">
                              <Label htmlFor="monitorActiveHours">允许运行时段</Label>
                              <InfoTip content="格式 HH:mm-HH:mm，非此时段自动静默不扫描。" />
                            </div>
                            <Input
                              id="monitorActiveHours"
                              value={config.monitorActiveHours ?? '09:00-21:00'}
                              onChange={e => setConfig(prev => ({ ...prev, monitorActiveHours: e.target.value }))}
                              placeholder="09:00-21:00"
                            />
                          </div>
                        </div>
                      </>
                    )}
                  </CardContent>
                )}
              </Card>

              {/* 卡片 2：采集策略与风控预算（常驻独立区，快扫、深度建库与定时共用，不随定时开关跳位） */}
              <Card>
                <CardHeader className="pb-3">
                  <CardTitle className="flex flex-wrap items-center gap-2 text-base">
                    <BiSlider className="text-primary" />
                    <span>采集策略与风控预算</span>
                    <InfoTip
                      maxWidth={340}
                      content="以下扫描上限、排序偏好与详情页点击预算由顶部「增量快扫」、「深度建库采集」与「定时增量监控」共同遵守；超出安全硬顶将自动裁剪保护账号。"
                    />
                    <span className="inline-flex items-center rounded-full bg-slate-100 dark:bg-white/10 text-muted-foreground px-2.5 py-0.5 text-[11px] font-medium">
                      快扫 · 深度 · 定时共用
                    </span>
                  </CardTitle>
                </CardHeader>
                <CardContent className="space-y-3.5">
                  <UnrestrictedPlatformLimitsCard
                    variant="banner"
                    onModeChanged={() => void fetchAllData(undefined, true)}
                  />

                  <CollectionBudgetPresetsBar
                    values={config}
                    inRiskCooldown={Boolean(monitorStatus?.inRiskCooldown)}
                    onApplyPreset={(preset) =>
                      setConfig((prev) => ({
                        ...prev,
                        ...normalizeCollectionLimits({ ...prev, ...preset }, false, unrestrictedLimits),
                      }))
                    }
                  />

                  <PendingQueueWaterlineControl
                    idPrefix="boss"
                    pendingQueueLimit={config.pendingQueueLimit}
                    pendingQueueResumeLimit={config.pendingQueueResumeLimit}
                    pendingQueueCount={monitorStatus?.pendingQueueCount}
                    pausedByWaterline={monitorStatus?.pausedByWaterline}
                    onChange={(next) => setConfig((prev) => ({ ...prev, ...next }))}
                  />

                  <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                    <div className="rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] px-3.5 py-2.5 flex items-center justify-between gap-3">
                      <div className="inline-flex items-center gap-1.5 min-w-0">
                        <Label htmlFor="monitorMaxScan" className="text-xs font-medium whitespace-nowrap">
                          增量快扫每词上限（岗）
                        </Label>
                        <InfoTip content="增量快扫/定时监控按每个关键词逐词最多扫 N 岗（默认保护 5~150，老岗走 0 点击刷新，多轨轮转时自动平摊；解除安全上限后可自定义更高值）。" />
                      </div>
                      <Input
                        id="monitorMaxScan"
                        type="number"
                        min={COLLECTION_LIMIT_BOUNDS.monitorMaxScan.min}
                        max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.monitorMaxScan.max}
                        value={config.monitorMaxScan ?? 40}
                        onChange={e => {
                          const v = Number(e.target.value)
                          if (Number.isFinite(v)) setConfig(prev => ({ ...prev, monitorMaxScan: Math.max(0, Math.trunc(v)) }))
                        }}
                        onBlur={() =>
                          setConfig(prev => ({
                            ...prev,
                            ...normalizeCollectionLimits(prev, false, allowHigherLimits),
                          }))
                        }
                        className="h-8 w-24 text-right tabular-nums"
                      />
                    </div>

                    <div className="rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] px-3.5 py-2.5 flex items-center justify-between gap-3">
                      <div className="inline-flex items-center gap-1.5 min-w-0">
                        <Label htmlFor="fullMaxScan" className="text-xs font-medium whitespace-nowrap">
                          深度建库每词上限（岗）
                        </Label>
                        <InfoTip content="深度建库采集按每个关键词逐词最多滚动加载 N 岗（默认保护 20~300，默认 120；解除安全上限后可自定义更高值）。" />
                      </div>
                      <Input
                        id="fullMaxScan"
                        type="number"
                        min={COLLECTION_LIMIT_BOUNDS.fullMaxScan.min}
                        max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.fullMaxScan.max}
                        value={config.fullMaxScan ?? 120}
                        onChange={e => {
                          const v = Number(e.target.value)
                          if (Number.isFinite(v)) setConfig(prev => ({ ...prev, fullMaxScan: Math.max(0, Math.trunc(v)) }))
                        }}
                        onBlur={() =>
                          setConfig(prev => ({
                            ...prev,
                            ...normalizeCollectionLimits(prev, false, allowHigherLimits),
                          }))
                        }
                        className="h-8 w-24 text-right tabular-nums"
                      />
                    </div>
                  </div>

                  <div className="rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] px-3.5 py-2.5 flex items-center justify-between gap-3">
                    <div className="inline-flex items-center gap-1.5 min-w-0">
                      <Label htmlFor="monitorPreferLatestSort" className="text-xs font-medium cursor-pointer">
                        优先尝试切换「最新」排序（兼容回退）
                      </Label>
                      <InfoTip
                        maxWidth={340}
                        content="开启后，增量快扫与定时监控进入搜索列表页时优先尝试点击 Boss 网页「最新」排序控件；若当前账号或网页版本不提供该入口，将自动平滑回退默认推荐排序并在实时日志提示。"
                      />
                    </div>
                    <Switch
                      id="monitorPreferLatestSort"
                      checked={config.monitorPreferLatestSort === 1}
                      onCheckedChange={(checked) =>
                        setConfig((prev) => ({
                          ...prev,
                          monitorPreferLatestSort: checked ? 1 : 0,
                        }))
                      }
                      aria-label="优先尝试切换最新排序"
                    />
                  </div>

                  {/* 统一折叠区：低风控复扫预算与老岗抽检策略 */}
                  <CollapsibleSection
                    open={showMonitorAdvanced}
                    onOpenChange={setShowMonitorAdvanced}
                    variant="nested"
                    icon={<BiSlider className="text-sm" />}
                    title="低风控详情预算与老岗抽检策略"
                    summary={`快扫 ${config.monitorDetailClickLimit ?? 25}/轮 · 深度 ${config.fullDetailClickLimit ?? 60}/轮 · 每日 ${monitorStatus?.todayDetailFetchCount ?? 0}/${config.monitorDailyDetailLimit ?? 150} · 冷却 ${config.monitorDetailCooldownHours ?? 24}h · 抽检 ${selectedRescanGrades.length > 0 ? selectedRescanGrades.join('/') : '关'}`}
                    expandLabel="展开预算"
                    collapseLabel="收起"
                  >
                    <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
                      <div className="space-y-1.5">
                        <div className="flex h-5 items-center gap-1.5">
                          <Label htmlFor="monitorDetailClickLimit" className="text-xs font-medium">
                            快扫单轮详情上限
                          </Label>
                          <InfoTip
                            maxWidth={320}
                            content="增量快扫/定时监控整轮共享的详情页点开次数上限（2~50，不高于每日上限；老岗 0 点击不耗额度，超额纯新岗自动记断点顺延）。触发风控后 24 小时内自动减半。"
                          />
                        </div>
                        <Input
                          id="monitorDetailClickLimit"
                          type="number"
                          min={COLLECTION_LIMIT_BOUNDS.monitorDetailClickLimit.minBoss}
                          max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.monitorDetailClickLimit.max}
                          value={config.monitorDetailClickLimit ?? 25}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) setConfig((prev) => ({ ...prev, monitorDetailClickLimit: Math.max(0, Math.trunc(v)) }))
                          }}
                          onBlur={() =>
                            setConfig((prev) => ({
                              ...prev,
                              ...normalizeCollectionLimits(prev, false, allowHigherLimits),
                            }))
                          }
                        />
                      </div>

                      <div className="space-y-1.5">
                        <div className="flex h-5 items-center gap-1.5">
                          <Label htmlFor="fullDetailClickLimit" className="text-xs font-medium">
                            深度单轮详情上限
                          </Label>
                          <InfoTip
                            maxWidth={320}
                            content="深度建库采集整轮共享的详情页点开次数上限（默认保护 2~150，不高于每日上限；解除安全上限后可自定义更高值）。触发风控后 24 小时内自动减半。"
                          />
                        </div>
                        <Input
                          id="fullDetailClickLimit"
                          type="number"
                          min={COLLECTION_LIMIT_BOUNDS.fullDetailClickLimit.minBoss}
                          max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.fullDetailClickLimit.max}
                          value={config.fullDetailClickLimit ?? 60}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) setConfig((prev) => ({ ...prev, fullDetailClickLimit: Math.max(0, Math.trunc(v)) }))
                          }}
                          onBlur={() =>
                            setConfig((prev) => ({
                              ...prev,
                              ...normalizeCollectionLimits(prev, false, allowHigherLimits),
                            }))
                          }
                        />
                      </div>

                      <div className="space-y-1.5">
                        <div className="flex h-5 items-center justify-between gap-2">
                          <div className="inline-flex items-center gap-1.5">
                            <Label htmlFor="monitorDailyDetailLimit" className="text-xs font-medium">
                              每日详情总上限
                            </Label>
                            <InfoTip
                              maxWidth={320}
                              content="当日快扫、定时监控与深度建库共享的详情点击总保险丝（默认保护 2~300，解除安全上限后可自定义更高值，持久化落库重启不重置）。"
                            />
                          </div>
                          <span className="text-[11px] text-muted-foreground tabular-nums">
                            已用 <strong className="text-foreground">{monitorStatus?.todayDetailFetchCount ?? 0}</strong>
                          </span>
                        </div>
                        <Input
                          id="monitorDailyDetailLimit"
                          type="number"
                          min={COLLECTION_LIMIT_BOUNDS.monitorDailyDetailLimit.minBoss}
                          max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.monitorDailyDetailLimit.max}
                          value={config.monitorDailyDetailLimit ?? 150}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) setConfig((prev) => ({ ...prev, monitorDailyDetailLimit: Math.max(0, Math.trunc(v)) }))
                          }}
                          onBlur={() =>
                            setConfig((prev) => ({
                              ...prev,
                              ...normalizeCollectionLimits(prev, false, allowHigherLimits),
                            }))
                          }
                        />
                      </div>

                      <div className="space-y-1.5">
                        <div className="flex h-5 items-center gap-1.5">
                          <Label htmlFor="monitorDetailCooldownHours" className="text-xs font-medium">
                            老岗复查冷却（小时）
                          </Label>
                          <InfoTip
                            maxWidth={320}
                            content="已入库且命中下方抽检评级的老岗，距上次点详情满 N 小时后允许在预算内抽检一次详情（用于捕获 JD 改写与 HR 活跃度变化）；薪资/经验/学历变动与停招重开不受冷却限制。"
                          />
                        </div>
                        <Input
                          id="monitorDetailCooldownHours"
                          type="number"
                          min={COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.min}
                          max={COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.max}
                          value={config.monitorDetailCooldownHours ?? 24}
                          onChange={(e) => {
                            const v = Number(e.target.value)
                            if (Number.isFinite(v)) setConfig((prev) => ({ ...prev, monitorDetailCooldownHours: Math.max(0, Math.trunc(v)) }))
                          }}
                          onBlur={() =>
                            setConfig((prev) => ({
                              ...prev,
                              monitorDetailCooldownHours: clampInt(
                                prev.monitorDetailCooldownHours,
                                24,
                                COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.min,
                                COLLECTION_LIMIT_BOUNDS.monitorDetailCooldownHours.max
                              ),
                            }))
                          }
                        />
                      </div>
                    </div>

                    <div className="rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] px-3.5 py-2.5 flex items-center justify-between gap-3">
                      <div className="inline-flex items-center gap-1.5 min-w-0">
                        <Label htmlFor="fullRefreshExisting" className="text-xs font-medium cursor-pointer">
                          深度建库时强制重刷已有完整详情的老岗（默认关闭）
                        </Label>
                        <InfoTip
                          maxWidth={340}
                          content="默认关闭：深度建库采集跳过已存有完整 JD 且条件未变的老岗（仅零点击刷新在招状态），将宝贵详情额度留给纯新岗与缺失 JD 岗。仅在你需要强制全量重刷历史 JD 时临时开启。"
                        />
                      </div>
                      <Switch
                        id="fullRefreshExisting"
                        checked={config.fullRefreshExisting === 1}
                        onCheckedChange={(checked) =>
                          setConfig((prev) => ({
                            ...prev,
                            fullRefreshExisting: checked ? 1 : 0,
                          }))
                        }
                        aria-label="深度建库时强制重刷已有完整详情的老岗"
                      />
                    </div>

                    <div className="space-y-2 pt-1 border-t border-slate-200/70 dark:border-white/10">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="inline-flex items-center gap-1.5">
                          <Label className="text-xs font-medium">冷却到期后允许抽检详情的老岗评级</Label>
                          <InfoTip
                            maxWidth={340}
                            content="决定哪些评级的未投递老岗在冷却到期后会被抽检详情以追踪 JD 改写与 HR 活跃变化。默认仅 S/A；全不选则关闭周期抽检（纯新岗、薪资/经验/学历变动岗与停招重开岗仍不受影响）。"
                          />
                        </div>
                        <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
                          <button
                            type="button"
                            onClick={() => setConfig((prev) => ({ ...prev, monitorRescanGrades: 'S,A' }))}
                            className="rounded-md px-2 py-0.5 text-muted-foreground hover:text-foreground hover:bg-slate-200/60 dark:hover:bg-white/10 transition-colors"
                          >
                            默认 S/A
                          </button>
                          <button
                            type="button"
                            onClick={() => setConfig((prev) => ({ ...prev, monitorRescanGrades: 'S,A,B' }))}
                            className="rounded-md px-2 py-0.5 text-muted-foreground hover:text-foreground hover:bg-slate-200/60 dark:hover:bg-white/10 transition-colors"
                          >
                            扩至 S/A/B
                          </button>
                          <button
                            type="button"
                            onClick={() => setConfig((prev) => ({ ...prev, monitorRescanGrades: 'NONE' }))}
                            className="rounded-md px-2 py-0.5 text-muted-foreground hover:text-foreground hover:bg-slate-200/60 dark:hover:bg-white/10 transition-colors"
                          >
                            关闭抽检
                          </button>
                        </div>
                      </div>

                      <div className="flex flex-wrap items-center gap-2">
                        {RESCAN_GRADE_OPTIONS.map((grade) => {
                          const active = selectedRescanGrades.includes(grade)
                          return (
                            <button
                              key={grade}
                              type="button"
                              aria-pressed={active}
                              onClick={() => toggleRescanGrade(grade)}
                              className={`inline-flex items-center gap-1.5 rounded-lg border px-3 py-1 text-xs font-semibold transition-all cursor-pointer ${
                                active
                                  ? 'border-primary bg-primary/12 text-primary shadow-sm'
                                  : 'border-slate-200 dark:border-white/15 bg-white dark:bg-[#171d29] text-muted-foreground hover:border-slate-300 dark:hover:border-white/25'
                              }`}
                            >
                              <span>{grade} 级</span>
                              {active && <span className="text-[10px]">✓</span>}
                            </button>
                          )
                        })}
                        {selectedRescanGrades.length === 0 && (
                          <span className="text-[11px] text-muted-foreground">
                            已关闭老岗周期抽检（仅抓取纯新岗与列表条件变动岗）
                          </span>
                        )}
                      </div>
                    </div>

                    {collectionLimitWarnings.length > 0 && (
                      <div className="rounded-lg border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-[11.5px] text-amber-800 dark:text-amber-300 leading-relaxed space-y-0.5">
                        {collectionLimitWarnings.map((w) => (
                          <div key={w}>· {w}</div>
                        ))}
                        <div className="opacity-85 pt-0.5">
                          提示：若触发 Boss 滑块验证，系统会自动保护并在 24 小时内将单轮详情预算减半。
                        </div>
                      </div>
                    )}
                  </CollapsibleSection>
                </CardContent>
              </Card>

              {/* 卡片 3：无人值守自动批量打招呼（高敏外发开关独立隔离区） */}
              <Card className={config.autoGreet === 1 ? 'border-amber-400/70 dark:border-amber-500/40' : undefined}>
                <CardHeader className={config.autoGreet === 1 ? 'pb-3' : 'py-4'}>
                  <div className="flex items-center justify-between gap-4">
                    <CardTitle className="flex flex-wrap items-center gap-2 text-base">
                      <Send className={`h-4 w-4 shrink-0 ${config.autoGreet === 1 ? 'text-amber-600 dark:text-amber-400' : 'text-slate-400'}`} />
                      <span>自动批量打招呼</span>
                      <InfoTip
                        maxWidth={340}
                        content="仅控制「增量快扫 / 定时监控 / 全量采集」期间是否自动向 HR 发消息；关闭时为纯采集安全模式（0 LLM 消耗、绝不主动发信），手动点「打招呼」仍会先弹确认框。"
                      />
                      {config.autoGreet === 1 ? (
                        <span className="inline-flex items-center rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2.5 py-0.5 text-[11px] font-semibold">
                          已开启 · 今日 {monitorStatus?.todayDeliveredCount ?? 0} / {config.dailyGreetLimit ?? 30}
                        </span>
                      ) : (
                        <span className="inline-flex items-center rounded-full bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 px-2.5 py-0.5 text-[11px] font-medium">
                          纯采集安全模式（推荐）
                        </span>
                      )}
                    </CardTitle>
                    <Switch
                      id="autoGreet"
                      tone="caution"
                      checked={config.autoGreet === 1}
                      onCheckedChange={(checked) =>
                        setConfig(prev => ({ ...prev, autoGreet: checked ? 1 : 0 }))
                      }
                      aria-label="自动批量打招呼开关"
                    />
                  </div>
                </CardHeader>
                {config.autoGreet === 1 && (
                <CardContent className="space-y-4">
                  <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
                    <div className="space-y-1.5 rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] p-4">
                      <div className="flex h-5 items-center justify-between gap-2">
                        <div className="inline-flex items-center gap-1.5">
                          <Label htmlFor="dailyGreetLimit">每日自动打招呼上限</Label>
                          <InfoTip content="达到上限后自动退回纯采集推送，防止触发账号风控。" />
                        </div>
                        <span className="text-[11px] text-muted-foreground tabular-nums">
                          今日已发 <strong className="text-foreground">{monitorStatus?.todayDeliveredCount ?? 0}</strong> 次
                        </span>
                      </div>
                      <Input
                        id="dailyGreetLimit"
                        type="number"
                        min={COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.min}
                        max={allowHigherLimits ? undefined : COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.max}
                        value={config.dailyGreetLimit ?? 30}
                        onChange={e => {
                          const v = Number(e.target.value)
                          if (Number.isFinite(v)) setConfig(prev => ({ ...prev, dailyGreetLimit: Math.max(0, Math.trunc(v)) }))
                        }}
                        onBlur={() =>
                          setConfig(prev => ({
                            ...prev,
                            dailyGreetLimit: clampInt(
                              prev.dailyGreetLimit,
                              30,
                              COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.min,
                              effectiveLimitMax(COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.max, allowHigherLimits)
                            ),
                          }))
                        }
                      />
                      {(config.dailyGreetLimit ?? 30) > COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.max && (
                        <p className="text-[11px] text-rose-700 dark:text-rose-300 leading-4">
                          高风险提醒：已超过默认安全上限（{COLLECTION_LIMIT_BOUNDS.dailyDeliverLimit.max}），高频外发极易触发风控或封号，风险需自行承担。
                        </p>
                      )}
                    </div>

                    <div className="rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] p-4 flex items-center justify-between gap-3">
                      <div className="inline-flex items-center gap-1.5">
                        <Label htmlFor="allowRepeatChat" className="text-sm font-medium cursor-pointer">
                          允许向已沟通 Boss 再次发消息
                        </Label>
                        <InfoTip content="开启后遇到「继续沟通」会从下方话术库随机发一条；关闭时自动跳过防打扰。" />
                      </div>
                      <Switch
                        id="allowRepeatChat"
                        checked={config.allowRepeatChat === 1}
                        onCheckedChange={(checked) =>
                          setConfig(prev => ({ ...prev, allowRepeatChat: checked ? 1 : 0 }))
                        }
                        aria-label="向已沟通 Boss 再次发送消息"
                      />
                    </div>
                  </div>

                  {config.allowRepeatChat === 1 && (
                    <div className="space-y-1.5 rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] p-4">
                      <div className="flex h-5 items-center gap-1.5">
                        <Label htmlFor="repeatChatMessages" className="text-xs font-medium">
                          重复沟通消息话术库
                        </Label>
                        <InfoTip content="每行一条，遇到「继续沟通」时随机选取发送。" />
                      </div>
                      <textarea
                        id="repeatChatMessages"
                        rows={4}
                        value={config.repeatChatMessages ?? ''}
                        onChange={event => setConfig(prev => ({ ...prev, repeatChatMessages: event.target.value }))}
                        placeholder="每行填写一条二次跟进消息"
                        className="flex w-full rounded-xl border border-[#cbd5e1] dark:border-white/[0.16] bg-white dark:bg-[#0d111a] px-3.5 py-2.5 text-sm leading-6 text-foreground placeholder:text-slate-400 dark:placeholder:text-slate-500 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-blue-500/25 focus-visible:border-blue-500/70"
                      />
                    </div>
                  )}
                </CardContent>
                )}
              </Card>

              {/* 卡片 3.5：手动勾选批量确认打招呼上限（纯采集模式同样可用） */}
              <ManualBatchDeliverLimitCard
                actionLabel="打招呼"
                value={config.manualBatchDeliverLimit}
                dailyReferenceLimit={config.dailyGreetLimit ?? 30}
                todayDeliveredCount={monitorStatus?.todayDeliveredCount}
                onChange={(next) => setConfig((prev) => ({ ...prev, manualBatchDeliverLimit: next }))}
              />

              {/* 卡片 4：打招呼底稿与图片简历 */}
              <Card>
                <CardHeader className="pb-3">
                  <CardTitle className="flex items-center gap-2 text-base">
                    <BiImage className="text-primary" />
                    <span>打招呼底稿与选用简历</span>
                    <InfoTip content="手动点「打招呼」确认框与自动投递共用此默认底稿及选用简历模板；所有简历上传、PDF 一键转图与多版本管理统一在「简历中心」维护。" />
                  </CardTitle>
                </CardHeader>
                <CardContent className="space-y-4">
                  {/* 紧凑单行全局 AI 状态条 */}
                  {config.enableAi === 1 ? (
                    <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-violet-300/80 dark:border-violet-500/35 bg-violet-50/90 dark:bg-violet-950/25 px-3.5 py-2 text-xs text-violet-950 dark:text-violet-200">
                      <div className="flex items-center gap-1.5 font-semibold">
                        <span className="h-2 w-2 rounded-full bg-violet-500" />
                        <span>全局 AI 自动改写已开启（下方文本作参考/兜底底稿）</span>
                        <InfoTip
                          maxWidth={340}
                          content="自动投递时，下方文本作为参考底稿交由全局 AI 按岗位 JD 定制改写（AI 异常时兜底）；手动点「打招呼」时会先弹确认框，支持一键 AI 现场生成或手动微调。"
                        />
                      </div>
                      <Link href="/env-config?tab=ai-policy" className="shrink-0">
                        <Button
                          type="button"
                          size="sm"
                          variant="outline"
                          className="h-7 rounded-lg border-violet-400/60 bg-white dark:bg-[#171d29] text-violet-700 dark:text-violet-300 hover:bg-violet-100/70 dark:hover:bg-violet-900/40 text-xs font-medium"
                        >
                          查看 / 测试 AI 模板 →
                        </Button>
                      </Link>
                    </div>
                  ) : (
                    <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-[#d7e0ec] dark:border-white/15 bg-[#f8fafc] dark:bg-white/[0.03] px-3.5 py-2 text-xs text-slate-700 dark:text-slate-300">
                      <div className="flex items-center gap-1.5 font-medium text-foreground">
                        <span>当前使用固定底稿发送（全局 AI 自动改写未开启）</span>
                        <InfoTip content="自动投递将直接原样发送下方底稿；手动点「打招呼」确认框内仍可随时按需点击「AI 现场生成一句」。" />
                      </div>
                      <Link href="/env-config?tab=ai-policy" className="shrink-0">
                        <Button type="button" size="sm" variant="outline" className="h-7 rounded-lg text-xs">
                          去开启全局 AI →
                        </Button>
                      </Link>
                    </div>
                  )}

                  <div className="space-y-1.5 rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] p-4">
                    <div className="flex h-5 items-center gap-1.5">
                      <Label htmlFor="sayHi" className="text-sm font-medium">
                        默认打招呼语
                      </Label>
                      <InfoTip content="作为 AI 改写参考底稿；未开启 AI 或接口异常时作兜底话术直接发送。" />
                    </div>
                    <textarea
                      id="sayHi"
                      rows={3}
                      value={config.sayHi ?? ''}
                      onChange={event => setConfig(prev => ({ ...prev, sayHi: event.target.value }))}
                      placeholder="请输入你的自我介绍和求职意向"
                      className="flex w-full rounded-xl border border-[#cbd5e1] dark:border-white/[0.16] bg-white dark:bg-[#0d111a] px-3.5 py-2.5 text-sm leading-6 text-foreground placeholder:text-slate-400 dark:placeholder:text-slate-500 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-blue-500/25 focus-visible:border-blue-500/70 privacy-mask-strong"
                    />
                  </div>

                  <div className="grid gap-4 rounded-xl border border-[#d7e0ec]/80 dark:border-white/10 bg-[#f8fafc] dark:bg-white/[0.03] p-4 md:grid-cols-[minmax(0,1fr)_220px]">
                    <div className="space-y-3.5">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="inline-flex items-center gap-1.5">
                          <FileText className="h-4 w-4 text-teal-600 dark:text-teal-400" />
                          <Label htmlFor="bossDefaultResume" className="text-sm font-medium">
                            Boss 选用简历模板
                          </Label>
                          <InfoTip
                            maxWidth={340}
                            content="统一从「简历中心」选择该平台默认使用的简历版本（自动投递与 AI 打招呼共用其画像、打招呼简介与配套图片简历；手动单岗投递时仍可在确认框内临时切换版本）。"
                          />
                        </div>
                        <Link href="/resumes" className="shrink-0">
                          <Button type="button" size="sm" variant="outline" className="h-7 rounded-lg text-xs">
                            管理简历中心 →
                          </Button>
                        </Link>
                      </div>

                      <div className="space-y-1.5">
                        <Select
                          id="bossDefaultResume"
                          value={config.defaultResumeId ? String(config.defaultResumeId) : ''}
                          onChange={(e) => {
                            const raw = e.target.value
                            const nextId = raw ? Number(raw) : null
                            setDraftResumePreview(null)
                            setConfig((prev) => ({
                              ...prev,
                              defaultResumeId: nextId,
                            }))
                          }}
                          className="h-9 text-xs privacy-mask-strong"
                        >
                          <option value="">
                            自动跟随「简历中心」全局默认
                          </option>
                          {bossResumes.map((r) => (
                            <option key={r.id} value={String(r.id)}>
                              {r.title || r.fileName}（{r.fileExt.toUpperCase()}
                              {r.active ? ' · 全局默认' : ''}）
                            </option>
                          ))}
                        </Select>
                        <p className="text-[11px] text-muted-foreground">
                          选择不同版本会独立隔离其打招呼简介与图片简历，保存配置后对自动投递生效。
                        </p>
                      </div>

                      <div className="flex flex-wrap items-center justify-between gap-3 border-t border-border/60 pt-3">
                        <div className="space-y-0.5">
                          <div className="inline-flex items-center gap-1.5">
                            <Label htmlFor="sendImgResume" className="text-sm font-medium">
                              自动发送配套图片简历
                            </Label>
                            <InfoTip
                              maxWidth={320}
                              content="开启后作为默认选项：打招呼成功后自动补发当前选用简历的配套图片（手动确认框内也可单次临时勾选或取消）。"
                            />
                          </div>
                          {effectiveResume ? (
                            <p className="text-xs text-muted-foreground privacy-mask-strong">
                              {resumeSourceLabel}：{effectiveResume.title || '历史简历'}
                              {imageSize != null ? `（${formatFileSize(imageSize)}）` : ''}
                            </p>
                          ) : previewingDraft ? (
                            <p className="text-xs text-muted-foreground" role="status">
                              {draftPreview?.error || '正在解析所选简历…'}
                            </p>
                          ) : null}
                          {effectiveResume && !effectiveResume.hasImage && (
                            <p className="text-xs text-amber-600 dark:text-amber-400">
                              {bossResumes.length === 0 ? (
                                <>
                                  尚未上传简历，请先{' '}
                                  <Link href="/resumes" className="underline underline-offset-2 font-medium hover:text-amber-700">
                                    前往简历中心上传 →
                                  </Link>
                                </>
                              ) : (
                                <>
                                  当前版本尚未配置图片简历，可{' '}
                                  <Link href="/resumes" className="underline underline-offset-2 font-medium hover:text-amber-700">
                                    在简历中心一键从 PDF 生成或上传 →
                                  </Link>
                                </>
                              )}
                            </p>
                          )}
                        </div>
                        <Switch
                          id="sendImgResume"
                          disabled={!resumePreviewUrl}
                          checked={!!resumePreviewUrl && config.sendImgResume === 1}
                          onCheckedChange={(checked) =>
                            setConfig(prev => ({ ...prev, sendImgResume: checked ? 1 : 0 }))
                          }
                          aria-label="自动发送配套图片简历"
                        />
                      </div>
                    </div>
                    <div className="flex min-h-32 items-center justify-center overflow-hidden rounded-xl border border-[#d7e0ec] dark:border-white/10 bg-white dark:bg-[#0d111a]">
                      {resumePreviewUrl ? (
                        <button
                          type="button"
                          onClick={() => setShowResumePreview(true)}
                          className="group relative flex h-full w-full cursor-zoom-in items-center justify-center focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-primary focus-visible:ring-inset"
                          aria-label="放大查看图片简历"
                          title="点击查看大图"
                        >
                          <Image
                            src={resumePreviewUrl}
                            alt="图片简历预览"
                            width={220}
                            height={224}
                            unoptimized
                            className="max-h-44 w-full object-contain privacy-mask-strong"
                          />
                          <span className="absolute inset-x-0 bottom-0 flex items-center justify-center gap-1 bg-black/60 py-1 text-xs text-white opacity-0 transition-opacity group-hover:opacity-100 group-focus-visible:opacity-100">
                            <BiZoomIn className="text-base" /> 点击查看大图
                          </span>
                        </button>
                      ) : (
                        <div className="px-4 text-center text-xs text-muted-foreground space-y-1">
                          <div>{previewingDraft && !draftPreview ? '正在解析简历…' : effectiveResume ? '当前版本未配图' : '简历预览不可用'}</div>
                          <Link href="/resumes" className="inline-block text-[11px] text-teal-600 dark:text-teal-400 hover:underline">
                            去简历中心配置 →
                          </Link>
                        </div>
                      )}
                    </div>
                  </div>
                </CardContent>
              </Card>
            </div>
        </div>
      )}

      {/* 图片简历大图预览 */}
      {showResumePreview && resumePreviewUrl && createPortal(
        <div
          className="fixed inset-0 z-[100] overflow-auto bg-black/85 p-4 backdrop-blur-sm sm:p-8"
          role="dialog"
          aria-modal="true"
          aria-label="图片简历大图预览"
          onMouseDown={(event) => {
            if (event.target === event.currentTarget) setShowResumePreview(false)
          }}
        >
          <button
            type="button"
            onClick={() => setShowResumePreview(false)}
            className="fixed right-4 top-4 z-[101] inline-flex h-12 w-12 items-center justify-center rounded-full border-2 border-white bg-white text-3xl text-gray-900 shadow-[0_4px_20px_rgba(0,0,0,0.65)] transition duration-200 hover:border-red-500 hover:bg-red-500 hover:text-white hover:scale-105 focus-visible:outline-none focus-visible:ring-4 focus-visible:ring-white/70 sm:right-6 sm:top-6"
            aria-label="关闭大图预览"
            title="关闭（Esc）"
          >
            <BiX />
          </button>
          <div className="flex min-h-full items-start justify-center py-10">
            <Image
              src={resumePreviewUrl}
              alt="图片简历大图"
              width={1400}
              height={2000}
              unoptimized
              priority
              className="h-auto w-[94vw] max-w-[1200px] rounded-md bg-white shadow-2xl privacy-mask-strong"
              onMouseDown={(event) => event.stopPropagation()}
            />
          </div>
        </div>,
        document.body
      )}

      {/* 退出确认弹框 */}
      <ConfirmDialog
        open={showLogoutDialog}
        onClose={() => setShowLogoutDialog(false)}
        onConfirm={triggerLogout}
        tone="danger"
        icon={<BiLogOut className="h-[18px] w-[18px]" />}
        title="退出 Boss 直聘登录？"
        description="仅清除本地登录 Cookie，已采集岗位与跟进记录不受影响。"
        confirmLabel="确认退出"
        loading={loggingOut}
        loadingLabel="退出中..."
      />

      {/* 退出登录结果弹框 */}
      <ConfirmDialog
        open={Boolean(showLogoutResultDialog && logoutResult)}
        onClose={() => setShowLogoutResultDialog(false)}
        tone={logoutResult?.success ? 'success' : 'danger'}
        title={logoutResult?.success ? '退出登录成功' : '退出登录失败'}
        description={logoutResult?.message}
        hideCancel
        confirmLabel="知道了"
      />

      {/* 保存与操作结果弹框 */}
      <ConfirmDialog
        open={Boolean(showSaveDialog && saveResult)}
        onClose={() => setShowSaveDialog(false)}
        tone={saveResult?.success ? 'success' : 'danger'}
        title={saveResult?.title ?? (saveResult?.success ? '保存成功' : '保存失败')}
        description={saveResult?.message}
        hideCancel
        confirmLabel="知道了"
      />

      <CommercialPlatformTour
        enabled={!checkingLogin && activeView !== 'config'}
        platformName="Boss直聘"
        isLoggedInOrSaved={isLoggedIn || hasSavedSession}
        onOpenConfig={() => {
          setActiveView('config')
          if (typeof window !== 'undefined') window.scrollTo({ top: 0, behavior: 'smooth' })
        }}
      />
    </div>
  )
}
