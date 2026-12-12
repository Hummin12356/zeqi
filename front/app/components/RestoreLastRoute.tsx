"use client"

import { useEffect } from "react"
import { usePathname, useRouter } from "next/navigation"

/**
 * 重启/更新后自动回到上次停留的页面。
 * 只在本次页面加载的第一个路由判定时生效一次：
 * 若落在首页且上次停在别的页面，就跳回去，省得每次更新完还要自己找。
 */
const KEY = "zq:last-route"
let restoredOnce = false

export default function RestoreLastRoute() {
  const pathname = usePathname()
  const router = useRouter()

  useEffect(() => {
    if (!pathname) return;
    if (!restoredOnce) {
      restoredOnce = true;
      if (pathname === "/") {
        let saved = "";
        try {
          saved = localStorage.getItem(KEY) || "";
        } catch {}
        if (saved && saved !== "/" && saved.startsWith("/")) {
          router.replace(saved);
          return;
        }
      }
    }
    try {
      if (pathname !== "/") localStorage.setItem(KEY, pathname);
    } catch {}
  }, [pathname, router]);

  return null;
}