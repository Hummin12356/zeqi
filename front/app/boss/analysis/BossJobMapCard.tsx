"use client"

import { memo, useEffect, useMemo, useRef, useState } from "react"
import Link from "next/link"
import type LType from "leaflet"
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { InfoTip, Tooltip } from "@/components/ui/tooltip"
import { API_BASE } from "@/lib/api"
import {
  clearCommuteOrigin,
  normalizeCityKey,
  pickSavedOriginForCity,
  saveCommuteOriginByAddress,
  saveCommuteOriginByCoords,
  useCommuteOriginStore,
} from "@/lib/commute-origin"
import { isImeSafeEnter } from "@/lib/utils"
import { getPlatformDescriptor, normalizePlatformId, type PlatformId } from "@/lib/platforms"
import {
  ArrowLeft,
  ArrowRight,
  Building2,
  Compass,
  Crosshair,
  Flame,
  Layers,
  MapPin,
  Navigation,
  RefreshCw,
  Settings,
  Sparkles,
  Star,
  Target,
  X,
} from "lucide-react"

export type MapJobPoint = {
  id: number
  platform?: string
  platformLabel?: string
  sourcePlatforms?: string[]
  jobName?: string
  companyName?: string
  salary?: string
  salaryMedianK?: number | null
  location?: string
  city?: string
  district?: string
  businessDistrict?: string | null
  buildingName?: string | null
  companyAddress?: string | null
  longitude?: number | null
  latitude?: number | null
  geoPrecision?: "EXACT" | "DISTRICT_ESTIMATE" | "CITY_ESTIMATE" | "NONE" | string
  geoSource?: string | null
  grade?: string | null
  totalScore?: number | null
  hrActiveStatus?: string | null
  activeHr?: boolean
  deliveryStatus?: string | null
  industry?: string | null
  companyScale?: string | null
  financingStage?: string | null
  experience?: string | null
  degree?: string | null
  jobUrl?: string | null
  preferredDistrict?: boolean
}

export type GeoMapData = {
  amapKeyConfigured: boolean
  totalJobCount: number
  exactCount: number
  estimatedCount: number
  unlocatedCount: number
  backfillJobIds?: number[]
  backfillJobIdsByPlatform?: Record<string, number[]>
  homeCity?: string | null
  centerLng?: number | null
  centerLat?: number | null
  points: MapJobPoint[]
}

function mapPointKey(point: MapJobPoint, fallbackPlatform: PlatformId | "all") {
  return `${normalizePlatformId(point.platform ?? fallbackPlatform)}:${point.id}`
}

interface MapCluster {
  key: string
  label: string
  subLabel: string
  lng: number
  lat: number
  points: MapJobPoint[]
  exactCount: number
  estimatedCount: number
  saCount: number
  activeHrCount: number
  avgSalaryK: number | null
  bestGrade: string | null
  bestScore: number | null
  preferred: boolean
  district: string
}

interface BossJobMapCardProps {
  platform?: PlatformId | "all"
  geoMap?: GeoMapData | null
  activeLocationFilter?: string
  loading?: boolean
  onGeoBackfilled?: () => void
  onOpenJobDetail?: (jobId: number, platform?: PlatformId) => void
  onNavigateToJobs?: (preset: { location?: string; keyword?: string; grades?: string[] }) => void
}


const GRADE_PRIORITY: Record<string, number> = { S: 5, A: 4, B: 3, C: 2, D: 1 }

const GRADE_COLORS: Record<string, { bg: string; ring: string; badge: string }> = {
  S: { bg: "#10b981", ring: "rgba(16,185,129,0.28)", badge: "bg-emerald-500 text-white" },
  A: { bg: "#3b82f6", ring: "rgba(59,130,246,0.28)", badge: "bg-blue-500 text-white" },
  B: { bg: "#06b6d4", ring: "rgba(6,182,212,0.28)", badge: "bg-cyan-500 text-white" },
  C: { bg: "#f59e0b", ring: "rgba(245,158,11,0.28)", badge: "bg-amber-500 text-white" },
  D: { bg: "#f43f5e", ring: "rgba(244,63,94,0.28)", badge: "bg-rose-500 text-white" },
}

function getSalaryColor(avgK: number | null): { bg: string; ring: string } {
  if (avgK == null) return { bg: "#64748b", ring: "rgba(100,116,139,0.25)" }
  if (avgK >= 20) return { bg: "#7c3aed", ring: "rgba(124,58,237,0.28)" }
  if (avgK >= 14) return { bg: "#10b981", ring: "rgba(16,185,129,0.28)" }
  if (avgK >= 9) return { bg: "#3b82f6", ring: "rgba(59,130,246,0.28)" }
  return { bg: "#0ea5e9", ring: "rgba(14,165,233,0.25)" }
}

function haversineKm(lat1: number, lng1: number, lat2: number, lng2: number): number {
  const toRad = (deg: number) => (deg * Math.PI) / 180
  const R = 6371
  const dLat = toRad(lat2 - lat1)
  const dLng = toRad(lng2 - lng1)
  const a =
    Math.sin(dLat / 2) * Math.sin(dLat / 2) +
    Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLng / 2) * Math.sin(dLng / 2)
  return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
}

function escapeHtml(raw: string): string {
  return raw
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;")
}

function resolveHubLabel(p: MapJobPoint): string {
  if (p.geoPrecision === "EXACT") {
    if (p.buildingName && p.buildingName.trim()) return p.buildingName.trim()
    if (p.businessDistrict && p.businessDistrict.trim()) return p.businessDistrict.trim()
  }
  if (p.businessDistrict && p.businessDistrict.trim()) return p.businessDistrict.trim()
  if (p.district && p.district !== "未标注区域") return p.district
  return p.location || "未知区域"
}

function sortJobsInsideCluster(points: MapJobPoint[]): MapJobPoint[] {
  return [...points].sort((a, b) => {
    const sa = a.totalScore ?? -1
    const sb = b.totalScore ?? -1
    if (sb !== sa) return sb - sa
    const ka = a.salaryMedianK ?? -1
    const kb = b.salaryMedianK ?? -1
    return kb - ka
  })
}

