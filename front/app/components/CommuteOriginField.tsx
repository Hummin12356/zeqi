"use client"

import { useEffect, useId, useMemo, useRef, useState } from "react"
import Link from "next/link"
import { Compass, Loader2, MapPin, Navigation, X } from "lucide-react"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Label } from "@/components/ui/label"
import { InfoTip } from "@/components/ui/tooltip"
import { isImeSafeEnter } from "@/lib/utils"
import {
  clearCommuteOrigin,
  fetchEffectiveCommuteOriginPreview,
  normalizeCityKey,
  pickSavedOriginForCity,
  saveCommuteOriginByAddress,
  useCommuteOriginStore,
  type CommuteOrigin,
  type CommuteOriginSummary,
} from "@/lib/commute-origin"

interface CommuteOriginFieldProps {
  city?: string | null
  preferredDistricts?: string[]
  compact?: boolean
  showMapShortcut?: boolean
  mapHref?: string
  onOpenMap?: () => void
  onSaved?: (origin: CommuteOrigin) => void
  onCleared?: () => void
}

export function CommuteOriginField({
  city,
  preferredDistricts = [],
  compact = false,
  showMapShortcut = false,
  mapHref,
  onOpenMap,
  onSaved,
  onCleared,
}: CommuteOriginFieldProps) {
  const store = useCommuteOriginStore()
  const normCity = useMemo(() => normalizeCityKey(city), [city])
  const mapParams = new URLSearchParams({ tab: "charts" })
  if (normCity) mapParams.set("location", normCity)
  const savedOrigin = useMemo(
    () => pickSavedOriginForCity(store, normCity, !normCity),
    [store, normCity]
  )
  const savedCityCount = Object.keys(store.byCity).length

  const originSyncKey = `${normCity}|${savedOrigin?.query || ""}|${savedOrigin?.label || ""}`
  const defaultDraft = savedOrigin?.query || savedOrigin?.label || ""
  const [draftOverride, setDraftOverride] = useState<{ key: string; value: string } | null>(null)
  const draft = draftOverride?.key === originSyncKey ? draftOverride.value : defaultDraft
  const setDraft = (value: string) => setDraftOverride({ key: originSyncKey, value })

  const [saving, setSaving] = useState(false)
  const [clearing, setClearing] = useState(false)
  const mutating = saving || clearing
  const [notice, setNotice] = useState<{ ok: boolean; text: string } | null>(null)
  const districtsKey = preferredDistricts.map((d) => d.trim()).filter(Boolean).join(",")
  const previewReqKey = `${normCity}|${districtsKey}|${store.revision}`
  const [effectivePreviewState, setEffectivePreviewState] = useState<{
    key: string
    origin: CommuteOriginSummary | null
  } | null>(null)

  useEffect(() => {
    if (savedOrigin) return
    const controller = new AbortController()
    const districtsList = districtsKey ? districtsKey.split(",") : []
    void fetchEffectiveCommuteOriginPreview(normCity, districtsList, controller.signal).then((origin) => {
      if (!controller.signal.aborted) {
        setEffectivePreviewState({ key: previewReqKey, origin })
      }
    })
    return () => controller.abort()
  }, [savedOrigin, normCity, districtsKey, previewReqKey])

  const effectivePreview =
    !savedOrigin && effectivePreviewState?.key === previewReqKey
      ? effectivePreviewState.origin
      : null
  const firstDistrict = preferredDistricts.find((d) => d && d.trim())?.trim() || ""

  const handleSave = async () => {
    const q = draft.trim()
    if (!q || mutating) return
    setSaving(true)
    setNotice(null)
    const result = await saveCommuteOriginByAddress(q, normCity || undefined)
    setSaving(false)
    if (result.success && result.saved) {
      setNotice({ ok: true, text: result.message || "已保存常驻出发点，全国内平台距离排序已同步生效" })
      onSaved?.(result.saved)
    } else {
      setNotice({ ok: false, text: result.message || "未能解析该地址，可尝试填写区名或前往行情地图点选" })
    }
  }

  const handleClear = async () => {
    if (!savedOrigin || mutating) return
    setClearing(true)
    setNotice(null)
    const result = await clearCommuteOrigin(savedOrigin.city ?? normCity)
    setClearing(false)
    if (result.success) {
      setDraft("")
      setNotice({ ok: true, text: "已清除手动常驻点，列表将自动按意向区或城市中心估算" })
      onCleared?.()
    } else {
      setNotice({ ok: false, text: result.message || "清除常驻点失败" })
    }
  }

  const isEstimatedSaved =
    savedOrigin != null &&
    savedOrigin.precision != null &&
    savedOrigin.precision !== "EXACT"

  return (
    <div className={compact ? "space-y-1.5" : "space-y-2"}>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex items-center gap-1.5">
          <Navigation className="h-3.5 w-3.5 text-teal-600 dark:text-teal-400 shrink-0" />
          <Label className="text-xs font-semibold text-foreground/90 leading-none">
            常驻出发点（可选）
          </Label>
          <InfoTip
            maxWidth={340}
            content="用于 Boss、智联、猎聘、51job 与央国企全部 5 个国内平台按「离常驻地最近」排序及地图通勤圈展示；未填写时自动静默按意向区或城市中心估算，不会增加必填负担。"
          />
          {normCity && savedCityCount > 1 && (
            <span className="rounded-full bg-slate-200/75 dark:bg-white/10 px-2 py-0.5 text-[10.5px] font-medium text-muted-foreground">
              {normCity}
            </span>
          )}
        </div>

        <div className="flex flex-wrap items-center gap-2 text-[11px]">
          {savedOrigin ? (
            <span className="inline-flex items-center gap-1 rounded-full bg-teal-500/12 px-2 py-0.5 font-medium text-teal-800 dark:text-teal-300">
              <MapPin className="h-3 w-3 shrink-0" />
              <span className="max-w-[200px] truncate privacy-mask">{savedOrigin.label}</span>
              {isEstimatedSaved && <span className="opacity-75">· 区域估算</span>}
            </span>
          ) : effectivePreview?.source === "PREFERRED_DISTRICT" ? (
            <span className="text-muted-foreground">
              默认按意向区「{effectivePreview.label}」静默估算
            </span>
          ) : effectivePreview?.source === "HOME_CITY" ? (
            <span className="text-muted-foreground">
              默认按「{effectivePreview.city || effectivePreview.label}」市中心粗排
            </span>
          ) : (
            <span className="text-muted-foreground">
              全国内平台共用，未设时自动按意向城市估算
            </span>
          )}
        </div>
      </div>

      <div className="flex flex-wrap items-center gap-2">
        <Input
          autoComplete="off"
          value={draft}
          onChange={(e) => setDraft(e.target.value)}
          onKeyDown={(e) => {
            if (isImeSafeEnter(e)) {
              e.preventDefault()
              void handleSave()
            }
          }}
          placeholder={
            store.amapKeyConfigured
              ? `输入小区、地铁站或商圈（如：${normCity ? `${normCity}万象城` : "青秀万达、科技园"}）`
              : `输入行政区或商圈（如：${firstDistrict || "青秀区"}），无 Key 也可去地图点选`
          }
          className={`${compact ? "h-8" : "h-9"} flex-1 min-w-[200px] text-xs bg-white dark:bg-white/5 privacy-mask`}
        />
        <Button
          type="button"
          size="sm"
          variant="outline"
          disabled={mutating || !draft.trim()}
          onClick={() => void handleSave()}
          className={`${compact ? "h-8" : "h-9"} px-3 text-xs shrink-0`}
        >
          {saving ? (
            <>
              <Loader2 className="mr-1 h-3.5 w-3.5 animate-spin" />
              定位中...
            </>
          ) : (
            "定位并保存"
          )}
        </Button>

        {savedOrigin && (
          <Button
            type="button"
            size="sm"
            variant="ghost"
            disabled={mutating}
            onClick={() => void handleClear()}
            className={`${compact ? "h-8" : "h-9"} px-2.5 text-xs text-muted-foreground hover:text-rose-600 shrink-0`}
          >
            {clearing ? "清除中..." : "清除"}
          </Button>
        )}

        {showMapShortcut &&
          (onOpenMap ? (
            <Button
              type="button"
              size="sm"
              variant="link"
              onClick={onOpenMap}
              className="h-8 px-1.5 text-xs text-teal-700 dark:text-teal-300 shrink-0"
            >
              <Compass className="mr-1 h-3.5 w-3.5" />
              去地图点选
            </Button>
          ) : (
            <Link
              href={mapHref ?? `/boss?${mapParams}`}
              className="inline-flex items-center gap-1 text-xs font-medium text-teal-700 dark:text-teal-300 hover:underline px-1 shrink-0"
            >
              <Compass className="h-3.5 w-3.5" />
              去地图点选
            </Link>
          ))}
      </div>

      {notice && (
        <div
          role="status"
          className={`text-[11px] leading-relaxed ${
            notice.ok
              ? "text-teal-700 dark:text-teal-300"
              : "text-amber-700 dark:text-amber-300"
          }`}
        >
          {notice.text}
        </div>
      )}
    </div>
  )
}

