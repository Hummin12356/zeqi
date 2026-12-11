'use client'

import { useCallback, useEffect, useRef, useState } from 'react'
import {
  AlertTriangle,
  Check,
  Compass,
  FolderLock,
  Loader2,
  Network,
  RefreshCw,
  ShieldCheck,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { Card, CardContent, CardHeader, CardTitle } from '@/components/ui/card'
import { API_BASE } from '@/lib/api'

export type BrowserEngineMode =
  | 'BUNDLED_FIRST'
  | 'SYSTEM_FIRST'
  | 'SYSTEM_CHROME'
  | 'SYSTEM_EDGE'
  | 'CUSTOM'

export type BrowserProxyMode = 'DIRECT' | 'SYSTEM'

export interface DetectedBrowserDto {
  source: string
  label: string
  available: boolean
  path: string | null
  profileDirName: string
}

export interface BrowserSettingsDto {
  success: boolean
  engineMode: BrowserEngineMode
  engineModeLabel: string
  customPath: string
  proxyMode: BrowserProxyMode
  proxyModeLabel: string
  osFamily: 'windows' | 'macos' | 'linux'
  runMode: string
  customPathExample: string
  envOverrideActive: boolean
  envOverridePath: string
  detectedBrowsers: DetectedBrowserDto[]
  runtime: {
    running: boolean
    activeSource: string | null
    activeLabel: string | null
    activePath: string | null
    activeVersion: string | null
    activeProxyMode: BrowserProxyMode | null
    activeProfileDirName: string | null
    preferredNextSource: string | null
    preferredNextLabel: string | null
    preferredNextProfileDirName: string | null
    pendingApply: boolean
    fellBack: boolean
    busy: boolean
    busyReason: string | null
  }
}

export const BROWSER_SETTINGS_CHANGED_EVENT = 'zeqi:browser-settings-changed'

type BrowserSettingsDraft = Pick<BrowserSettingsDto, 'engineMode' | 'proxyMode' | 'customPath'>

const ENGINE_OPTIONS: ReadonlyArray<{
  id: BrowserEngineMode
  title: string
  badge?: string
  desc: string
  requiresSource?: 'SYSTEM_CHROME' | 'SYSTEM_EDGE'
}> = [
  {
    id: 'BUNDLED_FIRST',
    title: '内置浏览器优先',
    badge: '默认',
    desc: '优先使用择栖内置开源 Chromium，开箱即用且版本对齐；未内置或启动失败时自动回退本机 Chrome / Edge。',
  },
  {
    id: 'SYSTEM_FIRST',
    title: '本机 Chrome / Edge 优先',
    badge: '兼容兜底',
    desc: '若内置浏览器在 Boss 等平台频繁掉线或触发验证，可切换此项优先使用本机已装 Chrome / Edge（异常时回退内置）。',
  },
  {
    id: 'SYSTEM_CHROME',
    title: '仅指定本机 Google Chrome',
    desc: '固定调用电脑已安装的正式版 Google Chrome，不自动回退其他浏览器。',
    requiresSource: 'SYSTEM_CHROME',
  },
  {
    id: 'SYSTEM_EDGE',
    title: '仅指定系统 Microsoft Edge',
    desc: '固定调用系统安装的 Microsoft Edge，适合未安装 Chrome 时的定向测试。',
    requiresSource: 'SYSTEM_EDGE',
  },
  {
    id: 'CUSTOM',
    title: '自定义浏览器路径',
    desc: '手动指定本机 Chromium 系浏览器可执行文件路径（支持 Chrome / Edge / Chromium / Brave 等）。',
  },
]

const PROXY_OPTIONS: ReadonlyArray<{
  id: BrowserProxyMode
  title: string
  badge?: string
  desc: string
}> = [
  {
    id: 'DIRECT',
    title: '直连网络',
    badge: '默认',
    desc: '不经过系统代理，适合普通家庭/宽带网络，避免国内招聘账号出口 IP 漂移触发验证。',
  },
  {
    id: 'SYSTEM',
    title: '跟随系统代理',
    desc: '处于公司/校园代理网或本机已开启代理工具时可选。建议代理工具保持国内直连/规则模式，避免国内站走境外 IP。',
  },
]

export default function BrowserEngineSettingsCard() {
  const [data, setData] = useState<BrowserSettingsDto | null>(null)
  const [loading, setLoading] = useState(true)
  const [loadError, setLoadError] = useState<string | null>(null)

  const [draft, setDraft] = useState<Partial<BrowserSettingsDraft>>({})
  const readVersion = useRef(0)
  const engineMode = draft.engineMode ?? data?.engineMode ?? 'BUNDLED_FIRST'
  const customPath = draft.customPath ?? data?.customPath ?? ''
  const proxyMode = draft.proxyMode ?? data?.proxyMode ?? 'DIRECT'

  const [saving, setSaving] = useState(false)
  const [restarting, setRestarting] = useState(false)
  const [feedback, setFeedback] = useState<{ ok: boolean; text: string } | null>(null)

  const loadSettings = useCallback(async () => {
    const version = ++readVersion.current
    setLoadError(null)
    try {
      const res = await fetch(`${API_BASE}/api/browser/settings`, { cache: 'no-store' })
      const json = await res.json().catch(() => ({}))
      if (version !== readVersion.current) return
      if (!res.ok || !json.success) {
        setLoadError(json.message || '读取采集浏览器配置失败')
        return
      }
      setData(json as BrowserSettingsDto)
    } catch {
      if (version === readVersion.current) setLoadError('无法连接本机服务，请确认择栖后端正在运行')
    } finally {
      if (version === readVersion.current) setLoading(false)
    }
  }, [])

  useEffect(() => {
    void loadSettings()
    const onExternalChanged = () => {
      void loadSettings()
    }
    window.addEventListener(BROWSER_SETTINGS_CHANGED_EVENT, onExternalChanged)
    return () => window.removeEventListener(BROWSER_SETTINGS_CHANGED_EVENT, onExternalChanged)
  }, [loadSettings])

  const detectedMap = new Map<string, DetectedBrowserDto>(
    (data?.detectedBrowsers || []).map((b) => [b.source, b])
  )

  const updateDraft = <K extends keyof BrowserSettingsDraft,>(field: K, value: BrowserSettingsDraft[K]) => {
    setDraft((current) => {
      const next = { ...current, [field]: value }
      if (!saving && value === data?.[field]) delete next[field]
      return next
    })
  }

  const changes: Partial<BrowserSettingsDraft> = {}
  if (data && draft.engineMode !== undefined && engineMode !== data.engineMode) changes.engineMode = engineMode
  if (data && draft.proxyMode !== undefined && proxyMode !== data.proxyMode) changes.proxyMode = proxyMode
  if (data && engineMode === 'CUSTOM' && customPath.trim() !== data.customPath.trim()) {
    changes.customPath = customPath.trim()
  }
  const dirty = Object.keys(changes).length > 0

  const handleSave = async () => {
    if (saving || !dirty || (engineMode === 'CUSTOM' && !customPath.trim())) return
    const submitted = draft
    setSaving(true)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/browser/settings`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(changes),
      })
      const json = await res.json().catch(() => ({}))
      if (!res.ok || !json.success) {
        setFeedback({ ok: false, text: json.message || '保存配置失败，请检查路径或重试' })
        return
      }
      readVersion.current++
      setData(json as BrowserSettingsDto)
      setLoadError(null)
      setDraft((current) => {
        const next = { ...current }
        for (const key of Object.keys(changes) as (keyof BrowserSettingsDraft)[]) {
          if (current[key] === submitted[key]) delete next[key]
        }
        return next
      })
      setFeedback({ ok: true, text: json.message || '已保存采集浏览器与代理设置' })
      window.dispatchEvent(new CustomEvent(BROWSER_SETTINGS_CHANGED_EVENT))
    } catch {
      setFeedback({ ok: false, text: '保存失败，请检查本机服务连接' })
    } finally {
      setSaving(false)
    }
  }

  const handleRestartBrowser = async () => {
    if (restarting) return
    setRestarting(true)
    setFeedback(null)
    try {
      const res = await fetch(`${API_BASE}/api/browser/restart`, {
        method: 'POST',
      })
      const json = await res.json().catch(() => ({}))
      if (!res.ok || !json.success) {
        setFeedback({ ok: false, text: json.message || '当前无法重启采集浏览器，请稍后再试' })
        return
      }
      readVersion.current++
      setData(json as BrowserSettingsDto)
      setLoadError(null)
      setFeedback({ ok: true, text: json.message || '已安全关闭旧浏览器实例' })
      window.dispatchEvent(new CustomEvent(BROWSER_SETTINGS_CHANGED_EVENT))
    } catch {
      setFeedback({ ok: false, text: '重启请求失败，请检查本机服务连接' })
    } finally {
      setRestarting(false)
    }
  }

  const runtime = data?.runtime

  return (
    <Card className="border-border/80 bg-card/85 shadow-sm">
      <CardHeader className="pb-3">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <CardTitle className="flex items-center gap-2 text-base">
            <Compass className="h-4 w-4 text-primary" />
            <span>采集浏览器与网络</span>
            <span className="text-xs font-normal text-muted-foreground">
              内核兜底切换 · 独立数据目录 · 代理策略
            </span>
          </CardTitle>
          <button
            type="button"
            onClick={() => void loadSettings()}
            className="inline-flex items-center gap-1 rounded-full border border-border/80 bg-background/70 px-2.5 py-1 text-[11px] font-medium text-muted-foreground hover:text-foreground transition-colors cursor-pointer"
          >
            <RefreshCw className="h-3 w-3" />
            <span>刷新检测</span>
          </button>
        </div>
      </CardHeader>

      <CardContent className="space-y-4">
        {loadError && (
          <div role="alert" className="rounded-xl border border-amber-500/30 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-800 dark:text-amber-200">
            {loadError}
          </div>
        )}
        {loading ? (
          <div className="flex items-center gap-2 text-xs text-muted-foreground py-2">
            <Loader2 className="h-3.5 w-3.5 animate-spin text-primary" />
            <span>正在检测本机已安装的浏览器内核…</span>
          </div>
        ) : data && (
          <>
            {/* 当前运行状态条 */}
            <div className="flex flex-wrap items-center justify-between gap-2.5 rounded-xl border border-border/75 bg-background/75 px-3.5 py-2.5">
              <div className="min-w-0 space-y-0.5">
                <div className="flex flex-wrap items-center gap-2 text-xs font-medium text-foreground">
                  <span
                    className={`h-2 w-2 rounded-full shrink-0 ${
                      runtime?.running ? 'bg-emerald-500' : 'bg-slate-400'
                    }`}
                  />
                  {runtime?.running ? (
                    <span>
                      当前运行中：{runtime.activeLabel}
                      {runtime.activeVersion ? ` ${runtime.activeVersion}` : ''}
                    </span>
                  ) : (
                    <span>
                      当前待命中（下次拉起将优先使用：{runtime?.preferredNextLabel || '自动探测'}）
                    </span>
                  )}
                  {runtime?.fellBack && (
                    <span className="rounded-full bg-muted px-2 py-0.5 text-[10px] text-muted-foreground">
                      已自动回退至 {runtime.activeLabel} 运行
                    </span>
                  )}
                  {runtime?.pendingApply && (
                    <span className="rounded-full bg-amber-500/15 px-2 py-0.5 text-[10.5px] font-medium text-amber-700 dark:text-amber-300">
                      待重启生效
                    </span>
                  )}
                </div>
                <div className="flex flex-wrap items-center gap-x-3 gap-y-0.5 text-[11px] text-muted-foreground">
                  <span>
                    网络策略：{runtime?.running && runtime.activeProxyMode
                      ? runtime.activeProxyMode === 'SYSTEM'
                        ? '跟随系统代理'
                        : '直连'
                      : proxyMode === 'SYSTEM'
                      ? '跟随系统代理'
                      : '直连'}
                  </span>
                  <span className="inline-flex items-center gap-1">
                    <FolderLock className="h-3 w-3 shrink-0" />
                    独立数据目录：
                    <code className="font-mono text-[10.5px] privacy-mask">
                      {runtime?.running
                        ? runtime.activeProfileDirName
                        : runtime?.preferredNextProfileDirName || 'browser-data'}
                    </code>
                  </span>
                  {runtime?.busy && runtime.busyReason && (
                    <span className="text-amber-700 dark:text-amber-300">{runtime.busyReason}</span>
                  )}
                </div>
              </div>

              {runtime?.running && (
                <Button
                  type="button"
                  size="sm"
                  variant={runtime.pendingApply ? 'default' : 'outline'}
                  disabled={restarting || runtime.busy}
                  onClick={() => void handleRestartBrowser()}
                  className="h-8 text-xs shrink-0"
                >
                  {restarting ? (
                    <Loader2 className="h-3.5 w-3.5 animate-spin mr-1.5" />
                  ) : (
                    <RefreshCw className="h-3.5 w-3.5 mr-1.5" />
                  )}
                  <span>{runtime.pendingApply ? '安全重启以生效' : '安全重启采集浏览器'}</span>
                </Button>
              )}
            </div>

            {data?.envOverrideActive && (
              <div className="flex items-start gap-2 rounded-xl border border-amber-500/35 bg-amber-500/10 px-3.5 py-2.5 text-xs text-amber-800 dark:text-amber-200">
                <AlertTriangle className="h-4 w-4 shrink-0 mt-0.5" />
                <div className="space-y-0.5">
                  <div className="font-medium">环境变量 ZEQI_BROWSER_EXECUTABLE 生效中（最高优先级）</div>
                  <div className="text-[11px] opacity-90">
                    当前指向：<code className="font-mono privacy-mask">{data.envOverridePath}</code>。若希望改由下方页面开关控制，请先移除该环境变量后重启择栖。
                  </div>
                </div>
              </div>
            )}

            {/* 1. 浏览器内核选择 */}
            <div className="space-y-2">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-xs font-semibold text-foreground">浏览器内核策略</span>
                <div className="flex flex-wrap items-center gap-1.5 text-[11px] text-muted-foreground">
                  {(data?.detectedBrowsers || []).map((b) => (
                    <span
                      key={b.source}
                      className={`inline-flex items-center gap-1 rounded-full px-2 py-0.5 border ${
                        b.available
                          ? 'border-emerald-500/25 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                          : 'border-border/70 bg-muted/40 text-muted-foreground'
                      }`}
                    >
                      <span className={`h-1.5 w-1.5 rounded-full ${b.available ? 'bg-emerald-500' : 'bg-slate-400'}`} />
                      <span>{b.label}</span>
                      <span>{b.available ? '已就绪' : '未检测到'}</span>
                    </span>
                  ))}
                </div>
              </div>

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5" role="radiogroup" aria-label="浏览器内核策略">
                {ENGINE_OPTIONS.map((opt) => {
                  const active = engineMode === opt.id
                  const requiredDetected = opt.requiresSource ? detectedMap.get(opt.requiresSource) : null
                  const unavailable = Boolean(opt.requiresSource && !requiredDetected?.available)
                  return (
                    <button
                      key={opt.id}
                      type="button"
                      role="radio"
                      aria-checked={active}
                      disabled={unavailable}
                      onClick={() => updateDraft('engineMode', opt.id)}
                      className={`text-left rounded-xl border p-3 transition-all space-y-1 ${
                        unavailable ? 'opacity-55 cursor-not-allowed' : 'cursor-pointer'
                      } ${
                        active
                          ? 'border-primary ring-2 ring-primary/15 bg-primary/[0.04]'
                          : 'border-slate-200/80 dark:border-white/10 bg-white/60 dark:bg-white/[0.02] hover:border-primary/40'
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-1.5 min-w-0">
                          <span className="text-xs font-semibold text-foreground truncate">{opt.title}</span>
                          {opt.badge && (
                            <span className="rounded-full bg-muted px-2 py-0 text-[10px] font-medium text-muted-foreground shrink-0">
                              {opt.badge}
                            </span>
                          )}
                          {unavailable && (
                            <span className="rounded-full bg-slate-200/80 dark:bg-white/10 px-1.5 py-0 text-[10px] text-muted-foreground shrink-0">
                              未安装
                            </span>
                          )}
                        </div>
                        {active && (
                          <span className="inline-flex h-4 w-4 shrink-0 items-center justify-center rounded-full bg-primary text-primary-foreground">
                            <Check className="h-2.5 w-2.5 stroke-[3]" />
                          </span>
                        )}
                      </div>
                      <p className="text-[11.5px] leading-5 text-muted-foreground">{opt.desc}</p>
                    </button>
                  )
                })}
              </div>

              {engineMode === 'CUSTOM' && (
                <div className="rounded-xl border border-border/80 bg-background/80 p-3 space-y-1.5">
                  <label htmlFor="browser-custom-path" className="block text-xs font-medium text-foreground">
                    自定义浏览器可执行文件路径
                  </label>
                  <input
                    id="browser-custom-path"
                    type="text"
                    value={customPath}
                    onChange={(e) => updateDraft('customPath', e.target.value)}
                    placeholder={data?.customPathExample || '请输入浏览器可执行文件完整路径'}
                    className="w-full rounded-lg border border-input bg-background px-3 py-1.5 font-mono text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-primary/30 privacy-mask"
                  />
                  <p className="text-[11px] text-muted-foreground">
                    示例：<code className="font-mono">{data?.customPathExample}</code>（仅允许 Chromium 系浏览器可执行文件，防止误填非浏览器程序）
                  </p>
                </div>
              )}

              <p className="flex items-start gap-1.5 text-[11px] text-muted-foreground">
                <ShieldCheck className="h-3.5 w-3.5 shrink-0 mt-0.5 text-primary" />
                <span>
                  无论选择哪种内核，择栖均使用专属隔离目录（按内核分目录存放，互不损坏也不触碰你的日常浏览器书签与账号）；切核后首次启动会自动补注本地已保存的平台登录凭证。
                </span>
              </p>
            </div>

            {/* 2. 网络连接模式 */}
            <div className="space-y-2 pt-1 border-t border-border/60">
              <div className="flex items-center gap-1.5 text-xs font-semibold text-foreground">
                <Network className="h-3.5 w-3.5 text-primary" />
                <span>网络连接模式</span>
              </div>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5" role="radiogroup" aria-label="网络连接模式">
                {PROXY_OPTIONS.map((opt) => {
                  const active = proxyMode === opt.id
                  return (
                    <button
                      key={opt.id}
                      type="button"
                      role="radio"
                      aria-checked={active}
                      onClick={() => updateDraft('proxyMode', opt.id)}
                      className={`text-left rounded-xl border p-3 transition-all space-y-1 cursor-pointer ${
                        active
                          ? 'border-primary ring-2 ring-primary/15 bg-primary/[0.04]'
                          : 'border-slate-200/80 dark:border-white/10 bg-white/60 dark:bg-white/[0.02] hover:border-primary/40'
                      }`}
                    >
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-1.5">
                          <span className="text-xs font-semibold text-foreground">{opt.title}</span>
                          {opt.badge && (
                            <span className="rounded-full bg-muted px-2 py-0 text-[10px] font-medium text-muted-foreground">
                              {opt.badge}
                            </span>
                          )}
                        </div>
                        {active && (
                          <span className="inline-flex h-4 w-4 shrink-0 items-center justify-center rounded-full bg-primary text-primary-foreground">
                            <Check className="h-2.5 w-2.5 stroke-[3]" />
                          </span>
                        )}
                      </div>
                      <p className="text-[11.5px] leading-5 text-muted-foreground">{opt.desc}</p>
                    </button>
                  )
                })}
              </div>
            </div>

            {/* 3. 保存按钮与结果反馈 */}
            <div className="flex flex-wrap items-center justify-between gap-3 pt-1">
              <div className="min-w-0 flex-1">
                {feedback && (
                  <p
                    role={feedback.ok ? 'status' : 'alert'}
                    className={`text-xs ${
                      feedback.ok
                        ? 'text-emerald-700 dark:text-emerald-300'
                        : 'text-rose-600 dark:text-rose-400'
                    }`}
                  >
                    {feedback.text}
                  </p>
                )}
              </div>
              <Button
                type="button"
                size="sm"
                disabled={saving || !dirty || (engineMode === 'CUSTOM' && !customPath.trim())}
                onClick={() => void handleSave()}
                className="h-8 px-4 text-xs shrink-0"
              >
                {saving && <Loader2 className="h-3.5 w-3.5 animate-spin mr-1.5" />}
                <span>{saving ? '保存中…' : dirty ? '保存浏览器与代理设置' : '已是最新设置'}</span>
              </Button>
            </div>
          </>
        )}
      </CardContent>
    </Card>
  )
}
