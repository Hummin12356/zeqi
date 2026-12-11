"use client"

import { memo, useEffect, useMemo, useRef, useState, type CSSProperties } from "react"
import Link from "next/link"
import Chart, { type ChartConfiguration, type Plugin } from "chart.js/auto"
import { Card, CardContent, CardDescription, CardHeader, CardTitle } from "@/components/ui/card"
import { Button } from "@/components/ui/button"
import { InfoTip, Tooltip } from "@/components/ui/tooltip"
import { usePrivacy } from "@/app/components/PrivacyProvider"
import { API_BASE } from "@/lib/api"
import {
  isChartMotionReduced,
  syncChartMotionAttribute,
} from "@/lib/motion"
import { getPlatformDescriptor, normalizePlatformId, type PlatformId } from "@/lib/platforms"
import type { BossFilterState } from "./AnalysisContent"
import BossJobMapCard, { type GeoMapData } from "./BossJobMapCard"
import {
  AlertCircle,
  AlertTriangle,
  ArrowRight,
  BarChart3,
  BookOpen,
  Building2,
  ChevronDown,
  Layers,
  Loader2,
  MapPin,
  RefreshCw,
  Sparkles,
  Wand2,
  X,
} from "lucide-react"

export type SampleConfidence = {
  level: "NONE" | "INSUFFICIENT" | "LOW" | "MODERATE" | "HIGH" | string
  label: string
  lowSampleWarning: boolean
  recommendedMinSamples: number
  effectiveSampleCount: number
  message: string
}

export type PlatformBreakdownItem = {
  platform: string
  platformLabel: string
  rawJobCount: number
  uniqueJobCount: number
  activeJobCount: number
  salaryValidCount: number
  salaryP25K?: number | null
  salaryMedianK?: number | null
  salaryP75K?: number | null
  salaryAvgK?: number | null
  sharePct: number
}

export type InsightTrackOption = {
  id: number
  name: string
  colorTag?: string | null
  matchedJobCount?: number
}

export type MarketInsightsMetaSnapshot = {
  uniqueJobCount: number
  crossPlatformMergedCount: number
  platformBreakdown: PlatformBreakdownItem[]
  aiSummaryAvailable: boolean
  aiSummaryLoading: boolean
  aiSummaryOpen: boolean
  loading: boolean
  keywordSearchSampleCount?: number
  expectFeedSampleCount?: number
  favoriteSampleCount?: number
  personalizedRatioPct?: number
}

type SalaryHistogramBucket = {
  label: string
  minK?: number | null
  maxK?: number | null
  jobCount: number
  sharePct: number
  inExpectedRange: boolean
}

type AiMarketSummaryDto = {
  success: boolean
  message?: string
  marketTemperature?: string
  implicitRequirements?: string[]
  skillGapAdvice?: string[]
  salaryNegotiationTips?: string[]
  sampleBasedDisclaimer?: string
  modelUsed?: string | null
  generatedAt?: string | null
  sampleCount?: number
  salaryValidCount?: number
  jdAnalyzedCount?: number
  confidenceLevel?: string
  aiConfigured?: boolean
}

type SampleMeta = {
  sourceLabel: string
  dedupKeyRule: string
  windowDays: number
  includeInactive: boolean
  includeFiltered?: boolean
  excludedFilteredCount?: number
  windowStart: string
  windowEnd: string
  rawMatchedRows: number
  uniqueJobCount: number
  activeJobCount: number
  salaryValidCount: number
  jdValidCount: number
  observedValidCount: number
  crossPlatform?: boolean
  includedPlatforms?: string[]
  crossPlatformMergedCount?: number
  confidence?: SampleConfidence | null
  sourceFilter?: string
  keywordSearchSampleCount?: number
  expectFeedSampleCount?: number
  favoriteSampleCount?: number
  personalizedRatioPct?: number
}

type OverviewKpi = {
  uniqueJobs: number
  activeJobs: number
  deliveredJobs: number
  pendingJobs: number
  filteredJobs: number
  failedJobs: number
  salaryP25K?: number | null
  salaryMedianK?: number | null
  salaryP75K?: number | null
  salaryAvgK?: number | null
  salaryValidCount: number
  expectedSalaryMinK?: number | null
  expectedSalaryMaxK?: number | null
  activeHrJobCount: number
  activeHrRatioPct?: number | null
  staleHrJobCount?: number
  highGradeJobCount: number
  highGradeRatioPct?: number | null
  longStandingCount: number
  longStandingRatioPct?: number | null
  observedValidCount: number
}

type SeniorityBucket = {
  tierCode: string
  tierLabel: string
  jobCount: number
  sharePct: number
  salaryValidCount: number
  p25K?: number | null
  medianK?: number | null
  p75K?: number | null
  avgK?: number | null
  minK?: number | null
  maxK?: number | null
}

type ExperienceBucket = {
  experienceLabel: string
  jobCount: number
  sharePct: number
  salaryValidCount: number
  p25K?: number | null
  medianK?: number | null
  p75K?: number | null
  avgK?: number | null
  minK?: number | null
  maxK?: number | null
}

type SkillFrequencyItem = {
  skill: string
  category?: string
  categoryLabel?: string
  jobCount: number
  coveragePct: number
  salaryValidCount: number
  avgSalaryMedianK?: number | null
  userSkillStatus: "CORE" | "BONUS" | "GAP"
}

type DistrictStatItem = {
  district: string
  jobCount: number
  salaryValidCount: number
  avgSalaryMedianK?: number | null
  medianSalaryK?: number | null
  preferred: boolean
}

type CompanyScaleStatItem = {
  scale: string
  jobCount: number
  salaryValidCount: number
  avgSalaryMedianK?: number | null
}

type IndustryFinancingRow = {
  industry: string
  totalCount: number
  stageCounts: Record<string, number>
}

type NameCount = {
  name: string
  count: number
}

type ActiveCompanyItem = {
  companyName: string
  industry: string
  financingStage: string
  companyScale: string
  activeJobCount: number
  salaryValidCount: number
  avgSalaryMedianK?: number | null
  activeHrRatioPct: number
}

type MarketInsightResponse = {
  meta: SampleMeta
  kpi: OverviewKpi
  seniorityStats: SeniorityBucket[]
  experienceStats?: ExperienceBucket[]
  topSkills: SkillFrequencyItem[]
  topGapSkills: string[]
  districtStats: DistrictStatItem[]
  companyScaleStats: CompanyScaleStatItem[]
  financingStageOrder: string[]
  industryFinancingMatrix: IndustryFinancingRow[]
  dailyDiscoveryTrend: NameCount[]
  observationDurationBuckets: NameCount[]
  topActiveCompanies: ActiveCompanyItem[]
  gradeBreakdown: NameCount[]
  deliveryStatusBreakdown: NameCount[]
  degreeBreakdown: NameCount[]
  salaryBuckets: NameCount[]
  salaryHistogram?: SalaryHistogramBucket[]
  platformBreakdown?: PlatformBreakdownItem[]
  skillCategoryBreakdown?: NameCount[]
  companyScaleBreakdown: NameCount[]
  geoMap?: GeoMapData | null
  vacancyLifecycle?: {
    stageBreakdown: NameCount[]
    closedJobCount: number
    avgClosedVacancyDays?: number | null
    recentChangeCount: number
    changeTypeCounts: NameCount[]
    recentChanges: Array<{
      id?: number
      platform?: string
      sourceRowId?: number | null
      jobKey?: string
      companyName?: string
      jobName?: string
      fieldName?: string
      changeType?: string
      changeLabel?: string
      oldValue?: string
      newValue?: string
      summary?: string
      detectedAt?: string
    }>
  } | null
  sourceKeywordCounts?: NameCount[]
  aiSummaryAvailable?: boolean
}

const SENIORITY_COLORS: Record<string, string> = {
  JUNIOR: "#38bdf8",
  MID: "#3b82f6",
  SENIOR: "#6366f1",
  STAFF_EXPERT: "#8b5cf6",
  MANAGEMENT: "#f59e0b",
  UNSPECIFIED: "#94a3b8",
}

const GRADE_COLORS: Record<string, string> = {
  S: "#10b981",
  A: "#3b82f6",
  B: "#06b6d4",
  C: "#f59e0b",
  D: "#ef4444",
  未评分: "#94a3b8",
}

const FINANCING_COLORS = ["#10b981", "#3b82f6", "#6366f1", "#f59e0b", "#94a3b8"]

const BASIC_PALETTE = [
  "#3b82f6",
  "#10b981",
  "#f59e0b",
  "#ef4444",
  "#6366f1",
  "#06b6d4",
  "#a855f7",
  "#ec4899",
  "#64748b",
]

interface LocalChartPluginData {
  expectedMinK?: number | null
  expectedMaxK?: number | null
  horizontalTips?: string[]
}

function createDynamicOverlayPlugin(dataRef: { current?: LocalChartPluginData }): Plugin {
  return {
    id: "marketInsightsDynamicOverlay",
    afterDatasetsDraw(chart) {
      const overlay = dataRef.current
      if (!overlay) return
      const ctx = chart.ctx

      // 1. 用户期望薪资区间参考虚线（仅竖向薪资柱图）
      if (overlay.expectedMinK != null || overlay.expectedMaxK != null) {
        const yScale = chart.scales?.y
        const chartArea = chart.chartArea
        if (yScale && chartArea) {
          const minK = overlay.expectedMinK
          const maxK = overlay.expectedMaxK
          const lines: Array<{ val: number; label: string; color: string }> = []
          if (minK != null && minK > 0) {
            lines.push({ val: minK, label: `期望下限 ${minK}K`, color: "#f59e0b" })
          }
          if (maxK != null && maxK > 0 && maxK !== minK) {
            lines.push({ val: maxK, label: `期望上限 ${maxK}K`, color: "#10b981" })
          }
          if (lines.length > 0) {
            ctx.save()
            const yMax = typeof yScale.max === "number" ? yScale.max : Infinity
            const overflowLines = lines.filter((l) => l.val > yMax)
            const visibleLines = lines.filter((l) => l.val <= yMax)

            if (minK != null && maxK != null && maxK > minK && minK <= yMax) {
              const yTop = Math.max(chartArea.top, Math.min(chartArea.bottom, yScale.getPixelForValue(Math.min(maxK, yMax))))
              const yBot = Math.max(chartArea.top, Math.min(chartArea.bottom, yScale.getPixelForValue(minK)))
              if (yBot > yTop) {
                ctx.fillStyle = "rgba(16, 185, 129, 0.07)"
                ctx.fillRect(chartArea.left, yTop, chartArea.right - chartArea.left, yBot - yTop)
              }
            }
            for (const line of visibleLines) {
              const yPos = yScale.getPixelForValue(line.val)
              if (yPos < chartArea.top - 4 || yPos > chartArea.bottom + 4) continue
              ctx.beginPath()
              ctx.setLineDash([5, 4])
              ctx.lineWidth = 1.5
              ctx.strokeStyle = line.color
              ctx.moveTo(chartArea.left, yPos)
              ctx.lineTo(chartArea.right, yPos)
              ctx.stroke()

              ctx.setLineDash([])
              ctx.font = "600 10px system-ui, -apple-system, sans-serif"
              const textWidth = ctx.measureText(line.label).width
              const padX = 5
              const boxW = textWidth + padX * 2
              const boxH = 16
              const boxX = chartArea.right - boxW - 4
              const boxY = Math.max(chartArea.top + 2, yPos - boxH - 2)
              ctx.fillStyle = line.color
              ctx.beginPath()
              ctx.roundRect(boxX, boxY, boxW, boxH, 4)
              ctx.fill()
              ctx.fillStyle = "#ffffff"
              ctx.textAlign = "left"
              ctx.textBaseline = "middle"
              ctx.fillText(line.label, boxX + padX, boxY + boxH / 2 + 0.5)
            }
            if (overflowLines.length > 0) {
              const label =
                minK != null && maxK != null && minK > yMax
                  ? `↑ 期望 ${minK}–${maxK}K（高于纵轴）`
                  : `↑ ${overflowLines[overflowLines.length - 1].label}（高于纵轴）`
              ctx.setLineDash([])
              ctx.font = "600 10px system-ui, -apple-system, sans-serif"
              const textWidth = ctx.measureText(label).width
              const padX = 6
              const boxW = textWidth + padX * 2
              const boxH = 17
              const boxX = chartArea.right - boxW - 4
              const boxY = chartArea.top + 3
              ctx.fillStyle = "rgba(245, 158, 11, 0.92)"
              ctx.beginPath()
              ctx.roundRect(boxX, boxY, boxW, boxH, 4)
              ctx.fill()
              ctx.fillStyle = "#ffffff"
              ctx.textAlign = "left"
              ctx.textBaseline = "middle"
              ctx.fillText(label, boxX + padX, boxY + boxH / 2 + 0.5)
            }
            ctx.restore()
          }
        }
      }

      // 2. 横向条形图右侧数值/均薪标签
      if (overlay.horizontalTips && overlay.horizontalTips.length > 0) {
        const meta = chart.getDatasetMeta(0)
        if (meta && meta.data) {
          ctx.save()
          ctx.font = "500 10.5px system-ui, -apple-system, sans-serif"
          ctx.fillStyle = "#64748b"
          ctx.textAlign = "left"
          ctx.textBaseline = "middle"
          meta.data.forEach((bar, i) => {
            const tip = overlay.horizontalTips?.[i]
            if (!tip) return
            const textW = ctx.measureText(tip).width
            const leftBound = (chart.chartArea?.left ?? 0) + 4
            const xPos = Math.min(bar.x + 6, Math.max(leftBound, chart.width - textW - 4))
            ctx.fillText(tip, xPos, bar.y)
          })
          ctx.restore()
        }
      }
    },
  }
}

