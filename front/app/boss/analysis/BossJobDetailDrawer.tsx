"use client"

import { useEffect, useMemo, useRef, useState } from "react"
import { createPortal } from "react-dom"
import Link from "next/link"
import { Button } from "@/components/ui/button"
import { InfoTip, Tooltip } from "@/components/ui/tooltip"
import { handleControlledJobLinkClick } from "@/lib/controlled-browser"
import {
  Activity,
  AlertTriangle,
  Archive,
  Building2,
  Check,
  ChevronDown,
  ChevronUp,
  Clock,
  Copy,
  ExternalLink,
  FileText,
  Layers,
  Loader2,
  MapPin,
  MessageSquarePlus,
  Scale,
  ShieldAlert,
  Sparkles,
  Star,
  User,
  X,
} from "lucide-react"
import AiDeepReportPanel, { type AnalysisTask } from "./AiDeepReportPanel"
import JobIntelPanel from "./JobIntelPanel"
import NegotiationCard from "./NegotiationCard"
import type { ApplicationTracker } from "./ApplicationTrackerBar"
import type { SavedCompanyNotes } from "./CompanyResearchSection"
import { getPlatformDescriptor, type PlatformId } from "@/lib/platforms"
import { API_BASE } from "@/lib/api"
import { getTrackColorStyle, type TrackScoreSummary } from "@/app/preferences/components/job-track-types"
import SoeNoticeScreeningPanel from "@/app/soe/components/SoeNoticeScreeningPanel"
import {
  formatCompanyTierLabel,
  formatDeadlineCountdown,
  formatRecruitmentTypeLabel,
} from "@/app/soe/components/soe-types"

export type JobChangeItem = {
  id?: number
  platform?: string
  sourceRowId?: number
  jobKey?: string
  companyName?: string
  jobName?: string
  fieldName?: string
  changeType: string
  changeLabel?: string
  oldValue?: string | null
  newValue?: string | null
  summary?: string
  detectedAt?: string
}

export type DimensionScore = {
  key: string
  label: string
  axis: string
  status: "SCORED" | "UNKNOWN"
  score?: number | null
  confidence?: string
  reason?: string
}

export type EvaluationSummary = {
  evalStage: string
  totalScore?: number | null
  subjectiveScore?: number | null
  objectiveScore?: number | null
  riskPenalty?: number | null
  grade?: string
  quadrantLabel?: string
  vetoTriggered?: boolean
  vetoReasons?: string[]
  coverageRatio?: number | null
  scoredCount?: number
  totalDimensionCount?: number
  overallConfidence?: string
  recommendReasons?: string[]
  dimensions?: Record<string, DimensionScore>
  stale?: boolean
  modelUsed?: string
  analyzedAt?: string
}

export type CrossPlatformJobRef = {
  platform: string
  platformLabel: string
  sourceRowId?: number
  jobName?: string
  salary?: string
  deliveryStatus?: string
  sameRole?: boolean
}

export type BossJob = {
  platform?: string
  id: number
  jobKey?: string
  companyName?: string
  jobName?: string
  salary?: string
  parsedSalaryMedianK?: number | null
  location?: string
  district?: string
  distanceKm?: number | null
  distanceNotApplicable?: boolean | null
  experience?: string
  degree?: string
  hrName?: string
  hrPosition?: string
  hrActiveStatus?: string
  hrStatusObservedAt?: string
  deliveryStatus?: string
  jobUrl?: string
  recruitmentStatus?: string
  companyAddress?: string
  industry?: string
  introduce?: string
  financingStage?: string
  companyScale?: string
  jobDescription?: string
  jobLabels?: string[]
  searchKeywords?: string[]
  sourceType?: string
  sourceExpectId?: string | null
  sourceExpectLabel?: string | null
  platformFavorite?: boolean
  createdAt?: string
  firstSeenAt?: string
  lastSeenAt?: string
  lastDetailFetchedAt?: string
  closedAt?: string
  seenCount?: number
  observationStatus?: string
  platformClosed?: boolean
  userIgnored?: boolean
  userArchived?: boolean
  baseline?: boolean
  observedDays?: number | null
  demotedByUnseen?: boolean
  companyActiveJobCount?: number
  responseHeat?: "HOT" | "WARM" | "NORMAL" | "COLD"
  responseHeatLabel?: string
  vacancyStage?: string
  vacancyStageLabel?: string
  hasRecentChanges?: boolean
  recentChanges?: JobChangeItem[]
  preScreen?: EvaluationSummary | null
  aiDeep?: EvaluationSummary | null
  tracker?: ApplicationTracker | null
  crossPlatformMatches?: CrossPlatformJobRef[]
  trackIds?: number[]
  bestTrackId?: number | null
  bestTrackName?: string | null
  bestTrackColor?: string | null
  trackScores?: TrackScoreSummary[]
  // 央国企招聘（soe）专属可选元数据
  deadlineAt?: string | null
  recruitmentType?: string | null
  majorRequirements?: string | null
  sourceSubPlatform?: string | null
  officialDomain?: string | null
  entryType?: string | null
  companyNature?: string | null
  companyTier?: string | null
  riskFlags?: string[]
}

export type UserPreferenceHint = {
  homeCity?: string | null
  coreSkills: string[]
  bonusSkills: string[]
  preferredDistricts: string[]
  expectedSalaryMinK?: number | null
  expectedSalaryMaxK?: number | null
  dimensionWeights: Record<string, number>
}

export type DrawerTab = "jd" | "score" | "company" | "ai" | "intel"

const RISK_HIGHLIGHT_TERMS = [
  "外包",
  "驻场",
  "劳务派遣",
  "派遣",
  "大小周",
  "单休",
  "无双休",
  "调休",
  "出差",
  "倒班",
  "轮班",
  "夜班",
  "高强度加班",
  "抗压能力强",
]

function escapeRegex(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")
}

