'use client'

import { useEffect, useMemo, useRef, useState } from 'react'
import Link from 'next/link'
import { useRouter } from 'next/navigation'
import {
  Save,
  ShieldAlert,
  UserCheck,
  Filter,
  X,
  AlertCircle,
  CheckCircle2,
  Star,
  ChevronDown,
  ShieldCheck,
  FileText,
  ArrowRight,
  MessageSquare,
  Loader2,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Textarea } from '@/components/ui/textarea'
import { InfoTip, Tooltip } from '@/components/ui/tooltip'
import { ConfirmDialog } from '@/components/ui/confirm-dialog'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import { FloatingTabBar, FloatingTopBar, floatingTabButtonClass } from '@/app/components/FloatingTopBar'
import { JobIntentBrandIcon } from '@/app/components/PageBrandIcons'
import { SearchableCitySelect, SearchableDistrictSelect } from '@/app/components/CityDistrictPicker'
import { CommuteOriginField } from '@/app/components/CommuteOriginField'
import { API_BASE } from '@/lib/api'
import { getPlatformDescriptor, normalizePlatformId, type PlatformId } from '@/lib/platforms'
import { createSSEWithBackoff } from '@/lib/sse'
import { isImeSafeEnter } from '@/lib/utils'
import ResumeParseReviewModal, { AppliedResumeChanges } from './components/ResumeParseReviewModal'
import ResumeSanitizePreviewModal, { SanitizePreviewTarget } from './components/ResumeSanitizePreviewModal'
import { ResumeReviewPayload, ResumeSummary } from './components/resume-types'
import JobTrackSwitcherBar from './components/JobTrackSwitcherBar'
import CreateJobTrackModal, { type CreateJobTrackPayload } from './components/CreateJobTrackModal'
import TrackBindingBar, { type TrackMetaDraft } from './components/TrackBindingBar'
import PersonalBaselineCard, { type SavePersonalBaselinePayload } from './components/PersonalBaselineCard'
import FeedbackInsightsCard, { type FeedbackTuningSuggestion } from './components/FeedbackInsightsCard'
import {
  INDUSTRY_SKILL_GROUPS,
  type IndustryTrackPreset,
  type JobTrack,
} from './components/job-track-types'

type DimensionMeta = {
  key: string
  label: string
  axis: 'SUBJECTIVE' | 'OBJECTIVE'
  description: string
  preScreenSupported: boolean
}

type PresetDefinition = {
  code: string
  name: string
  description: string
  subjectiveRatio: number
  stars: Record<string, number>
  weights: Record<string, number>
}

type HardVetoRules = {
  vetoBlacklist: boolean
  vetoOutsource: boolean
  vetoHeadhunter: boolean
  vetoBelowFloorSalary: boolean
  vetoSingleRest: boolean
  vetoDegreeMismatch?: boolean
}

type PreferenceProfile = {
  id?: number
  presetMode: string
  profileInputHash?: string
  targetRoles: string[]
  targetLevel?: string
  targetLevels: string[]
  coreSkills: string[]
  bonusSkills: string[]
  resumeText: string
  expectedSalaryMinK: number | null
  expectedSalaryMaxK: number | null
  hardFloorSalaryK: number | null
  homeCity: string
  preferredDistricts: string[]
  remotePreference: string
  subjectiveRatio: number
  dimensionStars: Record<string, number>
  weights: Record<string, number>
  hardVetoRules: HardVetoRules
  unseenWarnDays: number
  unseenDemoteDays: number
  syncWithBossConfig: boolean
  preferredIndustries: string[]
  preferredScales: string[]
  preferredStages: string[]
  preferredDegrees: string[]
  preferredExperiences: string[]
  jobType: string
  filterDeadHr: boolean
  userDegree: string
  excludeKeywords: string[]
  activeResumeId?: number | null
  greetingIntroduce: string
  updatedAt?: string
}

type OptionCatalog = {
  cities: string[]
  districts: string[]
  industries: string[]
  degrees: string[]
  scales: string[]
  stages: string[]
  experiences: string[]
  jobTypes: string[]
}

type PreferenceDataResponse = {
  profile?: PreferenceProfile | null
  presets?: PresetDefinition[]
  industryPresets?: IndustryTrackPreset[]
  dimensions?: DimensionMeta[]
  resumes?: ResumeSummary[]
  options?: Partial<OptionCatalog> | null
}

const LEVEL_OPTIONS = [
  { value: 'JUNIOR', label: '基层 / 初级', hint: '0-3年' },
  { value: 'MID', label: '中层 / 骨干', hint: '3-5年' },
  { value: 'SENIOR', label: '高级 / 资深', hint: '5-10年' },
  { value: 'STAFF_EXPERT', label: '架构 / 专家', hint: '技术攻坚' },
  { value: 'MANAGER', label: '管理岗', hint: '经理/总监' },
]

const REMOTE_OPTIONS = [
  { value: 'ANY', label: '不限' },
  { value: 'PREFER_REMOTE', label: '优先远程/混合' },
  { value: 'ONSITE_ONLY', label: '仅线下到岗' },
]

const QUICK_EXCLUDE_KEYWORDS = [
  '外包', '驻场', '电销', '客服', '销售', '纯运维', '出差', '传统ERP', '劳务派遣',
  '培训贷', '付费培训', '招转培', '无底薪',
]

const TABS = [
  { id: 'profile' as const, title: '方向与技能', icon: UserCheck },
  { id: 'filters' as const, title: '薪资与筛选', icon: Filter },
  { id: 'weights' as const, title: '评分权重', icon: Star },
  { id: 'redlines' as const, title: '避坑与红线', icon: ShieldAlert },
]

type TabId = (typeof TABS)[number]['id']

type TierCopy = { label: string; tip: string }

const DEFAULT_STAR_TIERS: readonly [TierCopy, TierCopy, TierCopy, TierCopy, TierCopy] = [
  { label: '不计权', tip: '0★：该维度不参与总分加权' },
  { label: '顺带参考', tip: '1-3★ 低权重：仅作轻微加减分参考' },
  { label: '正常关注', tip: '4-6★ 均衡权重：按常规比例参与综合评分' },
  { label: '重点看重', tip: '7-8★ 高权重：表现优劣会明显影响排名' },
  { label: '核心决胜', tip: '9-10★ 最高权重：该维度将主导岗位排序' },
]

const DIMENSION_STAR_TIERS: Record<string, readonly [TierCopy, TierCopy, TierCopy, TierCopy, TierCopy]> = {
  role_skill_fit: [
    { label: '不计权', tip: '0★：技能与职级匹配度不参与总分加权' },
    { label: '接受跨行', tip: '1-3★ 低权重：允许跨方向或转岗尝试，不强求技能全命中' },
    { label: '基本对口', tip: '4-6★ 均衡权重：核心方向与门槛大致契合即可' },
    { label: '高度对口', tip: '7-8★ 高权重：优先推荐主技术栈/岗位高度重合的岗位' },
    { label: '严卡对口', tip: '9-10★ 最高权重：方向或核心技能不契合时将明显拉低总分' },
  ],
  personal_growth_fit: [
    { label: '不计权', tip: '0★：履历增值与跳槽溢价不参与总分加权' },
    { label: '务实即可', tip: '1-3★ 低权重：不过度追求大厂背书或高阶头衔' },
    { label: '稳步积累', tip: '4-6★ 均衡权重：兼顾当前落地与下一跳履历积累' },
    { label: '追求跃迁', tip: '7-8★ 高权重：偏爱带队、架构演进或核心业务跃迁机会' },
    { label: '强求镀金', tip: '9-10★ 最高权重：把简历含金量与成长溢价放在最高优先级' },
  ],
  salary_fit: [
    { label: '不计权', tip: '0★：薪资区间不参与总分加权（仍受硬底薪红线约束）' },
    { label: '适当放宽', tip: '1-3★ 低权重：若岗位其他方面够好，薪资可适当低于期望' },
    { label: '落入区间', tip: '4-6★ 均衡权重：挂牌薪资落在期望区间内即可拿到良好评分' },
    { label: '优先高薪', tip: '7-8★ 高权重：显著倾向期望区间中上沿或更高薪资岗位' },
    { label: '严卡达标', tip: '9-10★ 最高权重：薪资未达期望或宽幅虚高将大幅拉低总分' },
  ],
  location_fit: [
    { label: '不计权', tip: '0★：办公城市与商圈不参与总分加权' },
    { label: '接受远途', tip: '1-3★ 低权重：跨区、较长通勤或异地机会也愿意纳入考虑' },
    { label: '同城优先', tip: '4-6★ 均衡权重：以目标城市为主，具体商圈保留弹性' },
    { label: '看重通勤', tip: '7-8★ 高权重：明显优先意向商圈或支持远程/混合办公的岗位' },
    { label: '严卡商圈', tip: '9-10★ 最高权重：偏离意向城市/商圈时将显著降低推荐排位' },
  ],
  welfare_fit: [
    { label: '不计权', tip: '0★：作息与福利体验不参与总分加权' },
    { label: '可抗强度', tip: '1-3★ 低权重：对加班或强度容忍度高，以机会本身优先' },
    { label: '常规作息', tip: '4-6★ 均衡权重：偏好双休与正规五险一金等基础保障' },
    { label: '看重双休', tip: '7-8★ 高权重：明显加分双休/弹性，并对大小周/高强度降权' },
    { label: 'WLB优先', tip: '9-10★ 最高权重：强推双休弹性与高福利岗位，加班信号重度降权' },
  ],
  role_coreness: [
    { label: '不计权', tip: '0★：岗位核心度与话语权不参与总分加权' },
    { label: '边缘也可', tip: '1-3★ 低权重：支撑性或外围业务岗位同样可以接受' },
    { label: '常规业务', tip: '4-6★ 均衡权重：正常主营业务团队即可，不强求高阶直招' },
    { label: '偏向核心', tip: '7-8★ 高权重：优先核心业务线、负责人直招与同社高薪位岗位' },
    { label: '主攻核心', tip: '9-10★ 最高权重：集中火力筛选核心利润业务与高话语权关键岗' },
  ],
  company_stability: [
    { label: '不计权', tip: '0★：公司规模与融资阶段不参与总分加权' },
    { label: '接受初创', tip: '1-3★ 低权重：早期小团队或未融资公司也愿意平等考量' },
    { label: '稳健为宜', tip: '4-6★ 均衡权重：偏好有一定规模或成熟融资阶段的企业' },
    { label: '偏好大厂', tip: '7-8★ 高权重：明显偏向中大型规模、C轮以上或上市企业' },
    { label: '大厂稳健', tip: '9-10★ 最高权重：强偏向已上市或千人以上稳健平台，小微初创明显降权' },
  ],
  job_freshness: [
    { label: '不计权', tip: '0★：岗位空置时长与 HR 活跃度不参与总分加权（冷岗将回退至风险扣分）' },
    { label: '长招也试', tip: '1-3★ 低权重：长期挂牌或回复偏慢的岗位也愿意一试' },
    { label: '常规活跃', tip: '4-6★ 均衡权重：正常在招且 HR 未长期沉寂即可' },
    { label: '偏爱新热', tip: '7-8★ 高权重：明显优先增量新岗、活跃 HR 及涨薪/放宽门槛岗位' },
    { label: '主攻新热', tip: '9-10★ 最高权重：强推刚放出的活跃急招热岗，长挂冷岗显著降权' },
  ],
  project_funding: [
    { label: '不计权', tip: '0★：团队资源与项目资金不参与总分加权' },
    { label: '不挑预算', tip: '1-3★ 低权重：小成本试水或精简资源项目也可以接受' },
    { label: '正常投入', tip: '4-6★ 均衡权重：业务运转正常、资源匹配即可（待 AI 查证）' },
    { label: '看重预算', tip: '7-8★ 高权重：偏好预算充足、招聘真实度高的重点项目线' },
    { label: '重资源线', tip: '9-10★ 最高权重：强偏向公司战略级投入与独立预算充足的业务线' },
  ],
  industry_outlook: [
    { label: '不计权', tip: '0★：行业中长期景气度不参与总分加权' },
    { label: '传统也行', tip: '1-3★ 低权重：不介意成熟或传统行业，以岗位本身为主' },
    { label: '平稳赛道', tip: '4-6★ 均衡权重：行业基本面稳健、无明显下行即可（待 AI 查证）' },
    { label: '偏向成长', tip: '7-8★ 高权重：优先处于上升周期、景气度高的成长赛道' },
    { label: '押注风口', tip: '9-10★ 最高权重：强偏向未来 3-5 年高景气核心风口行业' },
  ],
}

function getStarSemanticTier(stars: number, dimKey?: string): { label: string; tip: string; badgeClass: string } {
  const tiers = (dimKey && DIMENSION_STAR_TIERS[dimKey]) || DEFAULT_STAR_TIERS
  if (stars <= 0) {
    return { ...tiers[0], badgeClass: 'bg-slate-200 dark:bg-slate-800 text-slate-600 dark:text-slate-400' }
  }
  if (stars <= 3) {
    return { ...tiers[1], badgeClass: 'bg-slate-100 dark:bg-slate-800 text-slate-700 dark:text-slate-300' }
  }
  if (stars <= 6) {
    return { ...tiers[2], badgeClass: 'bg-blue-500/15 text-blue-700 dark:text-blue-300' }
  }
  if (stars <= 8) {
    return { ...tiers[3], badgeClass: 'bg-amber-500/15 text-amber-800 dark:text-amber-300' }
  }
  return { ...tiers[4], badgeClass: 'bg-rose-500/15 text-rose-700 dark:text-rose-300 font-semibold' }
}

/**
 * 统一「输入框内联胶囊」多选/标签组件：
 * - 已选胶囊全部收敛在输入框内部
 * - 快捷推荐/字典候选在点击聚焦时优雅弹出，未聚焦时保持界面极致清爽
 */
