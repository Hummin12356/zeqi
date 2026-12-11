'use client'

import { useCallback, useEffect, useId, useRef, useState } from 'react'
import {
  Activity,
  AlertTriangle,
  Check,
  CheckCircle2,
  Copy,
  Download,
  FileArchive,
  Loader2,
  RefreshCw,
  ShieldCheck,
  Sparkles,
  X,
  XCircle,
} from 'lucide-react'
import { Button } from '@/components/ui/button'
import { API_BASE } from '@/lib/api'
import { copyFreshText } from '@/lib/copy-fresh-text'
import { BROWSER_SETTINGS_CHANGED_EVENT } from './BrowserEngineSettingsCard'

export type DiagnosticsModalTab = 'self-check' | 'bundle'

interface DiagnosticEventItem {
  seq: number
  timestamp: string
  platform: string
  category: string
  level: 'INFO' | 'WARN' | 'ERROR'
  code: string
  summary: string
  meta?: Record<string, unknown>
}

interface SelfCheckItem {
  id: string
  title: string
  status: 'OK' | 'WARN' | 'ERROR'
  summary: string
  details: Record<string, unknown>
  suggestions: string[]
}

interface SelfCheckReport {
  success: boolean
  generatedAt: string
  durationMs: number
  overallStatus: 'OK' | 'WARN' | 'ERROR'
  appVersion: string
  runMode: string
  osFamily: string
  quickFix?: {
    action: string
    recommendedMode: string
    label: string
    availableTargets: string[]
  }
  checks: SelfCheckItem[]
}

interface BundlePreviewDto {
  success: boolean
  files: Array<{
    name: string
    description: string
    lineCount: number
    sizeBytes: number
    redactionCount: number
  }>
  redactionCounts: Record<string, number>
  totalRedactions: number
  sampleSnippet: string
  excludedGuarantees: string[]
}

const REDACTION_LABELS: Record<string, string> = {
  credentialsAndKeys: 'Cookie 与密钥',
  urlQueries: 'URL 参数',
  localPaths: '本机路径',
  businessPrivacy: '公司/岗位/招呼语',
  personalInfo: '个人联系方式',
}