function AnimatedNumber({
  value,
  decimals = 0,
  suffix = "",
  fallback = "-",
}: {
  value: number | null | undefined
  decimals?: number
  suffix?: string
  fallback?: string
}) {
  const [display, setDisplay] = useState<number | null>(value ?? null)
  const prevRef = useRef<number | null>(value ?? null)

  useEffect(() => {
    if (value == null || !Number.isFinite(value)) {
      prevRef.current = null
      setDisplay(null)
      return
    }
    const from = prevRef.current
    prevRef.current = value
    if (from == null || from === value || isChartMotionReduced()) {
      setDisplay(value)
      return
    }
    let rafId = 0
    const duration = 380
    const start = performance.now()
    const tick = (now: number) => {
      const t = Math.min(1, (now - start) / duration)
      const eased = 1 - Math.pow(1 - t, 3)
      setDisplay(from + (value - from) * eased)
      if (t < 1) {
        rafId = requestAnimationFrame(tick)
      } else {
        setDisplay(value)
      }
    }
    rafId = requestAnimationFrame(tick)
    return () => cancelAnimationFrame(rafId)
  }, [value])

  if (display == null) return <>{fallback}</>
  const formatted =
    decimals > 0
      ? Number(display.toFixed(decimals)).toString()
      : String(Math.round(display))
  return (
    <>
      {formatted}
      {suffix}
    </>
  )
}

function cloneDataset(ds: ChartConfiguration["data"]["datasets"][number]) {
  return {
    ...ds,
    data: Array.isArray(ds.data) ? [...ds.data] : ds.data,
  }
}

const LocalChart = memo(function LocalChart({
  config,
  pluginData,
  heightClass = "h-64",
}: {
  config: ChartConfiguration
  pluginData?: LocalChartPluginData
  heightClass?: string
}) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null)
  const chartRef = useRef<Chart | null>(null)
  const chartSigRef = useRef<string>("")
  const pluginDataRef = useRef<LocalChartPluginData | undefined>(undefined)

  useEffect(() => {
    const canvas = canvasRef.current
    if (!canvas) return
    pluginDataRef.current = pluginData
    const nextAxis = (config.options as { indexAxis?: string } | undefined)?.indexAxis ?? "x"
    const nextSig = `${config.type}:${nextAxis}`
    const reducedMotion = isChartMotionReduced()
    const isHorizontal = nextAxis === "y"
    const animationOption = reducedMotion
      ? (false as const)
      : {
          duration: 480,
          easing: "easeOutCubic" as const,
          delay: (ctx: { type?: string; dataIndex?: number; datasetIndex?: number }) => {
            if (ctx.type !== "data") return 0
            if (isHorizontal) {
              return Math.min((ctx.dataIndex ?? 0) * 14, 160)
            }
            return Math.min((ctx.dataIndex ?? 0) * 20 + (ctx.datasetIndex ?? 0) * 22, 130)
          },
        }
    const mergedOptions = {
      ...config.options,
      animation: animationOption,
      transitions: {
        ...(config.options?.transitions ?? {}),
        default: {
          animation: animationOption,
        },
      },
    }

    // Chart.js 4 原地更新：保留 datasets 引用并将 options 写入 chart.config.options，让柱子/横条/坐标轴平滑变形插值
    if (chartRef.current && chartSigRef.current === nextSig) {
      const chart = chartRef.current
      chart.data.labels = config.data.labels ? [...config.data.labels] : []
      const nextDatasets = config.data.datasets ?? []
      const currDatasets = chart.data.datasets
      const overlap = Math.min(currDatasets.length, nextDatasets.length)
      for (let i = 0; i < overlap; i++) {
        Object.assign(currDatasets[i], cloneDataset(nextDatasets[i]))
      }
      if (nextDatasets.length > currDatasets.length) {
        for (let i = currDatasets.length; i < nextDatasets.length; i++) {
          currDatasets.push(cloneDataset(nextDatasets[i]))
        }
      } else if (nextDatasets.length < currDatasets.length) {
        currDatasets.splice(nextDatasets.length)
      }

      chart.config.options = mergedOptions as ChartConfiguration["options"]
      chart.update(reducedMotion ? "none" : undefined)
      return
    }

    if (chartRef.current) {
      chartRef.current.destroy()
      chartRef.current = null
    }
    chartSigRef.current = nextSig
    chartRef.current = new Chart(canvas, {
      ...config,
      data: {
        ...config.data,
        labels: config.data.labels ? [...config.data.labels] : [],
        datasets: (config.data.datasets ?? []).map(cloneDataset),
      },
      options: mergedOptions as ChartConfiguration["options"],
      plugins: [createDynamicOverlayPlugin(pluginDataRef)],
    })
  }, [config, pluginData])

  useEffect(() => {
    return () => {
      if (chartRef.current) {
        chartRef.current.destroy()
        chartRef.current = null
      }
      chartSigRef.current = ""
    }
  }, [])

  return (
    <div className={`relative w-full min-w-0 max-w-full overflow-hidden ${heightClass}`}>
      <canvas ref={canvasRef} className="max-w-full" />
    </div>
  )
})

function EmptyChartBox({ text, className = "min-h-64 flex-1" }: { text: string; className?: string }) {
  return (
    <div
      className={`w-full flex items-center justify-center rounded-xl border border-dashed border-slate-200 dark:border-white/10 text-xs text-muted-foreground px-4 text-center ${className}`}
    >
      {text}
    </div>
  )
}

function SegmentedSwitch<T extends string>({
  value,
  onChange,
  options,
}: {
  value: T
  onChange: (v: T) => void
  options: Array<{ value: T; label: string; title?: string }>
}) {
  return (
    <div className="inline-flex flex-wrap items-center max-w-full rounded-lg border border-slate-200 dark:border-white/15 bg-slate-50/90 dark:bg-white/5 p-0.5 shrink-0">
      {options.map((opt) => (
        <button
          key={opt.value}
          type="button"
          title={opt.title}
          onClick={() => onChange(opt.value)}
          className={`whitespace-nowrap rounded-md px-2 py-0.5 text-[11px] font-medium transition-colors ${
            value === opt.value
              ? "bg-blue-600 text-white shadow-sm"
              : "text-muted-foreground hover:text-foreground"
          }`}
        >
          {opt.label}
        </button>
      ))}
    </div>
  )
}

const SMALL_SAMPLE_MIN = 3

type QuartileChartItem = {
  label: string
  salaryValidCount: number
  p25K?: number | null
  medianK?: number | null
  p75K?: number | null
  minK?: number | null
  maxK?: number | null
}

function buildSalaryQuartileChart(
  items: QuartileChartItem[],
  expectedMinK?: number | null,
  expectedMaxK?: number | null
): { config: ChartConfiguration; hasSmallSample: boolean } | null {
  const valid = items.filter((b) => b.salaryValidCount > 0)
  if (valid.length === 0) return null
  const isSmall = (b: QuartileChartItem) => b.salaryValidCount < SMALL_SAMPLE_MIN
  const hasSmallSample = valid.some(isSmall)
  const dataPeak = Math.max(
    ...valid.map((b) =>
      isSmall(b) ? b.medianK ?? 0 : Math.max(b.p75K ?? 0, b.medianK ?? 0, b.p25K ?? 0)
    )
  )
  // 防压扁保护：若期望薪资远高于当前市场实际挂牌分位，不强行拉爆 Y 轴压扁数据柱（超出部分以顶角标签提示）
  const refStretchCap = dataPeak > 0 ? Math.max(dataPeak * 1.8, dataPeak + 10) : Infinity
  const boundedExpectedMax = expectedMaxK != null && expectedMaxK <= refStretchCap ? expectedMaxK : 0
  const boundedExpectedMin = expectedMinK != null && expectedMinK <= refStretchCap ? expectedMinK : 0
  const maxDataVal = Math.max(dataPeak, boundedExpectedMax, boundedExpectedMin)
  const suggestedMax = Math.ceil((maxDataVal * 1.15) / 5) * 5

  const config: ChartConfiguration = {
    type: "bar",
    data: {
      labels: valid.map((b) =>
        isSmall(b) ? `${b.label} (${b.salaryValidCount}·小样本)` : `${b.label} (${b.salaryValidCount})`
      ),
      datasets: [
        {
          label: "P25 下四分位",
          data: valid.map((b) => (isSmall(b) ? null : b.p25K ?? 0)),
          backgroundColor: "#93c5fd",
          borderRadius: 4,
        },
        {
          label: "P50 中位数",
          data: valid.map((b) => b.medianK ?? 0),
          backgroundColor: (ctx: { dataIndex?: number }) => {
            const b = ctx.dataIndex != null ? valid[ctx.dataIndex] : undefined
            return b && isSmall(b) ? "rgba(100, 116, 139, 0.55)" : "#2563eb"
          },
          borderRadius: 4,
        },
        {
          label: "P75 上四分位",
          data: valid.map((b) => (isSmall(b) ? null : b.p75K ?? 0)),
          backgroundColor: "#10b981",
          borderRadius: 4,
        },
      ],
    },
    options: {
      responsive: true,
      maintainAspectRatio: false,
      plugins: {
        legend: { position: "top", labels: { boxWidth: 10, font: { size: 11 } } },
        tooltip: {
          callbacks: {
            label: (ctx) => {
              const b = valid[ctx.dataIndex]
              if (!b) return ""
              if (isSmall(b)) {
                const rangePart =
                  b.minK != null && b.maxK != null && b.minK !== b.maxK
                    ? `（区间 ${b.minK}~${b.maxK}K）`
                    : ""
                return `中位/均薪: ${b.medianK ?? "-"}K${rangePart} · 仅 ${b.salaryValidCount} 岗，不画四分位`
              }
              return `${ctx.dataset.label}: ${ctx.parsed.y}K`
            },
          },
        },
      },
      scales: {
        x: { ticks: { font: { size: 10.5 } } },
        y: {
          beginAtZero: true,
          suggestedMax,
          title: { display: true, text: "挂牌月薪 (K)", font: { size: 11 } },
        },
      },
    },
  }
  return { config, hasSmallSample }
}