function summarizeCluster(key: string, points: MapJobPoint[], lng: number, lat: number): MapCluster {
  let exactCount = 0
  let estimatedCount = 0
  let saCount = 0
  let activeHrCount = 0
  let salSum = 0
  let salCnt = 0
  let bestGrade: string | null = null
  let bestScore: number | null = null
  let preferred = false

  const districtFreq = new Map<string, number>()
  const buildingFreq = new Map<string, number>()

  for (const p of points) {
    if (p.geoPrecision === "EXACT") exactCount++
    else estimatedCount++
    if (p.grade === "S" || p.grade === "A") saCount++
    if (p.activeHr) activeHrCount++
    if (p.preferredDistrict) preferred = true
    if (p.salaryMedianK != null) {
      salSum += p.salaryMedianK
      salCnt++
    }
    if (p.grade && (GRADE_PRIORITY[p.grade] ?? 0) > (GRADE_PRIORITY[bestGrade || ""] ?? 0)) {
      bestGrade = p.grade
    }
    if (p.totalScore != null && (bestScore == null || p.totalScore > bestScore)) {
      bestScore = p.totalScore
    }
    const dist = p.district && p.district !== "未标注区域" ? p.district : p.location || ""
    if (dist) districtFreq.set(dist, (districtFreq.get(dist) || 0) + 1)
    const bld = p.buildingName?.trim() || p.businessDistrict?.trim() || ""
    if (bld) buildingFreq.set(bld, (buildingFreq.get(bld) || 0) + 1)
  }

  const topDistrict = [...districtFreq.entries()].sort((a, b) => b[1] - a[1])[0]?.[0] || "未知区域"
  const sortedBuildings = [...buildingFreq.entries()].sort((a, b) => b[1] - a[1])

  let label = topDistrict
  let subLabel = ""
  if (exactCount > 0 && sortedBuildings.length > 0) {
    if (sortedBuildings.length === 1) {
      label = sortedBuildings[0][0]
      subLabel = topDistrict
    } else {
      label = `${sortedBuildings[0][0]}等${sortedBuildings.length}处`
      subLabel = topDistrict
    }
  } else {
    label = topDistrict
    subLabel = sortedBuildings.length > 0 ? `含 ${sortedBuildings[0][0]} 等写字楼` : "区级估算"
  }

  return {
    key,
    label,
    subLabel,
    lng,
    lat,
    points: sortJobsInsideCluster(points),
    exactCount,
    estimatedCount,
    saCount,
    activeHrCount,
    avgSalaryK: salCnt > 0 ? Math.round((salSum / salCnt) * 10) / 10 : null,
    bestGrade,
    bestScore,
    preferred,
    district: topDistrict,
  }
}

/**
 * 轻量缩放置信聚合器：不依赖第三方 cluster 插件，按当前缩放级别对应的地理半径动态聚合紧邻点位，
 * 同时将精准点位与区级估算点位分开归组，避免混淆坐标精度。
 */
function buildZoomClusters(points: MapJobPoint[], zoom: number): MapCluster[] {
  const located = points.filter((p) => p.longitude != null && p.latitude != null)
  if (located.length === 0) return []

  // 根据缩放级别估算约 48px 对应的经纬度阈值（高缩放时几乎只合并同栋写字楼）
  const degThreshold = zoom >= 16 ? 0.0005 : zoom >= 14 ? 0.0018 : zoom >= 12 ? 0.0065 : zoom >= 10 ? 0.022 : 0.08

  const exactPoints = located.filter((p) => p.geoPrecision === "EXACT")
  const estimatePoints = located.filter((p) => p.geoPrecision !== "EXACT")
  const clusters: MapCluster[] = []

  // 1. 精准点位按空间距离聚合
  const exactBuckets: { lngSum: number; latSum: number; items: MapJobPoint[] }[] = []
  for (const p of exactPoints) {
    const lng = p.longitude as number
    const lat = p.latitude as number
    let target: (typeof exactBuckets)[number] | null = null
    let bestDist = Infinity
    for (const b of exactBuckets) {
      const cLng = b.lngSum / b.items.length
      const cLat = b.latSum / b.items.length
      const d = Math.hypot(lng - cLng, lat - cLat)
      if (d <= degThreshold && d < bestDist) {
        bestDist = d
        target = b
      }
    }
    if (target) {
      target.lngSum += lng
      target.latSum += lat
      target.items.push(p)
    } else {
      exactBuckets.push({ lngSum: lng, latSum: lat, items: [p] })
    }
  }
  exactBuckets.forEach((b, idx) => {
    const cLng = b.lngSum / b.items.length
    const cLat = b.latSum / b.items.length
    clusters.push(summarizeCluster(`exact-${idx}-${cLng.toFixed(4)}-${cLat.toFixed(4)}`, b.items, cLng, cLat))
  })

  // 2. 区级/市级估算点按行政区归组（保持诚实标注，绝不与精准点混在一起伪造精度）
  const estByDistrict = new Map<string, MapJobPoint[]>()
  for (const p of estimatePoints) {
    const city = p.city || p.location?.split(/[·•・/|\s]/)[0]?.trim() || ""
    const distKey = [city, p.longitude?.toFixed(5), p.latitude?.toFixed(5)].join("|")
    const arr = estByDistrict.get(distKey) || []
    arr.push(p)
    estByDistrict.set(distKey, arr)
  }
  estByDistrict.forEach((items, distKey) => {
    const lng = items.reduce((s, x) => s + (x.longitude as number), 0) / items.length
    const lat = items.reduce((s, x) => s + (x.latitude as number), 0) / items.length
    clusters.push(summarizeCluster(`est-${distKey}`, items, lng, lat))
  })

  return clusters.sort((a, b) => b.points.length - a.points.length || (b.avgSalaryK ?? -1) - (a.avgSalaryK ?? -1))
}

/**
 * 右侧默认「热门写字楼 / 商圈榜」归组（按写字楼名或商圈聚合，与缩放无关，便于稳定浏览）。
 */
function buildHubRankings(points: MapJobPoint[]): MapCluster[] {
  const byHub = new Map<string, MapJobPoint[]>()
  for (const p of points) {
    if (p.longitude == null || p.latitude == null) continue
    const hub = p.buildingName?.trim() || p.businessDistrict?.trim() || p.district || p.location || "未知区域"
    const city = p.city || p.location?.split(/[·•・/|\s]/)[0]?.trim() || ""
    const key = [city, p.district || "", hub].join("|")
    const arr = byHub.get(key) || []
    arr.push(p)
    byHub.set(key, arr)
  }
  const hubs: MapCluster[] = []
  byHub.forEach((items, key) => {
    const exactItems = items.filter((x) => x.geoPrecision === "EXACT")
    const coordSrc = exactItems.length > 0 ? exactItems : items
    const lng = coordSrc.reduce((s, x) => s + (x.longitude as number), 0) / coordSrc.length
    const lat = coordSrc.reduce((s, x) => s + (x.latitude as number), 0) / coordSrc.length
    const summary = summarizeCluster(`hub-${key}`, items, lng, lat)
    const [, , rawHubName] = key.split("|")
    hubs.push({
      ...summary,
      label: rawHubName || summary.label,
    })
  })
  return hubs.sort((a, b) => {
    if (b.points.length !== a.points.length) return b.points.length - a.points.length
    if (b.saCount !== a.saCount) return b.saCount - a.saCount
    return (b.avgSalaryK ?? -1) - (a.avgSalaryK ?? -1)
  })
}

