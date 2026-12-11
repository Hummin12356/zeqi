"use client"

import { useEffect, useMemo, useSyncExternalStore } from "react"
import { API_BASE } from "@/lib/api"

export type CommuteOriginSource =
  | "USER_MANUAL"
  | "MAP_PICK"
  | "PREFERRED_DISTRICT"
  | "HOME_CITY"
  | string

export type CommuteOriginPrecision =
  | "EXACT"
  | "DISTRICT_ESTIMATE"
  | "CITY_ESTIMATE"
  | "NONE"
  | string

export interface CommuteOrigin {
  city?: string
  lng: number
  lat: number
  label: string
  precision?: CommuteOriginPrecision
  query?: string
  source?: CommuteOriginSource
  updatedAt?: string
}

export interface CommuteOriginSummary {
  city?: string
  label: string
  query?: string
  precision?: CommuteOriginPrecision
  source?: CommuteOriginSource
  estimated?: boolean
}

export interface CommuteOriginStoreState {
  loaded: boolean
  defaultCity: string
  byCity: Record<string, CommuteOrigin>
  amapKeyConfigured: boolean
  revision: number
}

const LEGACY_STORAGE_KEY = "boss_map_commute_origin_v1"
const SYNC_STORAGE_KEY = "zeqi:commute-origin:sync"
const CHANNEL_NAME = "zeqi:commute-origin"

const WILDCARD_CITIES = new Set([
  "全国",
  "不限",
  "全部",
  "不限城市",
  "海外",
  "远程",
  "线上",
  "其他",
  "未知",
])

const INITIAL_STATE: CommuteOriginStoreState = {
  loaded: false,
  defaultCity: "",
  byCity: {},
  amapKeyConfigured: false,
  revision: 0,
}

let currentState: CommuteOriginStoreState = INITIAL_STATE
let inFlightLoad: Promise<CommuteOriginStoreState> | null = null
let pendingWrite: Promise<void> | null = null
let latestReadSeq = 0
let broadcastChannel: BroadcastChannel | null = null
let listenersAttached = false
const listeners = new Set<() => void>()

export function normalizeCityKey(raw?: string | null): string {
  const s = (raw || "").trim()
  if (!s) return ""
  const first = s.split(/[·•・/|\s,，-]+/)[0]?.trim() || ""
  if (!first) return ""
  const stripped = first.endsWith("市") && first.length > 1 ? first.slice(0, -1) : first
  if (!stripped || WILDCARD_CITIES.has(stripped)) return ""
  if (
    stripped.endsWith("区") ||
    stripped.endsWith("县") ||
    stripped.endsWith("镇") ||
    stripped.endsWith("街道")
  ) {
    return ""
  }
  return stripped
}

function isValidCoord(lng: unknown, lat: unknown): boolean {
  return (
    typeof lng === "number" &&
    Number.isFinite(lng) &&
    lng >= 73 &&
    lng <= 136 &&
    typeof lat === "number" &&
    Number.isFinite(lat) &&
    lat >= 3 &&
    lat <= 54
  )
}

function sanitizeOrigin(raw: unknown, fallbackCity = ""): CommuteOrigin | null {
  if (!raw || typeof raw !== "object") return null
  const o = raw as Record<string, unknown>
  if (!isValidCoord(o.lng, o.lat)) return null
  const city = typeof o.city === "string" ? normalizeCityKey(o.city) : normalizeCityKey(fallbackCity)
  const label = typeof o.label === "string" && o.label.trim() ? o.label.trim() : "已保存常驻点"
  const query = typeof o.query === "string" && o.query.trim() ? o.query.trim() : label
  return {
    city,
    lng: o.lng as number,
    lat: o.lat as number,
    label,
    query,
    precision: typeof o.precision === "string" ? o.precision : "EXACT",
    source: typeof o.source === "string" ? o.source : "USER_MANUAL",
    updatedAt: typeof o.updatedAt === "string" ? o.updatedAt : undefined,
  }
}

function parseServerStore(data: Record<string, unknown>, bumpRevision: boolean): CommuteOriginStoreState {
  const rawByCity =
    data.byCity && typeof data.byCity === "object" ? (data.byCity as Record<string, unknown>) : {}
  const nextByCity: Record<string, CommuteOrigin> = {}
  for (const [key, val] of Object.entries(rawByCity)) {
    const clean = sanitizeOrigin(val, key)
    if (clean) {
      const storeKey = clean.city || normalizeCityKey(key)
      nextByCity[storeKey] = clean
    }
  }
  const rawDefault = typeof data.defaultCity === "string" ? normalizeCityKey(data.defaultCity) : ""
  const defaultCity =
    rawDefault && nextByCity[rawDefault] ? rawDefault : Object.keys(nextByCity)[0] || ""
  const amapKeyConfigured =
    typeof data.amapKeyConfigured === "boolean"
      ? data.amapKeyConfigured
      : currentState.amapKeyConfigured

  return {
    loaded: true,
    defaultCity,
    byCity: nextByCity,
    amapKeyConfigured,
    revision: bumpRevision ? currentState.revision + 1 : currentState.revision,
  }
}

