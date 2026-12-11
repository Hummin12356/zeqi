'use client'

import { useEffect, useState } from 'react'
import Link from 'next/link'
import { createPortal } from 'react-dom'
import { ArrowRight, Check, ChevronDown, Loader2, MapPin, ShieldAlert, SlidersHorizontal, UserRound, X } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { CommuteOriginField } from '@/app/components/CommuteOriginField'

export type PersonalBaselineData = {
  userDegree: string
  homeCity: string
  preferredDistricts: string[]
  remotePreference: string
  hardVetoRules: {
    vetoBlacklist: boolean
    vetoOutsource: boolean
    vetoHeadhunter: boolean
    vetoBelowFloorSalary: boolean
    vetoSingleRest: boolean
    vetoDegreeMismatch?: boolean
  }
  unseenWarnDays: number
  unseenDemoteDays: number
}

export type SavePersonalBaselinePayload = PersonalBaselineData & {
  applyCityToAllTracks: boolean
}

const DEGREE_OPTS = [
  { value: '', label: '暂不填写' },
  { value: '大专', label: '大专' },
  { value: '本科', label: '本科' },
  { value: '硕士', label: '硕士' },
  { value: '博士', label: '博士' },
]

const REMOTE_OPTS = [
  { value: 'ANY', label: '不限' },
  { value: 'PREFER_REMOTE', label: '优先远程/混合' },
  { value: 'ONSITE_ONLY', label: '仅线下到岗' },
]

type Props = {
  baseline: PersonalBaselineData
  trackCount: number
  cities: string[]
  saving: boolean
  externalOpenSignal?: number
  onSaveBaseline: (payload: SavePersonalBaselinePayload) => Promise<boolean>
}

/**
 * 通用个人设置入口按钮 + 同步弹窗：
 * 收口原「个人共享基线」左栏大卡片为页头轻量按钮，减少与右侧表单的视觉打架。
 */