const BossJobMapCard = memo(function BossJobMapCard({
  platform = "boss",
  geoMap,
  activeLocationFilter,
  loading = false,
  onGeoBackfilled,
  onOpenJobDetail,
  onNavigateToJobs,
}: BossJobMapCardProps) {
  const mapContainerRef = useRef<HTMLDivElement | null>(null)
  const leafletRef = useRef<typeof LType | null>(null)
  const mapRef = useRef<LType.Map | null>(null)
  const markerLayerRef = useRef<LType.LayerGroup | null>(null)
  const originLayerRef = useRef<LType.LayerGroup | null>(null)
  const lastBoundsSigRef = useRef<string>("")

  const [mapReady, setMapReady] = useState(false)
  const [zoom, setZoom] = useState(12)
  const [viewMode, setViewMode] = useState<"cluster" | "heat">("cluster")
  const [colorBy, setColorBy] = useState<"grade" | "salary">("grade")
  const [onlySA, setOnlySA] = useState(false)
  const [selectedClusterKey, setSelectedClusterKey] = useState<string | null>(null)
  const [selectedHubOverride, setSelectedHubOverride] = useState<MapCluster | null>(null)

  // 高德补全状态
  const [backfilling, setBackfilling] = useState(false)
  const [backfillNotice, setBackfillNotice] = useState<{ success: boolean; text: string } | null>(null)

  // 常驻地通勤圈状态（SQLite 全平台统一持久化；优先与当前筛选城市对齐避免跨城覆盖原城常驻点）
  const mapCityHint = useMemo(
    () => normalizeCityKey(activeLocationFilter) || normalizeCityKey(geoMap?.homeCity),
    [activeLocationFilter, geoMap?.homeCity]
  )
  const commuteStore = useCommuteOriginStore()
  const commuteOrigin = useMemo(
    () => pickSavedOriginForCity(commuteStore, mapCityHint, !mapCityHint),
    [commuteStore, mapCityHint]
  )
  const [showOriginPanel, setShowOriginPanel] = useState(false)
  const [originInput, setOriginInput] = useState("")
  const [originPending, setOriginPending] = useState<"resolve" | "pick" | "clear" | null>(null)
  const [originTip, setOriginTip] = useState<string | null>(null)
  const [pickingOnMap, setPickingOnMap] = useState(false)
  const [showCommuteRings, setShowCommuteRings] = useState(true)

  useEffect(() => {
    setOriginInput(commuteOrigin?.query || commuteOrigin?.label || "")
  }, [commuteOrigin?.query, commuteOrigin?.label, mapCityHint])

  // 过滤地图内点位
  const filteredPoints = useMemo(() => {
    const raw = geoMap?.points || []
    if (!onlySA) return raw
    return raw.filter((p) => p.grade === "S" || p.grade === "A")
  }, [geoMap?.points, onlySA])

  const clusters = useMemo(() => buildZoomClusters(filteredPoints, zoom), [filteredPoints, zoom])
  const hubRankings = useMemo(() => buildHubRankings(filteredPoints), [filteredPoints])

  const activeCluster = useMemo(() => {
    if (selectedHubOverride) {
      // 尽量刷新成最新筛选后的子集
      const ids = new Set(selectedHubOverride.points.map((point) => mapPointKey(point, platform)))
      const refreshed = filteredPoints.filter((point) => ids.has(mapPointKey(point, platform)))
      if (refreshed.length === 0) return null
      return summarizeCluster(selectedHubOverride.key, refreshed, selectedHubOverride.lng, selectedHubOverride.lat)
    }
    if (!selectedClusterKey) return null
    return clusters.find((c) => c.key === selectedClusterKey) || null
  }, [selectedHubOverride, selectedClusterKey, clusters, filteredPoints, platform])

  // 当筛选变化导致原选中聚落消失时自动回退到商圈榜
  useEffect(() => {
    if (selectedClusterKey && !clusters.some((c) => c.key === selectedClusterKey)) {
      setSelectedClusterKey(null)
    }
  }, [clusters, selectedClusterKey])

  // 初始化 Leaflet 地图实例（动态 client-only import，确保 Next.js 静态导出无 SSR 问题）
  useEffect(() => {
    let cancelled = false
    let localMap: LType.Map | null = null

    const init = async () => {
      if (!mapContainerRef.current || mapRef.current) return
      const L = (await import("leaflet")).default
      if (cancelled || !mapContainerRef.current) return

      leafletRef.current = L
      const initLat = geoMap?.centerLat ?? 22.817
      const initLng = geoMap?.centerLng ?? 108.3665

      localMap = L.map(mapContainerRef.current, {
        center: [initLat, initLng],
        zoom: 12,
        minZoom: 4,
        maxZoom: 18,
        zoomControl: false,
        attributionControl: true,
      })

      L.control.zoom({ position: "bottomright" }).addTo(localMap)

      // 0-Key 高德公开街道瓦片（原生 GCJ-02 坐标系，与 Boss 原生坐标和高德地理编码 100% 零偏移对齐）
      L.tileLayer("https://webrd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}", {
        subdomains: ["1", "2", "3", "4"],
        maxZoom: 18,
        attribution: "地图底图 © 高德开放平台",
      }).addTo(localMap)

      markerLayerRef.current = L.layerGroup().addTo(localMap)
      originLayerRef.current = L.layerGroup().addTo(localMap)

      localMap.on("zoomend", () => {
        if (localMap) setZoom(localMap.getZoom())
      })

      mapRef.current = localMap
      setMapReady(true)

      // 容器刚渲染完触发一次尺寸校正，防止 Tab 切换时瓦片灰块
      setTimeout(() => {
        localMap?.invalidateSize()
      }, 150)
    }

    init()

    return () => {
      cancelled = true
      if (localMap) {
        localMap.remove()
      }
      mapRef.current = null
      markerLayerRef.current = null
      originLayerRef.current = null
      setMapReady(false)
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  // 监听「图上选点」模式点击事件
  useEffect(() => {
    const map = mapRef.current
    if (!map || !mapReady) return
    const container = map.getContainer()
    if (pickingOnMap) {
      container.style.cursor = "crosshair"
    } else {
      container.style.cursor = ""
    }
    const handleClick = (e: LType.LeafletMouseEvent) => {
      if (!pickingOnMap || originPending || loading) return
      const lng = Math.round(e.latlng.lng * 1e6) / 1e6
      const lat = Math.round(e.latlng.lat * 1e6) / 1e6
      const label = `自选常驻点 (${lat.toFixed(3)}, ${lng.toFixed(3)})`
      setPickingOnMap(false)
      setOriginPending("pick")
      void saveCommuteOriginByCoords({
        city: mapCityHint,
        lng,
        lat,
        label,
        query: label,
        precision: "EXACT",
        source: "MAP_PICK",
      }).then((res) => {
        if (res.success) {
          setShowCommuteRings(true)
          setOriginTip("已保存常驻参考点并同步全部国内平台，已开启 3 / 5 / 10km 通勤参考圈")
        } else {
          setOriginTip(res.message || "保存地图常驻点失败，请重试")
        }
      }).finally(() => setOriginPending(null))
    }
    map.on("click", handleClick)
    return () => {
      map.off("click", handleClick)
      container.style.cursor = ""
    }
  }, [mapReady, pickingOnMap, mapCityHint, loading, originPending])

  // 样本集变化时自动 fitBounds 居中（用户手动缩放时绝不打断）
  const mapCenterLat = geoMap?.centerLat
  const mapCenterLng = geoMap?.centerLng
  useEffect(() => {
    const map = mapRef.current
    const L = leafletRef.current
    if (!map || !L || !mapReady) return

    const located = filteredPoints.filter((p) => p.longitude != null && p.latitude != null)
    if (located.length === 0) {
      if (mapCenterLat != null && mapCenterLng != null) {
        const sig = `center:${mapCenterLat},${mapCenterLng}`
        if (sig !== lastBoundsSigRef.current) {
          lastBoundsSigRef.current = sig
          map.setView([mapCenterLat, mapCenterLng], 12, { animate: false })
        }
      }
      return
    }
    const sig = located.map((p) => `${mapPointKey(p, platform)}:${p.longitude?.toFixed(4)},${p.latitude?.toFixed(4)}`).join("|")
    if (!sig || sig === lastBoundsSigRef.current) return
    lastBoundsSigRef.current = sig

    const latLngs: [number, number][] = located.map((p) => [p.latitude as number, p.longitude as number])
    if (latLngs.length === 1) {
      map.setView(latLngs[0], 14, { animate: false })
    } else {
      const bounds = L.latLngBounds(latLngs)
      if (bounds.isValid()) {
        map.fitBounds(bounds, { padding: [46, 46], maxZoom: 15, animate: false })
      }
    }
  }, [filteredPoints, mapReady, platform, mapCenterLat, mapCenterLng])

  // 绘制点位聚合 / 热力分布图层（就地刷新 LayerGroup，零闪烁）
  useEffect(() => {
    const map = mapRef.current
    const L = leafletRef.current
    const layer = markerLayerRef.current
    if (!map || !L || !layer || !mapReady) return

    layer.clearLayers()

    if (viewMode === "heat") {
      // 热力密度模式：按岗位数量与均薪渲染柔和径向热晕
      const maxCount = Math.max(1, ...clusters.map((c) => c.points.length))
      for (const c of clusters) {
        const ratio = c.points.length / maxCount
        const diameter = Math.round(52 + ratio * 84)
        const color =
          ratio >= 0.7
            ? "rgba(239, 68, 68, 0.55)"
            : ratio >= 0.35
            ? "rgba(245, 158, 11, 0.52)"
            : "rgba(16, 185, 129, 0.48)"
        const midColor =
          ratio >= 0.7
            ? "rgba(245, 158, 11, 0.25)"
            : ratio >= 0.35
            ? "rgba(59, 130, 246, 0.22)"
            : "rgba(6, 182, 212, 0.18)"

        const icon = L.divIcon({
          className: "boss-map-heat-icon",
          iconSize: [diameter, diameter],
          iconAnchor: [diameter / 2, diameter / 2],
          html: `
            <div style="
              width:${diameter}px;height:${diameter}px;border-radius:9999px;
              background:radial-gradient(circle, ${color} 0%, ${midColor} 52%, rgba(255,255,255,0) 74%);
              display:flex;align-items:center;justify-content:center;pointer-events:auto;cursor:pointer;
            ">
              <span style="
                background:rgba(15,23,42,0.78);color:#fff;font-size:11px;font-weight:700;
                padding:2px 7px;border-radius:9999px;white-space:nowrap;
                box-shadow:0 2px 6px rgba(15,23,42,0.28);
              ">${escapeHtml(c.label)} · ${c.points.length}岗</span>
            </div>
          `,
        })
        const marker = L.marker([c.lat, c.lng], { icon })
        marker.on("click", () => {
          setSelectedHubOverride(null)
          setSelectedClusterKey(c.key)
        })
        marker.addTo(layer)
      }
      return
    }

    // 点位聚合模式
    for (const c of clusters) {
      const isSelected = activeCluster?.key === c.key
      const isEstimateOnly = c.exactCount === 0
      const palette =
        colorBy === "salary"
          ? getSalaryColor(c.avgSalaryK)
          : GRADE_COLORS[c.bestGrade || ""] || { bg: "#64748b", ring: "rgba(100,116,139,0.25)" }

      const shortName = c.label.length > 9 ? c.label.slice(0, 8) + "…" : c.label
      const salaryText = c.avgSalaryK != null ? ` · 均${c.avgSalaryK}K` : ""
      const estTag = isEstimateOnly ? `<span style="opacity:.82;font-size:10px;margin-left:3px;">(区估)</span>` : ""
      const starMark = c.preferred ? `<span style="color:#fef08a;margin-right:2px;">★</span>` : ""

      const borderStyle = isSelected
        ? "2.5px solid #0f172a"
        : isEstimateOnly
        ? "1.5px dashed rgba(255,255,255,0.9)"
        : "1.5px solid rgba(255,255,255,0.92)"

      const html = `
        <div style="
          display:inline-flex;align-items:center;gap:4px;
          background:${palette.bg};color:#ffffff;
          border:${borderStyle};
          border-radius:9999px;padding:${isSelected ? "5px 11px" : "4px 9px"};
          font-size:11.5px;font-weight:600;line-height:1.2;white-space:nowrap;
          box-shadow:${isSelected ? `0 0 0 6px ${palette.ring}, 0 6px 16px rgba(15,23,42,0.3)` : `0 0 0 3px ${palette.ring}, 0 3px 10px rgba(15,23,42,0.22)`};
          transform:${isSelected ? "scale(1.06)" : "scale(1)"};
          transition:transform 120ms ease;
          cursor:pointer;
        ">
          ${starMark}
          <span>${escapeHtml(shortName)}</span>
          <span style="
            background:rgba(15,23,42,0.22);padding:1px 5px;border-radius:9999px;
            font-size:10.5px;font-weight:700;
          ">${c.points.length}岗${escapeHtml(salaryText)}</span>
          ${estTag}
        </div>
      `

      const icon = L.divIcon({
        className: "boss-map-cluster-icon",
        html,
        iconSize: [0, 0],
        iconAnchor: [50, 14],
      })

      const marker = L.marker([c.lat, c.lng], {
        icon,
        zIndexOffset: isSelected ? 600 : c.exactCount > 0 ? 200 : 50,
      })

      const distLine = commuteOrigin
        ? `<div style="margin-top:2px;color:#0284c7;">距常驻点约 <span class="privacy-mask" style="display:inline-block;">${haversineKm(commuteOrigin.lat, commuteOrigin.lng, c.lat, c.lng).toFixed(1)} km</span></div>`
        : ""
      marker.bindTooltip(
        `<div style="font-size:11.5px;line-height:1.45;">
          <div style="font-weight:700;">${escapeHtml(c.label)}${isEstimateOnly ? "（区级估算）" : ""}</div>
          <div>${c.points.length} 个在招岗位 · S/A 优质 ${c.saCount} 岗 · 活跃HR ${c.activeHrCount} 岗</div>
          <div>挂牌均薪：${c.avgSalaryK != null ? `${c.avgSalaryK}K` : "面议"}</div>
          ${distLine}
          <div style="color:#64748b;margin-top:2px;">点击在右侧查看该处岗位清单</div>
        </div>`,
        { direction: "top", offset: [0, -14], opacity: 0.96 }
      )

      marker.on("click", () => {
        setSelectedHubOverride(null)
        setSelectedClusterKey(c.key)
      })
      marker.addTo(layer)
    }
  }, [clusters, activeCluster?.key, viewMode, colorBy, commuteOrigin, mapReady])

  // 绘制常驻地 Pin 与 3/5/10km 通勤参考圈
  useEffect(() => {
    const L = leafletRef.current
    const layer = originLayerRef.current
    if (!L || !layer || !mapReady) return

    layer.clearLayers()
    if (!commuteOrigin) return

    if (showCommuteRings) {
      const rings: { km: number; color: string; dash: string }[] = [
        { km: 3, color: "#10b981", dash: "4 4" },
        { km: 5, color: "#3b82f6", dash: "6 5" },
        { km: 10, color: "#6366f1", dash: "8 6" },
      ]
      for (const r of rings) {
        L.circle([commuteOrigin.lat, commuteOrigin.lng], {
          radius: r.km * 1000,
          color: r.color,
          weight: 1.4,
          opacity: 0.65,
          fillColor: r.color,
          fillOpacity: r.km === 3 ? 0.06 : 0.025,
          dashArray: r.dash,
          interactive: false,
        }).addTo(layer)

        // 在正北方向标注圈距离
        const northLat = commuteOrigin.lat + r.km / 111.0
        L.marker([northLat, commuteOrigin.lng], {
          interactive: false,
          icon: L.divIcon({
            className: "boss-map-ring-label",
            iconSize: [0, 0],
            iconAnchor: [16, 8],
            html: `<span style="background:rgba(255,255,255,0.88);color:${r.color};border:1px solid ${r.color};border-radius:9999px;padding:0 5px;font-size:10px;font-weight:700;white-space:nowrap;">${r.km}km</span>`,
          }),
        }).addTo(layer)
      }
    }

    const pinIcon = L.divIcon({
      className: "boss-map-origin-pin",
      iconSize: [28, 28],
      iconAnchor: [14, 14],
      html: `
        <div style="
          width:26px;height:26px;border-radius:9999px;background:#ef4444;color:#fff;
          border:2.5px solid #fff;display:flex;align-items:center;justify-content:center;
          font-size:12px;font-weight:800;box-shadow:0 0 0 5px rgba(239,68,68,0.25), 0 3px 8px rgba(0,0,0,0.3);
        ">家</div>
      `,
    })
    L.marker([commuteOrigin.lat, commuteOrigin.lng], { icon: pinIcon, zIndexOffset: 900 })
      .bindTooltip(`常驻参考点：<span class="privacy-mask" style="display:inline-block;">${escapeHtml(commuteOrigin.label)}</span>`, { direction: "top", offset: [0, -14] })
      .addTo(layer)
  }, [commuteOrigin, showCommuteRings, mapReady])

  const handleFitAll = () => {
    const map = mapRef.current
    const L = leafletRef.current
    if (!map || !L) return
    const located = filteredPoints.filter((p) => p.longitude != null && p.latitude != null)
    if (located.length === 0) return
    const bounds = L.latLngBounds(located.map((p) => [p.latitude as number, p.longitude as number]))
    if (bounds.isValid()) {
      map.fitBounds(bounds, { padding: [46, 46], maxZoom: 15, animate: true })
    }
  }

  const handleFocusHub = (hub: MapCluster) => {
    setSelectedHubOverride(hub)
    setSelectedClusterKey(hub.key)
    const map = mapRef.current
    if (map) {
      map.flyTo([hub.lat, hub.lng], hub.exactCount > 0 ? Math.max(map.getZoom(), 15) : Math.max(map.getZoom(), 13), {
        duration: 0.55,
      })
    }
  }

  const handleBackfillAmap = async () => {
    const grouped = geoMap?.backfillJobIdsByPlatform ?? {}
    const jobIds = geoMap?.backfillJobIds ?? []
    if (platform === "all" ? !Object.values(grouped).some((ids) => ids.length > 0) : jobIds.length === 0) return

    try {
      setBackfilling(true)
      setBackfillNotice(null)
      const bodyPayload = platform === "all" ? { platformJobIds: grouped } : { jobIds }
      const resp = await fetch(`${API_BASE}/api/scoring/${platform}/geo/backfill`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(bodyPayload),
      })
      const result = await resp.json().catch(() => ({}))
      setBackfillNotice({
        success: Boolean(result.success),
        text: result.message || (result.success ? "坐标补全完成" : "坐标补全失败"),
      })
      if (result.success || (result.resolvedFromCache ?? 0) > 0 || (result.resolvedFromAmap ?? 0) > 0) {
        onGeoBackfilled?.()
      }
    } catch {
      setBackfillNotice({ success: false, text: "无法连接后端服务，请稍后重试" })
    } finally {
      setBackfilling(false)
    }
  }

  const handleResolveOrigin = async () => {
    const q = originInput.trim()
    if (!q || originPending || pickingOnMap) return
    try {
      setOriginPending("resolve")
      setOriginTip(null)
      const result = await saveCommuteOriginByAddress(q, mapCityHint)
      if (result.success && result.saved) {
        setShowCommuteRings(true)
        setOriginTip(result.message || "常驻参考点定位成功，已同步至求职意向与全部国内平台")
        mapRef.current?.flyTo([result.saved.lat, result.saved.lng], 13, { duration: 0.5 })
      } else {
        setOriginTip(result.message || "未解析到坐标，可直接点击「图上选点」")
      }
    } catch {
      setOriginTip("请求后端定位接口失败")
    } finally {
      setOriginPending(null)
    }
  }

  const totalCount = geoMap?.totalJobCount ?? 0
  const exactCount = geoMap?.exactCount ?? 0
  const estimatedCount = geoMap?.estimatedCount ?? 0
  const backfillCount = platform === "all"
    ? Object.values(geoMap?.backfillJobIdsByPlatform ?? {}).reduce((total, ids) => total + ids.length, 0)
    : geoMap?.backfillJobIds?.length ?? 0
  const amapConfigured = Boolean(geoMap?.amapKeyConfigured)

  return (
    <Card className="overflow-hidden">
      <CardHeader className="pb-3 space-y-2.5">
        {/* 标题与坐标状态行 */}
        <div className="flex flex-wrap items-center justify-between gap-2.5">
          <div className="flex flex-wrap items-center gap-2">
            <CardTitle className="text-base flex items-center gap-1.5">
              <Compass className="h-4 w-4 text-emerald-500" />
              <span>岗位商圈地理分布图</span>
              <InfoTip
                maxWidth={340}
                content="与顶部筛选 100% 同步；缩放自动聚合写字楼/商圈，点击任意气泡在右侧直查岗位与 JD 抽屉。优先使用 Boss 原生坐标或高德缓存坐标，其余使用 0-Key 行政区中心点保底展示。"
              />
            </CardTitle>
            <Tooltip content="优先使用 Boss 采集原生坐标或高德解析缓存坐标；其余历史岗位自动使用 0-Key 行政区中心点保底展示">
              <span
                className={`inline-flex items-center gap-1 rounded-full px-2.5 py-0.5 text-[11px] font-medium ${
                  exactCount > 0 && estimatedCount === 0
                    ? "bg-emerald-500/12 text-emerald-700 dark:text-emerald-300"
                    : "bg-amber-500/12 text-amber-800 dark:text-amber-300"
                }`}
              >
                {exactCount > 0 && estimatedCount === 0
                  ? `✓ 精准楼宇定位 ${exactCount}/${totalCount} 岗`
                  : `精准定位 ${exactCount}/${totalCount} 岗 · ${estimatedCount} 岗区级估算`}
              </span>
            </Tooltip>
          </div>

          {/* 精准定位引导 / 一键高德补全 */}
          <div className="flex flex-wrap items-center gap-1.5">
            {backfillCount > 0 && amapConfigured && (
              <Button
                type="button"
                size="sm"
                onClick={handleBackfillAmap}
                disabled={backfilling}
                className="h-7 px-2.5 text-xs bg-primary hover:bg-primary/90 text-primary-foreground"
              >
                <Sparkles className={`mr-1 h-3.5 w-3.5 ${backfilling ? "animate-spin" : ""}`} />
                {backfilling ? "解析写字楼坐标中..." : `一键高德补全 (${backfillCount}岗)`}
              </Button>
            )}
            {backfillCount > 0 && !amapConfigured && (
              <Tooltip content="填写免费高德 Web 服务 Key 可将全部历史写字楼地址永久缓存为精准坐标；或直接执行一次「增量快扫」自动采集 Boss 原生坐标">
                <Link
                  href="/env-config?tab=services"
                  className="inline-flex h-7 items-center gap-1 rounded-md border border-amber-500/35 bg-amber-500/10 px-2.5 text-[11px] font-medium text-amber-800 dark:text-amber-300 hover:bg-amber-500/20 transition-colors"
                >
                  <Settings className="h-3 w-3" />
                  解锁楼宇精准定位 →
                </Link>
              </Tooltip>
            )}
            <Button
              id={`commute-origin-${platform}`}
              type="button"
              size="sm"
              variant={showOriginPanel || commuteOrigin ? "secondary" : "outline"}
              onClick={() => setShowOriginPanel((v) => !v)}
              aria-expanded={showOriginPanel}
              className="h-7 px-2.5 text-xs"
            >
              <Navigation className="mr-1 h-3.5 w-3.5 text-rose-500" />
              {commuteOrigin ? "通勤圈已设" : "设常驻地/通勤圈"}
            </Button>
          </div>
        </div>

        {/* 紧凑控制条：模式切换 + 着色 + 仅看S/A + 复位视野 */}
        <div className="flex flex-wrap items-center justify-end gap-2 text-xs">
          <div className="flex flex-wrap items-center gap-1.5">
            <div className="inline-flex items-center rounded-lg bg-slate-100/90 dark:bg-white/10 p-0.5 text-[11px]">
              <button
                type="button"
                onClick={() => setViewMode("cluster")}
                className={`inline-flex items-center gap-1 rounded-md px-2 py-1 font-medium transition-all ${
                  viewMode === "cluster"
                    ? "bg-white dark:bg-slate-800 text-foreground shadow-sm"
                    : "text-muted-foreground hover:text-foreground"
                }`}
              >
                <Layers className="h-3 w-3" /> 点位聚合
              </button>
              <button
                type="button"
                onClick={() => setViewMode("heat")}
                className={`inline-flex items-center gap-1 rounded-md px-2 py-1 font-medium transition-all ${
                  viewMode === "heat"
                    ? "bg-white dark:bg-slate-800 text-foreground shadow-sm"
                    : "text-muted-foreground hover:text-foreground"
                }`}
              >
                <Flame className="h-3 w-3" /> 热力密度
              </button>
            </div>

            {viewMode === "cluster" && (
              <div className="inline-flex items-center rounded-lg bg-slate-100/90 dark:bg-white/10 p-0.5 text-[11px]">
                <button
                  type="button"
                  onClick={() => setColorBy("grade")}
                  className={`rounded-md px-2 py-1 font-medium transition-all ${
                    colorBy === "grade"
                      ? "bg-white dark:bg-slate-800 text-foreground shadow-sm"
                      : "text-muted-foreground hover:text-foreground"
                  }`}
                >
                  按评分着色
                </button>
                <button
                  type="button"
                  onClick={() => setColorBy("salary")}
                  className={`rounded-md px-2 py-1 font-medium transition-all ${
                    colorBy === "salary"
                      ? "bg-white dark:bg-slate-800 text-foreground shadow-sm"
                      : "text-muted-foreground hover:text-foreground"
                  }`}
                >
                  按薪资着色
                </button>
              </div>
            )}

            <button
              type="button"
              onClick={() => setOnlySA((v) => !v)}
              className={`inline-flex h-7 items-center gap-1 rounded-md border px-2.5 text-[11px] font-medium transition-colors ${
                onlySA
                  ? "border-emerald-500/50 bg-emerald-500/12 text-emerald-700 dark:text-emerald-300"
                  : "border-slate-200 dark:border-white/15 bg-white dark:bg-blacksection text-muted-foreground hover:text-foreground"
              }`}
            >
              {onlySA ? "✓ " : ""}仅看 S/A 优质岗
            </button>

            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={handleFitAll}
              title="自动缩放以查看当前全部岗位"
              className="h-7 px-2 text-[11px]"
            >
              <Crosshair className="mr-1 h-3 w-3" /> 复位视野
            </Button>
          </div>
        </div>

        {/* 可展开：常驻地与通勤圈设置条（同时支持地址检索与 0-Key 图上直接选点） */}
        {showOriginPanel && (
          <div className="rounded-xl border border-slate-200/90 dark:border-white/15 bg-slate-50/80 dark:bg-white/5 px-3 py-2.5 space-y-2 text-xs">
            <div className="flex flex-wrap items-center gap-2">
              <span className="font-medium text-foreground shrink-0">常驻参考点：</span>
              <Input
                value={originInput}
                onChange={(e) => setOriginInput(e.target.value)}
                onKeyDown={(e) => {
                  if (isImeSafeEnter(e)) handleResolveOrigin()
                }}
                placeholder={amapConfigured ? "输入小区/地铁站/商圈（如 青秀万达、南宁东站）" : "输入行政区（如 青秀区），或点击右侧「图上选点」"}
                className="h-7 flex-1 min-w-[200px] text-xs bg-white dark:bg-blacksection privacy-mask"
              />
              <Button
                type="button"
                size="sm"
                variant="outline"
                disabled={originPending !== null || pickingOnMap || !originInput.trim()}
                onClick={handleResolveOrigin}
                className="h-7 px-2.5 text-xs"
              >
                {originPending === "resolve" ? "定位中..." : "地址定位"}
              </Button>
              <Button
                type="button"
                size="sm"
                variant={pickingOnMap ? "default" : "outline"}
                disabled={originPending !== null || loading}
                onClick={() => {
                  setPickingOnMap((v) => !v)
                  setOriginTip(pickingOnMap ? null : "请在下方地图上直接点击你的居住地或地铁站位置（0-Key 可用）")
                }}
                className={`h-7 px-2.5 text-xs ${pickingOnMap ? "bg-rose-600 hover:bg-rose-700 text-white" : ""}`}
              >
                <Target className="mr-1 h-3.5 w-3.5" />
                {originPending === "pick" ? "保存中..." : pickingOnMap ? "点击地图落点中..." : "图上选点"}
              </Button>
              {commuteOrigin && (
                <>
                  <label className="inline-flex items-center gap-1 cursor-pointer select-none text-[11px] text-muted-foreground">
                    <input
                      type="checkbox"
                      checked={showCommuteRings}
                      onChange={(e) => setShowCommuteRings(e.target.checked)}
                      className="h-3.5 w-3.5 accent-blue-600"
                    />
                    显示 3/5/10km 圈
                  </label>
                  <button
                    type="button"
                    disabled={originPending !== null || pickingOnMap}
                    onClick={async () => {
                      setOriginPending("clear")
                      try {
                        const res = await clearCommuteOrigin(commuteOrigin.city ?? mapCityHint)
                        if (res.success) {
                          setOriginInput("")
                          setOriginTip("已清除手动常驻点，岗位列表将自动回退意向区或城市中心估算")
                        } else {
                          setOriginTip(res.message || "清除常驻点失败，请重试。")
                        }
                      } finally {
                        setOriginPending(null)
                      }
                    }}
                    className="inline-flex items-center gap-0.5 text-[11px] text-muted-foreground hover:text-rose-600 disabled:opacity-50"
                  >
                    <X className="h-3 w-3" /> {originPending === "clear" ? "清除中..." : "清除"}
                  </button>
                </>
              )}
            </div>
            {originTip && <div className="text-[11px] text-blue-700 dark:text-blue-300">{originTip}</div>}
          </div>
        )}

        {backfillNotice && (
          <div
            className={`flex items-center justify-between gap-2 rounded-lg border px-3 py-1.5 text-xs ${
              backfillNotice.success
                ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-800 dark:text-emerald-300"
                : "border-amber-500/30 bg-amber-500/10 text-amber-800 dark:text-amber-300"
            }`}
          >
            <span>{backfillNotice.text}</span>
            <button type="button" onClick={() => setBackfillNotice(null)} className="opacity-70 hover:opacity-100">
              ×
            </button>
          </div>
        )}
      </CardHeader>

      <CardContent className="pt-0">
        <div className="grid grid-cols-1 lg:grid-cols-12 gap-3.5">
          {/* 左侧 2/3：独立 stacking context 隔离 Leaflet 内部 z-index，绝不遮挡抽屉与下拉菜单 */}
          <div className="lg:col-span-8 min-w-0 relative z-0 isolate rounded-xl border border-slate-200/90 dark:border-white/15 overflow-hidden bg-slate-100 dark:bg-slate-900">
            <div
              ref={mapContainerRef}
              className="h-[440px] w-full dark:[&_.leaflet-tile-pane]:brightness-[0.82] dark:[&_.leaflet-tile-pane]:contrast-[1.08] dark:[&_.leaflet-tile-pane]:invert dark:[&_.leaflet-tile-pane]:hue-rotate-180"
            />

            {/* 图例浮层 */}
            <div className="pointer-events-none absolute left-3 bottom-3 z-[500] flex flex-wrap items-center gap-2 rounded-lg border border-slate-200/80 dark:border-white/15 bg-white/90 dark:bg-neutral-900/90 backdrop-blur px-2.5 py-1.5 text-[10.5px] text-slate-700 dark:text-slate-200 shadow-sm">
              {viewMode === "cluster" ? (
                colorBy === "grade" ? (
                  <>
                    <span className="inline-flex items-center gap-1"><span className="h-2 w-2 rounded-full bg-emerald-500" /> S级</span>
                    <span className="inline-flex items-center gap-1"><span className="h-2 w-2 rounded-full bg-blue-500" /> A级</span>
                    <span className="inline-flex items-center gap-1"><span className="h-2 w-2 rounded-full bg-cyan-500" /> B级</span>
                    <span className="inline-flex items-center gap-1"><span className="h-2 w-2 rounded-full bg-amber-500" /> C级</span>
                    <span className="inline-flex items-center gap-1 text-muted-foreground">· 虚线框=区级估算</span>
                  </>
                ) : (
                  <>
                    <span className="inline-flex items-center gap-1"><span className="h-2 w-2 rounded-full bg-violet-600" /> 20K+</span>
                    <span className="inline-flex items-center gap-1"><span className="h-2 w-2 rounded-full bg-emerald-500" /> 14-20K</span>
                    <span className="inline-flex items-center gap-1"><span className="h-2 w-2 rounded-full bg-blue-500" /> 9-14K</span>
                    <span className="inline-flex items-center gap-1"><span className="h-2 w-2 rounded-full bg-sky-500" /> &lt;9K</span>
                  </>
                )
              ) : (
                <span>颜色越深红代表该区域在招岗位越密集 · 点击标签查看岗位</span>
              )}
            </div>

            {loading && !geoMap && (
              <div className="absolute inset-0 z-[600] flex items-center justify-center bg-white/70 dark:bg-black/50 backdrop-blur-[1px] text-xs text-muted-foreground">
                <RefreshCw className="mr-1.5 h-3.5 w-3.5 animate-spin" /> 正在加载商圈地图数据...
              </div>
            )}

            {pickingOnMap && (
              <div className="pointer-events-none absolute top-3 left-1/2 -translate-x-1/2 z-[600] rounded-full bg-rose-600 px-3 py-1 text-xs font-medium text-white shadow-lg">
                请直接点击地图上的任意位置设定常驻参考点
              </div>
            )}
          </div>

          {/* 右侧 1/3：商圈/写字楼榜 <-> 选中地点岗位清单（点击直达右侧 JD 抽屉） */}
          <div className="lg:col-span-4 min-w-0 flex flex-col h-[440px] rounded-xl border border-slate-200/90 dark:border-white/15 bg-slate-50/50 dark:bg-white/[0.03] overflow-hidden">
            {activeCluster ? (
              <>
                <div className="shrink-0 border-b border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-blacksection/60 px-3 py-2.5 space-y-1.5">
                  <div className="flex items-center justify-between gap-2">
                    <button
                      type="button"
                      onClick={() => {
                        setSelectedClusterKey(null)
                        setSelectedHubOverride(null)
                      }}
                      className="inline-flex items-center gap-1 text-[11px] text-blue-600 dark:text-blue-400 hover:underline font-medium"
                    >
                      <ArrowLeft className="h-3 w-3" /> 返回写字楼/商圈榜
                    </button>
                    {onNavigateToJobs && (
                      <button
                        type="button"
                        onClick={() =>
                          onNavigateToJobs({
                            location: activeCluster.district !== "未知区域" ? activeCluster.district : undefined,
                            grades: onlySA ? ["S", "A"] : [],
                          })
                        }
                        className="inline-flex items-center gap-0.5 text-[11px] text-muted-foreground hover:text-foreground"
                      >
                        列表筛选 <ArrowRight className="h-3 w-3" />
                      </button>
                    )}
                  </div>
                  <div className="flex items-center justify-between gap-2">
                    <div className="min-w-0">
                      <div className="flex items-center gap-1.5">
                        <span className="font-semibold text-sm text-foreground truncate" title={activeCluster.label}>
                          {activeCluster.label}
                        </span>
                        <span
                          className={`shrink-0 rounded px-1.5 py-0.5 text-[10px] font-medium ${
                            activeCluster.exactCount > 0
                              ? "bg-emerald-500/12 text-emerald-700 dark:text-emerald-300"
                              : "bg-amber-500/15 text-amber-800 dark:text-amber-300"
                          }`}
                        >
                          {activeCluster.exactCount > 0 ? "精准定位" : "区级估算"}
                        </span>
                      </div>
                      <div className="text-[11px] text-muted-foreground mt-0.5">
                        {activeCluster.points.length} 岗 · 均薪 {activeCluster.avgSalaryK != null ? `${activeCluster.avgSalaryK}K` : "面议"} · S/A {activeCluster.saCount} 岗
                        {commuteOrigin && (
                          <span className="text-blue-600 dark:text-blue-400">
                            {" "}· 距你 <span className="privacy-mask">{haversineKm(commuteOrigin.lat, commuteOrigin.lng, activeCluster.lat, activeCluster.lng).toFixed(1)}km</span>
                          </span>
                        )}
                      </div>
                    </div>
                  </div>
                </div>

                <div className="flex-1 overflow-y-auto p-2 space-y-1.5">
                  {activeCluster.points.map((job) => {
                    const gradeBadge = GRADE_COLORS[job.grade || ""]?.badge || "bg-slate-400 text-white"
                    const jobPlatform = job.platform ? normalizePlatformId(job.platform) : (platform === "all" ? "boss" : platform)
                    const pfDesc = getPlatformDescriptor(jobPlatform)
                    const crossCount = job.sourcePlatforms && job.sourcePlatforms.length > 1 ? job.sourcePlatforms.length : 0
                    return (
                      <button
                        key={`${jobPlatform}-${job.id}`}
                        type="button"
                        onClick={() => onOpenJobDetail?.(job.id, jobPlatform)}
                        className="group w-full text-left rounded-lg border border-slate-200/80 dark:border-white/10 bg-white dark:bg-blacksection px-2.5 py-2 transition-all hover:border-blue-500/50 hover:shadow-sm"
                      >
                        <div className="flex items-start justify-between gap-2">
                          <div className="flex items-center gap-1.5 min-w-0">
                            <span className={`inline-flex h-4 w-4 shrink-0 items-center justify-center rounded text-[10px] font-bold ${gradeBadge}`}>
                              {job.grade || "-"}
                            </span>
                            {platform === "all" && (
                              <span className={`shrink-0 rounded border px-1 py-0.2 text-[9.5px] font-medium ${pfDesc.badgeClassName}`}>
                                {job.platformLabel || pfDesc.shortLabel}
                                {crossCount > 1 ? ` +${crossCount - 1}` : ""}
                              </span>
                            )}
                            <span className="text-xs font-semibold text-foreground truncate group-hover:text-blue-600 dark:group-hover:text-blue-400">
                              {job.jobName || "未命名岗位"}
                            </span>
                          </div>
                          <span className="text-xs font-bold tabular-nums text-emerald-600 dark:text-emerald-400 shrink-0">
                            {job.salary || "面议"}
                          </span>
                        </div>
                        <div className="mt-1 flex items-center justify-between gap-2 text-[11px] text-muted-foreground">
                          <span className="truncate">{job.companyName || "-"}</span>
                          <span className="shrink-0 flex items-center gap-1">
                            {job.totalScore != null && <span className="tabular-nums font-medium text-foreground">{job.totalScore.toFixed(1)}分</span>}
                            {job.activeHr && (
                              <span className="rounded bg-emerald-500/12 px-1 py-0.2 text-[10px] text-emerald-700 dark:text-emerald-300">
                                {job.hrActiveStatus || "活跃"}
                              </span>
                            )}
                          </span>
                        </div>
                        {(job.buildingName || job.companyAddress) && (
                          <div className="mt-1 flex items-center gap-1 text-[10.5px] text-muted-foreground truncate">
                            <MapPin className="h-3 w-3 shrink-0 opacity-60" />
                            <span className="truncate">{job.companyAddress || job.buildingName}</span>
                          </div>
                        )}
                      </button>
                    )
                  })}
                </div>
              </>
            ) : (
              <>
                <div className="shrink-0 border-b border-slate-200/80 dark:border-white/10 bg-white/80 dark:bg-blacksection/60 px-3 py-2.5 flex items-center justify-between gap-2">
                  <div>
                    <div className="text-xs font-semibold text-foreground flex items-center gap-1.5">
                      <Building2 className="h-3.5 w-3.5 text-indigo-500" />
                      热门写字楼 / 商圈聚落 TOP
                    </div>
                    <div className="text-[11px] text-muted-foreground mt-0.5">
                      点击任意地点地图自动聚焦并列出岗位
                    </div>
                  </div>
                  <span className="rounded-full bg-slate-100 dark:bg-white/10 px-2 py-0.5 text-[10.5px] tabular-nums text-muted-foreground">
                    {hubRankings.length} 处
                  </span>
                </div>

                <div className="flex-1 overflow-y-auto p-2 space-y-1.5">
                  {hubRankings.length === 0 ? (
                    <div className="h-full flex flex-col items-center justify-center text-center text-xs text-muted-foreground px-4">
                      <MapPin className="h-6 w-6 mb-1.5 opacity-40" />
                      当前筛选条件下暂无可定位岗位
                    </div>
                  ) : (
                    hubRankings.slice(0, 30).map((hub, idx) => {
                      const distKm =
                        commuteOrigin != null
                          ? haversineKm(commuteOrigin.lat, commuteOrigin.lng, hub.lat, hub.lng)
                          : null
                      return (
                        <button
                          key={hub.key}
                          type="button"
                          onClick={() => handleFocusHub(hub)}
                          className="group w-full text-left rounded-lg border border-slate-200/80 dark:border-white/10 bg-white dark:bg-blacksection px-2.5 py-2 transition-all hover:border-indigo-500/50 hover:bg-indigo-500/[0.03]"
                        >
                          <div className="flex items-center justify-between gap-2 text-xs">
                            <div className="flex items-center gap-1.5 min-w-0">
                              <span className="inline-flex h-4 w-4 shrink-0 items-center justify-center rounded bg-indigo-500/12 text-indigo-700 dark:text-indigo-300 text-[10px] font-bold">
                                {idx + 1}
                              </span>
                              {hub.preferred && (
                                <Star className="h-3 w-3 shrink-0 fill-emerald-500 text-emerald-500" />
                              )}
                              <span className="font-semibold text-foreground truncate group-hover:text-indigo-600 dark:group-hover:text-indigo-400" title={hub.label}>
                                {hub.label}
                              </span>
                            </div>
                            <span className="font-bold text-indigo-600 dark:text-indigo-400 tabular-nums shrink-0">
                              {hub.points.length} 岗
                            </span>
                          </div>
                          <div className="mt-1 flex items-center justify-between gap-2 text-[11px] text-muted-foreground">
                            <span className="truncate">
                              {hub.district}
                              {hub.exactCount === 0 ? " · 区估" : ""}
                              {distKm != null && (
                                <> · 距<span className="privacy-mask">{distKm.toFixed(1)}km</span></>
                              )}
                            </span>
                            <span className="shrink-0 tabular-nums flex items-center gap-1.5">
                              <span>{hub.avgSalaryK != null ? `均${hub.avgSalaryK}K` : "面议"}</span>
                              {hub.saCount > 0 && (
                                <span className="rounded bg-emerald-500/12 px-1 text-[10px] font-medium text-emerald-700 dark:text-emerald-300">
                                  S/A {hub.saCount}
                                </span>
                              )}
                            </span>
                          </div>
                        </button>
                      )
                    })
                  )}
                </div>
              </>
            )}
          </div>
        </div>
      </CardContent>
    </Card>
  )
})

export default BossJobMapCard
