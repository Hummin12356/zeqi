"use client";

import { useEffect, useRef } from "react";

/**
 * 前端产物热更新：定时比对服务端的 /build-id.txt。
 * 一旦检测到重建（打包脚本会重写该文件），自动刷新当前页面，
 * 无需用户退出应用或手动刷新。
 */
export default function AutoReloadOnBuildChange() {
  const baseline = useRef<string | null>(null);

  useEffect(() => {
    let timer: number | undefined;
    let stopped = false;

    const check = async () => {
      if (stopped) return;
      try {
        const res = await fetch(`/build-id.txt?ts=${Date.now()}`, { cache: "no-store" });
        if (!res.ok) return;
        const id = (await res.text()).trim().slice(0, 80);
        if (!id) return;
        if (baseline.current === null) {
          baseline.current = id;
          return;
        }
        if (id !== baseline.current) {
          baseline.current = id;
          window.location.reload();
        }
      } catch {
        /* 后端重启瞬间会失败，忽略，下一轮再试 */
      }
    };

    void check();
    timer = window.setInterval(check, 8000);
    return () => {
      stopped = true;
      if (timer) window.clearInterval(timer);
    };
  }, []);

  return null;
}