function emitState(next: CommuteOriginStoreState) {
  currentState = next
  for (const listener of listeners) {
    listener()
  }
}

function notifyCrossTab() {
  if (typeof window === "undefined") return
  try {
    broadcastChannel?.postMessage({ type: "updated", ts: Date.now() })
  } catch {}
  try {
    window.localStorage.setItem(SYNC_STORAGE_KEY, String(Date.now()))
  } catch {}
}

function attachCrossTabListeners() {
  if (listenersAttached || typeof window === "undefined") return
  listenersAttached = true
  try {
    if ("BroadcastChannel" in window) {
      broadcastChannel = new BroadcastChannel(CHANNEL_NAME)
      broadcastChannel.onmessage = () => {
        void refreshCommuteOriginStore(true)
      }
    }
  } catch {}
  window.addEventListener("storage", (event: StorageEvent) => {
    if (event.key === SYNC_STORAGE_KEY) {
      void refreshCommuteOriginStore(true)
    }
  })
}

function readLegacyOrigin(): {
  lng: number
  lat: number
  label: string
  query?: string
  queryCity?: string
  precision?: string
} | null {
  if (typeof window === "undefined") return null
  try {
    const raw = window.localStorage.getItem(LEGACY_STORAGE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as Record<string, unknown>
    if (!isValidCoord(parsed.lng, parsed.lat)) {
      window.localStorage.removeItem(LEGACY_STORAGE_KEY)
      return null
    }
    return {
      lng: parsed.lng as number,
      lat: parsed.lat as number,
      label: typeof parsed.label === "string" && parsed.label.trim() ? parsed.label.trim() : "已保存常驻点",
      query: typeof parsed.query === "string" ? parsed.query.trim() : undefined,
      queryCity: typeof parsed.queryCity === "string" ? parsed.queryCity.trim() : undefined,
      precision: typeof parsed.precision === "string" ? parsed.precision : "EXACT",
    }
  } catch {
    return null
  }
}

function clearLegacyOriginStorage() {
  if (typeof window === "undefined") return
  try {
    window.localStorage.removeItem(LEGACY_STORAGE_KEY)
  } catch {}
}

export async function refreshCommuteOriginStore(bumpRevision = false): Promise<CommuteOriginStoreState> {
  if (typeof window === "undefined") return currentState
  attachCrossTabListeners()
  while (pendingWrite) await pendingWrite
  const reqSeq = ++latestReadSeq
  try {
    const res = await fetch(`${API_BASE}/api/scoring/commute-origin`, { cache: "no-store" })
    const data = (await res.json().catch(() => null)) as Record<string, unknown> | null
    if (!res.ok || !data?.success) {
      return currentState
    }
    if (reqSeq !== latestReadSeq) {
      return currentState
    }
    const next = parseServerStore(data, bumpRevision)
    emitState(next)

    // 迁移提交时由后端检查同城是否已有常驻点，其他窗口新保存的值优先。
    const legacy = readLegacyOrigin()
    if (legacy) {
      if (Object.keys(next.byCity).length === 0) {
        await writeCommuteOrigin("PUT", "", {
          city: legacy.queryCity || "",
          lng: legacy.lng,
          lat: legacy.lat,
          label: legacy.label,
          query: legacy.query || legacy.label,
          precision: legacy.precision || "EXACT",
          source: legacy.query ? "USER_MANUAL" : "MAP_PICK",
          onlyIfAbsent: true,
        })
      } else {
        clearLegacyOriginStorage()
      }
    }
    return currentState
  } catch {
    return currentState
  }
}

export async function fetchEffectiveCommuteOriginPreview(
  city?: string | null,
  districts?: string[],
  signal?: AbortSignal
): Promise<CommuteOriginSummary | null> {
  if (typeof window === "undefined") return null
  try {
    const params = new URLSearchParams()
    if (city && city.trim()) params.set("city", city.trim())
    if (districts !== undefined) {
      params.set(
        "districts",
        districts
          .map((d) => d.trim())
          .filter(Boolean)
          .join(",")
      )
    }
    const qs = params.toString()
    const res = await fetch(`${API_BASE}/api/scoring/commute-origin${qs ? `?${qs}` : ""}`, {
      cache: "no-store",
      signal,
    })
    const data = (await res.json().catch(() => null)) as Record<string, unknown> | null
    if (!res.ok || !data?.success) return null
    const eff = data.effectiveOrigin as Record<string, unknown> | null | undefined
    if (!eff || typeof eff !== "object" || typeof eff.label !== "string" || !eff.label.trim()) {
      return null
    }
    return {
      city: typeof eff.city === "string" ? eff.city : undefined,
      label: eff.label,
      query: typeof eff.query === "string" ? eff.query : undefined,
      precision: typeof eff.precision === "string" ? eff.precision : undefined,
      source: typeof eff.source === "string" ? eff.source : undefined,
      estimated: Boolean(eff.estimated),
    }
  } catch {
    return null
  }
}

export function ensureCommuteOriginLoaded(): Promise<CommuteOriginStoreState> {
  if (currentState.loaded) return Promise.resolve(currentState)
  if (!inFlightLoad) {
    inFlightLoad = refreshCommuteOriginStore(false).finally(() => {
      inFlightLoad = null
    })
  }
  return inFlightLoad
}

type CommuteOriginWriteResult = { success: boolean; saved?: CommuteOrigin | null; message?: string }

function writeCommuteOrigin(
  method: "PUT" | "DELETE",
  query: string,
  body?: object
): Promise<CommuteOriginWriteResult> {
  // 同窗口的写入按发起顺序执行。读取等待在途写入，并丢弃写入前的响应。
  ++latestReadSeq
  const request: Promise<CommuteOriginWriteResult> = (pendingWrite ?? Promise.resolve()).then(async () => {
    try {
      const res = await fetch(`${API_BASE}/api/scoring/commute-origin${query}`, {
        method,
        ...(body ? { headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) } : {}),
      })
      const data = (await res.json().catch(() => null)) as Record<string, unknown> | null
      if (!res.ok || data?.success !== true) {
        return {
          success: false,
          message: (data?.message as string) || (method === "DELETE" ? "清除常驻点失败" : "保存常驻点失败"),
        }
      }
      ++latestReadSeq
      clearLegacyOriginStorage()
      const next = parseServerStore(data, true)
      emitState(next)
      notifyCrossTab()
      return {
        success: true,
        saved: sanitizeOrigin(data.saved, next.defaultCity),
        message: (data.message as string) || (method === "DELETE" ? "已清除手动常驻点" : "已保存常驻出发点"),
      }
    } catch {
      return { success: false, message: "无法连接后端服务，请稍后重试" }
    }
  })
  const settled = request.then(() => undefined)
  pendingWrite = settled
  void settled.then(() => {
    if (pendingWrite === settled) pendingWrite = null
  })
  return request
}

