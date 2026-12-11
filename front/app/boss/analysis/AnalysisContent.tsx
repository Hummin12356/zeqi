"use client"

import { memo, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from "react"
import { createPortal } from "react-dom"
import Link from "next/link"
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Select } from "@/components/ui/select"
import { Label } from "@/components/ui/label"
import { InfoTip, Tooltip } from "@/components/ui/tooltip"
import PageHeader from "@/app/components/PageHeader"
import { emitJobFeedbackPrompt } from "@/app/components/FeedbackReasonToast"
import { createTimeoutSignal, isImeSafeEnter } from "@/lib/utils"
import BossGreetingConfirmModal, {
  type GreetingDeliveryOptions,
  type GreetingTargetJob,
} from "@/app/boss/components/BossGreetingConfirmModal"
import PlatformSingleDeliverModal, {
  type SingleDeliverFailure,
  type SingleDeliverTargetJob,
} from "@/app/components/workbench/PlatformSingleDeliverModal"
import BatchDeliverModal, {
  DEFAULT_MANUAL_BATCH_LIMIT,
  fetchBatchDeliverStatus,
  getBatchDeliveryExclusionReason,
  isEligibleForQuickSelect,
  type BatchDeliverSnapshot,
} from "@/app/components/workbench/BatchDeliverModal"
import { COLLECTION_LIMIT_BOUNDS, UNRESTRICTED_LIMIT_MAX, clampInt } from "@/lib/collection-limits"
import {
  BiRefresh,
  BiDownload,
  BiBarChart,
  BiBriefcase,
  BiSlider,
  BiSearch,
  BiMap,
  BiFilterAlt,
  BiChevronDown,
  BiX,
} from "react-icons/bi"
import {
  AlertTriangle,
  ArrowRight,
  Check,
  ChevronDown,
  ChevronUp,
  Columns3,
  ExternalLink,
  EyeOff,
  Loader2,
  MoreHorizontal,
  RotateCcw,
  Send,
  ShieldAlert,
  Sparkles,
  Star,
  Wand2,
  XCircle,
} from "lucide-react"
import MarketInsightsPanel, { type InsightTrackOption, type MarketInsightsMetaSnapshot } from "./MarketInsightsPanel"
import BossJobDetailDrawer, {
  type BossJob,
  type DrawerTab,
  type UserPreferenceHint,
} from "./BossJobDetailDrawer"
import type { AnalysisTask, QueueSummary } from "./AiDeepReportPanel"
import { enqueueAnalysisGroups, isActiveAnalysisTask, jobTrackKey, mergeAnalysisTasks } from "@/lib/analysis-tasks"
import { type ApplicationTracker, trackerStageMeta } from "./ApplicationTrackerBar"
import { API_BASE } from "@/lib/api"
import { useCommuteOriginStore, type CommuteOriginSummary } from "@/lib/commute-origin"
import { CommuteOriginQuickDialog } from "@/app/components/CommuteOriginField"
import { handleControlledJobLinkClick, openInControlledBrowser } from "@/lib/controlled-browser"
import { getPlatformDescriptor, type PlatformId } from "@/lib/platforms"
import { createSSEWithBackoff } from "@/lib/sse"
import { usePrivacy } from "@/app/components/PrivacyProvider"
import { getTrackColorStyle } from "@/app/preferences/components/job-track-types"
import {
  formatCompanyTierLabel,
  formatDeadlineCountdown,
  formatRecruitmentTypeLabel,
} from "@/app/soe/components/soe-types"

type PagedResult = {
  items: BossJob[]
  total: number
  page: number
  size: number
  sortBy?: string
  hasDistanceResults?: boolean | null
  distanceOrigin?: CommuteOriginSummary | null
  gradeCounts?: Record<string, number>
  unseenCount?: number
  ignoredCount?: number
  aiDeepCount?: number
  trackedCount?: number
  interviewingCount?: number
  offerCount?: number
  rescoringInProgress?: boolean
  pendingScoreCount?: number
  sourceKeywordCounts?: Array<{ name: string; count: number }>
  sourceCounts?: Record<string, number>
}

export type JobListSort = "score" | "ai_score" | "freshness" | "latest" | "salary" | "deadline" | "distance"

export type BossFilterState = {
  statuses: string[]
  location: string
  industry: string
  experience: string
  degree: string
  minK: string
  maxK: string
  keyword: string
  sourceKeyword: string
  sourceFilter?: string
  filterHeadhunter: boolean
}

export const DEFAULT_BOSS_FILTER: BossFilterState = {
  statuses: [],
  location: "",
  industry: "",
  experience: "",
  degree: "",
  minK: "",
  maxK: "",
  keyword: "",
  sourceKeyword: "",
  sourceFilter: "",
  filterHeadhunter: false,
}

const JOB_FILTER_QUERY_FIELDS = [
  "location", "industry", "experience", "degree", "minK", "maxK", "keyword", "sourceKeyword", "sourceFilter",
] as const

export function readJobFilterParams(params: URLSearchParams): Partial<BossFilterState> {
  const filters: Partial<BossFilterState> = {}
  for (const key of JOB_FILTER_QUERY_FIELDS) {
    const value = params.get(key)?.trim()
    if (value) filters[key] = value
  }
  const status = params.get("status")
  if (status) filters.statuses = status.split(",").map((value) => value.trim()).filter(Boolean)
  if (params.get("filterHeadhunter") === "true") filters.filterHeadhunter = true
  return filters
}

export function writeJobFilterParams(params: URLSearchParams, filters: BossFilterState) {
  for (const key of JOB_FILTER_QUERY_FIELDS) {
    const value = (filters[key] ?? "").trim()
    if (value) params.set(key, value)
  }
  if (filters.statuses.length) params.set("status", filters.statuses.join(","))
  if (filters.filterHeadhunter) params.set("filterHeadhunter", "true")
}

const DEFAULT_PREF_HINT: UserPreferenceHint = {
  homeCity: null,
  coreSkills: [],
  bonusSkills: [],
  preferredDistricts: [],
  expectedSalaryMinK: null,
  expectedSalaryMaxK: null,
  dimensionWeights: {},
}

type ExtraColsState = {
  expDegree: boolean
  industry: boolean
  hrDetail: boolean
  recruitmentStatus: boolean
  firstSeen: boolean
  address: boolean
}

const DEFAULT_EXTRA_COLS: ExtraColsState = {
  expDegree: false,
  industry: false,
  hrDetail: false,
  recruitmentStatus: false,
  firstSeen: false,
  address: false,
}

const EXTRA_COLS_STORAGE_KEY = "boss_table_extra_cols_v1"

const DECISION_MAKER_HR_REGEX = /创始人|联合创始人|CEO|CTO|COO|VP|副总裁|总裁|总经理|总监|合伙人|技术负责人|研发负责人|部门负责人|技术经理|研发经理|主管/i

function getDimMeta(
  job: BossJob,
  dimKey: string,
  prefHint: UserPreferenceHint
): { tooltip: string; score: number | null; isHigh: boolean; isTop: boolean; isLow: boolean; highWeight: boolean } {
  const dim = job.preScreen?.dimensions?.[dimKey]
  const star = prefHint.dimensionWeights[dimKey]
  const highWeight = star != null && star >= 7
  if (!dim || dim.status !== "SCORED" || dim.score == null) {
    return { tooltip: "", score: null, isHigh: false, isTop: false, isLow: false, highWeight }
  }
  const score = dim.score
  const weightText = star != null ? ` · 权重 ${star}★` : ""
  const tooltip = `${dim.label} ${score.toFixed(0)}分${weightText}${dim.reason ? ` · ${dim.reason}` : ""}`
  return {
    tooltip,
    score,
    isHigh: score >= 80,
    isTop: score >= 90,
    isLow: score < 50,
    highWeight,
  }
}

function resolveRecruitmentBadge(status?: string): { label: string; cls: string } | null {
  const s = (status || "").trim()
  if (!s) return null
  if (/急/.test(s)) {
    return { label: s, cls: "bg-rose-500/12 text-rose-700 dark:text-rose-300 font-semibold" }
  }
  if (/暂停|关闭|下线|结束|停招/.test(s)) {
    return { label: s, cls: "bg-slate-200 text-slate-700 dark:bg-slate-700 dark:text-slate-200" }
  }
  return null
}

function resolveFreshness(job: BossJob): { label: string; cls: string; tip: string } {
  if (job.platformClosed || job.observationStatus === "CLOSED_CONFIRMED") {
    return {
      label: "已关闭",
      cls: "bg-rose-100 text-rose-700 dark:bg-rose-900/40 dark:text-rose-300",
      tip: "平台已确认该岗位停止招聘",
    }
  }
  if (job.userIgnored || job.observationStatus === "IGNORED") {
    return {
      label: "已忽略",
      cls: "bg-slate-200 text-slate-700 dark:bg-slate-700 dark:text-slate-200",
      tip: "你已手动移出默认推荐池",
    }
  }
  if (job.observationStatus === "UNSEEN_RECENTLY") {
    return {
      label: "近期未见",
      cls: "bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300",
      tip: "超过观测预警天数未再次扫到，岗位可能已下线或停止活跃",
    }
  }
  if (job.observedDays != null) {
    if (job.observedDays <= 1) {
      return {
        label: "新发现 1天",
        cls: "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 font-semibold",
        tip: `累计观测 ${job.seenCount ?? 1} 次，刚放出的新鲜岗位`,
      }
    }
    if (job.observedDays >= 30) {
      return {
        label: `长期 ${job.observedDays}天`,
        cls: "bg-amber-100 text-amber-800 dark:bg-amber-900/40 dark:text-amber-300",
        tip: `已持续挂牌 ${job.observedDays} 天（累计 ${job.seenCount ?? 1} 次），注意甄别是否“僵尸岗”`,
      }
    }
    return {
      label: `在招 ${job.observedDays}天`,
      cls: "bg-emerald-100/80 text-emerald-800 dark:bg-emerald-900/30 dark:text-emerald-300",
      tip: `持续观测 ${job.observedDays} 天（累计命中 ${job.seenCount ?? 1} 次）`,
    }
  }
  const todayStr = new Date().toISOString().slice(0, 10)
  const createdDate = (job.firstSeenAt || job.createdAt || "").slice(0, 10)
  if (createdDate && createdDate === todayStr) {
    return {
      label: "今日入库",
      cls: "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 font-medium",
      tip: `首次入库日期 ${createdDate}，待后续增量快扫持续跟踪在招时长`,
    }
  }
  return {
    label: createdDate ? `入库 ${createdDate.slice(5)}` : "首次采集",
    cls: "bg-slate-100 text-slate-700 dark:bg-white/10 dark:text-slate-300",
    tip: "历史单次采集记录，运行「增量快扫」后将开始累积真实在招天数",
  }
}