const PLATFORM_NAMES: Record<string, string> = {
  boss: 'Boss直聘',
  zhilian: '智联招聘',
  liepin: '猎聘',
  '51job': '51job',
  wpin: '外聘网',
  system: '系统',
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

function formatTtl(seconds: number): string {
  if (seconds <= 0) return '已过期'
  const days = Math.floor(seconds / 86400)
  if (days >= 1) return `剩余 ${days} 天`
  const hours = Math.floor(seconds / 3600)
  if (hours >= 1) return `剩余 ${hours} 小时`
  return `剩余 ${Math.max(1, Math.floor(seconds / 60))} 分钟`
}

function StatusBadge({ status }: { status: 'OK' | 'WARN' | 'ERROR' }) {
  if (status === 'OK') {
    return (
      <span className="inline-flex items-center gap-1 rounded-full bg-emerald-500/15 px-2 py-0.5 text-[11px] font-medium text-emerald-700 dark:text-emerald-300">
        <CheckCircle2 className="h-3 w-3" />
        正常
      </span>
    )
  }
  if (status === 'WARN') {
    return (
      <span className="inline-flex items-center gap-1 rounded-full bg-amber-500/15 px-2 py-0.5 text-[11px] font-medium text-amber-700 dark:text-amber-300">
        <AlertTriangle className="h-3 w-3" />
        需关注
      </span>
    )
  }
  return (
    <span className="inline-flex items-center gap-1 rounded-full bg-rose-500/15 px-2 py-0.5 text-[11px] font-medium text-rose-700 dark:text-rose-300">
      <XCircle className="h-3 w-3" />
      异常
    </span>
  )
}

export default function DiagnosticsModal({
  open,
  initialTab = 'self-check',
  onClose,
}: {
  open: boolean
  initialTab?: DiagnosticsModalTab
  onClose: () => void
}) {
  const titleId = useId()
  const dialogRef = useRef<HTMLDialogElement | null>(null)
  const [activeTab, setActiveTab] = useState<DiagnosticsModalTab>(initialTab)

  const [report, setReport] = useState<SelfCheckReport | null>(null)
  const [checking, setChecking] = useState(false)
  const [checkError, setCheckError] = useState<string | null>(null)

  const [bundlePreview, setBundlePreview] = useState<BundlePreviewDto | null>(null)
  const previewVersion = useRef(0)
  const [loadingPreview, setLoadingPreview] = useState(false)
  const [previewError, setPreviewError] = useState<string | null>(null)
  const [downloading, setDownloading] = useState(false)

  const [copiedSummary, setCopiedSummary] = useState(false)
  const [copyError, setCopyError] = useState<string | null>(null)
  const [quickFixing, setQuickFixing] = useState(false)
  const [quickFixMsg, setQuickFixMsg] = useState<{ ok: boolean; text: string } | null>(null)
  const [needRestart, setNeedRestart] = useState(false)
  const [restartingBrowser, setRestartingBrowser] = useState(false)

  const runSelfCheck = useCallback(async () => {
    setChecking(true)
    setCheckError(null)
    setQuickFixMsg(null)
    try {
      const res = await fetch(`${API_BASE}/api/diagnostics/self-check`, {
        method: 'POST',
        cache: 'no-store',
      })
      const json = await res.json().catch(() => ({}))
      if (!res.ok || !json.success) {
        setCheckError(json.message || '执行体检失败，请稍后重试')
        return
      }
      setReport(json as SelfCheckReport)
    } catch {
      setCheckError('无法连接本机服务执行体检')
    } finally {
      setChecking(false)
    }
  }, [])

  const loadBundlePreview = useCallback(async () => {
    const version = ++previewVersion.current
    setBundlePreview(null)
    setLoadingPreview(true)
    setPreviewError(null)
    try {
      const res = await fetch(`${API_BASE}/api/diagnostics/bundle-preview`, { cache: 'no-store' })
      const json = await res.json().catch(() => ({}))
      if (version !== previewVersion.current) return
      if (!res.ok || !json.success) {
        setPreviewError(json.message || '加载脱敏诊断包预览失败')
        return
      }
      setBundlePreview(json as BundlePreviewDto)
    } catch {
      if (version === previewVersion.current) setPreviewError('无法连接本机服务读取诊断包预览')
    } finally {
      if (version === previewVersion.current) setLoadingPreview(false)
    }
  }, [])

  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog) return
    if (open) {
      setActiveTab(initialTab)
      if (!dialog.open) {
        dialog.showModal()
      }
      if (initialTab === 'self-check') {
        void runSelfCheck()
      } else {
        void loadBundlePreview()
      }
    } else if (dialog.open) {
      dialog.close()
    }
  }, [open, initialTab, runSelfCheck, loadBundlePreview])

  // Native closedby="any" fallback for browsers without HTMLDialogElement.prototype.closedBy
  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog) return
    if (typeof HTMLDialogElement !== 'undefined' && 'closedBy' in HTMLDialogElement.prototype) {
      return
    }
    let pressedOutside = false
    const isOutside = (e: PointerEvent) => {
      const r = dialog.getBoundingClientRect()
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom
    }
    const onPointerDown = (e: PointerEvent) => {
      pressedOutside = isOutside(e)
    }
    const onPointerUp = (e: PointerEvent) => {
      if (pressedOutside && isOutside(e) && dialog.open) {
        dialog.close()
      }
      pressedOutside = false
    }
    dialog.addEventListener('pointerdown', onPointerDown)
    dialog.addEventListener('pointerup', onPointerUp)
    return () => {
      dialog.removeEventListener('pointerdown', onPointerDown)
      dialog.removeEventListener('pointerup', onPointerUp)
    }
  }, [])

  const handleNativeClose = () => {
    const dialog = dialogRef.current
    if (dialog) {
      dialog.returnValue = ''
    }
    onClose()
  }

  const handleSwitchTab = (next: DiagnosticsModalTab) => {
    setActiveTab(next)
    if (next === 'bundle' && !bundlePreview && !loadingPreview) {
      void loadBundlePreview()
    }
    if (next === 'self-check' && !report && !checking) {
      void runSelfCheck()
    }
  }

  const handleCopySummary = async () => {
    setCopyError(null)
    setCopiedSummary(false)
    try {
      await copyFreshText(async () => {
        const res = await fetch(`${API_BASE}/api/diagnostics/summary`, { cache: 'no-store' })
        const json = await res.json().catch(() => ({}))
        if (!res.ok || !json.success || typeof json.markdown !== 'string') {
          throw new Error('无法读取诊断摘要')
        }
        return json.markdown
      })
      setCopiedSummary(true)
      setTimeout(() => setCopiedSummary(false), 1800)
    } catch {
      setCopyError('复制失败，请确认本机服务可用且浏览器允许写入剪贴板，再试一次。')
    }
  }

  const handleQuickSwitchToSystemBrowser = async () => {
    if (quickFixing) return
    setQuickFixing(true)
    setQuickFixMsg(null)
    try {
      const putRes = await fetch(`${API_BASE}/api/browser/settings`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ engineMode: 'SYSTEM_FIRST' }),
      })
      const putJson = await putRes.json().catch(() => ({}))
      if (!putRes.ok || !putJson.success) {
        setQuickFixMsg({ ok: false, text: putJson.message || '切换内核失败' })
        return
      }
      window.dispatchEvent(new CustomEvent(BROWSER_SETTINGS_CHANGED_EVENT))
      setNeedRestart(Boolean(putJson.restartRequired))
      setQuickFixMsg({
        ok: true,
        text: putJson.message || '已切换为「本机 Chrome / Edge 优先」',
      })
    } catch {
      setQuickFixMsg({ ok: false, text: '切换内核请求失败，请检查本机服务' })
    } finally {
      setQuickFixing(false)
    }
  }

  const handleRestartAndRecheck = async () => {
    if (restartingBrowser) return
    setRestartingBrowser(true)
    try {
      const res = await fetch(`${API_BASE}/api/browser/restart`, { method: 'POST' })
      const json = await res.json().catch(() => ({}))
      if (!res.ok || !json.success) {
        setQuickFixMsg({ ok: false, text: json.message || '重启采集浏览器失败' })
        return
      }
      window.dispatchEvent(new CustomEvent(BROWSER_SETTINGS_CHANGED_EVENT))
      setNeedRestart(false)
      setQuickFixMsg({ ok: true, text: '已安全重启采集浏览器，正在重新执行体检…' })
      await runSelfCheck()
    } catch {
      setQuickFixMsg({ ok: false, text: '重启采集浏览器失败，请稍后重试' })
    } finally {
      setRestartingBrowser(false)
    }
  }

  const handleDownloadBundle = async () => {
    if (downloading || loadingPreview || !bundlePreview) return
    setDownloading(true)
    setPreviewError(null)
    try {
      const res = await fetch(`${API_BASE}/api/diagnostics/bundle.zip`, { cache: 'no-store' })
      if (!res.ok) {
        setPreviewError('导出脱敏诊断包失败，请重试')
        return
      }
      const blob = await res.blob()
      const disposition = res.headers.get('content-disposition') || ''
      const match = disposition.match(/filename="?([^";]+)"?/i)
      const filename = match?.[1] || `zeqi-diagnostics-${Date.now()}.zip`
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = url
      a.download = filename
      document.body.appendChild(a)
      a.click()
      a.remove()
      URL.revokeObjectURL(url)
    } catch {
      setPreviewError('下载脱敏诊断包失败，请检查本机服务连接')
    } finally {
      setDownloading(false)
    }
  }

  return (
    <dialog
      ref={dialogRef}
      {...({ closedby: 'any' } as Record<string, string>)}
      aria-labelledby={titleId}
      onClose={handleNativeClose}
      className="m-auto w-[min(94vw,48rem)] max-h-[88vh] rounded-2xl border border-slate-200/90 dark:border-white/12 bg-white dark:bg-[#121824] p-0 text-slate-900 dark:text-slate-100 shadow-2xl backdrop:bg-slate-950/55 backdrop:backdrop-blur-[2px] open:flex open:flex-col overflow-hidden"
    >
      {/* 顶栏 */}
      <header className="flex items-center justify-between gap-3 border-b border-slate-200/80 dark:border-white/10 px-5 py-3.5 shrink-0">
        <div className="flex items-center gap-2.5 min-w-0">
          <div className="flex h-8 w-8 items-center justify-center rounded-xl bg-primary/12 text-primary shrink-0">
            <Activity className="h-4 w-4" />
          </div>
          <div className="min-w-0">
            <h1 id={titleId} className="text-sm font-semibold truncate">
              本机环境体检与脱敏诊断
            </h1>
            <p className="text-[11px] text-slate-500 dark:text-slate-400 truncate">
              在本机检查登录凭证状态，并探测招聘主站能否连接。报告和导出内容经过脱敏。
            </p>
          </div>
        </div>
        <button
          type="button"
          onClick={() => dialogRef.current?.close()}
          aria-label="关闭诊断窗口"
          className="inline-flex h-8 w-8 items-center justify-center rounded-full text-slate-500 hover:bg-slate-100 dark:hover:bg-white/10 hover:text-slate-800 dark:hover:text-white transition-colors cursor-pointer"
        >
          <X className="h-4 w-4" />
        </button>
      </header>

      {/* 子标签切换 */}
      <div className="flex items-center justify-between gap-2 border-b border-slate-200/70 dark:border-white/8 px-5 py-2 bg-slate-50/70 dark:bg-white/[0.02] shrink-0">
        <div className="flex items-center gap-1.5" role="tablist" aria-label="诊断功能切换">
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'self-check'}
            onClick={() => handleSwitchTab('self-check')}
            className={`inline-flex items-center gap-1.5 rounded-full px-3 py-1 text-xs font-medium transition-colors cursor-pointer ${
              activeTab === 'self-check'
                ? 'bg-primary text-primary-foreground shadow-2xs'
                : 'text-slate-600 dark:text-slate-300 hover:bg-slate-200/60 dark:hover:bg-white/10'
            }`}
          >
            <Activity className="h-3.5 w-3.5" />
            <span>一键环境与风控体检</span>
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'bundle'}
            onClick={() => handleSwitchTab('bundle')}
            className={`inline-flex items-center gap-1.5 rounded-full px-3 py-1 text-xs font-medium transition-colors cursor-pointer ${
              activeTab === 'bundle'
                ? 'bg-primary text-primary-foreground shadow-2xs'
                : 'text-slate-600 dark:text-slate-300 hover:bg-slate-200/60 dark:hover:bg-white/10'
            }`}
          >
            <FileArchive className="h-3.5 w-3.5" />
            <span>导出脱敏诊断包 (.zip)</span>
          </button>
        </div>

        <button
          type="button"
          onClick={() => void handleCopySummary()}
          className="inline-flex items-center gap-1 rounded-full border border-slate-200/90 dark:border-white/12 bg-white dark:bg-white/[0.05] px-2.5 py-1 text-[11px] font-medium text-slate-700 dark:text-slate-200 hover:border-primary/45 transition-colors cursor-pointer"
        >
          {copiedSummary ? <Check className="h-3 w-3 text-emerald-500" /> : <Copy className="h-3 w-3" />}
          <span>{copiedSummary ? '已复制摘要' : '复制脱敏摘要'}</span>
        </button>
      </div>

      {/* 主体滚动区 */}
      <div className="flex-1 overflow-y-auto px-5 py-4 space-y-4">
        {copyError && <p role="alert" className="text-xs text-rose-700 dark:text-rose-300">{copyError}</p>}
        {activeTab === 'self-check' ? (
          <>
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50/80 dark:bg-white/[0.03] px-4 py-3">
              <div className="space-y-0.5">
                <div className="flex items-center gap-2 text-xs font-semibold">
                  <span>5 项本地实时体检</span>
                  {report && <StatusBadge status={report.overallStatus} />}
                </div>
                <p className="text-[11px] text-slate-500 dark:text-slate-400">
                  {report
                    ? `上次检测：${report.generatedAt} · 耗时 ${report.durationMs}ms · v${report.appVersion} (${report.runMode} / ${report.osFamily})`
                    : '检查运行环境、真实 HTTP 请求头与指纹、代理状态、多平台会话健康度与最近黑匣子事件'}
                </p>
              </div>
              <Button
                type="button"
                size="sm"
                disabled={checking}
                onClick={() => void runSelfCheck()}
                className="h-8 text-xs shrink-0"
              >
                {checking ? (
                  <Loader2 className="h-3.5 w-3.5 animate-spin mr-1.5" />
                ) : (
                  <RefreshCw className="h-3.5 w-3.5 mr-1.5" />
                )}
                <span>{checking ? '正在体检…' : '重新运行体检'}</span>
              </Button>
            </div>

            {checkError && (
              <div role="alert" className="rounded-xl border border-rose-500/30 bg-rose-500/10 px-4 py-3 text-xs text-rose-700 dark:text-rose-300">
                {checkError}
              </div>
            )}

            {checking && !report && (
              <div className="flex flex-col items-center justify-center gap-2 py-12 text-xs text-slate-500 dark:text-slate-400">
                <Loader2 className="h-6 w-6 animate-spin text-primary" />
                <span>正在检测浏览器内核、真实请求头与多平台会话状态（约 3~8 秒）…</span>
              </div>
            )}

            {/* 一键切核快捷修复卡 */}
            {report?.quickFix && (
              <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 p-3.5 space-y-2.5">
                <div className="flex flex-wrap items-start justify-between gap-3">
                  <div className="flex items-start gap-2 min-w-0 flex-1">
                    <Sparkles className="h-4 w-4 text-amber-600 dark:text-amber-300 shrink-0 mt-0.5" />
                    <div className="space-y-0.5">
                      <div className="text-xs font-semibold text-amber-900 dark:text-amber-200">
                        检测到本机已安装商业浏览器，可一键切换兜底对比
                      </div>
                      <p className="text-[11.5px] text-amber-800/90 dark:text-amber-200/85">
                        已检测到：{report.quickFix.availableTargets.join('、')}。若内置开源 Chromium 遇到 Boss 等平台频繁掉线，一键切换为「本机 Chrome / Edge 优先」通常可显著改善（使用独立目录，不污染日常浏览器）。
                      </p>
                    </div>
                  </div>
                  <Button
                    type="button"
                    size="sm"
                    disabled={quickFixing}
                    onClick={() => void handleQuickSwitchToSystemBrowser()}
                    className="h-8 text-xs shrink-0"
                  >
                    {quickFixing && <Loader2 className="h-3.5 w-3.5 animate-spin mr-1.5" />}
                    <span>{report.quickFix.label}</span>
                  </Button>
                </div>
                {(quickFixMsg || needRestart) && (
                  <div className="flex flex-wrap items-center justify-between gap-2 pt-2 border-t border-amber-500/20">
                    {quickFixMsg && (
                      <span role="status" className={`text-xs ${quickFixMsg.ok ? 'text-emerald-700 dark:text-emerald-300' : 'text-rose-600 dark:text-rose-400'}`}>
                        {quickFixMsg.text}
                      </span>
                    )}
                    {needRestart && (
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={restartingBrowser}
                        onClick={() => void handleRestartAndRecheck()}
                        className="h-7 text-[11px]"
                      >
                        {restartingBrowser && <Loader2 className="h-3 w-3 animate-spin mr-1" />}
                        <span>立即安全重启并复检</span>
                      </Button>
                    )}
                  </div>
                )}
              </div>
            )}

            {/* 5 项体检明细卡 */}
            {report?.checks.map((item) => (
              <section
                key={item.id}
                className="rounded-xl border border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-white/[0.02] p-3.5 space-y-2.5"
              >
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <h2 className="text-xs font-semibold text-slate-900 dark:text-slate-100">
                    {item.title}
                  </h2>
                  <StatusBadge status={item.status} />
                </div>
                <p className="text-xs text-slate-600 dark:text-slate-300 leading-5">{item.summary}</p>

                {/* 特定卡片的关键结构化渲染 */}
                {item.id === 'fingerprint' &&
                  Boolean(item.details?.httpHeaders && typeof item.details.httpHeaders === 'object') && (
                  <div className="rounded-lg bg-slate-50 dark:bg-black/25 p-2.5 space-y-1 text-[11px] font-mono">
                    <div>
                      <span className="text-slate-500">webdriver:</span>{' '}
                      <span>{String(item.details.webdriver ?? 'unknown')}</span>
                      {' · '}
                      <span className="text-slate-500">H.264/AAC:</span>{' '}
                      <span>
                        {item.details.h264Supported ? '支持' : '缺失'}/
                        {item.details.aacSupported ? '支持' : '缺失'}
                      </span>
                      {' · '}
                      <span className="text-slate-500">cdc_残留:</span>{' '}
                      <span>{String(item.details.cdcResidueCount ?? 0)}</span>
                    </div>
                    {Object.entries(item.details.httpHeaders as Record<string, string>).map(([k, v]) => (
                      <div key={k} className="break-all">
                        <span className="text-slate-500">{k}:</span> <span>{v}</span>
                      </div>
                    ))}
                  </div>
                )}

                {item.id === 'sessions' && Array.isArray(item.details?.platforms) && (
                  <div className="overflow-x-auto rounded-lg border border-slate-200/70 dark:border-white/8">
                    <table className="w-full text-left text-[11px]">
                      <thead className="bg-slate-50/90 dark:bg-white/[0.04] text-slate-500 dark:text-slate-400">
                        <tr>
                          <th className="px-2.5 py-1.5 font-medium">平台</th>
                          <th className="px-2.5 py-1.5 font-medium">当前状态</th>
                          <th className="px-2.5 py-1.5 font-medium">关键凭证元数据（无明文）</th>
                          <th className="px-2.5 py-1.5 font-medium text-right">
                            近 24 小时掉线 / 验证
                            <span className="block font-normal">最近 200 条事件内</span>
                          </th>
                        </tr>
                      </thead>
                      <tbody className="divide-y divide-slate-200/60 dark:divide-white/6">
                        {(item.details.platforms as Array<Record<string, unknown>>).map((p) => {
                          const key = String(p.platform || '')
                          const authList = (Array.isArray(p.liveAuthCookies) && p.liveAuthCookies.length > 0
                            ? p.liveAuthCookies
                            : Array.isArray(p.dbAuthCookies)
                            ? p.dbAuthCookies
                            : []) as Array<{ name: string; sessionOnly?: boolean; remainingTtlSeconds?: number }>
                          return (
                            <tr key={key}>
                              <td className="px-2.5 py-1.5 font-medium">{PLATFORM_NAMES[key] || key}</td>
                              <td className="px-2.5 py-1.5 privacy-mask">
                                {p.online ? (
                                  <span className="text-emerald-600 dark:text-emerald-400">在线</span>
                                ) : p.hasSavedDbSession ? (
                                  <span className="text-slate-600 dark:text-slate-300">待命（已存凭证）</span>
                                ) : (
                                  <span className="text-slate-400">未登录</span>
                                )}
                              </td>
                              <td className="px-2.5 py-1.5 font-mono text-[10.5px] text-slate-600 dark:text-slate-300 privacy-mask">
                                {authList.length === 0
                                  ? '无有效鉴权 Cookie'
                                  : authList
                                      .map((c) =>
                                        c.sessionOnly
                                          ? `${c.name}(会话)`
                                          : `${c.name}(${formatTtl(Number(c.remainingTtlSeconds || 0))})`
                                      )
                                      .join(', ')}
                              </td>
                              <td className="px-2.5 py-1.5 text-right tabular-nums">
                                {String(p.disconnects24h ?? 0)} / {String(p.riskVerifyHits24h ?? 0)}
                              </td>
                            </tr>
                          )
                        })}
                      </tbody>
                    </table>
                  </div>
                )}

                {item.id === 'events' && Array.isArray(item.details?.recentEvents) && (
                  <div className="max-h-52 overflow-y-auto rounded-lg bg-slate-50 dark:bg-black/25 p-2.5 space-y-1.5 text-[11px]">
                    {(item.details.recentEvents as DiagnosticEventItem[]).length === 0 ? (
                      <div className="text-slate-400">暂无黑匣子事件</div>
                    ) : (
                      (item.details.recentEvents as DiagnosticEventItem[]).map((ev) => (
                        <div key={ev.seq} className="flex items-start gap-2 leading-4">
                          <span className="font-mono text-[10px] text-slate-400 shrink-0">{ev.timestamp}</span>
                          <span
                            className={`rounded px-1.5 py-0 text-[10px] font-medium shrink-0 ${
                              ev.level === 'ERROR'
                                ? 'bg-rose-500/15 text-rose-700 dark:text-rose-300'
                                : ev.level === 'WARN'
                                ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                                : 'bg-slate-200/80 dark:bg-white/10 text-slate-600 dark:text-slate-300'
                            }`}
                          >
                            {PLATFORM_NAMES[ev.platform] || ev.platform}
                          </span>
                          <span className="text-slate-700 dark:text-slate-200 break-words">{ev.summary}</span>
                        </div>
                      ))
                    )}
                  </div>
                )}

                {item.suggestions && item.suggestions.length > 0 && (
                  <ul className="space-y-1 rounded-lg bg-primary/[0.04] border border-primary/15 px-3 py-2 text-[11.5px] text-slate-700 dark:text-slate-200 list-disc list-inside">
                    {item.suggestions.map((s, idx) => (
                      <li key={idx}>{s}</li>
                    ))}
                  </ul>
                )}
              </section>
            ))}
          </>
        ) : (
          /* Tab 2 · 脱敏诊断包预览与导出 */
          <div className="space-y-4">
            <div className="rounded-xl border border-emerald-500/30 bg-emerald-500/[0.07] p-3.5 space-y-2">
              <div className="flex items-center gap-2 text-xs font-semibold text-emerald-800 dark:text-emerald-300">
                <ShieldCheck className="h-4 w-4 shrink-0" />
                <span>严格隐私白名单保障（公开发群反馈也放心）</span>
              </div>
              <ul className="space-y-1 text-[11.5px] text-emerald-900/90 dark:text-emerald-200/90 list-disc list-inside">
                {(bundlePreview?.excludedGuarantees || [
                  '不包含本地数据库文件（zeqi.db）及任何岗位、简历与笔记记录',
                  '不包含 Cookie 明文、browser-data 目录或平台登录令牌',
                  '不包含大模型 API Key、Webhook 密钥与本机用户名路径',
                ]).map((g, i) => (
                  <li key={i}>{g}</li>
                ))}
              </ul>
            </div>

            {previewError && (
              <div role="alert" className="rounded-xl border border-rose-500/30 bg-rose-500/10 px-4 py-3 text-xs text-rose-700 dark:text-rose-300">
                {previewError}
              </div>
            )}

            {loadingPreview ? (
              <div className="flex items-center justify-center gap-2 py-10 text-xs text-slate-500">
                <Loader2 className="h-5 w-5 animate-spin text-primary" />
                <span>正在扫描并脱敏预检诊断包内容…</span>
              </div>
            ) : bundlePreview ? (
              <>
                {/* 文件清单 */}
                <div className="space-y-2">
                  <div className="flex items-center justify-between">
                    <span className="text-xs font-semibold">将打包的白名单文件（共 {bundlePreview.files.length} 个）</span>
                    <button
                      type="button"
                      onClick={() => void loadBundlePreview()}
                      className="inline-flex items-center gap-1 text-[11px] text-slate-500 hover:text-primary cursor-pointer"
                    >
                      <RefreshCw className="h-3 w-3" />
                      <span>刷新预览</span>
                    </button>
                  </div>
                  <div className="divide-y divide-slate-200/70 dark:divide-white/8 rounded-xl border border-slate-200/80 dark:border-white/10 overflow-hidden">
                    {bundlePreview.files.map((f) => (
                      <div key={f.name} className="flex flex-wrap items-center justify-between gap-2 px-3.5 py-2.5 text-xs">
                        <div className="min-w-0">
                          <div className="font-mono font-medium text-slate-900 dark:text-slate-100">{f.name}</div>
                          <div className="text-[11px] text-slate-500 dark:text-slate-400">{f.description}</div>
                        </div>
                        <div className="flex items-center gap-2 text-[11px] text-slate-500 dark:text-slate-400 tabular-nums shrink-0">
                          <span>{f.lineCount} 行</span>
                          <span>·</span>
                          <span>{formatBytes(f.sizeBytes)}</span>
                          {f.redactionCount > 0 && (
                            <span className="rounded-full bg-emerald-500/15 px-2 py-0.5 text-[10.5px] font-medium text-emerald-700 dark:text-emerald-300">
                              已脱敏 {f.redactionCount} 处
                            </span>
                          )}
                        </div>
                      </div>
                    ))}
                  </div>
                </div>

                {/* 脱敏命中统计 */}
                <div className="space-y-1.5">
                  <div className="text-xs font-semibold">
                    本次自动脱敏统计（合计抹除 {bundlePreview.totalRedactions} 处敏感片段）
                  </div>
                  <div className="flex flex-wrap gap-1.5">
                    {Object.entries(bundlePreview.redactionCounts).length === 0 ? (
                      <span className="text-[11px] text-slate-500">当前诊断内容中未命中敏感字段</span>
                    ) : (
                      Object.entries(bundlePreview.redactionCounts).map(([k, count]) => (
                        <span
                          key={k}
                          className="rounded-full border border-slate-200/80 dark:border-white/10 bg-slate-50 dark:bg-white/[0.04] px-2.5 py-0.5 text-[11px]"
                        >
                          {REDACTION_LABELS[k] || k}：{count} 处
                        </span>
                      ))
                    )}
                  </div>
                </div>

                {/* 脱敏摘要预览 */}
                <div className="space-y-1.5">
                  <div className="text-xs font-semibold">脱敏摘要片段预览</div>
                  <pre className="max-h-44 overflow-auto rounded-xl border border-slate-200/80 dark:border-white/10 bg-slate-50 dark:bg-black/30 p-3 font-mono text-[11px] leading-5 whitespace-pre-wrap break-words text-slate-700 dark:text-slate-200">
                    {bundlePreview.sampleSnippet}
                  </pre>
                </div>
              </>
            ) : null}
          </div>
        )}
      </div>

      {/* 底栏 */}
      <footer className="flex flex-wrap items-center justify-between gap-2 border-t border-slate-200/80 dark:border-white/10 px-5 py-3 bg-slate-50/70 dark:bg-white/[0.02] shrink-0">
        <span className="text-[11px] text-slate-500 dark:text-slate-400">
          反馈问题时优先附带脱敏摘要或 .zip 诊断包，便于快速定位内核/代理/会话问题
        </span>
        <div className="flex items-center gap-2">
          {activeTab === 'bundle' ? (
            <Button
              type="button"
              size="sm"
              disabled={downloading || loadingPreview || !bundlePreview}
              onClick={() => void handleDownloadBundle()}
              className="h-8 text-xs"
            >
              {downloading ? (
                <Loader2 className="h-3.5 w-3.5 animate-spin mr-1.5" />
              ) : (
                <Download className="h-3.5 w-3.5 mr-1.5" />
              )}
              <span>{downloading ? '打包下载中…' : '确认并下载脱敏诊断包 (.zip)'}</span>
            </Button>
          ) : (
            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={() => handleSwitchTab('bundle')}
              className="h-8 text-xs"
            >
              <FileArchive className="h-3.5 w-3.5 mr-1.5" />
              <span>去导出脱敏诊断包</span>
            </Button>
          )}
          <Button
            type="button"
            size="sm"
            variant="ghost"
            onClick={() => dialogRef.current?.close()}
            className="h-8 text-xs"
          >
            关闭
          </Button>
        </div>
      </footer>
    </dialog>
  )
}