export async function saveCommuteOriginByAddress(address: string, city?: string): Promise<CommuteOriginWriteResult> {
  const cleanAddress = address.trim()
  if (!cleanAddress) {
    return { success: false, message: "请输入常驻地、小区或地铁站名称" }
  }
  return writeCommuteOrigin("PUT", "", { address: cleanAddress, city: city?.trim() || "" })
}

export async function saveCommuteOriginByCoords(input: {
  city?: string
  lng: number
  lat: number
  label: string
  query?: string
  precision?: string
  source?: string
}): Promise<CommuteOriginWriteResult> {
  return writeCommuteOrigin("PUT", "", {
    ...input,
    city: input.city?.trim() || "",
    query: input.query || input.label,
    precision: input.precision || "EXACT",
    source: input.source || "MAP_PICK",
  })
}

export function clearCommuteOrigin(city?: string): Promise<CommuteOriginWriteResult> {
  const query = city === undefined ? "" : `?${new URLSearchParams({ city: city.trim() })}`
  return writeCommuteOrigin("DELETE", query)
}

export function pickSavedOriginForCity(
  store: CommuteOriginStoreState,
  city?: string | null,
  allowDefaultFallback = false
): CommuteOrigin | null {
  const norm = normalizeCityKey(city)
  if (norm) {
    if (store.byCity[norm]) return store.byCity[norm]
    if (!allowDefaultFallback) return null
  }
  if (store.defaultCity && store.byCity[store.defaultCity]) {
    return store.byCity[store.defaultCity]
  }
  const values = Object.values(store.byCity)
  return values.length > 0 ? values[0] : null
}

function subscribe(onChange: () => void) {
  listeners.add(onChange)
  return () => {
    listeners.delete(onChange)
  }
}

function getSnapshot(): CommuteOriginStoreState {
  return currentState
}

function getServerSnapshot(): CommuteOriginStoreState {
  return INITIAL_STATE
}

export function useCommuteOriginStore(): CommuteOriginStoreState {
  const store = useSyncExternalStore(subscribe, getSnapshot, getServerSnapshot)
  useEffect(() => {
    attachCrossTabListeners()
    void ensureCommuteOriginLoaded()
  }, [])
  return store
}

export function useCommuteOrigin(
  city?: string | null,
  allowDefaultFallback = false
): CommuteOrigin | null {
  const store = useCommuteOriginStore()
  return useMemo(
    () => pickSavedOriginForCity(store, city, allowDefaultFallback),
    [store, city, allowDefaultFallback]
  )
}