const MarketInsightsPanel = memo(function MarketInsightsPanel({
  platform = "boss",
  selectedPlatforms,
  filters,
  windowDays = 0,
  includeInactive = false,
  includeFiltered = false,
  onToggleIncludeFiltered,
  refreshSignal = 0,
  onNavigateToJobs,
  onOpenJobDetail,
  onSourceKeywordsLoaded,
  selectedTrackId = null,
  availableTracks,
  onSelectTrack,
  showCrossPlatformLink,
  aiSummaryTriggerSeq = 0,
  hideInlineAiTrigger = false,
  compactSourceBar = false,
  onMetaSnapshot,
  onChangeSourceFilter,
}: {
  platform?: PlatformId | "all"
  selectedPlatforms?: PlatformId[]
  filters: BossFilterState
  windowDays?: number
  includeInactive?: boolean
  includeFiltered?: boolean
  onToggleIncludeFiltered?: () => void
  refreshSignal?: number
  onNavigateToJobs?: (intent: { location?: string; keyword?: string; industry?: string; grades?: string[] }) => void
  onOpenJobDetail?: (jobId: number, platform?: PlatformId) => void
  onSourceKeywordsLoaded?: (counts: NameCount[]) => void
  selectedTrackId?: number | null
  availableTracks?: InsightTrackOption[]
  onSelectTrack?: (trackId: number) => void
  showCrossPlatformLink?: boolean
  aiSummaryTriggerSeq?: number
  hideInlineAiTrigger?: boolean
  compactSourceBar?: boolean
  onMetaSnapshot?: (snapshot: MarketInsightsMetaSnapshot) => void
  onChangeSourceFilter?: (nextSourceFilter: string) => void
}) {
  const skillCatalogHref = useMemo(() => {
    const sp = new URLSearchParams({ tab: "skills" })
    if (platform && platform !== "all") sp.set("platform", platform)
    if (selectedTrackId && selectedTrackId > 0) sp.set("trackId", String(selectedTrackId))
    return `/env-config?${sp.toString()}`
  }, [platform, selectedTrackId])

  const skillDiscoverHref = useMemo(() => {
    const sp = new URLSearchParams({ tab: "skills", discover: "1" })
    if (platform && platform !== "all") sp.set("platform", platform)
    if (selectedTrackId && selectedTrackId > 0) sp.set("trackId", String(selectedTrackId))
    return `/env-config?${sp.toString()}`
  }, [platform, selectedTrackId])

  const { privacyMode } = usePrivacy()
  const [mixedScopeHintDismissed, setMixedScopeHintDismissed] = useState(false)
  const [seniorityView, setSeniorityView] = useState<"salary" | "experience" | "histogram" | "share">("salary")
  const [skillSortMode, setSkillSortMode] = useState<"coverage" | "salary">("coverage")
  const [skillCategoryFilter, setSkillCategoryFilter] = useState<string>("ALL")
  const [geoView, setGeoView] = useState<"district" | "scale" | "industry">("district")
  const [showMoreCharts, setShowMoreCharts] = useState<boolean>(false)

  const [loading, setLoading] = useState<boolean>(true)
  const [showRefreshingBar, setShowRefreshingBar] = useState<boolean>(false)
  const [failedQuery, setFailedQuery] = useState<string | null>(null)
  const [result, setResult] = useState<{ query: string; data: MarketInsightResponse } | null>(null)
  const data = result?.data ?? null
  const [aiSummary, setAiSummary] = useState<AiMarketSummaryDto | null>(null)
  const [aiSummaryLoading, setAiSummaryLoading] = useState<boolean>(false)
  const [aiSummaryOpen, setAiSummaryOpen] = useState<boolean>(false)
  const [geoRefreshTick, setGeoRefreshTick] = useState(0)
  const reqSeqRef = useRef(0)
  const insightsAbortRef = useRef<AbortController | null>(null)
  const aiSummaryReqSeqRef = useRef(0)
  const aiSummaryAbortRef = useRef<AbortController | null>(null)
  const lastAiTriggerSeqRef = useRef(aiSummaryTriggerSeq)
  const lastPayloadTextRef = useRef<string | null>(null)
  const lastQueryRef = useRef("")

  useEffect(() => {
    syncChartMotionAttribute()
  }, [])

  // 快速本地刷新（<120ms）不闪进度条，仅较慢刷新时柔和展示顶部细进度条
  useEffect(() => {
    if (!loading || !data) {
      setShowRefreshingBar(false)
      return
    }
    const timer = setTimeout(() => setShowRefreshingBar(true), 120)
    return () => clearTimeout(timer)
  }, [loading, data])

  const platformsKey =
    platform === "all" && selectedPlatforms && selectedPlatforms.length > 0
      ? [...selectedPlatforms].sort().join(",")
      : ""

  const buildQueryParams = () => {
    const params = new URLSearchParams()
    if (platform === "all" && platformsKey) params.set("platforms", platformsKey)
    if (filters.statuses.length) params.set("statuses", filters.statuses.join(","))
    if (filters.location) params.set("location", filters.location)
    if (filters.industry.trim()) params.set("industry", filters.industry.trim())
    if (filters.experience) params.set("experience", filters.experience)
    if (filters.degree) params.set("degree", filters.degree)
    if (filters.minK) params.set("minK", String(Number(filters.minK)))
    if (filters.maxK) params.set("maxK", String(Number(filters.maxK)))
    if (filters.keyword) params.set("keyword", filters.keyword)
    if (filters.sourceKeyword) params.set("sourceKeyword", filters.sourceKeyword)
    if (filters.sourceFilter && filters.sourceFilter !== "ALL") params.set("sourceFilter", filters.sourceFilter)
    if (filters.filterHeadhunter) params.set("filterHeadhunter", "true")
    params.set("windowDays", String(windowDays))
    if (includeInactive) params.set("includeInactive", "true")
    if (includeFiltered) params.set("includeFiltered", "true")
    if (selectedTrackId != null && selectedTrackId > 0) params.set("trackId", String(selectedTrackId))
    return params
  }

  const queryParams = buildQueryParams().toString()
  const querySig = `${platform}?${queryParams}`
  const queryFailed = failedQuery === querySig

  const loadInsights = async () => {
    const reqId = ++reqSeqRef.current
    const controller = new AbortController()
    insightsAbortRef.current?.abort()
    insightsAbortRef.current = controller
    if (lastQueryRef.current !== querySig) {
      lastQueryRef.current = querySig
      lastPayloadTextRef.current = null
      // 保留上一份统计以衔接图表过渡，切换口径时清理对应的 AI 摘要。
      aiSummaryReqSeqRef.current++
      aiSummaryAbortRef.current?.abort()
      aiSummaryAbortRef.current = null
      setAiSummary(null)
      setAiSummaryLoading(false)
      setAiSummaryOpen(false)
    }

    const endpoint =
      platform === "all"
        ? `${API_BASE}/api/scoring/market-insights?${queryParams}`
        : `${API_BASE}/api/scoring/${platform}/market-insights?${queryParams}`

    try {
      setLoading(true)
      setFailedQuery(null)
      const res = await fetch(endpoint, { signal: controller.signal })
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const rawText = await res.text()
      if (controller.signal.aborted || reqId !== reqSeqRef.current) return
      // 同一查询的响应内容未变化时沿用上次结果。
      if (rawText === lastPayloadTextRef.current) return
      const payload: MarketInsightResponse = JSON.parse(rawText)
      lastPayloadTextRef.current = rawText
      setResult({ query: querySig, data: payload })
      onSourceKeywordsLoaded?.(payload.sourceKeywordCounts ?? [])
    } catch (e) {
      if (controller.signal.aborted) return
      if (reqId === reqSeqRef.current) {
        console.error("load market insights failed:", e)
        setFailedQuery(querySig)
      }
    } finally {
      if (reqId === reqSeqRef.current) {
        setLoading(false)
      }
    }
  }

  const handleGenerateAiSummary = async () => {
    if (aiSummaryLoading) return
    const reqId = ++aiSummaryReqSeqRef.current
    const controller = new AbortController()
    aiSummaryAbortRef.current?.abort()
    aiSummaryAbortRef.current = controller
    const params = buildQueryParams()
    const endpoint =
      platform === "all"
        ? `${API_BASE}/api/scoring/market-insights/ai-summary?${params.toString()}`
        : `${API_BASE}/api/scoring/${platform}/market-insights/ai-summary?${params.toString()}`
    try {
      setAiSummaryLoading(true)
      setAiSummaryOpen(true)
      const res = await fetch(endpoint, { method: "POST", signal: controller.signal })
      const payload: AiMarketSummaryDto = await res.json().catch(() => ({
        success: false,
        message: "AI 摘要响应解析失败，请稍后重试",
      }))
      if (controller.signal.aborted || reqId !== aiSummaryReqSeqRef.current) return
      setAiSummary(payload)
    } catch {
      if (!controller.signal.aborted && reqId === aiSummaryReqSeqRef.current) {
        setAiSummary({
          success: false,
          aiConfigured: true,
          message: "请求 AI 市场样本摘要失败，请检查后端连接",
        })
      }
    } finally {
      if (reqId === aiSummaryReqSeqRef.current) {
        aiSummaryAbortRef.current = null
        setAiSummaryLoading(false)
      }
    }
  }

  useEffect(() => {
    loadInsights()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [querySig, refreshSignal, geoRefreshTick])

  useEffect(() => () => {
    reqSeqRef.current++
    insightsAbortRef.current?.abort()
    aiSummaryReqSeqRef.current++
    aiSummaryAbortRef.current?.abort()
  }, [])

  // 响应外部（如 /market 页顶栏「AI 解读行情」按钮）触发：已有最新结果时折叠/展开，否则按需提炼
  useEffect(() => {
    if (aiSummaryTriggerSeq === lastAiTriggerSeqRef.current) return
    lastAiTriggerSeqRef.current = aiSummaryTriggerSeq
    if (aiSummaryOpen && aiSummary && !aiSummaryLoading) {
      setAiSummaryOpen(false)
      return
    }
    if (!aiSummaryOpen && aiSummary?.success) {
      setAiSummaryOpen(true)
      return
    }
    if (data && !data.aiSummaryAvailable) {
      setAiSummary({
        success: false,
        aiConfigured: false,
        message: "当前尚未配置外部 AI 模型；所有市场图表与规则统计仍可 100% 离线使用。前往「设置」填入任意 OpenAI 兼容接口后，即可按需提炼 JD 隐性要求与议价要点。",
      })
      setAiSummaryOpen(true)
      return
    }
    void handleGenerateAiSummary()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [aiSummaryTriggerSeq])

  // 向宿主页面同步各平台样本构成与 AI 解读状态（用于顶部平台芯片合并与顶栏按钮联动）
  useEffect(() => {
    onMetaSnapshot?.({
      uniqueJobCount: data?.meta?.uniqueJobCount ?? 0,
      crossPlatformMergedCount: data?.meta?.crossPlatformMergedCount ?? 0,
      platformBreakdown: data?.platformBreakdown ?? [],
      aiSummaryAvailable: Boolean(data?.aiSummaryAvailable),
      aiSummaryLoading,
      aiSummaryOpen,
      loading,
      keywordSearchSampleCount: data?.meta?.keywordSearchSampleCount ?? 0,
      expectFeedSampleCount: data?.meta?.expectFeedSampleCount ?? 0,
      favoriteSampleCount: data?.meta?.favoriteSampleCount ?? 0,
      personalizedRatioPct: data?.meta?.personalizedRatioPct ?? 0,
    })
  }, [data, aiSummaryLoading, aiSummaryOpen, loading, onMetaSnapshot])

  const salaryPluginData = useMemo<LocalChartPluginData | undefined>(() => {
    if (!data || privacyMode) return undefined
    return {
      expectedMinK: data.kpi.expectedSalaryMinK ?? null,
      expectedMaxK: data.kpi.expectedSalaryMaxK ?? null,
    }
  }, [data, privacyMode])

  // 图1A：各推断职级挂牌月薪分位（P25 / 中位数 / P75，n < 3 仅画中位单柱防失真）+ 期望薪资参考线
  const salaryBySeniorityResult = useMemo(() => {
    if (!data) return null
    return buildSalaryQuartileChart(
      data.seniorityStats.map((s) => ({
        label: s.tierLabel,
        salaryValidCount: s.salaryValidCount,
        p25K: s.p25K,
        medianK: s.medianK,
        p75K: s.p75K,
        minK: s.minK,
        maxK: s.maxK,
      })),
      privacyMode ? null : data.kpi.expectedSalaryMinK,
      privacyMode ? null : data.kpi.expectedSalaryMaxK
    )
  }, [data, privacyMode])

  // 图1C：Boss 原生经验年限 × 挂牌月薪分位（零规则推断）
  const salaryByExperienceResult = useMemo(() => {
    if (!data || !data.experienceStats || data.experienceStats.length === 0) return null
    return buildSalaryQuartileChart(
      data.experienceStats.map((e) => ({
        label: e.experienceLabel,
        salaryValidCount: e.salaryValidCount,
        p25K: e.p25K,
        medianK: e.medianK,
        p75K: e.p75K,
        minK: e.minK,
        maxK: e.maxK,
      })),
      privacyMode ? null : data.kpi.expectedSalaryMinK,
      privacyMode ? null : data.kpi.expectedSalaryMaxK
    )
  }, [data, privacyMode])

  // 图1B：职级占比环形图
  const seniorityDoughnutConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data) return null
    const nonZero = data.seniorityStats.filter((s) => s.jobCount > 0)
    if (nonZero.length === 0) return null
    return {
      type: "doughnut",
      data: {
        labels: nonZero.map((s) => `${s.tierLabel} (${s.jobCount})`),
        datasets: [
          {
            data: nonZero.map((s) => s.jobCount),
            backgroundColor: nonZero.map((s) => SENIORITY_COLORS[s.tierCode] || "#64748b"),
            borderWidth: 1,
          },
        ],
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        cutout: "58%",
        plugins: {
          legend: { position: "right", labels: { boxWidth: 11, font: { size: 11 } } },
        },
      },
    }
  }, [data])

  // 图1D：全行业 7 档月薪分布直方图（高亮落入用户期望区间的档位，隐私模式下自动脱敏）
  const salaryHistogramConfig = useMemo<ChartConfiguration | null>(() => {
    const hist = data?.salaryHistogram
    if (!hist || hist.length === 0 || (data?.meta.salaryValidCount ?? 0) === 0) return null
    return {
      type: "bar",
      data: {
        labels: hist.map((b) => b.label),
        datasets: [
          {
            label: "挂牌岗位数",
            data: hist.map((b) => b.jobCount),
            backgroundColor: hist.map((b) =>
              !privacyMode && b.inExpectedRange ? "#10b981" : "#3b82f6"
            ),
            borderRadius: 5,
          },
        ],
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        plugins: {
          legend: { display: false },
          tooltip: {
            callbacks: {
              label: (ctx) => {
                const b = hist[ctx.dataIndex]
                if (!b) return ""
                const expTag = !privacyMode && b.inExpectedRange ? " · 此档与你的期望区间有重叠" : ""
                return `${b.jobCount} 岗（占有效薪资 ${b.sharePct}%）${expTag}`
              },
            },
          },
        },
        scales: {
          x: { ticks: { font: { size: 10.5 } } },
          y: {
            beginAtZero: true,
            ticks: { precision: 0 },
            title: { display: true, text: "岗位数", font: { size: 11 } },
          },
        },
      },
    }
  }, [data, privacyMode])

  // 图2：跨行业 JD 技能需求 & 薪资溢价 TOP20（支持行业大类筛选 + 出现率/均薪切换）
  const skillCategories = useMemo(() => {
    if (!data || !data.topSkills || data.topSkills.length === 0) return []
    const map = new Map<string, { code: string; label: string; count: number }>()
    for (const s of data.topSkills) {
      const code = s.category || "GENERAL"
      const label = s.categoryLabel || "综合能力"
      const prev = map.get(code)
      if (prev) prev.count += 1
      else map.set(code, { code, label, count: 1 })
    }
    return [...map.values()].sort((a, b) => b.count - a.count)
  }, [data])

  const effectiveSkillCategory =
    skillCategoryFilter !== "ALL" && skillCategories.some((c) => c.code === skillCategoryFilter)
      ? skillCategoryFilter
      : "ALL"

  useEffect(() => {
    if (skillCategoryFilter !== effectiveSkillCategory) {
      setSkillCategoryFilter(effectiveSkillCategory)
    }
  }, [effectiveSkillCategory, skillCategoryFilter])

  const displayedSkills = useMemo<SkillFrequencyItem[]>(() => {
    if (!data || data.topSkills.length === 0) return []
    const scoped =
      effectiveSkillCategory === "ALL"
        ? data.topSkills
        : data.topSkills.filter((s) => (s.category || "GENERAL") === effectiveSkillCategory)
    if (scoped.length === 0) return []
    if (skillSortMode === "coverage") {
      return scoped.slice(0, 20)
    }
    const withMinSamples = scoped.filter((s) => s.salaryValidCount >= 2 && s.avgSalaryMedianK != null)
    const pool =
      withMinSamples.length >= 3
        ? withMinSamples
        : scoped.filter((s) => s.salaryValidCount >= 1 && s.avgSalaryMedianK != null)
    return [...pool]
      .sort((a, b) => (b.avgSalaryMedianK ?? 0) - (a.avgSalaryMedianK ?? 0))
      .slice(0, 20)
  }, [data, skillSortMode, effectiveSkillCategory])

  const topSkillsPluginData = useMemo<LocalChartPluginData>(() => {
    const isSalaryMode = skillSortMode === "salary"
    return {
      horizontalTips: displayedSkills.map((s) =>
        isSalaryMode
          ? `${s.avgSalaryMedianK ?? "-"}K (${s.jobCount}岗)`
          : `${s.coveragePct}%${s.avgSalaryMedianK != null ? ` · 均${s.avgSalaryMedianK}K` : ""}`
      ),
    }
  }, [displayedSkills, skillSortMode])

  const topSkillsConfig = useMemo<ChartConfiguration | null>(() => {
    if (displayedSkills.length === 0) return null
    const isSalaryMode = skillSortMode === "salary"
    const maxVal = Math.max(
      ...displayedSkills.map((s) => (isSalaryMode ? s.avgSalaryMedianK ?? 0 : s.coveragePct)),
      1
    )
    return {
      type: "bar",
      data: {
        labels: displayedSkills.map((s) => s.skill),
        datasets: [
          {
            label: isSalaryMode ? "挂牌均薪 (K)" : "JD 出现率 (%)",
            data: displayedSkills.map((s) => (isSalaryMode ? s.avgSalaryMedianK ?? 0 : s.coveragePct)),
            backgroundColor: displayedSkills.map((s) =>
              s.userSkillStatus === "CORE"
                ? "#10b981"
                : s.userSkillStatus === "BONUS"
                ? "#06b6d4"
                : "#f59e0b"
            ),
            borderRadius: 4,
          },
        ],
      },
      options: {
        indexAxis: "y",
        responsive: true,
        maintainAspectRatio: false,
        layout: { padding: { right: 98 } },
        plugins: {
          legend: { display: false },
          tooltip: {
            callbacks: {
              label: (ctx) => {
                const item = displayedSkills[ctx.dataIndex]
                if (!item) return ""
                const tag =
                  item.userSkillStatus === "CORE"
                    ? "已具备核心技能"
                    : item.userSkillStatus === "BONUS"
                    ? "加分技能"
                    : "市场高频待补齐"
                const salPart = item.avgSalaryMedianK != null ? ` · 均薪 ${item.avgSalaryMedianK}K (n=${item.salaryValidCount})` : ""
                const catPart = item.categoryLabel ? ` · [${item.categoryLabel}]` : ""
                return `${item.jobCount} 岗 (${item.coveragePct}%)${salPart} · ${tag}${catPart}`
              },
            },
          },
        },
        scales: {
          x: {
            beginAtZero: true,
            suggestedMax: isSalaryMode ? Math.ceil(maxVal * 1.15) : Math.min(100, Math.ceil(maxVal * 1.15)),
            ticks: { callback: (v) => (isSalaryMode ? `${v}K` : `${v}%`), font: { size: 10.5 } },
          },
          y: { ticks: { font: { size: 11 } } },
        },
      },
    }
  }, [displayedSkills, skillSortMode])

  const districtPluginData = useMemo<LocalChartPluginData | undefined>(() => {
    if (!data || !data.districtStats || data.districtStats.length === 0) return undefined
    return {
      horizontalTips: data.districtStats.map(
        (d) => `${d.jobCount}岗${d.avgSalaryMedianK != null ? ` · 均${d.avgSalaryMedianK}K` : ""}`
      ),
    }
  }, [data])

  // 图3A：区域 / 商圈岗位密度 × 均薪（高亮用户偏好区域）
  const districtConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data || !data.districtStats || data.districtStats.length === 0) return null
    const items = data.districtStats
    const maxCount = Math.max(...items.map((d) => d.jobCount), 1)
    return {
      type: "bar",
      data: {
        labels: items.map((d) => (d.preferred ? `★ ${d.district}` : d.district)),
        datasets: [
          {
            label: "岗位数",
            data: items.map((d) => d.jobCount),
            backgroundColor: items.map((d) => (d.preferred ? "#10b981" : "#3b82f6")),
            borderRadius: 4,
          },
        ],
      },
      options: {
        indexAxis: "y",
        responsive: true,
        maintainAspectRatio: false,
        layout: { padding: { right: 86 } },
        plugins: {
          legend: { display: false },
          tooltip: {
            callbacks: {
              label: (ctx) => {
                const d = items[ctx.dataIndex]
                if (!d) return ""
                const sal = d.avgSalaryMedianK != null ? ` · 均薪 ${d.avgSalaryMedianK}K / 中位 ${d.medianSalaryK}K` : ""
                return `${d.jobCount} 岗${sal}${d.preferred ? " · 偏好通勤区" : ""}`
              },
            },
          },
        },
        scales: {
          x: { beginAtZero: true, suggestedMax: Math.ceil(maxCount * 1.2), ticks: { precision: 0, font: { size: 10.5 } } },
          y: { ticks: { font: { size: 11 } } },
        },
      },
    }
  }, [data])

  const companyScalePluginData = useMemo<LocalChartPluginData | undefined>(() => {
    if (!data || !data.companyScaleStats || data.companyScaleStats.length === 0) return undefined
    return {
      horizontalTips: data.companyScaleStats.map(
        (c) => `${c.jobCount}岗${c.avgSalaryMedianK != null ? ` · 均${c.avgSalaryMedianK}K` : ""}`
      ),
    }
  }, [data])

  // 图3B：公司规模 × 挂牌均薪
  const companyScaleConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data || !data.companyScaleStats || data.companyScaleStats.length === 0) return null
    const items = data.companyScaleStats
    const maxCount = Math.max(...items.map((c) => c.jobCount), 1)
    return {
      type: "bar",
      data: {
        labels: items.map((c) => c.scale),
        datasets: [
          {
            label: "岗位数",
            data: items.map((c) => c.jobCount),
            backgroundColor: "#14b8a6",
            borderRadius: 4,
          },
        ],
      },
      options: {
        indexAxis: "y",
        responsive: true,
        maintainAspectRatio: false,
        layout: { padding: { right: 86 } },
        plugins: {
          legend: { display: false },
          tooltip: {
            callbacks: {
              label: (ctx) => {
                const c = items[ctx.dataIndex]
                if (!c) return ""
                const sal = c.avgSalaryMedianK != null ? ` · 均薪 ${c.avgSalaryMedianK}K (n=${c.salaryValidCount})` : ""
                return `${c.jobCount} 岗${sal}`
              },
            },
          },
        },
        scales: {
          x: { beginAtZero: true, suggestedMax: Math.ceil(maxCount * 1.2), ticks: { precision: 0, font: { size: 10.5 } } },
          y: { ticks: { font: { size: 11 } } },
        },
      },
    }
  }, [data])

  // 图3C：行业 TOP8 × 融资阶段堆叠柱图
  const industryFinancingConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data || data.industryFinancingMatrix.length === 0) return null
    const rows = data.industryFinancingMatrix
    const stages = data.financingStageOrder || []
    return {
      type: "bar",
      data: {
        labels: rows.map((row) =>
          row.industry.length > 8 ? row.industry.slice(0, 8) + "…" : row.industry
        ),
        datasets: stages.map((stage, idx) => ({
          label: stage,
          data: rows.map((row) => row.stageCounts?.[stage] ?? 0),
          backgroundColor: FINANCING_COLORS[idx % FINANCING_COLORS.length],
          stack: "financing",
        })),
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        onClick: (_, elements) => {
          const hit = elements[0]
          if (hit && rows[hit.index]) onNavigateToJobs?.({ industry: rows[hit.index].industry })
        },
        onHover: (_, elements, chart) => {
          chart.canvas.style.cursor = onNavigateToJobs && elements.length ? "pointer" : "default"
        },
        plugins: {
          legend: { position: "top", labels: { boxWidth: 10, font: { size: 10.5 } } },
          tooltip: { callbacks: { title: ([item]) => rows[item?.dataIndex]?.industry ?? "" } },
        },
        scales: {
          x: { stacked: true, ticks: { font: { size: 10.5 } } },
          y: { stacked: true, beginAtZero: true, ticks: { precision: 0 } },
        },
      },
    }
  }, [data, onNavigateToJobs])

  // 折叠区：每日新增发现 / 观测持续时长 / 等级分布 / 投递状态 / 薪资桶 / 学历
  const dailyTrendConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data || data.dailyDiscoveryTrend.length === 0) return null
    return {
      type: "line",
      data: {
        labels: data.dailyDiscoveryTrend.map((d) => d.name.slice(5)),
        datasets: [
          {
            label: "当日首次发现去重岗位数",
            data: data.dailyDiscoveryTrend.map((d) => d.count),
            borderColor: "#3b82f6",
            backgroundColor: "#3b82f6",
            tension: 0.25,
            fill: false,
            pointRadius: 3,
          },
        ],
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        plugins: { legend: { display: false } },
        scales: { x: { ticks: { font: { size: 10 } } }, y: { beginAtZero: true, ticks: { precision: 0 } } },
      },
    }
  }, [data])

  const obsDurationConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data || data.meta.observedValidCount === 0) return null
    return {
      type: "bar",
      data: {
        labels: data.observationDurationBuckets.map((b) => b.name),
        datasets: [
          {
            label: "岗位数",
            data: data.observationDurationBuckets.map((b) => b.count),
            backgroundColor: ["#10b981", "#38bdf8", "#6366f1", "#f59e0b", "#ef4444"],
            borderRadius: 4,
          },
        ],
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        plugins: { legend: { display: false } },
        scales: { x: { ticks: { font: { size: 10 } } }, y: { beginAtZero: true, ticks: { precision: 0 } } },
      },
    }
  }, [data])

  const gradeBarConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data || !data.gradeBreakdown || data.gradeBreakdown.every((g) => g.count === 0)) return null
    return {
      type: "bar",
      data: {
        labels: data.gradeBreakdown.map((g) => g.name),
        datasets: [
          {
            label: "岗位数",
            data: data.gradeBreakdown.map((g) => g.count),
            backgroundColor: data.gradeBreakdown.map((g) => GRADE_COLORS[g.name] || "#64748b"),
            borderRadius: 4,
          },
        ],
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        plugins: { legend: { display: false } },
        scales: { y: { beginAtZero: true, ticks: { precision: 0 } } },
      },
    }
  }, [data])

  const deliveryPieConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data || data.deliveryStatusBreakdown.length === 0) return null
    return {
      type: "doughnut",
      data: {
        labels: data.deliveryStatusBreakdown.map((x) => `${x.name} (${x.count})`),
        datasets: [
          {
            data: data.deliveryStatusBreakdown.map((x) => x.count),
            backgroundColor: BASIC_PALETTE.slice(0, data.deliveryStatusBreakdown.length),
          },
        ],
      },
      options: { responsive: true, maintainAspectRatio: false, plugins: { legend: { position: "right" } } },
    }
  }, [data])

  const salaryBucketConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data || data.meta.salaryValidCount === 0) return null
    return {
      type: "bar",
      data: {
        labels: data.salaryBuckets.map((x) => x.name),
        datasets: [
          {
            label: "挂牌岗位数",
            data: data.salaryBuckets.map((x) => x.count),
            backgroundColor: "#6366f1",
            borderRadius: 4,
          },
        ],
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        plugins: { legend: { display: false } },
        scales: { y: { beginAtZero: true, ticks: { precision: 0 } } },
      },
    }
  }, [data])

  const degreeBarConfig = useMemo<ChartConfiguration | null>(() => {
    if (!data || data.degreeBreakdown.length === 0) return null
    return {
      type: "bar",
      data: {
        labels: data.degreeBreakdown.map((x) => x.name),
        datasets: [
          {
            label: "岗位数",
            data: data.degreeBreakdown.map((x) => x.count),
            backgroundColor: BASIC_PALETTE.slice(0, data.degreeBreakdown.length),
            borderRadius: 4,
          },
        ],
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        plugins: { legend: { display: false } },
        scales: { y: { beginAtZero: true, ticks: { precision: 0 } } },
      },
    }
  }, [data])

  if (queryFailed && !data) {
    return (
      <Card>
        <CardContent className="py-12 flex flex-col items-center gap-3 text-center">
          <div role="alert" className="flex items-center gap-2 text-sm text-red-600 dark:text-red-400">
            <AlertCircle className="h-4 w-4" aria-hidden="true" />
            <span>无法加载市场洞察大盘数据，请确认后端服务运行正常</span>
          </div>
          <Button size="sm" variant="outline" onClick={loadInsights}>
            <RefreshCw className="mr-1.5 h-3.5 w-3.5" /> 重新加载
          </Button>
        </CardContent>
      </Card>
    )
  }

  const meta = data?.meta
  const kpi = data?.kpi
  const confidence = meta?.confidence
  const shouldShowCrossLink = showCrossPlatformLink ?? platform !== "all"

  // 市场中位薪资 vs 用户期望薪资区间落位徽章（短文本避免窄卡折行）
  const salaryPositionBadge = (() => {
    if (!kpi || kpi.salaryMedianK == null) return null
    const min = kpi.expectedSalaryMinK
    const max = kpi.expectedSalaryMaxK
    if (min == null && max == null) return null
    const rangeText = privacyMode ? "**~**K" : `${min ?? "?"}~${max ?? "?"}K`
    if (max != null && kpi.salaryMedianK >= max) {
      return { text: "高于期望", detail: `高于期望区间 (${rangeText})`, cls: "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300" }
    }
    if (min != null && kpi.salaryMedianK >= min) {
      return { text: "落入期望", detail: `落入期望区间 (${rangeText})`, cls: "bg-blue-500/15 text-blue-700 dark:text-blue-300" }
    }
    return { text: "低于期望", detail: `低于期望区间 (${rangeText})`, cls: "bg-amber-500/15 text-amber-800 dark:text-amber-300" }
  })()

  const scopeTooltip = meta
    ? `统计口径：${meta.sourceLabel || "挂牌去重样本"} · 去重 ${meta.uniqueJobCount} 岗（在招 ${kpi?.activeJobs ?? 0} / 未投 ${kpi?.pendingJobs ?? 0}${
        !meta.includeFiltered && (meta.excludedFilteredCount ?? 0) > 0 ? ` / 已排过滤 ${meta.excludedFilteredCount}` : ""
      }）${
        meta.crossPlatform && (meta.crossPlatformMergedCount ?? 0) > 0
          ? ` · 跨平台去重合并 ${meta.crossPlatformMergedCount} 条`
          : ""
      } · 有效薪资 ${meta.salaryValidCount} · 含 JD ${meta.jdValidCount} · 有效观测 ${meta.observedValidCount} · 时间跨度 ${meta.windowStart} ~ ${meta.windowEnd}`
    : "挂牌去重样本"

  const salaryTooltip = kpi
    ? `有效可解析薪资样本 n=${kpi.salaryValidCount}（已剔除面议）${
        kpi.salaryAvgK != null ? ` · 挂牌均值 ${kpi.salaryAvgK}K` : ""
      }${confidence ? ` · ${confidence.message}` : ""}`
    : "挂牌月薪统计（已剔除面议）"

  const topRowChartHeight = displayedSkills.length > 10 ? "h-80" : "h-72"

  const handleInlineAiClick = () => {
    if (aiSummaryOpen && aiSummary && !aiSummaryLoading) {
      setAiSummaryOpen(false)
      return
    }
    if (!aiSummaryOpen && aiSummary?.success) {
      setAiSummaryOpen(true)
      return
    }
    if (data && !data.aiSummaryAvailable) {
      setAiSummary({
        success: false,
        aiConfigured: false,
        message: "当前尚未配置外部 AI 模型；所有市场图表与规则统计仍可 100% 离线使用。前往「设置」填入任意 OpenAI 兼容接口后，即可按需提炼 JD 隐性要求与议价要点。",
      })
      setAiSummaryOpen(true)
      return
    }
    void handleGenerateAiSummary()
  }

  return (
    <div className="market-cq-root space-y-4">
      {queryFailed && result && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-rose-500/30 bg-rose-50 px-3.5 py-2 text-xs text-rose-900 dark:bg-rose-950/25 dark:text-rose-200">
          <p role="alert" className="flex items-center gap-2">
            <AlertCircle className="h-4 w-4 shrink-0" aria-hidden="true" />
            {result.query === querySig
              ? "行情刷新失败，下方暂为上次加载的结果"
              : "当前筛选加载失败，下方暂为上一口径结果"}
          </p>
          <Button type="button" size="sm" variant="outline" onClick={loadInsights}>
            重新加载
          </Button>
        </div>
      )}
      {/* 顶部极简状态与快捷条：低样本温和提醒（仅此一处，不与 KPI 重复） + 单平台页跨平台/AI 轻入口 */}
      {(confidence?.lowSampleWarning || shouldShowCrossLink || !hideInlineAiTrigger) && (
        <div
          className={`flex flex-wrap items-center justify-between gap-2 rounded-xl border px-3.5 py-2 text-xs ${
            confidence?.lowSampleWarning
              ? "border-amber-500/30 bg-amber-50/75 dark:bg-amber-950/20 text-amber-900 dark:text-amber-200"
              : "border-slate-200/80 dark:border-white/10 bg-white/75 dark:bg-[#171d29]/80 text-muted-foreground"
          }`}
        >
          <div className="flex items-center gap-2 min-w-0">
            {confidence?.lowSampleWarning ? (
              <>
                <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-amber-600 dark:text-amber-400" />
                <span className="truncate">
                  <strong className="font-semibold">{confidence.label}</strong>
                  <span className="mx-1.5 opacity-50">·</span>
                  <span>
                    有效薪资 <strong className="tabular-nums">{meta?.salaryValidCount ?? 0}/{confidence.recommendedMinSamples}</strong> 岗，当前分位仅供参考，建议多采集几轮
                  </span>
                </span>
                <InfoTip content={confidence.message} label="样本置信度说明" maxWidth={320} />
              </>
            ) : (
              <>
                <Layers className="h-3.5 w-3.5 shrink-0 text-teal-600 dark:text-teal-400" />
                <span className="truncate">
                  当前为单平台视角，可前往跨 4 平台行情大盘查看合并去重后的完整薪资分位与商圈分布
                </span>
              </>
            )}
          </div>

          <div className="flex items-center gap-2 shrink-0">
            {(shouldShowCrossLink || (confidence?.lowSampleWarning && platform !== "all")) && (
              <Link
                href={selectedTrackId != null ? `/market?trackId=${selectedTrackId}` : "/market"}
                className="inline-flex items-center gap-1 rounded-md px-2 py-1 text-[11.5px] font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-500/10 transition-colors"
              >
                {confidence?.lowSampleWarning ? "聚合 4 平台扩大样本" : "跨平台大盘"}
                <ArrowRight className="h-3 w-3" />
              </Link>
            )}
            {!hideInlineAiTrigger && (
              <button
                type="button"
                onClick={handleInlineAiClick}
                disabled={aiSummaryLoading || loading || !data || (meta?.uniqueJobCount ?? 0) === 0}
                className={`inline-flex items-center gap-1 rounded-md border px-2.5 py-1 text-[11.5px] font-medium transition-colors disabled:opacity-50 ${
                  aiSummaryOpen
                    ? "border-teal-600/40 bg-teal-500/12 text-teal-800 dark:text-teal-200"
                    : "border-slate-200/90 dark:border-white/15 bg-white/90 dark:bg-blacksection/60 text-foreground hover:border-teal-500/50 hover:text-teal-700 dark:hover:text-teal-300"
                }`}
              >
                {aiSummaryLoading ? (
                  <Loader2 className="h-3 w-3 animate-spin text-teal-600 dark:text-teal-400" />
                ) : (
                  <Wand2 className="h-3 w-3 text-teal-600 dark:text-teal-400" />
                )}
                <span>{aiSummaryLoading ? "提炼中..." : aiSummaryOpen ? "收起 AI 解读" : "AI 解读行情"}</span>
              </button>
            )}
          </div>
        </div>
      )}

      {/* T-18（P2）：样本来源口径保护与快捷切换条（compactSourceBar 模式下仅在推荐占比 ≥25% 时按需温和提示，避免常态占高） */}
      {compactSourceBar ? (
        meta && (!meta.sourceFilter || meta.sourceFilter === "ALL") && (meta.personalizedRatioPct ?? 0) >= 25 && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/30 bg-amber-50/75 dark:bg-amber-950/20 px-3.5 py-1.5 text-xs text-amber-900 dark:text-amber-200">
            <div className="flex items-center gap-1.5 min-w-0">
              <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-amber-600 dark:text-amber-400" />
              <span className="truncate">
                当前样本含 <strong className="font-semibold tabular-nums">{meta.personalizedRatioPct}%</strong> 平台个性化推荐/收藏，薪资分位可能偏离全市场均值
              </span>
            </div>
            {onChangeSourceFilter && (
              <button
                type="button"
                onClick={() => onChangeSourceFilter("KEYWORD_SEARCH")}
                className="inline-flex items-center gap-1 rounded-full border border-amber-500/40 bg-white/80 dark:bg-black/25 px-2.5 py-0.5 text-[11px] font-medium text-amber-900 dark:text-amber-200 hover:bg-amber-500/15 transition-colors shrink-0 cursor-pointer"
              >
                切为仅市场搜索（客观）
              </button>
            )}
          </div>
        )
      ) : (
        meta && ((meta.expectFeedSampleCount ?? 0) > 0 || (meta.favoriteSampleCount ?? 0) > 0 || (meta.sourceFilter && meta.sourceFilter !== "ALL")) && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-[#171d29]/80 px-3.5 py-2 text-xs">
            <div className="flex flex-wrap items-center gap-1.5 min-w-0 text-muted-foreground">
              <span className="font-medium text-foreground">样本来源口径：</span>
              {(meta.personalizedRatioPct ?? 0) > 0 && (!meta.sourceFilter || meta.sourceFilter === "ALL") ? (
                <span>
                  当前样本含 <strong className="text-amber-700 dark:text-amber-300 tabular-nums">{meta.personalizedRatioPct}%</strong> 平台个性化推荐/收藏，薪资分位可能偏离全市场均值
                </span>
              ) : meta.sourceFilter === "KEYWORD_SEARCH" ? (
                <span>已切换为「仅市场搜索样本」，排除平台个性化推荐偏差，适合客观判断市场薪资水位</span>
              ) : meta.sourceFilter === "PLATFORM_EXPECT_FEED" ? (
                <span>当前仅统计「平台自选期望推荐流」样本</span>
              ) : meta.sourceFilter === "PLATFORM_FAVORITE" ? (
                <span>当前仅统计「平台收藏 / 感兴趣」样本</span>
              ) : (
                <span>当前展示全部采集来源样本</span>
              )}
            </div>
            {onChangeSourceFilter && (
              <div className="flex flex-wrap items-center gap-1 shrink-0">
                {([
                  { value: "", label: "全部来源", count: (meta.keywordSearchSampleCount ?? 0) + (meta.expectFeedSampleCount ?? 0) },
                  { value: "KEYWORD_SEARCH", label: "仅市场搜索（客观）", count: meta.keywordSearchSampleCount ?? 0 },
                  { value: "PLATFORM_EXPECT_FEED", label: "平台推荐", count: meta.expectFeedSampleCount ?? 0 },
                  ...((meta.favoriteSampleCount ?? 0) > 0
                    ? [{ value: "PLATFORM_FAVORITE", label: "已收藏", count: meta.favoriteSampleCount ?? 0 }]
                    : []),
                ] as Array<{ value: string; label: string; count: number }>).map((opt) => {
                  const current = !meta.sourceFilter || meta.sourceFilter === "ALL" ? "" : meta.sourceFilter
                  const active = current === opt.value
                  return (
                    <button
                      key={opt.value || "ALL"}
                      type="button"
                      onClick={() => onChangeSourceFilter(opt.value)}
                      className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-0.5 text-[11px] font-medium transition-colors ${
                        active
                          ? "border-[#00BEBD] bg-[#00BEBD]/15 text-[#008483] dark:text-[#2dd4bf]"
                          : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      <span>{opt.label}</span>
                      {opt.value !== "" && (
                        <span className="text-[10px] opacity-75 tabular-nums">{opt.count}</span>
                      )}
                    </button>
                  )
                })}
              </div>
            )}
          </div>
        )
      )}

      {/* 多方向合并视角轻提示：存在 2 个及以上方向且处于「全部方向」时，引导按单方向查看避免跨领域口径混杂 */}
      {selectedTrackId == null &&
        !mixedScopeHintDismissed &&
        availableTracks &&
        availableTracks.length >= 2 &&
        (meta?.uniqueJobCount ?? 0) > 0 && (
          <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-teal-500/20 bg-teal-50/45 dark:border-teal-400/20 dark:bg-teal-950/20 px-3.5 py-2 text-xs text-slate-700 dark:text-slate-200">
            <div className="flex flex-wrap items-center gap-1.5 min-w-0">
              <Layers className="h-3.5 w-3.5 shrink-0 text-teal-600 dark:text-teal-400" />
              <span>
                当前合并统计 <strong className="font-semibold tabular-nums">{availableTracks.length}</strong> 个方向，跨领域岗位可能拉偏薪资与技能分布，按单方向查看更准确
              </span>
            </div>
            <div className="flex flex-wrap items-center gap-1.5 shrink-0">
              {onSelectTrack &&
                availableTracks.slice(0, 4).map((t) => (
                  <button
                    key={t.id}
                    type="button"
                    onClick={() => onSelectTrack(t.id)}
                    className="inline-flex items-center gap-1 rounded-full border border-teal-500/30 bg-white/90 dark:bg-black/25 px-2.5 py-0.5 text-[11px] font-medium text-teal-800 dark:text-teal-200 hover:bg-teal-500/15 transition-colors cursor-pointer"
                  >
                    <span className="max-w-[120px] truncate">{t.name}</span>
                    {typeof t.matchedJobCount === "number" && t.matchedJobCount > 0 && (
                      <span className="text-[10px] opacity-70 tabular-nums">{t.matchedJobCount}</span>
                    )}
                  </button>
                ))}
              {availableTracks.length > 4 && (
                <span className="text-[11px] text-muted-foreground">+{availableTracks.length - 4}</span>
              )}
              <button
                type="button"
                onClick={() => setMixedScopeHintDismissed(true)}
                aria-label="收起多方向合并提示"
                className="inline-flex h-5 w-5 items-center justify-center rounded-md text-muted-foreground hover:bg-teal-500/10 hover:text-foreground transition-colors cursor-pointer"
              >
                <X className="h-3.5 w-3.5" />
              </button>
            </div>
          </div>
        )}

      {/* 4 张去噪核心 KPI（严格遵守「1 标题 + 1 主数 + 1 副行」，容器查询自适应 1 → 2 → 4 列） */}
      <div className="relative">
        {showRefreshingBar && (
          <div
            role="progressbar"
            aria-label="正在刷新统计口径"
            className="pointer-events-none absolute -top-2 inset-x-0 h-0.5 overflow-hidden rounded-full bg-teal-500/15"
          >
            <div className="h-full w-1/3 rounded-full bg-teal-500/75 motion-safe:animate-pulse" />
          </div>
        )}
      <div className={`market-kpi-grid transition-opacity duration-150 ${showRefreshingBar ? "opacity-90" : "opacity-100"}`}>
        {/* KPI 1：市场挂牌月薪中位数（最核心「查」指标放第 1 位） */}
        <Card className="min-w-0">
          <CardHeader className="pb-1.5">
            <CardDescription className="text-xs flex items-center justify-between gap-2 min-w-0">
              <span className="inline-flex items-center gap-1.5 min-w-0">
                <span className="truncate">挂牌月薪中位</span>
                <InfoTip content={salaryTooltip} label="月薪分位与置信度说明" maxWidth={320} />
              </span>
              {salaryPositionBadge && (
                <Tooltip content={salaryPositionBadge.detail}>
                  <span className={`rounded-full px-2 py-0.5 text-[10.5px] font-medium shrink-0 whitespace-nowrap ${salaryPositionBadge.cls}`}>
                    {salaryPositionBadge.text}
                  </span>
                </Tooltip>
              )}
            </CardDescription>
            <CardTitle className="text-2xl tabular-nums text-blue-600 dark:text-blue-400">
              <AnimatedNumber value={kpi?.salaryMedianK} decimals={1} suffix="K" />
            </CardTitle>
          </CardHeader>
          <CardContent className="text-xs text-muted-foreground truncate tabular-nums">
            {kpi?.salaryP25K != null && kpi?.salaryP75K != null ? (
              <>
                P25 <AnimatedNumber value={kpi.salaryP25K} decimals={1} suffix="K" /> – P75{" "}
                <AnimatedNumber value={kpi.salaryP75K} decimals={1} suffix="K" />
              </>
            ) : (
              "暂无可解析薪资样本"
            )}
          </CardContent>
        </Card>

        {/* KPI 2：有效去重样本 & S/A 优质岗 */}
        <Card className="min-w-0 transition-colors hover:border-blue-400/50">
          <CardHeader className="pb-1.5">
            <CardDescription className="text-xs flex items-center justify-between gap-2 min-w-0">
              <span className="inline-flex items-center gap-1.5 min-w-0">
                <span className="truncate">有效去重样本</span>
                <InfoTip content={scopeTooltip} label="统计样本口径" maxWidth={340} />
                {showRefreshingBar && <span className="text-[10px] text-teal-600 dark:text-teal-400 shrink-0">更新中</span>}
              </span>
              {kpi?.highGradeRatioPct != null && (
                <span className="rounded-full bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 px-2 py-0.5 text-[10.5px] font-semibold tabular-nums shrink-0 whitespace-nowrap">
                  S/A <AnimatedNumber value={kpi.highGradeRatioPct} decimals={1} suffix="%" />
                </span>
              )}
            </CardDescription>
            <CardTitle className="text-2xl tabular-nums">
              <AnimatedNumber value={kpi?.uniqueJobs} decimals={0} />
              <span className="ml-1 text-xs font-normal text-muted-foreground">岗</span>
            </CardTitle>
          </CardHeader>
          <CardContent className="text-xs text-muted-foreground flex items-center justify-between gap-2 min-w-0">
            <span className="truncate tabular-nums">
              {kpi?.highGradeRatioPct != null
                ? `S/A 优质 ${kpi.highGradeJobCount} 岗`
                : `在招 ${kpi?.activeJobs ?? 0} 岗`}
            </span>
            {onNavigateToJobs && (
              <button
                type="button"
                onClick={() =>
                  kpi?.highGradeRatioPct != null
                    ? onNavigateToJobs({ grades: ["S", "A"] })
                    : onNavigateToJobs({})
                }
                className="inline-flex items-center gap-0.5 font-medium text-blue-600 dark:text-blue-400 hover:underline shrink-0 whitespace-nowrap"
              >
                {kpi?.highGradeRatioPct != null ? "看优质岗" : "查看列表"}
                <ArrowRight className="h-3 w-3" />
              </button>
            )}
          </CardContent>
        </Card>

        {/* KPI 3：高频技能缺口 Top 3 */}
        <Card className="min-w-0">
          <CardHeader className="pb-1.5">
            <CardDescription className="text-xs flex items-center gap-1.5">
              <span className="truncate">高频技能缺口</span>
              <InfoTip content="对照你在「求职岗位」中填写的技能栈，统计当前样本 JD 高频出现但你尚未列出的能力项。" />
            </CardDescription>
            <CardTitle className="text-base leading-6 min-h-[2rem] flex items-center min-w-0">
              {data && data.topGapSkills.length > 0 ? (
                <div className="flex flex-wrap gap-1 min-w-0">
                  {data.topGapSkills.slice(0, 3).map((s) => (
                    <span
                      key={s}
                      className="max-w-full truncate rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2 py-0.5 text-[11.5px] font-medium"
                    >
                      {s}
                    </span>
                  ))}
                </div>
              ) : (
                <span className="text-sm font-medium text-emerald-600 dark:text-emerald-400">核心技能覆盖良好</span>
              )}
            </CardTitle>
          </CardHeader>
          <CardContent className="text-xs text-muted-foreground flex items-center justify-end">
            <Link
              href={selectedTrackId != null ? `/preferences?trackId=${selectedTrackId}` : "/preferences"}
              className="text-blue-600 dark:text-blue-400 hover:underline font-medium shrink-0"
            >
              去补技能 →
            </Link>
          </CardContent>
        </Card>

        {/* KPI 4：商业平台展示近期活跃 HR 占比；央国企平台无 HR 在线概念，改为有效在招率 */}
        {platform === "soe" ? (
          <Card className="min-w-0">
            <CardHeader className="pb-1.5">
              <CardDescription className="text-xs flex items-center gap-1.5">
                <span className="truncate">在招有效率</span>
                <InfoTip
                  maxWidth={320}
                  content="央国企公开官网与国资委公告不提供 HR 在线态，此处统计未过期、未关闭的有效在招占比。"
                />
              </CardDescription>
              <CardTitle className="text-2xl tabular-nums text-emerald-600 dark:text-emerald-400">
                <AnimatedNumber
                  value={kpi && kpi.uniqueJobs > 0 ? Math.round((kpi.activeJobs * 100) / kpi.uniqueJobs) : null}
                  decimals={0}
                  suffix="%"
                />
              </CardTitle>
            </CardHeader>
            <CardContent className="text-xs text-muted-foreground flex items-center justify-between gap-2 min-w-0">
              <span className="truncate tabular-nums">
                {kpi && kpi.uniqueJobs > 0
                  ? `在招 ${kpi.activeJobs} / ${kpi.uniqueJobs} 岗 · 免登录公开源`
                  : "免登录公开源 · 暂无样本"}
              </span>
            </CardContent>
          </Card>
        ) : (
          <Card className="min-w-0">
            <CardHeader className="pb-1.5">
              <CardDescription className="text-xs flex items-center gap-1.5">
                <span className="truncate">近期活跃 HR</span>
                <InfoTip
                  maxWidth={340}
                  content="统计在线/刚刚/今日/3日/本周活跃的 HR 占比。观测满 1 天后「刚刚/今日活跃」自然降级为 3日/本周活跃，超过 7 天未复扫则视为观测过期；执行「增量快扫」可刷新最新活跃度。"
                />
              </CardDescription>
              <CardTitle
                className={`text-2xl tabular-nums ${
                  kpi?.activeHrRatioPct != null && kpi.activeHrRatioPct >= 60
                    ? "text-emerald-600 dark:text-emerald-400"
                    : kpi?.activeHrRatioPct != null && kpi.activeHrRatioPct >= 35
                    ? "text-blue-600 dark:text-blue-400"
                    : "text-amber-600 dark:text-amber-400"
                }`}
              >
                <AnimatedNumber value={kpi?.activeHrRatioPct} decimals={1} suffix="%" />
              </CardTitle>
            </CardHeader>
            <CardContent className="text-xs text-muted-foreground flex items-center justify-between gap-2 min-w-0">
              <span className="truncate tabular-nums">
                {kpi && kpi.uniqueJobs > 0
                  ? `${kpi.activeHrJobCount} / ${kpi.uniqueJobs} 岗活跃`
                  : "暂无岗位样本"}
              </span>
              {kpi && (kpi.staleHrJobCount ?? 0) > 0 && (
                <Tooltip content="这些岗位上次观测曾活跃但已超 7 天未复扫，建议执行「增量快扫」更新活跃态">
                  <span className="rounded-full bg-amber-500/12 px-1.5 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300 shrink-0 tabular-nums">
                    {kpi.staleHrJobCount} 待复扫
                  </span>
                </Tooltip>
              )}
            </CardContent>
          </Card>
        )}
      </div>
      </div>

      {/* 方案 A：AI 行情速读与议价要点结论卡（平时完全隐身，仅在用户主动点击「AI 解读行情」后展开在 KPI 下方、图表上方） */}
      {aiSummaryOpen && (aiSummaryLoading || aiSummary) && (
        <Card className="min-w-0 overflow-hidden border-teal-500/30 bg-white dark:bg-[#171d29] shadow-sm">
          <CardHeader className="py-3 border-b border-slate-200/70 dark:border-white/10">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="flex flex-wrap items-center gap-2 min-w-0">
                <Wand2 className="h-4 w-4 text-teal-600 dark:text-teal-400 shrink-0" />
                <span className="text-sm font-semibold text-foreground">AI 行情速读与议价要点</span>
              </div>
              <div className="flex items-center gap-1.5 shrink-0">
                {data?.aiSummaryAvailable && (
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    onClick={handleGenerateAiSummary}
                    disabled={aiSummaryLoading || loading || (meta?.uniqueJobCount ?? 0) === 0}
                    className="h-7 px-2.5 text-xs"
                  >
                    <RefreshCw className={`mr-1 h-3 w-3 ${aiSummaryLoading ? "animate-spin" : ""}`} />
                    重新提炼
                  </Button>
                )}
                <button
                  type="button"
                  onClick={() => setAiSummaryOpen(false)}
                  aria-label="收起 AI 解读"
                  className="inline-flex h-7 w-7 items-center justify-center rounded-md text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 hover:text-foreground transition-colors"
                >
                  <X className="h-4 w-4" />
                </button>
              </div>
            </div>
          </CardHeader>
          <CardContent className="py-3.5 space-y-3 text-xs">
            {aiSummaryLoading ? (
              <div className="flex items-center gap-2 rounded-xl border border-teal-500/20 bg-teal-50/40 dark:bg-teal-950/20 px-4 py-5 text-muted-foreground">
                <Loader2 className="h-4 w-4 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
                <span>正在本地脱敏抽样代表性 JD，并结合本地薪资分位提炼趋势与议价要点（约 5–15 秒）...</span>
              </div>
            ) : aiSummary && !aiSummary.success ? (
              <div className="rounded-xl border border-amber-500/30 bg-amber-50/70 dark:bg-amber-950/20 px-3.5 py-3 text-amber-900 dark:text-amber-200 flex flex-wrap items-center justify-between gap-2">
                <span>{aiSummary.message || "暂时无法生成 AI 行情解读"}</span>
                {aiSummary.aiConfigured === false && (
                  <Link href="/env-config" className="font-semibold underline shrink-0">
                    前往配置模型 →
                  </Link>
                )}
              </div>
            ) : aiSummary ? (
              <div className="space-y-3">
                {aiSummary.marketTemperature && (
                  <div className="rounded-xl border border-teal-500/20 bg-teal-50/35 dark:bg-teal-950/15 px-3.5 py-2.5 leading-relaxed text-foreground">
                    <span className="font-semibold text-teal-700 dark:text-teal-300 mr-1.5">市场温度：</span>
                    {aiSummary.marketTemperature}
                  </div>
                )}
                <div className="market-ai-grid">
                  <div className="min-w-0 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.03] p-3 space-y-1.5">
                    <div className="font-semibold text-foreground">JD 高频隐性要求（词典外）</div>
                    <ul className="space-y-1 text-muted-foreground list-disc pl-4 leading-relaxed">
                      {(aiSummary.implicitRequirements || []).map((it, idx) => (
                        <li key={idx}>{it}</li>
                      ))}
                    </ul>
                  </div>
                  <div className="min-w-0 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.03] p-3 space-y-1.5">
                    <div className="font-semibold text-foreground">结合画像的补强与简历突出点</div>
                    <ul className="space-y-1 text-muted-foreground list-disc pl-4 leading-relaxed privacy-mask">
                      {(aiSummary.skillGapAdvice || []).map((it, idx) => (
                        <li key={idx}>{it}</li>
                      ))}
                    </ul>
                  </div>
                  <div className="min-w-0 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.03] p-3 space-y-1.5">
                    <div className="font-semibold text-foreground">本地分位谈薪与议价锚点</div>
                    <ul className="space-y-1 text-muted-foreground list-disc pl-4 leading-relaxed privacy-mask">
                      {(aiSummary.salaryNegotiationTips || []).map((it, idx) => (
                        <li key={idx}>{it}</li>
                      ))}
                    </ul>
                  </div>
                </div>
                <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-muted-foreground px-0.5">
                  <span>{aiSummary.sampleBasedDisclaimer}</span>
                  <span className="tabular-nums shrink-0">
                    抽样 JD {aiSummary.jdAnalyzedCount ?? 0} 份
                    {aiSummary.modelUsed ? ` · ${aiSummary.modelUsed}` : ""}
                    {aiSummary.generatedAt ? ` · ${aiSummary.generatedAt}` : ""}
                  </span>
                </div>
              </div>
            ) : null}
          </CardContent>
        </Card>
      )}

      {/* 2 × 2 核心求职决策大盘（容器查询按右侧主区域宽度响应，单卡严格 min-w-0 overflow-hidden 杜绝窄窗溢出） */}
      <div className="space-y-4">
        <div className="market-chart-grid">
          {/* 左上：职级结构 / 经验年限 / 薪资分布直方图 */}
          <Card className="min-w-0 overflow-hidden flex flex-col">
            <CardHeader className="pb-2 min-w-0">
              <div className="flex flex-wrap items-center justify-between gap-2 min-w-0">
                <CardTitle className="text-base flex items-center gap-1.5 min-w-0">
                  <BarChart3 className="h-4 w-4 shrink-0 text-blue-500" />
                  <span className="truncate">
                    {seniorityView === "experience"
                      ? "经验年限 × 挂牌月薪"
                      : seniorityView === "histogram"
                      ? "挂牌月薪分布直方图"
                      : "职级结构 × 挂牌月薪"}
                  </span>
                  <InfoTip
                    maxWidth={340}
                    content={
                      <div className="space-y-1">
                        <div>
                          {seniorityView === "salary"
                            ? `各推断职级 P25 / 中位数 / P75 挂牌月薪（n=${meta?.salaryValidCount ?? 0}，严禁薪资反推），虚线为你的期望薪资区间。`
                            : seniorityView === "experience"
                            ? `按原生经验要求分组的 P25 / 中位数 / P75 挂牌月薪（n=${meta?.salaryValidCount ?? 0}），零规则推断。`
                            : seniorityView === "histogram"
                            ? `覆盖 <8K 至 50K+ 全行业月薪分布直方图（n=${meta?.salaryValidCount ?? 0}）；绿色柱表示落入你的期望薪资区间。`
                            : `仅依据标题/JD/经验推断（严格不以薪资反推），专家与管理岗分离（n=${meta?.uniqueJobCount ?? 0}）。`}
                        </div>
                        {(seniorityView === "salary" && salaryBySeniorityResult?.hasSmallSample) ||
                        (seniorityView === "experience" && salaryByExperienceResult?.hasSmallSample) ? (
                          <div className="text-slate-300">
                            灰色单柱为小样本档位（n &lt; {SMALL_SAMPLE_MIN}），仅展示中位/均薪，不绘制 P25/P75 四分位。
                          </div>
                        ) : null}
                      </div>
                    }
                  />
                </CardTitle>
                <SegmentedSwitch
                  value={seniorityView}
                  onChange={setSeniorityView}
                  options={[
                    { value: "salary", label: "按职级" },
                    { value: "experience", label: "按经验" },
                    { value: "histogram", label: "薪资分布" },
                    { value: "share", label: "占比" },
                  ]}
                />
              </div>
            </CardHeader>
            <CardContent className="flex-1 flex flex-col gap-3 min-w-0 overflow-hidden">
              {loading && !data ? (
                <EmptyChartBox text="正在计算职级与薪资水位..." />
              ) : seniorityView === "salary" ? (
                salaryBySeniorityResult ? (
                  <LocalChart config={salaryBySeniorityResult.config} pluginData={salaryPluginData} heightClass={topRowChartHeight} />
                ) : (
                  <EmptyChartBox text="当前筛选样本中暂无可解析的挂牌薪资" />
                )
              ) : seniorityView === "experience" ? (
                salaryByExperienceResult ? (
                  <LocalChart config={salaryByExperienceResult.config} pluginData={salaryPluginData} heightClass={topRowChartHeight} />
                ) : (
                  <EmptyChartBox text="当前筛选样本中暂无可解析的经验与挂牌薪资" />
                )
              ) : seniorityView === "histogram" ? (
                salaryHistogramConfig ? (
                  <>
                    <LocalChart config={salaryHistogramConfig} heightClass={topRowChartHeight} />
                    {!privacyMode && (kpi?.expectedSalaryMinK != null || kpi?.expectedSalaryMaxK != null) && (
                      <div className="flex flex-wrap items-center justify-between gap-2 text-[11px] text-muted-foreground">
                        <span className="inline-flex items-center gap-1.5">
                          <span className="h-2.5 w-2.5 rounded-sm bg-emerald-500 inline-block shrink-0" />
                          绿柱与你的期望区间有重叠（{kpi?.expectedSalaryMinK ?? "?"}~{kpi?.expectedSalaryMaxK ?? "?"}K）
                        </span>
                        <span className="tabular-nums">有效样本 n={meta?.salaryValidCount ?? 0}</span>
                      </div>
                    )}
                  </>
                ) : (
                  <EmptyChartBox text="当前筛选样本中暂无可解析的挂牌薪资" />
                )
              ) : seniorityDoughnutConfig ? (
                <>
                  <LocalChart config={seniorityDoughnutConfig} heightClass="h-52" />
                  <div className="mt-auto grid grid-cols-2 sm:grid-cols-3 gap-2">
                    {data!.seniorityStats.map((s) => (
                      <div
                        key={s.tierCode}
                        className="rounded-lg border border-slate-200/80 dark:border-white/10 px-2.5 py-1.5 text-xs flex items-center justify-between gap-1 min-w-0"
                      >
                        <span className="truncate text-muted-foreground">{s.tierLabel}</span>
                        <span className="font-semibold tabular-nums shrink-0">{s.sharePct}%</span>
                      </div>
                    ))}
                  </div>
                </>
              ) : (
                <EmptyChartBox text="当前筛选条件下暂无岗位样本" />
              )}
            </CardContent>
          </Card>

          {/* 右上：JD 技能需求 × 薪资 TOP20 */}
          <Card className="min-w-0 overflow-hidden flex flex-col">
            <CardHeader className="pb-2 min-w-0">
              <div className="flex flex-wrap items-center justify-between gap-2 min-w-0">
                <CardTitle className="text-base flex items-center gap-1.5 min-w-0">
                  <Sparkles className="h-4 w-4 shrink-0 text-emerald-500" />
                  <span className="truncate">JD 技能需求 TOP20</span>
                  <InfoTip
                    label="技能柱状图图例与样本口径"
                    content={
                      <div className="space-y-1">
                        <div className="flex items-center gap-1.5">
                          <span className="h-2.5 w-2.5 rounded-sm bg-emerald-400 inline-block" /> 绿色：你的核心技能
                        </div>
                        <div className="flex items-center gap-1.5">
                          <span className="h-2.5 w-2.5 rounded-sm bg-cyan-400 inline-block" /> 青色：你的加分技能
                        </div>
                        <div className="flex items-center gap-1.5">
                          <span className="h-2.5 w-2.5 rounded-sm bg-amber-400 inline-block" /> 琥珀色：市场高频待补齐技能
                        </div>
                        <div className="text-slate-300 pt-0.5">
                          可切换「按出现率（市场刚需）」或「按均薪（薪资溢价）」排序；含完整 JD 有效样本：n={meta?.jdValidCount ?? 0}
                        </div>
                      </div>
                    }
                  />
                </CardTitle>
                <div className="flex items-center gap-1.5 shrink-0">
                  <Tooltip content="查看、编辑或停用行业技能词条与同义简称，或从已采 JD 发现本行业新词">
                    <Link
                      href={skillCatalogHref}
                      className="inline-flex items-center gap-1 rounded-full border border-slate-200 dark:border-white/15 bg-slate-50/80 dark:bg-white/[0.04] px-2.5 py-1 text-[11px] font-medium text-slate-600 dark:text-slate-300 hover:border-teal-500/40 hover:text-teal-700 dark:hover:text-teal-300 transition-colors"
                    >
                      <BookOpen className="h-3 w-3" />
                      <span>行业词库</span>
                    </Link>
                  </Tooltip>
                  <SegmentedSwitch
                    value={skillSortMode}
                    onChange={setSkillSortMode}
                    options={[
                      { value: "coverage", label: "按出现率", title: "按 JD 出现率排序（市场刚需）" },
                      { value: "salary", label: "按均薪", title: "按挂牌均薪排序（薪资溢价）" },
                    ]}
                  />
                </div>
              </div>
            </CardHeader>
            <CardContent className="flex-1 flex flex-col gap-2.5 min-w-0 overflow-hidden">
              {skillCategories.length >= 2 && (
                <div className="flex flex-wrap items-center gap-1 text-[11px] min-w-0">
                  <button
                    type="button"
                    onClick={() => setSkillCategoryFilter("ALL")}
                    className={`rounded-full px-2 py-0.5 font-medium border transition-colors ${
                      skillCategoryFilter === "ALL"
                        ? "border-teal-600 bg-teal-600 text-white"
                        : "border-slate-200 dark:border-white/15 bg-slate-50/80 dark:bg-white/5 text-muted-foreground hover:text-foreground"
                    }`}
                  >
                    全部
                  </button>
                  {skillCategories.map((cat) => (
                    <button
                      key={cat.code}
                      type="button"
                      onClick={() => setSkillCategoryFilter(cat.code)}
                      className={`rounded-full px-2 py-0.5 font-medium border transition-colors tabular-nums ${
                        skillCategoryFilter === cat.code
                          ? "border-teal-600 bg-teal-600 text-white"
                          : "border-slate-200 dark:border-white/15 bg-slate-50/80 dark:bg-white/5 text-muted-foreground hover:text-foreground"
                      }`}
                    >
                      {cat.label} ({cat.count})
                    </button>
                  ))}
                </div>
              )}
              {loading && !data ? (
                <EmptyChartBox text="正在统计跨行业 JD 技能与薪资溢价..." />
              ) : topSkillsConfig ? (
                <LocalChart
                  config={topSkillsConfig}
                  pluginData={topSkillsPluginData}
                  heightClass={topRowChartHeight}
                />
              ) : (
                <div className="flex flex-1 flex-col items-center justify-center gap-2 py-8 text-center">
                  <p className="text-xs text-muted-foreground">当前样本暂无可解析的 JD 技能词</p>
                  <Link
                    href={skillDiscoverHref}
                    className="inline-flex items-center gap-1 rounded-full border border-teal-500/35 bg-teal-500/10 px-3 py-1 text-xs font-medium text-teal-700 dark:text-teal-300 hover:bg-teal-500/15 transition-colors"
                  >
                    <Sparkles className="h-3.5 w-3.5" />
                    去行业词库发现本行业新词
                  </Link>
                </div>
              )}
            </CardContent>
          </Card>
        </div>

        <div className="market-chart-grid">
          {/* 左下：区域/商圈岗位密度 × 均薪（可切公司规模 / 行业融资） */}
          <Card className="min-w-0 overflow-hidden flex flex-col">
            <CardHeader className="pb-2 min-w-0">
              <div className="flex flex-wrap items-center justify-between gap-2 min-w-0">
                <CardTitle className="text-base flex items-center gap-1.5 min-w-0">
                  <MapPin className="h-4 w-4 shrink-0 text-indigo-500" />
                  <span className="truncate">
                    {geoView === "district"
                      ? "区域/商圈密度 × 均薪"
                      : geoView === "scale"
                      ? "公司规模 × 挂牌均薪"
                      : "行业 TOP8 × 融资结构"}
                  </span>
                  <InfoTip
                    content={
                      geoView === "district"
                        ? "绿色 ★ 标示你在「求职岗位」中设置的偏好通勤区，右侧标注该区挂牌均薪。"
                        : geoView === "scale"
                        ? "对比不同体量公司的岗位供给与平均挂牌月薪，判断大厂/中厂/小团队水位。"
                        : onNavigateToJobs
                        ? "识别目标岗位集中在上市公司、成熟融资期还是早期团队；点击柱形可直接查看该行业岗位。"
                        : "识别目标岗位集中在上市公司、成熟融资期（C/D轮+）还是早期团队。"
                    }
                  />
                </CardTitle>
                <SegmentedSwitch
                  value={geoView}
                  onChange={setGeoView}
                  options={[
                    { value: "district", label: "商圈" },
                    { value: "scale", label: "规模" },
                    { value: "industry", label: "行业×融资" },
                  ]}
                />
              </div>
            </CardHeader>
            <CardContent className="flex-1 flex flex-col min-w-0 overflow-hidden">
              {loading && !data ? (
                <EmptyChartBox text="正在聚合区域与公司画像..." />
              ) : geoView === "district" ? (
                districtConfig ? (
                  <LocalChart config={districtConfig} pluginData={districtPluginData} heightClass="h-72" />
                ) : (
                  <EmptyChartBox text="当前筛选条件下暂无区域分布样本" />
                )
              ) : geoView === "scale" ? (
                companyScaleConfig ? (
                  <LocalChart config={companyScaleConfig} pluginData={companyScalePluginData} heightClass="h-72" />
                ) : (
                  <EmptyChartBox text="当前筛选条件下暂无公司规模样本" />
                )
              ) : industryFinancingConfig ? (
                <LocalChart config={industryFinancingConfig} heightClass="h-72" />
              ) : (
                <EmptyChartBox text="当前筛选条件下暂无行业分布样本" />
              )}
            </CardContent>
          </Card>

          {/* 右下：当前高活跃招聘公司 TOP10（点击直达岗位列表） */}
          <Card className="min-w-0 overflow-hidden flex flex-col">
            <CardHeader className="pb-2 min-w-0">
              <div className="flex flex-wrap items-center justify-between gap-2 min-w-0">
                <CardTitle className="text-base flex items-center gap-1.5 min-w-0">
                  <Building2 className="h-4 w-4 shrink-0 text-teal-500" />
                  <span className="truncate">高活跃招聘公司 TOP10</span>
                  <InfoTip content="仅统计当前有效在招岗数、挂牌均薪与活跃 HR 占比；点击任意公司可直接跳至「岗位列表」筛选查看。" />
                </CardTitle>
                <span className="shrink-0 whitespace-nowrap text-[11px] rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-muted-foreground tabular-nums">
                  在招 n={meta?.activeJobCount ?? 0}
                </span>
              </div>
            </CardHeader>
            <CardContent className="flex-1 flex flex-col min-w-0 overflow-hidden">
              {loading && !data ? (
                <EmptyChartBox text="正在统计活跃公司..." />
              ) : data && data.topActiveCompanies.length > 0 ? (
                <div className="space-y-2 max-h-72 overflow-y-auto pr-1">
                  {data.topActiveCompanies.map((comp, idx) => {
                    const maxJobs = Math.max(1, data.topActiveCompanies[0].activeJobCount)
                    const barWidth = Math.max(8, Math.round((comp.activeJobCount / maxJobs) * 100))
                    return (
                      <button
                        key={comp.companyName}
                        type="button"
                        onClick={() => onNavigateToJobs?.({ keyword: comp.companyName, grades: [] })}
                        className="zeqi-row-reveal group w-full text-left rounded-lg border border-slate-200/80 dark:border-white/10 px-3 py-2 space-y-1.5 transition-colors hover:border-teal-500/60 hover:bg-teal-500/5 cursor-pointer"
                      >
                        <div className="flex items-center justify-between gap-2 text-xs min-w-0">
                          <div className="flex items-center gap-2 min-w-0">
                            <span className="inline-flex h-5 w-5 shrink-0 items-center justify-center rounded bg-teal-500/15 text-teal-700 dark:text-teal-300 font-bold text-[11px]">
                              {idx + 1}
                            </span>
                            <Tooltip content={comp.companyName}>
                              <span className="font-semibold truncate group-hover:text-teal-700 dark:group-hover:text-teal-300">
                                {comp.companyName}
                              </span>
                            </Tooltip>
                            <span className="text-[11px] text-muted-foreground truncate hidden sm:inline">
                              {comp.industry} · {comp.financingStage}
                            </span>
                          </div>
                          <div className="flex items-center gap-2 shrink-0 tabular-nums">
                            <span className="font-semibold text-teal-700 dark:text-teal-300">
                              {comp.activeJobCount} 岗
                            </span>
                            <span className="text-muted-foreground">
                              {comp.avgSalaryMedianK != null ? `均 ${comp.avgSalaryMedianK}K` : "面议"}
                            </span>
                            <span className="rounded bg-blue-500/10 text-blue-700 dark:text-blue-300 px-1.5 py-0.5 text-[10px]">
                              活跃HR {comp.activeHrRatioPct}%
                            </span>
                            {onNavigateToJobs && (
                              <ArrowRight className="h-3.5 w-3.5 text-muted-foreground opacity-50 group-hover:opacity-100 group-hover:translate-x-0.5 transition-all" />
                            )}
                          </div>
                        </div>
                        <div className="h-1.5 w-full rounded-full bg-slate-100 dark:bg-white/10 overflow-hidden">
                          <div
                            className="zeqi-bar-fill h-full rounded-full bg-gradient-to-r from-teal-500 to-emerald-500"
                            style={{ "--bar-w": `${barWidth}%` } as CSSProperties}
                          />
                        </div>
                      </button>
                    )
                  })}
                </div>
              ) : (
                <EmptyChartBox text="当前筛选条件下暂无有效在招公司样本" />
              )}
            </CardContent>
          </Card>
        </div>
      </div>

      {/* 独立宽幅一行：岗位商圈地理分布图（紧接核心图表，节奏连续不被打断） */}
      <BossJobMapCard
        platform={platform}
        geoMap={data?.geoMap ?? null}
        activeLocationFilter={filters.location}
        loading={loading}
        onGeoBackfilled={() => {
          lastPayloadTextRef.current = null
          setGeoRefreshTick((tick) => tick + 1)
        }}
        onOpenJobDetail={onOpenJobDetail}
        onNavigateToJobs={onNavigateToJobs}
      />

      {windowDays > 0 && onNavigateToJobs && (
        <p className="text-xs text-muted-foreground">从图表跳转会查看列表的全部时间，保留行业等筛选及关闭／忽略范围。</p>
      )}

      {/* 岗位新鲜度生命周期结构 × 近期复扫条件异动动态 */}
      {data?.vacancyLifecycle && (
        <Card className="min-w-0 overflow-hidden">
          <CardHeader className="pb-2.5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <CardTitle className="text-base flex items-center gap-1.5">
                <Sparkles className="h-4 w-4 text-emerald-500" />
                <span>岗位新鲜度生命周期 & 复扫条件异动</span>
                <InfoTip
                  maxWidth={340}
                  content="交叉空置天数与 HR 活跃度区分「增量新岗 / 基线追踪 / 长挂待甄别 / 疑似僵尸」，并追踪复扫捕获的涨薪与门槛放宽信号；点击右侧任意异动可直达 JD 抽屉。"
                />
              </CardTitle>
              <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
                {data.vacancyLifecycle.closedJobCount > 0 && (
                  <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2.5 py-0.5 text-muted-foreground tabular-nums">
                    已停招 {data.vacancyLifecycle.closedJobCount} 岗
                    {data.vacancyLifecycle.avgClosedVacancyDays != null
                      ? ` · 平均挂牌 ${data.vacancyLifecycle.avgClosedVacancyDays} 天`
                      : ""}
                  </span>
                )}
                <span className="rounded-full bg-emerald-500/12 px-2.5 py-0.5 font-medium text-emerald-700 dark:text-emerald-300 tabular-nums">
                  近30天异动 {data.vacancyLifecycle.recentChangeCount} 条
                </span>
              </div>
            </div>
          </CardHeader>
          <CardContent className="pt-0">
            <div className="grid grid-cols-1 lg:grid-cols-12 gap-4">
              {/* 左：新鲜度生命周期结构 */}
              <div className="lg:col-span-5 min-w-0 space-y-2">
                <div className="text-xs font-semibold text-muted-foreground">当前样本新鲜度分布</div>
                <div className="space-y-1.5">
                  {(() => {
                    const rows = data.vacancyLifecycle.stageBreakdown || []
                    const total = Math.max(1, rows.reduce((s, r) => s + r.count, 0))
                    const barColorFor = (name: string) => {
                      if (name.includes("新出热岗")) return "bg-emerald-500"
                      if (name.includes("近期新岗")) return "bg-sky-500"
                      if (name.includes("基线追踪")) return "bg-indigo-400"
                      if (name.includes("长挂待甄别")) return "bg-amber-500"
                      if (name.includes("疑似僵尸")) return "bg-rose-500"
                      if (name.includes("已停招")) return "bg-slate-400"
                      return "bg-blue-500"
                    }
                    return rows.map((r) => {
                      const pct = Math.round((r.count * 100) / total)
                      return (
                        <div key={r.name} className="space-y-0.5 text-xs">
                          <div className="flex items-center justify-between gap-2">
                            <span className="text-foreground/90 truncate">{r.name}</span>
                            <span className="tabular-nums text-muted-foreground shrink-0">
                              <strong className="text-foreground">{r.count}</strong> 岗 ({pct}%)
                            </span>
                          </div>
                          <div className="h-1.5 w-full rounded-full bg-slate-100 dark:bg-white/10 overflow-hidden">
                            <div
                              className={`h-full rounded-full transition-all ${barColorFor(r.name)}`}
                              style={{ width: `${r.count > 0 ? Math.max(4, pct) : 0}%` }}
                            />
                          </div>
                        </div>
                      )
                    })
                  })()}
                </div>
              </div>

              {/* 右：近期复扫条件异动流 */}
              <div className="lg:col-span-7 min-w-0 space-y-2">
                <div className="flex items-center justify-between gap-2 text-xs">
                  <span className="font-semibold text-muted-foreground">近期招聘条件异动</span>
                  {data.vacancyLifecycle.changeTypeCounts.length > 0 && (
                    <div className="flex flex-wrap gap-1">
                      {data.vacancyLifecycle.changeTypeCounts.slice(0, 4).map((c) => (
                        <span
                          key={c.name}
                          className="rounded bg-slate-100 dark:bg-white/10 px-1.5 py-0.5 text-[10.5px] text-muted-foreground"
                        >
                          {c.name} {c.count}
                        </span>
                      ))}
                    </div>
                  )}
                </div>
                {data.vacancyLifecycle.recentChanges.length === 0 ? (
                  <div className="rounded-xl border border-dashed border-slate-200 dark:border-white/15 px-4 py-8 text-center text-xs text-muted-foreground space-y-1">
                    <div className="font-medium text-foreground/80">暂无跨轮复扫条件异动记录</div>
                    <div>
                      多次执行「增量快扫」或开启定时监控后，系统将自动以低风控两级复扫捕获涨薪、放宽学历/经验门槛、JD 实质改写及停招周期。
                    </div>
                  </div>
                ) : (
                  <div className="max-h-[210px] overflow-y-auto divide-y divide-slate-100 dark:divide-white/10 rounded-xl border border-slate-200/80 dark:border-white/10">
                    {data.vacancyLifecycle.recentChanges.map((ch, idx) => {
                      const badgeCls =
                        ch.changeType === "SALARY_UP" || ch.changeType === "REQ_RELAXED"
                          ? "bg-emerald-500/15 text-emerald-700 dark:text-emerald-300"
                          : ch.changeType === "SALARY_DOWN" || ch.changeType === "CLOSED"
                          ? "bg-rose-500/15 text-rose-700 dark:text-rose-300"
                          : ch.changeType === "REOPENED" || ch.changeType === "HR_WARMED"
                          ? "bg-sky-500/15 text-sky-700 dark:text-sky-300"
                          : "bg-violet-500/15 text-violet-700 dark:text-violet-300"
                      return (
                        <button
                          key={`${ch.platform ?? platform}-${ch.id ?? idx}-${ch.detectedAt}`}
                          type="button"
                          onClick={() => {
                            if (ch.sourceRowId && onOpenJobDetail) {
                              const pf = ch.platform
                                ? normalizePlatformId(ch.platform)
                                : platform === "all"
                                ? "boss"
                                : platform
                              onOpenJobDetail(ch.sourceRowId, pf)
                            }
                          }}
                          className="w-full text-left px-3 py-2 text-xs hover:bg-slate-50/90 dark:hover:bg-white/5 transition-colors flex items-start justify-between gap-2"
                        >
                          <div className="min-w-0 space-y-0.5">
                            <div className="flex flex-wrap items-center gap-1.5">
                              {meta?.crossPlatform && ch.platform && (
                                <span className={`rounded border px-1 py-0.2 text-[9.5px] font-medium shrink-0 ${getPlatformDescriptor(ch.platform).badgeClassName}`}>
                                  {getPlatformDescriptor(ch.platform).shortLabel}
                                </span>
                              )}
                              <span className={`rounded px-1.5 py-0.2 text-[10px] font-semibold shrink-0 ${badgeCls}`}>
                                {ch.changeLabel || ch.changeType}
                              </span>
                              <span className="font-semibold text-foreground truncate">{ch.jobName || "-"}</span>
                              <span className="text-muted-foreground truncate">· {ch.companyName || "-"}</span>
                            </div>
                            <div className="text-[11px] text-muted-foreground truncate">{ch.summary}</div>
                          </div>
                          <span className="text-[10.5px] text-muted-foreground tabular-nums shrink-0">
                            {ch.detectedAt ? ch.detectedAt.slice(5, 16).replace("T", " ") : ""}
                          </span>
                        </button>
                      )
                    })}
                  </div>
                )}
              </div>
            </div>
          </CardContent>
        </Card>
      )}

      {/* 底部折叠抽屉：更多观测趋势与基础分布（默认收起，保持主大盘聚焦 2×2） */}
      <Card className="min-w-0 overflow-hidden">
        <CardHeader className="py-3">
          <div className="w-full flex items-center justify-between gap-2">
            <button
              type="button"
              onClick={() => setShowMoreCharts((v) => !v)}
              aria-expanded={showMoreCharts}
              className="flex-1 flex items-center gap-2 text-left"
            >
              <span className="text-sm font-semibold">更多观测趋势与基础分布</span>
              <span className="text-[11px] text-muted-foreground tabular-nums">
                6 张副图 · n={meta?.uniqueJobCount ?? 0}
              </span>
              <ChevronDown
                aria-hidden="true"
                className={`ml-auto h-4 w-4 shrink-0 text-muted-foreground transition-transform ${showMoreCharts ? "rotate-180" : ""}`}
              />
            </button>
            <InfoTip
              label="更多观测趋势图表说明"
              maxWidth={340}
              content={`包含：新增趋势 / 观测时长 / 评分等级 / 投递状态 / 薪资桶 / 学历。与上方大盘共享完全一致的去重筛选样本（n=${meta?.uniqueJobCount ?? 0}，有效观测 n=${meta?.observedValidCount ?? 0}）。`}
            />
          </div>
        </CardHeader>
        {showMoreCharts && (
          <CardContent className="pt-2">
            <div className="market-chart-grid">
              <div className="min-w-0 overflow-hidden space-y-1.5">
                <div className="text-xs font-semibold text-muted-foreground">每日首次发现趋势（最近 30 个有记录日期）</div>
                {dailyTrendConfig ? <LocalChart config={dailyTrendConfig} heightClass="h-52" /> : <EmptyChartBox text="暂无发现日期记录" />}
              </div>
              <div className="min-w-0 overflow-hidden space-y-1.5">
                <div className="text-xs font-semibold text-muted-foreground flex items-center justify-between gap-2">
                  <span className="truncate">持续观测时长分布（长期挂牌≥30天：{kpi?.longStandingCount ?? 0} 岗）</span>
                  <span className="shrink-0">有效观测 n={meta?.observedValidCount ?? 0}</span>
                </div>
                {obsDurationConfig ? (
                  <LocalChart config={obsDurationConfig} heightClass="h-52" />
                ) : (
                  <div className="h-52 flex items-center justify-center rounded-xl border border-dashed border-slate-200 dark:border-white/10 text-xs text-muted-foreground px-4 text-center">
                    尚无具备真实监控观测记录的样本（待定时监控多轮扫描积累；历史数据绝不以 updated_at 充数）
                  </div>
                )}
              </div>
              <div className="min-w-0 overflow-hidden space-y-1.5">
                <div className="text-xs font-semibold text-muted-foreground">S / A / B / C / D 预筛评分等级分布</div>
                {gradeBarConfig ? <LocalChart config={gradeBarConfig} heightClass="h-52" /> : <EmptyChartBox text="暂无评分数据，请先进入岗位列表生成" />}
              </div>
              <div className="min-w-0 overflow-hidden space-y-1.5">
                <div className="text-xs font-semibold text-muted-foreground">投递状态分布</div>
                {deliveryPieConfig ? <LocalChart config={deliveryPieConfig} heightClass="h-52" /> : <EmptyChartBox text="暂无数据" />}
              </div>
              <div className="min-w-0 overflow-hidden space-y-1.5">
                <div className="text-xs font-semibold text-muted-foreground">薪资区间桶分布 (n={meta?.salaryValidCount ?? 0})</div>
                {salaryBucketConfig ? <LocalChart config={salaryBucketConfig} heightClass="h-52" /> : <EmptyChartBox text="暂无有效薪资样本" />}
              </div>
              <div className="min-w-0 overflow-hidden space-y-1.5">
                <div className="text-xs font-semibold text-muted-foreground">学历要求分布</div>
                {degreeBarConfig ? <LocalChart config={degreeBarConfig} heightClass="h-52" /> : <EmptyChartBox text="暂无数据" />}
              </div>
            </div>
          </CardContent>
        )}
      </Card>

      {/* 底部口径脚注：不抢占首屏高度，完整保留样本口径与时间跨度 */}
      <div className="flex flex-wrap items-center justify-between gap-2 px-1 pt-0.5 text-[11.5px] text-muted-foreground">
        <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
          <span>
            统计口径：<strong className="text-foreground/85 font-medium">{meta?.sourceLabel || "Boss 挂牌去重样本"}</strong>
          </span>
          <span>·</span>
          <span>去重 <strong className="text-foreground/85">{meta?.uniqueJobCount ?? 0}</strong> 岗</span>
          <span>·</span>
          <span>有效薪资 <strong className="text-foreground/85">{meta?.salaryValidCount ?? 0}</strong></span>
          <span>·</span>
          <span>含 JD <strong className="text-foreground/85">{meta?.jdValidCount ?? 0}</strong></span>
          <span>·</span>
          <span>有效观测 <strong className="text-foreground/85">{meta?.observedValidCount ?? 0}</strong></span>
          {meta && meta.rawMatchedRows > meta.uniqueJobCount && (
            <span>（已去重 {meta.rawMatchedRows - meta.uniqueJobCount} 条重复行）</span>
          )}
          {meta && !meta.includeFiltered && (meta.excludedFilteredCount ?? 0) > 0 && (
            <>
              <span>·</span>
              <span className="inline-flex items-center gap-1">
                <span>已自动排除 {meta.excludedFilteredCount} 条「已过滤」噪音岗</span>
                {onToggleIncludeFiltered && (
                  <button
                    type="button"
                    onClick={onToggleIncludeFiltered}
                    className="text-blue-600 dark:text-blue-400 hover:underline font-medium"
                  >
                    纳入查看
                  </button>
                )}
              </span>
            </>
          )}
          {meta && meta.includeFiltered && (kpi?.filteredJobs ?? 0) > 0 && (
            <>
              <span>·</span>
              <span className="inline-flex items-center gap-1">
                <span>已纳入 {kpi?.filteredJobs} 条「已过滤」岗</span>
                {onToggleIncludeFiltered && (
                  <button
                    type="button"
                    onClick={onToggleIncludeFiltered}
                    className="text-blue-600 dark:text-blue-400 hover:underline font-medium"
                  >
                    排除过滤岗
                  </button>
                )}
              </span>
            </>
          )}
        </div>
        <div className="tabular-nums">
          时间跨度：{meta ? `${meta.windowStart} ~ ${meta.windowEnd}` : "-"}
        </div>
      </div>
    </div>
  )
})

export default MarketInsightsPanel