export default function PersonalBaselineCard({
  baseline,
  trackCount,
  cities,
  saving,
  externalOpenSignal = 0,
  onSaveBaseline,
}: Props) {
  const [open, setOpen] = useState(false)
  const [lastOpenSignal, setLastOpenSignal] = useState(0)
  const [showAdvancedDays, setShowAdvancedDays] = useState(false)
  const [userDegree, setUserDegree] = useState(baseline.userDegree || '')
  const [homeCity, setHomeCity] = useState(baseline.homeCity || '')
  const [districtsDraft, setDistrictsDraft] = useState((baseline.preferredDistricts || []).join(', '))
  const [remotePreference, setRemotePreference] = useState(baseline.remotePreference || 'ANY')
  const [applyCityToAllTracks, setApplyCityToAllTracks] = useState(true)
  const [vetoBlacklist, setVetoBlacklist] = useState(Boolean(baseline.hardVetoRules?.vetoBlacklist))
  const [vetoOutsource, setVetoOutsource] = useState(Boolean(baseline.hardVetoRules?.vetoOutsource))
  const [vetoHeadhunter, setVetoHeadhunter] = useState(Boolean(baseline.hardVetoRules?.vetoHeadhunter))
  const [vetoSingleRest, setVetoSingleRest] = useState(Boolean(baseline.hardVetoRules?.vetoSingleRest))
  const [vetoDegreeMismatch, setVetoDegreeMismatch] = useState(Boolean(baseline.hardVetoRules?.vetoDegreeMismatch))
  const [unseenWarnDays, setUnseenWarnDays] = useState(baseline.unseenWarnDays || 7)
  const [unseenDemoteDays, setUnseenDemoteDays] = useState(baseline.unseenDemoteDays || 14)

  const syncFromProps = () => {
    setUserDegree(baseline.userDegree || '')
    setHomeCity(baseline.homeCity || '')
    setDistrictsDraft((baseline.preferredDistricts || []).join(', '))
    setRemotePreference(baseline.remotePreference || 'ANY')
    setApplyCityToAllTracks(true)
    setVetoBlacklist(Boolean(baseline.hardVetoRules?.vetoBlacklist))
    setVetoOutsource(Boolean(baseline.hardVetoRules?.vetoOutsource))
    setVetoHeadhunter(Boolean(baseline.hardVetoRules?.vetoHeadhunter))
    setVetoSingleRest(Boolean(baseline.hardVetoRules?.vetoSingleRest))
    setVetoDegreeMismatch(Boolean(baseline.hardVetoRules?.vetoDegreeMismatch))
    setUnseenWarnDays(baseline.unseenWarnDays || 7)
    setUnseenDemoteDays(baseline.unseenDemoteDays || 14)
    setShowAdvancedDays(false)
  }

  const openModal = () => {
    syncFromProps()
    setOpen(true)
  }

  if (externalOpenSignal !== lastOpenSignal) {
    setLastOpenSignal(externalOpenSignal)
    if (externalOpenSignal > 0) openModal()
  }

  useEffect(() => {
    if (!open) return
    const handleEsc = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !saving) {
        event.preventDefault()
        setOpen(false)
      }
    }
    window.addEventListener('keydown', handleEsc)
    return () => window.removeEventListener('keydown', handleEsc)
  }, [open, saving])

  const summaryParts = [
    baseline.userDegree || null,
    baseline.homeCity || null,
  ].filter(Boolean) as string[]

  const handleSubmit = async () => {
    const parsedDistricts = districtsDraft
      .replace(/，/g, ',')
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean)
    const ok = await onSaveBaseline({
      userDegree,
      homeCity: homeCity.trim(),
      preferredDistricts: Array.from(new Set(parsedDistricts)),
      remotePreference,
      applyCityToAllTracks,
      hardVetoRules: {
        vetoBlacklist,
        vetoOutsource,
        vetoHeadhunter,
        vetoBelowFloorSalary: Boolean(baseline.hardVetoRules?.vetoBelowFloorSalary),
        vetoSingleRest,
        vetoDegreeMismatch,
      },
      unseenWarnDays: Math.max(1, Math.min(90, unseenWarnDays || 7)),
      unseenDemoteDays: Math.max(Math.max(1, unseenWarnDays || 7), Math.min(180, unseenDemoteDays || 14)),
    })
    if (ok) {
      setOpen(false)
    }
  }

  return (
    <>
      <button
        type="button"
        onClick={openModal}
        title={
          summaryParts.length > 0
            ? `通用个人设置（${summaryParts.join(' · ')}）· 点击配置本人学历、默认城市与全岗通用红线`
            : '配置本人学历、默认城市与全岗通用红线'
        }
        className="inline-flex h-9 items-center gap-1.5 rounded-full border border-[#d7e0ec]/90 dark:border-white/[0.12] bg-white/90 dark:bg-[#1a2232]/90 shadow-xs hover:border-teal-400/70 hover:bg-teal-50/70 dark:hover:bg-teal-500/10 px-3 text-xs font-medium text-foreground transition-colors cursor-pointer whitespace-nowrap shrink-0"
      >
        <UserRound className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400 shrink-0" />
        <span>通用设置</span>
        {summaryParts.length > 0 && (
          <span className="hidden 2xl:inline-flex items-center text-[11px] font-normal text-muted-foreground border-l border-slate-200 dark:border-white/15 pl-1.5 max-w-[120px] truncate privacy-mask">
            {summaryParts.join(' · ')}
          </span>
        )}
      </button>

      {open && typeof document !== 'undefined' && createPortal(
        <div
          className="fixed inset-0 z-[9990] flex items-center justify-center bg-slate-950/45 dark:bg-black/65 p-4 backdrop-blur-[2px] animate-in fade-in duration-150"
          role="dialog"
          aria-modal="true"
          aria-label="通用个人设置"
          onMouseDown={(e) => {
            if (e.target === e.currentTarget && !saving) setOpen(false)
          }}
        >
          <div className="celadon-corners w-full max-w-lg max-h-[88vh] overflow-y-auto rounded-2xl border border-[#d7e0ec] dark:border-white/[0.12] bg-white dark:bg-[#171d29] shadow-2xl animate-in zoom-in-95 duration-150">
            <div className="sticky top-0 z-10 flex items-center justify-between gap-3 border-b border-slate-100 dark:border-white/10 bg-white/95 dark:bg-[#161c28]/95 backdrop-blur px-5 py-3.5">
              <div>
                <h2 className="text-base font-bold text-foreground flex items-center gap-2">
                  <UserRound className="h-4 w-4 text-teal-600 dark:text-teal-400" />
                  <span>通用个人设置</span>
                </h2>
                <p className="text-xs text-muted-foreground mt-0.5">
                  {trackCount > 1
                    ? `保存后将同步更新全部 ${trackCount} 个求职岗位的个人基础信息与通用红线，不影响各岗独立的技能、薪资与权重。`
                    : '设置本人学历、默认城市与通用避坑红线；后续新建其他求职岗位时会自动继承这些默认值。'}
                </p>
              </div>
              <button
                type="button"
                disabled={saving}
                onClick={() => setOpen(false)}
                className="rounded-lg p-1.5 text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10"
                aria-label="关闭"
              >
                <X className="h-4 w-4" />
              </button>
            </div>

            <div className="p-5 space-y-4">
              {/* 1. 本人实际学历 */}
              <div className="space-y-1.5">
                <Label className="text-xs font-semibold">本人实际学历</Label>
                <div className="flex flex-wrap gap-1.5 privacy-mask">
                  {DEGREE_OPTS.map((opt) => {
                    const active = userDegree === opt.value
                    return (
                      <button
                        key={opt.value || 'none'}
                        type="button"
                        onClick={() => setUserDegree(opt.value)}
                        className={`rounded-full px-3 py-1 text-xs font-medium border transition-colors ${
                          active
                            ? 'border-teal-600 bg-teal-600 text-white'
                            : 'border-slate-300 dark:border-white/15 bg-white dark:bg-white/5 hover:border-teal-400'
                        }`}
                      >
                        {opt.label}
                      </button>
                    )
                  })}
                </div>
              </div>

              {/* 2. 默认常驻城市与办公偏好 */}
              <div className="space-y-2.5 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] p-3.5">
                <div className="flex items-center justify-between gap-2">
                  <Label className="text-xs font-semibold flex items-center gap-1">
                    <MapPin className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400" />
                    默认常驻城市与办公偏好
                  </Label>
                  {trackCount > 1 && (
                    <label className="inline-flex items-center gap-1.5 text-[11px] text-muted-foreground cursor-pointer select-none">
                      <input
                        type="checkbox"
                        checked={applyCityToAllTracks}
                        onChange={(e) => setApplyCityToAllTracks(e.target.checked)}
                        className="h-3.5 w-3.5 accent-teal-600"
                      />
                      <span>覆盖全部岗位城市</span>
                    </label>
                  )}
                </div>
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                  <div className="space-y-1">
                    <Label className="text-[11px] text-muted-foreground">默认城市</Label>
                    <Input
                      list="baseline-city-list"
                      autoComplete="off"
                      value={homeCity}
                      onChange={(e) => setHomeCity(e.target.value)}
                      placeholder="如：南宁、深圳、杭州、全国"
                      className="h-8 text-xs bg-white dark:bg-white/5 privacy-mask"
                    />
                    <datalist id="baseline-city-list">
                      {cities.slice(0, 60).map((c) => (
                        <option key={c} value={c} />
                      ))}
                    </datalist>
                  </div>
                  <div className="space-y-1">
                    <Label className="text-[11px] text-muted-foreground">意向商圈 / 行政区（逗号分隔）</Label>
                    <Input
                      autoComplete="off"
                      value={districtsDraft}
                      onChange={(e) => setDistrictsDraft(e.target.value)}
                      placeholder="如：青秀区, 高新区"
                      className="h-8 text-xs bg-white dark:bg-white/5 privacy-mask"
                    />
                  </div>
                </div>
                <div className="pt-2 border-t border-slate-200/70 dark:border-white/10">
                  <CommuteOriginField
                    city={homeCity}
                    preferredDistricts={districtsDraft.split(/[,，、\s]+/).map((s) => s.trim()).filter(Boolean)}
                    compact
                    showMapShortcut
                  />
                </div>
                <div className="flex flex-wrap gap-1.5 pt-0.5">
                  {REMOTE_OPTS.map((opt) => {
                    const active = remotePreference === opt.value
                    return (
                      <button
                        key={opt.value}
                        type="button"
                        onClick={() => setRemotePreference(opt.value)}
                        className={`rounded-full px-3 py-1 text-xs font-medium border transition-colors ${
                          active
                            ? 'border-emerald-600 bg-emerald-600 text-white'
                            : 'border-slate-300 dark:border-white/15 bg-white dark:bg-white/5 hover:border-emerald-400'
                        }`}
                      >
                        {opt.label}
                      </button>
                    )
                  })}
                </div>
              </div>

              {/* 3. 通用硬红线 */}
              <div className="space-y-2">
                <Label className="text-xs font-semibold flex items-center gap-1">
                  <ShieldAlert className="h-3.5 w-3.5 text-rose-500" />
                  通用避坑红线{trackCount > 1 ? '（全岗位共享）' : ''}
                </Label>
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                  {[
                    { checked: vetoBlacklist, set: setVetoBlacklist, label: '命中黑名单公司/岗位/HR' },
                    { checked: vetoOutsource, set: setVetoOutsource, label: '排除外包 / 驻场 / 劳务派遣' },
                    { checked: vetoHeadhunter, set: setVetoHeadhunter, label: '排除猎头代招岗位' },
                    { checked: vetoSingleRest, set: setVetoSingleRest, label: '排除明确单休岗位' },
                    { checked: vetoDegreeMismatch, set: setVetoDegreeMismatch, label: '严格按学历红线拦截（超学历直接判 D）' },
                  ].map((item) => (
                    <label
                      key={item.label}
                      className={`flex items-center gap-2 rounded-xl border px-3 py-2 text-xs cursor-pointer transition-colors ${
                        item.checked
                          ? 'border-rose-500/40 bg-rose-500/[0.06] text-foreground'
                          : 'border-slate-200 dark:border-white/10 text-muted-foreground'
                      }`}
                    >
                      <input
                        type="checkbox"
                        checked={item.checked}
                        onChange={(e) => item.set(e.target.checked)}
                        className="h-3.5 w-3.5 accent-rose-500"
                      />
                      <span className="font-medium">{item.label}</span>
                    </label>
                  ))}
                </div>

                <Link
                  href="/env-config?tab=blacklist"
                  onClick={() => setOpen(false)}
                  className="flex items-center justify-between rounded-xl border border-amber-500/25 bg-amber-500/[0.06] px-3 py-2 text-xs text-amber-800 dark:text-amber-200 hover:bg-amber-500/10 transition-colors"
                >
                  <span>管理现东家 / 公司屏蔽黑名单</span>
                  <ArrowRight className="h-3.5 w-3.5 shrink-0" />
                </Link>
              </div>

              {/* 4. 高级：岗位久未出现提醒天数（默认折叠） */}
              <div className="rounded-xl border border-slate-200/80 dark:border-white/10 px-3.5 py-2.5">
                <button
                  type="button"
                  onClick={() => setShowAdvancedDays((v) => !v)}
                  className="w-full flex items-center justify-between gap-2 text-xs font-medium text-muted-foreground hover:text-foreground transition-colors"
                >
                  <span className="inline-flex items-center gap-1.5">
                    <SlidersHorizontal className="h-3.5 w-3.5" />
                    <span>高级：岗位久未出现提醒天数</span>
                  </span>
                  <span className="inline-flex items-center gap-1 text-[11px] tabular-nums">
                    <span>{unseenWarnDays}天提示 / {unseenDemoteDays}天沉降</span>
                    <ChevronDown className={`h-3.5 w-3.5 transition-transform ${showAdvancedDays ? 'rotate-180' : ''}`} />
                  </span>
                </button>
                {showAdvancedDays && (
                  <div className="grid grid-cols-2 gap-3 pt-3 mt-2.5 border-t border-slate-100 dark:border-white/10">
                    <div className="space-y-1">
                      <Label className="text-[11px] font-semibold">「近期未见」提示天数</Label>
                      <Input
                        type="number"
                        min={1}
                        max={90}
                        value={unseenWarnDays}
                        onChange={(e) => setUnseenWarnDays(Math.max(1, Number(e.target.value) || 7))}
                        className="h-8 text-xs"
                      />
                    </div>
                    <div className="space-y-1">
                      <Label className="text-[11px] font-semibold">默认推荐沉降天数</Label>
                      <Input
                        type="number"
                        min={1}
                        max={180}
                        value={unseenDemoteDays}
                        onChange={(e) => setUnseenDemoteDays(Math.max(1, Number(e.target.value) || 14))}
                        className="h-8 text-xs"
                      />
                    </div>
                  </div>
                )}
              </div>
            </div>

            <div className="sticky bottom-0 flex items-center justify-end gap-2 border-t border-slate-100 dark:border-white/10 bg-white/95 dark:bg-[#161c28]/95 px-5 py-3">
              <Button type="button" variant="ghost" size="sm" disabled={saving} onClick={() => setOpen(false)}>
                取消
              </Button>
              <Button
                type="button"
                size="sm"
                disabled={saving}
                onClick={() => void handleSubmit()}
                className="rounded-full bg-teal-600 hover:bg-teal-700 text-white px-4 text-xs"
              >
                {saving ? <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" /> : <Check className="mr-1.5 h-3.5 w-3.5" />}
                {trackCount > 1 ? `保存并同步至全部 ${trackCount} 个岗位` : '保存通用设置'}
              </Button>
            </div>
          </div>
        </div>,
        document.body
      )}
    </>
  )
}