function InlineChipInput({
  label,
  tip,
  required = false,
  hasError = false,
  hint,
  values,
  placeholder,
  options,
  optionsHeader,
  dropdownPrefix,
  allowCustom = true,
  chipTone = 'emerald',
  maxVisibleChips,
  icon,
  onChange,
}: {
  label: string
  tip?: string
  required?: boolean
  hasError?: boolean
  hint?: string
  values: string[]
  placeholder: string
  options?: string[]
  optionsHeader?: string
  dropdownPrefix?: React.ReactNode
  allowCustom?: boolean
  chipTone?: 'emerald' | 'rose'
  maxVisibleChips?: number
  icon?: React.ReactNode
  onChange: (next: string[]) => void
}) {
  const [draft, setDraft] = useState('')
  const [open, setOpen] = useState(false)
  const containerRef = useRef<HTMLDivElement | null>(null)
  const inputRef = useRef<HTMLInputElement | null>(null)

  useEffect(() => {
    const onDocClick = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false)
      }
    }
    document.addEventListener('mousedown', onDocClick)
    return () => document.removeEventListener('mousedown', onDocClick)
  }, [])

  const filteredOptions = useMemo(() => {
    const list = options || []
    const q = draft.trim().toLowerCase()
    if (!q) return list
    return list.filter((item) => item.toLowerCase().includes(q))
  }, [options, draft])

  const commitDraft = () => {
    if (!allowCustom) {
      if (filteredOptions.length > 0 && !values.includes(filteredOptions[0])) {
        onChange([...values, filteredOptions[0]])
        setDraft('')
      }
      return
    }
    const parts = draft
      .replace(/，/g, ',')
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean)
    if (parts.length === 0) return
    onChange(Array.from(new Set([...values, ...parts])))
    setDraft('')
  }

  const toggleItem = (item: string) => {
    if (values.includes(item)) {
      onChange(values.filter((v) => v !== item))
    } else {
      onChange([...values, item])
    }
  }

  const hasDropdown = Boolean(options && options.length > 0)
  const singleRow = typeof maxVisibleChips === 'number' && maxVisibleChips > 0
  const visibleValues = singleRow ? values.slice(0, maxVisibleChips) : values
  const overflowCount = singleRow ? Math.max(0, values.length - maxVisibleChips) : 0
  const allOptionsSelected = Boolean(
    options && options.length > 0 && values.length >= options.length && options.every((opt) => values.includes(opt))
  )
  const chipClasses =
    chipTone === 'rose'
      ? 'border-rose-500/35 bg-rose-500/10 text-rose-700 dark:text-rose-300'
      : 'border-emerald-500/35 bg-emerald-500/12 text-emerald-800 dark:text-emerald-200'

  return (
    <div className="space-y-1.5 relative" ref={containerRef}>
      <div className="flex h-5 items-center justify-between gap-2">
        <div className="inline-flex items-center gap-1.5 min-w-0">
          <Label className="text-xs font-semibold text-foreground/90 leading-none">
            {label}
            {required && <span className="ml-1 text-red-500">*</span>}
          </Label>
          {tip && <InfoTip content={tip} />}
        </div>
        {values.length > 0 && (
          <button
            type="button"
            onClick={() => onChange([])}
            className="text-[11px] leading-none text-muted-foreground hover:text-red-500 transition-colors shrink-0"
          >
            清空 ({values.length})
          </button>
        )}
      </div>

      <div
        onClick={() => {
          inputRef.current?.focus()
          if (hasDropdown) setOpen(true)
        }}
        className={`${
          singleRow
            ? 'h-[40px] flex-nowrap overflow-hidden py-0'
            : 'min-h-[40px] flex-wrap py-1'
        } w-full flex items-center gap-1.5 rounded-xl border bg-white dark:bg-white/5 px-3 text-sm shadow-sm transition-all cursor-text focus-within:ring-2 ${
          hasError
            ? 'border-red-500 ring-2 ring-red-400/25 focus-within:border-red-500 focus-within:ring-red-400/30'
            : 'border-slate-300/80 dark:border-white/15 focus-within:border-emerald-500 focus-within:ring-emerald-400/25'
        }`}
      >
        {icon && <span className="text-muted-foreground shrink-0 mr-0.5">{icon}</span>}

        {visibleValues.map((item) => (
          <span
            key={item}
            className={`inline-flex items-center gap-1 rounded-full border px-2.5 py-0.5 text-xs font-medium ${
              singleRow ? 'shrink-0 max-w-[116px]' : 'max-w-full'
            } ${chipClasses}`}
          >
            <span className="truncate">{item}</span>
            <button
              type="button"
              onClick={(e) => {
                e.stopPropagation()
                onChange(values.filter((v) => v !== item))
              }}
              className="rounded-full p-0.5 hover:bg-black/10 dark:hover:bg-white/15 transition-colors shrink-0"
              aria-label={`移除 ${item}`}
            >
              <X className="h-3 w-3" />
            </button>
          </span>
        ))}

        {overflowCount > 0 && (
          <button
            type="button"
            onClick={(e) => {
              e.stopPropagation()
              setOpen(true)
            }}
            className="shrink-0 inline-flex items-center rounded-full border border-slate-300 dark:border-white/20 bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-xs font-medium text-foreground/80 hover:border-emerald-400 transition-colors"
            title={`还有 ${overflowCount} 个已选项，点击展开查看或管理`}
          >
            +{overflowCount} 项
          </button>
        )}

        <input
          ref={inputRef}
          autoComplete="off"
          value={draft}
          onFocus={() => {
            if (hasDropdown) setOpen(true)
          }}
          onChange={(e) => {
            const val = e.target.value
            if (allowCustom && (val.endsWith(',') || val.endsWith('，'))) {
              const cleaned = val.slice(0, -1).trim()
              if (cleaned) {
                onChange(Array.from(new Set([...values, cleaned])))
              }
              setDraft('')
              return
            }
            setDraft(val)
            if (hasDropdown) setOpen(true)
          }}
          onKeyDown={(e) => {
            if (isImeSafeEnter(e)) {
              e.preventDefault()
              commitDraft()
            } else if (e.key === 'Backspace' && draft === '' && values.length > 0) {
              onChange(values.slice(0, -1))
            } else if (e.key === 'Escape') {
              setOpen(false)
            }
          }}
          placeholder={
            values.length === 0
              ? placeholder
              : singleRow
              ? (allowCustom ? '添加...' : '筛选...')
              : (allowCustom ? '回车继续添加...' : '输入筛选...')
          }
          className={`flex-1 bg-transparent py-1 text-sm outline-none placeholder:text-muted-foreground/65 ${
            singleRow ? 'min-w-[44px]' : 'min-w-[96px]'
          }`}
        />

        {hasDropdown && (
          <button
            type="button"
            onClick={(e) => {
              e.stopPropagation()
              setOpen((v) => !v)
            }}
            className="ml-auto shrink-0 text-muted-foreground hover:text-foreground p-0.5"
            aria-label="展开候选项"
          >
            <ChevronDown className={`h-4 w-4 transition-transform ${open ? 'rotate-180' : ''}`} />
          </button>
        )}
      </div>

      {open && hasDropdown && (
        <div className="absolute z-40 mt-1 w-full rounded-xl border border-slate-200 dark:border-neutral-700 bg-white dark:bg-neutral-900 shadow-xl p-2.5 max-h-60 overflow-y-auto space-y-2">
          {allOptionsSelected && (
            <div className="flex items-center justify-between gap-2 rounded-lg border border-amber-500/25 bg-amber-500/10 px-2.5 py-1.5 text-[11px] text-amber-800 dark:text-amber-200">
              <span>已全选全部 {options!.length} 项（等价于留空「不限」）</span>
              <button
                type="button"
                onClick={() => onChange([])}
                className="font-semibold underline hover:text-amber-900 dark:hover:text-amber-100 shrink-0"
              >
                改回不限
              </button>
            </div>
          )}

          {overflowCount > 0 && (
            <div className="pb-2 border-b border-slate-100 dark:border-neutral-800 space-y-1">
              <div className="text-[11px] text-muted-foreground">当前已选（{values.length} 项，点击 × 可移除）：</div>
              <div className="flex flex-wrap gap-1.5">
                {values.map((item) => (
                  <span
                    key={`sel-${item}`}
                    className={`inline-flex items-center gap-1 rounded-full border px-2 py-0.5 text-[11px] font-medium ${chipClasses}`}
                  >
                    <span>{item}</span>
                    <button
                      type="button"
                      onClick={() => onChange(values.filter((v) => v !== item))}
                      className="rounded-full p-0.5 hover:bg-black/10 dark:hover:bg-white/15"
                      aria-label={`移除 ${item}`}
                    >
                      <X className="h-2.5 w-2.5" />
                    </button>
                  </span>
                ))}
              </div>
            </div>
          )}

          <div>
            {dropdownPrefix && (
              <div className="pb-2 mb-2 border-b border-slate-100 dark:border-neutral-800">
                {dropdownPrefix}
              </div>
            )}
            {optionsHeader && (
              <div className="text-[11px] text-muted-foreground mb-1.5">{optionsHeader}</div>
            )}
            {filteredOptions.length === 0 ? (
              <div className="px-2 py-1.5 text-xs text-muted-foreground">
                {allowCustom && draft.trim()
                  ? `按回车直接添加自定义项「${draft.trim()}」`
                  : '无匹配项'}
              </div>
            ) : (
              <div className="flex flex-wrap gap-1.5">
                {filteredOptions.map((opt) => {
                  const active = values.includes(opt)
                  return (
                    <button
                      key={opt}
                      type="button"
                      onClick={() => toggleItem(opt)}
                      className={`rounded-full px-2.5 py-1 text-xs border transition-colors ${
                        active
                          ? chipTone === 'rose'
                            ? 'border-rose-500 bg-rose-500 text-white font-medium'
                            : 'border-emerald-500 bg-emerald-500 text-white font-medium'
                          : 'border-slate-200 dark:border-neutral-700 hover:border-emerald-400 text-foreground'
                      }`}
                    >
                      {active ? '✓ ' : '+ '}
                      {opt}
                    </button>
                  )
                })}
              </div>
            )}
          </div>
        </div>
      )}

      {hint && <p className="text-[11px] text-muted-foreground">{hint}</p>}
    </div>
  )
}

function TenStarRating({
  dimKey,
  value,
  accentClass,
  badgeTone = 'amber',
  onChange,
}: {
  dimKey?: string
  value: number
  accentClass: string
  badgeTone?: 'amber' | 'purple'
  onChange: (next: number) => void
}) {
  const [hovered, setHovered] = useState<number | null>(null)
  const display = hovered !== null ? hovered : value
  const tier = getStarSemanticTier(display, dimKey)
  const activeBadgeClass =
    badgeTone === 'purple'
      ? 'border-purple-500/30 bg-purple-500/10 text-purple-700 dark:text-purple-300 hover:border-rose-400 hover:bg-rose-500/10 hover:text-rose-600 dark:hover:text-rose-300 cursor-pointer'
      : 'border-amber-500/30 bg-amber-500/10 text-amber-800 dark:text-amber-300 hover:border-rose-400 hover:bg-rose-500/10 hover:text-rose-600 dark:hover:text-rose-300 cursor-pointer'

  return (
    <div className="flex items-center gap-0.5 flex-wrap" onMouseLeave={() => setHovered(null)}>
      {Array.from({ length: 10 }, (_, idx) => {
        const starVal = idx + 1
        const filled = starVal <= display
        const previewTier = getStarSemanticTier(starVal, dimKey)
        return (
          <Tooltip key={starVal} content={`${starVal}/10 星 · ${previewTier.label}（${previewTier.tip}）`}>
            <button
              type="button"
              onMouseEnter={() => setHovered(starVal)}
              onClick={() => onChange(value === starVal ? starVal - 1 : starVal)}
              className="p-0.5 transition-transform hover:scale-110 focus:outline-none"
              aria-label={`${starVal} 星`}
            >
              <Star
                className={`h-4 w-4 transition-colors ${
                  filled ? accentClass : 'text-slate-300 dark:text-slate-700'
                }`}
                fill={filled ? 'currentColor' : 'none'}
              />
            </button>
          </Tooltip>
        )
      })}
      <Tooltip content={value > 0 ? '点击清零为 0 星（不计权）' : '当前为 0 星（不计权）'}>
        <button
          type="button"
          disabled={value === 0}
          onClick={() => value > 0 && onChange(0)}
          className={`group ml-1.5 inline-flex items-center justify-center min-w-[48px] rounded-full px-2 py-0.5 text-[11px] font-medium border transition-colors ${
            value === 0
              ? 'border-slate-200 dark:border-slate-700 bg-slate-100 dark:bg-slate-800 text-muted-foreground cursor-default'
              : activeBadgeClass
          }`}
        >
          <span className={value > 0 ? 'group-hover:hidden tabular-nums' : 'tabular-nums'}>
            {display}星
          </span>
          {value > 0 && (
            <span className="hidden group-hover:inline-flex items-center gap-0.5">
              <X className="h-3 w-3" />
              清零
            </span>
          )}
        </button>
      </Tooltip>
      <Tooltip content={tier.tip}>
        <span
          className={`ml-1 inline-flex items-center justify-center min-w-[54px] rounded-full px-2 py-0.5 text-[10px] cursor-help ${tier.badgeClass}`}
        >
          {tier.label}
        </span>
      </Tooltip>
    </div>
  )
}

function buildTrackDraft(track: JobTrack): TrackMetaDraft {
  return {
    name: track.name || '',
    colorTag: track.colorTag || 'celadon',
    resumeId: track.resumeId ?? null,
    sayHiOverride: track.sayHiOverride || '',
  }
}

const SKILL_CATALOG_HREF = '/env-config?tab=skills'