interface CommuteOriginQuickDialogProps {
  open: boolean
  onClose: () => void
  city?: string | null
  preferredDistricts?: string[]
  onOpenMap?: () => void
  onSaved?: (origin: CommuteOrigin) => void
  onCleared?: () => void
}

/**
 * 岗位列表就地设置/修改常驻出发点的轻量模态弹窗。
 * 使用原生 <dialog> + showModal() + closedby="any" 与指针外点回退，兼顾无障碍焦点恢复与全浏览器轻点关闭。
 */
export function CommuteOriginQuickDialog({
  open,
  onClose,
  city,
  preferredDistricts,
  onOpenMap,
  onSaved,
  onCleared,
}: CommuteOriginQuickDialogProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null)
  const pointerDownOutsideRef = useRef(false)
  const titleId = useId()

  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog) return
    if (open) {
      if (!dialog.open) {
        dialog.showModal()
      }
    } else if (dialog.open) {
      dialog.close()
    }
  }, [open])

  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog) return
    const handleClose = () => {
      onClose()
    }
    dialog.addEventListener("close", handleClose)
    return () => dialog.removeEventListener("close", handleClose)
  }, [onClose])

  // 兼容暂不支持 closedby="any" 的旧浏览器：仅当 pointerdown 与 pointerup 均落在弹窗矩形外时轻点关闭
  useEffect(() => {
    const dialog = dialogRef.current
    if (!dialog || "closedBy" in HTMLDialogElement.prototype) return

    const isOutside = (e: PointerEvent) => {
      const rect = dialog.getBoundingClientRect()
      return (
        e.clientX < rect.left ||
        e.clientX > rect.right ||
        e.clientY < rect.top ||
        e.clientY > rect.bottom
      )
    }

    const onPointerDown = (e: PointerEvent) => {
      pointerDownOutsideRef.current = e.target === dialog && isOutside(e)
    }

    const onPointerUp = (e: PointerEvent) => {
      const shouldClose = pointerDownOutsideRef.current && e.target === dialog && isOutside(e)
      pointerDownOutsideRef.current = false
      if (shouldClose && dialog.open) {
        dialog.close("dismiss")
      }
    }

    dialog.addEventListener("pointerdown", onPointerDown)
    dialog.addEventListener("pointerup", onPointerUp)
    return () => {
      dialog.removeEventListener("pointerdown", onPointerDown)
      dialog.removeEventListener("pointerup", onPointerUp)
    }
  }, [])

  return (
    <dialog
      ref={dialogRef}
      aria-labelledby={titleId}
      {...({ closedby: "any" } as Record<string, string>)}
      className="w-[min(92vw,520px)] rounded-2xl border border-[#d7e0ec] dark:border-white/[0.12] bg-white dark:bg-[#171d29] p-0 text-foreground shadow-2xl backdrop:bg-slate-950/45 backdrop:backdrop-blur-[2px]"
    >
      <div className="flex items-start justify-between gap-3 border-b border-slate-100 dark:border-white/10 px-5 py-3.5">
        <div>
          <h2 id={titleId} className="text-sm font-bold text-foreground flex items-center gap-1.5">
            <Navigation className="h-4 w-4 text-teal-600 dark:text-teal-400" />
            <span>设置常驻出发点</span>
          </h2>
          <p className="mt-0.5 text-xs text-muted-foreground">
            保存后同步写入本地数据库，Boss、智联、猎聘、51job、央国企与行情地图立即共用。
          </p>
        </div>
        <button
          type="button"
          onClick={() => dialogRef.current?.close()}
          aria-label="关闭"
          className="rounded-lg p-1.5 text-muted-foreground hover:bg-slate-100 dark:hover:bg-white/10 transition-colors cursor-pointer"
        >
          <X className="h-4 w-4" />
        </button>
      </div>

      <div className="p-5 space-y-4">
        <CommuteOriginField
          city={city}
          preferredDistricts={preferredDistricts}
          showMapShortcut={Boolean(onOpenMap)}
          onOpenMap={() => {
            dialogRef.current?.close()
            onOpenMap?.()
          }}
          onSaved={(saved) => {
            onSaved?.(saved)
            dialogRef.current?.close()
          }}
          onCleared={() => {
            onCleared?.()
            dialogRef.current?.close()
          }}
        />
        <div className="flex items-center justify-between gap-2 pt-2 border-t border-slate-100 dark:border-white/10 text-[11px] text-muted-foreground">
          <span>也可在「求职意向」中随时修改，按 Alt + P 可一键遮蔽位置信息。</span>
          <Button
            type="button"
            size="sm"
            variant="ghost"
            onClick={() => dialogRef.current?.close()}
            className="h-7 px-2.5 text-xs shrink-0"
          >
            关闭
          </Button>
        </div>
      </div>
    </dialog>
  )
}