const AnalysisContent = memo(function AnalysisContent({
  platform = "boss",
  selectedTrackId = null,
  availableTracks,
  onSelectTrack,
  showHeader = false,
  viewMode = "all",
  directionBarSlot,
  filters,
  onFiltersChange,
  onDataMutated,
  onNavigateToJobs,
  jobSort,
  onJobSortChange,
  onOpenCommuteMap,
  externalGradesIntent,
  externalRefreshSignal = 0,
  focusJobId = null,
  onFocusJobConsumed,
  onTriggerScanNow,
  onOpenConfig,
  emptyLocationSummary,
}: {
  platform?: PlatformId
  selectedTrackId?: number | null
  availableTracks?: InsightTrackOption[]
  onSelectTrack?: (trackId: number) => void
  showHeader?: boolean
  viewMode?: "all" | "jobs" | "charts"
  directionBarSlot?: ReactNode
  filters?: BossFilterState
  onFiltersChange?: (next: BossFilterState) => void
  onDataMutated?: () => void
  onNavigateToJobs?: (intent: { location?: string; keyword?: string; grades?: string[]; filters?: BossFilterState; observationFilter?: "DEFAULT" | "ALL" }) => void
  jobSort?: JobListSort
  onJobSortChange?: (sort: JobListSort) => void
  onOpenCommuteMap?: () => void
  externalGradesIntent?: { grades: string[]; seq: number; observationFilter?: "DEFAULT" | "ALL" } | null
  externalRefreshSignal?: number
  focusJobId?: number | null
  onFocusJobConsumed?: () => void
  onTriggerScanNow?: () => void
  onOpenConfig?: () => void
  emptyLocationSummary?: string
}) {
  const platformDesc = getPlatformDescriptor(platform)
  const showJobs = viewMode === "all" || viewMode === "jobs"
  const showCharts = viewMode === "all" || viewMode === "charts"
  const [aiSummaryTriggerSeq, setAiSummaryTriggerSeq] = useState(0)
  const [insightsMeta, setInsightsMeta] = useState<MarketInsightsMetaSnapshot | null>(null)
  const [hrCapability, setHrCapability] = useState<{ platform: PlatformId; enabled: boolean } | null>(null)
  const hasHrActiveStatus = hrCapability?.platform === platform
    ? hrCapability.enabled
    : platformDesc.hasHrActiveStatus

  useEffect(() => {
    if (!showJobs) return
    const controller = new AbortController()
    fetch(API_BASE + "/api/scoring/platforms", { signal: controller.signal })
      .then((res) => res.ok ? res.json() : null)
      .then((data) => {
        const enabled = data?.byPlatform?.[platform]?.hasHrActiveStatus
        if (!controller.signal.aborted && typeof enabled === "boolean") {
          setHrCapability({ platform, enabled })
        }
      })
      .catch(() => {})
    return () => controller.abort()
  }, [platform, showJobs])

  const [items, setItems] = useState<BossJob[]>([])
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(1)
  const [size, setSize] = useState(20)
  const [inputPage, setInputPage] = useState<number | string>(1)
  const [inputSize, setInputSize] = useState<number | string>(20)

  const [internalFilters, setInternalFilters] = useState<BossFilterState>(filters ?? DEFAULT_BOSS_FILTER)
  const activeFilters = filters ?? internalFilters
  const updateFilters = (patch: Partial<BossFilterState> | ((prev: BossFilterState) => BossFilterState)) => {
    const next = typeof patch === "function" ? patch(activeFilters) : { ...activeFilters, ...patch }
    if (onFiltersChange) {
      onFiltersChange(next)
    } else {
      setInternalFilters(next)
    }
    return next
  }

  const { privacyMode } = usePrivacy()
  const { statuses, location, industry, experience, degree, minK, maxK, keyword, sourceKeyword, sourceFilter = "", filterHeadhunter } = activeFilters
  const [sourceKeywordCounts, setSourceKeywordCounts] = useState<Array<{ name: string; count: number }>>([])
  const [sourceCounts, setSourceCounts] = useState<Record<string, number>>({})
  const [syncingFavorites, setSyncingFavorites] = useState(false)
  const [showAdvancedFilters, setShowAdvancedFilters] = useState(false)
  const [windowDays, setWindowDays] = useState<number>(0)
  const [includeInactive, setIncludeInactive] = useState<boolean>(false)
  const [includeFiltered, setIncludeFiltered] = useState<boolean>(false)

  const [loadingList, setLoadingList] = useState(false)
  const [reloading, setReloading] = useState(false)
  const [rescoring, setRescoring] = useState(false)
  const [exporting, setExporting] = useState(false)
  const [deliveringId, setDeliveringId] = useState<number | null>(null)
  const [blacklistingCompany, setBlacklistingCompany] = useState<string | null>(null)
  const [updatingObsId, setUpdatingObsId] = useState<number | null>(null)
  const [batchProcessing, setBatchProcessing] = useState(false)
  const [actionNotice, setActionNotice] = useState<{ success: boolean; text: string; privacyText?: string } | null>(null)

  // 推荐清单专属视图筛选
  const [localJobSort, setLocalJobSort] = useState<JobListSort>("score")
  const sortBy = jobSort ?? localJobSort
  const setSortBy = onJobSortChange ?? setLocalJobSort
  const commuteStore = useCommuteOriginStore()
  const [resolvedDistanceOrigin, setResolvedDistanceOrigin] = useState<CommuteOriginSummary | null>(null)
  const [hasDistanceResults, setHasDistanceResults] = useState<boolean | null>(null)
  const [showCommuteDialog, setShowCommuteDialog] = useState(false)
  const [soeRecruitmentType, setSoeRecruitmentType] = useState<"" | "CAMPUS" | "SOCIAL" | "INTERN">("")
  const [soeEntryType, setSoeEntryType] = useState<"" | "JOB" | "NOTICE">("")
  const [soeMajorDraft, setSoeMajorDraft] = useState("")
  const [soeMajorFilter, setSoeMajorFilter] = useState("")
  const [soeUnexpiredOnly, setSoeUnexpiredOnly] = useState(false)
  const [selectedGrades, setSelectedGrades] = useState<string[]>(externalGradesIntent?.grades ?? [])
  const appliedIntentSeqRef = useRef<number>(externalGradesIntent?.seq ?? 0)
  const [observationFilter, setObservationFilter] = useState<"DEFAULT" | "ACTIVE_ONLY" | "UNSEEN_ONLY" | "IGNORED_ONLY" | "ALL">(externalGradesIntent?.observationFilter ?? "DEFAULT")
  const [hideVetoed, setHideVetoed] = useState(false)
  const [activeHrFilterRequested, setActiveHrOnly] = useState(false)
  const activeHrOnly = hasHrActiveStatus && activeHrFilterRequested
  const [freshOnly, setFreshOnly] = useState(false)
  const [changedOnly, setChangedOnly] = useState(false)
  const [trackerFilter, setTrackerFilter] = useState<"" | "TRACKED" | "INTERVIEW" | "OFFER">("")
  const [gradeCounts, setGradeCounts] = useState<Record<string, number>>({})
  const [unseenCount, setUnseenCount] = useState(0)
  const [ignoredCount, setIgnoredCount] = useState(0)
  const [aiDeepCount, setAiDeepCount] = useState(0)
  const [trackedCount, setTrackedCount] = useState(0)
  const [interviewingCount, setInterviewingCount] = useState(0)
  const [offerCount, setOfferCount] = useState(0)
  const [rescoringInProgress, setRescoringInProgress] = useState(false)
  const [pendingScoreCount, setPendingScoreCount] = useState(0)
  const [appliedChartFilters, setAppliedChartFilters] = useState<BossFilterState>(filters ?? DEFAULT_BOSS_FILTER)
  const [chartRefreshSignal, setChartRefreshSignal] = useState(0)

  // Phase 3：AI 深度分析队列实时状态与报告刷新触发器
  const [aiTasks, setAiTasks] = useState<AnalysisTask[]>([])
  const [aiSummary, setAiSummary] = useState<QueueSummary>({
    queued: 0,
    running: 0,
    done: 0,
    failed: 0,
    cancelled: 0,
    activeTotal: 0,
  })
  const [aiQueueExpanded, setAiQueueExpanded] = useState(false)
  const [aiReportRefreshKey, setAiReportRefreshKey] = useState(0)
  const [queueSubmitting, setQueueSubmitting] = useState(false)

  // 偏好权重与技能栈提示（用于单元格偏好高亮与抽屉 JD 荧光核对）
  const [prefHint, setPrefHint] = useState<UserPreferenceHint>(DEFAULT_PREF_HINT)

  // 多选批量操作（送入 AI 深度分析 / 批量忽略）
  const [selectedIds, setSelectedIds] = useState<number[]>([])

  // 右侧滑出详情抽屉（JD核对 / 10维评分 / 公司观测与异动档案；同时支持从地图直达）
  const [drawerJobId, setDrawerJobId] = useState<number | null>(null)
  const [drawerTab, setDrawerTab] = useState<DrawerTab>("jd")
  const [externalDrawerJob, setExternalDrawerJob] = useState<BossJob | null>(null)

  const detailRequestRef = useRef(0)
  useLayoutEffect(() => {
    detailRequestRef.current += 1
  }, [platform, selectedTrackId])

  const handleOpenJobDetailById = useCallback(
    async (jobId: number) => {
      const request = ++detailRequestRef.current
      const existing = items.find((j) => j.id === jobId)
      if (existing) {
        setExternalDrawerJob(null)
        setDrawerJobId(existing.id)
        setDrawerTab("jd")
        return
      }
      try {
        const trackQs = selectedTrackId != null && selectedTrackId > 0 ? `?trackId=${selectedTrackId}` : ""
        const res = await fetch(`${API_BASE}/api/scoring/${platform}/recommendations/${jobId}${trackQs}`)
        if (!res.ok) throw new Error("详情请求失败")
        const payload = await res.json()
        if (request !== detailRequestRef.current) return
        if (payload?.success && payload?.item) {
          setExternalDrawerJob(payload.item as BossJob)
          setDrawerJobId(jobId)
          setDrawerTab("jd")
        } else {
          throw new Error("未找到岗位")
        }
      } catch {
        if (request === detailRequestRef.current) {
          setActionNotice({ success: false, text: "加载岗位详情失败，请重试" })
        }
      }
    },
    [items, platform, selectedTrackId]
  )

  // 支持从跨平台关联链接（?tab=jobs&jobId=...）直达打开对应岗位的详情抽屉
  useEffect(() => {
    if (!showJobs || focusJobId == null || !Number.isFinite(focusJobId) || focusJobId <= 0) return
    void handleOpenJobDetailById(focusJobId)
    onFocusJobConsumed?.()
  }, [showJobs, focusJobId, handleOpenJobDetailById, onFocusJobConsumed])

  // 行内「⋯」Portal 菜单 & 可选补充列控制
  const [rowMenu, setRowMenu] = useState<{ job: BossJob; top: number; right: number } | null>(null)
  const rowMenuRef = useRef<HTMLDivElement | null>(null)
  const [showColMenu, setShowColMenu] = useState(false)
  const [colMenuPos, setColMenuPos] = useState<{ top: number; right: number } | null>(null)
  const colBtnRef = useRef<HTMLButtonElement | null>(null)
  const colPopoverRef = useRef<HTMLDivElement | null>(null)
  const [showMoreQuickMenu, setShowMoreQuickMenu] = useState(false)
  const [moreQuickMenuPos, setMoreQuickMenuPos] = useState<{ top: number; right: number } | null>(null)
  const moreQuickBtnRef = useRef<HTMLButtonElement | null>(null)
  const moreQuickPopoverRef = useRef<HTMLDivElement | null>(null)
  const [extraCols, setExtraCols] = useState<ExtraColsState>(DEFAULT_EXTRA_COLS)

  // 从 localStorage 读取上次记住的补充列配置
  useEffect(() => {
    if (typeof window === "undefined") return
    try {
      const saved = window.localStorage.getItem(EXTRA_COLS_STORAGE_KEY)
      if (saved) {
        const parsed = JSON.parse(saved)
        if (parsed && typeof parsed === "object") {
          setExtraCols({ ...DEFAULT_EXTRA_COLS, ...parsed })
        }
      }
    } catch {}
  }, [])

  const updateExtraCol = (key: keyof ExtraColsState, checked: boolean) => {
    setExtraCols((prev) => {
      const next = { ...prev, [key]: checked }
      try {
        window.localStorage.setItem(EXTRA_COLS_STORAGE_KEY, JSON.stringify(next))
      } catch {}
      return next
    })
  }

  // 加载当前求职岗位（或全局默认）偏好快照（驱动表格单元格高亮与 JD 关键词核对）
  useEffect(() => {
    if (!showJobs) return
    let cancelled = false
    const url =
      selectedTrackId != null && selectedTrackId > 0
        ? `${API_BASE}/api/tracks/${selectedTrackId}`
        : `${API_BASE}/api/scoring/profile`
    fetch(url)
      .then((res) => (res.ok ? res.json() : null))
      .then((data) => {
        if (cancelled || !data?.profile) return
        const p = data.profile
        setPrefHint({
          homeCity: typeof p.homeCity === "string" && p.homeCity.trim() ? p.homeCity.trim() : null,
          coreSkills: Array.isArray(p.coreSkills) ? p.coreSkills : [],
          bonusSkills: Array.isArray(p.bonusSkills) ? p.bonusSkills : [],
          preferredDistricts: Array.isArray(p.preferredDistricts) ? p.preferredDistricts : [],
          expectedSalaryMinK: p.expectedSalaryMinK ?? null,
          expectedSalaryMaxK: p.expectedSalaryMaxK ?? null,
          dimensionWeights: p.dimensionStars && typeof p.dimensionStars === "object" ? p.dimensionStars : {},
        })
      })
      .catch(() => {})
    return () => {
      cancelled = true
    }
  }, [showJobs, selectedTrackId])

  // 关闭行内 Portal 菜单、列设置与更多状态弹窗
  useEffect(() => {
    if (!rowMenu && !showColMenu && !showMoreQuickMenu) return
    const handleDown = (e: MouseEvent) => {
      const target = e.target as Node
      if (rowMenu && !rowMenuRef.current?.contains(target)) {
        setRowMenu(null)
      }
      if (showColMenu && !colBtnRef.current?.contains(target) && !colPopoverRef.current?.contains(target)) {
        setShowColMenu(false)
      }
      if (
        showMoreQuickMenu &&
        !moreQuickBtnRef.current?.contains(target) &&
        !moreQuickPopoverRef.current?.contains(target)
      ) {
        setShowMoreQuickMenu(false)
      }
    }
    const handleEsc = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        setRowMenu(null)
        setShowColMenu(false)
        setShowMoreQuickMenu(false)
      }
    }
    const handleScroll = () => {
      setRowMenu(null)
      setShowMoreQuickMenu(false)
    }
    document.addEventListener("mousedown", handleDown)
    document.addEventListener("keydown", handleEsc)
    window.addEventListener("scroll", handleScroll, true)
    return () => {
      document.removeEventListener("mousedown", handleDown)
      document.removeEventListener("keydown", handleEsc)
      window.removeEventListener("scroll", handleScroll, true)
    }
  }, [rowMenu, showColMenu, showMoreQuickMenu])

  useEffect(() => {
    if (!externalGradesIntent || externalGradesIntent.seq === appliedIntentSeqRef.current) return
    appliedIntentSeqRef.current = externalGradesIntent.seq
    setSelectedGrades(externalGradesIntent.grades)
    if (externalGradesIntent.observationFilter) setObservationFilter(externalGradesIntent.observationFilter)
  }, [externalGradesIntent])

  const appliedExternalRefreshRef = useRef<number>(externalRefreshSignal)
  useEffect(() => {
    if (externalRefreshSignal === appliedExternalRefreshRef.current) return
    appliedExternalRefreshRef.current = externalRefreshSignal
    if (showJobs) loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
    if (showCharts) {
      setAppliedChartFilters({ ...latestViewRef.current.filters })
      setChartRefreshSignal((n) => n + 1)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [externalRefreshSignal])

  const listReqSeqRef = useRef(0)
  const latestViewRef = useRef({
    selectedTrackId,
    filters: activeFilters,
    page,
    size,
    sortBy,
    observationFilter,
    selectedGrades,
    hideVetoed,
    activeHrOnly,
    freshOnly,
    changedOnly,
    trackerFilter,
    soeRecruitmentType,
    soeEntryType,
    soeMajorFilter,
    soeUnexpiredOnly,
  })
  latestViewRef.current = {
    selectedTrackId,
    filters: activeFilters,
    page,
    size,
    sortBy,
    observationFilter,
    selectedGrades,
    hideVetoed,
    activeHrOnly,
    freshOnly,
    changedOnly,
    trackerFilter,
    soeRecruitmentType,
    soeEntryType,
    soeMajorFilter,
    soeUnexpiredOnly,
  }

  const statusOptions = ["未投递", "已投递", "已过滤", "投递失败"]

  useEffect(() => {
    setInputPage(page)
  }, [page])
  useEffect(() => {
    setInputSize(size)
  }, [size])

  const statusesKey = statuses.join(",")
  const gradesKey = selectedGrades.join(",")
  useEffect(() => {
    if (showJobs) loadList(1, size, activeFilters)
    if (showCharts) {
      setAppliedChartFilters({ ...latestViewRef.current.filters })
      setChartRefreshSignal((n) => n + 1)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [filterHeadhunter, statusesKey, sourceKeyword, sourceFilter, viewMode,
    gradesKey, observationFilter, hideVetoed, activeHrOnly, freshOnly, changedOnly, trackerFilter, selectedTrackId,
    soeRecruitmentType, soeEntryType, soeMajorFilter, soeUnexpiredOnly])

  // 切换列表排序或更新常驻点时仅重拉岗位列表，不触发行情大盘图表冗余刷新
  const prevListSortSigRef = useRef<string | null>(null)
  useEffect(() => {
    const originRev = sortBy === "distance" && platform !== "wpin" ? commuteStore.revision : 0
    const sig = `${sortBy}|${originRev}`
    if (prevListSortSigRef.current === null) {
      prevListSortSigRef.current = sig
      return
    }
    if (prevListSortSigRef.current === sig) return
    prevListSortSigRef.current = sig
    if (showJobs) loadList(1, latestViewRef.current.size, latestViewRef.current.filters)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [sortBy, commuteStore.revision, platform, showJobs])

  const formatDateOnly = (s?: string) => {
    if (!s) return "-"
    return s.slice(0, 10)
  }

  const buildFilterParams = (f: BossFilterState) => {
    const params = new URLSearchParams()
    if (f.statuses.length) params.set("statuses", f.statuses.join(","))
    if (f.location) params.set("location", f.location)
    if (f.industry.trim()) params.set("industry", f.industry.trim())
    if (f.experience) params.set("experience", f.experience)
    if (f.degree) params.set("degree", f.degree)
    if (f.minK) params.set("minK", String(Number(f.minK)))
    if (f.maxK) params.set("maxK", String(Number(f.maxK)))
    if (f.keyword) params.set("keyword", f.keyword)
    if (f.sourceKeyword) params.set("sourceKeyword", f.sourceKeyword)
    if (f.sourceFilter && f.sourceFilter !== "ALL") params.set("sourceFilter", f.sourceFilter)
    if (f.filterHeadhunter) params.set("filterHeadhunter", "true")
    return params
  }

  const handleSyncFavorites = async () => {
    if (syncingFavorites) return
    setSyncingFavorites(true)
    setActionNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/platforms/${platform}/favorites/sync`, {
        method: "POST",
      })
      const data = await res.json()
      setActionNotice({
        success: Boolean(data?.success),
        text: data?.message || (data?.success ? "已完成平台收藏同步" : "同步平台收藏失败"),
      })
      if (data?.success) {
        await loadList(1, size, latestViewRef.current.filters)
        onDataMutated?.()
      }
    } catch {
      setActionNotice({ success: false, text: "同步平台收藏失败，请确认后端服务与登录状态正常" })
    } finally {
      setSyncingFavorites(false)
    }
  }

  const loadList = async (
    toPage = latestViewRef.current.page,
    toSize = latestViewRef.current.size,
    f: BossFilterState = latestViewRef.current.filters
  ) => {
    const reqId = ++listReqSeqRef.current
    const view = latestViewRef.current
    const params = buildFilterParams(f)
    params.set("page", String(toPage))
    params.set("size", String(toSize))
    params.set("sortBy", view.sortBy === "distance" && platform === "wpin" ? "score" : view.sortBy)
    params.set("observationFilter", view.observationFilter)
    if (view.selectedGrades.length) params.set("grades", view.selectedGrades.join(","))
    if (view.hideVetoed) params.set("hideVetoed", "true")
    if (view.activeHrOnly) params.set("activeHrOnly", "true")
    if (view.freshOnly) params.set("freshOnly", "true")
    if (view.changedOnly) params.set("changedOnly", "true")
    if (view.trackerFilter) params.set("trackerFilter", view.trackerFilter)
    if (view.selectedTrackId != null) params.set("trackId", String(view.selectedTrackId))
    if (platform === "soe") {
      if (view.soeRecruitmentType) params.set("recruitmentType", view.soeRecruitmentType)
      if (view.soeEntryType) params.set("entryType", view.soeEntryType)
      if (view.soeMajorFilter.trim()) params.set("major", view.soeMajorFilter.trim())
      if (view.soeUnexpiredOnly) params.set("unexpiredOnly", "true")
    }

    try {
      setLoadingList(true)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/recommendations?${params.toString()}`)
      const data: PagedResult = await res.json()
      if (reqId !== listReqSeqRef.current || view.selectedTrackId !== latestViewRef.current.selectedTrackId) return
      const filteredItems = (data.items || []).filter((it) => {
        if (!f.filterHeadhunter) return true
        const hp = (it.hrPosition || "").toLowerCase()
        return !(hp.includes("猎头") || hp.includes("獵頭"))
      })
      const resolvedPage = data.page || toPage
      setItems(filteredItems)
      setHasDistanceResults(data.hasDistanceResults ?? null)
      setResolvedDistanceOrigin(data.distanceOrigin ?? null)
      setTotal(data.total || 0)
      setPage(resolvedPage)
      setInputPage(resolvedPage)
      setSize(data.size || toSize)
      if (data.gradeCounts) setGradeCounts(data.gradeCounts)
      setUnseenCount(data.unseenCount || 0)
      setIgnoredCount(data.ignoredCount || 0)
      setAiDeepCount(data.aiDeepCount || 0)
      setTrackedCount(data.trackedCount || 0)
      setInterviewingCount(data.interviewingCount || 0)
      setOfferCount(data.offerCount || 0)
      setRescoringInProgress(Boolean(data.rescoringInProgress))
      setPendingScoreCount(data.pendingScoreCount || 0)
      if (Array.isArray(data.sourceKeywordCounts)) {
        setSourceKeywordCounts(data.sourceKeywordCounts)
      }
      if (data.sourceCounts && typeof data.sourceCounts === "object") {
        setSourceCounts(data.sourceCounts)
      }
      // 仅保留仍在当前页中的勾选 ID，避免翻页/筛选后残留看不见的选中项
      const pageIdSet = new Set(filteredItems.map((j) => j.id))
      setSelectedIds((prev) => prev.filter((id) => pageIdSet.has(id)))
    } catch (e) {
      if (reqId === listReqSeqRef.current) {
        setHasDistanceResults(null)
        setResolvedDistanceOrigin(null)
        console.error("fetch recommendations failed", e)
      }
    } finally {
      if (reqId === listReqSeqRef.current) {
        setLoadingList(false)
      }
    }
  }

  const latestListLoader = useRef(loadList)
  latestListLoader.current = loadList

  const handleRecalculatePreScreen = async () => {
    try {
      setRescoring(true)
      setActionNotice(null)
      const params = new URLSearchParams({ platform })
      if (selectedTrackId != null) params.set("trackId", String(selectedTrackId))
      const res = await fetch(`${API_BASE}/api/scoring/recalculate?${params}`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      setActionNotice({
        success: Boolean(data.success),
        text: data.message || "本地规则预筛重算完成",
      })
      if (showJobs) await loadList(1, latestViewRef.current.size, latestViewRef.current.filters)
    } catch {
      setActionNotice({ success: false, text: "触发重算失败，请检查后端连接" })
    } finally {
      setRescoring(false)
    }
  }

  const handleToggleIgnoreJob = async (job: BossJob) => {
    if (updatingObsId != null) return
    if (job.platformClosed || job.observationStatus === "CLOSED_CONFIRMED") {
      setActionNotice({ success: false, text: "该岗位已被平台确认关闭，无法恢复到推荐清单" })
      return
    }
    const isIgnored = Boolean(job.userIgnored) || job.observationStatus === "IGNORED"
    const nextStatus = isIgnored ? "ACTIVE" : "IGNORED"
    try {
      setUpdatingObsId(job.id)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${job.id}/observation-status`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ status: nextStatus }),
      })
      const data = await res.json().catch(() => ({}))
      if (data.success) {
        setActionNotice({
          success: true,
          text:
            nextStatus === "IGNORED"
              ? `已将「${job.jobName || "该岗位"}」移出默认推荐池`
              : `已将「${job.jobName || "该岗位"}」恢复到推荐池`,
        })
        if (nextStatus === "IGNORED") {
          emitJobFeedbackPrompt({
            platform,
            jobId: job.id,
            trackId: selectedTrackId ?? null,
            actionType: "IGNORE",
            jobName: job.jobName,
            companyName: job.companyName,
          })
        }
        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
        if (externalDrawerJob && externalDrawerJob.id === job.id) {
          handleOpenJobDetailById(job.id)
        }
      } else {
        setActionNotice({ success: false, text: data.message || "状态更新失败" })
      }
    } catch {
      setActionNotice({ success: false, text: "更新岗位状态失败，请检查后端连接" })
    } finally {
      setUpdatingObsId(null)
    }
  }

  const handleMarkJobClosed = async (job: BossJob) => {
    if (updatingObsId != null) return
    if (!job.userArchived && (job.platformClosed || job.observationStatus === "CLOSED_CONFIRMED")) return
    try {
      setUpdatingObsId(job.id)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${job.id}/observation-status`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ status: job.userArchived ? "ACTIVE" : "CLOSED_CONFIRMED" }),
      })
      const data = await res.json().catch(() => ({}))
      if (data.success) {
        setActionNotice({
          success: true,
          text: job.userArchived ? "已取消手动归档，显示状态由平台观测决定。" : "已手动归档，后续监控将跳过详情点击。",
        })
        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
        if (externalDrawerJob && externalDrawerJob.id === job.id) {
          handleOpenJobDetailById(job.id)
        }
        onDataMutated?.()
      } else {
        setActionNotice({ success: false, text: data.message || "归档停招状态失败" })
      }
    } catch {
      setActionNotice({ success: false, text: "更新停招状态失败，请检查后端连接" })
    } finally {
      setUpdatingObsId(null)
    }
  }

  const handleBatchIgnore = async () => {
    if (batchProcessing || selectedIds.length === 0) return
    const targetIds = selectedIds.filter((id) =>
      !items.some((job) => job.id === id && (job.platformClosed || job.observationStatus === "CLOSED_CONFIRMED"))
    )
    if (targetIds.length === 0) {
      setActionNotice({ success: false, text: "所选岗位均已被平台关闭，无需忽略" })
      return
    }
    setBatchProcessing(true)
    setActionNotice(null)
    const succeeded = new Set<number>()
    try {
      for (const id of targetIds) {
        try {
          const res = await fetch(API_BASE + `/api/scoring/${platform}/jobs/` + id + "/observation-status", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ status: "IGNORED" }),
          })
          const result = await res.json()
          if (res.ok && result.success) succeeded.add(id)
        } catch {
          // Keep the failed selection for retry.
        }
      }
      const failedIds = targetIds.filter((id) => !succeeded.has(id))
      const failed = failedIds.length
      setSelectedIds((ids) => ids.filter((id) => !succeeded.has(id)))
      setActionNotice({
        success: failed === 0,
        text: "成功忽略 " + succeeded.size + " 条，失败 " + failed + " 条" + (failed ? "。已保留失败项供重试。" : ""),
      })
      if (succeeded.size) {
        await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        setSelectedIds((ids) => [...new Set([...ids, ...failedIds])])
        onDataMutated?.()
      }
    } finally {
      setBatchProcessing(false)
    }
  }

  // Phase 3：订阅 AI 深度分析队列 SSE 实时流（完成时自动刷新列表与抽屉报告）
  useEffect(() => {
    if (!showJobs || typeof window === "undefined" || typeof EventSource === "undefined") return
    let disposed = false
    const client = createSSEWithBackoff(`${API_BASE}/api/scoring/analysis/tasks/stream`, {
      listeners: [
        {
          name: "snapshot",
          handler: (event) => {
            if (disposed) return
            try {
              const payload = JSON.parse(event.data)
              if (Array.isArray(payload.tasks)) setAiTasks(mergeAnalysisTasks([], payload.tasks, 30))
              if (payload.summary) setAiSummary(payload.summary)
            } catch {}
          },
        },
        {
          name: "task-update",
          handler: (event) => {
            if (disposed) return
            try {
              const payload = JSON.parse(event.data)
              const updated: AnalysisTask | undefined = payload.task
              if (updated) {
                setAiTasks((prev) => mergeAnalysisTasks(prev, [updated], 30))
                if (updated.status === "DONE" && getPlatformDescriptor(updated.platform).platform === platform) {
                  setAiReportRefreshKey((k) => k + 1)
                  void latestListLoader.current()
                  onDataMutated?.()
                }
              }
              if (payload.summary) setAiSummary(payload.summary)
            } catch {}
          },
        },
        { name: "ping", handler: () => {} },
      ],
    })
    return () => {
      disposed = true
      client.close()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [showJobs, platform])

  const platformAiTasks = useMemo(
    () => aiTasks.filter((t) => getPlatformDescriptor(t.platform).platform === platform),
    [aiTasks, platform]
  )

  const activeAiTasksByTrack = useMemo(() => {
    const map = new Map<string, AnalysisTask>()
    for (const task of platformAiTasks) {
      if (task.sourceRowId == null || !isActiveAnalysisTask(task)) continue
      const key = jobTrackKey(task.sourceRowId, task.trackId)
      if (!map.has(key)) map.set(key, task)
    }
    return map
  }, [platformAiTasks])

  const getActiveAiTask = (job: BossJob, trackId = selectedTrackId ?? job.bestTrackId ?? null) =>
    activeAiTasksByTrack.get(jobTrackKey(job.id, trackId)) ?? null

  const handleQueueAiDeep = async (jobs: BossJob[], forceRefreshCompany = false, explicitTrackId?: number | null) => {
    if (jobs.length === 0 || queueSubmitting) return
    try {
      setQueueSubmitting(true)
      setActionNotice(null)
      const data = await enqueueAnalysisGroups(platform, jobs, explicitTrackId ?? selectedTrackId, forceRefreshCompany)
      setActionNotice({
        success: Boolean(data.success),
        text: data.message || (data.success ? `已将 ${jobs.length} 个岗位加入 AI 深度分析队列` : "提交 AI 深度分析失败"),
      })
      if (data.summary) setAiSummary(data.summary)
      if (Array.isArray(data.tasks) && data.tasks.length > 0) {
        const queuedTasks: AnalysisTask[] = data.tasks
        setAiTasks((prev) => {
          const liveIds = new Set(prev.map((task) => task.id))
          return mergeAnalysisTasks(prev, queuedTasks.filter((task) => !liveIds.has(task.id)), 30)
        })
        if (jobs.length > 1) {
          setSelectedIds([])
        }
      }
    } catch {
      setActionNotice({ success: false, text: "提交 AI 深度分析队列失败，请检查后端连接" })
    } finally {
      setQueueSubmitting(false)
    }
  }

  const handleRetryAiTask = async (taskId: number) => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/analysis/tasks/${taskId}/retry`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (data.summary) setAiSummary(data.summary)
      setActionNotice({
        success: Boolean(data.success),
        text: data.message || (data.success ? "已重新加入队列" : "重试失败"),
      })
    } catch {
      setActionNotice({ success: false, text: "重试分析任务失败" })
    }
  }

  const handleCancelAiTask = async (taskId: number) => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/analysis/tasks/${taskId}/cancel`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      if (data.summary) setAiSummary(data.summary)
      setActionNotice({
        success: Boolean(data.success),
        text: data.message || (data.success ? "已取消任务" : "取消失败"),
      })
    } catch {
      setActionNotice({ success: false, text: "取消分析任务失败" })
    }
  }

  const triggerChartsRefresh = (f: BossFilterState = latestViewRef.current.filters) => {
    setAppliedChartFilters({ ...f })
    setChartRefreshSignal((n) => n + 1)
  }

  const applyCurrentFilters = async (f: BossFilterState = latestViewRef.current.filters) => {
    if (showJobs) await loadList(1, latestViewRef.current.size, f)
    if (showCharts) triggerChartsRefresh(f)
  }

  const resetAllFilters = async () => {
    const cleared = updateFilters(DEFAULT_BOSS_FILTER)
    setWindowDays(0)
    setIncludeInactive(false)
    setIncludeFiltered(false)
    setActiveHrOnly(false)
    setFreshOnly(false)
    setChangedOnly(false)
    setTrackerFilter("")
    setSelectedGrades([])
    setHideVetoed(false)
    setObservationFilter("DEFAULT")
    setSoeRecruitmentType("")
    setSoeEntryType("")
    setSoeMajorDraft("")
    setSoeMajorFilter("")
    setSoeUnexpiredOnly(false)
    await applyCurrentFilters(cleared)
  }

  const advancedFilterCount =
    statuses.length +
    (location.trim() ? 1 : 0) +
    (industry.trim() ? 1 : 0) +
    (sourceKeyword.trim() ? 1 : 0) +
    (filterHeadhunter ? 1 : 0) +
    (showCharts && includeInactive ? 1 : 0) +
    (showCharts && includeFiltered ? 1 : 0) +
    (experience.trim() ? 1 : 0) +
    (degree.trim() ? 1 : 0) +
    (minK.trim() ? 1 : 0) +
    (maxK.trim() ? 1 : 0)

  const hasAnyFilter = Boolean(industry.trim()) ||
    Boolean(keyword.trim() || location.trim() || sourceKeyword.trim() || (sourceFilter && sourceFilter !== "ALL")) ||
    advancedFilterCount > 0 ||
    (showCharts && windowDays !== 0) ||
    (showJobs && (activeHrOnly || freshOnly || changedOnly || Boolean(trackerFilter) || selectedGrades.length > 0 || hideVetoed || observationFilter !== "DEFAULT" ||
      Boolean(soeRecruitmentType || soeEntryType || soeMajorFilter || soeUnexpiredOnly)))

  const onReload = async () => {
    try {
      setReloading(true)
      if (platform === "boss") {
        const res = await fetch(`${API_BASE}/api/boss/reload`)
        await res.json()
      }
      await applyCurrentFilters(latestViewRef.current.filters)
    } catch (e) {
      console.error("reload failed", e)
    } finally {
      setReloading(false)
    }
  }

  const [greetingModalJob, setGreetingModalJob] = useState<GreetingTargetJob | null>(null)
  const [greetingModalTrackId, setGreetingModalTrackId] = useState<number | null>(null)
  const [greetingModalDraft, setGreetingModalDraft] = useState("")
  const [singleDeliverModalJob, setSingleDeliverModalJob] = useState<SingleDeliverTargetJob | null>(null)
  const [singleDeliverError, setSingleDeliverError] = useState<SingleDeliverFailure | null>(null)
  const [batchDeliverModal, setBatchDeliverModal] = useState<{ mode: "review" | "monitor"; jobs: BossJob[] } | null>(null)
  const [manualBatchDeliverLimit, setManualBatchDeliverLimit] = useState<number>(DEFAULT_MANUAL_BATCH_LIMIT)
  const [batchRunSnapshot, setBatchRunSnapshot] = useState<BatchDeliverSnapshot | null>(null)
  const [batchStatusDelayed, setBatchStatusDelayed] = useState(false)
  const [dismissedBatchRunId, setDismissedBatchRunId] = useState<string | null>(null)
  const prevBatchProgressRef = useRef<{ runId: string | null; successCount: number; state: string | null }>({
    runId: null,
    successCount: 0,
    state: null,
  })

  useEffect(() => {
    if (!platformDesc.supportsSingleDeliver) return
    const controller = new AbortController()
    fetch(`${API_BASE}/api/${platformDesc.apiPrefix}/config`, { signal: controller.signal, cache: "no-store" })
      .then((res) => (res.ok ? res.json().catch(() => null) : null))
      .then((raw) => {
        if (controller.signal.aborted || !raw) return
        const cfg = raw?.config ?? raw
        setManualBatchDeliverLimit(
          clampInt(
            cfg?.manualBatchDeliverLimit,
            COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.default,
            COLLECTION_LIMIT_BOUNDS.manualBatchDeliverLimit.min,
            UNRESTRICTED_LIMIT_MAX
          )
        )
      })
      .catch(() => {})
    return () => controller.abort()
  }, [platformDesc.apiPrefix, platformDesc.supportsSingleDeliver, externalRefreshSignal])

  // 同步后台异步批量投递运行态（页面切换/刷新后自动恢复显示，并在有新增成功或完成时刷新列表）
  useEffect(() => {
    if (!platformDesc.supportsSingleDeliver) return
    const controller = new AbortController()
    let timer: ReturnType<typeof setTimeout> | null = null
    let consecutiveErrors = 0

    const poll = async () => {
      const timeout = createTimeoutSignal(controller.signal, 4000)
      try {
        const snap = await fetchBatchDeliverStatus(platform, timeout.signal)
        if (controller.signal.aborted) return
        consecutiveErrors = 0
        setBatchStatusDelayed(false)
        if (snap.state !== "IDLE") {
          setBatchRunSnapshot(snap)
          const prev = prevBatchProgressRef.current
          const sameRun = prev.runId === snap.runId
          const increasedSuccess = sameRun && snap.successCount > prev.successCount
          const justFinished = sameRun && prev.state === "RUNNING" && snap.state !== "RUNNING"
          prevBatchProgressRef.current = { runId: snap.runId, successCount: snap.successCount, state: snap.state }

          if (increasedSuccess || justFinished) {
            const succeededIds = snap.items.filter((x) => x.status === "SUCCESS").map((x) => x.jobId)
            if (succeededIds.length > 0) {
              const deliveredSet = new Set(succeededIds)
              setSelectedIds((cur) => cur.filter((id) => !deliveredSet.has(id)))
            }
            if (showJobs) void loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
            if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
            if (externalDrawerJob && succeededIds.includes(externalDrawerJob.id)) {
              handleOpenJobDetailById(externalDrawerJob.id)
            }
            onDataMutated?.()
          }
          if (snap.state === "RUNNING") {
            timer = setTimeout(poll, 1200)
          }
        } else {
          setBatchRunSnapshot(null)
        }
      } catch {
        if (controller.signal.aborted) return
        consecutiveErrors = Math.min(consecutiveErrors + 1, 3)
        setBatchStatusDelayed(true)
        timer = setTimeout(poll, 1200 * 2 ** consecutiveErrors)
      } finally {
        timeout.cleanup()
      }
    }

    void poll()
    return () => {
      controller.abort()
      if (timer) clearTimeout(timer)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [platform, platformDesc.supportsSingleDeliver, batchRunSnapshot?.runId, batchRunSnapshot?.state])

  const handleStopBackgroundBatch = async (runId: string) => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/batch-deliver/stop`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ runId }),
      })
      const data = res.ok ? await res.json().catch(() => null) : null
      if (!data?.snapshot) throw new Error("未收到停止结果")
      const snapshot = data.snapshot as BatchDeliverSnapshot
      setBatchRunSnapshot(snapshot.state === "IDLE" ? null : snapshot)
      if (snapshot.runId !== runId && snapshot.state !== "IDLE") {
        setActionNotice({ success: false, text: data.message || "当前批次已变更，请查看最新进度" })
      }
    } catch {
      setActionNotice({ success: false, text: "发送停止指令失败，请检查后端连接" })
    }
  }

  const executeDeliverSingle = async (
    job: GreetingTargetJob,
    options?: Partial<GreetingDeliveryOptions>
  ) => {
    if (deliveringId != null) return "已有发送请求正在处理"
    try {
      setDeliveringId(job.id)
      setActionNotice(null)
      const payload: Record<string, unknown> = {}
      const trimmedGreeting = options?.customGreeting?.trim()
      if (trimmedGreeting) payload.customGreeting = trimmedGreeting
      if (typeof options?.sendImgResume === "boolean") payload.sendImgResume = options.sendImgResume
      if (typeof options?.allowRepeatChat === "boolean") payload.allowRepeatChat = options.allowRepeatChat
      if (typeof options?.resumeId === "number" && options.resumeId > 0) payload.resumeId = options.resumeId
      if (options?.trackId != null) payload.trackId = options.trackId
      if (options?.expectedResume) payload.expectedResume = options.expectedResume
      const hasBody = Object.keys(payload).length > 0
      const res = await fetch(`${API_BASE}/api/boss/jobs/${job.id}/deliver`, {
        method: "POST",
        headers: hasBody ? { "Content-Type": "application/json" } : undefined,
        body: hasBody ? JSON.stringify(payload) : undefined,
      })
      const data = await res.json().catch(() => ({}))
      const success = res.ok && Boolean(data.success)
      const text = data.message || (success ? "打招呼成功" : "打招呼失败")
      setActionNotice({ success, text })
      if (success) {
        setGreetingModalJob(null)
      }
      if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
      if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
      if (externalDrawerJob && externalDrawerJob.id === job.id) {
        handleOpenJobDetailById(job.id)
      }
      onDataMutated?.()
      return success ? null : text
    } catch {
      const text = "请求打招呼接口失败，请确认后端运行正常"
      setActionNotice({ success: false, text })
      return text
    } finally {
      setDeliveringId(null)
    }
  }

  const executePlatformSingleDeliver = async (target: SingleDeliverTargetJob) => {
    if (deliveringId != null) return
    try {
      setDeliveringId(target.id)
      setSingleDeliverError(null)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/${platformDesc.apiPrefix}/jobs/${target.id}/deliver`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      const ok = Boolean(res.ok && data.success)
      const text =
        data.message ||
        (ok ? `已完成「${platformDesc.deliverActionLabel}」并同步到投后追踪` : `${platformDesc.deliverActionLabel}失败`)
      setActionNotice({ success: ok, text })
      if (ok) {
        setSingleDeliverModalJob(null)
      } else {
        setSingleDeliverError({ text, unconfirmed: Boolean(data.unconfirmed) })
      }
      if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
      if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
      if (externalDrawerJob && externalDrawerJob.id === target.id) {
        handleOpenJobDetailById(target.id)
      }
      onDataMutated?.()
    } catch {
      const text = "提交投递请求失败，请检查后端连接"
      setSingleDeliverError({ text, unconfirmed: false })
      setActionNotice({ success: false, text })
    } finally {
      setDeliveringId(null)
    }
  }

  // 预填已编辑的开场白，发送前统一确认正文和本次投递选项；
  // 其他已开通单岗直投的平台（如智联）弹出轻量二次确认框，杜绝误触盲投；未开通时跳转原页并标记已投递入轨漏斗。
  const handleDeliverSingle = async (job: BossJob, customGreeting?: string, explicitTrackId?: number | null) => {
    if (deliveringId != null) return
    if (platform === "boss" && platformDesc.supportsSingleDeliver) {
      setGreetingModalTrackId(explicitTrackId ?? selectedTrackId ?? job.bestTrackId ?? null)
      setGreetingModalDraft(customGreeting?.trim() || "")
      setGreetingModalJob(job)
      return
    }
    if (platformDesc.supportsSingleDeliver) {
      setSingleDeliverError(null)
      setSingleDeliverModalJob({
        id: job.id,
        jobName: job.jobName,
        companyName: job.companyName,
        salary: job.salary,
        location: job.location,
        jobUrl: job.jobUrl,
        deliveryStatus: job.deliveryStatus,
      })
      return
    }
    try {
      setDeliveringId(job.id)
      setActionNotice(null)
      if (job.jobUrl && platform !== "soe") {
        void openInControlledBrowser(job.jobUrl, platform)
      }
      const res = await fetch(`${API_BASE}/api/scoring/${platform}/jobs/${job.id}/mark-delivered`, { method: "POST" })
      const data = await res.json().catch(() => ({}))
      setActionNotice({
        success: Boolean(res.ok && data.success),
        text: data.message || (res.ok ? `已标记为「${platformDesc.deliverDoneLabel}」并加入投后追踪` : "标记已投递失败"),
      })
      if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
      if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
      if (externalDrawerJob && externalDrawerJob.id === job.id) {
        handleOpenJobDetailById(job.id)
      }
      onDataMutated?.()
    } catch {
      setActionNotice({ success: false, text: "提交投递请求失败，请检查后端连接" })
    } finally {
      setDeliveringId(null)
    }
  }

  const handleQuickBlacklistCompany = async (companyName?: string) => {
    const name = (companyName || "").trim()
    if (!name || blacklistingCompany) return
    try {
      setBlacklistingCompany(name)
      setActionNotice(null)
      const res = await fetch(`${API_BASE}/api/boss/config/blacklist`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ type: "company", value: name }),
      })
      if (res.ok) {
        setActionNotice({
          success: true,
          text: `已将「${name}」加入公司黑名单并同步刷新红线状态`,
          privacyText: "已加入公司黑名单并刷新红线状态",
        })
        emitJobFeedbackPrompt({
          platform,
          jobId: externalDrawerJob && externalDrawerJob.companyName === name ? externalDrawerJob.id : null,
          trackId: selectedTrackId ?? null,
          actionType: "BLACKLIST_COMPANY",
          companyName: name,
        })
        if (showJobs) await loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
        if (showCharts) triggerChartsRefresh(latestViewRef.current.filters)
        if (externalDrawerJob && externalDrawerJob.companyName === name) {
          handleOpenJobDetailById(externalDrawerJob.id)
        }
        onDataMutated?.()
      } else {
        setActionNotice({ success: false, text: `加入黑名单失败（HTTP ${res.status}）` })
      }
    } catch {
      setActionNotice({ success: false, text: "加入黑名单失败，请检查后端连接" })
    } finally {
      setBlacklistingCompany(null)
    }
  }

  const exportCSV = async () => {
    try {
      setExporting(true)
      const view = latestViewRef.current
      const baseParams = buildFilterParams(view.filters)
      baseParams.set("sortBy", view.sortBy === "distance" ? "score" : view.sortBy)
      baseParams.set("observationFilter", view.observationFilter)
      if (view.selectedGrades.length) baseParams.set("grades", view.selectedGrades.join(","))
      if (view.hideVetoed) baseParams.set("hideVetoed", "true")
      if (view.activeHrOnly) baseParams.set("activeHrOnly", "true")
      if (view.freshOnly) baseParams.set("freshOnly", "true")
      if (view.changedOnly) baseParams.set("changedOnly", "true")
      if (view.trackerFilter) baseParams.set("trackerFilter", view.trackerFilter)
      baseParams.set("exportAll", "true")
      if (selectedTrackId != null) baseParams.set("trackId", String(selectedTrackId))
      if (platform === "soe") {
        if (view.soeRecruitmentType) baseParams.set("recruitmentType", view.soeRecruitmentType)
        if (view.soeEntryType) baseParams.set("entryType", view.soeEntryType)
        if (view.soeMajorFilter.trim()) baseParams.set("major", view.soeMajorFilter.trim())
        if (view.soeUnexpiredOnly) baseParams.set("unexpiredOnly", "true")
      }

      const res = await fetch(API_BASE + `/api/scoring/${platform}/recommendations?` + baseParams.toString())
      if (!res.ok) throw new Error("Export failed with HTTP " + res.status)
      const data: PagedResult = await res.json()
      if (!Array.isArray(data.items) || data.items.length !== data.total) {
        throw new Error("Incomplete recommendation export")
      }
      const all = data.items
      const header = [
        "推荐等级",
        "规则分",
        "新鲜度阶段",
        "新鲜度分",
        "观测状态",
        "公司名称",
        "岗位名称",
        "薪资",
        "区域",
        "工作地点",
        "经验",
        "学历",
        "HR活跃",
        "投递状态",
        "跟进阶段",
        "面试轮次/节点",
        "链接",
        "创建时间",
      ]
      const rows = all.map((it) => {
        const freshDim = it.preScreen?.dimensions?.job_freshness
        const stageLabel = it.tracker ? it.tracker.stageLabel || trackerStageMeta(it.tracker.stage).label : ""
        const roundNote = [it.tracker?.interviewRound, it.tracker?.nextActionAt].filter(Boolean).join(" · ")
        return [
          it.preScreen?.grade || "",
          it.preScreen?.totalScore != null ? it.preScreen.totalScore.toFixed(1) : "",
          it.vacancyStageLabel || "",
          freshDim?.status === "SCORED" && freshDim.score != null ? freshDim.score.toFixed(0) : "",
          it.observationStatus || "",
          it.companyName || "",
          it.jobName || "",
          it.salary || "",
          it.district || "",
          it.location || "",
          it.experience || "",
          it.degree || "",
          it.hrActiveStatus || "",
          it.deliveryStatus || "",
          stageLabel,
          roundNote,
          it.jobUrl || "",
          it.createdAt || "",
        ]
      })
      const csv =
        "\uFEFF" +
        [header, ...rows]
          .map((r) =>
            r
              .map((v) => {
                const s = String(v)
                return s.includes(",") || s.includes('"') || s.includes("\n") ? `"${s.replace(/"/g, '""')}"` : s
              })
              .join(",")
          )
          .join("\n")
      const blob = new Blob([csv], { type: "text/csv;charset=utf-8;" })
      const url = URL.createObjectURL(blob)
      const a = document.createElement("a")
      a.href = url
      a.download = `${platform}_recommendations_${new Date().toISOString().slice(0, 10)}.csv`
      a.click()
      URL.revokeObjectURL(url)
    } catch (e) {
      console.error("export CSV failed", e)
      setActionNotice({ success: false, text: "导出 CSV 失败，请稍后重试" })
    } finally {
      setExporting(false)
    }
  }

  const badgeClass = (kind: "delivery" | "hr", value?: string) => {
    const base = "inline-flex items-center px-2 py-0.5 rounded-full text-[11px] font-medium whitespace-nowrap"
    const v = (value || "").trim()
    if (kind === "delivery") {
      if (v.includes("已投递")) return `${base} bg-emerald-100 text-emerald-700 dark:bg-emerald-900/35 dark:text-emerald-300`
      if (v.includes("已过滤")) return `${base} bg-pink-100 text-pink-700 dark:bg-pink-900/35 dark:text-pink-300`
      if (v.includes("失败")) return `${base} bg-red-100 text-red-700 dark:bg-red-900/35 dark:text-red-300`
      return `${base} bg-slate-100 text-slate-700 dark:bg-slate-800/70 dark:text-slate-300`
    }
    if (/刚|在线|今日/.test(v)) return `${base} bg-emerald-100 text-emerald-700 dark:bg-emerald-900/35 dark:text-emerald-300`
    if (/小时|本周|3日|近/.test(v)) return `${base} bg-sky-100 text-sky-700 dark:bg-sky-900/35 dark:text-sky-300`
    return `${base} bg-slate-100 text-slate-600 dark:bg-slate-800/70 dark:text-slate-400`
  }

  // 右侧抽屉当前定位（同时支持岗位列表行点击与数据图表地图面板直达）
  const drawerIndex = useMemo(
    () => (drawerJobId == null ? -1 : items.findIndex((j) => j.id === drawerJobId)),
    [drawerJobId, items]
  )
  const drawerJob = drawerIndex >= 0 ? items[drawerIndex] : externalDrawerJob

  const openDrawer = (job: BossJob, tab: DrawerTab = "jd") => {
    setExternalDrawerJob(null)
    detailRequestRef.current++
    setDrawerJobId(job.id)
    setDrawerTab(tab)
  }

  const selectAllCheckboxRef = useRef<HTMLInputElement | null>(null)
  const selectedJobObjects = useMemo(
    () => items.filter((j) => selectedIds.includes(j.id)),
    [items, selectedIds]
  )
  const eligibleSelectedCount = useMemo(
    () => selectedJobObjects.filter(isEligibleForQuickSelect).length,
    [selectedJobObjects]
  )

  const allOnPageSelected = items.length > 0 && selectedJobObjects.length === items.length
  const someOnPageSelected = selectedJobObjects.length > 0 && selectedJobObjects.length < items.length
  useEffect(() => {
    if (selectAllCheckboxRef.current) {
      selectAllCheckboxRef.current.indeterminate = someOnPageSelected
    }
  }, [someOnPageSelected])
  const toggleSelectAllOnPage = () => {
    if (allOnPageSelected) {
      setSelectedIds([])
    } else {
      setSelectedIds(items.map((j) => j.id))
    }
  }
  const toggleSelectOne = (id: number) => {
    setSelectedIds((prev) => (prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]))
  }

  const onlyUndeliveredActive = statuses.length === 1 && statuses[0] === "未投递"
  const toggleOnlyUndelivered = () => {
    const turningOn = !(statuses.length === 1 && statuses[0] === "未投递")
    if (turningOn) setTrackerFilter("")
    updateFilters((prev) => ({
      ...prev,
      statuses: prev.statuses.length === 1 && prev.statuses[0] === "未投递" ? [] : ["未投递"],
    }))
  }

  const toggleTrackerFilter = (target: "TRACKED" | "INTERVIEW" | "OFFER") => {
    const next = trackerFilter === target ? "" : target
    setTrackerFilter(next)
    if (next && statuses.length === 1 && statuses[0] === "未投递") {
      updateFilters({ statuses: [] })
    }
  }

  const handleTrackerChanged = (jobId: number, next: ApplicationTracker | null) => {
    setItems((prev) => prev.map((it) => (it.id === jobId ? { ...it, tracker: next } : it)))
    setExternalDrawerJob((prev) => (prev && prev.id === jobId ? { ...prev, tracker: next } : prev))
    if (showJobs) {
      void loadList(latestViewRef.current.page, latestViewRef.current.size, latestViewRef.current.filters)
    }
    onDataMutated?.()
  }

  // 当页是否包含多个不同城市：单城求职时自动隐藏重复城市名（如每行重复的「南宁」），跨城/异地时自动展示
  const hasMultipleCitiesOnPage = useMemo(() => {
    const cities = new Set<string>()
    for (const j of items) {
      const city = (j.location || "")
        .split(/[·•・/|\s,，-]+/)[0]
        ?.trim()
        .replace(/市$/, "")
      if (city) cities.add(city)
    }
    return cities.size > 1
  }, [items])

  return (
    <div className="space-y-4">
      {showHeader && (
        <PageHeader
          title={`${platformDesc.displayName} 投递分析`}
          subtitle={`基于 ${platformDesc.displayName} 岗位数据的市场洞察大盘与推荐清单`}
          icon={<BiBarChart size={28} />}
        />
      )}

      {/* 一体化双层控台卡：顶层方向胶囊条（可选注入） + 底层极简检索/口径/筛选/AI 工具栏 */}
      <div className="rounded-2xl border border-[#d7e0ec] dark:border-white/[0.11] bg-white dark:bg-[#171d29] shadow-[0_1px_2px_rgba(15,23,42,0.06),0_4px_12px_rgba(15,23,42,0.03)] dark:shadow-[0_2px_8px_rgba(0,0,0,0.35)] overflow-hidden">
        {directionBarSlot}
        <div className="px-3.5 py-2 space-y-2">
          <div
            className="flex flex-wrap items-center gap-1.5"
            onKeyDown={(e) => {
              if (e.target instanceof HTMLInputElement && isImeSafeEnter(e)) applyCurrentFilters()
            }}
          >
            <div className="relative flex-1 min-w-[160px]">
              <button
                type="button"
                onClick={() => applyCurrentFilters()}
                aria-label="执行搜索"
                title="点击搜索（或按回车）"
                className="absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground transition-colors cursor-pointer"
              >
                <BiSearch className="text-[15px]" />
              </button>
              <Input
                value={keyword}
                onChange={(e) => updateFilters({ keyword: e.target.value })}
                placeholder="搜岗位 / 公司 / 技能 / HR（回车）"
                className={`h-8 pl-8 text-xs bg-white/90 dark:bg-blacksection/60 ${keyword.trim() ? "pr-16" : "pr-7"}`}
              />
              {keyword.trim() && (
                <button
                  type="button"
                  onClick={() => applyCurrentFilters()}
                  disabled={loadingList}
                  className="absolute right-7 top-1/2 -translate-y-1/2 rounded-md bg-[#008483] hover:bg-[#00706f] text-white px-1.5 py-0.5 text-[10.5px] font-medium transition-colors cursor-pointer"
                >
                  搜索
                </button>
              )}
              {keyword && (
                <button
                  type="button"
                  aria-label="清空关键词"
                  onClick={() => {
                    const next = updateFilters({ keyword: "" })
                    applyCurrentFilters(next)
                  }}
                  className="absolute right-2 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground cursor-pointer"
                >
                  <BiX className="text-base" />
                </button>
              )}
            </div>

            {showCharts && (
              <div className="inline-flex h-8 items-center rounded-lg border border-slate-200 dark:border-white/15 bg-slate-50/90 dark:bg-blacksection/60 p-0.5 shrink-0">
                {([
                  { value: 0, label: "全部" },
                  { value: 7, label: "7天" },
                  { value: 30, label: "30天" },
                  { value: 90, label: "90天" },
                ] as const).map((opt) => (
                  <button
                    key={opt.value}
                    type="button"
                    onClick={() => setWindowDays(opt.value)}
                    className={`h-[26px] rounded-md px-2 text-xs font-medium transition-colors cursor-pointer ${
                      windowDays === opt.value
                        ? "bg-blue-600 text-white shadow-sm"
                        : "text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    {opt.label}
                  </button>
                ))}
              </div>
            )}

            {(() => {
              const kwCount = showJobs ? (sourceCounts.KEYWORD_SEARCH ?? 0) : (insightsMeta?.keywordSearchSampleCount ?? 0)
              const expectCount = showJobs ? (sourceCounts.PLATFORM_EXPECT_FEED ?? 0) : (insightsMeta?.expectFeedSampleCount ?? 0)
              const favCount = showJobs ? (sourceCounts.PLATFORM_FAVORITE ?? 0) : (insightsMeta?.favoriteSampleCount ?? 0)
              const currentSource = !sourceFilter || sourceFilter === "ALL" ? "" : sourceFilter
              const shouldShowSourceSelect = expectCount > 0 || favCount > 0 || Boolean(currentSource)
              if (!shouldShowSourceSelect) return null
              const ratioHint = showCharts && !currentSource && (insightsMeta?.personalizedRatioPct ?? 0) > 0
                ? `切换样本来源口径（当前含 ${insightsMeta?.personalizedRatioPct}% 平台推荐/收藏；切「仅市场搜索」可获纯客观全市场薪资分位）`
                : "按采集来源切换口径（全部 / 市场搜索 / 平台推荐 / 我的收藏）"
              return (
                <div className="shrink-0">
                  <Select
                    aria-label="样本来源口径"
                    title={ratioHint}
                    value={currentSource}
                    onChange={(e) => updateFilters({ sourceFilter: e.target.value })}
                    className={`h-8 rounded-lg px-2.5 pr-7 text-xs bg-[length:14px_14px] bg-[position:right_7px_center] whitespace-nowrap ${
                      currentSource
                        ? "border-[#00BEBD]/60 bg-[#00BEBD]/10 text-[#007a79] dark:text-[#2dd4bf] font-medium"
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection/60 text-foreground/85 hover:border-slate-300"
                    }`}
                  >
                    <option value="">来源：全部</option>
                    <option value="KEYWORD_SEARCH">
                      {showCharts ? "仅市场搜索（客观）" : "关键词补搜"}{kwCount > 0 ? ` (${kwCount})` : ""}
                    </option>
                    <option value="PLATFORM_EXPECT_FEED">
                      仅平台推荐{expectCount > 0 ? ` (${expectCount})` : ""}
                    </option>
                    {(favCount > 0 || currentSource === "PLATFORM_FAVORITE") && (
                      <option value="PLATFORM_FAVORITE">
                        仅我的收藏{favCount > 0 ? ` (${favCount})` : ""}
                      </option>
                    )}
                  </Select>
                </div>
              )
            })()}

            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={() => setShowAdvancedFilters((v) => !v)}
              className={`h-8 px-2.5 text-xs shrink-0 ${
                showAdvancedFilters || advancedFilterCount > 0
                  ? "border-blue-500/60 bg-blue-500/10 text-blue-700 dark:text-blue-300"
                  : ""
              }`}
            >
              <BiFilterAlt className="mr-1 text-sm" />
              筛选
              {advancedFilterCount > 0 && (
                <span className="ml-1 inline-flex h-4 min-w-4 items-center justify-center rounded-full bg-blue-600 px-1 text-[10px] font-semibold text-white">
                  {advancedFilterCount}
                </span>
              )}
              <BiChevronDown className={`ml-0.5 text-sm transition-transform ${showAdvancedFilters ? "rotate-180" : ""}`} />
            </Button>

            {showCharts && (
              <>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={() => setAiSummaryTriggerSeq((n) => n + 1)}
                  disabled={insightsMeta?.aiSummaryLoading || insightsMeta?.loading || (insightsMeta != null && insightsMeta.uniqueJobCount === 0)}
                  className={`h-8 px-2.5 text-xs gap-1 shrink-0 ${
                    insightsMeta?.aiSummaryOpen
                      ? "border-teal-600/45 bg-teal-500/12 text-teal-800 dark:text-teal-200"
                      : "hover:border-teal-500/50 hover:text-teal-700 dark:hover:text-teal-300"
                  }`}
                >
                  {insightsMeta?.aiSummaryLoading ? (
                    <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400" />
                  ) : (
                    <Wand2 className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                  )}
                  <span>
                    {insightsMeta?.aiSummaryLoading
                      ? "提炼中…"
                      : insightsMeta?.aiSummaryOpen
                      ? "收起 AI 解读"
                      : "AI 解读"}
                  </span>
                </Button>

                <Tooltip content="前往跨 4 平台行情大盘查看合并去重后的完整薪资分位与商圈分布">
                  <Link
                    href={selectedTrackId != null ? `/market?trackId=${selectedTrackId}` : "/market"}
                    className="inline-flex h-8 items-center gap-1 rounded-lg px-2 text-xs font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-500/10 transition-colors shrink-0 whitespace-nowrap"
                  >
                    <span>跨平台</span>
                    <ArrowRight className="h-3 w-3" />
                  </Link>
                </Tooltip>
              </>
            )}

            {hasAnyFilter && (
              <Button
                type="button"
                size="sm"
                variant="ghost"
                onClick={resetAllFilters}
                disabled={loadingList}
                className="h-8 px-2 text-xs text-muted-foreground hover:text-foreground shrink-0"
              >
                重置
              </Button>
            )}

            <Tooltip content="从数据库重新加载最新数据">
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={onReload}
                disabled={reloading}
                aria-label="刷新数据"
                className="h-8 w-8 p-0 shrink-0"
              >
                <BiRefresh className={`text-base ${reloading ? "animate-spin" : ""}`} />
              </Button>
            </Tooltip>
          </div>

          {/* 折叠态已启用的筛选摘要标签 */}
          {!showAdvancedFilters && advancedFilterCount > 0 && (
            <div className="flex flex-wrap items-center gap-1.5 pt-0.5 text-xs">
              <span className="text-[11px] text-muted-foreground">已启筛选：</span>
              {location.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-300 px-2.5 py-0.5 border border-blue-500/30">
                  城市/商圈: {location}
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ location: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {industry.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-indigo-500/10 text-indigo-800 dark:text-indigo-300 px-2.5 py-0.5 border border-indigo-500/30">
                  行业: {industry}
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ industry: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {sourceKeyword.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-[#00BEBD]/12 text-[#008483] dark:text-[#2dd4bf] px-2.5 py-0.5 border border-[#00BEBD]/35">
                  搜索词: {sourceKeyword}
                  <button
                    type="button"
                    onClick={() => updateFilters({ sourceKeyword: "" })}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {statuses.map((s) => (
                <span
                  key={s}
                  className="inline-flex items-center gap-1 rounded-full bg-cyan-500/10 text-cyan-800 dark:text-cyan-300 px-2.5 py-0.5 border border-cyan-500/30"
                >
                  {s}
                  <button
                    type="button"
                    onClick={() => updateFilters((prev) => ({ ...prev, statuses: prev.statuses.filter((x) => x !== s) }))}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              ))}
              {filterHeadhunter && (
                <span className="inline-flex items-center gap-1 rounded-full bg-teal-500/10 text-teal-800 dark:text-teal-300 px-2.5 py-0.5 border border-teal-500/30">
                  过滤猎头
                  <button type="button" onClick={() => updateFilters({ filterHeadhunter: false })} className="hover:text-foreground cursor-pointer">
                    ×
                  </button>
                </span>
              )}
              {showCharts && includeInactive && (
                <span className="inline-flex items-center gap-1 rounded-full bg-slate-500/10 text-slate-700 dark:text-slate-300 px-2.5 py-0.5 border border-slate-400/40">
                  含已关闭/忽略
                  <button type="button" onClick={() => setIncludeInactive(false)} className="hover:text-foreground cursor-pointer">
                    ×
                  </button>
                </span>
              )}
              {showCharts && includeFiltered && (
                <span className="inline-flex items-center gap-1 rounded-full bg-pink-500/10 text-pink-700 dark:text-pink-300 px-2.5 py-0.5 border border-pink-400/40">
                  含已过滤
                  <button type="button" onClick={() => setIncludeFiltered(false)} className="hover:text-foreground cursor-pointer">
                    ×
                  </button>
                </span>
              )}
              {experience.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-300 px-2.5 py-0.5 border border-blue-500/30">
                  经验: {experience}
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ experience: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {degree.trim() && (
                <span className="inline-flex items-center gap-1 rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-300 px-2.5 py-0.5 border border-blue-500/30">
                  学历: {degree}
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ degree: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
              {(minK.trim() || maxK.trim()) && (
                <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/10 text-emerald-800 dark:text-emerald-300 px-2.5 py-0.5 border border-emerald-500/30">
                  薪资: {minK || "0"}~{maxK || "不限"}K
                  <button
                    type="button"
                    onClick={() => {
                      const next = updateFilters({ minK: "", maxK: "" })
                      applyCurrentFilters(next)
                    }}
                    className="hover:text-foreground cursor-pointer"
                  >
                    ×
                  </button>
                </span>
              )}
            </div>
          )}

          {/* 展开态筛选面板（城市/商圈、行业、经验/学历/薪资、投递状态与辅助搜索词集中收纳） */}
          {showAdvancedFilters && (
            <div className="pt-2 border-t border-slate-200/80 dark:border-white/10 space-y-2">
              <div className="flex flex-wrap items-center gap-1.5">
                <span className="text-[11px] font-medium text-muted-foreground mr-0.5">投递状态：</span>
                {statusOptions.map((s) => {
                  const checked = statuses.includes(s)
                  return (
                    <label
                      key={s}
                      className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                        checked
                          ? "border-cyan-500 bg-cyan-500/15 text-cyan-800 dark:border-cyan-400 dark:text-cyan-200 font-medium"
                          : "border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80"
                      }`}
                    >
                      <input
                        type="checkbox"
                        checked={checked}
                        onChange={(e) => {
                          updateFilters((prev) => ({
                            ...prev,
                            statuses: e.target.checked
                              ? Array.from(new Set([...prev.statuses, s]))
                              : prev.statuses.filter((x) => x !== s),
                          }))
                        }}
                        className="sr-only"
                      />
                      {checked ? "✓ " : ""}
                      {s}
                    </label>
                  )
                })}
                <span className="text-slate-300 dark:text-white/15 mx-0.5">|</span>
                <label
                  className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                    filterHeadhunter
                      ? "border-teal-500 bg-teal-500/15 text-teal-800 dark:border-teal-400 dark:text-teal-200 font-medium"
                      : "border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80"
                  }`}
                >
                  <input
                    type="checkbox"
                    checked={filterHeadhunter}
                    onChange={(e) => updateFilters({ filterHeadhunter: e.target.checked })}
                    className="sr-only"
                  />
                  {filterHeadhunter ? "✓ " : ""}过滤猎头
                </label>
                {showCharts && (
                  <>
                    <label
                      className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                        includeInactive
                          ? "border-amber-500 bg-amber-500/15 text-amber-800 dark:border-amber-400 dark:text-amber-200 font-medium"
                          : "border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80"
                      }`}
                    >
                      <input
                        type="checkbox"
                        checked={includeInactive}
                        onChange={(e) => setIncludeInactive(e.target.checked)}
                        className="sr-only"
                      />
                      {includeInactive ? "✓ " : ""}含已关闭/忽略
                    </label>
                    <Tooltip content="默认排除黑名单与死HR等已过滤噪音岗，勾选后纳入市场洞察统计">
                      <label
                        className={`inline-flex cursor-pointer items-center gap-1 text-xs rounded-full px-2.5 py-0.5 transition-all border ${
                          includeFiltered
                            ? "border-pink-500 bg-pink-500/15 text-pink-800 dark:border-pink-400 dark:text-pink-200 font-medium"
                            : "border-slate-200 bg-white text-slate-600 hover:border-slate-300 dark:border-white/15 dark:bg-white/5 dark:text-foreground/80"
                        }`}
                      >
                        <input
                          type="checkbox"
                          checked={includeFiltered}
                          onChange={(e) => setIncludeFiltered(e.target.checked)}
                          className="sr-only"
                        />
                        {includeFiltered ? "✓ " : ""}含已过滤
                      </label>
                    </Tooltip>
                  </>
                )}
                <Button
                  type="button"
                  size="sm"
                  onClick={() => applyCurrentFilters()}
                  disabled={loadingList}
                  className="ml-auto h-7 px-3 text-xs shrink-0"
                >
                  应用筛选
                </Button>
              </div>

              <div
                className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-6 gap-2"
                onKeyDown={(e) => {
                  if (e.target instanceof HTMLInputElement && isImeSafeEnter(e)) applyCurrentFilters()
                }}
              >
                <div className="relative flex items-center">
                  <BiMap className="pointer-events-none absolute left-2 top-1/2 -translate-y-1/2 text-muted-foreground text-xs" />
                  <Input
                    value={location}
                    aria-label="城市或商圈"
                    onChange={(e) => updateFilters({ location: e.target.value })}
                    placeholder="城市/商圈"
                    className="h-8 pl-6 text-xs"
                  />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">行业</Label>
                  <Input
                    value={industry}
                    aria-label="行业"
                    onChange={(e) => updateFilters({ industry: e.target.value })}
                    placeholder="精确匹配"
                    className="h-8 text-xs"
                  />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">经验</Label>
                  <Input value={experience} onChange={(e) => updateFilters({ experience: e.target.value })} placeholder="如 3-5年" className="h-8 text-xs" />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">学历</Label>
                  <Input value={degree} onChange={(e) => updateFilters({ degree: e.target.value })} placeholder="如 本科" className="h-8 text-xs" />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">最低K</Label>
                  <Input type="number" value={minK} onChange={(e) => updateFilters({ minK: e.target.value })} placeholder="10" className="h-8 text-xs" />
                </div>
                <div className="flex items-center gap-1.5">
                  <Label className="text-[11px] text-muted-foreground shrink-0">最高K</Label>
                  <Input type="number" value={maxK} onChange={(e) => updateFilters({ maxK: e.target.value })} placeholder="30" className="h-8 text-xs" />
                </div>
              </div>

              {(() => {
                const visibleKeywords = sourceKeywordCounts.filter(
                  (item) => item.name !== "未标记来源词" || sourceKeyword === item.name
                )
                if (visibleKeywords.length === 0 && !sourceKeyword) return null
                return (
                  <div className="flex flex-wrap items-center gap-1.5 pt-1.5 border-t border-slate-200/70 dark:border-white/10 text-xs">
                    <span className="text-[11px] font-medium text-muted-foreground mr-0.5">按辅助搜索词：</span>
                    <button
                      type="button"
                      onClick={() => updateFilters({ sourceKeyword: "" })}
                      className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11.5px] font-medium transition-colors border cursor-pointer ${
                        !sourceKeyword
                          ? "border-[#00BEBD] bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf]"
                          : "border-[#d7e0ec] dark:border-white/15 bg-[#f8fafc] dark:bg-white/[0.04] text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      全部词
                    </button>
                    {visibleKeywords.map((item) => {
                      const active = sourceKeyword === item.name
                      return (
                        <button
                          key={item.name}
                          type="button"
                          onClick={() => updateFilters({ sourceKeyword: active ? "" : item.name })}
                          className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11.5px] font-medium transition-colors border cursor-pointer ${
                            active
                              ? "border-[#00BEBD] bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf]"
                              : "border-[#d7e0ec] dark:border-white/15 bg-[#f8fafc] dark:bg-white/[0.04] text-slate-700 dark:text-slate-300 hover:border-[#00BEBD]/50"
                          }`}
                        >
                          <span>{item.name}</span>
                          <span className="text-[10.5px] opacity-70 tabular-nums">{item.count}</span>
                        </button>
                      )
                    })}
                  </div>
                )
              })()}
            </div>
          )}
        </div>
      </div>

      {actionNotice && (
        <div
          className={`flex items-center justify-between gap-2 rounded-lg border px-3 py-2 text-xs ${
            actionNotice.success
              ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300"
              : "border-red-500/30 bg-red-500/10 text-red-700 dark:text-red-300"
          }`}
        >
          <span>{privacyMode ? actionNotice.privacyText ?? actionNotice.text : actionNotice.text}</span>
          <button
            type="button"
            onClick={() => setActionNotice(null)}
            className="text-current opacity-60 hover:opacity-100 shrink-0"
          >
            ×
          </button>
        </div>
      )}
      {/* Phase 2：市场与行业决策分析大盘 */}
      {showCharts && (
        <MarketInsightsPanel
          platform={platform}
          selectedTrackId={selectedTrackId}
          availableTracks={availableTracks}
          onSelectTrack={onSelectTrack}
          filters={appliedChartFilters}
          windowDays={windowDays}
          includeInactive={includeInactive}
          includeFiltered={includeFiltered}
          onToggleIncludeFiltered={() => setIncludeFiltered((v) => !v)}
          refreshSignal={chartRefreshSignal}
          showCrossPlatformLink={false}
          hideInlineAiTrigger
          compactSourceBar
          aiSummaryTriggerSeq={aiSummaryTriggerSeq}
          onMetaSnapshot={setInsightsMeta}
          onNavigateToJobs={onNavigateToJobs ? ({ industry, ...intent }) => onNavigateToJobs({
            ...intent,
            filters: industry === undefined ? appliedChartFilters : { ...appliedChartFilters, industry },
            observationFilter: includeInactive ? "ALL" : "DEFAULT",
          }) : undefined}
          onOpenJobDetail={handleOpenJobDetailById}
          onSourceKeywordsLoaded={setSourceKeywordCounts}
          onChangeSourceFilter={(nextSourceFilter) => updateFilters({ sourceFilter: nextSourceFilter })}
        />
      )}

      {/* 岗位推荐清单（偏好维度高亮表格 + 右侧滑出 JD 核对抽屉 + AI 深度分析入口） */}
      {showJobs && (
        <Card className="overflow-hidden">
          <CardHeader className="px-4 sm:px-5 pb-3 space-y-3">
            {/* 标题行 + 轻量工具按钮 */}
            <div className="flex flex-wrap items-center justify-between gap-2.5">
              <div className="flex flex-wrap items-center gap-2.5">
                <CardTitle className="text-base flex items-center gap-2">
                  <BiBriefcase className="text-[#00BEBD]" />
                  定制化推荐清单
                  <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-xs font-semibold tabular-nums text-foreground">
                    {total} 岗
                  </span>
                  <InfoTip
                    label="列表阅读与快捷键说明"
                    maxWidth={320}
                    content={
                      <div className="space-y-1">
                        <div>• 点击任意行打开右侧 JD 核对抽屉（支持键盘 ↑ / ↓ 切换岗位、Esc 关闭）。</div>
                        <div>
                          • <span className="text-emerald-300 font-semibold">绿字薪资 / ★ 商圈</span> 代表命中你在「求职意向」中设置的期望区间或通勤区。
                        </div>
                        <div>• 悬停匹配分可查看综合象限、主客观分项与推荐理由，点击可展开 10 维拆解。</div>
                      </div>
                    }
                  />
                </CardTitle>
              </div>

              <div className="flex flex-wrap items-center gap-1.5">
                {platformDesc.requiresLogin && (
                  <Tooltip content={`只读同步你在 ${platformDesc.displayName} 手机 App / 网页收藏（感兴趣）的岗位并入库打分；老岗 0 点击打标，单次最多补抓 15 条缺 JD 收藏岗保护账号`}>
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={syncingFavorites}
                      onClick={() => void handleSyncFavorites()}
                      className="h-8 text-xs px-2.5 gap-1"
                    >
                      {syncingFavorites ? (
                        <Loader2 className="h-3.5 w-3.5 animate-spin text-amber-500" />
                      ) : (
                        <Star className="h-3.5 w-3.5 text-amber-500" />
                      )}
                      <span>{syncingFavorites ? "同步收藏中…" : "同步平台收藏"}</span>
                    </Button>
                  </Tooltip>
                )}
                {(() => {
                  const pActive = platformAiTasks.filter(
                    (t) => t.status === "QUEUED" || t.status === "COLLECTING" || t.status === "ANALYZING"
                  ).length
                  const pFailed = platformAiTasks.filter((t) => t.status === "FAILED").length
                  const pDone = platformAiTasks.filter((t) => t.status === "DONE").length
                  if (!(pActive === 0 && pFailed === 0 && platformAiTasks.length > 0)) return null
                  return (
                    <Tooltip content={`查看最近完成的 ${platformDesc.shortLabel} AI 深度分析任务记录`}>
                      <button
                        type="button"
                        onClick={() => setAiQueueExpanded((v) => !v)}
                        className={`inline-flex h-8 items-center gap-1.5 rounded-md border px-2.5 text-xs font-medium transition-colors tabular-nums ${
                          aiQueueExpanded
                            ? "border-violet-500/50 bg-violet-500/12 text-violet-700 dark:text-violet-300"
                            : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-violet-700 dark:hover:text-violet-300 hover:border-violet-400/50"
                        }`}
                      >
                        <Sparkles className="h-3.5 w-3.5 text-violet-500" />
                        <span>AI 队列 · {pDone || platformAiTasks.length}</span>
                      </button>
                    </Tooltip>
                  )
                })()}
                <Tooltip content="显示或隐藏补充列">
                  <button
                    ref={colBtnRef}
                    type="button"
                    onClick={() => {
                      const rect = colBtnRef.current?.getBoundingClientRect()
                      if (rect) {
                        setColMenuPos({ top: rect.bottom + 6, right: Math.max(12, window.innerWidth - rect.right) })
                      }
                      setShowColMenu((v) => !v)
                    }}
                    className="inline-flex h-8 items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-2.5 text-xs text-muted-foreground hover:text-foreground hover:border-slate-300 transition-colors"
                  >
                    <Columns3 className="h-3.5 w-3.5" />
                    列设置
                  </button>
                </Tooltip>
                <Link href="/preferences">
                  <Button size="sm" variant="outline" className="h-8 text-xs px-2.5">
                    <BiSlider className="mr-1" /> 偏好权重
                  </Button>
                </Link>
                <Button
                  size="sm"
                  variant="outline"
                  onClick={handleRecalculatePreScreen}
                  disabled={rescoring || loadingList}
                  className="h-8 text-xs px-2.5"
                >
                  <BiRefresh className={`mr-1 ${rescoring ? "animate-spin" : ""}`} />
                  {rescoring ? "重算中..." : "重算"}
                </Button>
                <Button
                  size="sm"
                  variant="outline"
                  onClick={exportCSV}
                  disabled={exporting || loadingList}
                  className="h-8 text-xs px-2.5 border-emerald-500/40 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-500/10"
                >
                  <BiDownload className="mr-1" />
                  {exporting ? "导出中..." : "导出CSV"}
                </Button>
              </div>
            </div>

            {(rescoringInProgress || pendingScoreCount > 0) && (
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-amber-500/35 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-200">
                <span>
                  {rescoringInProgress
                    ? `后台正在整库一致重算评分快照（待更新 ${pendingScoreCount} 条），完成后点击刷新查看最新版本`
                    : `有 ${pendingScoreCount} 条岗位尚未同步到最新求职意向版本，可点击右上角「重算」立即更新`}
                </span>
                <Button
                  size="sm"
                  variant="outline"
                  onClick={() => loadList(page, size, activeFilters)}
                  disabled={loadingList}
                  className="h-6 px-2.5 text-[11px]"
                >
                  刷新状态
                </Button>
              </div>
            )}

            {/* 第二层：列表专属 2 行清爽快捷筛选栏（排序收敛为下拉，低频开关收进「更多状态」） */}
            {(() => {
              const moreQuickActiveCount =
                (activeHrOnly ? 1 : 0) +
                (freshOnly ? 1 : 0) +
                (changedOnly ? 1 : 0) +
                (platform === "soe" && soeUnexpiredOnly ? 1 : 0)
              return (
            <div className="rounded-xl border border-slate-200/90 dark:border-white/10 bg-slate-50/75 dark:bg-white/5 px-3 py-2 space-y-1.5">
              {/* 子行 1：时效视角 + 排序下拉 + 高频状态开关 + 更多状态浮层 */}
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="inline-flex flex-wrap items-center gap-0.5 rounded-lg border border-slate-200/90 dark:border-white/15 bg-white dark:bg-blacksection p-0.5">
                  {([
                    { value: "DEFAULT", label: "推荐池" },
                    { value: "ACTIVE_ONLY", label: "仅在招" },
                    { value: "UNSEEN_ONLY", label: unseenCount > 0 ? `近期未见 (${unseenCount})` : "近期未见" },
                    { value: "IGNORED_ONLY", label: ignoredCount > 0 ? `已忽略/关闭 (${ignoredCount})` : "已忽略/关闭" },
                    { value: "ALL", label: "全部" },
                  ] as const).map((tab) => (
                    <button
                      key={tab.value}
                      type="button"
                      onClick={() => setObservationFilter(tab.value)}
                      className={`rounded-md px-2 py-1 text-xs font-medium transition-colors cursor-pointer ${
                        observationFilter === tab.value
                          ? "bg-blue-600 text-white shadow-sm"
                          : "text-muted-foreground hover:text-foreground hover:bg-slate-100/80 dark:hover:bg-white/10"
                      }`}
                    >
                      {tab.label}
                    </button>
                  ))}
                </div>

                <div className="flex flex-wrap items-center gap-1.5">
                  {/* 排序收敛为紧凑下拉，腾出第二行空间 */}
                  <div className="inline-flex items-center gap-1">
                    <span className="text-[11px] text-muted-foreground hidden sm:inline">排序</span>
                    <Select
                      aria-label="列表排序方式"
                      value={sortBy}
                      onChange={(e) => setSortBy(e.target.value as JobListSort)}
                      className="h-7 w-[124px] rounded-full border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-2.5 text-xs"
                    >
                      <option value="score">规则分 ↓</option>
                      <option value="ai_score">{`AI 深度分${aiDeepCount > 0 ? ` (${aiDeepCount})` : ""} ↓`}</option>
                      {platform === "soe" && <option value="deadline">即将截止 ↑</option>}
                      <option value="freshness">新鲜度 ↓</option>
                      <option value="latest">最新发现 ↓</option>
                      <option value="salary">薪资 ↓</option>
                      {platform !== "wpin" && <option value="distance">离常驻地最近</option>}
                    </Select>
                  </div>
                  {sortBy === "distance" && platform !== "wpin" && !loadingList && (
                    resolvedDistanceOrigin ? (
                      <div className="inline-flex flex-wrap items-center gap-1.5 rounded-full border border-teal-500/25 bg-teal-500/[0.06] px-2.5 py-0.5 text-xs">
                        <span className="text-foreground/90">
                          {resolvedDistanceOrigin.source === "USER_MANUAL" || resolvedDistanceOrigin.source === "MAP_PICK" ? (
                            <>
                              起点：<span className="font-medium privacy-mask">{resolvedDistanceOrigin.label}</span>
                              {resolvedDistanceOrigin.estimated && <span className="text-muted-foreground"> · 区域估算</span>}
                            </>
                          ) : resolvedDistanceOrigin.source === "PREFERRED_DISTRICT" ? (
                            <span className="text-muted-foreground">按意向区「{resolvedDistanceOrigin.label}」估算</span>
                          ) : (
                            <span className="text-muted-foreground">
                              按「{resolvedDistanceOrigin.city || resolvedDistanceOrigin.label}」市中心粗排
                            </span>
                          )}
                        </span>
                        <button
                          type="button"
                          onClick={() => setShowCommuteDialog(true)}
                          className="font-medium text-teal-700 dark:text-teal-300 hover:underline cursor-pointer"
                        >
                          {resolvedDistanceOrigin.source === "USER_MANUAL" || resolvedDistanceOrigin.source === "MAP_PICK"
                            ? "修改"
                            : "设精确点"}
                        </button>
                      </div>
                    ) : (
                      <Button
                        type="button"
                        variant="link"
                        className="h-7 px-1 text-xs text-teal-700 dark:text-teal-300"
                        onClick={() => setShowCommuteDialog(true)}
                      >
                        设置常驻点
                      </Button>
                    )
                  )}
                  {sortBy === "distance" && platform !== "wpin" && resolvedDistanceOrigin && !loadingList && total > 0 && hasDistanceResults === false && (
                    <span role="status" className="text-xs text-muted-foreground">当前岗位地址精度不足，暂无法比较距离</span>
                  )}

                  <button
                    type="button"
                    onClick={toggleOnlyUndelivered}
                    className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                      onlyUndeliveredActive
                        ? "border-cyan-500 bg-cyan-500/15 text-cyan-800 dark:text-cyan-200"
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    {onlyUndeliveredActive ? "✓ " : ""}仅未投递
                  </button>

                  {(trackedCount > 0 || trackerFilter === "TRACKED") && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("TRACKED")}
                      className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                        trackerFilter === "TRACKED"
                          ? "border-sky-500 bg-sky-500/15 text-sky-800 dark:text-sky-200"
                          : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      {trackerFilter === "TRACKED" ? "✓ " : ""}跟进中{trackedCount > 0 ? ` (${trackedCount})` : ""}
                    </button>
                  )}

                  {(interviewingCount > 0 || trackerFilter === "INTERVIEW") && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("INTERVIEW")}
                      className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                        trackerFilter === "INTERVIEW"
                          ? "border-indigo-500 bg-indigo-500/15 text-indigo-800 dark:text-indigo-200"
                          : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      {trackerFilter === "INTERVIEW" ? "✓ " : ""}待面试{interviewingCount > 0 ? ` (${interviewingCount})` : ""}
                    </button>
                  )}

                  {(offerCount > 0 || trackerFilter === "OFFER") && (
                    <button
                      type="button"
                      onClick={() => toggleTrackerFilter("OFFER")}
                      className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                        trackerFilter === "OFFER"
                          ? "border-emerald-500 bg-emerald-500/15 text-emerald-800 dark:text-emerald-200"
                          : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      {trackerFilter === "OFFER" ? "✓ " : ""}Offer ({offerCount})
                    </button>
                  )}

                  <button
                    type="button"
                    onClick={() => setHideVetoed((v) => !v)}
                    className={`rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                      hideVetoed
                        ? "border-rose-500 bg-rose-500/15 text-rose-700 dark:text-rose-300"
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    {hideVetoed ? "✓ " : ""}隐藏红线(D)
                  </button>

                  {/* 低频状态开关折叠进轻量浮层 */}
                  <button
                    ref={moreQuickBtnRef}
                    type="button"
                    aria-expanded={showMoreQuickMenu}
                    onClick={() => {
                      const rect = moreQuickBtnRef.current?.getBoundingClientRect()
                      if (rect) {
                        setMoreQuickMenuPos({
                          top: rect.bottom + 6,
                          right: Math.max(12, window.innerWidth - rect.right),
                        })
                      }
                      setShowMoreQuickMenu((v) => !v)
                    }}
                    className={`inline-flex items-center gap-1 rounded-full px-2.5 py-1 text-xs font-medium border transition-colors cursor-pointer ${
                      moreQuickActiveCount > 0 || showMoreQuickMenu
                        ? "border-primary/50 bg-primary/10 text-primary"
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    <span>更多状态</span>
                    {moreQuickActiveCount > 0 && (
                      <span className="inline-flex h-4 min-w-4 items-center justify-center rounded-full bg-primary px-1 text-[10px] font-semibold text-primary-foreground tabular-nums">
                        {moreQuickActiveCount}
                      </span>
                    )}
                    <ChevronDown className={`h-3 w-3 transition-transform ${showMoreQuickMenu ? "rotate-180" : ""}`} />
                  </button>
                </div>
              </div>

              {/* 子行 2：等级多选胶囊 +（央国企页）招考/形态/专业筛合并同行 */}
              <div className="flex flex-wrap items-center justify-between gap-2 pt-1.5 border-t border-slate-200/70 dark:border-white/10">
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-xs text-muted-foreground mr-0.5">等级：</span>
                  <button
                    type="button"
                    onClick={() => setSelectedGrades([])}
                    className={`rounded-full px-2.5 py-0.5 text-xs font-medium border transition-colors cursor-pointer ${
                      selectedGrades.length === 0
                        ? "border-slate-700 bg-slate-800 text-white dark:border-slate-200 dark:bg-slate-200 dark:text-slate-900"
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    全部
                  </button>
                  {(["S", "A", "B", "C", "D"] as const).map((g) => {
                    const active = selectedGrades.includes(g)
                    const cnt = gradeCounts[g] ?? 0
                    const activeCls =
                      g === "S"
                        ? "border-emerald-500 bg-emerald-500 text-white"
                        : g === "A"
                        ? "border-blue-500 bg-blue-500 text-white"
                        : g === "B"
                        ? "border-cyan-500 bg-cyan-500 text-white"
                        : g === "C"
                        ? "border-amber-500 bg-amber-500 text-white"
                        : "border-rose-500 bg-rose-500 text-white"
                    return (
                      <button
                        key={g}
                        type="button"
                        onClick={() =>
                          setSelectedGrades((prev) =>
                            prev.includes(g) ? prev.filter((x) => x !== g) : [...prev, g]
                          )
                        }
                        className={`rounded-full px-2 py-0.5 text-xs font-semibold border transition-colors tabular-nums cursor-pointer ${
                          active
                            ? activeCls
                            : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-slate-700 dark:text-slate-200 hover:border-slate-400"
                        }`}
                      >
                        {g} ({cnt})
                      </button>
                    )
                  })}
                </div>

                {/* 央国企专属 0-Key 快捷筛并入第 2 行右侧，彻底消灭笨重第 3 行 */}
                {platform === "soe" && (
                  <div className="flex flex-wrap items-center gap-1.5">
                    <div className="inline-flex items-center gap-0.5 rounded-full border border-slate-200/90 dark:border-white/15 bg-white dark:bg-blacksection p-0.5">
                      {([
                        { key: "", label: "全招考" },
                        { key: "CAMPUS", label: "校招" },
                        { key: "SOCIAL", label: "社招" },
                        { key: "INTERN", label: "实习" },
                      ] as const).map((opt) => (
                        <button
                          key={opt.key || "ALL"}
                          type="button"
                          onClick={() => setSoeRecruitmentType(opt.key)}
                          className={`rounded-full px-2 py-0.5 text-[11.5px] font-medium transition-colors cursor-pointer ${
                            soeRecruitmentType === opt.key
                              ? "bg-teal-600 text-white"
                              : "text-muted-foreground hover:text-foreground"
                          }`}
                        >
                          {opt.label}
                        </button>
                      ))}
                    </div>

                    <Select
                      aria-label="央国企岗位形态"
                      value={soeEntryType}
                      onChange={(e) => setSoeEntryType(e.target.value as "" | "JOB" | "NOTICE")}
                      className="h-7 w-[92px] rounded-full border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-2.5 text-xs"
                    >
                      <option value="">岗位+公告</option>
                      <option value="JOB">仅具体岗位</option>
                      <option value="NOTICE">仅招聘公告</option>
                    </Select>

                    <div className="relative">
                      <Input
                        value={soeMajorDraft}
                        onChange={(e) => setSoeMajorDraft(e.target.value)}
                        onKeyDown={(e) => {
                          if (isImeSafeEnter(e)) {
                            setSoeMajorFilter(soeMajorDraft.trim())
                          }
                        }}
                        placeholder="按专业筛选（回车）"
                        title="输入专业关键词后按回车筛选，自动包含「专业不限」岗位"
                        className="h-7 w-40 rounded-full pr-6 text-xs bg-white dark:bg-blacksection"
                      />
                      {(soeMajorDraft || soeMajorFilter) && (
                        <button
                          type="button"
                          aria-label="清空专业筛选"
                          onClick={() => {
                            setSoeMajorDraft("")
                            setSoeMajorFilter("")
                          }}
                          className="absolute right-1.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground cursor-pointer"
                        >
                          <BiX className="text-sm" />
                        </button>
                      )}
                    </div>
                  </div>
                )}
              </div>
            </div>
              )
            })()}

            {/* Phase 3：AI 深度分析队列（按当前平台隔离展示，杜绝误点外平台任务打开同 ID 无关岗位） */}
            {(() => {
              const pRunning = platformAiTasks.filter((t) => t.status === "COLLECTING" || t.status === "ANALYZING").length
              const pQueued = platformAiTasks.filter((t) => t.status === "QUEUED").length
              const pActive = pRunning + pQueued
              const pDone = platformAiTasks.filter((t) => t.status === "DONE").length
              const pFailed = platformAiTasks.filter((t) => t.status === "FAILED").length
              if (!((pActive > 0 || pFailed > 0 || aiQueueExpanded) && platformAiTasks.length > 0)) return null
              const runningTask =
                platformAiTasks.find((t) => t.status === "COLLECTING" || t.status === "ANALYZING") ||
                platformAiTasks.find((t) => t.status === "QUEUED")
              return (
                <div className="rounded-xl border border-violet-500/30 bg-violet-500/[0.06] px-3 py-2 text-xs space-y-2">
                  <div className="flex flex-wrap items-center justify-between gap-2">
                    <div className="flex flex-wrap items-center gap-2 min-w-0">
                      {pActive > 0 ? (
                        <Loader2 className="h-3.5 w-3.5 animate-spin text-violet-600 dark:text-violet-400 shrink-0" />
                      ) : (
                        <Sparkles className="h-3.5 w-3.5 text-violet-600 dark:text-violet-400 shrink-0" />
                      )}
                      <span className="font-semibold text-violet-900 dark:text-violet-200">
                        {platformDesc.shortLabel} AI 深度分析队列
                      </span>
                      <span className="text-muted-foreground tabular-nums">
                        {pActive > 0 ? `进行中 ${pRunning} · 排队 ${pQueued}` : "队列空闲"}
                        {pDone > 0 ? ` · 已完成 ${pDone}` : ""}
                        {pFailed > 0 ? ` · 失败 ${pFailed}` : ""}
                      </span>
                      {runningTask && (
                        <span className="truncate max-w-[280px] rounded bg-white/80 dark:bg-blacksection/70 px-2 py-0.5 text-[11px] text-foreground">
                          {runningTask.status === "COLLECTING"
                            ? "背调中"
                            : runningTask.status === "ANALYZING"
                            ? "AI分析中"
                            : "排队中"}
                          ：{runningTask.companyName} · {runningTask.jobName}
                        </span>
                      )}
                    </div>
                    <button
                      type="button"
                      onClick={() => setAiQueueExpanded((v) => !v)}
                      className="inline-flex items-center gap-1 text-[11px] font-medium text-violet-700 dark:text-violet-300 hover:underline shrink-0"
                    >
                      {aiQueueExpanded ? "收起明细" : `查看任务 (${platformAiTasks.length})`}
                      {aiQueueExpanded ? <ChevronUp className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
                    </button>
                  </div>

                  {aiQueueExpanded && (
                    <div className="divide-y divide-violet-500/15 rounded-lg border border-violet-500/20 bg-white/90 dark:bg-blacksection/80 overflow-hidden max-h-56 overflow-y-auto">
                      {platformAiTasks.slice(0, 12).map((t) => {
                        const isActive = t.status === "QUEUED" || t.status === "COLLECTING" || t.status === "ANALYZING"
                        const isFailed = t.status === "FAILED" || t.status === "CANCELLED"
                        const isDone = t.status === "DONE"
                        return (
                          <div
                            key={t.id}
                            className="flex flex-wrap items-center justify-between gap-2 px-3 py-1.5 text-[11.5px]"
                          >
                            <div className="flex items-center gap-2 min-w-0">
                              <span
                                className={`rounded px-1.5 py-0.2 text-[10px] font-semibold shrink-0 ${
                                  isDone
                                    ? "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300"
                                    : isFailed
                                    ? "bg-rose-500/15 text-rose-700 dark:text-rose-300"
                                    : "bg-violet-500/15 text-violet-700 dark:text-violet-300"
                                }`}
                              >
                                {t.status === "QUEUED"
                                  ? "排队"
                                  : t.status === "COLLECTING"
                                  ? "背调中"
                                  : t.status === "ANALYZING"
                                  ? "分析中"
                                  : t.status === "DONE"
                                  ? "完成"
                                  : t.status === "CANCELLED"
                                  ? "已取消"
                                  : "失败"}
                              </span>
                              <button
                                type="button"
                                onClick={() => {
                                  if (t.sourceRowId != null) {
                                    void handleOpenJobDetailById(t.sourceRowId)
                                    setDrawerTab("ai")
                                  }
                                }}
                                className="truncate font-medium text-foreground hover:text-violet-600 dark:hover:text-violet-300 text-left"
                              >
                                {t.companyName || "-"} · {t.jobName || `岗位 #${t.sourceRowId}`}
                              </button>
                              {t.errorMessage && (
                                <Tooltip content={t.errorMessage} maxWidth={360}>
                                  <span className="truncate max-w-[240px] text-[10.5px] text-rose-600 dark:text-rose-400">
                                    {t.errorMessage}
                                  </span>
                                </Tooltip>
                              )}
                            </div>
                            <div className="flex items-center gap-1.5 shrink-0">
                              {isDone && t.sourceRowId != null && (
                                <button
                                  type="button"
                                  onClick={() => {
                                    void handleOpenJobDetailById(t.sourceRowId!)
                                    setDrawerTab("ai")
                                  }}
                                  className="text-[11px] font-medium text-violet-600 dark:text-violet-400 hover:underline"
                                >
                                  查看报告
                                </button>
                              )}
                              {isFailed && (
                                <button
                                  type="button"
                                  onClick={() => handleRetryAiTask(t.id)}
                                  className="inline-flex items-center gap-0.5 text-[11px] font-medium text-blue-600 dark:text-blue-400 hover:underline"
                                >
                                  <RotateCcw className="h-3 w-3" /> 重试
                                </button>
                              )}
                              {isActive && (
                                <button
                                  type="button"
                                  onClick={() => handleCancelAiTask(t.id)}
                                  className="inline-flex items-center gap-0.5 text-[11px] text-muted-foreground hover:text-rose-600"
                                >
                                  <XCircle className="h-3 w-3" /> 取消
                                </button>
                              )}
                            </div>
                          </div>
                        )
                      })}
                    </div>
                  )}
                </div>
              )
            })()}

            {batchStatusDelayed && (
              <p role="status" className="text-xs text-muted-foreground">批量投递进度暂时无法刷新，正在重试连接。</p>
            )}
            {/* 后台批量投递运行态横幅（切页/刷新自动恢复，支持随时查看详情或一键停止） */}
            {platformDesc.supportsSingleDeliver &&
              batchRunSnapshot &&
              batchRunSnapshot.state !== "IDLE" &&
              (batchRunSnapshot.state === "RUNNING" || batchRunSnapshot.runId !== dismissedBatchRunId) && (
                <div
                  className={`flex flex-wrap items-center justify-between gap-2 rounded-xl border px-3.5 py-2 text-xs ${
                    batchRunSnapshot.state === "RUNNING"
                      ? "border-teal-500/45 bg-teal-500/10 text-teal-950 dark:text-teal-100"
                      : batchRunSnapshot.state === "CIRCUIT_BROKEN"
                      ? "border-amber-500/45 bg-amber-500/10 text-amber-950 dark:text-amber-100"
                      : "border-emerald-500/35 bg-emerald-500/10 text-emerald-950 dark:text-emerald-100"
                  }`}
                >
                  <div className="flex flex-wrap items-center gap-2 min-w-0">
                    {batchRunSnapshot.state === "RUNNING" ? (
                      <Loader2 className="h-3.5 w-3.5 animate-spin shrink-0 text-teal-600 dark:text-teal-300" />
                    ) : batchRunSnapshot.state === "CIRCUIT_BROKEN" ? (
                      <ShieldAlert className="h-3.5 w-3.5 shrink-0 text-amber-600 dark:text-amber-400" />
                    ) : (
                      <Check className="h-3.5 w-3.5 shrink-0 text-emerald-600 dark:text-emerald-400" />
                    )}
                    <span className="font-semibold">
                      {batchRunSnapshot.state === "RUNNING"
                        ? `后台批量${platformDesc.deliverActionLabel}运行中（${batchRunSnapshot.processed}/${batchRunSnapshot.total}）`
                        : batchRunSnapshot.state === "CIRCUIT_BROKEN"
                        ? `后台批量${platformDesc.deliverActionLabel}已触发熔断暂停`
                        : batchRunSnapshot.state === "STOPPED"
                        ? `后台批量${platformDesc.deliverActionLabel}已停止`
                        : `后台批量${platformDesc.deliverActionLabel}已完成`}
                    </span>
                    <span className="tabular-nums opacity-85">
                      成功 {batchRunSnapshot.successCount}
                      {batchRunSnapshot.failedCount > 0 ? ` · 失败 ${batchRunSnapshot.failedCount}` : ""}
                      {batchRunSnapshot.skippedCount > 0 ? ` · 未发 ${batchRunSnapshot.skippedCount}` : ""}
                    </span>
                    {batchRunSnapshot.state === "RUNNING" && batchRunSnapshot.currentJobName && (
                      <span className="truncate max-w-[240px] opacity-80">
                        · 正在处理：{batchRunSnapshot.currentJobName}
                      </span>
                    )}
                  </div>
                  <div className="flex items-center gap-1.5 shrink-0">
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      onClick={() => setBatchDeliverModal({ mode: "monitor", jobs: [] })}
                      className="h-7 px-2.5 text-xs bg-white/85 dark:bg-blacksection/70"
                    >
                      查看明细
                    </Button>
                    {batchRunSnapshot.state === "RUNNING" ? (
                      <Button
                        type="button"
                        size="sm"
                        variant="destructive"
                        disabled={batchRunSnapshot.stopRequested || !batchRunSnapshot.runId}
                        onClick={() => {
                          if (batchRunSnapshot.runId) void handleStopBackgroundBatch(batchRunSnapshot.runId)
                        }}
                        className="h-7 px-2.5 text-xs"
                      >
                        {batchRunSnapshot.stopRequested ? "停止中…" : "立即停止"}
                      </Button>
                    ) : (
                      <button
                        type="button"
                        onClick={() => setDismissedBatchRunId(batchRunSnapshot.runId)}
                        className="rounded-lg px-2 py-1 text-[11px] opacity-75 hover:opacity-100 underline"
                      >
                        知道了
                      </button>
                    )}
                  </div>
                </div>
              )}

            {/* 批量操作浮条（仅勾选 ≥1 岗时浮现，手动送入 AI 深度分析的核心入口） */}
            {selectedIds.length > 0 && (
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-blue-500/40 bg-blue-500/10 px-3.5 py-2 text-xs animate-in fade-in duration-150">
                <div className="flex items-center gap-2 font-medium text-blue-900 dark:text-blue-200">
                  <span>
                    已选 <strong>{selectedIds.length}</strong> 个岗位
                  </span>
                  <span className="text-blue-400">|</span>
                  <button
                    type="button"
                    onClick={() => setSelectedIds([])}
                    className="text-blue-700 dark:text-blue-300 hover:underline font-normal"
                  >
                    取消选择
                  </button>
                </div>
                <div className="flex flex-wrap items-center gap-2">
                  <Button
                    type="button"
                    size="sm"
                    onClick={() => handleQueueAiDeep(selectedJobObjects)}
                    className="h-7 px-3 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
                  >
                    <Sparkles className="mr-1 h-3.5 w-3.5" />
                    送入 AI 深度分析 ({selectedIds.length})
                  </Button>
                  {platformDesc.supportsSingleDeliver && (() => {
                    const isBatchRunning = batchRunSnapshot?.state === "RUNNING"
                    const canReviewSelection = eligibleSelectedCount > 0
                      || selectedJobObjects.some((job) => getBatchDeliveryExclusionReason(job) === null)
                    const excludedCount = Math.max(0, selectedJobObjects.length - eligibleSelectedCount)
                    const batchLabel = isBatchRunning
                      ? `查看批量进度 (${batchRunSnapshot.processed}/${batchRunSnapshot.total})`
                      : !canReviewSelection
                      ? `批量确认${platformDesc.deliverActionLabel} (0可投)`
                      : eligibleSelectedCount === 0
                      ? `批量确认${platformDesc.deliverActionLabel} (0推荐 · 需手选)`
                      : eligibleSelectedCount > manualBatchDeliverLimit
                      ? `批量确认${platformDesc.deliverActionLabel} (本次${manualBatchDeliverLimit} · ${eligibleSelectedCount}可投)`
                      : excludedCount > 0
                      ? `批量确认${platformDesc.deliverActionLabel} (${eligibleSelectedCount}可投)`
                      : `批量确认${platformDesc.deliverActionLabel} (${eligibleSelectedCount})`
                    const batchTitle = isBatchRunning
                      ? "当前已有后台批量任务运行中，点击查看进度"
                      : !canReviewSelection
                      ? `当前勾选的 ${selectedJobObjects.length} 个岗位均已投递、已关闭或已忽略`
                      : eligibleSelectedCount === 0
                      ? "打开二次确认弹窗，核对默认跳过的岗位后可手动勾选"
                      : `打开二次确认弹窗：当前已选 ${selectedJobObjects.length} 岗中 ${eligibleSelectedCount} 岗可投${
                          excludedCount > 0 ? `（${excludedCount} 岗不参与默认勾选）` : ""
                        }，单次最多后台串行${platformDesc.deliverActionLabel} ${manualBatchDeliverLimit} 岗（可在「平台配置」中调整）`
                    return (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={
                          batchProcessing ||
                          deliveringId != null ||
                          (!isBatchRunning && !canReviewSelection)
                        }
                        onClick={() => {
                          if (isBatchRunning) {
                            setBatchDeliverModal({ mode: "monitor", jobs: [] })
                          } else {
                            setBatchDeliverModal({ mode: "review", jobs: selectedJobObjects })
                          }
                        }}
                        title={batchTitle}
                        className="h-7 px-2.5 text-xs border-teal-500/40 bg-white/85 dark:bg-blacksection/70 text-teal-700 dark:text-teal-300 hover:bg-teal-500/10 tabular-nums"
                      >
                        <Send className="mr-1 h-3.5 w-3.5" aria-hidden="true" />
                        {batchLabel}
                      </Button>
                    )
                  })()}
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={batchProcessing}
                    onClick={handleBatchIgnore}
                    className="h-7 px-2.5 text-xs bg-white/80 dark:bg-blacksection/70"
                  >
                    <EyeOff className="mr-1 h-3.5 w-3.5" />
                    {batchProcessing ? "处理中..." : "批量忽略"}
                  </Button>
                </div>
              </div>
            )}

          </CardHeader>

          <CardContent className="px-4 sm:px-5 pt-0">
            {(() => {
              const hasExtraCols = Object.values(extraCols).some(Boolean)
              const actionColCls = platform === "soe" ? "w-[164px] min-w-[164px]" : "w-[140px] min-w-[140px]"
              return (
            <div className="overflow-x-auto rounded-xl border border-slate-200/90 dark:border-white/15 bg-white dark:bg-blacksection">
              <table className={`w-full border-collapse text-left ${hasExtraCols ? "table-auto" : "min-w-[880px] table-fixed"}`}>
                <thead>
                  <tr className="bg-slate-50/95 dark:bg-white/5 border-b border-slate-200 dark:border-white/15 divide-x divide-slate-200/60 dark:divide-white/10 text-xs font-semibold text-slate-600 dark:text-slate-300">
                    <th className="sticky left-0 z-20 w-9 min-w-[36px] bg-slate-50 dark:bg-neutral-900 px-2 py-3 text-center align-middle">
                      <input
                        ref={selectAllCheckboxRef}
                        type="checkbox"
                        checked={allOnPageSelected}
                        onChange={toggleSelectAllOnPage}
                        aria-label="全选本页岗位"
                        className="h-3.5 w-3.5 align-middle accent-blue-600 cursor-pointer"
                      />
                    </th>
                    <th className="sticky left-9 z-20 w-[90px] min-w-[90px] bg-slate-50 dark:bg-neutral-900 px-1.5 py-3 text-center align-middle whitespace-nowrap shadow-[6px_0_12px_-6px_rgba(15,23,42,0.10)]">
                      匹配 / 等级
                    </th>
                    <th className={`${hasExtraCols ? "min-w-[164px] max-w-[280px]" : ""} px-2.5 py-3 text-center align-middle whitespace-nowrap`}>岗位 & 关键标签</th>
                    <th className="w-[104px] min-w-[96px] px-2 py-3 text-center align-middle whitespace-nowrap">薪资</th>
                    <th className={`${hasExtraCols ? "min-w-[128px] max-w-[220px]" : "w-[138px] 2xl:w-[188px]"} px-2.5 py-3 text-center align-middle whitespace-nowrap`}>公司 & 背景</th>
                    <th className="w-[76px] min-w-[76px] px-1.5 py-3 text-center align-middle whitespace-nowrap">地点 / 商圈</th>
                    <th className="w-[112px] min-w-[112px] px-2 py-3 text-center align-middle whitespace-nowrap">新鲜度 / HR</th>
                    <th className="w-[70px] min-w-[70px] px-1.5 py-3 text-center align-middle whitespace-nowrap">状态 / 跟进</th>
                    {extraCols.expDegree && <th className="w-[108px] min-w-[108px] px-3 py-3 text-center align-middle whitespace-nowrap">经验 / 学历</th>}
                    {extraCols.industry && <th className="w-[120px] min-w-[120px] max-w-[140px] px-3.5 py-3 text-center align-middle whitespace-nowrap">行业</th>}
                    {extraCols.hrDetail && <th className="w-[128px] min-w-[128px] max-w-[144px] px-3.5 py-3 text-center align-middle whitespace-nowrap">HR / 职位</th>}
                    {extraCols.recruitmentStatus && <th className="w-[92px] min-w-[92px] px-3 py-3 text-center align-middle whitespace-nowrap">招聘状态</th>}
                    {extraCols.firstSeen && <th className="w-[104px] min-w-[104px] px-3 py-3 text-center align-middle whitespace-nowrap">首次发现</th>}
                    {extraCols.address && <th className="w-[220px] min-w-[220px] max-w-[240px] px-3.5 py-3 text-center align-middle whitespace-nowrap">办公地址</th>}
                    <th className={`sticky right-0 z-20 ${actionColCls} bg-slate-50 dark:bg-neutral-900 px-1.5 py-3 text-center align-middle whitespace-nowrap shadow-[-6px_0_12px_-6px_rgba(15,23,42,0.12)]`}>
                      操作
                    </th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-200/80 dark:divide-white/10">
                  {items.length === 0 ? (
                    <tr>
                      <td
                        colSpan={
                          9 +
                          (extraCols.expDegree ? 1 : 0) +
                          (extraCols.industry ? 1 : 0) +
                          (extraCols.hrDetail ? 1 : 0) +
                          (extraCols.recruitmentStatus ? 1 : 0) +
                          (extraCols.firstSeen ? 1 : 0) +
                          (extraCols.address ? 1 : 0)
                        }
                        className="px-4 py-14 text-center text-muted-foreground"
                      >
                        <div className="flex flex-col items-center gap-2.5">
                          <BiBriefcase className="celadon-hide whale-hide text-4xl text-slate-300 dark:text-slate-600" />
                          <div className="celadon-only pointer-events-none select-none" aria-hidden="true">
                            <img
                              src="/celadon-empty-boat.png"
                              alt=""
                              className="mx-auto h-32 w-auto object-contain opacity-95"
                            />
                          </div>
                          <div className="whale-only pointer-events-none select-none" aria-hidden="true">
                            <img
                              src="/whale-empty-sleep.webp"
                              alt=""
                              draggable={false}
                              className="mx-auto h-32 w-auto object-contain opacity-95"
                            />
                          </div>
                          {platform === "soe" && !hasAnyFilter && !soeRecruitmentType && !soeEntryType && !soeMajorFilter.trim() && !soeUnexpiredOnly ? (
                            <>
                              <p className="celadon-serif text-sm font-medium text-foreground/85">尚未拉取央国企岗位</p>
                              <p className="text-xs text-muted-foreground">
                                当前定位「{emptyLocationSummary && emptyLocationSummary !== "未设地点" ? emptyLocationSummary : "默认意向城市"}」· 免登录公开源，点一次即完成首次建库
                              </p>
                              <div className="mt-1.5 flex flex-wrap items-center justify-center gap-2">
                                {onTriggerScanNow && (
                                  <Button
                                    type="button"
                                    size="sm"
                                    onClick={onTriggerScanNow}
                                    className="h-8 rounded-full px-4 text-xs"
                                  >
                                    立即拉取
                                  </Button>
                                )}
                                {onOpenConfig && (
                                  <Button
                                    type="button"
                                    size="sm"
                                    variant="outline"
                                    onClick={onOpenConfig}
                                    className="h-8 rounded-full px-3.5 text-xs"
                                  >
                                    调整城市与官方源
                                  </Button>
                                )}
                              </div>
                            </>
                          ) : (
                            <>
                              <p className="celadon-serif text-sm font-medium text-foreground/85">当前筛选条件下暂无匹配岗位</p>
                              <p className="celadon-only text-xs text-muted-foreground">风平水阔，可放宽筛选或点右上角「{platform === "soe" ? "立即拉取" : "增量快扫"}」寻觅新岗</p>
                              <p className="whale-only text-xs text-muted-foreground">大肥鱼抱着鲸鱼抱枕小憩中，放宽筛选或点右上角「{platform === "soe" ? "立即拉取" : "增量快扫"}」随时叫醒我~</p>
                            </>
                          )}
                        </div>
                      </td>
                    </tr>
                  ) : (
                    items.map((it) => {
                      const pre = it.preScreen
                      const grade = pre?.grade || "-"
                      const gradeStyle =
                        grade === "S"
                          ? "bg-emerald-500 text-white"
                          : grade === "A"
                          ? "bg-blue-500 text-white"
                          : grade === "B"
                          ? "bg-cyan-500 text-white"
                          : grade === "C"
                          ? "bg-amber-500 text-white"
                          : "bg-rose-500 text-white"

                      const roleMeta = getDimMeta(it, "role_skill_fit", prefHint)
                      const salaryMeta = getDimMeta(it, "salary_fit", prefHint)
                      const companyMeta = getDimMeta(it, "company_stability", prefHint)
                      const locationMeta = getDimMeta(it, "location_fit", prefHint)
                      const freshnessMeta = getDimMeta(it, "job_freshness", prefHint)
                      const freshness = resolveFreshness(it)
                      const recruitBadge = resolveRecruitmentBadge(it.recruitmentStatus)
                      const isDecisionMakerHr = Boolean(it.hrPosition && DECISION_MAKER_HR_REGEX.test(it.hrPosition))
                      const isSelected = selectedIds.includes(it.id)
                      const isActiveDrawerRow = drawerJobId === it.id
                      const isClosed = Boolean(it.platformClosed) || it.observationStatus === "CLOSED_CONFIRMED"
                      const isDelivered = it.deliveryStatus === "已投递"

                      // 提取紧凑的岗位/风险微标签（剔除已在薪资/商圈/公司/新鲜度列展示的重复理由，避免标签竖向堆叠）
                      const compactTags = (pre?.recommendReasons || [])
                        .filter(
                          (r) =>
                            !r.startsWith("薪资") &&
                            !r.startsWith("商圈匹配") &&
                            !r.startsWith("同城") &&
                            r !== "新出热岗" &&
                            !/^(已上市|未融资|不需要融资|[A-D]轮|天使轮|\d+-\d+人|\d+人以上)/.test(r)
                        )
                        .map((r) =>
                          r
                            .replace(/^成长线索[：:]\s*/, "成长: ")
                            .replace(/^学历门槛风险\((.+)\)$/, "学历风险: $1")
                        )
                        .slice(0, 2)
                      const districtDisplay =
                        it.district && it.district !== "未标注区域" ? it.district : it.location || "-"
                      const companySubParts = [
                        !extraCols.industry ? it.industry : null,
                        it.financingStage,
                        it.companyScale,
                      ].filter(Boolean)

                      return (
                        <tr
                          key={it.id}
                          onClick={() => openDrawer(it, "jd")}
                          className={`group cursor-pointer transition-colors ${
                            isActiveDrawerRow
                              ? "bg-blue-50/75 dark:bg-blue-950/30"
                              : isSelected
                              ? "bg-blue-50/40 dark:bg-blue-950/20"
                              : "bg-white dark:bg-blacksection hover:bg-slate-50/90 dark:hover:bg-white/5"
                          } ${it.demotedByUnseen ? "opacity-75" : ""}`}
                        >
                          {/* 1. 多选（左侧固定） */}
                          <td
                            className={`sticky left-0 z-10 w-9 min-w-[36px] px-2 py-3 text-center align-middle transition-colors ${
                              isActiveDrawerRow
                                ? "bg-blue-50 dark:bg-blue-950"
                                : isSelected
                                ? "bg-blue-50/95 dark:bg-blue-950/90"
                                : "bg-white dark:bg-neutral-900 group-hover:bg-slate-50 dark:group-hover:bg-neutral-800"
                            }`}
                            onClick={(e) => e.stopPropagation()}
                          >
                            <input
                              type="checkbox"
                              checked={isSelected}
                              onChange={() => toggleSelectOne(it.id)}
                              aria-label={`选择岗位 ${it.jobName || it.id}`}
                              className="h-3.5 w-3.5 accent-blue-600 cursor-pointer"
                            />
                          </td>

                          {/* 2. 匹配分 / 等级（左侧固定，横滚看额外列时始终可见） */}
                          <td
                            className={`sticky left-9 z-10 w-[92px] min-w-[92px] px-1.5 py-3 align-middle shadow-[6px_0_12px_-6px_rgba(15,23,42,0.10)] transition-colors ${
                              isActiveDrawerRow
                                ? "bg-blue-50 dark:bg-blue-950"
                                : isSelected
                                ? "bg-blue-50/95 dark:bg-blue-950/90"
                                : "bg-white dark:bg-neutral-900 group-hover:bg-slate-50 dark:group-hover:bg-neutral-800"
                            }`}
                            onClick={(e) => {
                              e.stopPropagation()
                              openDrawer(it, "score")
                            }}
                          >
                            <Tooltip
                              asBlock
                              side="right"
                              maxWidth={300}
                              content={
                                <div className="space-y-1">
                                  <div className="flex items-center justify-between gap-3 font-semibold text-white">
                                    <span>
                                      {grade} 级 · {pre?.totalScore != null ? `${pre.totalScore.toFixed(1)} 分` : "待评分"}
                                    </span>
                                    {pre?.quadrantLabel && (
                                      <span className="rounded bg-white/15 px-1.5 py-0.2 text-[10.5px] font-medium">
                                        {pre.quadrantLabel}
                                      </span>
                                    )}
                                  </div>
                                  <div className="text-[11px] text-slate-300 tabular-nums">
                                    主观 {pre?.subjectiveScore != null ? pre.subjectiveScore.toFixed(1) : "-"} · 客观{" "}
                                    {pre?.objectiveScore != null ? pre.objectiveScore.toFixed(1) : "-"} · 覆盖{" "}
                                    {pre?.scoredCount ?? 0}/{pre?.totalDimensionCount ?? 10} 维
                                  </div>
                                  {pre?.recommendReasons && pre.recommendReasons.length > 0 && (
                                    <div className="border-t border-white/10 pt-1 text-[11px] text-slate-200">
                                      {pre.recommendReasons.slice(0, 3).join(" · ")}
                                    </div>
                                  )}
                                  <div className="text-[10.5px] text-slate-400">点击查看完整 10 维评分拆解</div>
                                </div>
                              }
                            >
                              <div className="rounded-lg p-1 -m-1 hover:bg-blue-500/10 transition-colors">
                                <div className="flex items-center gap-1">
                                  <span className={`inline-flex h-5 w-5 shrink-0 items-center justify-center rounded text-[11px] font-bold ${gradeStyle}`}>
                                    {grade}
                                  </span>
                                  <span className="font-bold tabular-nums text-[13px] text-foreground">
                                    {pre?.totalScore != null ? pre.totalScore.toFixed(1) : "-"}
                                  </span>
                                  <span className="text-[10px] text-muted-foreground tabular-nums">
                                    {pre?.scoredCount ?? 0}/{pre?.totalDimensionCount ?? 10}
                                  </span>
                                </div>
                              </div>
                            </Tooltip>
                            {it.aiDeep?.totalScore != null && (
                              <div className="mt-1 flex flex-wrap items-center gap-1">
                                <Tooltip
                                  content={
                                    it.aiDeep.stale
                                      ? "AI 深度分（偏好或公司背调已更新，点击查看并按需重评）"
                                      : "点击直接查看 AI 深度评估报告与定制开场白"
                                  }
                                >
                                  <button
                                    type="button"
                                    onClick={(e) => {
                                      e.stopPropagation()
                                      openDrawer(it, "ai")
                                    }}
                                    className="inline-flex items-center gap-0.5 rounded bg-violet-500/15 hover:bg-violet-500/25 px-1.5 py-0.5 text-[10px] font-semibold text-violet-700 dark:text-violet-300 transition-colors"
                                  >
                                    <span>AI {it.aiDeep.totalScore.toFixed(0)}</span>
                                    {it.aiDeep.stale && (
                                      <span className="text-amber-600 dark:text-amber-400">·待重评</span>
                                    )}
                                  </button>
                                </Tooltip>
                              </div>
                            )}
                          </td>

                          {/* 3. 岗位 & 关键标签 */}
                          <td className="px-2.5 py-3 align-middle overflow-hidden">
                            <div className="flex items-center gap-1 min-w-0">
                              <Tooltip
                                content={
                                  <div className="space-y-0.5">
                                    <div className="font-semibold text-white">{it.jobName || "-"}</div>
                                    {pre?.vetoTriggered ? (
                                      <div className="text-rose-300 text-[11px]">
                                        触发红线：{(pre.vetoReasons || []).join("；")}
                                      </div>
                                    ) : roleMeta.tooltip ? (
                                      <div className="text-slate-300 text-[11px]">{roleMeta.tooltip}</div>
                                    ) : null}
                                  </div>
                                }
                              >
                                <span className="font-semibold text-sm text-foreground leading-5 truncate group-hover:text-blue-600 dark:group-hover:text-blue-400 transition-colors">
                                  {it.jobName || "-"}
                                </span>
                              </Tooltip>
                              {it.jobUrl && (
                                <Tooltip content={`在受控浏览器打开${platformDesc.displayName}原岗位页`} className="shrink-0">
                                  <a
                                    href={it.jobUrl}
                                    target="_blank"
                                    rel="noopener noreferrer"
                                    onClick={(e) => handleControlledJobLinkClick(e, it.jobUrl, platform, true)}
                                    aria-label={`打开${platformDesc.displayName}原岗位页`}
                                    className="inline-flex h-5 w-5 shrink-0 items-center justify-center rounded text-slate-400 opacity-45 group-hover:opacity-100 hover:bg-blue-500/10 hover:text-blue-600 dark:hover:text-blue-400 transition-all"
                                  >
                                    <ExternalLink className="h-3.5 w-3.5" />
                                  </a>
                                </Tooltip>
                              )}
                            </div>
                            <div className="mt-1.5 flex items-center gap-1.5 flex-wrap">
                              {selectedTrackId == null && it.bestTrackName && (() => {
                                const tc = getTrackColorStyle(it.bestTrackColor)
                                const extraTracks = (it.trackScores?.length ?? 0) > 1 ? (it.trackScores!.length - 1) : 0
                                return (
                                  <span
                                    title={
                                      it.trackScores && it.trackScores.length > 1
                                        ? it.trackScores.map((ts) => `${ts.trackName}: ${ts.preGrade ?? '-'} (${ts.preScore != null ? ts.preScore.toFixed(0) : '-'})`).join(" · ")
                                        : `最佳匹配岗位：${it.bestTrackName}`
                                    }
                                    className="inline-flex items-center gap-1 rounded-md border border-slate-200/80 dark:border-white/15 bg-slate-50 dark:bg-white/5 px-1.5 py-0.5 text-[10.5px] font-medium text-foreground/85 whitespace-nowrap"
                                  >
                                    <span className={`h-1.5 w-1.5 rounded-full shrink-0 ${tc.dot}`} />
                                    <span className="max-w-[90px] truncate">{it.bestTrackName}</span>
                                    {extraTracks > 0 && (
                                      <span className="text-[10px] text-muted-foreground">+{extraTracks}</span>
                                    )}
                                  </span>
                                )
                              })()}
                              {it.sourceType === "PLATFORM_EXPECT_FEED" && (
                                <Tooltip content={it.sourceExpectLabel ? `平台自选期望推荐流：${it.sourceExpectLabel}` : "来自平台自选期望推荐流"}>
                                  <span className="inline-flex items-center rounded-md bg-[#00BEBD]/14 px-1.5 py-0.5 text-[10.5px] font-medium text-[#008483] dark:text-[#2dd4bf] whitespace-nowrap">
                                    平台推荐
                                  </span>
                                </Tooltip>
                              )}
                              {(it.platformFavorite ?? (it.sourceType === "PLATFORM_FAVORITE")) && (
                                <Tooltip content="位于平台「收藏 / 感兴趣」列表中">
                                  <span className="inline-flex items-center gap-0.5 rounded-md bg-amber-500/15 px-1.5 py-0.5 text-[10.5px] font-medium text-amber-800 dark:text-amber-300 whitespace-nowrap">
                                    <Star className="h-2.5 w-2.5 fill-current shrink-0" />
                                    已收藏
                                  </span>
                                </Tooltip>
                              )}
                              {pre?.vetoTriggered && (
                                <span className="inline-flex items-center gap-0.5 rounded-md bg-rose-500/12 px-1.5 py-0.5 text-[10.5px] font-medium text-rose-700 dark:text-rose-300 whitespace-nowrap">
                                  <ShieldAlert className="h-3 w-3 shrink-0" />
                                  {(pre.vetoReasons || ["红线"])[0]}
                                </span>
                              )}
                              {(() => {
                                const sameRoleMatches = (it.crossPlatformMatches || []).filter((m) => m.sameRole)
                                if (sameRoleMatches.length === 0) return null
                                const deliveredMatch = sameRoleMatches.find((m) => m.deliveryStatus === "已投递")
                                const primary = deliveredMatch || sameRoleMatches[0]
                                const isPeerDelivered = Boolean(deliveredMatch)
                                return (
                                  <Tooltip
                                    content={
                                      <div className="space-y-0.5">
                                        <div className="font-semibold text-white">
                                          {isPeerDelivered ? "防重投提醒：其他平台已投递同岗" : "跨平台同岗提示"}
                                        </div>
                                        {sameRoleMatches.map((m, idx) => (
                                          <div key={idx} className="text-[11px] text-slate-200">
                                            {m.platformLabel}：{m.jobName || "-"}
                                            {m.salary ? `（${m.salary}）` : ""}
                                            {m.deliveryStatus === "已投递" ? " · 已投递" : ""}
                                          </div>
                                        ))}
                                      </div>
                                    }
                                  >
                                    <span
                                      className={`inline-flex items-center gap-0.5 rounded-md px-1.5 py-0.5 text-[10.5px] font-medium whitespace-nowrap ${
                                        isPeerDelivered
                                          ? "bg-amber-500/20 text-amber-800 dark:text-amber-200 border border-amber-500/35"
                                          : "bg-indigo-500/12 text-indigo-700 dark:text-indigo-300"
                                      }`}
                                    >
                                      {isPeerDelivered
                                        ? `${primary.platformLabel}已投同岗`
                                        : `同岗·${sameRoleMatches.map((m) => m.platformLabel).join("/")}`}
                                    </span>
                                  </Tooltip>
                                )
                              })()}
                              {platform === "soe" && (
                                <>
                                  {it.entryType === "NOTICE" && (
                                    <span className="inline-flex items-center rounded-md bg-indigo-500/14 px-1.5 py-0.5 text-[10.5px] font-medium text-indigo-700 dark:text-indigo-300 whitespace-nowrap">
                                      公告
                                    </span>
                                  )}
                                  {formatRecruitmentTypeLabel(it.recruitmentType) && (
                                    <span className="inline-flex items-center rounded-md bg-teal-500/14 px-1.5 py-0.5 text-[10.5px] font-medium text-teal-800 dark:text-teal-200 whitespace-nowrap">
                                      {formatRecruitmentTypeLabel(it.recruitmentType)}
                                    </span>
                                  )}
                                  {it.riskFlags && it.riskFlags.length > 0 && (
                                    <Tooltip content={`0-Key 用工排雷警示：检测到「${it.riskFlags.join(" / ")}」，请核对签约主体`}>
                                      <span className="inline-flex items-center gap-0.5 rounded-md bg-rose-500/15 px-1.5 py-0.5 text-[10.5px] font-semibold text-rose-700 dark:text-rose-300 whitespace-nowrap">
                                        <AlertTriangle className="h-3 w-3 shrink-0" />
                                        {it.riskFlags[0]}
                                      </span>
                                    </Tooltip>
                                  )}
                                  {it.majorRequirements && (
                                    <span className="text-[10.5px] text-muted-foreground truncate max-w-[140px]" title={`专业要求：${it.majorRequirements}`}>
                                      专业:{it.majorRequirements}
                                    </span>
                                  )}
                                </>
                              )}
                              {compactTags.map((tag, idx) => (
                                <span
                                  key={idx}
                                  className={`rounded-md px-1.5 py-0.5 text-[10.5px] leading-4 whitespace-nowrap ${
                                    tag.includes("风险") || tag.includes("偏低") || tag.includes("红线")
                                      ? "bg-amber-500/15 text-amber-800 dark:text-amber-300 font-medium"
                                      : "bg-blue-500/10 text-blue-700 dark:text-blue-300"
                                  }`}
                                >
                                  {tag}
                                </span>
                              ))}
                              {!extraCols.expDegree && (it.experience || it.degree) && (
                                <span className="text-[11px] text-muted-foreground whitespace-nowrap">
                                  {[it.experience, it.degree].filter(Boolean).join(" · ")}
                                </span>
                              )}
                            </div>
                          </td>

                          {/* 4. 薪资 */}
                          <td className="w-[104px] min-w-[96px] px-2 py-3 align-middle whitespace-nowrap overflow-hidden">
                            <Tooltip content={salaryMeta.tooltip || undefined}>
                              <div
                                className={`text-sm font-bold tabular-nums inline-flex items-center gap-0.5 ${
                                  salaryMeta.isHigh
                                    ? "text-emerald-600 dark:text-emerald-400"
                                    : salaryMeta.isLow
                                    ? "text-amber-600 dark:text-amber-400"
                                    : "text-foreground"
                                }`}
                              >
                                <span>{it.salary || "面议"}</span>
                                {salaryMeta.isTop && <span className="text-[11px] text-emerald-500">↑</span>}
                              </div>
                            </Tooltip>
                            {salaryMeta.isLow && (
                              <div className="mt-1">
                                <span className="rounded-md bg-amber-500/15 text-amber-700 dark:text-amber-300 px-1.5 py-0.5 text-[10px] font-medium">
                                  低于期望
                                </span>
                              </div>
                            )}
                          </td>

                          {/* 5. 公司 & 背景 */}
                          <td className="px-2.5 py-3 align-middle overflow-hidden">
                            <Tooltip
                              asBlock
                              content={
                                <div className="space-y-0.5">
                                  <div className="font-semibold text-white">{it.companyName || "-"}</div>
                                  {companySubParts.length > 0 && (
                                    <div className="text-slate-300 text-[11px]">{companySubParts.join(" · ")}</div>
                                  )}
                                  {companyMeta.tooltip && (
                                    <div className="text-slate-300 text-[11px]">{companyMeta.tooltip}</div>
                                  )}
                                </div>
                              }
                            >
                              <div className="flex items-center gap-1.5 min-w-0">
                                <span className="text-sm font-medium text-foreground leading-5 truncate">
                                  {it.companyName || "-"}
                                </span>
                                {(it.companyActiveJobCount ?? 0) >= 2 && (
                                  <span className="rounded-md bg-indigo-500/10 px-1.5 py-0.5 text-[10px] font-medium text-indigo-700 dark:text-indigo-300 shrink-0">
                                    {it.companyActiveJobCount}岗
                                  </span>
                                )}
                                {it.crossPlatformMatches &&
                                  it.crossPlatformMatches.length > 0 &&
                                  !it.crossPlatformMatches.some((m) => m.sameRole) && (
                                    <span className="rounded-md bg-teal-500/12 px-1.5 py-0.5 text-[10px] font-medium text-teal-700 dark:text-teal-300 shrink-0">
                                      同社·{it.crossPlatformMatches[0].platformLabel}
                                    </span>
                                  )}
                              </div>
                              <div className="mt-1 text-[11px] text-muted-foreground leading-4 truncate">
                                {platform === "soe"
                                  ? [
                                      formatCompanyTierLabel(it.companyTier) || it.companyNature,
                                      it.officialDomain,
                                      !it.officialDomain ? it.sourceSubPlatform : null,
                                    ]
                                      .filter(Boolean)
                                      .join(" · ") || "官方公开源"
                                  : companySubParts.length > 0
                                  ? companySubParts.join(" · ")
                                  : "背景待核实"}
                              </div>
                            </Tooltip>
                          </td>

                          {/* 6. 地点 / 商圈（同城默认仅展示行政区/商圈，跨城或异地时自动展示城市名） */}
                          <td className="w-[76px] min-w-[76px] px-1.5 py-3 align-middle text-center whitespace-nowrap overflow-hidden">
                            <Tooltip
                              content={
                                locationMeta.tooltip || it.companyAddress ? (
                                  <div className="space-y-0.5">
                                    {locationMeta.tooltip && <div>{locationMeta.tooltip}</div>}
                                    {it.companyAddress && (
                                      <div className="text-slate-300 text-[11px]">地址：{it.companyAddress}</div>
                                    )}
                                  </div>
                                ) : undefined
                              }
                            >
                              <div className="inline-flex flex-col items-center">
                                {(() => {
                                  const jobCity = (it.location || "").split(/[·•・/|\s,，-]+/)[0]?.trim() || ""
                                  const isCrossCity =
                                    Boolean(jobCity && prefHint.homeCity && !jobCity.includes(prefHint.homeCity) && !prefHint.homeCity.includes(jobCity))
                                  const showCitySub =
                                    Boolean(it.location && it.location !== districtDisplay && (hasMultipleCitiesOnPage || isCrossCity))
                                  return (
                                    <>
                                      {locationMeta.isHigh ? (
                                        <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/12 text-emerald-700 dark:text-emerald-300 px-1.5 py-0.5 text-xs font-medium max-w-[72px]">
                                          <Star className="h-3 w-3 fill-emerald-500 text-emerald-500 shrink-0" />
                                          <span className="truncate">{districtDisplay}</span>
                                        </span>
                                      ) : (
                                        <div
                                          className={`text-xs font-medium truncate max-w-[72px] mx-auto ${
                                            isCrossCity && !showCitySub
                                              ? "text-amber-600 dark:text-amber-400"
                                              : "text-foreground"
                                          }`}
                                        >
                                          {isCrossCity && !showCitySub ? `异地 · ${districtDisplay}` : districtDisplay}
                                        </div>
                                      )}
                                      {showCitySub && (
                                        <div
                                          className={`mt-0.5 text-[10.5px] truncate max-w-[72px] mx-auto ${
                                            isCrossCity ? "text-amber-600 dark:text-amber-400 font-medium" : "text-muted-foreground"
                                          }`}
                                        >
                                          {isCrossCity ? `异地 · ${jobCity}` : jobCity}
                                        </div>
                                      )}
                                    </>
                                  )
                                })()}
                                {sortBy === "distance" && platform !== "wpin" && resolvedDistanceOrigin && hasDistanceResults !== null && !loadingList && (
                                  <span className="mt-0.5 text-[10px] leading-tight text-muted-foreground">
                                    {typeof it.distanceKm === "number" ? (
                                      <>直线约 <span className="privacy-mask">{it.distanceKm.toFixed(1)} km</span></>
                                    ) : it.distanceNotApplicable ? "距离不适用" : "距离未知"}
                                  </span>
                                )}
                              </div>
                            </Tooltip>
                          </td>

                          {/* 7. 新鲜度 & HR 活跃（直接体现第 10 维 job_freshness 评分、阶段与复扫异动） */}
                          <td className="w-[112px] min-w-[112px] px-2 py-3 align-middle whitespace-nowrap overflow-hidden">
                            {(() => {
                              const fScore = freshnessMeta.score
                              const isSpecialObs =
                                isClosed ||
                                Boolean(it.userIgnored) ||
                                it.observationStatus === "IGNORED" ||
                                it.observationStatus === "UNSEEN_RECENTLY"

                              let stageLabel = it.vacancyStageLabel || freshness.label
                              let stageCls = "bg-slate-100 text-slate-700 dark:bg-white/10 dark:text-slate-300"

                              if (isSpecialObs) {
                                stageLabel = freshness.label
                                stageCls = freshness.cls
                              } else if (it.vacancyStage === "ZOMBIE_RISK" || (fScore != null && fScore < 40)) {
                                stageLabel = it.vacancyStage === "ZOMBIE_RISK" ? "疑似僵尸" : "活性偏冷"
                                stageCls = "bg-rose-500/15 text-rose-700 dark:text-rose-300 font-semibold"
                              } else if (it.vacancyStage === "LONG_ACTIVE" || (fScore != null && fScore < 65)) {
                                stageLabel = it.vacancyStage === "LONG_ACTIVE" ? "长挂待甄别" : "HR偏冷"
                                stageCls = "bg-amber-500/15 text-amber-800 dark:text-amber-300 font-semibold"
                              } else if (it.vacancyStage === "BASELINE") {
                                stageLabel = "基线追踪"
                                stageCls = "bg-indigo-500/10 text-indigo-700 dark:text-indigo-300 font-medium"
                              } else if (it.vacancyStage === "FRESH_HOT" || (fScore != null && fScore >= 85)) {
                                stageLabel = it.vacancyStageLabel || "新出热岗"
                                stageCls = "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 font-semibold"
                              } else if (it.vacancyStage === "FRESH" || (fScore != null && fScore >= 70)) {
                                stageLabel = it.vacancyStageLabel || "近期新岗"
                                stageCls = "bg-teal-500/12 text-teal-700 dark:text-teal-300 font-medium"
                              }

                              const obsShort =
                                it.observedDays != null
                                  ? `${it.observedDays}天`
                                  : (it.firstSeenAt || it.createdAt || "").slice(5, 10)

                              return (
                                <div className="flex flex-col items-start gap-1">
                                  {/* 第 1 行：新鲜度阶段 + 维度分（悬停看观测时长与详细原因） */}
                                  <div className="flex items-center gap-1 flex-wrap">
                                    <Tooltip
                                      content={
                                        <div className="space-y-0.5">
                                          <div className="font-semibold text-white">
                                            {stageLabel}
                                            {!isSpecialObs && fScore != null ? ` · ${fScore.toFixed(0)} 分` : ""}
                                            {!isSpecialObs && obsShort ? `（${obsShort}）` : ""}
                                          </div>
                                          {freshnessMeta.tooltip && <div>{freshnessMeta.tooltip}</div>}
                                          <div className="text-slate-300 text-[11px]">{freshness.tip}</div>
                                        </div>
                                      }
                                    >
                                      <button
                                        type="button"
                                        onClick={(e) => {
                                          e.stopPropagation()
                                          openDrawer(it, "score")
                                        }}
                                        className={`-ml-1 inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[10.5px] tabular-nums hover:opacity-85 transition-opacity ${stageCls}`}
                                      >
                                        <span>{stageLabel}</span>
                                        {!isSpecialObs && fScore != null && (
                                          <span className="opacity-85">· {fScore.toFixed(0)}</span>
                                        )}
                                      </button>
                                    </Tooltip>
                                    {recruitBadge && !extraCols.recruitmentStatus && (
                                      <span className={`inline-flex items-center rounded-md px-1.5 py-0.5 text-[10px] ${recruitBadge.cls}`}>
                                        {recruitBadge.label}
                                      </span>
                                    )}
                                  </div>

                                  {/* 第 2 行：央国企展示报名截止倒计时，商业平台展示 HR 活跃状态 */}
                                  {platform === "soe" ? (
                                    <div className="flex items-center gap-1 flex-wrap">
                                      {(() => {
                                        const ddl = formatDeadlineCountdown(it.deadlineAt)
                                        if (!ddl) {
                                          return (
                                            <span className="text-[10.5px] text-muted-foreground">
                                              {it.sourceSubPlatform ? it.sourceSubPlatform.slice(0, 10) : "长期有效/待核实"}
                                            </span>
                                          )
                                        }
                                        return (
                                          <Tooltip content={`官方报名截止：${ddl.dateStr}`}>
                                            <span
                                              className={`-ml-1 inline-flex items-center rounded-md px-1.5 py-0.5 text-[10.5px] font-semibold whitespace-nowrap ${
                                                ddl.expired
                                                  ? "bg-slate-200 text-slate-600 dark:bg-white/10 dark:text-slate-300"
                                                  : ddl.urgent
                                                  ? "bg-rose-500/15 text-rose-700 dark:text-rose-300"
                                                  : "bg-amber-500/12 text-amber-800 dark:text-amber-300"
                                              }`}
                                            >
                                              {ddl.label}
                                            </span>
                                          </Tooltip>
                                        )
                                      })()}
                                    </div>
                                  ) : (
                                    <div className="flex items-center gap-1 flex-wrap">
                                      <Tooltip
                                        content={
                                          <div className="space-y-0.5">
                                            <div className="font-semibold text-white">
                                              HR 状态：{it.hrActiveStatus || "未知"}
                                              {it.responseHeat === "HOT" ? " · 🔥 高活跃新放岗" : ""}
                                            </div>
                                            {(it.hrName || it.hrPosition) && (
                                              <div className="text-slate-200 text-[11px]">
                                                招聘人：{[it.hrName, it.hrPosition].filter(Boolean).join(" · ")}
                                              </div>
                                            )}
                                            {!isSpecialObs && obsShort && (
                                              <div className="text-slate-300 text-[11px]">观测记录：{obsShort}（{freshness.tip}）</div>
                                            )}
                                          </div>
                                        }
                                      >
                                        <span className="inline-flex items-center gap-1">
                                          <span className={`-ml-1 ${badgeClass("hr", it.hrActiveStatus)} !rounded-md !px-1.5`}>
                                            {it.hrActiveStatus || "未知"}
                                          </span>
                                          {it.responseHeat === "HOT" && <span className="text-[11px]">🔥</span>}
                                        </span>
                                      </Tooltip>
                                      {!extraCols.hrDetail && isDecisionMakerHr && it.hrPosition && (
                                        <Tooltip content={`业务决策人直招：${[it.hrName, it.hrPosition].filter(Boolean).join(" · ")}`}>
                                          <span className="rounded-md bg-violet-500/12 text-violet-700 dark:text-violet-300 px-1.5 py-0.5 text-[10px] font-medium truncate max-w-[100px]">
                                            直招·{it.hrPosition}
                                          </span>
                                        </Tooltip>
                                      )}
                                    </div>
                                  )}

                                  {/* 第 3 行（仅存在异动时按需显示）：近期复扫异动微标 */}
                                  {it.recentChanges && it.recentChanges.length > 0 && (() => {
                                    const uniqueChanges = Array.from(
                                      new Map(it.recentChanges.map((c) => [c.changeType, c])).values()
                                    ).slice(0, 2)
                                    return (
                                      <div className="-ml-1 flex flex-wrap items-center gap-1">
                                        {uniqueChanges.map((ch, idx) => {
                                          const pillCls =
                                            ch.changeType === "SALARY_UP" || ch.changeType === "REQ_RELAXED"
                                              ? "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300"
                                              : ch.changeType === "SALARY_DOWN" || ch.changeType === "CLOSED"
                                              ? "bg-rose-500/15 text-rose-700 dark:text-rose-300"
                                              : ch.changeType === "REOPENED" || ch.changeType === "HR_WARMED"
                                              ? "bg-sky-500/15 text-sky-700 dark:text-sky-300"
                                              : ch.changeType === "JD_UPDATED"
                                              ? "bg-violet-500/15 text-violet-700 dark:text-violet-300"
                                              : "bg-amber-500/15 text-amber-800 dark:text-amber-300"
                                          return (
                                            <Tooltip
                                              key={`${ch.changeType}-${idx}`}
                                              content={ch.summary || ch.changeLabel || ch.changeType}
                                            >
                                              <button
                                                type="button"
                                                onClick={(e) => {
                                                  e.stopPropagation()
                                                  openDrawer(it, "company")
                                                }}
                                                className={`inline-flex items-center rounded-md px-1.5 py-0.5 text-[10px] font-medium hover:opacity-85 transition-opacity ${pillCls}`}
                                              >
                                                {ch.changeLabel || ch.changeType}
                                              </button>
                                            </Tooltip>
                                          )
                                        })}
                                      </div>
                                    )
                                  })()}
                                </div>
                              )
                            })()}
                          </td>

                          {/* 8. 投递状态 & 投后跟进阶段 */}
                          <td className="w-[70px] min-w-[70px] px-1.5 py-3 align-middle text-center whitespace-nowrap overflow-hidden">
                            {it.tracker ? (
                              <Tooltip
                                content={
                                  <div className="space-y-0.5 text-left">
                                    <div className="font-semibold text-white">
                                      投后跟进：{it.tracker.stageLabel || trackerStageMeta(it.tracker.stage).label}
                                    </div>
                                    {it.tracker.interviewRound && <div>轮次：{it.tracker.interviewRound}</div>}
                                    {it.tracker.nextActionAt && <div>节点：{it.tracker.nextActionAt}</div>}
                                    {it.tracker.salaryNotes && (
                                      <div>谈薪：{privacyMode ? "已隐私隐藏" : it.tracker.salaryNotes}</div>
                                    )}
                                    <div className="text-[11px] text-slate-300 pt-0.5">点击编辑投后跟进与复盘笔记</div>
                                  </div>
                                }
                              >
                                <button
                                  type="button"
                                  onClick={(e) => {
                                    e.stopPropagation()
                                    openDrawer(it, "ai")
                                  }}
                                  className="inline-flex flex-col items-center gap-0.5 hover:opacity-85 transition-opacity"
                                >
                                  <span
                                    className={`inline-flex items-center rounded-full border px-2 py-0.5 text-[10.5px] font-semibold whitespace-nowrap ${
                                      trackerStageMeta(it.tracker.stage).chipCls
                                    }`}
                                  >
                                    {it.tracker.stageLabel || trackerStageMeta(it.tracker.stage).label}
                                  </span>
                                  {(it.tracker.interviewRound || it.tracker.nextActionAt) && (
                                    <span className="max-w-[68px] truncate text-[10px] text-muted-foreground tabular-nums">
                                      {it.tracker.interviewRound || it.tracker.nextActionAt}
                                    </span>
                                  )}
                                </button>
                              </Tooltip>
                            ) : (
                              <span className={badgeClass("delivery", it.deliveryStatus)}>
                                {it.deliveryStatus || "未投递"}
                              </span>
                            )}
                          </td>

                          {/* 可选补充列（宽度、内边距、对齐方式与表头严格 1:1 匹配） */}
                          {extraCols.expDegree && (
                            <td className="w-[108px] min-w-[108px] px-3 py-3 align-middle text-center whitespace-nowrap text-xs text-muted-foreground">
                              <div className="font-medium text-foreground/85">{it.experience || "-"}</div>
                              <div className="mt-0.5 text-[11px]">{it.degree || "-"}</div>
                            </td>
                          )}
                          {extraCols.industry && (
                            <td className="w-[120px] min-w-[120px] max-w-[140px] px-3.5 py-3 align-middle text-left text-xs text-muted-foreground">
                              <Tooltip content={it.industry || undefined} asBlock>
                                <div className="truncate">{it.industry || "-"}</div>
                              </Tooltip>
                            </td>
                          )}
                          {extraCols.hrDetail && (
                            <td className="w-[128px] min-w-[128px] max-w-[144px] px-3.5 py-3 align-middle text-left text-xs whitespace-nowrap">
                              <Tooltip
                                asBlock
                                content={
                                  it.hrName || it.hrPosition
                                    ? [it.hrName, it.hrPosition].filter(Boolean).join(" · ")
                                    : undefined
                                }
                              >
                                <div className="font-medium text-foreground truncate">{it.hrName || "-"}</div>
                                <div
                                  className={`text-[11px] mt-0.5 truncate ${isDecisionMakerHr ? "text-violet-600 dark:text-violet-400 font-medium" : "text-muted-foreground"}`}
                                >
                                  {it.hrPosition || "-"}
                                </div>
                              </Tooltip>
                            </td>
                          )}
                          {extraCols.recruitmentStatus && (
                            <td className="w-[92px] min-w-[92px] px-3 py-3 align-middle text-center whitespace-nowrap text-xs">
                              <span className={`inline-flex rounded-full px-2 py-0.5 text-[11px] ${recruitBadge ? recruitBadge.cls : "bg-slate-100 text-slate-600 dark:bg-white/10 dark:text-slate-300"}`}>
                                {it.recruitmentStatus || "招聘中"}
                              </span>
                            </td>
                          )}
                          {extraCols.firstSeen && (
                            <td className="w-[104px] min-w-[104px] px-3 py-3 align-middle text-center whitespace-nowrap text-xs tabular-nums text-muted-foreground">
                              {formatDateOnly(it.firstSeenAt || it.createdAt)}
                            </td>
                          )}
                          {extraCols.address && (
                            <td className="w-[220px] min-w-[220px] max-w-[240px] px-3.5 py-3 align-middle text-left text-xs text-muted-foreground">
                              <Tooltip content={it.companyAddress || undefined} asBlock>
                                <div className="leading-5 line-clamp-2 break-words">
                                  {it.companyAddress || "-"}
                                </div>
                              </Tooltip>
                            </td>
                          )}

                          {/* 9. 固定右侧操作列（与表头居中对齐，央国企 4 按钮给足 164px 杜绝常驻横向滑条） */}
                          <td
                            className={`sticky right-0 z-10 ${actionColCls} px-1.5 py-3 align-middle text-center whitespace-nowrap shadow-[-6px_0_12px_-6px_rgba(15,23,42,0.12)] transition-colors ${
                              isActiveDrawerRow
                                ? "bg-blue-50 dark:bg-blue-950"
                                : isSelected
                                ? "bg-blue-50/95 dark:bg-blue-950/90"
                                : "bg-white dark:bg-neutral-900 group-hover:bg-slate-50 dark:group-hover:bg-neutral-800"
                            }`}
                            onClick={(e) => e.stopPropagation()}
                          >
                            <div className="inline-flex items-center justify-center gap-1">
                              {platform === "soe" ? (
                                <>
                                  {it.jobUrl ? (
                                    <Button
                                      asChild
                                      size="sm"
                                      variant={isDelivered ? "outline" : "default"}
                                      className={`h-7 px-2 justify-center text-xs ${
                                        isDelivered
                                          ? "text-muted-foreground border-slate-200/90 dark:border-white/15 bg-slate-50 dark:bg-white/5"
                                          : "bg-primary hover:bg-primary/90 text-primary-foreground border-0"
                                      }`}
                                    >
                                      <a
                                        href={it.jobUrl}
                                        target="_blank"
                                        rel="noopener noreferrer"
                                        onClick={(e) => handleControlledJobLinkClick(e, it.jobUrl, "soe", true)}
                                      >
                                        {it.entryType === "NOTICE" ? "看公告" : "去网申"}
                                      </a>
                                    </Button>
                                  ) : (
                                    <Button
                                      type="button"
                                      size="sm"
                                      variant="outline"
                                      onClick={() => openDrawer(it, "jd")}
                                      className="h-7 px-2 text-xs"
                                    >
                                      看详情
                                    </Button>
                                  )}
                                  {!isDelivered && !isClosed && (
                                    <Tooltip content="标记为已网申，自动加入「面试与 Offer」追踪漏斗">
                                      <button
                                        type="button"
                                        disabled={deliveringId !== null}
                                        onClick={() => void handleDeliverSingle(it)}
                                        aria-label="标记已网申"
                                        className="inline-flex h-7 w-7 items-center justify-center rounded-md border border-emerald-500/40 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300 hover:bg-emerald-500/20 transition-colors"
                                      >
                                        {deliveringId === it.id ? (
                                          <Loader2 className="h-3.5 w-3.5 animate-spin" />
                                        ) : (
                                          <Check className="h-3.5 w-3.5" />
                                        )}
                                      </button>
                                    </Tooltip>
                                  )}
                                </>
                              ) : (
                                <Button
                                  type="button"
                                  size="sm"
                                  variant={isDelivered ? "outline" : "default"}
                                  disabled={isDelivered || isClosed || deliveringId !== null}
                                  onClick={() => handleDeliverSingle(it)}
                                  className={`h-7 w-[68px] px-0 justify-center text-xs ${
                                    isDelivered
                                      ? "text-muted-foreground border-slate-200/90 dark:border-white/15 bg-slate-50 dark:bg-white/5"
                                      : "bg-primary hover:bg-primary/90 text-primary-foreground border-0"
                                  }`}
                                >
                                  {deliveringId === it.id ? "..." : isDelivered ? "已投" : platformDesc.deliverActionLabel}
                                </Button>
                              )}

                              {(() => {
                                const runningAi = getActiveAiTask(it)
                                const hasAiReport = it.aiDeep?.totalScore != null
                                return (
                                  <Tooltip
                                    content={
                                      runningAi
                                        ? "AI 深度分析进行中，点击查看进度"
                                        : hasAiReport
                                        ? "查看 AI 深度报告与定制开场白"
                                        : "送入 AI 深度分析"
                                    }
                                  >
                                    <button
                                      type="button"
                                      disabled={queueSubmitting && !hasAiReport && !runningAi}
                                      onClick={() => {
                                        if (hasAiReport || runningAi) {
                                          openDrawer(it, "ai")
                                        } else {
                                          void handleQueueAiDeep([it], false)
                                        }
                                      }}
                                      className={`inline-flex h-7 w-7 items-center justify-center rounded-md border transition-colors ${
                                        hasAiReport
                                          ? "border-primary/40 bg-primary/15 text-primary hover:bg-primary/25"
                                          : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:border-primary/40 hover:text-primary"
                                      }`}
                                    >
                                      {runningAi ? (
                                        <Loader2 className="h-3.5 w-3.5 animate-spin" />
                                      ) : (
                                        <Sparkles className="h-3.5 w-3.5" />
                                      )}
                                    </button>
                                  </Tooltip>
                                )
                              })()}

                              <button
                                type="button"
                                aria-label="更多岗位操作"
                                onClick={(e) => {
                                  const rect = (e.currentTarget as HTMLButtonElement).getBoundingClientRect()
                                  setRowMenu((prev) =>
                                    prev?.job.id === it.id
                                      ? null
                                      : {
                                          job: it,
                                          top: Math.min(window.innerHeight - 190, rect.bottom + 6),
                                          right: Math.max(12, window.innerWidth - rect.right),
                                        }
                                  )
                                }}
                                className="inline-flex h-7 w-7 items-center justify-center rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground hover:border-slate-300 transition-colors"
                              >
                                <MoreHorizontal className="h-3.5 w-3.5" />
                              </button>
                            </div>
                          </td>
                        </tr>
                      )
                    })
                  )}
                </tbody>
              </table>
            </div>
              )
            })()}

            {/* 分页条 */}
            <div className="mt-4 flex flex-wrap items-center gap-3">
              <Button variant="outline" size="sm" onClick={() => loadList(Math.max(1, page - 1), size)} disabled={loadingList || page <= 1}>
                上一页
              </Button>
              <div className="text-xs sm:text-sm tabular-nums">
                第 {page} / {Math.max(1, Math.ceil(total / size))} 页
              </div>
              <Button variant="outline" size="sm" onClick={() => loadList(page + 1, size)} disabled={loadingList || page >= Math.ceil(total / size)}>
                下一页
              </Button>
              <div className="flex items-center gap-2 ml-2">
                <Label className="text-xs text-muted-foreground">跳至</Label>
                <Input
                  type="number"
                  value={inputPage}
                  onChange={(e) => setInputPage(e.target.value)}
                  onKeyDown={(e) => {
                    if (isImeSafeEnter(e)) {
                      const toPage = Math.max(1, Number(inputPage) || 1)
                      loadList(toPage, size)
                    }
                  }}
                  className="h-8 w-16 text-xs"
                />
                <Label className="text-xs text-muted-foreground">每页</Label>
                <Select
                  value={String(inputSize)}
                  onChange={(e) => {
                    const v = Number(e.target.value)
                    setInputSize(v)
                    loadList(1, Math.max(1, v))
                  }}
                  className="h-8 w-24 text-xs"
                >
                  <option value="20">20 条</option>
                  <option value="50">50 条</option>
                  <option value="100">100 条</option>
                  <option value="200">200 条</option>
                </Select>
              </div>
              <div className="ml-auto text-xs text-muted-foreground tabular-nums">共 {total} 条</div>
            </div>
          </CardContent>
        </Card>
      )}

      {/* Portal：列设置弹层（自动记忆到 localStorage） */}
      {showColMenu && colMenuPos && typeof document !== "undefined" &&
        createPortal(
          <div
            ref={colPopoverRef}
            style={{ top: `${colMenuPos.top}px`, right: `${colMenuPos.right}px` }}
            className="fixed z-[9999] w-52 origin-top-right rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-neutral-900 shadow-xl p-2.5 space-y-1 text-xs animate-in fade-in zoom-in-95 duration-150"
          >
            <div className="font-semibold text-muted-foreground px-1 pb-1.5 mb-0.5 border-b border-slate-100 dark:border-white/10">
              按需展开补充列（自动记忆）
            </div>
            {(
              [
                { key: "expDegree", label: "独立「经验 / 学历」列" },
                { key: "industry", label: "独立「行业」列" },
                { key: "hrDetail", label: "独立「HR 姓名 / 职位」列" },
                { key: "recruitmentStatus", label: "独立「招聘状态」列" },
                { key: "firstSeen", label: "「首次发现日期」列" },
                { key: "address", label: "「详细办公地址」列" },
              ] as const
            ).map((opt) => (
              <label
                key={opt.key}
                className="flex items-center gap-2 rounded-lg px-1.5 py-1 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer"
              >
                <input
                  type="checkbox"
                  checked={extraCols[opt.key]}
                  onChange={(e) => updateExtraCol(opt.key, e.target.checked)}
                  className="h-3.5 w-3.5 accent-blue-600"
                />
                <span>{opt.label}</span>
              </label>
            ))}
          </div>,
          document.body
        )}

      {/* Portal：「更多状态」低频筛选浮层 */}
      {showMoreQuickMenu && moreQuickMenuPos && typeof document !== "undefined" &&
        createPortal(
          <div
            ref={moreQuickPopoverRef}
            style={{ top: `${moreQuickMenuPos.top}px`, right: `${moreQuickMenuPos.right}px` }}
            className="fixed z-[9999] w-52 origin-top-right rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-neutral-900 shadow-2xl p-2 text-xs space-y-1 animate-in fade-in zoom-in-95 duration-150"
          >
            <div className="px-2 py-1 text-[11px] font-semibold text-muted-foreground border-b border-slate-100 dark:border-white/10">
              更多状态筛选
            </div>
            {hasHrActiveStatus && (
              <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
                <input
                  type="checkbox"
                  checked={activeHrOnly}
                  onChange={() => setActiveHrOnly((v) => !v)}
                  className="h-3.5 w-3.5 accent-emerald-600"
                />
                <span>仅活跃 HR</span>
              </label>
            )}
            <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
              <input
                type="checkbox"
                checked={freshOnly}
                onChange={() => setFreshOnly((v) => !v)}
                className="h-3.5 w-3.5 accent-teal-600"
              />
              <span>增量新岗（近 7 天新发现）</span>
            </label>
            <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
              <input
                type="checkbox"
                checked={changedOnly}
                onChange={() => setChangedOnly((v) => !v)}
                className="h-3.5 w-3.5 accent-violet-600"
              />
              <span>有条件异动</span>
            </label>
            {platform === "soe" && (
              <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
                <input
                  type="checkbox"
                  checked={soeUnexpiredOnly}
                  onChange={() => setSoeUnexpiredOnly((v) => !v)}
                  className="h-3.5 w-3.5 accent-amber-600"
                />
                <span>只看未截止</span>
              </label>
            )}
            {trackedCount === 0 && trackerFilter !== "TRACKED" && (
              <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
                <input
                  type="checkbox"
                  checked={false}
                  onChange={() => {
                    toggleTrackerFilter("TRACKED")
                    setShowMoreQuickMenu(false)
                  }}
                  className="h-3.5 w-3.5 accent-sky-600"
                />
                <span>跟进中 (0)</span>
              </label>
            )}
            {interviewingCount === 0 && trackerFilter !== "INTERVIEW" && (
              <label className="flex items-center gap-2 rounded-lg px-2 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 cursor-pointer">
                <input
                  type="checkbox"
                  checked={false}
                  onChange={() => {
                    toggleTrackerFilter("INTERVIEW")
                    setShowMoreQuickMenu(false)
                  }}
                  className="h-3.5 w-3.5 accent-indigo-600"
                />
                <span>待面试 (0)</span>
              </label>
            )}
          </div>,
          document.body
        )}

      {/* Portal：单行「⋯」操作菜单（绝不被表格容器裁切） */}
      {rowMenu && typeof document !== "undefined" &&
        createPortal(
          <div
            ref={rowMenuRef}
            style={{ top: `${rowMenu.top}px`, right: `${rowMenu.right}px` }}
            className="fixed z-[9999] w-44 origin-top-right rounded-xl border border-slate-200 dark:border-white/15 bg-white dark:bg-neutral-900 shadow-2xl p-1.5 text-xs space-y-0.5 animate-in fade-in zoom-in-95 duration-150"
          >
            <button
              type="button"
              onClick={() => {
                openDrawer(rowMenu.job, "jd")
                setRowMenu(null)
              }}
              className="w-full text-left rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10"
            >
              核对完整招聘 JD
            </button>
            <button
              type="button"
              onClick={() => {
                openDrawer(rowMenu.job, "score")
                setRowMenu(null)
              }}
              className="w-full text-left rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10"
            >
              查看 10 维评分拆解
            </button>
            <button
              type="button"
              onClick={() => {
                const target = rowMenu.job
                setRowMenu(null)
                openDrawer(target, "ai")
                if (target.aiDeep?.totalScore == null && !getActiveAiTask(target)) {
                  void handleQueueAiDeep([target], false)
                }
              }}
              className="w-full text-left rounded-lg px-2.5 py-1.5 text-violet-700 dark:text-violet-300 hover:bg-violet-500/10"
            >
              {rowMenu.job.aiDeep?.totalScore != null ? "查看 AI 深度报告" : "运行 AI 深度分析"}
            </button>
            {rowMenu.job.jobUrl && (
              <a
                href={rowMenu.job.jobUrl}
                target="_blank"
                rel="noopener noreferrer"
                onClick={(e) => {
                  handleControlledJobLinkClick(e, rowMenu.job.jobUrl, platform)
                  setRowMenu(null)
                }}
                className="flex items-center justify-between w-full rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 text-blue-600 dark:text-blue-400"
              >
                <span>打开 {platformDesc.shortLabel} 原页</span>
                <ExternalLink className="h-3 w-3" />
              </a>
            )}
            <div className="my-1 border-t border-slate-100 dark:border-white/10" />
            {!(rowMenu.job.platformClosed || rowMenu.job.observationStatus === "CLOSED_CONFIRMED") && (
              <>
                <button
                  type="button"
                  disabled={updatingObsId === rowMenu.job.id}
                  onClick={() => {
                    const target = rowMenu.job
                    setRowMenu(null)
                    handleToggleIgnoreJob(target)
                  }}
                  className="w-full text-left rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10"
                >
                  {rowMenu.job.userIgnored || rowMenu.job.observationStatus === "IGNORED" ? "恢复到推荐池" : "忽略此岗位"}
                </button>
                <button
                  type="button"
                  disabled={updatingObsId === rowMenu.job.id}
                  onClick={() => {
                    const target = rowMenu.job
                    setRowMenu(null)
                    handleMarkJobClosed(target)
                  }}
                  className="w-full text-left rounded-lg px-2.5 py-1.5 hover:bg-slate-100 dark:hover:bg-white/10 text-muted-foreground hover:text-foreground"
                >
                  标记已停招归档
                </button>
              </>
            )}
            {rowMenu.job.companyName && (
              <button
                type="button"
                disabled={blacklistingCompany === rowMenu.job.companyName}
                onClick={() => {
                  const company = rowMenu.job.companyName
                  setRowMenu(null)
                  handleQuickBlacklistCompany(company)
                }}
                className="w-full text-left rounded-lg px-2.5 py-1.5 text-rose-600 dark:text-rose-400 hover:bg-rose-50 dark:hover:bg-rose-950/30"
              >
                拉黑该公司
              </button>
            )}
          </div>,
          document.body
        )}

      {/* 右侧滑出岗位详情核对抽屉（JD 高亮核对 + 10 维评分拆解 + 公司与异动档案 + ↑↓ 键切换） */}
      <BossJobDetailDrawer
        platform={platform}
        job={drawerJob}
        selectedTrackId={selectedTrackId}
        activeTab={drawerTab}
        onTabChange={setDrawerTab}
        currentIndex={drawerIndex}
        totalOnPage={items.length}
        onPrev={() => {
          if (drawerIndex > 0) handleOpenJobDetailById(items[drawerIndex - 1].id)
        }}
        onNext={() => {
          if (drawerIndex >= 0 && drawerIndex < items.length - 1) handleOpenJobDetailById(items[drawerIndex + 1].id)
        }}
        onClose={() => {
          detailRequestRef.current++
          setDrawerJobId(null)
          setExternalDrawerJob(null)
        }}
        prefHint={prefHint}
        deliveringId={deliveringId}
        updatingObsId={updatingObsId}
        blacklistingCompany={blacklistingCompany}
        onDeliver={handleDeliverSingle}
        onToggleIgnore={handleToggleIgnoreJob}
        onMarkClosed={handleMarkJobClosed}
        onBlacklistCompany={handleQuickBlacklistCompany}
        onQueueAiDeep={handleQueueAiDeep}
        aiTaskForTrack={(trackId) => drawerJob ? getActiveAiTask(drawerJob, trackId) : null}
        aiReportRefreshKey={aiReportRefreshKey}
        onReportNotice={setActionNotice}
        onTrackerChanged={handleTrackerChanged}
        onCompanyNotesChanged={onDataMutated}
        onSoeJobsImported={() => {
          void loadList(1, latestViewRef.current.size, latestViewRef.current.filters)
          onDataMutated?.()
        }}
      />

      {/* 手动打招呼发送前确认框（Boss 所见即所发，杜绝盲发） */}
      <BossGreetingConfirmModal
        job={greetingModalJob}
        trackId={greetingModalTrackId}
        initialGreeting={greetingModalDraft}
        sending={greetingModalJob != null && deliveringId === greetingModalJob.id}
        onClose={() => setGreetingModalJob(null)}
        onConfirm={(target, options) => executeDeliverSingle(target, options)}
      />

      {/* 非 Boss 平台单岗投递二次确认框 */}
      <PlatformSingleDeliverModal
        platform={platform}
        job={singleDeliverModalJob}
        submitting={singleDeliverModalJob != null && deliveringId === singleDeliverModalJob.id}
        errorText={singleDeliverError?.text}
        unconfirmed={singleDeliverError?.unconfirmed}
        onClose={() => {
          setSingleDeliverModalJob(null)
          setSingleDeliverError(null)
        }}
        onConfirm={(target) => void executePlatformSingleDeliver(target)}
      />

      {/* 商业 4 平台受控小批量确认投递弹窗（后端异步串行 · 每条 1-2s · 支持转入后台运行 · 自动熔断） */}
      {platformDesc.supportsSingleDeliver && (
        <BatchDeliverModal
          open={batchDeliverModal != null}
          mode={batchDeliverModal?.mode ?? "review"}
          platform={platform}
          jobs={batchDeliverModal?.jobs ?? []}
          selectedTrackId={selectedTrackId}
          configuredMaxCount={manualBatchDeliverLimit}
          activeSnapshot={batchRunSnapshot}
          statusDelayed={batchStatusDelayed}
          onStarted={(snap) => {
            prevBatchProgressRef.current = { runId: snap.runId, successCount: 0, state: "RUNNING" }
            setDismissedBatchRunId(null)
            setBatchRunSnapshot(snap)
          }}
          onStopRequested={handleStopBackgroundBatch}
          onClose={() => setBatchDeliverModal(null)}
        />
      )}
      {platform !== "wpin" && (
        <CommuteOriginQuickDialog
          open={showCommuteDialog}
          onClose={() => setShowCommuteDialog(false)}
          city={location.trim() || resolvedDistanceOrigin?.city || prefHint.homeCity || ""}
          preferredDistricts={prefHint.preferredDistricts}
          onOpenMap={
            onOpenCommuteMap
              ? () => {
                  onOpenCommuteMap()
                  requestAnimationFrame(() => {
                    document.getElementById(`commute-origin-${platform}`)?.focus()
                  })
                }
              : undefined
          }
          onSaved={(saved) => {
            setActionNotice({
              success: true,
              text: `已更新常驻出发点「${saved.label}」，全国内平台距离排序已同步生效`,
              privacyText: "已更新常驻出发点，全国内平台距离排序已同步生效",
            })
          }}
          onCleared={() => {
            setActionNotice({
              success: true,
              text: "已清除手动常驻点，列表已切换为意向区 / 城市中心估算排序",
            })
          }}
        />
      )}
    </div>
  )
})

export default AnalysisContent
