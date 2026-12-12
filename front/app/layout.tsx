"use client";

import "./globals.css";
import Sidebar from "./components/Sidebar";
import ContentArea from "./components/ContentArea";
import DesktopThemeSync from "./components/DesktopThemeSync";
import DesktopCloseGuard from "./components/DesktopCloseGuard";
import AutoReloadOnBuildChange from "./components/AutoReloadOnBuildChange";
import RestoreLastRoute from "./components/RestoreLastRoute";
import { DisclaimerProvider } from "./components/DisclaimerGate";
import { WhaleEasterEggLayer } from "./components/WhaleThemeArt";
import { PrivacyProvider } from "./components/PrivacyProvider";
import FeedbackReasonToast from "./components/FeedbackReasonToast";
import { ThemeProvider } from "next-themes";
import { MotionConfig } from "framer-motion";
import { useLocalStorageValue } from "@/lib/useLocalStorageValue";

const SIDEBAR_COLLAPSED_KEY = "zeqi_sidebar_collapsed_v1";

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  const [savedSidebarCollapsed, setSavedSidebarCollapsed] = useLocalStorageValue(SIDEBAR_COLLAPSED_KEY);
  const sidebarCollapsed = savedSidebarCollapsed === "1";

  const toggleSidebar = () => {
    setSavedSidebarCollapsed((current) => current === "1" ? "0" : "1");
  };

  return (
    <html lang="zh-CN" suppressHydrationWarning className="[scrollbar-gutter:stable]">
      <head>
        <title>择栖 ZeQi · AI 求职决策工作台</title>
        <meta name="description" content="择栖 (ZeQi) — 良禽择善木而栖：跨平台岗位监控、10 维量化评分、市场情报大盘、AI 深度背调与零编造简历精修" />
        <meta name="color-scheme" content="light dark" />
        <meta name="theme-color" content="#EBF0EC" />
        <link rel="manifest" href="/manifest.webmanifest" />
        <link rel="icon" href="/favicon.ico?v=3" sizes="16x16 20x20 24x24 32x32 40x40 48x48 64x64 96x96 128x128 256x256" />
        <link rel="icon" type="image/png" sizes="16x16" href="/icons/icon-16.png?v=3" />
        <link rel="icon" type="image/png" sizes="32x32" href="/icons/icon-32.png?v=3" />
        <link rel="icon" type="image/png" sizes="48x48" href="/icons/icon-48.png?v=3" />
        <link rel="icon" type="image/png" sizes="64x64" href="/icons/icon-64.png?v=3" />
        <link rel="icon" type="image/png" sizes="128x128" href="/icons/icon-128.png?v=3" />
        <link rel="icon" type="image/png" sizes="192x192" href="/icons/icon-192.png?v=3" />
        <link rel="icon" type="image/png" sizes="256x256" href="/icons/icon-256.png?v=3" />
        <link rel="icon" type="image/png" sizes="512x512" href="/icons/icon-512.png?v=3" />
        <link rel="apple-touch-icon" sizes="192x192" href="/icons/icon-192.png?v=3" />
      </head>
      <body suppressHydrationWarning className="bg-background text-foreground">
        <ThemeProvider
          attribute="class"
          themes={["celadon", "whale", "light", "dark"]}
          defaultTheme="celadon"
          storageKey="zeqi-theme-v1"
          enableSystem={false}
        >
          <DesktopThemeSync />
          <DesktopCloseGuard />
          <WhaleEasterEggLayer />
          <MotionConfig reducedMotion="user">
            <DisclaimerProvider>
              <PrivacyProvider>
                <div className="flex min-h-screen">
                  <Sidebar collapsed={sidebarCollapsed} onToggleCollapse={toggleSidebar} />
                  <ContentArea sidebarCollapsed={sidebarCollapsed}>
                    {children}
                  </ContentArea>
                </div>
                <AutoReloadOnBuildChange />
                <RestoreLastRoute />
                <FeedbackReasonToast />
              </PrivacyProvider>
            </DisclaimerProvider>
          </MotionConfig>
        </ThemeProvider>
      </body>
    </html>
  );
}