export default function PreferencesPage() {
  const router = useRouter()
  const [confirmSkillCatalogNavigation, setConfirmSkillCatalogNavigation] = useState(false)
  const { privacyMode } = usePrivacy()
  const [activeTab, setActiveTab] = useState<TabId>('profile')
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState<string | null>(null)
  const [saving, setSaving] = useState(false)
  const [savingBaseline, setSavingBaseline] = useState(false)
  const [hasDirtyProfile, setHasDirtyProfile] = useState(false)
  const [trackDraft, setTrackDraft] = useState<TrackMetaDraft | null>(null)
  const [renamePopoverOpen, setRenamePopoverOpen] = useState(false)
  const [advancedObsExpanded, setAdvancedObsExpanded] = useState(false)
  const [presets, setPresets] = useState<PresetDefinition[]>([])
  const [dimensions, setDimensions] = useState<DimensionMeta[]>([])
  const [profile, setProfileState] = useState<PreferenceProfile | null>(null)
  const editVersionRef = useRef(0)
  const trackDraftVersionRef = useRef(0)
  const saveOperationRef = useRef(0)
  const pendingResumeChoice = useRef<{ id: number } | null>(null)
  const setProfile = (next: PreferenceProfile | null) => {
    if (
      switchingTrackId !== null ||
      (selectedTrackIdRef.current !== null &&
        loadedProfileTrackIdRef.current !== selectedTrackIdRef.current)
    ) {
      return
    }
    editVersionRef.current += 1
    setHasDirtyProfile(true)
    setProfileState(next)
  }
  const [catalog, setCatalog] = useState<OptionCatalog>({
    cities: [],
    districts: [],
    industries: [],
    degrees: [],
    scales: [],
    stages: [],
    experiences: [],
    jobTypes: ['不限', '全职', '兼职'],
  })
  const [saveNotice, setSaveNotice] = useState<{ success: boolean; text: string } | null>(null)
  const [validationErrors, setValidationErrors] = useState<string[]>([])
  const [missingFieldKeys, setMissingFieldKeys] = useState<string[]>([])
  const [resumes, setResumes] = useState<ResumeSummary[]>([])
  const [loadingResumeDraft, setLoadingResumeDraft] = useState(false)
  const [greetingExpanded, setGreetingExpanded] = useState(false)
  const [reviewPayload, setReviewPayload] = useState<ResumeReviewPayload | null>(null)
  const [sanitizePreviewTarget, setSanitizePreviewTarget] = useState<SanitizePreviewTarget | null>(null)
  const [tracks, setTracks] = useState<JobTrack[]>([])
  const [selectedTrackId, setSelectedTrackId] = useState<number | null>(null)
  const [adoptingSuggestionId, setAdoptingSuggestionId] = useState<string | null>(null)
  const [insightsRefreshSignal, setInsightsRefreshSignal] = useState(0)
  const selectedTrackIdRef = useRef<number | null>(null)
  const [loadedProfileTrackId, setLoadedProfileTrackId] = useState<number | null>(null)
  const loadedProfileTrackIdRef = useRef<number | null>(null)
  const [industryPresets, setIndustryPresets] = useState<IndustryTrackPreset[]>([])
  const [createModalOpen, setCreateModalOpen] = useState(false)
  const [creatingTrack, setCreatingTrack] = useState(false)
  const [deleteTrackTarget, setDeleteTrackTarget] = useState<JobTrack | null>(null)
  const [busyTrackAction, setBusyTrackAction] = useState<string | null>(null)
  const [skillIndustryId, setSkillIndustryId] = useState<string>('general')
  const [switchingTrackId, setSwitchingTrackId] = useState<number | null>(null)
  const trackLoadSeqRef = useRef(0)
  const trackDetailCacheRef = useRef<Map<number, { track?: JobTrack; data: PreferenceDataResponse }>>(new Map())

  const selectedTrack = useMemo(
    () => tracks.find((t) => t.id === selectedTrackId) ?? tracks[0] ?? null,
    [tracks, selectedTrackId]
  )
  const trackProfileReady =
    switchingTrackId === null &&
    !loadError &&
    (selectedTrackId === null || loadedProfileTrackId === selectedTrackId)

  const updateTrackDraft = (patch: Partial<TrackMetaDraft>) => {
    trackDraftVersionRef.current += 1
    setTrackDraft((prev) => {
      const base = prev ?? (selectedTrack ? buildTrackDraft(selectedTrack) : null)
      return base ? { ...base, ...patch } : prev
    })
  }

  const hasDirtyTrackMeta = useMemo(() => {
    if (!selectedTrack || !trackDraft) return false
    return (
      trackDraft.name.trim() !== (selectedTrack.name || '').trim() ||
      trackDraft.colorTag !== (selectedTrack.colorTag || 'celadon') ||
      (trackDraft.resumeId ?? null) !== (selectedTrack.resumeId ?? null) ||
      (trackDraft.sayHiOverride || '').trim() !== (selectedTrack.sayHiOverride || '').trim()
    )
  }, [selectedTrack, trackDraft])

  const hasUnsavedChanges = hasDirtyProfile || hasDirtyTrackMeta
  const [syncingPlatforms, setSyncingPlatforms] = useState<PlatformId[]>([])
  const selectedTrackRef = useRef<JobTrack | null>(null)
  selectedTrackRef.current = selectedTrack
  const hasUnsavedChangesRef = useRef(false)
  hasUnsavedChangesRef.current = hasUnsavedChanges

  const activeSkillGroup = useMemo(
    () => INDUSTRY_SKILL_GROUPS.find((g) => g.id === skillIndustryId) ?? INDUSTRY_SKILL_GROUPS[0],
    [skillIndustryId]
  )

  useEffect(() => {
    void loadTracksAndInitialProfile()
  }, [])

  const refreshTracksQuietlyRef = useRef<() => Promise<void>>(async () => {})
  refreshTracksQuietlyRef.current = async () => {
    try {
      const listRes = await fetch(`${API_BASE}/api/tracks`, { cache: 'no-store' })
      if (!listRes.ok) return
      const listData = await listRes.json()
      const loadedTracks: JobTrack[] = Array.isArray(listData.tracks) ? listData.tracks : []
      if (loadedTracks.length === 0) return
      setTracks(loadedTracks)
      const current = selectedTrackRef.current
      if (!hasUnsavedChangesRef.current && (!current || current.baselineOnly)) {
        const firstReal = loadedTracks.find((t) => !t.baselineOnly)
        if (firstReal && firstReal.id !== current?.id) {
          await loadTrackDetail(firstReal.id, false)
        }
      }
    } catch {}
  }

  useEffect(() => {
    if (typeof window === 'undefined' || typeof EventSource === 'undefined') return
    let hasConnectedOnce = false
    const client = createSSEWithBackoff(`${API_BASE}/api/jobs/login-status/stream`, {
      listeners: [
        {
          name: 'connected',
          handler: (event) => {
            if (hasConnectedOnce) {
              void refreshTracksQuietlyRef.current()
            }
            hasConnectedOnce = true
            try {
              const payload = JSON.parse(event.data)
              if (Array.isArray(payload.syncingPlatforms)) {
                setSyncingPlatforms(
                  Array.from(new Set(payload.syncingPlatforms.map((p: unknown) => normalizePlatformId(String(p)))))
                )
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
              if (sync?.platform) {
                const pid = normalizePlatformId(String(sync.platform))
                setSyncingPlatforms((prev) => prev.filter((item) => item !== pid))
              }
              if (sync.status === 'SUCCESS' || sync.status === 'EMPTY') {
                void refreshTracksQuietlyRef.current()
              }
            } catch {}
          },
        },
        { name: 'ping', handler: () => {} },
      ],
    })
    return () => client.close()
  }, [])

  useEffect(() => {
    if (!profile) return
    refreshCityDistricts(profile.homeCity)
  }, [profile?.homeCity])

  const hydrateProfileData = (data: PreferenceDataResponse, trackId: number | null) => {
    const rawP = data.profile
    if (!rawP) return
    const p: PreferenceProfile = {
      ...rawP,
      resumeText: rawP.resumeText || '',
      expectedSalaryMinK: rawP.expectedSalaryMinK != null && rawP.expectedSalaryMinK > 0 ? rawP.expectedSalaryMinK : null,
      expectedSalaryMaxK: rawP.expectedSalaryMaxK != null && rawP.expectedSalaryMaxK > 0 ? rawP.expectedSalaryMaxK : null,
      hardFloorSalaryK: rawP.hardFloorSalaryK != null && rawP.hardFloorSalaryK > 0 ? rawP.hardFloorSalaryK : null,
      targetLevels:
        rawP.targetLevels && rawP.targetLevels.length > 0
          ? rawP.targetLevels
          : rawP.targetLevel
            ? [rawP.targetLevel]
            : [],
      targetLevel:
        rawP.targetLevels && rawP.targetLevels.length > 0
          ? rawP.targetLevels[0]
          : rawP.targetLevel || '',
      dimensionStars: rawP.dimensionStars || {},
      preferredIndustries: rawP.preferredIndustries || [],
      preferredScales: rawP.preferredScales || [],
      preferredStages: rawP.preferredStages || [],
      preferredDegrees: rawP.preferredDegrees || [],
      preferredExperiences: rawP.preferredExperiences || [],
      jobType: rawP.jobType || '全职',
      filterDeadHr: rawP.filterDeadHr !== false,
      userDegree: rawP.userDegree || '',
      excludeKeywords: rawP.excludeKeywords || [],
      activeResumeId: rawP.activeResumeId ?? null,
      greetingIntroduce: rawP.greetingIntroduce || '',
      syncWithBossConfig: rawP.syncWithBossConfig !== false,
    }
    setProfileState(p)
    setLoadedProfileTrackId(trackId)
    loadedProfileTrackIdRef.current = trackId
    setHasDirtyProfile(false)
    setGreetingExpanded(false)
    if (Array.isArray(data.presets)) setPresets(data.presets)
    if (Array.isArray(data.industryPresets)) setIndustryPresets(data.industryPresets)
    if (Array.isArray(data.dimensions)) setDimensions(data.dimensions)
    const serverResumes: ResumeSummary[] = Array.isArray(data.resumes) ? data.resumes : []
    setResumes(serverResumes)
    if (data.options) {
      setCatalog({
        cities: data.options.cities || [],
        districts: data.options.districts || [],
        industries: data.options.industries || [],
        degrees: data.options.degrees || [],
        scales: data.options.scales || [],
        stages: data.options.stages || [],
        experiences: data.options.experiences || [],
        jobTypes: data.options.jobTypes && data.options.jobTypes.length > 0 ? data.options.jobTypes : ['不限', '全职', '兼职'],
      })
    }
  }

  const loadTrackDetail = async (trackId: number, showFullSpinner = false) => {
    const seq = ++trackLoadSeqRef.current
    const switchingTrack = selectedTrackIdRef.current !== trackId
    selectedTrackIdRef.current = trackId
    editVersionRef.current += 1
    trackDraftVersionRef.current += 1
    saveOperationRef.current += 1
    pendingResumeChoice.current = null
    setSaving(false)
    setReviewPayload(null)
    if (switchingTrack) setSaveNotice(null)

    const hasLoadedPage = profile !== null
    const cached = !showFullSpinner ? trackDetailCacheRef.current.get(trackId) : undefined

    // 切轨时绝不触发整页 loading 卸载（消除闪黑/滚动条跳动）：
    // 1. 立即乐观切换选中方向胶囊与绑定栏；
    // 2. 命中本地缓存时 0ms 瞬切并后台静默校验；未命中时原地保持表单但锁定保存与编辑，杜绝甲方向配置串写进乙方向。
    if (hasLoadedPage && !showFullSpinner) {
      setSelectedTrackId(trackId)
      setRenamePopoverOpen(false)
      if (cached) {
        if (cached.track) setTrackDraft(buildTrackDraft(cached.track))
        hydrateProfileData(cached.data, trackId)
        setSwitchingTrackId(null)
      } else {
        const listHit = tracks.find((t) => t.id === trackId)
        if (listHit) setTrackDraft(buildTrackDraft(listHit))
        setSwitchingTrackId(trackId)
      }
    }

    try {
      if (showFullSpinner || !hasLoadedPage) setLoading(true)
      setLoadError(null)
      setValidationErrors([])
      setMissingFieldKeys([])
      const res = await fetch(`${API_BASE}/api/tracks/${trackId}`)
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      if (seq !== trackLoadSeqRef.current) return
      if (data.success && data.profile) {
        trackDetailCacheRef.current.set(trackId, { track: data.track, data })
        setSelectedTrackId(trackId)
        setRenamePopoverOpen(false)
        if (data.track) {
          setTrackDraft(buildTrackDraft(data.track))
          setTracks((prev) =>
            prev.map((t) =>
              t.id === data.track.id
                ? {
                    ...data.track,
                    matchedJobCount:
                      typeof data.track.matchedJobCount === 'number'
                        ? data.track.matchedJobCount
                        : t.matchedJobCount,
                  }
                : t
            )
          )
        }
        hydrateProfileData(data, trackId)
      } else {
        if (!cached) {
          setLoadError(data.message || '加载求职岗位配置失败，请重试')
        }
      }
    } catch (e) {
      if (seq !== trackLoadSeqRef.current) return
      console.error('加载求职岗位详情失败:', e)
      if (!cached) {
        setLoadError('无法连接到后端服务加载求职岗位配置，请确认后端已启动后重试')
      }
    } finally {
      if (seq === trackLoadSeqRef.current) {
        setLoading(false)
        setSwitchingTrackId(null)
      }
    }
  }

  const loadTracksAndInitialProfile = async () => {
    const seq = ++trackLoadSeqRef.current
    try {
      setLoading(true)
      setLoadError(null)
      const listRes = await fetch(`${API_BASE}/api/tracks`)
      if (listRes.ok) {
        const listData = await listRes.json()
        if (seq !== trackLoadSeqRef.current) return
        const loadedTracks: JobTrack[] = Array.isArray(listData.tracks) ? listData.tracks : []
        if (Array.isArray(listData.industryPresets)) setIndustryPresets(listData.industryPresets)
        if (loadedTracks.length > 0) {
          setTracks(loadedTracks)
          let initialId: number = listData.defaultTrackId || loadedTracks[0].id
          if (typeof window !== 'undefined') {
            const urlTrackId = Number(new URLSearchParams(window.location.search).get('trackId'))
            if (Number.isFinite(urlTrackId) && loadedTracks.some((t) => t.id === urlTrackId)) {
              initialId = urlTrackId
            }
          }
          await loadTrackDetail(initialId, false)
          return
        }
      }
      // 兼容回退旧接口
      const res = await fetch(`${API_BASE}/api/scoring/profile`)
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const data = await res.json()
      if (seq !== trackLoadSeqRef.current) return
      if (data.success && data.profile) {
        hydrateProfileData(data, null)
      } else {
        setLoadError(data.message || '加载求职岗位配置失败，请重试')
      }
    } catch (e) {
      if (seq !== trackLoadSeqRef.current) return
      console.error('加载求职岗位失败:', e)
      setLoadError('无法连接到后端服务加载求职岗位配置，请确认后端已启动后重试')
    } finally {
      if (seq === trackLoadSeqRef.current) setLoading(false)
    }
  }

  const loadProfile = () => {
    if (selectedTrackId) {
      void loadTrackDetail(selectedTrackId, true)
    } else {
      void loadTracksAndInitialProfile()
    }
  }

  const refreshCityDistricts = async (city?: string) => {
    try {
      const qs = city ? `?city=${encodeURIComponent(city)}` : ''
      const res = await fetch(`${API_BASE}/api/scoring/location-options${qs}`)
      const data = await res.json()
      if (data.success) {
        setCatalog((prev) => ({
          cities: data.cities || prev.cities,
          districts: data.districts || [],
          industries: data.industries || prev.industries,
          degrees: data.degrees || prev.degrees,
          scales: data.scales || prev.scales,
          stages: data.stages || prev.stages,
          experiences: data.experiences || prev.experiences,
          jobTypes: data.jobTypes || prev.jobTypes,
        }))
      }
    } catch (e) {
      console.debug('刷新商圈选项失败:', e)
    }
  }

  const starSummary = useMemo(() => {
    if (!profile) {
      return { totalStars: 0, subStars: 0, objStars: 0, subPct: 55, objPct: 45, top3: [] as Array<{ label: string; stars: number }> }
    }
    const subKeys = dimensions.filter((d) => d.axis === 'SUBJECTIVE').map((d) => d.key)
    const objKeys = dimensions.filter((d) => d.axis === 'OBJECTIVE').map((d) => d.key)
    const subStars = subKeys.reduce((acc, k) => acc + (Number(profile.dimensionStars[k]) || 0), 0)
    const objStars = objKeys.reduce((acc, k) => acc + (Number(profile.dimensionStars[k]) || 0), 0)
    const totalStars = subStars + objStars
    const subPct = totalStars > 0 ? Math.round((subStars / totalStars) * 100) : 55
    const top3 = dimensions
      .map((d) => ({ label: d.label, stars: Number(profile.dimensionStars[d.key]) || 0 }))
      .filter((x) => x.stars > 0)
      .sort((a, b) => b.stars - a.stars)
      .slice(0, 3)
    return { totalStars, subStars, objStars, subPct, objPct: 100 - subPct, top3 }
  }, [profile, dimensions])

  const applyPreset = (preset: PresetDefinition) => {
    if (!profile) return
    setProfile({
      ...profile,
      presetMode: preset.code,
      subjectiveRatio: preset.subjectiveRatio,
      dimensionStars: { ...preset.stars },
      weights: { ...preset.weights },
    })
  }

  const updateStar = (key: string, stars: number) => {
    if (!profile) return
    const clamped = Math.max(0, Math.min(10, Math.round(stars)))
    setProfile({
      ...profile,
      presetMode: 'CUSTOM',
      dimensionStars: {
        ...profile.dimensionStars,
        [key]: clamped,
      },
    })
  }

  const toggleTargetLevel = (val: string) => {
    if (!profile) return
    const cur = profile.targetLevels || []
    const next = cur.includes(val) ? cur.filter((x) => x !== val) : [...cur, val]
    setProfile({ ...profile, targetLevels: next, targetLevel: next[0] ?? '' })
  }

  const validateTab = (tab: TabId, p: PreferenceProfile): { errors: string[]; fieldKeys: string[] } => {
    const errors: string[] = []
    const fieldKeys: string[] = []
    if (tab === 'profile') {
      if (!p.targetRoles || p.targetRoles.length === 0) {
        errors.push('目标岗位方向（至少填写 1 个）')
        fieldKeys.push('targetRoles')
      }
    } else if (tab === 'filters') {
      if (p.expectedSalaryMinK != null && p.expectedSalaryMinK <= 0) {
        errors.push('期望月薪下限需大于 0（留空表示不限）')
        fieldKeys.push('expectedSalaryMinK')
      }
      if (p.expectedSalaryMaxK != null && p.expectedSalaryMaxK <= 0) {
        errors.push('期望月薪上限需大于 0（留空表示不限）')
        fieldKeys.push('expectedSalaryMaxK')
      }
      if (
        p.expectedSalaryMinK != null &&
        p.expectedSalaryMaxK != null &&
        p.expectedSalaryMaxK < p.expectedSalaryMinK
      ) {
        errors.push('期望月薪上限不能低于下限')
        fieldKeys.push('expectedSalaryMaxK')
      }
      if (
        p.hardFloorSalaryK != null &&
        (p.hardFloorSalaryK < 0 ||
          (p.expectedSalaryMaxK != null && p.expectedSalaryMaxK > 0 && p.hardFloorSalaryK > p.expectedSalaryMaxK))
      ) {
        errors.push('底薪红线不能高于期望月薪上限')
        fieldKeys.push('hardFloorSalaryK')
      }
      if (!p.homeCity || !p.homeCity.trim()) {
        errors.push('常住 / 目标城市')
        fieldKeys.push('homeCity')
      }
    } else if (tab === 'weights') {
      const totalStars = Object.values(p.dimensionStars || {}).reduce((acc, v) => acc + (Number(v) || 0), 0)
      if (totalStars <= 0) {
        errors.push('10 维打星不能全为 0 星，请至少给 1 个维度打星')
        fieldKeys.push('dimensionStars')
      }
    } else if (tab === 'redlines') {
      if (!p.unseenWarnDays || p.unseenWarnDays < 1) {
        errors.push('「近期未见」提示天数需至少 1 天')
        fieldKeys.push('unseenWarnDays')
      }
      if (!p.unseenDemoteDays || p.unseenDemoteDays < (p.unseenWarnDays || 1)) {
        errors.push('默认推荐沉降天数不能小于「近期未见」提示天数')
        fieldKeys.push('unseenDemoteDays')
      }
    }
    return { errors, fieldKeys }
  }

  const tabCompletion = useMemo(() => {
    if (!profile) return {} as Record<TabId, boolean>
    return {
      profile: validateTab('profile', profile).errors.length === 0,
      filters: validateTab('filters', profile).errors.length === 0,
      weights: validateTab('weights', profile).errors.length === 0,
      redlines: validateTab('redlines', profile).errors.length === 0,
    }
  }, [profile])

  const handleSave = async (overrideProfile?: PreferenceProfile): Promise<boolean> => {
    const savingTrackId = selectedTrackId
    const trackMismatch =
      savingTrackId !== null &&
      (loadedProfileTrackId !== savingTrackId || loadedProfileTrackIdRef.current !== savingTrackId)
    if (
      saving ||
      switchingTrackId !== null ||
      Boolean(loadError) ||
      savingTrackId !== selectedTrackIdRef.current ||
      trackMismatch
    ) {
      return false
    }
    const targetProfile = overrideProfile ?? profile
    if (!targetProfile) return false
    // 保存前做全 4 页必填项校验；若有遗漏则自动切到对应分页并高亮提醒
    for (const t of TABS) {
      const { errors, fieldKeys } = validateTab(t.id, targetProfile)
      if (errors.length > 0) {
        setActiveTab(t.id)
        if (fieldKeys.includes('unseenWarnDays') || fieldKeys.includes('unseenDemoteDays')) {
          setAdvancedObsExpanded(true)
        }
        setValidationErrors(errors)
        setMissingFieldKeys(fieldKeys)
        setSaveNotice(null)
        window.scrollTo({ top: 0, behavior: 'smooth' })
        return false
      }
    }
    if (savingTrackId && selectedTrack && trackDraft && hasDirtyTrackMeta) {
      if (!trackDraft.name.trim()) {
        setSaveNotice({ success: false, text: '请先填写求职岗位名称' })
        setRenamePopoverOpen(true)
        return false
      }
    }
    setValidationErrors([])
    setMissingFieldKeys([])
    setSaving(true)
    setSaveNotice(null)
    const snapshotVersion = editVersionRef.current
    const operation = ++saveOperationRef.current
    const isCurrent = () => operation === saveOperationRef.current && selectedTrackIdRef.current === savingTrackId
    const resumeChoice = pendingResumeChoice.current
    if (savingTrackId && selectedTrack && trackDraft && hasDirtyTrackMeta) {
      const metaOk = await handleSaveTrackMeta(
        {
          ...trackDraft,
          name: trackDraft.name.trim(),
          sayHiOverride: trackDraft.sayHiOverride.trim(),
        },
        true
      )
      if (!metaOk) {
        if (isCurrent()) setSaving(false)
        return false
      }
    }
    const { activeResumeId: _activeResumeId, ...payload } = targetProfile
    const normalizedPayload = {
      ...payload,
      targetLevels: targetProfile.targetLevels || [],
      targetLevel: targetProfile.targetLevels?.[0] ?? '',
      expectedSalaryMinK: targetProfile.expectedSalaryMinK ?? 0,
      expectedSalaryMaxK: targetProfile.expectedSalaryMaxK ?? 0,
      hardFloorSalaryK: targetProfile.hardFloorSalaryK ?? 0,
    }
    const finalProfilePayload = resumeChoice
      ? { ...normalizedPayload, activeResumeId: resumeChoice.id }
      : normalizedPayload
    try {
      const res = savingTrackId
        ? await fetch(`${API_BASE}/api/tracks/${savingTrackId}/profile`, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              profile: finalProfilePayload,
              syncBaselineToAllTracks: false,
            }),
          })
        : await fetch(`${API_BASE}/api/scoring/profile`, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(finalProfilePayload),
          })
      const data = await res.json()
      if (!isCurrent()) return Boolean(res.ok && data.success)
      if (res.ok && data.success && data.profile) {
        if (savingTrackId != null) {
          trackDetailCacheRef.current.delete(savingTrackId)
        }
        if (Array.isArray(data.tracks)) {
          const savedTrack = data.tracks.find((t: JobTrack) => t.id === savingTrackId)
          if (savedTrack) setTracks((prev) => prev.map((t) => t.id === savingTrackId ? savedTrack : t))
        }
        const resumeChoiceUnchanged = pendingResumeChoice.current === resumeChoice
        if (resumeChoiceUnchanged) pendingResumeChoice.current = null
        // 若用户在保存请求飞行期间继续修改了表单，保留用户最新草稿，只更新服务端元字段
        setProfileState((prev) => {
          if (!prev) return prev
          const activeResumeId = resumeChoiceUnchanged ? data.profile.activeResumeId ?? null : prev.activeResumeId
          if (editVersionRef.current !== snapshotVersion) {
            return {
              ...prev,
              id: data.profile.id ?? prev.id,
              profileInputHash: data.profile.profileInputHash,
              updatedAt: data.profile.updatedAt,
              activeResumeId,
            }
          }
          return { ...data.profile, activeResumeId }
        })
        if (editVersionRef.current === snapshotVersion) {
          setHasDirtyProfile(false)
        }
        if (resumeChoiceUnchanged) {
          if (Array.isArray(data.resumes)) setResumes(data.resumes)
        }
        setSaveNotice({ success: true, text: data.message || '求职岗位配置已保存' })
        return true
      }
      setSaveNotice({ success: false, text: data.message || '保存失败，请稍后重试' })
      return false
    } catch (e) {
      if (isCurrent()) setSaveNotice({ success: false, text: '保存失败，请检查后端连接状态' })
      return false
    } finally {
      if (isCurrent()) setSaving(false)
    }
  }

  const handleAdoptFeedbackSuggestion = async (suggestion: FeedbackTuningSuggestion): Promise<boolean> => {
    if (!profile || saving || switchingTrackId !== null || selectedTrackId !== selectedTrackIdRef.current) return false
    if (suggestion.actionType === 'INFO') {
      setActiveTab('filters')
      window.scrollTo({ top: 0, behavior: 'smooth' })
      return true
    }
    setAdoptingSuggestionId(suggestion.id)
    try {
      let nextProfile: PreferenceProfile = { ...profile }
      if (suggestion.actionType === 'RAISE_HARD_FLOOR') {
        const floorVal = Number(suggestion.suggestedValue)
        if (Number.isFinite(floorVal) && floorVal > 0) {
          nextProfile = {
            ...nextProfile,
            hardFloorSalaryK: floorVal,
            expectedSalaryMinK:
              nextProfile.expectedSalaryMinK != null && nextProfile.expectedSalaryMinK < floorVal
                ? floorVal
                : nextProfile.expectedSalaryMinK,
          }
        }
      } else if (suggestion.actionType === 'ENABLE_OUTSOURCE_VETO') {
        nextProfile = {
          ...nextProfile,
          hardVetoRules: {
            ...nextProfile.hardVetoRules,
            vetoOutsource: true,
          },
        }
      } else if (suggestion.actionType === 'ADD_EXCLUDE_KEYWORD') {
        const kw = (suggestion.suggestedValue || '').trim()
        if (kw) {
          const exists = (nextProfile.excludeKeywords || []).some(
            (x) => x.trim().toLowerCase() === kw.toLowerCase()
          )
          if (!exists) {
            nextProfile = {
              ...nextProfile,
              excludeKeywords: [...(nextProfile.excludeKeywords || []), kw],
            }
          }
        }
      }
      const ok = await handleSave(nextProfile)
      if (ok) setInsightsRefreshSignal((n) => n + 1)
      return ok
    } finally {
      setAdoptingSuggestionId(null)
    }
  }

  const handleCreateTrack = async (payload: CreateJobTrackPayload) => {
    setCreatingTrack(true)
    setSaveNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success || !data.track) {
        setSaveNotice({ success: false, text: data.message || '创建求职岗位失败' })
        return
      }
      if (Array.isArray(data.tracks)) setTracks(data.tracks)
      setCreateModalOpen(false)
      setSaveNotice({
        success: true,
        text: `已创建求职方向「${data.track.name}」（纯关键词搜索），如需采集请前往左侧对应招聘平台的「平台配置」开启`,
      })
      await loadTrackDetail(data.track.id, false)
    } catch {
      setSaveNotice({ success: false, text: '创建求职岗位失败，请检查后端连接' })
    } finally {
      setCreatingTrack(false)
    }
  }

  const handleDuplicateTrack = async (track: JobTrack) => {
    setBusyTrackAction('duplicate')
    setSaveNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/${track.id}/duplicate`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({}),
      })
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success || !data.track) {
        setSaveNotice({ success: false, text: data.message || '复制求职岗位失败' })
        return
      }
      if (Array.isArray(data.tracks)) setTracks(data.tracks)
      setSaveNotice({ success: true, text: data.message || `已复制为「${data.track.name}」` })
      await loadTrackDetail(data.track.id, false)
    } catch {
      setSaveNotice({ success: false, text: '复制求职岗位失败，请检查后端连接' })
    } finally {
      setBusyTrackAction(null)
    }
  }

  const handleSetDefaultTrack = async (track: JobTrack) => {
    setBusyTrackAction('default')
    setSaveNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/${track.id}/default`, { method: 'POST' })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        trackDetailCacheRef.current.clear()
        if (Array.isArray(data.tracks)) setTracks(data.tracks)
        setSaveNotice({ success: true, text: data.message || `已将「${track.name}」设为默认岗位` })
      } else {
        setSaveNotice({ success: false, text: data.message || '设置默认岗位失败' })
      }
    } catch {
      setSaveNotice({ success: false, text: '设置默认岗位失败，请检查后端连接' })
    } finally {
      setBusyTrackAction(null)
    }
  }

  const handleToggleTrackEnabled = async (track: JobTrack) => {
    setBusyTrackAction('toggle')
    setSaveNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/${track.id}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled: !track.enabled }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        trackDetailCacheRef.current.clear()
        if (Array.isArray(data.tracks)) setTracks(data.tracks)
        setSaveNotice({
          success: true,
          text: !track.enabled ? `已启用「${track.name}」参与平台轮转采集` : `已暂停「${track.name}」（不再参与自动轮转）`,
        })
      } else {
        setSaveNotice({ success: false, text: data.message || '切换岗位状态失败' })
      }
    } catch {
      setSaveNotice({ success: false, text: '切换岗位状态失败，请检查后端连接' })
    } finally {
      setBusyTrackAction(null)
    }
  }

  const handleDeleteTrack = (track: JobTrack) => {
    if (tracks.length <= 1 || busyTrackAction) return
    setDeleteTrackTarget(track)
  }

  const confirmDeleteTrack = async () => {
    if (!deleteTrackTarget || tracks.length <= 1) return
    const track = deleteTrackTarget
    setBusyTrackAction('delete')
    setSaveNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/${track.id}`, { method: 'DELETE' })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        setDeleteTrackTarget(null)
        const remaining: JobTrack[] = Array.isArray(data.tracks) ? data.tracks : tracks.filter((t) => t.id !== track.id)
        setTracks(remaining)
        setSaveNotice({ success: true, text: data.message || `已删除求职岗位「${track.name}」` })
        const nextId = data.defaultTrackId || remaining[0]?.id
        if (nextId) {
          await loadTrackDetail(nextId, false)
        }
      } else {
        setDeleteTrackTarget(null)
        setSaveNotice({ success: false, text: data.message || '删除求职岗位失败' })
      }
    } catch {
      setDeleteTrackTarget(null)
      setSaveNotice({ success: false, text: '删除求职岗位失败，请检查后端连接' })
    } finally {
      setBusyTrackAction(null)
    }
  }

  const handleSaveTrackMeta = async (draft: TrackMetaDraft, silent = false): Promise<boolean> => {
    if (!selectedTrack) return true
    const trackId = selectedTrack.id
    const session = trackLoadSeqRef.current
    const draftVersion = trackDraftVersionRef.current
    const resumeChoice = pendingResumeChoice.current
    const isCurrent = () => session === trackLoadSeqRef.current && trackId === selectedTrackIdRef.current
    const bindingChanged = draft.resumeId !== (selectedTrack.resumeId ?? null)
    if (!silent) setSaveNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/tracks/${trackId}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name: draft.name,
          colorTag: draft.colorTag,
          ...(bindingChanged ? { resumeId: draft.resumeId, clearResume: draft.resumeId === null } : {}),
          sayHiOverride: draft.sayHiOverride,
        }),
      })
      const data = await res.json().catch(() => ({}))
      if (!isCurrent()) return Boolean(res.ok && data.success)
      if (res.ok && data.success) {
        const updatedTrack: JobTrack | undefined = data.track ?? data.tracks?.find((t: JobTrack) => t.id === trackId)
        if (updatedTrack) setTracks((prev) => prev.map((t) => t.id === trackId ? updatedTrack : t))
        if (draftVersion === trackDraftVersionRef.current) {
          setTrackDraft(updatedTrack ? buildTrackDraft(updatedTrack) : draft)
        }
        if (bindingChanged && !resumeChoice && pendingResumeChoice.current === resumeChoice) {
          setProfileState((prev) => prev ? { ...prev, activeResumeId: draft.resumeId } : prev)
        }
        if (!silent) {
          setSaveNotice({ success: true, text: `已更新「${draft.name}」的简历绑定与基础设置` })
        }
        return true
      }
      setSaveNotice({ success: false, text: data.message || '更新岗位设置失败' })
      return false
    } catch {
      if (isCurrent()) setSaveNotice({ success: false, text: '更新岗位设置失败，请检查后端连接' })
      return false
    }
  }

  const handleSavePersonalBaseline = async (payload: SavePersonalBaselinePayload): Promise<boolean> => {
    setSavingBaseline(true)
    setSaveNotice(null)
    try {
      const qs = selectedTrackId != null ? `?activeTrackId=${selectedTrackId}` : ''
      const res = await fetch(`${API_BASE}/api/tracks/baseline${qs}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        trackDetailCacheRef.current.clear()
        if (Array.isArray(data.tracks)) setTracks(data.tracks)
        if (data.profile) {
          setProfileState((prev) =>
            prev
              ? {
                  ...prev,
                  userDegree: data.profile.userDegree || '',
                  homeCity: data.profile.homeCity || prev.homeCity,
                  preferredDistricts: data.profile.preferredDistricts || prev.preferredDistricts,
                  remotePreference: data.profile.remotePreference || prev.remotePreference,
                  hardVetoRules: data.profile.hardVetoRules || prev.hardVetoRules,
                  unseenWarnDays: data.profile.unseenWarnDays ?? prev.unseenWarnDays,
                  unseenDemoteDays: data.profile.unseenDemoteDays ?? prev.unseenDemoteDays,
                  profileInputHash: data.profile.profileInputHash ?? prev.profileInputHash,
                  updatedAt: data.profile.updatedAt ?? prev.updatedAt,
                }
              : prev
          )
        }
        setSaveNotice({
          success: true,
          text:
            tracks.length > 1
              ? '已更新通用个人设置并同步至全部求职岗位'
              : '已保存通用个人设置',
        })
        return true
      }
      setSaveNotice({ success: false, text: data.message || '更新通用个人设置失败' })
      return false
    } catch {
      setSaveNotice({ success: false, text: '更新通用个人设置失败，请检查后端连接' })
      return false
    } finally {
      setSavingBaseline(false)
    }
  }

  const handleOpenResumeReviewById = async (resumeId: number) => {
    setLoadingResumeDraft(true)
    try {
      const res = await fetch(`${API_BASE}/api/resumes/${resumeId}`)
      const data = await res.json().catch(() => ({}))
      if (!res.ok || !data.success) {
        setSaveNotice({ success: false, text: data.message || '读取简历识别草稿失败' })
        return
      }
      if (data.resume?.extractionStatus !== 'OK' || !data.draft) {
        setSaveNotice({
          success: false,
          text: '该简历为纯图或扫描件，无法自动提取文本字段；请前往「简历中心」管理或上传文字版简历',
        })
        return
      }
      setReviewPayload({
        resume: data.resume,
        draft: data.draft,
        sanitizeSummary: data.sanitizeSummary,
        warnings: data.warnings || [],
        sanitizedText: data.sanitizedText,
      })
    } catch {
      setSaveNotice({ success: false, text: '读取简历草稿失败，请检查后端连接' })
    } finally {
      setLoadingResumeDraft(false)
    }
  }

  const handleApplyResumeChanges = async (changes: AppliedResumeChanges, saveImmediately: boolean) => {
    if (
      !profile ||
      switchingTrackId !== null ||
      (selectedTrackId !== null &&
        (loadedProfileTrackId !== selectedTrackId || loadedProfileTrackIdRef.current !== selectedTrackId))
    ) {
      return
    }
    const nextLevels =
      changes.targetLevels && changes.targetLevels.length > 0
        ? changes.targetLevels
        : profile.targetLevels
    const merged: PreferenceProfile = {
      ...profile,
      activeResumeId: changes.activeResumeId,
      userDegree: changes.userDegree !== undefined ? changes.userDegree : profile.userDegree,
      targetLevels: nextLevels,
      targetLevel: nextLevels[0] ?? '',
      targetRoles: changes.targetRoles !== undefined ? changes.targetRoles : profile.targetRoles,
      coreSkills: changes.coreSkills !== undefined ? changes.coreSkills : profile.coreSkills,
      bonusSkills: changes.bonusSkills !== undefined ? changes.bonusSkills : profile.bonusSkills,
      homeCity: changes.homeCity !== undefined ? changes.homeCity : profile.homeCity,
      resumeText: changes.resumeText !== undefined ? changes.resumeText : profile.resumeText,
      greetingIntroduce:
        changes.greetingIntroduce !== undefined ? changes.greetingIntroduce : profile.greetingIntroduce,
    }
    if (changes.greetingIntroduce && changes.greetingIntroduce.trim()) {
      setGreetingExpanded(true)
    }
    if (changes.activeResumeId !== profile.activeResumeId) {
      pendingResumeChoice.current = { id: changes.activeResumeId }
    }
    setProfile(merged)
    setMissingFieldKeys((prev) =>
      prev.filter((k) => {
        if (k === 'targetRoles' && merged.targetRoles.length > 0) return false
        if (k === 'coreSkills' && merged.coreSkills.length > 0) return false
        if (k === 'targetLevels' && merged.targetLevels.length > 0) return false
        if (k === 'homeCity' && merged.homeCity.trim()) return false
        return true
      })
    )
    if (saveImmediately) {
      const session = trackLoadSeqRef.current
      const ok = await handleSave(merged)
      if (session !== trackLoadSeqRef.current) return
      setReviewPayload(null)
      if (!ok) {
        setSaveNotice({
          success: false,
          text: '简历内容已填入表单，请先补全标红的必填项后再保存',
        })
      }
    } else {
      setReviewPayload(null)
      setSaveNotice({
        success: true,
        text: '已将勾选的简历识别结果填入表单，继续微调后点击右上角「保存」即可生效',
      })
    }
  }

  if (loading) {
    return <div className="flex items-center justify-center h-64 text-muted-foreground">正在加载求职意向配置...</div>
  }

  if (loadError || !profile) {
    return (
      <div className="flex flex-col items-center justify-center h-72 gap-4 text-center">
        <div className="flex items-center gap-2 rounded-xl border border-red-500/30 bg-red-500/10 px-5 py-3 text-sm text-red-700 dark:text-red-300">
          <AlertCircle className="h-4 w-4 shrink-0" />
          <span>{loadError || '未能获取求职意向配置'}</span>
        </div>
        <Button type="button" variant="outline" onClick={loadProfile} className="rounded-full px-5">
          重新加载
        </Button>
      </div>
    )
  }

  const subjectiveDims = dimensions.filter((d) => d.axis === 'SUBJECTIVE')
  const objectiveDims = dimensions.filter((d) => d.axis === 'OBJECTIVE')

  const activeDraft = selectedTrack ? (trackDraft ?? buildTrackDraft(selectedTrack)) : null
  const displayTrackName = selectedTrack?.baselineOnly ? '' : activeDraft?.name.trim() || selectedTrack?.name || ''
  const currentSayHi = activeDraft?.sayHiOverride ?? ''
  const hasSayHi = Boolean(selectedTrack && currentSayHi.trim())
  const hasGreetingIntro = Boolean((profile.greetingIntroduce || '').trim())
  const greetingSummary =
    hasSayHi && hasGreetingIntro
      ? '已设专属招呼语 · 已填 AI 简介'
      : hasSayHi
      ? '已设专属招呼语'
      : hasGreetingIntro
      ? `已填 AI 简介（${profile.greetingIntroduce.trim().length} 字）`
      : '默认跟随简历'

  const industryDropdownSwitcher = (
    <div className="flex flex-wrap items-center gap-1">
      <span className="text-[10.5px] font-medium text-muted-foreground mr-0.5">词库：</span>
      {INDUSTRY_SKILL_GROUPS.map((grp) => {
        const active = grp.id === skillIndustryId
        return (
          <button
            key={grp.id}
            type="button"
            onClick={() => setSkillIndustryId(grp.id)}
            className={`rounded-full px-2 py-0.5 text-[10.5px] border transition-colors ${
              active
                ? 'border-teal-600 bg-teal-600 text-white font-medium'
                : 'border-slate-200 dark:border-neutral-700 bg-slate-50 dark:bg-white/5 text-muted-foreground hover:border-teal-400 hover:text-foreground'
            }`}
          >
            {grp.label}
          </button>
        )
      })}
    </div>
  )

  return (
    <div className="space-y-3.5">
      {/* 无框通透顶栏：左 求职意向 | 中 居中悬浮 4-Tab（与四平台页骨架对称） | 右 通用设置 + 保存 */}
      <FloatingTopBar
        left={
          <>
            <JobIntentBrandIcon className="h-9 w-9" />
            <div className="flex items-center gap-1.5 min-w-0">
              <h1 className="text-[17px] font-bold tracking-tight text-slate-900 dark:text-slate-100 leading-tight whitespace-nowrap">
                求职意向
              </h1>
              <InfoTip
                maxWidth={340}
                content="管理你的求职方向与匹配规则：可同时建多个求职方向，各自独立配置关键词、简历母版、薪资门槛与评分权重。"
              />
              {switchingTrackId !== null && (
                <span className="inline-flex items-center gap-1 text-[11px] text-muted-foreground ml-1">
                  <Loader2 className="h-3 w-3 animate-spin text-teal-600 dark:text-teal-400" />
                  <span>切换中…</span>
                </span>
              )}
            </div>
          </>
        }
        center={
          <FloatingTabBar ariaLabel="求职意向分区切换">
            {TABS.map((t) => {
              const Icon = t.icon
              const active = activeTab === t.id
              const completed = tabCompletion[t.id]
              return (
                <button
                  key={t.id}
                  type="button"
                  role="tab"
                  aria-selected={active}
                  onClick={() => {
                    setValidationErrors([])
                    setMissingFieldKeys([])
                    setActiveTab(t.id)
                  }}
                  className={floatingTabButtonClass(active, 'teal', true)}
                >
                  <Icon className="h-3.5 w-3.5 shrink-0" />
                  <span>{t.title}</span>
                  {!completed && (
                    <span
                      className="h-1.5 w-1.5 rounded-full bg-amber-500 shrink-0"
                      title="该分区有必填项待完善"
                    />
                  )}
                </button>
              )
            })}
          </FloatingTabBar>
        }
        right={
          <>
            <PersonalBaselineCard
              baseline={{
                userDegree: profile.userDegree || '',
                homeCity: profile.homeCity || '',
                preferredDistricts: profile.preferredDistricts || [],
                remotePreference: profile.remotePreference || 'ANY',
                hardVetoRules: profile.hardVetoRules,
                unseenWarnDays: profile.unseenWarnDays || 7,
                unseenDemoteDays: profile.unseenDemoteDays || 14,
              }}
              trackCount={Math.max(1, tracks.length)}
              cities={catalog.cities}
              saving={savingBaseline}
              onSaveBaseline={handleSavePersonalBaseline}
            />
            <Button
              onClick={() => void handleSave()}
              disabled={saving || !trackProfileReady}
              size="sm"
              className="relative rounded-full h-9 bg-primary hover:bg-primary/90 text-primary-foreground px-3.5 text-xs font-medium shadow-sm whitespace-nowrap"
            >
              {switchingTrackId !== null ? (
                <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin shrink-0" />
              ) : (
                <Save className="mr-1.5 h-3.5 w-3.5 shrink-0" />
              )}
              <span className="max-w-[96px] xl:max-w-[104px] truncate">
                {saving
                  ? '保存中...'
                  : !trackProfileReady
                  ? '加载方向中...'
                  : displayTrackName
                  ? `保存「${displayTrackName}」`
                  : '保存配置'}
              </span>
              {hasUnsavedChanges && !saving && trackProfileReady && (
                <span
                  className="ml-1.5 inline-block h-1.5 w-1.5 rounded-full bg-amber-300 ring-2 ring-amber-300/40 shrink-0"
                  title="有未保存的修改"
                />
              )}
            </Button>
          </>
        }
      />

      {syncingPlatforms.length > 0 && (
        <div
          role="status"
          aria-live="polite"
          className="flex items-center gap-2 rounded-xl border border-[#00BEBD]/35 bg-[#00BEBD]/[0.07] px-3.5 py-2 text-xs text-teal-900 dark:text-teal-200"
        >
          <Loader2 className="h-3.5 w-3.5 animate-spin text-teal-600 dark:text-teal-400 shrink-0" />
          <span>
            正在同步 {syncingPlatforms.map((p) => getPlatformDescriptor(p).displayName).join('、')} 的平台自选方向，完成后方向栏将自动刷新（未保存的编辑不会丢失）…
          </span>
        </div>
      )}

      {/* 双层一体化方向控台卡（上层切换方向与来源标识，下层展示来源/采集状态并绑定简历母版） */}
      {tracks.length > 0 && (
        <div className="relative rounded-2xl bg-white dark:bg-[#171d29] border border-[#d7e0ec] dark:border-white/[0.11] shadow-[0_1px_2px_rgba(15,23,42,0.06),0_4px_12px_rgba(15,23,42,0.03)] dark:shadow-[0_2px_8px_rgba(0,0,0,0.35)]">
          <div className="px-3.5 py-2 bg-slate-50/45 dark:bg-white/[0.015] rounded-t-2xl">
            <JobTrackSwitcherBar
              tracks={tracks.filter((track) => !track.baselineOnly)}
              selectedTrackId={selectedTrack?.id ?? null}
              activeNameDraft={activeDraft?.name}
              activeColorDraft={activeDraft?.colorTag}
              renamePopoverOpen={renamePopoverOpen}
              busyAction={busyTrackAction}
              onSelectTrack={(id) => {
                if (id !== selectedTrackId) {
                  void loadTrackDetail(id, false)
                }
              }}
              onOpenCreateModal={() => setCreateModalOpen(true)}
              onToggleRenamePopover={setRenamePopoverOpen}
              onChangeName={(name) => updateTrackDraft({ name })}
              onChangeColor={(colorTag) => updateTrackDraft({ colorTag })}
            />
          </div>

          {selectedTrack && !selectedTrack.baselineOnly && activeDraft && (
            <TrackBindingBar
              track={selectedTrack}
              trackCount={tracks.length}
              resumes={resumes}
              resumeId={activeDraft.resumeId}
              busyAction={busyTrackAction ?? (!trackProfileReady ? 'switch' : null)}
              loadingResumeDraft={loadingResumeDraft || !trackProfileReady}
              onChangeResumeId={(resumeId) => updateTrackDraft({ resumeId })}
              onOpenRename={() => setRenamePopoverOpen(true)}
              onOpenResumeReview={(rid) => {
                if (!trackProfileReady) return
                void handleOpenResumeReviewById(rid)
              }}
              onDuplicateTrack={(t) => void handleDuplicateTrack(t)}
              onSetDefaultTrack={(t) => void handleSetDefaultTrack(t)}
              onToggleEnabled={(t) => void handleToggleTrackEnabled(t)}
              onDeleteTrack={(t) => void handleDeleteTrack(t)}
            />
          )}
        </div>
      )}

      {!trackProfileReady && switchingTrackId !== null && (
        <div
          aria-busy="true"
          className="flex items-center gap-2 rounded-xl border border-teal-500/30 bg-teal-500/10 px-4 py-2 text-xs text-teal-800 dark:text-teal-200"
        >
          <Loader2 className="h-3.5 w-3.5 animate-spin shrink-0" />
          <span>
            正在加载「{displayTrackName || '目标方向'}」的求职意向配置，加载完成前已暂停编辑与保存，防止不同方向配置互相覆盖…
          </span>
        </div>
      )}

      {saveNotice && (
        <div
          className={`flex items-center justify-between gap-3 rounded-xl border px-4 py-2 text-sm ${
            saveNotice.success
              ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
              : 'border-red-500/30 bg-red-500/10 text-red-700 dark:text-red-300'
          }`}
        >
          <div className="flex items-center gap-2">
            <CheckCircle2 className="h-4 w-4 shrink-0" />
            <span>{saveNotice.text}</span>
          </div>
          <button
            type="button"
            onClick={() => setSaveNotice(null)}
            className="rounded-full p-1 hover:bg-black/5 dark:hover:bg-white/10 transition-colors shrink-0"
            aria-label="关闭提示"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {/* 必填未填提醒条 */}
      {validationErrors.length > 0 && (
        <div className="flex items-start gap-2.5 rounded-xl border border-amber-500/40 bg-amber-500/10 px-4 py-3 text-sm text-amber-800 dark:text-amber-200">
          <AlertCircle className="h-4 w-4 shrink-0 mt-0.5 text-amber-600 dark:text-amber-400" />
          <div className="space-y-0.5">
            <div className="font-semibold">请先完善以下必填项后再保存：</div>
            <ul className="list-disc pl-4 text-xs space-y-0.5">
              {validationErrors.map((err, i) => (
                <li key={i}>{err}</li>
              ))}
            </ul>
          </div>
        </div>
      )}

      {/* ================= Tab 1: 方向与技能 ================= */}
      {activeTab === 'profile' && (
        <div className="space-y-4">
          {!selectedTrack && resumes.length === 0 && (
            <div className="flex flex-wrap items-center justify-between gap-2.5 rounded-xl border border-teal-500/25 bg-teal-500/[0.04] px-3.5 py-2.5 text-xs">
              <div className="flex items-center gap-2 text-muted-foreground min-w-0">
                <FileText className="h-4 w-4 text-teal-600 dark:text-teal-400 shrink-0" />
                <span>想省去手填？可在「简历中心」上传本地 PDF / Word 简历，一键脱敏识别并自动填充</span>
              </div>
              <Link
                href="/resumes"
                className="inline-flex items-center gap-1 rounded-lg bg-teal-600 hover:bg-teal-700 px-3 py-1 text-xs font-medium text-white shrink-0 transition-colors"
              >
                前往简历中心上传
                <ArrowRight className="h-3 w-3" />
              </Link>
            </div>
          )}

          <Card>
            <CardHeader className="pb-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <CardTitle className="text-base flex items-center gap-1.5">
                  <span>搜索关键词与期望职级</span>
                  <InfoTip content="本求职岗位在所属平台采集时将直接使用这些搜索关键词，并结合期望职级计算匹配度。" />
                </CardTitle>
                <button
                  type="button"
                  onClick={() => setActiveTab('weights')}
                  title="点击前往「评分权重」切换求职倾向或微调 10 维打星"
                  className="inline-flex items-center gap-1.5 rounded-full border border-amber-400/35 bg-amber-500/10 px-2.5 py-1 text-[11px] font-medium text-amber-800 dark:text-amber-200 hover:bg-amber-500/15 transition-colors cursor-pointer"
                >
                  <Star className="h-3 w-3 text-amber-500" fill="currentColor" />
                  <span>
                    评分倾向：{presets.find((p) => p.code === profile.presetMode)?.name || (profile.presetMode === 'CUSTOM' ? '自定义打星' : '长期蹲好岗（均衡）')}
                  </span>
                  <span className="opacity-70">切换 →</span>
                </button>
              </div>
            </CardHeader>
            <CardContent className="space-y-4">
              <InlineChipInput
                label="目标岗位方向 / 搜索关键词"
                tip="回车或逗号添加多个关键词，本岗位采集时将按这些词搜索职位。"
                required
                hasError={missingFieldKeys.includes('targetRoles')}
                values={profile.targetRoles}
                placeholder="如：电商运营、AI产品经理、Java后端、UI设计、财务分析..."
                onChange={(next) => {
                  setProfile({ ...profile, targetRoles: next })
                  if (next.length > 0) setMissingFieldKeys((prev) => prev.filter((k) => k !== 'targetRoles'))
                }}
              />

              <div className="space-y-1.5">
                <div className="flex h-5 items-center justify-between gap-2">
                  <Label className="text-xs font-semibold text-foreground/90 leading-none">
                    期望职级（可多选，不选表示不限）
                  </Label>
                  <span className="text-[11px] leading-none text-muted-foreground">
                    {profile.targetLevels.length > 0 ? `已选 ${profile.targetLevels.length} 项` : '不限'}
                  </span>
                </div>
                <div className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-5 gap-2">
                  {LEVEL_OPTIONS.map((opt) => {
                    const active = profile.targetLevels.includes(opt.value)
                    return (
                      <button
                        key={opt.value}
                        type="button"
                        onClick={() => toggleTargetLevel(opt.value)}
                        className={`rounded-xl border px-3 py-2 text-left transition-all ${
                          active
                            ? 'border-emerald-500 bg-emerald-500/10 text-emerald-800 dark:text-emerald-200 shadow-sm'
                            : 'border-slate-200 dark:border-white/15 hover:border-emerald-400/50 bg-white dark:bg-white/5'
                        }`}
                      >
                        <div className="flex items-center justify-between gap-1">
                          <span className="text-xs font-semibold truncate">{opt.label}</span>
                          <span className={`text-[10px] ${active ? 'text-emerald-600 font-bold' : 'text-muted-foreground'}`}>
                            {active ? '✓' : ''}
                          </span>
                        </div>
                        <div className="text-[11px] text-muted-foreground mt-0.5">{opt.hint}</div>
                      </button>
                    )
                  })}
                </div>
              </div>
            </CardContent>
          </Card>

          <Card>
            <CardHeader className="pb-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <CardTitle className="text-base flex items-center gap-1.5">
                  <span>技能栈与简历背景</span>
                  <InfoTip
                    maxWidth={340}
                    content="点击技能输入框可切换行业词库快捷点选；简历背景供 AI 研判与打招呼使用，外发大模型前自动脱敏。"
                  />
                </CardTitle>
                <Tooltip content="查看跨行业同义别名规则、补充自定义技能或从已采集 JD 发现本行业高频新词">
                  <Link
                    href={SKILL_CATALOG_HREF}
                    onNavigate={(event) => {
                      if (!hasUnsavedChanges) return
                      event.preventDefault()
                      setConfirmSkillCatalogNavigation(true)
                    }}
                    className="inline-flex items-center gap-1 rounded-full border border-slate-200 dark:border-white/15 bg-slate-50/80 dark:bg-white/[0.04] px-2.5 py-1 text-[11px] font-medium text-slate-600 dark:text-slate-300 hover:border-teal-500/40 hover:text-teal-700 dark:hover:text-teal-300 transition-colors"
                  >
                    <span>管理行业技能词库</span>
                    <ArrowRight className="h-3 w-3" />
                  </Link>
                </Tooltip>
              </div>
            </CardHeader>
            <CardContent className="space-y-4">
              {profile.coreSkills.length === 0 && (
                <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-teal-500/25 bg-teal-500/[0.06] px-3.5 py-2 text-xs text-teal-900 dark:text-teal-200">
                  <span>
                    当前方向暂未填写核心技能（不影响正常保存与采集）；补充核心技能或点击上方右侧的简历填充按钮，可让初筛排序更精准。
                  </span>
                </div>
              )}
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                <InlineChipInput
                  label="核心技能 / 能力标签（推荐）"
                  tip="重点计分项；命中率直接影响岗位匹配分与 JD 高亮，点击输入框可切换行业词库点选或自由回车添加。"
                  hasError={missingFieldKeys.includes('coreSkills')}
                  values={profile.coreSkills}
                  placeholder="点击选择行业常用能力，或输入回车添加..."
                  options={activeSkillGroup.skills}
                  dropdownPrefix={industryDropdownSwitcher}
                  optionsHeader={`${activeSkillGroup.label} · 快捷多选（也可直接输入按回车）：`}
                  onChange={(next) => {
                    setProfile({ ...profile, coreSkills: next })
                    if (next.length > 0) setMissingFieldKeys((prev) => prev.filter((k) => k !== 'coreSkills'))
                  }}
                />
                <InlineChipInput
                  label="加分技能（可选）"
                  tip="非刚需亮点技能，命中后可在综合评分与 JD 核对中加分。"
                  values={profile.bonusSkills}
                  placeholder="如：AI工具提效、直播投流、SQL、英语六级、CPA..."
                  onChange={(next) => setProfile({ ...profile, bonusSkills: next })}
                />
              </div>

              <div className="space-y-1.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex h-5 items-center gap-1.5">
                    <Label htmlFor="resumeText" className="text-xs font-semibold text-foreground/90 leading-none">
                      个人经历与简历背景
                    </Label>
                    <InfoTip
                      maxWidth={340}
                      content="供 AI 研判、自动打招呼与一岗一策简历微调使用；外发大模型前自动剥离姓名、手机号、邮箱与证件号。"
                    />
                  </div>
                  <div className="flex items-center gap-3 text-[11px]">
                    <button
                      type="button"
                      onClick={() =>
                        setSanitizePreviewTarget({
                          mode: 'text',
                          text: profile.resumeText || '',
                        })
                      }
                      className="inline-flex items-center gap-1 font-medium text-teal-700 dark:text-teal-300 hover:underline"
                    >
                      <ShieldCheck className="h-3.5 w-3.5" />
                      查看 AI 脱敏可见内容
                    </button>
                    <span
                      className={`tabular-nums ${
                        (profile.resumeText || '').length > 5500
                          ? 'font-semibold text-amber-600 dark:text-amber-400'
                          : 'text-muted-foreground'
                      }`}
                    >
                      {(profile.resumeText || '').length} / 5500 字
                    </span>
                  </div>
                </div>
                <Textarea
                  id="resumeText"
                  value={profile.resumeText}
                  onChange={(e) => setProfile({ ...profile, resumeText: e.target.value })}
                  className="min-h-[110px] text-sm privacy-mask-strong"
                  placeholder="概述你的工作年限、核心项目经验、擅长技能与期望发展方向，或点击上方「从简历自动填充」..."
                />
              </div>

              {/* 统一打招呼设置折叠区：合并本岗专属招呼语 + AI 打招呼精炼简介 */}
              <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/50 dark:bg-white/[0.02] px-3.5 py-2.5 space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="inline-flex items-center gap-1.5">
                    <button
                      type="button"
                      aria-expanded={greetingExpanded}
                      aria-controls="greeting-settings-panel"
                      onClick={() => setGreetingExpanded((v) => !v)}
                      className="inline-flex items-center gap-1.5 text-xs font-semibold text-foreground/90 hover:text-emerald-700 dark:hover:text-emerald-300 transition-colors"
                    >
                      <ChevronDown
                        className={`h-3.5 w-3.5 text-muted-foreground transition-transform ${
                          greetingExpanded ? 'rotate-180' : ''
                        }`}
                      />
                      <MessageSquare className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                      <span>打招呼话术与 AI 简介（可选）</span>
                    </button>
                    <InfoTip
                      maxWidth={340}
                      content="优先级：若填写了「本岗专属招呼语」则直接发送；留空则由 AI 结合「精炼简介」（未填则回退上方完整履历）自动生成。"
                    />
                  </div>
                  <span className="text-[11px] text-muted-foreground tabular-nums">
                    {greetingSummary}
                  </span>
                </div>

                {greetingExpanded && (
                  <div id="greeting-settings-panel" className="space-y-3 pt-1 border-t border-slate-200/70 dark:border-white/10">
                    {selectedTrack && (
                      <div className="space-y-1.5 pt-1">
                        <div className="flex items-center justify-between gap-2">
                          <Label htmlFor="trackSayHi" className="text-xs font-medium text-foreground/90">
                            本岗专属招呼语（直接发送，优先级最高）
                          </Label>
                          <span className="text-[11px] text-muted-foreground tabular-nums">
                            {currentSayHi.length} / 500 字
                          </span>
                        </div>
                        <Textarea
                          id="trackSayHi"
                          value={currentSayHi}
                          onChange={(e) => updateTrackDraft({ sayHiOverride: e.target.value })}
                          maxLength={500}
                          className="min-h-[68px] text-xs privacy-mask-strong bg-white dark:bg-white/5"
                          placeholder="可选：为该求职岗位填写固定打招呼话术（优先级高于 Boss 全局默认招呼语；留空则沿用 AI / 平台默认）。"
                        />
                      </div>
                    )}

                    <div className="space-y-1.5">
                      <div className="flex items-center justify-between gap-2">
                        <Label htmlFor="greetingIntroduce" className="text-xs font-medium text-foreground/90">
                          AI 打招呼精炼简介（未设专属招呼语时使用）
                        </Label>
                        <div className="flex items-center gap-3 text-[11px] text-muted-foreground">
                          {(profile.greetingIntroduce || '').trim() && (
                            <button
                              type="button"
                              onClick={() => setProfile({ ...profile, greetingIntroduce: '' })}
                              className="hover:text-red-500 transition-colors"
                            >
                              清空（回退完整履历）
                            </button>
                          )}
                          <span className="tabular-nums">
                            {(profile.greetingIntroduce || '').length} / 500 字
                          </span>
                        </div>
                      </div>
                      <Textarea
                        id="greetingIntroduce"
                        value={profile.greetingIntroduce || ''}
                        onChange={(e) => setProfile({ ...profile, greetingIntroduce: e.target.value })}
                        className="min-h-[76px] text-xs privacy-mask-strong bg-white dark:bg-white/5"
                        placeholder="浓缩版第一人称亮点摘要（如：5年经验，主导过核心业务从0到1落地，擅长...）。避免每次 AI 打招呼传入整份长简历消耗过多 Token。"
                      />
                    </div>
                  </div>
                )}
              </div>
            </CardContent>
          </Card>
        </div>
      )}

      {/* ================= Tab 2: 薪资与筛选 ================= */}
      {activeTab === 'filters' && (
        <div className="space-y-4">
          <Card>
            <CardHeader className="pb-3">
              <CardTitle className="text-base flex items-center gap-1.5">
                <span>薪资与工作地点</span>
                <InfoTip content="薪资区间下发各平台时自动匹配对应档位；城市与商圈支持打字筛选。" />
              </CardTitle>
            </CardHeader>
            <CardContent className="space-y-4">
              <div className="grid grid-cols-1 md:grid-cols-3 gap-4">
                <div className="space-y-1.5">
                  <div className="flex h-5 items-center justify-between gap-2">
                    <Label htmlFor="expectedMin" className="text-xs font-semibold text-foreground/90 leading-none">
                      期望月薪下限（K，选填）
                    </Label>
                  </div>
                  <Input
                    id="expectedMin"
                    type="number"
                    min={1}
                    placeholder="留空不限"
                    className={`privacy-mask ${missingFieldKeys.includes('expectedSalaryMinK') ? 'border-red-500 ring-2 ring-red-400/25' : ''}`}
                    value={profile.expectedSalaryMinK ?? ''}
                    onChange={(e) => {
                      const raw = e.target.value.trim()
                      setProfile({ ...profile, expectedSalaryMinK: raw === '' ? null : Number(raw) })
                      setMissingFieldKeys((prev) => prev.filter((k) => k !== 'expectedSalaryMinK'))
                    }}
                  />
                </div>
                <div className="space-y-1.5">
                  <div className="flex h-5 items-center justify-between gap-2">
                    <Label htmlFor="expectedMax" className="text-xs font-semibold text-foreground/90 leading-none">
                      期望月薪上限（K，选填）
                    </Label>
                  </div>
                  <Input
                    id="expectedMax"
                    type="number"
                    min={1}
                    placeholder="留空不限"
                    className={`privacy-mask ${missingFieldKeys.includes('expectedSalaryMaxK') ? 'border-red-500 ring-2 ring-red-400/25' : ''}`}
                    value={profile.expectedSalaryMaxK ?? ''}
                    onChange={(e) => {
                      const raw = e.target.value.trim()
                      setProfile({ ...profile, expectedSalaryMaxK: raw === '' ? null : Number(raw) })
                      setMissingFieldKeys((prev) => prev.filter((k) => k !== 'expectedSalaryMaxK'))
                    }}
                  />
                </div>
                <div className="space-y-1.5">
                  <div className="flex h-5 items-center justify-between gap-2">
                    <Label htmlFor="hardFloor" className="text-xs font-semibold text-foreground/90 leading-none">
                      底薪红线（K，选填）
                    </Label>
                  </div>
                  <Input
                    id="hardFloor"
                    type="number"
                    min={1}
                    placeholder="留空不触发"
                    className={`privacy-mask ${missingFieldKeys.includes('hardFloorSalaryK') ? 'border-red-500 ring-2 ring-red-400/25' : ''}`}
                    value={profile.hardFloorSalaryK ?? ''}
                    onChange={(e) => {
                      const raw = e.target.value.trim()
                      setProfile({ ...profile, hardFloorSalaryK: raw === '' ? null : Number(raw) })
                      setMissingFieldKeys((prev) => prev.filter((k) => k !== 'hardFloorSalaryK'))
                    }}
                  />
                </div>
              </div>

              <div className="grid grid-cols-1 md:grid-cols-3 gap-4 items-start">
                <SearchableCitySelect
                  value={profile.homeCity}
                  cities={catalog.cities}
                  required
                  hasError={missingFieldKeys.includes('homeCity')}
                  size="md"
                  onChange={(city) => {
                    setProfile({ ...profile, homeCity: city })
                    if (city.trim()) setMissingFieldKeys((prev) => prev.filter((k) => k !== 'homeCity'))
                  }}
                />
                <SearchableDistrictSelect
                  city={profile.homeCity}
                  values={profile.preferredDistricts}
                  districts={catalog.districts}
                  maxVisibleChips={2}
                  size="md"
                  onChange={(next) => setProfile({ ...profile, preferredDistricts: next })}
                />
                <div className="space-y-1.5">
                  <div className="flex h-5 items-center justify-between gap-2">
                    <Label className="text-xs font-semibold text-foreground/90 leading-none">远程 / 混合办公偏好</Label>
                  </div>
                  <div className="min-h-[40px] flex flex-wrap items-center gap-1.5">
                    {REMOTE_OPTIONS.map((opt) => {
                      const active = profile.remotePreference === opt.value
                      return (
                        <button
                          key={opt.value}
                          type="button"
                          onClick={() => setProfile({ ...profile, remotePreference: opt.value })}
                          className={`rounded-full px-3 py-1.5 text-xs font-medium border transition-colors ${
                            active
                              ? 'border-emerald-500 bg-emerald-500 text-white'
                              : 'border-slate-300 dark:border-white/15 bg-white dark:bg-white/5 hover:border-emerald-400'
                          }`}
                        >
                          {opt.label}
                        </button>
                      )
                    })}
                  </div>
                </div>
              </div>

              <div className="pt-3 border-t border-slate-200/70 dark:border-white/10">
                <CommuteOriginField
                  city={profile.homeCity}
                  preferredDistricts={profile.preferredDistricts}
                  showMapShortcut
                />
              </div>
            </CardContent>
          </Card>

          <Card>
            <CardHeader className="pb-3">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <CardTitle className="text-base flex items-center gap-1.5">
                  <span>平台抓取筛选条件</span>
                  <InfoTip content="留空表示不限；采集时会自动将上述薪资、城市与下方筛选映射到各招聘平台对应的筛选条件，不干扰其他岗位。" />
                </CardTitle>
                <label className="inline-flex items-center gap-2 rounded-full border border-slate-300 dark:border-white/15 bg-slate-50 dark:bg-white/5 px-3 py-1.5 text-xs font-medium cursor-pointer select-none">
                  <input
                    type="checkbox"
                    checked={profile.filterDeadHr}
                    onChange={(e) => setProfile({ ...profile, filterDeadHr: e.target.checked })}
                    className="h-3.5 w-3.5 accent-emerald-600"
                  />
                  <span>过滤不活跃 HR</span>
                  <InfoTip content="抓取时跳过状态含“年”（超过 1 年未活跃）的沉寂 HR。" />
                </label>
              </div>
            </CardHeader>
            <CardContent>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4 items-start">
                <div className="space-y-1.5">
                  <div className="flex h-5 items-center justify-between gap-2">
                    <Label className="text-xs font-semibold text-foreground/90 leading-none">职位类型</Label>
                  </div>
                  <div className="min-h-[40px] flex flex-wrap items-center gap-2">
                    {catalog.jobTypes.map((jt) => {
                      const active = (profile.jobType || '全职') === jt
                      return (
                        <button
                          key={jt}
                          type="button"
                          onClick={() => setProfile({ ...profile, jobType: jt })}
                          className={`rounded-xl px-4 py-1.5 text-xs font-medium border transition-colors ${
                            active
                              ? 'border-blue-600 bg-blue-600 text-white shadow-sm'
                              : 'border-slate-300 dark:border-white/15 bg-white dark:bg-white/5 hover:border-blue-400'
                          }`}
                        >
                          {jt}
                        </button>
                      )
                    })}
                  </div>
                </div>
                <InlineChipInput
                  label="工作经验"
                  tip="留空表示不限工作经验，多选将同步至各平台默认筛选。"
                  values={profile.preferredExperiences}
                  placeholder="留空不限，点击多选：1-3年、3-5年..."
                  options={catalog.experiences}
                  optionsHeader="点击多选工作经验（与 Boss 字典 1:1 对齐）："
                  allowCustom={false}
                  maxVisibleChips={3}
                  onChange={(next) => setProfile({ ...profile, preferredExperiences: next })}
                />
                <InlineChipInput
                  label="意向行业"
                  tip="留空表示不限行业，可点击多选或输入自定义行业。"
                  values={profile.preferredIndustries}
                  placeholder="留空不限，点击选择或输入筛选行业..."
                  options={catalog.industries}
                  optionsHeader="点击多选意向行业："
                  maxVisibleChips={3}
                  onChange={(next) => setProfile({ ...profile, preferredIndustries: next })}
                />
                <InlineChipInput
                  label="岗位学历筛选"
                  tip="留空表示不限学历要求，多选将同步至抓取条件。"
                  values={profile.preferredDegrees}
                  placeholder="留空不限，点击多选：本科、硕士..."
                  options={catalog.degrees}
                  optionsHeader="点击多选学历要求："
                  allowCustom={false}
                  maxVisibleChips={3}
                  onChange={(next) => setProfile({ ...profile, preferredDegrees: next })}
                />
                <InlineChipInput
                  label="公司规模"
                  tip="留空表示不限公司人员规模。"
                  values={profile.preferredScales}
                  placeholder="留空不限，点击多选：100-499人、1000人以上..."
                  options={catalog.scales}
                  optionsHeader="点击多选公司规模："
                  allowCustom={false}
                  maxVisibleChips={3}
                  onChange={(next) => setProfile({ ...profile, preferredScales: next })}
                />
                <InlineChipInput
                  label="融资阶段"
                  tip="留空表示不限公司融资阶段。"
                  values={profile.preferredStages}
                  placeholder="留空不限，点击多选：C轮、已上市..."
                  options={catalog.stages}
                  optionsHeader="点击多选融资阶段："
                  allowCustom={false}
                  maxVisibleChips={3}
                  onChange={(next) => setProfile({ ...profile, preferredStages: next })}
                />
              </div>
            </CardContent>
          </Card>
        </div>
      )}

      {/* ================= Tab 3: 评分权重 ================= */}
      {activeTab === 'weights' && (
        <Card>
          <CardHeader className="pb-3">
            <CardTitle className="text-base flex items-center gap-1.5">
              <Star className="h-4 w-4 text-amber-500" fill="currentColor" />
              <span>偏好策略与 10 维打星权重</span>
              <InfoTip
                maxWidth={340}
                content="先点上方预设一键定调，再逐项点星微调（0–10 星）；仅调星级保存后毫秒级重排，0 AI Token 消耗。"
              />
            </CardTitle>
          </CardHeader>
          <CardContent className="space-y-5">
            <div className="grid grid-cols-2 md:grid-cols-3 lg:grid-cols-5 gap-2.5">
              {presets.map((preset) => {
                const active = profile.presetMode === preset.code
                const subPct = Math.round(preset.subjectiveRatio * 100)
                return (
                  <button
                    key={preset.code}
                    type="button"
                    onClick={() => applyPreset(preset)}
                    className={`rounded-xl border px-3 py-2.5 text-left transition-all ${
                      active
                        ? 'border-emerald-500 bg-emerald-500/10 shadow-sm'
                        : 'border-slate-200 dark:border-white/15 hover:border-emerald-400/60 bg-white dark:bg-white/5'
                    }`}
                  >
                    <div className="flex items-center justify-between gap-1">
                      <span className="text-xs font-semibold truncate">{preset.name}</span>
                      <span className="text-[10px] text-muted-foreground shrink-0">{subPct}:{100 - subPct}</span>
                    </div>
                    <p className="text-[11px] text-muted-foreground line-clamp-1 mt-0.5">{preset.description}</p>
                  </button>
                )
              })}
            </div>

            <div className="rounded-xl border border-slate-200 dark:border-white/10 px-4 py-3 bg-slate-50/70 dark:bg-white/5 space-y-2">
              <div className="flex flex-wrap items-center justify-between gap-2 text-xs font-medium">
                <span className="text-blue-600 dark:text-blue-300">
                  A 轴主观匹配：{starSummary.subPct}%（{starSummary.subStars}★）
                </span>
                <div className="flex flex-wrap items-center gap-1.5">
                  <span className="text-muted-foreground">最看重 Top3：</span>
                  {starSummary.top3.map((item, idx) => (
                    <span key={item.label} className="rounded-full bg-amber-500/15 text-amber-800 dark:text-amber-300 px-2 py-0.5 text-[11px]">
                      #{idx + 1} {item.label} {item.stars}★
                    </span>
                  ))}
                </div>
                <span className="text-purple-600 dark:text-purple-300">
                  B 轴客观基本面：{starSummary.objPct}%（{starSummary.objStars}★）
                </span>
              </div>
              <div className="h-2.5 w-full overflow-hidden rounded-full bg-slate-200 dark:bg-slate-800 flex">
                <div className="bg-gradient-to-r from-blue-500 to-cyan-500 transition-all duration-300" style={{ width: `${starSummary.subPct}%` }} />
                <div className="bg-gradient-to-r from-purple-500 to-indigo-500 transition-all duration-300" style={{ width: `${starSummary.objPct}%` }} />
              </div>
            </div>

            <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
              <div className="space-y-3.5 rounded-xl border border-blue-500/20 p-4">
                <h3 className="text-xs font-semibold uppercase tracking-wide text-blue-700 dark:text-blue-300">
                  A 轴 · 个人主观匹配（{subjectiveDims.length} 维）
                </h3>
                {subjectiveDims.map((dim) => {
                  const stars = Number(profile.dimensionStars[dim.key] ?? 6)
                  const normPct = starSummary.totalStars > 0 ? Math.round((stars / starSummary.totalStars) * 1000) / 10 : 0
                  return (
                    <div key={dim.key} className="space-y-1.5 pb-2.5 border-b border-slate-100 dark:border-white/5 last:border-b-0 last:pb-0">
                      <div className="flex items-center justify-between gap-2">
                        <div className="inline-flex items-center gap-1.5">
                          <span className="text-sm font-medium">{dim.label}</span>
                          <InfoTip content={dim.description} />
                        </div>
                        <span className="text-xs tabular-nums text-muted-foreground">
                          权重 <strong className="text-amber-600 dark:text-amber-400">{normPct}%</strong>
                        </span>
                      </div>
                      <TenStarRating dimKey={dim.key} value={stars} accentClass="text-amber-400" badgeTone="amber" onChange={(v) => updateStar(dim.key, v)} />
                    </div>
                  )
                })}
              </div>

              <div className="space-y-3.5 rounded-xl border border-purple-500/20 p-4">
                <h3 className="text-xs font-semibold uppercase tracking-wide text-purple-700 dark:text-purple-300">
                  B 轴 · 客观基本面与含金量（{objectiveDims.length} 维）
                </h3>
                {objectiveDims.map((dim) => {
                  const stars = Number(profile.dimensionStars[dim.key] ?? 6)
                  const normPct = starSummary.totalStars > 0 ? Math.round((stars / starSummary.totalStars) * 1000) / 10 : 0
                  return (
                    <div key={dim.key} className="space-y-1.5 pb-2.5 border-b border-slate-100 dark:border-white/5 last:border-b-0 last:pb-0">
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-1.5">
                          <span className="text-sm font-medium">{dim.label}</span>
                          <InfoTip content={dim.description} />
                          {!dim.preScreenSupported && (
                            <span className="rounded bg-amber-500/15 px-1.5 py-0.5 text-[10px] text-amber-700 dark:text-amber-300">
                              待AI查证
                            </span>
                          )}
                        </div>
                        <span className="text-xs tabular-nums text-muted-foreground">
                          权重 <strong className="text-purple-600 dark:text-purple-300">{normPct}%</strong>
                        </span>
                      </div>
                      <TenStarRating dimKey={dim.key} value={stars} accentClass="text-purple-500 dark:text-purple-400" badgeTone="purple" onChange={(v) => updateStar(dim.key, v)} />
                    </div>
                  )
                })}
              </div>
            </div>
          </CardContent>
        </Card>
      )}

      {/* ================= Tab 4: 避坑与红线 ================= */}
      {activeTab === 'redlines' && (
        <div className="space-y-4">
          <Card>
            <CardHeader className="pb-3">
              <CardTitle className="text-base flex items-center gap-1.5">
                <span>负向排雷词</span>
                <InfoTip content="命中排雷词自动扣分并在推荐理由最前方标红提醒，点击输入框可切换行业词库快捷加入。" />
              </CardTitle>
            </CardHeader>
            <CardContent className="space-y-3">
              <InlineChipInput
                label="排雷关键词"
                values={profile.excludeKeywords}
                placeholder="点击选常见避坑词，或输入回车添加，如：培训贷、电销、出差、单休..."
                options={Array.from(new Set([...activeSkillGroup.excludes, ...QUICK_EXCLUDE_KEYWORDS]))}
                dropdownPrefix={industryDropdownSwitcher}
                optionsHeader={`${activeSkillGroup.label} · 常见避坑关键词（点击快捷加入，也可输入按回车）：`}
                chipTone="rose"
                onChange={(next) => setProfile({ ...profile, excludeKeywords: next })}
              />
              <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-amber-500/25 bg-amber-500/[0.06] px-3.5 py-2.5 text-xs text-amber-900 dark:text-amber-200">
                <span>
                  在职防撞提示：可在黑名单中添加<strong>现东家 / 关联集团</strong>跳过自动打招呼；工位浏览按 <kbd className="rounded bg-black/10 dark:bg-white/10 px-1.5 py-0.5 font-mono text-[10px]">Alt+P</kbd> 可一键隐私打码。
                </span>
                <Link
                  href="/env-config?tab=blacklist"
                  className="inline-flex items-center gap-1 font-semibold text-amber-800 dark:text-amber-200 hover:underline shrink-0"
                >
                  管理屏蔽公司
                  <ArrowRight className="h-3 w-3" />
                </Link>
              </div>
            </CardContent>
          </Card>

          <Card>
            <CardHeader className="pb-3">
              <CardTitle className="text-base flex items-center gap-1.5">
                <span>一票否决硬红线</span>
                <InfoTip content="命中已启用红线的岗位直接判为 D 级（红线避坑），不会被高薪拉回高分。" />
              </CardTitle>
            </CardHeader>
            <CardContent>
              <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5">
                {[
                  { key: 'vetoBlacklist' as const, title: '命中黑名单（公司/职位/招聘者）', desc: '命中你在平台维护的黑名单项时直接触发红线' },
                  { key: 'vetoOutsource' as const, title: '排除外包 / 驻场 / 劳务派遣', desc: '公司名、职位名或 JD 明确含外包/驻场字样' },
                  { key: 'vetoHeadhunter' as const, title: '排除猎头代招岗位', desc: '招聘者职位包含“猎头”时触发红线' },
                  {
                    key: 'vetoBelowFloorSalary' as const,
                    title: '薪资上限低于底薪红线',
                    desc: privacyMode
                      ? '挂牌最高月薪低于底薪红线（**K）时触发红线'
                      : profile.hardFloorSalaryK != null && profile.hardFloorSalaryK > 0
                        ? `挂牌最高月薪低于 ${profile.hardFloorSalaryK}K 时触发红线`
                        : '设置底薪红线（K）后生效，留空则不触发底薪淘汰',
                  },
                  { key: 'vetoSingleRest' as const, title: '排除明确单休岗位', desc: 'JD 明确写明“单休”时直接判红线' },
                  {
                    key: 'vetoDegreeMismatch' as const,
                    title: '严格按学历红线拦截',
                    desc: profile.userDegree
                      ? `岗位学历要求高于本人（${profile.userDegree}）时直接判 D 级；关闭时仍会自动阶梯降分并封顶`
                      : '需先填写本人学历；开启后超学历岗位直接判 D 级，关闭时仍自动阶梯降分并封顶',
                  },
                ].map((item) => {
                  const checked = Boolean(profile.hardVetoRules[item.key])
                  return (
                    <label
                      key={item.key}
                      className={`flex items-center justify-between gap-2.5 rounded-xl border px-3.5 py-2.5 cursor-pointer transition-all ${
                        checked ? 'border-red-500/40 bg-red-500/5' : 'border-slate-200 dark:border-white/10'
                      }`}
                    >
                      <span className="inline-flex items-center gap-2.5 min-w-0">
                        <input
                          type="checkbox"
                          checked={checked}
                          onChange={(e) =>
                            setProfile({
                              ...profile,
                              hardVetoRules: { ...profile.hardVetoRules, [item.key]: e.target.checked },
                            })
                          }
                          className="h-4 w-4 shrink-0 accent-red-500"
                        />
                        <span className="text-sm font-medium truncate">{item.title}</span>
                      </span>
                      <InfoTip content={item.desc} />
                    </label>
                  )
                })}
              </div>
            </CardContent>
          </Card>

          {/* 高级：岗位久未出现提醒（默认折叠，减少首屏噪音） */}
          <Card>
            <div className="px-6 py-3.5">
              <button
                type="button"
                aria-expanded={advancedObsExpanded}
                onClick={() => setAdvancedObsExpanded((v) => !v)}
                className="w-full flex flex-wrap items-center justify-between gap-2 text-left"
              >
                <span className="inline-flex items-center gap-1.5 text-sm font-semibold text-foreground/90">
                  <ChevronDown
                    className={`h-4 w-4 text-muted-foreground transition-transform ${
                      advancedObsExpanded ? 'rotate-180' : ''
                    }`}
                  />
                  <span>高级：岗位久未出现提醒</span>
                </span>
                <span className="text-xs text-muted-foreground tabular-nums">
                  {profile.unseenWarnDays} 天提示「近期未见」 · {profile.unseenDemoteDays} 天自动沉降
                </span>
              </button>

              {advancedObsExpanded && (
                <div className="mt-3.5 pt-3.5 border-t border-slate-100 dark:border-white/10 space-y-3">
                  <p className="text-xs text-muted-foreground">
                    岗位连续多天未在新一轮采集中出现时仅做提示与排序沉降，不误判下架；后续重新扫到会自动恢复在招。
                  </p>
                  <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                    <div className="space-y-1.5">
                      <div className="flex h-5 items-center justify-between gap-2">
                        <Label htmlFor="warnDays" className="text-xs font-semibold text-foreground/90 leading-none">
                          「近期未见」提示天数<span className="ml-1 text-red-500">*</span>
                        </Label>
                      </div>
                      <Input
                        id="warnDays"
                        type="number"
                        min={1}
                        max={90}
                        className={missingFieldKeys.includes('unseenWarnDays') ? 'border-red-500 ring-2 ring-red-400/25' : ''}
                        value={profile.unseenWarnDays}
                        onChange={(e) => {
                          setProfile({ ...profile, unseenWarnDays: Math.max(1, Number(e.target.value) || 7) })
                          setMissingFieldKeys((prev) => prev.filter((k) => k !== 'unseenWarnDays' && k !== 'unseenDemoteDays'))
                        }}
                      />
                    </div>
                    <div className="space-y-1.5">
                      <div className="flex h-5 items-center justify-between gap-2">
                        <Label htmlFor="demoteDays" className="text-xs font-semibold text-foreground/90 leading-none">
                          默认推荐沉降天数<span className="ml-1 text-red-500">*</span>
                        </Label>
                      </div>
                      <Input
                        id="demoteDays"
                        type="number"
                        min={1}
                        max={180}
                        className={missingFieldKeys.includes('unseenDemoteDays') ? 'border-red-500 ring-2 ring-red-400/25' : ''}
                        value={profile.unseenDemoteDays}
                        onChange={(e) => {
                          setProfile({ ...profile, unseenDemoteDays: Math.max(1, Number(e.target.value) || 14) })
                          setMissingFieldKeys((prev) => prev.filter((k) => k !== 'unseenDemoteDays'))
                        }}
                      />
                    </div>
                  </div>
                </div>
              )}
            </div>
          </Card>
        </div>
      )}

      {/* M3：近 30 天常拒特征洞察与可解释一键调优建议 */}
      <FeedbackInsightsCard
        key={selectedTrackId ?? 'all'}
        trackId={selectedTrackId}
        adoptingId={adoptingSuggestionId}
        onAdoptSuggestion={handleAdoptFeedbackSuggestion}
        refreshSignal={insightsRefreshSignal}
      />

      {/* 极简底部保存栏（替代 4 步翻页条，长页面无需滚回顶部保存） */}
      <div className="flex items-center justify-between pt-1 pb-2">
        <div className="flex items-center gap-2 text-xs text-muted-foreground">
          <span>带 <span className="text-red-500 font-semibold">*</span> 为必填项</span>
          {hasUnsavedChanges && (
            <span className="inline-flex items-center gap-1 text-amber-600 dark:text-amber-400 font-medium">
              <span className="h-1.5 w-1.5 rounded-full bg-amber-500" />
              有未保存修改
            </span>
          )}
        </div>

        <Button
          type="button"
          size="sm"
          onClick={() => void handleSave()}
          disabled={saving || !trackProfileReady}
          className="rounded-full h-9 bg-primary hover:bg-primary/90 text-primary-foreground px-5 text-xs font-medium shadow"
        >
          {switchingTrackId !== null ? (
            <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />
          ) : (
            <Save className="mr-1.5 h-3.5 w-3.5" />
          )}
          {saving
            ? '保存中...'
            : !trackProfileReady
            ? '加载方向中...'
            : displayTrackName
            ? `保存「${displayTrackName}」`
            : '保存配置'}
        </Button>
      </div>

      <ResumeParseReviewModal
        open={Boolean(reviewPayload)}
        payload={reviewPayload}
        saving={saving}
        currentProfile={{
          userDegree: profile.userDegree || '',
          targetLevels: profile.targetLevels || [],
          targetRoles: profile.targetRoles || [],
          coreSkills: profile.coreSkills || [],
          bonusSkills: profile.bonusSkills || [],
          homeCity: profile.homeCity || '',
          resumeText: profile.resumeText || '',
          greetingIntroduce: profile.greetingIntroduce || '',
        }}
        onClose={() => setReviewPayload(null)}
        onApply={handleApplyResumeChanges}
      />

      <ResumeSanitizePreviewModal
        open={Boolean(sanitizePreviewTarget)}
        target={sanitizePreviewTarget}
        onClose={() => setSanitizePreviewTarget(null)}
      />

      <CreateJobTrackModal
        open={createModalOpen}
        submitting={creatingTrack}
        resumes={resumes}
        industryPresets={industryPresets}
        existingCount={tracks.length}
        onClose={() => setCreateModalOpen(false)}
        onSubmit={handleCreateTrack}
        onTracksImported={async () => {
          const res = await fetch(`${API_BASE}/api/tracks`, { cache: 'no-store' })
          if (!res.ok) throw new Error(`HTTP ${res.status}`)
          const data = await res.json()
          if (Array.isArray(data.tracks)) setTracks(data.tracks)
        }}
      />

      <ConfirmDialog
        open={confirmSkillCatalogNavigation}
        onClose={() => setConfirmSkillCatalogNavigation(false)}
        onConfirm={() => {
          setConfirmSkillCatalogNavigation(false)
          router.push(SKILL_CATALOG_HREF)
        }}
        tone="warning"
        title="离开求职意向？"
        description="当前有尚未保存的修改。打开行业技能词库会放弃这些修改。"
        confirmLabel="放弃修改并打开词库"
        cancelLabel="继续编辑"
      />

      <ConfirmDialog
        open={Boolean(deleteTrackTarget)}
        onClose={() => setDeleteTrackTarget(null)}
        onConfirm={confirmDeleteTrack}
        tone="danger"
        title={deleteTrackTarget ? `删除「${deleteTrackTarget.name}」？` : ''}
        description="仅清理该方向的偏好与评分快照，不影响已采集岗位库。"
        confirmLabel="确认删除"
        loading={busyTrackAction === 'delete'}
        loadingLabel="删除中..."
      />
    </div>
  )
}