function isAsciiWord(s: string): boolean {
  return /^[a-zA-Z0-9_+#.-]+$/.test(s)
}

function renderHighlightedJd(
  text: string,
  coreSkills: string[],
  bonusSkills: string[]
) {
  if (!text) return null
  type TermSpec = { term: string; lower: string; kind: "core" | "bonus" | "risk"; ascii: boolean }
  const seen = new Set<string>()
  const specs: TermSpec[] = []

  const addTerms = (list: string[], kind: "core" | "bonus" | "risk") => {
    for (const raw of list) {
      const t = (raw || "").trim()
      if (t.length < 2) continue
      const lower = t.toLowerCase()
      if (seen.has(lower)) continue
      seen.add(lower)
      specs.push({ term: t, lower, kind, ascii: isAsciiWord(t) })
    }
  }

  addTerms(coreSkills, "core")
  addTerms(bonusSkills, "bonus")
  addTerms(RISK_HIGHLIGHT_TERMS, "risk")

  if (specs.length === 0) {
    return <div className="whitespace-pre-wrap text-sm leading-7 text-foreground/90">{text}</div>
  }

  specs.sort((a, b) => b.term.length - a.term.length)
  const kindMap = new Map(specs.map((s) => [s.lower, s.kind]))
  const pattern = specs
    .map((s) => (s.ascii ? `(?<![a-zA-Z0-9_])${escapeRegex(s.term)}(?![a-zA-Z0-9_])` : escapeRegex(s.term)))
    .join("|")

  let regex: RegExp
  try {
    regex = new RegExp(`(${pattern})`, "gi")
  } catch {
    return <div className="whitespace-pre-wrap text-sm leading-7 text-foreground/90">{text}</div>
  }

  const parts = text.split(regex)
  return (
    <div className="whitespace-pre-wrap text-sm leading-7 text-foreground/90">
      {parts.map((part, i) => {
        if (!part) return null
        const kind = kindMap.get(part.toLowerCase())
        if (!kind) return <span key={i}>{part}</span>
        const cls =
          kind === "core"
            ? "rounded bg-emerald-500/20 px-1 py-0.5 font-semibold text-emerald-900 dark:text-emerald-200"
            : kind === "bonus"
            ? "rounded bg-cyan-500/20 px-1 py-0.5 font-medium text-cyan-900 dark:text-cyan-200"
            : "rounded bg-rose-500/20 px-1 py-0.5 font-semibold text-rose-900 dark:text-rose-200"
        return (
          <mark key={i} className={cls}>
            {part}
          </mark>
        )
      })}
    </div>
  )
}

function formatDateTime(s?: string) {
  if (!s) return "-"
  return s.replace("T", " ").slice(0, 16)
}

function gradeBadgeClass(grade?: string) {
  switch (grade) {
    case "S":
      return "bg-emerald-500 text-white"
    case "A":
      return "bg-blue-500 text-white"
    case "B":
      return "bg-cyan-500 text-white"
    case "C":
      return "bg-amber-500 text-white"
    case "D":
      return "bg-red-500 text-white"
    default:
      return "bg-slate-400 text-white"
  }
}

function changeTypeBadgeClass(changeType?: string) {
  switch (changeType) {
    case "SALARY_UP":
    case "REQ_RELAXED":
      return "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 border-emerald-500/30"
    case "SALARY_DOWN":
    case "CLOSED":
      return "bg-rose-500/15 text-rose-700 dark:text-rose-300 border-rose-500/30"
    case "REQ_TIGHTENED":
    case "HR_COOLED":
      return "bg-amber-500/15 text-amber-800 dark:text-amber-300 border-amber-500/30"
    case "REOPENED":
    case "HR_WARMED":
      return "bg-sky-500/15 text-sky-700 dark:text-sky-300 border-sky-500/30"
    case "JD_UPDATED":
      return "bg-violet-500/15 text-violet-700 dark:text-violet-300 border-violet-500/30"
    default:
      return "bg-slate-100 text-slate-700 dark:bg-white/10 dark:text-slate-300 border-slate-200 dark:border-white/15"
  }
}

function vacancyStageBadgeClass(stage?: string) {
  switch (stage) {
    case "FRESH_HOT":
      return "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300"
    case "FRESH":
      return "bg-teal-500/15 text-teal-700 dark:text-teal-300"
    case "BASELINE":
      return "bg-indigo-500/12 text-indigo-700 dark:text-indigo-300"
    case "LONG_ACTIVE":
      return "bg-amber-500/15 text-amber-800 dark:text-amber-300"
    case "ZOMBIE_RISK":
      return "bg-rose-500/15 text-rose-700 dark:text-rose-300"
    case "CLOSED":
      return "bg-slate-200 text-slate-600 dark:bg-white/10 dark:text-slate-300"
    default:
      return "bg-slate-100 text-slate-700 dark:bg-white/10 dark:text-slate-300"
  }
}

export default function BossJobDetailDrawer({
  platform = "boss",
  job,
  selectedTrackId = null,
  activeTab,
  onTabChange,
  currentIndex,
  totalOnPage,
  onPrev,
  onNext,
  onClose,
  prefHint,
  deliveringId,
  updatingObsId,
  blacklistingCompany,
  ignoreDisabledReason,
  onDeliver,
  originalJobUrl,
  onFetchOriginalJd,
  fetchingOriginalJd = false,
  originalJdError,
  onOpenOfferFollow,
  onToggleIgnore,
  onMarkClosed,
  onBlacklistCompany,
  onQueueAiDeep,
  aiTaskForTrack,
  aiReportRefreshKey = 0,
  onReportNotice,
  onTrackerChanged,
  onCompanyNotesChanged,
  onSoeJobsImported,
}: {
  platform?: PlatformId
  job: BossJob | null
  selectedTrackId?: number | null
  activeTab: DrawerTab
  onTabChange: (tab: DrawerTab) => void
  currentIndex: number
  totalOnPage: number
  onPrev: () => void
  onNext: () => void
  onClose: () => void
  prefHint: UserPreferenceHint
  deliveringId: number | null
  updatingObsId: number | null
  blacklistingCompany: string | null
  ignoreDisabledReason?: string
  onDeliver?: (job: BossJob, customGreeting?: string, explicitTrackId?: number | null) => void
  originalJobUrl?: string
  onFetchOriginalJd?: () => void
  fetchingOriginalJd?: boolean
  originalJdError?: string | null
  onOpenOfferFollow?: () => void
  onToggleIgnore: (job: BossJob) => void
  onMarkClosed?: (job: BossJob) => void
  onBlacklistCompany: (companyName?: string) => void
  onQueueAiDeep: (jobs: BossJob[], forceRefreshCompany?: boolean, explicitTrackId?: number | null) => void
  aiTaskForTrack?: (trackId: number | null) => AnalysisTask | null
  aiReportRefreshKey?: number
  onReportNotice?: (notice: { success: boolean; text: string }) => void
  onTrackerChanged?: (jobId: number, next: ApplicationTracker | null) => void
  onCompanyNotesChanged?: (jobId: number, notes: SavedCompanyNotes) => void
  onSoeJobsImported?: () => void
}) {
  const platformDesc = getPlatformDescriptor(platform)
  const [copiedField, setCopiedField] = useState<string | null>(null)
  const initialTrackId = selectedTrackId ?? job?.bestTrackId ?? job?.trackScores?.[0]?.trackId ?? null
  const [viewTrackId, setViewTrackId] = useState(initialTrackId)
  const [trackOverrideJob, setTrackOverrideJob] = useState<BossJob | null>(null)
  const [loadingTrackView, setLoadingTrackView] = useState(false)
  const [intelRefreshTick, setIntelRefreshTick] = useState(0)
  const trackViewSeqRef = useRef(0)

  useEffect(() => {
    trackViewSeqRef.current += 1
    setViewTrackId(initialTrackId)
    setTrackOverrideJob(null)
    setLoadingTrackView(false)
  }, [platform, job?.id, initialTrackId])

  const handleSwitchDrawerTrack = async (nextTrackId: number) => {
    if (!job || nextTrackId === viewTrackId) return
    const reqSeq = ++trackViewSeqRef.current
    const targetJobId = job.id
    setLoadingTrackView(true)
    try {
      const res = await fetch(
        `${API_BASE}/api/scoring/${platform}/recommendations/${targetJobId}?trackId=${nextTrackId}`,
        { cache: "no-store" }
      )
      const data = await res.json().catch(() => ({}))
      if (reqSeq !== trackViewSeqRef.current) return
      if (res.ok && data.success && data.item) {
        setTrackOverrideJob(data.item as BossJob)
        setViewTrackId(nextTrackId)
      }
    } catch {
      // 静默回退到基础快照
    } finally {
      if (reqSeq === trackViewSeqRef.current) {
        setLoadingTrackView(false)
      }
    }
  }

  useEffect(() => {
    if (!job) return
    const handleKeyDown = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null
      const inInput =
        target &&
        (target.tagName === "INPUT" || target.tagName === "TEXTAREA" || target.tagName === "SELECT" || target.isContentEditable)
      if (e.key === "Escape") {
        e.preventDefault()
        onClose()
      } else if (!inInput && e.key === "ArrowUp") {
        e.preventDefault()
        onPrev()
      } else if (!inInput && e.key === "ArrowDown") {
        e.preventDefault()
        onNext()
      }
    }
    window.addEventListener("keydown", handleKeyDown)
    return () => window.removeEventListener("keydown", handleKeyDown)
  }, [job, onClose, onPrev, onNext])

  const jdRendered = useMemo(() => {
    if (!job?.jobDescription) return null
    return renderHighlightedJd(job.jobDescription, prefHint.coreSkills, prefHint.bonusSkills)
  }, [job?.jobDescription, prefHint.coreSkills, prefHint.bonusSkills])

  const copyText = async (label: string, content?: string) => {
    if (!content) return
    try {
      await navigator.clipboard.writeText(content)
      setCopiedField(label)
      setTimeout(() => setCopiedField(null), 1600)
    } catch {
      const ta = document.createElement("textarea")
      ta.value = content
      document.body.appendChild(ta)
      ta.select()
      document.execCommand("copy")
      document.body.removeChild(ta)
      setCopiedField(label)
      setTimeout(() => setCopiedField(null), 1600)
    }
  }

  if (!job || typeof document === "undefined") return null

  const activeJob = trackOverrideJob && trackOverrideJob.id === job.id ? trackOverrideJob : job
  const effectiveTrackId = viewTrackId ?? activeJob.bestTrackId ?? selectedTrackId
  const aiTask = aiTaskForTrack?.(effectiveTrackId) ?? null
  const pre = activeJob.preScreen
  const grade = pre?.grade || "-"
  const isIgnored = Boolean(activeJob.userIgnored) || activeJob.observationStatus === "IGNORED"
  const isClosed = Boolean(activeJob.platformClosed) || activeJob.observationStatus === "CLOSED_CONFIRMED"
  const isDelivered = activeJob.deliveryStatus === "已投递"
  const dimensionList = pre?.dimensions ? Object.values(pre.dimensions) : []
  const trackScores = job.trackScores && job.trackScores.length > 0 ? job.trackScores : (activeJob.trackScores ?? [])

  return createPortal(
    <div
      className="fixed inset-0 z-[9990] flex justify-end bg-black/35 backdrop-blur-[1px]"
      role="dialog"
      aria-modal="true"
      aria-label="岗位详情核对抽屉"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose()
      }}
    >
      <div className="relative flex h-full w-full max-w-[650px] flex-col bg-white dark:bg-neutral-900 shadow-2xl border-l border-slate-200 dark:border-white/15 animate-in slide-in-from-right duration-200">
        {/* 顶部导航条：上一条 / 下一条 + 关闭 */}
        <div className="flex items-center justify-between gap-2 border-b border-slate-200/80 dark:border-white/10 px-5 py-3 bg-slate-50/80 dark:bg-white/5">
          <div className="flex items-center gap-2 text-xs text-muted-foreground">
            <div className="inline-flex items-center rounded-lg border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection overflow-hidden">
              <Tooltip content="上一条（键盘 ↑）">
                <button
                  type="button"
                  disabled={currentIndex <= 0}
                  onClick={onPrev}
                  className="inline-flex items-center gap-0.5 px-2 py-1 hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-35"
                >
                  <ChevronUp className="h-3.5 w-3.5" /> 上一条
                </button>
              </Tooltip>
              <span className="w-px h-4 bg-slate-200 dark:bg-white/15" />
              <Tooltip content="下一条（键盘 ↓）">
                <button
                  type="button"
                  disabled={currentIndex < 0 || currentIndex >= totalOnPage - 1}
                  onClick={onNext}
                  className="inline-flex items-center gap-0.5 px-2 py-1 hover:bg-slate-100 dark:hover:bg-white/10 disabled:opacity-35"
                >
                  下一条 <ChevronDown className="h-3.5 w-3.5" />
                </button>
              </Tooltip>
            </div>
            {currentIndex >= 0 && (
              <Tooltip content="支持键盘 ↑ / ↓ 切换岗位，Esc 关闭抽屉">
                <span className="tabular-nums cursor-help">
                  {currentIndex + 1} / {totalOnPage}
                </span>
              </Tooltip>
            )}
          </div>
          <Tooltip content="关闭抽屉（Esc）">
            <button
              type="button"
              onClick={onClose}
              aria-label="关闭抽屉"
              className="inline-flex h-7 w-7 items-center justify-center rounded-lg text-muted-foreground hover:bg-slate-200/70 dark:hover:bg-white/10 hover:text-foreground"
            >
              <X className="h-4 w-4" />
            </button>
          </Tooltip>
        </div>

        {/* 岗位摘要头部 */}
        <div className="px-5 pt-4 pb-3 border-b border-slate-200/80 dark:border-white/10 space-y-2.5">
          {trackScores.length > 1 && (
            <div className="flex flex-wrap items-center gap-1.5 pb-1.5 border-b border-slate-100 dark:border-white/10 text-[11px]">
              <span className="text-muted-foreground font-medium shrink-0">多岗评分视角：</span>
              {trackScores.map((ts) => {
                const active = viewTrackId === ts.trackId
                const color = getTrackColorStyle(ts.colorTag)
                return (
                  <button
                    key={ts.trackId}
                    type="button"
                    disabled={loadingTrackView}
                    onClick={() => void handleSwitchDrawerTrack(ts.trackId)}
                    className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[11px] font-medium transition-colors ${
                      active
                        ? color.activePill
                        : "border-slate-200 dark:border-white/15 bg-white dark:bg-white/5 text-foreground/80 hover:border-teal-400"
                    }`}
                  >
                    <span className={`h-1.5 w-1.5 rounded-full ${active ? "bg-white" : color.dot}`} />
                    <span>{ts.trackName}</span>
                    {ts.preGrade && (
                      <span className="tabular-nums opacity-90">
                        {ts.preGrade} {ts.preScore != null ? ts.preScore.toFixed(0) : ""}
                      </span>
                    )}
                  </button>
                )
              })}
              {loadingTrackView && <Loader2 className="h-3 w-3 animate-spin text-teal-600" />}
            </div>
          )}
          <div className="flex items-start justify-between gap-3">
            <div className="min-w-0 flex-1">
              <div className="flex flex-wrap items-center gap-1.5">
                <span className={`inline-flex h-6 min-w-6 items-center justify-center rounded-md px-1.5 text-xs font-bold shrink-0 ${gradeBadgeClass(grade)}`}>
                  {grade} {pre?.totalScore != null ? pre.totalScore.toFixed(1) : ""}
                </span>
                <h2 className="text-lg font-bold text-foreground leading-snug break-words mr-0.5">
                  {job.jobName || "未命名岗位"}
                </h2>
                {job.vacancyStageLabel && (
                  <Tooltip
                    content={
                      pre?.dimensions?.job_freshness?.score != null
                        ? `岗位新鲜度与活跃度 ${pre.dimensions.job_freshness.score.toFixed(0)} 分${
                            pre.dimensions.job_freshness.reason ? ` · ${pre.dimensions.job_freshness.reason}` : ""
                          }`
                        : job.vacancyStageLabel
                    }
                  >
                    <span
                      className={`inline-flex items-center rounded-full px-2 py-0.5 text-[11px] font-medium shrink-0 ${vacancyStageBadgeClass(job.vacancyStage)}`}
                    >
                      {job.vacancyStageLabel}
                    </span>
                  </Tooltip>
                )}
                <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/10 text-emerald-700 dark:text-emerald-300 px-2 py-0.5 text-[11px] shrink-0">
                  <Clock className="h-3 w-3" />
                  {isClosed
                    ? "平台已关闭"
                    : isIgnored
                    ? "已忽略"
                    : job.observationStatus === "UNSEEN_RECENTLY"
                    ? "近期未见"
                    : job.observedDays != null
                    ? `在招 ${job.observedDays} 天`
                    : "首次采集"}
                </span>
                {job.hasRecentChanges && (job.recentChanges?.length ?? 0) > 0 && (
                  <button
                    type="button"
                    onClick={() => onTabChange("company")}
                    className="inline-flex items-center gap-1 rounded-full bg-violet-500/12 text-violet-700 dark:text-violet-300 px-2 py-0.5 text-[11px] font-medium hover:bg-violet-500/20 transition-colors shrink-0"
                  >
                    <Activity className="h-3 w-3" />
                    异动 {job.recentChanges!.length}
                  </button>
                )}
                {job.sourceType === "PLATFORM_EXPECT_FEED" && (
                  <Tooltip content={job.sourceExpectLabel ? `来自平台自选期望推荐流：${job.sourceExpectLabel}` : "来自平台自选期望推荐流"}>
                    <span className="inline-flex items-center rounded-full bg-[#00BEBD]/14 text-[#008483] dark:text-[#2dd4bf] px-2 py-0.5 text-[11px] font-medium shrink-0">
                      平台推荐
                    </span>
                  </Tooltip>
                )}
                {(job.platformFavorite ?? (job.sourceType === "PLATFORM_FAVORITE")) && (
                  <Tooltip content="该岗位位于你的平台「收藏 / 感兴趣」列表中">
                    <span className="inline-flex items-center gap-0.5 rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2 py-0.5 text-[11px] font-medium shrink-0">
                      <Star className="h-3 w-3 fill-current" />
                      已收藏
                    </span>
                  </Tooltip>
                )}
              </div>
              <div className="mt-1.5 flex flex-wrap items-center gap-x-2.5 gap-y-1 text-xs text-muted-foreground">
                <span className="font-semibold text-foreground">{job.companyName || "-"}</span>
                {job.industry && <span>· {job.industry}</span>}
                {job.financingStage && <span>· {job.financingStage}</span>}
                {job.companyScale && <span>· {job.companyScale}</span>}
                {(job.searchKeywords?.length ?? 0) > 0 && (
                  <span className="inline-flex flex-wrap items-center gap-1 ml-0.5">
                    {job.searchKeywords!.map((kw) => (
                      <Tooltip key={kw} content="采集该岗位时命中的搜索关键词">
                        <span className="rounded-md bg-[#00BEBD]/12 text-[#008483] dark:text-[#2dd4bf] px-1.5 py-0.2 text-[10.5px] font-medium">
                          # {kw}
                        </span>
                      </Tooltip>
                    ))}
                  </span>
                )}
              </div>
            </div>
            <div className="text-right shrink-0">
              <div className="text-lg font-bold text-orange-600 dark:text-orange-400 tabular-nums">
                {job.salary || "面议"}
              </div>
              <div className="text-[11px] text-muted-foreground mt-0.5">
                {job.deliveryStatus || "未投递"}
              </div>
            </div>
          </div>

          {/* 关键元信息徽章行（商业平台展示地点/经验/学历/HR；央国企展示官网域名/招考类型/专业/截止倒计时） */}
          <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
            <span className="inline-flex items-center gap-1 rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-foreground/85">
              <MapPin className="h-3 w-3 text-blue-500" />
              {job.district && job.district !== job.location ? `${job.location || ""} · ${job.district}` : job.location || "-"}
            </span>
            {job.experience && (
              <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-foreground/85">
                {job.experience}
              </span>
            )}
            {job.degree && (
              <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-foreground/85">
                {job.degree}
              </span>
            )}
            {platform === "soe" ? (
              <>
                {job.entryType === "NOTICE" && (
                  <span className="rounded-full bg-indigo-500/15 text-indigo-700 dark:text-indigo-300 px-2.5 py-0.5 font-medium">
                    官方公告
                  </span>
                )}
                {formatRecruitmentTypeLabel(job.recruitmentType) && (
                  <span className="rounded-full bg-teal-500/15 text-teal-800 dark:text-teal-200 px-2.5 py-0.5 font-medium">
                    {formatRecruitmentTypeLabel(job.recruitmentType)}
                  </span>
                )}
                {(formatCompanyTierLabel(job.companyTier) || job.companyNature) && (
                  <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-foreground/85">
                    {formatCompanyTierLabel(job.companyTier) || job.companyNature}
                  </span>
                )}
                {job.officialDomain && (
                  <Tooltip content="防钓鱼官方核验域名，网申前请核对浏览器地址栏">
                    <span className="rounded-full bg-emerald-500/12 text-emerald-800 dark:text-emerald-200 px-2.5 py-0.5 font-mono text-[10.5px]">
                      官网: {job.officialDomain}
                    </span>
                  </Tooltip>
                )}
                {(() => {
                  const ddl = formatDeadlineCountdown(job.deadlineAt)
                  if (!ddl) return null
                  return (
                    <span
                      className={`rounded-full px-2.5 py-0.5 font-medium ${
                        ddl.expired
                          ? "bg-slate-200 text-slate-600 dark:bg-white/10 dark:text-slate-300"
                          : ddl.urgent
                          ? "bg-rose-500/15 text-rose-700 dark:text-rose-300"
                          : "bg-amber-500/12 text-amber-800 dark:text-amber-200"
                      }`}
                    >
                      {ddl.label}（{ddl.dateStr}）
                    </span>
                  )
                })()}
                {job.majorRequirements && (
                  <span className="rounded-full bg-blue-500/10 text-blue-800 dark:text-blue-200 px-2.5 py-0.5">
                    专业：{job.majorRequirements}
                  </span>
                )}
              </>
            ) : (
              <Tooltip
                content={
                  job.hrActiveStatus
                    ? `上次观测状态：${job.hrActiveStatus}${
                        job.hrStatusObservedAt ? `（${formatDateTime(job.hrStatusObservedAt)}）` : ""
                      }`
                    : undefined
                }
              >
                <span className="inline-flex items-center gap-1 rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-foreground/85">
                  <User className="h-3 w-3 text-teal-500" />
                  {job.hrName || "HR"}
                  {job.hrPosition ? ` · ${job.hrPosition}` : ""}
                  {job.hrActiveStatus ? ` · ${job.hrActiveStatus}` : ""}
                </span>
              </Tooltip>
            )}
          </div>

          {/* 央国企 0-Key 用工风险警示（劳务派遣 / 第三方签约 / 外包 / 收费字样） */}
          {platform === "soe" && job.riskFlags && job.riskFlags.length > 0 && (
            <div className="rounded-lg border border-rose-500/40 bg-rose-500/10 px-3 py-2 text-xs text-rose-700 dark:text-rose-300 flex items-start gap-2">
              <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
              <div>
                <span className="font-semibold">0-Key 用工风险提示：</span>
                检测到「{job.riskFlags.join(" / ")}」字样，请仔细核对劳动合同签署主体与用工性质后再决定是否报名。
              </div>
            </div>
          )}

          {/* 红线告警（如有） */}
          {pre?.vetoTriggered && (
            <div className="rounded-lg border border-red-500/35 bg-red-500/10 px-3 py-2 text-xs text-red-700 dark:text-red-300 flex items-start gap-2">
              <ShieldAlert className="h-4 w-4 shrink-0 mt-0.5" />
              <div>
                <span className="font-semibold">触发硬性红线（自动降为 D）：</span>
                {(pre.vetoReasons || []).join("；") || "命中黑名单或红线过滤规则"}
              </div>
            </div>
          )}

          {/* Phase 5-C：跨平台同公司 / 同岗位关联提示（防重复投递 + 薪资对照） */}
          {job.crossPlatformMatches && job.crossPlatformMatches.length > 0 && (() => {
            const hasDeliveredSameRole = job.crossPlatformMatches.some(
              (m) => m.sameRole && m.deliveryStatus === "已投递"
            )
            return (
              <div
                className={`rounded-lg border px-3 py-2 text-xs space-y-1.5 ${
                  hasDeliveredSameRole
                    ? "border-amber-500/45 bg-amber-500/12 text-amber-900 dark:text-amber-200"
                    : "border-indigo-500/25 bg-indigo-500/[0.06] text-foreground"
                }`}
              >
                <div className="flex items-center gap-1.5 font-semibold">
                  <Layers className={`h-3.5 w-3.5 shrink-0 ${hasDeliveredSameRole ? "text-amber-600 dark:text-amber-400" : "text-indigo-500"}`} />
                  <span>
                    {hasDeliveredSameRole
                      ? "防重投提醒：你在其他平台已投递该公司相似岗位"
                      : "跨平台发现同公司关联岗位（公司背调缓存自动共享）"}
                  </span>
                </div>
                <div className="flex flex-wrap gap-1.5">
                  {job.crossPlatformMatches.map((m, idx) => {
                    const peerDesc = getPlatformDescriptor(m.platform)
                    const peerDelivered = m.deliveryStatus === "已投递"
                    const href = m.sourceRowId
                      ? `${peerDesc.routePath}?tab=jobs&jobId=${m.sourceRowId}`
                      : `${peerDesc.routePath}?tab=jobs`
                    return (
                      <Link
                        key={`${m.platform}-${m.sourceRowId ?? idx}`}
                        href={href}
                        onClick={onClose}
                        className={`inline-flex items-center gap-1.5 rounded-md border px-2 py-0.5 text-[11px] transition-colors hover:opacity-90 ${
                          m.sameRole && peerDelivered
                            ? "border-amber-500/50 bg-amber-500/20 text-amber-950 dark:text-amber-100 font-semibold"
                            : m.sameRole
                            ? "border-indigo-500/35 bg-white dark:bg-white/10 text-indigo-700 dark:text-indigo-200 font-medium"
                            : "border-slate-200/80 dark:border-white/15 bg-white/80 dark:bg-white/5 text-muted-foreground"
                        }`}
                      >
                        <span className="font-semibold">{m.platformLabel}</span>
                        <span>{m.sameRole ? "同岗" : "同社"}</span>
                        {m.jobName && <span className="max-w-[140px] truncate">· {m.jobName}</span>}
                        {m.salary && <span className="tabular-nums opacity-85">{m.salary}</span>}
                        {peerDelivered && (
                          <span className="rounded bg-emerald-500/20 px-1 py-0.2 text-[10px] font-semibold text-emerald-800 dark:text-emerald-200">
                            已投
                          </span>
                        )}
                      </Link>
                    )
                  })}
                </div>
              </div>
            )
          })()}

          {/* 5 个内部视图标签（含 Phase 3 AI 深度报告与 M3 一手情报/谈薪） */}
          <div className="flex flex-wrap items-center gap-1 pt-1">
            {([
              { key: "jd", label: "招聘 JD", icon: FileText },
              { key: "score", label: `初筛分 (${pre?.scoredCount ?? 0}/${pre?.totalDimensionCount ?? 10})`, icon: Star },
              { key: "company", label: job.hasRecentChanges ? "公司与异动" : "公司与观测", icon: Building2 },
              {
                key: "ai",
                label:
                  job.aiDeep?.totalScore != null
                    ? `AI 深度 (${job.aiDeep.totalScore.toFixed(0)})`
                    : "AI 深度报告",
                icon: Sparkles,
              },
              { key: "intel", label: "情报与谈薪", icon: MessageSquarePlus },
            ] as const).map((t) => {
              const Icon = t.icon
              const active = activeTab === t.key
              const aiBusy =
                t.key === "ai" &&
                Boolean(aiTask && (aiTask.status === "QUEUED" || aiTask.status === "COLLECTING" || aiTask.status === "ANALYZING"))
              return (
                <button
                  key={t.key}
                  type="button"
                  onClick={() => onTabChange(t.key)}
                  className={`inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1.5 text-xs font-medium transition-colors ${
                    active
                      ? t.key === "ai"
                        ? "bg-violet-600 text-white shadow-sm"
                        : "bg-blue-600 text-white shadow-sm"
                      : t.key === "ai" && job.aiDeep?.totalScore != null
                      ? "bg-violet-500/10 text-violet-700 dark:text-violet-300 hover:bg-violet-500/20"
                      : "text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground"
                  }`}
                >
                  {aiBusy ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Icon className="h-3.5 w-3.5" />}
                  {t.label}
                  {t.key === "ai" && job.aiDeep?.stale && (
                    <Tooltip content="偏好、简历或背调已更新，建议重评">
                      <span className="h-1.5 w-1.5 rounded-full bg-amber-400" />
                    </Tooltip>
                  )}
                </button>
              )
            })}
          </div>
        </div>

        {/* 主滚动内容区 */}
        <div className="flex-1 overflow-y-auto px-5 py-4 space-y-4">
          {activeTab === "jd" && (
            <>
              {/* 命中理由快速摘要 */}
              {pre?.recommendReasons && pre.recommendReasons.length > 0 && (
                <div className="flex flex-wrap gap-1.5">
                  {pre.recommendReasons.map((r, i) => (
                    <span
                      key={i}
                      className={`rounded-full px-2.5 py-0.5 text-[11px] font-medium ${
                        r.includes("风险") || r.includes("偏低") || r.includes("外包")
                          ? "bg-amber-500/15 text-amber-800 dark:text-amber-300"
                          : "bg-blue-500/10 text-blue-700 dark:text-blue-300"
                      }`}
                    >
                      {r}
                    </span>
                  ))}
                </div>
              )}

              {/* Boss 岗位标签 */}
              {job.jobLabels && job.jobLabels.length > 0 && (
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-[11px] text-muted-foreground">岗位标签：</span>
                  {job.jobLabels.map((lbl, i) => (
                    <span
                      key={i}
                      className="rounded border border-slate-200 dark:border-white/15 bg-slate-50 dark:bg-white/5 px-2 py-0.5 text-[11px] text-foreground/80"
                    >
                      {lbl}
                    </span>
                  ))}
                </div>
              )}

              {/* 央国企公告拆岗 / 附件岗位表按简历一键筛岗 */}
              {platform === "soe" && (
                <SoeNoticeScreeningPanel
                  key={`soe-screen:${job.id}:${effectiveTrackId ?? "default"}`}
                  jobId={job.id}
                  trackId={effectiveTrackId}
                  isNotice={job.entryType === "NOTICE"}
                  noticeTitle={job.jobName}
                  noticeUrl={job.jobUrl}
                  officialDomain={job.officialDomain ?? undefined}
                  onImported={onSoeJobsImported}
                />
              )}

              {/* JD 正文（顶部内置极简操作头，高亮图例收纳至 InfoTip） */}
              <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-white dark:bg-blacksection p-4 space-y-2.5">
                <div className="flex items-center justify-between gap-2 pb-2 border-b border-slate-100 dark:border-white/10 text-[11px] text-muted-foreground">
                  <span className="inline-flex items-center gap-1.5 font-medium text-foreground/85">
                    <span>职位描述原文</span>
                    <InfoTip
                      label="JD 关键词高亮图例"
                      content={
                        <div className="space-y-1">
                          <div className="flex items-center gap-1.5">
                            <span className="h-2.5 w-2.5 rounded-sm bg-emerald-400 inline-block" /> 绿底：命中核心技能
                          </div>
                          <div className="flex items-center gap-1.5">
                            <span className="h-2.5 w-2.5 rounded-sm bg-cyan-400 inline-block" /> 青底：命中加分技能
                          </div>
                          <div className="flex items-center gap-1.5">
                            <span className="h-2.5 w-2.5 rounded-sm bg-rose-400 inline-block" /> 红底：外包/单休/倒班等常见风险词
                          </div>
                        </div>
                      }
                    />
                  </span>
                  <button
                    type="button"
                    onClick={() => copyText("jd", job.jobDescription)}
                    disabled={!job.jobDescription}
                    className="inline-flex items-center gap-1 font-medium text-blue-600 dark:text-blue-400 hover:underline disabled:opacity-40"
                  >
                    {copiedField === "jd" ? <Check className="h-3.5 w-3.5" /> : <Copy className="h-3.5 w-3.5" />}
                    {copiedField === "jd" ? "已复制" : "复制 JD"}
                  </button>
                </div>
                {jdRendered ? (
                  jdRendered
                ) : (
                  <div className="flex flex-col items-center gap-2 py-8 text-xs text-muted-foreground">
                    <p>该岗位暂无抓取到完整 JD 正文</p>
                    {onFetchOriginalJd && (
                      <Button type="button" size="sm" onClick={onFetchOriginalJd} disabled={fetchingOriginalJd}>
                        {fetchingOriginalJd && <Loader2 aria-hidden="true" className="mr-1 h-3.5 w-3.5 animate-spin" />}
                        {fetchingOriginalJd ? "正在拉取原岗 JD..." : "拉取原岗 JD"}
                      </Button>
                    )}
                    {originalJdError && <p role="status" className="text-rose-700 dark:text-rose-300">{originalJdError}</p>}
                  </div>
                )}
              </div>
            </>
          )}

          {activeTab === "score" && (
            <>
              <div className="grid grid-cols-2 sm:grid-cols-4 gap-2.5 text-center">
                <div className="rounded-xl border border-slate-200 dark:border-white/10 p-3 bg-slate-50/70 dark:bg-white/5">
                  <div className="text-[11px] text-muted-foreground">规则总分</div>
                  <div className="text-xl font-bold text-blue-600 dark:text-blue-400 tabular-nums mt-0.5">
                    {pre?.totalScore != null ? pre.totalScore.toFixed(1) : "-"}
                  </div>
                </div>
                <div className="rounded-xl border border-slate-200 dark:border-white/10 p-3 bg-slate-50/70 dark:bg-white/5">
                  <div className="text-[11px] text-muted-foreground">主观匹配</div>
                  <div className="text-xl font-bold tabular-nums mt-0.5">
                    {pre?.subjectiveScore != null ? pre.subjectiveScore.toFixed(1) : "-"}
                  </div>
                </div>
                <div className="rounded-xl border border-slate-200 dark:border-white/10 p-3 bg-slate-50/70 dark:bg-white/5">
                  <div className="text-[11px] text-muted-foreground">客观质量</div>
                  <div className="text-xl font-bold tabular-nums mt-0.5">
                    {pre?.objectiveScore != null ? pre.objectiveScore.toFixed(1) : "-"}
                  </div>
                </div>
                <div className="rounded-xl border border-slate-200 dark:border-white/10 p-3 bg-slate-50/70 dark:bg-white/5">
                  <div className="text-[11px] text-muted-foreground">风险扣分</div>
                  <div className="text-xl font-bold text-rose-500 tabular-nums mt-0.5">
                    {pre?.riskPenalty ? `-${pre.riskPenalty.toFixed(1)}` : "0"}
                  </div>
                </div>
              </div>

              <div className="space-y-2.5">
                {dimensionList.length === 0 ? (
                  <div className="py-8 text-center text-xs text-muted-foreground">暂无评分明细</div>
                ) : (() => {
                  const scoredDims = dimensionList.filter((d) => d.status === "SCORED" && d.score != null)
                  const unscoredDims = dimensionList.filter((d) => !(d.status === "SCORED" && d.score != null))
                  return (
                    <>
                      {scoredDims.map((d) => {
                        const weight = prefHint.dimensionWeights[d.key]
                        const scoreVal = d.score!
                        const barColor =
                          scoreVal >= 80
                            ? "bg-emerald-500"
                            : scoreVal >= 60
                            ? "bg-blue-500"
                            : "bg-amber-500"
                        return (
                          <div
                            key={d.key}
                            className="rounded-xl border border-slate-200/85 dark:border-white/10 p-3 space-y-1.5"
                          >
                            <div className="flex items-center justify-between gap-2 text-xs">
                              <div className="flex items-center gap-1.5 min-w-0">
                                <span className="font-semibold text-foreground">{d.label}</span>
                                <span className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 text-[10px] text-muted-foreground">
                                  {d.axis === "SUBJECTIVE" ? "主观" : "客观"}
                                </span>
                                {weight != null && (
                                  <span className="rounded bg-amber-500/15 text-amber-700 dark:text-amber-300 px-1.5 py-0.5 text-[10px] font-medium tabular-nums">
                                    权重 {weight}★
                                  </span>
                                )}
                              </div>
                              <span
                                className={`font-bold tabular-nums shrink-0 ${
                                  scoreVal >= 80
                                    ? "text-emerald-600 dark:text-emerald-400"
                                    : scoreVal < 55
                                    ? "text-amber-600 dark:text-amber-400"
                                    : "text-foreground"
                                }`}
                              >
                                {scoreVal.toFixed(0)} 分
                              </span>
                            </div>
                            <div className="h-1.5 w-full rounded-full bg-slate-100 dark:bg-white/10 overflow-hidden">
                              <div className={`h-full rounded-full ${barColor}`} style={{ width: `${Math.min(100, Math.max(4, scoreVal))}%` }} />
                            </div>
                            <div className="text-[11.5px] text-muted-foreground leading-5">
                              {d.reason || "-"}
                            </div>
                          </div>
                        )
                      })}

                      {unscoredDims.length > 0 && (
                        <div className="rounded-xl border border-dashed border-slate-200/90 dark:border-white/12 bg-slate-50/70 dark:bg-white/[0.03] p-3 space-y-2">
                          <div className="flex items-center gap-1.5 text-[11px] font-semibold text-muted-foreground">
                            <span>待 AI 深度查证（{unscoredDims.length} 维）</span>
                            <InfoTip content="以下维度在纯规则预筛阶段缺乏足够客观证据，送入 AI 深度分析后将结合 JD 与背调自动补全。" />
                          </div>
                          <div className="flex flex-wrap gap-1.5">
                            {unscoredDims.map((d) => {
                              const weight = prefHint.dimensionWeights[d.key]
                              return (
                                <Tooltip
                                  key={d.key}
                                  content={
                                    <div className="space-y-0.5">
                                      <div className="font-semibold text-white">
                                        {d.label}（{d.axis === "SUBJECTIVE" ? "主观" : "客观"}
                                        {weight != null ? ` · 权重 ${weight}★` : ""}）
                                      </div>
                                      <div className="text-slate-300 text-[11px]">
                                        {d.reason || "当前预筛阶段无足够客观证据，送入 AI 深度分析后将自动补全"}
                                      </div>
                                    </div>
                                  }
                                >
                                  <span className="inline-flex items-center gap-1 rounded-full border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-2.5 py-0.5 text-[11px] text-muted-foreground cursor-help">
                                    <span>{d.label}</span>
                                    {weight != null && <span className="text-[10px] opacity-75">{weight}★</span>}
                                  </span>
                                </Tooltip>
                              )
                            })}
                          </div>
                        </div>
                      )}
                    </>
                  )
                })()}
              </div>
            </>
          )}

          {activeTab === "company" && (
            <div className="space-y-4">
              {/* 观测时效档案 */}
              <div className="rounded-xl border border-slate-200/85 dark:border-white/10 p-4 space-y-2.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="text-xs font-semibold text-foreground flex items-center gap-1.5">
                    <Clock className="h-3.5 w-3.5 text-blue-500" /> 岗位观测与时效档案
                    {job.vacancyStageLabel && (
                      <span className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium ${vacancyStageBadgeClass(job.vacancyStage)}`}>
                        {job.vacancyStageLabel}
                      </span>
                    )}
                  </div>
                  {(!isClosed || job.userArchived) && onMarkClosed && (
                    <Tooltip content="标记该岗位已完成招聘或停招并归档，后续自动复扫不再点击详情页">
                      <button
                        type="button"
                        disabled={updatingObsId != null}
                        onClick={() => onMarkClosed(job)}
                        className="inline-flex items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-2 py-1 text-[11px] font-medium text-muted-foreground hover:text-rose-600 hover:border-rose-400/50 transition-colors disabled:opacity-45"
                      >
                        <Archive className="h-3 w-3" />
                        {updatingObsId === job.id ? "更新中..." : job.userArchived ? "取消手动归档" : "标记已停招"}
                      </button>
                    </Tooltip>
                  )}
                </div>
                <div className="grid grid-cols-2 gap-2.5 text-xs">
                  <div className="rounded-lg bg-slate-50 dark:bg-white/5 p-2.5">
                    <div className="text-[11px] text-muted-foreground">首次发现时间 / 来源</div>
                    <div className="font-medium tabular-nums mt-0.5 flex flex-wrap items-center gap-1.5">
                      <span>{formatDateTime(job.firstSeenAt || job.createdAt)}</span>
                      <span
                        className={`rounded px-1.5 py-0.5 text-[10px] font-medium ${
                          job.baseline
                            ? "bg-indigo-500/12 text-indigo-700 dark:text-indigo-300"
                            : "bg-emerald-500/12 text-emerald-700 dark:text-emerald-300"
                        }`}
                      >
                        {job.baseline ? "建库基线" : "增量新发现"}
                      </span>
                    </div>
                  </div>
                  <div className="rounded-lg bg-slate-50 dark:bg-white/5 p-2.5">
                    <div className="text-[11px] text-muted-foreground">最近扫描确认</div>
                    <div className="font-medium tabular-nums mt-0.5">{formatDateTime(job.lastSeenAt)}</div>
                  </div>
                  <div className="rounded-lg bg-slate-50 dark:bg-white/5 p-2.5">
                    <div className="text-[11px] text-muted-foreground">持续观测天数 / 次数</div>
                    <div className="font-medium tabular-nums mt-0.5">
                      {job.observedDays != null ? `${job.observedDays} 天` : "待多次扫描"} · 扫到 {job.seenCount ?? 1} 次
                    </div>
                  </div>
                  <div className="rounded-lg bg-slate-50 dark:bg-white/5 p-2.5">
                    <div className="text-[11px] text-muted-foreground">同社在招 / 响应热度</div>
                    <div className="font-medium mt-0.5">
                      同社 {job.companyActiveJobCount ?? 1} 岗 · {job.responseHeatLabel || "常规"}
                    </div>
                  </div>
                  {job.lastDetailFetchedAt && (
                    <div className="rounded-lg bg-slate-50 dark:bg-white/5 p-2.5">
                      <div className="text-[11px] text-muted-foreground">上次详情抓取（24h 冷却）</div>
                      <div className="font-medium tabular-nums mt-0.5">{formatDateTime(job.lastDetailFetchedAt)}</div>
                    </div>
                  )}
                  {isClosed && job.closedAt && (
                    <div className="rounded-lg bg-rose-500/8 border border-rose-500/20 p-2.5">
                      <div className="text-[11px] text-rose-700 dark:text-rose-300">确认停招归档时间</div>
                      <div className="font-medium tabular-nums text-rose-700 dark:text-rose-300 mt-0.5">{formatDateTime(job.closedAt)}</div>
                    </div>
                  )}
                </div>
              </div>

              {/* 复扫变更与生命周期时间轴 */}
              <div className="rounded-xl border border-slate-200/85 dark:border-white/10 p-4 space-y-2.5">
                <div className="flex items-center justify-between gap-2">
                  <span className="text-xs font-semibold text-foreground flex items-center gap-1.5">
                    <Activity className="h-3.5 w-3.5 text-violet-500" />
                    <span>复扫变更与生命周期时间轴</span>
                    <InfoTip content="后续复扫若监测到薪资涨跌、经验/学历门槛调整、JD 改写、HR 活跃度变化或停招/重开，将自动按时间记录在此。" />
                  </span>
                  <span className="text-[11px] text-muted-foreground tabular-nums">
                    {job.recentChanges && job.recentChanges.length > 0 ? `共 ${job.recentChanges.length} 条记录` : "暂无条件变动"}
                  </span>
                </div>
                {job.recentChanges && job.recentChanges.length > 0 && (
                  <div className="space-y-2">
                    {job.recentChanges.map((ch, idx) => (
                      <div
                        key={ch.id ?? `${ch.changeType}-${ch.detectedAt}-${idx}`}
                        className="rounded-lg border border-slate-200/75 dark:border-white/10 bg-slate-50/70 dark:bg-white/5 px-3 py-2 text-xs space-y-1"
                      >
                        <div className="flex flex-wrap items-center justify-between gap-2">
                          <span className={`inline-flex items-center rounded-full border px-2 py-0.5 text-[10.5px] font-semibold ${changeTypeBadgeClass(ch.changeType)}`}>
                            {ch.changeLabel || ch.changeType}
                          </span>
                          <span className="text-[11px] text-muted-foreground tabular-nums">
                            {formatDateTime(ch.detectedAt)}
                          </span>
                        </div>
                        <div className="text-foreground/90 leading-5">
                          {ch.summary || `${ch.oldValue || "-"} → ${ch.newValue || "-"}`}
                        </div>
                      </div>
                    ))}
                  </div>
                )}
              </div>

              {/* 公司基本信息 */}
              <div className="rounded-xl border border-slate-200/85 dark:border-white/10 p-4 space-y-2.5 text-xs">
                <div className="flex items-center justify-between">
                  <span className="font-semibold text-foreground flex items-center gap-1.5">
                    <Building2 className="h-3.5 w-3.5 text-indigo-500" /> 公司详情与办公地址
                  </span>
                  {job.introduce && (
                    <button
                      type="button"
                      onClick={() => copyText("company", job.introduce)}
                      className="inline-flex items-center gap-1 text-[11px] text-blue-600 dark:text-blue-400 hover:underline"
                    >
                      {copiedField === "company" ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                      {copiedField === "company" ? "已复制" : "复制简介"}
                    </button>
                  )}
                </div>
                <div className="text-muted-foreground">
                  <strong className="text-foreground">办公地址：</strong>
                  {job.companyAddress || job.location || "未提供"}
                </div>
                <div className="text-muted-foreground">
                  <strong className="text-foreground">招聘状态：</strong>
                  {job.recruitmentStatus || "正常在招"}
                </div>
                <div className="pt-2 border-t border-slate-100 dark:border-white/10 whitespace-pre-wrap leading-6 text-foreground/85">
                  {job.introduce || "暂无公司介绍"}
                </div>
              </div>
            </div>
          )}

          {activeTab === "ai" && (
            <AiDeepReportPanel
              key={`${platform}:${job.id}:${viewTrackId ?? "default"}`}
              platform={platform}
              job={activeJob}
              trackId={effectiveTrackId}
              prefHint={prefHint}
              activeTask={aiTask}
              refreshKey={aiReportRefreshKey}
              deliveringId={deliveringId}
              onStartAnalysis={(target, forceRefresh) => onQueueAiDeep([target], forceRefresh, effectiveTrackId)}
              onDeliverWithGreeting={onDeliver ? (target, greeting) => onDeliver(target, greeting, effectiveTrackId) : undefined}
              onReportNotice={onReportNotice}
              onTrackerChanged={onTrackerChanged}
              onCompanyNotesChanged={onCompanyNotesChanged}
            />
          )}

          {activeTab === "intel" && (
            <div className="space-y-5">
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] px-3.5 py-2 text-xs">
                <span className="text-muted-foreground">可在此记录一手沟通/面试情报、重评对比，或前往工作台横向对比多个 Offer</span>
                <Link
                  href={`/offers?platform=${encodeURIComponent(platform)}&jobId=${job.id}`}
                  onClick={(e) => {
                    if (onOpenOfferFollow) {
                      e.preventDefault()
                      onOpenOfferFollow()
                    } else {
                      onClose()
                    }
                  }}
                  className="inline-flex items-center gap-1 font-medium text-primary hover:underline shrink-0"
                >
                  <Scale className="h-3.5 w-3.5" />
                  {onOpenOfferFollow ? "查看跟进 →" : "去「面试与 Offer」对比 →"}
                </Link>
              </div>
              <JobIntelPanel
                key={`intel:${platform}:${job.id}:${effectiveTrackId ?? "default"}`}
                platform={platform}
                jobId={job.id}
                trackId={effectiveTrackId}
                refreshKey={aiReportRefreshKey + intelRefreshTick}
                onIntelChanged={() => setIntelRefreshTick((tick) => tick + 1)}
                onReevalQueued={(msg) => {
                  onReportNotice?.({ success: true, text: msg })
                  onTabChange("ai")
                }}
              />
              <div className="border-t border-slate-200/80 dark:border-white/10 pt-4">
                <div className="text-xs font-semibold text-foreground mb-3">谈薪议价与有效时薪测算</div>
                <NegotiationCard
                  key={`neg:${platform}:${job.id}:${effectiveTrackId ?? "default"}`}
                  platform={platform}
                  jobId={job.id}
                  trackId={effectiveTrackId}
                  refreshKey={aiReportRefreshKey + intelRefreshTick}
                  onFactsSaved={() => setIntelRefreshTick((tick) => tick + 1)}
                />
              </div>
            </div>
          )}
        </div>

        {/* 底部吸顶操作栏 */}
        <div className="flex flex-wrap items-center justify-between gap-2 border-t border-slate-200/85 dark:border-white/10 bg-slate-50/90 dark:bg-neutral-900 px-5 py-3">
          <div className="flex items-center gap-2">
            {platform === "soe" ? (
              <>
                {job.jobUrl && (
                  <Button asChild size="sm" className="h-8 px-3.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground">
                    <a
                      href={job.jobUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      onClick={(e) => handleControlledJobLinkClick(e, job.jobUrl, "soe")}
                    >
                      前往官网网申 <ExternalLink aria-hidden="true" className="ml-1 h-3.5 w-3.5" />
                    </a>
                  </Button>
                )}
                {onDeliver && (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    disabled={loadingTrackView || deliveringId != null || isDelivered || isClosed}
                    onClick={() => onDeliver(activeJob, undefined, effectiveTrackId)}
                    className={`h-8 px-3 text-xs ${
                      isDelivered ? "text-emerald-700 dark:text-emerald-300 border-emerald-500/40" : ""
                    }`}
                  >
                    {deliveringId === job.id ? "标记中..." : isDelivered ? "✓ 已网申" : "标记已网申"}
                  </Button>
                )}
              </>
            ) : onDeliver ? (
              <Button
                type="button"
                size="sm"
                disabled={loadingTrackView || deliveringId != null || isDelivered || isClosed}
                onClick={() => onDeliver(activeJob, undefined, effectiveTrackId)}
                className={`h-8 px-3.5 text-xs ${
                  isDelivered
                    ? "bg-slate-200 dark:bg-white/15 text-muted-foreground"
                    : "bg-primary hover:bg-primary/90 text-primary-foreground"
                }`}
              >
                {deliveringId === job.id
                  ? `${platformDesc.deliverActionLabel}中...`
                  : isDelivered
                  ? `✓ ${platformDesc.deliveryMode === "CHAT_GREETING" ? "已打招呼" : platformDesc.deliverDoneLabel}`
                  : platformDesc.supportsSingleDeliver
                  ? `一键${platformDesc.deliverActionLabel}`
                  : platformDesc.externalLinkFallbackLabel}
              </Button>
            ) : originalJobUrl ? (
              <Button asChild size="sm" className="h-8 px-3 text-xs">
                <a
                  href={originalJobUrl}
                  target="_blank"
                  rel="noopener noreferrer"
                  onClick={(e) => handleControlledJobLinkClick(e, originalJobUrl, platform)}
                  title={`在择栖已登录的受控浏览器中打开${platformDesc.shortLabel}原页`}
                >
                  去原平台查看 <ExternalLink aria-hidden="true" className="ml-1 h-3.5 w-3.5" />
                </a>
              </Button>
            ) : null}

            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={loadingTrackView}
              onClick={() => {
                if (activeJob.aiDeep?.totalScore != null || (aiTask && (aiTask.status === "QUEUED" || aiTask.status === "COLLECTING" || aiTask.status === "ANALYZING"))) {
                  onTabChange("ai")
                } else {
                  onTabChange("ai")
                  onQueueAiDeep([activeJob], false, effectiveTrackId)
                }
              }}
              className="h-8 px-3 text-xs border-primary/35 text-primary hover:bg-primary/10"
            >
              <Sparkles className="mr-1 h-3.5 w-3.5" />
              {activeJob.aiDeep?.totalScore != null ? "查看 AI 报告" : "AI 深度分析"}
            </Button>

            <Link
              href={`/resumes?tab=tailor&platform=${encodeURIComponent(platform)}&jobId=${job.id}`}
              className="inline-flex h-8 items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-2.5 text-xs font-medium text-foreground/85 hover:border-primary/40 hover:text-primary transition-colors"
              title="在简历中心基于你的简历原版生成该岗位的 AI 简历优化方案"
            >
              <FileText className="h-3.5 w-3.5" />
              AI 简历优化
            </Link>
          </div>

          <div className="flex items-center gap-1.5">
            {onDeliver && job.jobUrl && (
              <a
                href={job.jobUrl}
                target="_blank"
                rel="noopener noreferrer"
                onClick={(e) => handleControlledJobLinkClick(e, job.jobUrl, platform)}
                title={`在择栖已登录的受控浏览器中打开${platformDesc.shortLabel}原页`}
                className="inline-flex h-8 items-center gap-1 rounded-md border border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection px-2.5 text-xs text-foreground/80 hover:text-blue-600 hover:border-blue-400 transition-colors"
              >
                {platformDesc.shortLabel} 原页 <ExternalLink className="h-3 w-3" />
              </a>
            )}
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={updatingObsId != null || isClosed || (!isIgnored && Boolean(ignoreDisabledReason))}
              onClick={() => onToggleIgnore(job)}
              title={!isIgnored ? ignoreDisabledReason : undefined}
              className="h-8 px-2.5 text-xs disabled:pointer-events-auto"
            >
              {isClosed ? "已关闭" : updatingObsId === job.id ? "..." : isIgnored ? "恢复" : "忽略"}
            </Button>
            <Button
              type="button"
              size="sm"
              variant="outline"
              disabled={!job.companyName || blacklistingCompany != null}
              onClick={() => onBlacklistCompany(job.companyName)}
              className="h-8 px-2.5 text-xs border-rose-500/35 text-rose-600 dark:text-rose-400 hover:bg-rose-500/10"
            >
              <AlertTriangle className="mr-1 h-3 w-3" />
              拉黑公司
            </Button>
          </div>
        </div>
      </div>
    </div>,
    document.body
  )
}
