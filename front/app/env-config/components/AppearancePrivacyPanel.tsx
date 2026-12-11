'use client'

import { useEffect, useRef, useState, useSyncExternalStore } from 'react'
import { useTheme } from 'next-themes'
import {
  Check,
  Database,
  Eye,
  EyeOff,
  Globe,
  Loader2,
  Minimize2,
  Monitor,
  Palette,
  Power,
  ShieldCheck,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { Switch } from '@/components/ui/switch'
import PlatformBrandLogo from '@/app/components/PlatformBrandLogo'
import BrowserEngineSettingsCard from './BrowserEngineSettingsCard'
import { API_BASE } from '@/lib/api'
import {
  CHART_MOTION_CHANGED_EVENT,
  isChartMotionReduced,
  setChartMotionReduced,
  syncChartMotionAttribute,
} from '@/lib/motion'
import {
  PLATFORM_VISIBILITY_CHANGED_EVENT,
  notifyPlatformVisibilityChanged,
} from '@/lib/platforms'
import { usePrivacy } from '@/app/components/PrivacyProvider'
import {
  SteamingRiceBowlIcon,
  triggerWhaleRiceFeast,
  useWhaleRiceCounter,
} from '@/app/components/WhaleThemeArt'
import {
  CLOSE_BEHAVIOR_CHANGED_EVENT,
  type DesktopCloseBehavior,
  getDesktopCloseBehavior,
  isTauriDesktop,
  setDesktopCloseBehavior,
} from '@/lib/desktop-bridge'

const THEME_CARDS = [
  {
    id: 'celadon',
    name: '宋瓷天青',
    badge: '默认',
    desc: '汝窑青白玉瓷底色搭配朱砂细线点睛，温润耐看，适合长时间求职研判。',
    previewBg: 'bg-[#ebf0ec]',
    previewCard: 'bg-[#fdfdfb] border-[#d2ddd5]',
    previewAccent: 'bg-[#196b67]',
    previewSubAccent: 'bg-[#c84b37]',
  },
  {
    id: 'whale',
    name: '大肥鱼',
    badge: '蓝鲸女仆',
    desc: '海雾浅蓝与深海藏蓝鎏金配色，侧栏立绘伴读，陪你轻松挑好岗。',
    previewBg: 'bg-[#ebf2fa]',
    previewCard: 'bg-[#fdfeff] border-[#cadaf0]',
    previewAccent: 'bg-[#3262ae]',
    previewSubAccent: 'bg-[#c5a059]',
  },
  {
    id: 'light',
    name: '经典冷灰',
    badge: '现代浅色',
    desc: '经典冷灰画布与高对比纯白前景卡片，清爽克制，适合明亮办公环境。',
    previewBg: 'bg-[#e9eef5]',
    previewCard: 'bg-white border-[#d7e0ec]',
    previewAccent: 'bg-[#2563eb]',
    previewSubAccent: 'bg-[#0ea5e9]',
  },
  {
    id: 'dark',
    name: '深邃冷炭',
    badge: '暗夜护眼',
    desc: '低眩光冷炭深底搭配柔和高亮边框，适合夜间复盘与低光环境浏览。',
    previewBg: 'bg-[#080b11]',
    previewCard: 'bg-[#171d29] border-white/15',
    previewAccent: 'bg-[#3b82f6]',
    previewSubAccent: 'bg-[#2dd4bf]',
  },
] as const

const CLOSE_BEHAVIOR_OPTIONS: ReadonlyArray<{
  id: DesktopCloseBehavior
  title: string
  badge?: string
  desc: string
  icon: 'ask' | 'tray' | 'exit'
}> = [
  {
    id: 'ask',
    title: '每次询问',
    badge: '默认',
    desc: '点击关闭按钮时弹窗确认，可临时选择收起到托盘或直接退出，也可顺手勾选记住选择。',
    icon: 'ask',
  },
  {
    id: 'tray',
    title: '最小化到托盘',
    badge: '后台运行',
    desc: '直接隐藏到右下角系统托盘小图标，继续保持扫岗监控、自动拉取与 AI 分析运行。',
    icon: 'tray',
  },
  {
    id: 'exit',
    title: '直接退出',
    desc: '立即优雅停止本地服务并关闭择栖，已保存的岗位、简历与设置数据不受影响。',
    icon: 'exit',
  },
]

const emptySubscribe = () => () => {}

export default function AppearancePrivacyPanel() {
  const { theme, setTheme } = useTheme()
  const { privacyMode, setPrivacyMode } = usePrivacy()
  const [sidebarPlatforms, setSidebarPlatforms] = useState<
    Array<{
      platform: string
      displayName: string
      shortLabel: string
      overseas?: boolean
      requiresLogin?: boolean
      hidden: boolean
      enabled: boolean
    }>
  >([])
  const [togglingPlatform, setTogglingPlatform] = useState<string | null>(null)
  const [visibilityNotice, setVisibilityNotice] = useState<string | null>(null)

  useEffect(() => {
    let active = true
    const load = async () => {
      try {
        const res = await fetch(`${API_BASE}/api/scoring/platforms/visibility`, { cache: 'no-store' })
        if (!res.ok) return
        const data = await res.json().catch(() => ({}))
        const list = Array.isArray(data.platforms) ? data.platforms : data.optionalPlatforms
        if (active && Array.isArray(list)) {
          setSidebarPlatforms(list)
        }
      } catch {
        // 静默忽略
      }
    }
    void load()
    const onChanged = () => {
      void load()
    }
    window.addEventListener(PLATFORM_VISIBILITY_CHANGED_EVENT, onChanged)
    return () => {
      active = false
      window.removeEventListener(PLATFORM_VISIBILITY_CHANGED_EVENT, onChanged)
    }
  }, [])

  const visiblePlatformCount = sidebarPlatforms.filter((item) => !item.hidden).length

  const handleTogglePlatformVisibility = async (platform: string, showInMainList: boolean) => {
    if (togglingPlatform) return
    if (!showInMainList && visiblePlatformCount <= 1) {
      setVisibilityNotice('至少保留 1 个主显招聘平台，不能全部收进隐藏分组')
      return
    }
    setTogglingPlatform(platform)
    setVisibilityNotice(null)
    try {
      const res = await fetch(`${API_BASE}/api/scoring/platforms/visibility`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ platform, hidden: !showInMainList }),
      })
      const data = await res.json().catch(() => ({}))
      if (res.ok && data.success) {
        const list = Array.isArray(data.platforms) ? data.platforms : data.optionalPlatforms
        if (Array.isArray(list)) setSidebarPlatforms(list)
        notifyPlatformVisibilityChanged(
          Array.isArray(data.hiddenPlatforms) ? data.hiddenPlatforms : undefined
        )
        setVisibilityNotice(
          showInMainList ? '已恢复到左侧「招聘平台」主列表' : '已收纳到侧栏「已隐藏平台」折叠分组，首页将静默该平台'
        )
      } else if (data?.message) {
        setVisibilityNotice(data.message)
      }
    } catch {
      setVisibilityNotice('保存平台显示设置失败，请检查后端连接')
    } finally {
      setTogglingPlatform(null)
    }
  }
  const { count: whaleRiceCount, feedRice, rankLabel } = useWhaleRiceCounter()
  const mounted = useSyncExternalStore(emptySubscribe, () => true, () => false)
  const [inDesktopApp, setInDesktopApp] = useState(false)
  const [closeBehavior, setCloseBehaviorState] = useState<DesktopCloseBehavior>('ask')
  const [closeBehaviorReady, setCloseBehaviorReady] = useState(false)
  const [savingCloseBehavior, setSavingCloseBehavior] = useState(false)
  const [closeBehaviorSavedTip, setCloseBehaviorSavedTip] = useState(false)
  const [closeBehaviorError, setCloseBehaviorError] = useState<string | null>(null)
  const savedTipTimerRef = useRef<number | null>(null)

  useEffect(() => {
    return () => {
      if (savedTipTimerRef.current !== null) {
        window.clearTimeout(savedTipTimerRef.current)
      }
    }
  }, [])

  useEffect(() => {
    if (!isTauriDesktop()) {
      setInDesktopApp(false)
      return
    }
    setInDesktopApp(true)
    let active = true
    void getDesktopCloseBehavior()
      .then((val) => {
        if (active && val) {
          setCloseBehaviorState(val)
          setCloseBehaviorReady(true)
        }
      })
      .catch(() => {
        if (active) setCloseBehaviorError('读取桌面端关闭行为设置失败')
      })

    const onChanged = (event: Event) => {
      const next = (event as CustomEvent<DesktopCloseBehavior>).detail
      if (next === 'ask' || next === 'tray' || next === 'exit') {
        setCloseBehaviorState(next)
        setCloseBehaviorReady(true)
      }
    }
    window.addEventListener(CLOSE_BEHAVIOR_CHANGED_EVENT, onChanged)
    return () => {
      active = false
      window.removeEventListener(CLOSE_BEHAVIOR_CHANGED_EVENT, onChanged)
    }
  }, [])

  const handleSelectCloseBehavior = async (next: DesktopCloseBehavior) => {
    if (!inDesktopApp || savingCloseBehavior || !closeBehaviorReady || next === closeBehavior) return
    setSavingCloseBehavior(true)
    setCloseBehaviorError(null)
    setCloseBehaviorSavedTip(false)
    try {
      const saved = await setDesktopCloseBehavior(next)
      setCloseBehaviorState(saved)
      setCloseBehaviorSavedTip(true)
      if (savedTipTimerRef.current !== null) {
        window.clearTimeout(savedTipTimerRef.current)
      }
      savedTipTimerRef.current = window.setTimeout(() => {
        savedTipTimerRef.current = null
        setCloseBehaviorSavedTip(false)
      }, 1800)
    } catch (err) {
      setCloseBehaviorError(err instanceof Error ? err.message : '保存关闭行为设置失败')
    } finally {
      setSavingCloseBehavior(false)
    }
  }

  const currentTheme = mounted ? theme || 'celadon' : 'celadon'

  const [reduceChartMotion, setReduceChartMotionState] = useState(false)

  useEffect(() => {
    syncChartMotionAttribute()
    setReduceChartMotionState(isChartMotionReduced())
    const onMotionChanged = () => setReduceChartMotionState(isChartMotionReduced())
    window.addEventListener(CHART_MOTION_CHANGED_EVENT, onMotionChanged)
    return () => window.removeEventListener(CHART_MOTION_CHANGED_EVENT, onMotionChanged)
  }, [])

  return (
    <div className="space-y-5 animate-in fade-in slide-in-from-bottom-4 duration-300">
      {/* 1. 界面皮肤 */}
      <Card>
        <CardHeader className="pb-3">
          <CardTitle className="flex items-center gap-2 text-base">
            <Palette className="h-4 w-4 text-primary" />
            <span>界面皮肤</span>
            <span className="text-xs font-normal text-muted-foreground">与左下角快捷切换实时同步</span>
          </CardTitle>
        </CardHeader>
        <CardContent className="space-y-3.5">
          <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-4">
            {THEME_CARDS.map((opt) => {
              const active = currentTheme === opt.id
              const isWhaleCard = opt.id === 'whale'
              return (
                <button
                  key={opt.id}
                  type="button"
                  onClick={() => setTheme(opt.id)}
                  className={`text-left rounded-2xl border p-3.5 transition-all space-y-3 cursor-pointer ${
                    active
                      ? 'border-primary ring-2 ring-primary/20 bg-primary/[0.03]'
                      : 'border-slate-200/80 dark:border-white/10 hover:border-primary/40 bg-white/60 dark:bg-white/[0.02]'
                  }`}
                >
                  {/* 迷你界面色板预览 */}
                  <div className={`relative h-20 rounded-xl p-2.5 flex gap-2 border border-black/5 overflow-hidden ${opt.previewBg}`}>
                    <div
                      className={`w-1/4 rounded-lg border ${opt.previewCard} p-1.5 flex flex-col justify-between`}
                      style={
                        isWhaleCard
                          ? {
                              backgroundImage:
                                'repeating-linear-gradient(90deg, rgba(80,114,167,0.08) 0px, rgba(80,114,167,0.08) 1px, transparent 1px, transparent 5px)',
                            }
                          : undefined
                      }
                    >
                      <div className={`h-1.5 w-full rounded-full ${opt.previewAccent}`} />
                      <div className={`h-1.5 w-2/3 rounded-full opacity-80 ${opt.previewSubAccent}`} />
                    </div>
                    <div className={`relative flex-1 rounded-lg border ${opt.previewCard} p-2 flex flex-col justify-between`}>
                      <div className="flex items-center gap-1.5">
                        <span className={`h-2 w-8 rounded-full ${opt.previewAccent}`} />
                        <span className="h-2 w-10 rounded-full bg-slate-300/60 dark:bg-white/15" />
                      </div>
                      <div className="grid grid-cols-2 gap-1.5">
                        <div className={`h-5 rounded ${isWhaleCard ? 'bg-[#232949]/90' : 'bg-slate-200/60 dark:bg-white/10'}`} />
                        <div className={`h-5 rounded ${isWhaleCard ? 'bg-[#e6effa]' : 'bg-slate-200/60 dark:bg-white/10'}`} />
                      </div>
                      {isWhaleCard && (
                        <img
                          src="/whale-hehe.webp"
                          alt=""
                          draggable={false}
                          aria-hidden="true"
                          className="pointer-events-none select-none absolute right-1 bottom-0.5 h-10 w-auto object-contain opacity-95"
                        />
                      )}
                    </div>
                  </div>

                  <div className="space-y-1">
                    <div className="flex items-center justify-between gap-2">
                      <div className="flex items-center gap-1.5 min-w-0">
                        <span className="text-sm font-semibold text-foreground truncate">{opt.name}</span>
                        <span className="rounded-full bg-muted px-2 py-0.5 text-[10px] font-medium text-muted-foreground shrink-0">
                          {opt.badge}
                        </span>
                      </div>
                      {active && (
                        <span className="inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-full bg-primary text-primary-foreground">
                          <Check className="h-3 w-3 stroke-[3]" />
                        </span>
                      )}
                    </div>
                    <p className="text-xs leading-5 text-muted-foreground">{opt.desc}</p>
                  </div>
                </button>
              )
            })}
          </div>

          {/* 仅在大肥鱼皮肤激活时露面的大白饭补给条 */}
          {currentTheme === 'whale' && (
            <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-[#c5a059]/45 bg-[#fbf6ea] px-3.5 py-2.5 text-xs">
              <div className="flex items-center gap-2.5 min-w-0">
                <img
                  src="/whale-tea.webp"
                  alt=""
                  draggable={false}
                  aria-hidden="true"
                  className="pointer-events-none select-none h-11 w-auto shrink-0 object-contain"
                />
                <div className="min-w-0 space-y-0.5">
                  <div className="flex flex-wrap items-center gap-1.5 font-semibold text-[#1e2543]">
                    <span>大肥鱼值班中 · 大白饭补给</span>
                    <span className="rounded-full bg-[#232949] px-2 py-0.5 text-[10px] font-medium text-[#f7e4ba] tabular-nums">
                      {rankLabel} · 已投喂 {whaleRiceCount} 碗
                    </span>
                  </div>
                  <p className="text-[11px] text-[#57492e]">
                    在任意页面空白处键入{' '}
                    <code className="rounded bg-white/80 px-1 py-0.5 font-mono text-[10.5px] text-[#3262ae]">dabaifan</code>{' '}
                    或点击右侧按钮，就能给大肥鱼端上一份热乎乎的大白饭。
                  </p>
                </div>
              </div>
              <Button
                type="button"
                size="sm"
                variant="outline"
                onClick={() => {
                  const { next } = feedRice(1)
                  triggerWhaleRiceFeast(`热乎乎的大白饭上桌啦！已累计投喂大肥鱼 ${next} 碗，干饭看岗两不误~`)
                }}
                className="h-8 rounded-xl border-[#c5a059]/60 bg-[#232949] text-[#f7e4ba] hover:bg-[#2e3761] hover:text-[#fff1cf] text-xs shrink-0"
              >
                <SteamingRiceBowlIcon className="mr-1.5 h-3.5 w-3.5" />
                投喂一碗大白饭
              </Button>
            </div>
          )}

          {/* 应用内图表与数据过渡动效控制（独立于 Windows 性能模式的全局窗口动画开关） */}
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/60 dark:bg-white/[0.02] px-3.5 py-2.5">
            <div className="min-w-0 space-y-0.5">
              <div className="text-xs font-semibold text-foreground">减弱图表与数据过渡动效</div>
              <p className="text-[11px] text-muted-foreground leading-5">
                默认关闭（切换平台/岗位方向时保留温和的柱形变形与数字滚动，不受 Windows 关闭系统动画的影响）；开启后全部统计图表立即秒切。
              </p>
            </div>
            <Switch
              checked={reduceChartMotion}
              onCheckedChange={(checked) => {
                setReduceChartMotionState(checked)
                setChartMotionReduced(checked)
              }}
              aria-label="减弱图表与数据过渡动效"
            />
          </div>
        </CardContent>
      </Card>

      {/* 2. 隐私演示模式与脱敏保护 */}
      <Card>
        <CardHeader className="pb-3">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <CardTitle className="flex items-center gap-2 text-base">
              {privacyMode ? (
                <EyeOff className="h-4 w-4 text-amber-600 dark:text-amber-400" />
              ) : (
                <Eye className="h-4 w-4 text-primary" />
              )}
              <span>隐私演示与数据脱敏保护</span>
            </CardTitle>
            <div className="flex items-center gap-2.5">
              <span className={`text-xs font-medium ${privacyMode ? 'text-amber-700 dark:text-amber-300' : 'text-muted-foreground'}`}>
                {privacyMode ? '隐私打码已开启' : '隐私打码未开启'}
              </span>
              <Switch
                checked={privacyMode}
                onCheckedChange={setPrivacyMode}
                aria-label="隐私演示模式开关"
              />
            </div>
          </div>
        </CardHeader>
        <CardContent className="space-y-3 text-xs text-muted-foreground leading-6">
          <div className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/70 dark:bg-white/[0.02] p-3.5 space-y-2">
            <div className="flex flex-wrap items-center justify-between gap-2 text-foreground font-medium">
              <span>工位防窥 / 录屏演示一键遮蔽</span>
              <kbd className="rounded-md border border-slate-300 dark:border-white/20 bg-white dark:bg-white/10 px-2 py-0.5 font-mono text-[11px] text-foreground">
                Alt + P
              </kbd>
            </div>
            <p>
              开启后，全站展示的简历文件名与正文、期望薪资、谈薪笔记、公司黑名单及所有 API 密钥会自动毛玻璃遮蔽并禁止明文展开。
            </p>
          </div>

          <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <div className="rounded-xl border border-emerald-500/25 bg-emerald-500/[0.04] p-3.5 flex items-start gap-2.5">
              <ShieldCheck className="h-4 w-4 text-emerald-600 dark:text-emerald-400 shrink-0 mt-0.5" />
              <div className="space-y-0.5">
                <div className="font-semibold text-foreground">外发大模型前自动本地脱敏</div>
                <p className="text-[11.5px]">
                  简历正文、HR 聊天记录与面试纪要发送至外部 LLM 前，会先经本地脱敏器剥离手机号、座机、邮箱与证件号。
                </p>
              </div>
            </div>

            <div className="rounded-xl border border-primary/20 bg-primary/[0.04] p-3.5 flex items-start gap-2.5">
              <Database className="h-4 w-4 text-primary shrink-0 mt-0.5" />
              <div className="space-y-0.5">
                <div className="font-semibold text-foreground">100% 本地存储 · 零云端上报</div>
                <p className="text-[11.5px]">
                  全部岗位记录、AI 报告、简历档案与密钥均保存在本机 SQLite（<code className="font-mono text-[11px]">db/zeqi.db</code>）与本地数据目录，仅监听 <code className="font-mono text-[11px]">127.0.0.1</code>。
                </p>
              </div>
            </div>
          </div>
        </CardContent>
      </Card>

      {/* 3. 桌面窗口关闭行为 */}
      <Card>
        <CardHeader className="pb-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <CardTitle className="flex items-center gap-2 text-base">
              <Monitor className="h-4 w-4 text-primary" />
              <span>窗口关闭行为</span>
              <span className="text-xs font-normal text-muted-foreground">点击右上角 × 时执行的操作</span>
            </CardTitle>
            {inDesktopApp ? (
              <span className="inline-flex items-center gap-1 text-xs text-muted-foreground">
                {savingCloseBehavior ? (
                  <>
                    <Loader2 className="h-3.5 w-3.5 animate-spin text-primary" />
                    <span>保存中…</span>
                  </>
                ) : closeBehaviorSavedTip ? (
                  <span className="rounded-full bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 px-2.5 py-0.5 text-[11px] font-medium">
                    已实时保存
                  </span>
                ) : (
                  <span className="text-[11px]">即改即存</span>
                )}
              </span>
            ) : (
              <span className="rounded-full bg-slate-200/75 dark:bg-white/10 px-2.5 py-0.5 text-[11px] font-medium text-muted-foreground">
                仅桌面客户端生效
              </span>
            )}
          </div>
        </CardHeader>
        <CardContent className="space-y-2.5">
          <div className="grid grid-cols-1 sm:grid-cols-3 gap-3" role="radiogroup" aria-label="窗口关闭行为">
            {CLOSE_BEHAVIOR_OPTIONS.map((opt) => {
              const active = closeBehavior === opt.id
              const disabled = !inDesktopApp || !closeBehaviorReady || savingCloseBehavior
              return (
                <button
                  key={opt.id}
                  type="button"
                  role="radio"
                  aria-checked={active}
                  disabled={disabled}
                  onClick={() => void handleSelectCloseBehavior(opt.id)}
                  className={`text-left rounded-xl border p-3.5 transition-all space-y-1.5 ${
                    disabled ? 'opacity-60 cursor-not-allowed' : 'cursor-pointer'
                  } ${
                    active && inDesktopApp
                      ? 'border-primary ring-2 ring-primary/15 bg-primary/[0.04]'
                      : 'border-slate-200/80 dark:border-white/10 bg-white/60 dark:bg-white/[0.02] hover:border-primary/40'
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-1.5 min-w-0">
                      {opt.icon === 'tray' ? (
                        <Minimize2 className="h-3.5 w-3.5 text-primary shrink-0" />
                      ) : opt.icon === 'exit' ? (
                        <Power className="h-3.5 w-3.5 text-muted-foreground shrink-0" />
                      ) : (
                        <Monitor className="h-3.5 w-3.5 text-primary shrink-0" />
                      )}
                      <span className="text-sm font-semibold text-foreground truncate">{opt.title}</span>
                      {opt.badge && (
                        <span className="rounded-full bg-muted px-2 py-0 text-[10px] font-medium text-muted-foreground shrink-0">
                          {opt.badge}
                        </span>
                      )}
                    </div>
                    {active && inDesktopApp && (
                      <span className="inline-flex h-4 w-4 shrink-0 items-center justify-center rounded-full bg-primary text-primary-foreground">
                        <Check className="h-2.5 w-2.5 stroke-[3]" />
                      </span>
                    )}
                  </div>
                  <p className="text-xs leading-5 text-muted-foreground">{opt.desc}</p>
                </button>
              )
            })}
          </div>
          {!inDesktopApp && (
            <p className="text-[11.5px] text-muted-foreground">
              当前在浏览器标签页中打开，窗口关闭由浏览器控制；使用择栖 Windows 桌面客户端时可在此随时切换。右键右下角系统托盘图标可始终直接退出。
            </p>
          )}
          {closeBehaviorError && (
            <p role="alert" className="text-xs text-amber-700 dark:text-amber-300">
              {closeBehaviorError}
            </p>
          )}
        </CardContent>
      </Card>

      {/* 4. 采集浏览器内核兜底切换与网络代理 */}
      <BrowserEngineSettingsCard />

      {/* 招聘平台侧栏管理（6 平台默认全显，任意不常用平台可收进隐藏折叠分组） */}
      <Card className="border-border/80 bg-card/85 shadow-sm">
        <CardHeader className="pb-3">
          <div className="flex items-center gap-2">
            <Globe className="h-4 w-4 text-primary" />
            <CardTitle className="text-base">招聘平台侧栏管理</CardTitle>
          </div>
          <p className="text-xs text-muted-foreground mt-1">
            全部 6 个招聘平台默认展示在左侧「招聘平台」栏；关闭开关即可将其收纳进侧栏「已隐藏平台」折叠分组并在首页静默（也可直接在侧栏悬停一键收纳或移回）。
          </p>
        </CardHeader>
        <CardContent className="space-y-2.5">
          {sidebarPlatforms.length === 0 ? (
            <div className="text-xs text-muted-foreground">正在加载平台列表...</div>
          ) : (
            <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
              {sidebarPlatforms.map((item) => {
                const isLastVisible = !item.hidden && visiblePlatformCount <= 1
                return (
                  <div
                    key={item.platform}
                    className="flex items-center justify-between gap-3 rounded-xl border border-border/70 bg-background/70 px-3.5 py-2.5"
                  >
                    <div className="flex items-center gap-2.5 min-w-0">
                      <PlatformBrandLogo platform={item.platform} className="h-7 w-7 rounded-lg shrink-0" />
                      <div className="min-w-0">
                        <div className="flex items-center gap-1.5">
                          <span className="text-sm font-semibold text-foreground truncate">{item.displayName}</span>
                          {item.overseas && (
                            <span className="rounded-full bg-indigo-500/12 px-1.5 py-0.2 text-[10px] font-medium text-indigo-700 dark:text-indigo-300">
                              出海/海外
                            </span>
                          )}
                          {item.requiresLogin === false && (
                            <span className="rounded-full bg-teal-500/12 px-1.5 py-0.2 text-[10px] font-medium text-teal-700 dark:text-teal-300">
                              免登录
                            </span>
                          )}
                        </div>
                        <p className="text-[11px] text-muted-foreground mt-0.5 truncate">
                          {item.hidden ? '已收纳在「已隐藏平台」折叠分组' : '显示在主侧栏与首页总览'}
                        </p>
                      </div>
                    </div>
                    <Switch
                      aria-label={`显示或隐藏 ${item.displayName}`}
                      checked={!item.hidden}
                      disabled={togglingPlatform === item.platform || isLastVisible}
                      onCheckedChange={(checked) => void handleTogglePlatformVisibility(item.platform, checked)}
                    />
                  </div>
                )
              })}
            </div>
          )}
          {visibilityNotice && (
            <p className="text-xs text-primary">{visibilityNotice}</p>
          )}
        </CardContent>
      </Card>
    </div>
  )
}
