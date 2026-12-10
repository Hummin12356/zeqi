#!/usr/bin/env bash
#
# 择栖 ZeQi macOS 打包脚本（对应 scripts/package-desktop.ps1 的 macOS 版）
#
# 产出：
#   build/macos-dist/ZeQi.app
#   build/macos-dist/ZeQi-v<版本>-mac-<arch>.dmg
#
# 用法：
#   ./scripts/package-desktop-macos.sh
#   ZEQI_JDK_HOME=/path/to/jdk-21 ./scripts/package-desktop-macos.sh
#
# 说明：
#   - 后端 JAR、纯净模板库、Patchright 驱动优先取本地构建产物（build/libs、build/patchright-driver）；
#     本地没有时自动下载同版本官方更新包（只含跳平台资源，不含 Windows 专用二进制）。
#   - 不内置浏览器：默认使用宿主机 Google Chrome / Edge（与轻量版便携包策略一致）。
#   - 自更新在 macOS 上关闭（官方更新资产是 Windows 便携结构）。
#   - 使用 ad-hoc 签名、不做公证：本机可直接运行，分发给他人需自行公证。
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

APP_NAME="ZeQi"
DIST_DIR="$REPO_ROOT/build/macos-dist"
WORK_DIR="$REPO_ROOT/build/macos-work"
APP_BUNDLE="$DIST_DIR/$APP_NAME.app"

ARCH="$(uname -m)"
case "$ARCH" in
  arm64)  NODE_ARCH="arm64"; DMG_ARCH="arm64" ;;
  x86_64) NODE_ARCH="x64";   DMG_ARCH="x64"   ;;
  *) echo "不支持的架构: $ARCH"; exit 1 ;;
esac

VERSION="${1:-$(grep -oE '^[[:space:]]*version[[:space:]]*=[[:space:]]*"[^"]+"' build.gradle.kts | head -1 | sed -E 's/.*"([^"]+)".*/\1/')}"
[ -n "$VERSION" ] || { echo "无法从 build.gradle.kts 解析版本号"; exit 1; }

echo "== 择栖 ZeQi macOS 打包 v$VERSION ($ARCH) =="
mkdir -p "$DIST_DIR" "$WORK_DIR"

# ---------------------------------------------------------------- 1. JDK 21
jdk_major_version() {
  local home="$1"
  [ -f "$home/release" ] || return 1
  grep -E '^JAVA_VERSION=' "$home/release" | sed -E 's/^JAVA_VERSION="([0-9]+).*/\1/'
}

find_jdk() {
  local cand major
  for cand in "${ZEQI_JDK_HOME:-}" "${JAVA_HOME:-}" \
    "$REPO_ROOT"/../.tools/jdk21/* \
    "$HOME"/.gradle/jdks/* \
    /Library/Java/JavaVirtualMachines/*/Contents/Home \
    /opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home \
    /usr/local/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home; do
    [ -x "$cand/bin/jlink" ] || continue
    major="$(jdk_major_version "$cand" || true)"
    if [ "$major" = "21" ]; then echo "$cand"; return; fi
  done
  if [ -x /usr/libexec/java_home ]; then
    cand="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
    [ -n "$cand" ] && [ -x "$cand/bin/jlink" ] && { echo "$cand"; return; }
  fi
}
JDK_HOME="$(find_jdk || true)"
[ -n "$JDK_HOME" ] || { echo "未找到包含 jlink 的 JDK 21（已检查环境变量、../.tools/jdk21、~/.gradle/jdks、系统虚拟机目录与 Homebrew）"; exit 1; }
echo "-- JDK: $JDK_HOME"

# -------------------------------------------------------- 2. 后端资源（JAR 等）
JAR=""
for cand in "$REPO_ROOT"/build/libs/zeqi-"$VERSION".jar "$REPO_ROOT"/build/libs/*.jar; do
  case "$cand" in *-plain.jar) continue ;; esac
  [ -f "$cand" ] && { JAR="$cand"; break; }
done

TEMPLATE_DB="$REPO_ROOT/app/template/zeqi.db"
DRIVER_PKG="$REPO_ROOT/build/patchright-driver/package"
[ -f "$DRIVER_PKG/cli.js" ] || DRIVER_PKG=""

if [ -z "$JAR" ] || [ ! -f "$TEMPLATE_DB" ] || [ -z "$DRIVER_PKG" ]; then
  ZIP="$WORK_DIR/zeqi-update-v$VERSION.zip"
  # 先取同版本 update-manifest.json，解析 components.bundle 的 asset/size/sha256 作为校验基准
  MANIFEST="$WORK_DIR/update-manifest.json"
  MANIFEST_URL="https://github.com/banbanzhige/zeqi/releases/download/v$VERSION/update-manifest.json"
  EXPECTED_ASSET=""; EXPECTED_SIZE=""; EXPECTED_SHA=""
  if curl -fsSL --max-time 20 -o "$MANIFEST" "$MANIFEST_URL"; then
    bundle_block="$(sed -nE '/"bundle"[[:space:]]*:[[:space:]]*\{/,/\}/p' "$MANIFEST")"
    EXPECTED_ASSET="$(printf '%s' "$bundle_block" | grep -E '"asset"' | head -1 | sed -E 's/.*"asset"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/')"
    EXPECTED_SIZE="$(printf '%s' "$bundle_block" | grep -E '"size"' | head -1 | sed -E 's/.*"size"[[:space:]]*:[[:space:]]*([0-9]+).*/\1/')"
    EXPECTED_SHA="$(printf '%s' "$bundle_block" | grep -E '"sha256"' | head -1 | sed -E 's/.*"sha256"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/')"
  else
    echo "-- 警告：无法获取 ${MANIFEST_URL}，更新包将跳过文件名/大小/哈希断言（仅保留结构断言）"
  fi

  if [ ! -f "$ZIP" ]; then
    echo "-- 下载官方更新包 v${VERSION}（跳平台资源）"
    curl -fsSL -o "$ZIP" \
      "https://github.com/banbanzhige/zeqi/releases/download/v$VERSION/zeqi-update-v$VERSION.zip"
  fi

  # 基准齐全时逐项校验：文件名、大小、sha256，任一不符即中止
  if [ -n "$EXPECTED_ASSET" ] && [ -n "$EXPECTED_SIZE" ] && [ -n "$EXPECTED_SHA" ]; then
    actual_asset="$(basename "$ZIP")"
    [ "$actual_asset" = "$EXPECTED_ASSET" ] || { echo "更新包文件名不符: 期望 ${EXPECTED_ASSET}，实际 $actual_asset"; exit 1; }
    actual_size="$(stat -f %z "$ZIP")"
    [ "$actual_size" = "$EXPECTED_SIZE" ] || { echo "更新包大小不符: 期望 $EXPECTED_SIZE 字节，实际 $actual_size 字节"; exit 1; }
    actual_sha="$(shasum -a 256 "$ZIP" | awk '{print $1}')"
    [ "$actual_sha" = "$EXPECTED_SHA" ] || { echo "更新包 sha256 不符: 期望 ${EXPECTED_SHA}，实际 $actual_sha"; exit 1; }
    echo "-- 更新包校验通过: ${EXPECTED_ASSET}（$actual_size 字节，sha256 ${actual_sha}）"
  fi

  # 结构断言：包内不得含 Windows 二进制；条目必须落在清单允许的目录/文件内
  if unzip -l "$ZIP" | grep -Ei '\.(exe|dll|pdb)$'; then
    echo "更新包含 Windows 二进制（.exe/.dll/.pdb），装配中止"; exit 1
  fi
  bad_entries="$(unzip -l "$ZIP" | awk 'NR>3 && $4 != "" {print $4}' \
    | grep -vE '/$|^(app/zeqi\.jar|app/template/zeqi\.db|LICENSE|NOTICE|THIRD_PARTY_NOTICES\.md|runtime/patchright-driver/.*)$' || true)"
  [ -z "$bad_entries" ] || { echo "更新包含未允许条目:$bad_entries"; exit 1; }

  UNPACK="$WORK_DIR/release"
  rm -rf "$UNPACK"; mkdir -p "$UNPACK"
  unzip -q "$ZIP" -d "$UNPACK"
  [ -n "$JAR" ] || JAR="$UNPACK/app/zeqi.jar"
  [ -f "$TEMPLATE_DB" ] || TEMPLATE_DB="$UNPACK/app/template/zeqi.db"
  [ -n "$DRIVER_PKG" ] || DRIVER_PKG="$UNPACK/runtime/patchright-driver/package"
  LEGAL_DIR="$UNPACK"
else
  LEGAL_DIR="$REPO_ROOT"
fi
echo "-- 后端 JAR: $JAR"

# --------------------------------------------------------------- 3. Node 运行时
# 默认总是下载固定版本，避免发布构建随宿主 nvm/系统 node 版本漂移；
# 只有用户显式设置 ZEQI_NODE_BIN 时才复用宿主 node（仍做架构校验）。
NODE_VER="${ZEQI_NODE_VERSION:-22.24.0}"
if [ -n "${ZEQI_NODE_BIN:-}" ]; then
  NODE_BIN="$ZEQI_NODE_BIN"
  [ -x "$NODE_BIN" ] || { echo "ZEQI_NODE_BIN 指定的 node 不可执行: $NODE_BIN"; exit 1; }
  if ! file -b "$NODE_BIN" | grep -q "$ARCH"; then
    echo "ZEQI_NODE_BIN 指定的 node 架构与 $ARCH 不匹配"; exit 1
  fi
  echo "-- Node: 用户指定 ZEQI_NODE_BIN $NODE_BIN ($("$NODE_BIN" -v))"
else
  NODE_DIR="$WORK_DIR/node-v$NODE_VER-darwin-$NODE_ARCH"
  if [ ! -x "$NODE_DIR/bin/node" ]; then
    echo "-- 下载固定版本 Node v$NODE_VER ($NODE_ARCH)"
    rm -rf "$NODE_DIR" "$WORK_DIR/node.tar.gz"
    curl -fsSL -o "$WORK_DIR/node.tar.gz" \
      "https://nodejs.org/dist/v$NODE_VER/node-v$NODE_VER-darwin-$NODE_ARCH.tar.gz"
    # 校验官方 SHASUMS256.txt，防止下载物被篡改或损坏
    curl -fsSL -o "$WORK_DIR/node.SHASUMS256.txt" \
      "https://nodejs.org/dist/v$NODE_VER/SHASUMS256.txt"
    expected_sha="$(awk -v f="node-v$NODE_VER-darwin-$NODE_ARCH.tar.gz" '$2 == f { print $1 }' "$WORK_DIR/node.SHASUMS256.txt")"
    [ -n "$expected_sha" ] || { echo "无法从 SHASUMS256.txt 取得 Node 压缩包校验和"; exit 1; }
    actual_sha="$(shasum -a 256 "$WORK_DIR/node.tar.gz" | awk '{print $1}')"
    [ "$expected_sha" = "$actual_sha" ] || { echo "Node 压缩包 sha256 校验失败（期望 ${expected_sha}，实际 ${actual_sha}）"; exit 1; }
    mkdir -p "$NODE_DIR"
    tar xzf "$WORK_DIR/node.tar.gz" -C "$NODE_DIR" --strip-components=1
  fi
  NODE_BIN="$NODE_DIR/bin/node"
  echo "-- Node: 固定版本下载 $NODE_BIN ($("$NODE_BIN" -v))"
fi

# ------------------------------------------------------------- 4. 编译桌面壳
SHELL_BIN="$REPO_ROOT/desktop/src-tauri/target/release/zeqi-desktop"
CARGO_VERSION="$(grep -oE '^[[:space:]]*version[[:space:]]*=[[:space:]]*"[^"]+"' "$REPO_ROOT/desktop/src-tauri/Cargo.toml" | head -1 | sed -E 's/.*"([^"]+)".*/\1/')"
if [ -x "$SHELL_BIN" ] && [ -n "$CARGO_VERSION" ] && [ "$CARGO_VERSION" != "$VERSION" ]; then
  echo "-- 现有桌面壳版本 v$CARGO_VERSION 与包版本 v$VERSION 不一致，丢弃旧壳并强制重建"
  rm -f "$SHELL_BIN"
fi
if [ ! -x "$SHELL_BIN" ] || [ "${ZEQI_REBUILD_SHELL:-0}" = "1" ]; then
  echo "-- 编译 Tauri 桌面壳（release）"
  ( cd "$REPO_ROOT/desktop/src-tauri" && cargo build --release )
fi

# ------------------------------------------------------------- 5. 组装 .app
echo "-- 组装 $APP_NAME.app"
rm -rf "$APP_BUNDLE"
CONTENTS="$APP_BUNDLE/Contents"
RES="$CONTENTS/Resources"
mkdir -p "$CONTENTS/MacOS" "$RES/app/template" "$RES/runtime/node/bin" "$RES/runtime/patchright-driver"

cp "$SHELL_BIN" "$CONTENTS/MacOS/zeqi-desktop"
chmod +x "$CONTENTS/MacOS/zeqi-desktop"

cat > "$CONTENTS/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>$APP_NAME</string>
  <key>CFBundleDisplayName</key><string>择栖 ZeQi</string>
  <key>CFBundleIdentifier</key><string>com.zeqi.desktop</string>
  <key>CFBundleVersion</key><string>$VERSION</string>
  <key>CFBundleShortVersionString</key><string>$VERSION</string>
  <key>CFBundleExecutable</key><string>zeqi-desktop</string>
  <key>CFBundleIconFile</key><string>icon.icns</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>LSMinimumSystemVersion</key><string>11.0</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>LSApplicationCategoryType</key><string>public.app-category.productivity</string>
  <!-- 关闭桌面壳自更新：官方更新资产是 Windows 便携结构，套到 .app 上会把安装体改坏 -->
  <key>LSEnvironment</key>
  <dict>
    <key>ZEQI_UPDATE_ENABLED</key><string>false</string>
  </dict>
</dict>
</plist>
PLIST

# 图标：从仓库内的 PNG 现场生成 .icns，仓库不放二进制图标
SRC_ICON="$REPO_ROOT/desktop/src-tauri/icons/icon.png"
ICONSET="$WORK_DIR/icon.iconset"
rm -rf "$ICONSET"; mkdir -p "$ICONSET"
for size in 16 32 128 256 512; do
  sips -z "$size" "$size" "$SRC_ICON" --out "$ICONSET/icon_${size}x${size}.png" >/dev/null
  sips -z $((size * 2)) $((size * 2)) "$SRC_ICON" --out "$ICONSET/icon_${size}x${size}@2x.png" >/dev/null
done
iconutil -c icns "$ICONSET" -o "$RES/icon.icns"

cp "$JAR" "$RES/app/zeqi.jar"
cp "$TEMPLATE_DB" "$RES/app/template/zeqi.db"
for f in LICENSE NOTICE THIRD_PARTY_NOTICES.md; do
  [ -f "$LEGAL_DIR/$f" ] && cp "$LEGAL_DIR/$f" "$RES/$f"
done

cp "$NODE_BIN" "$RES/runtime/node/bin/node"
chmod +x "$RES/runtime/node/bin/node"

# Java 端按 runtime/patchright-driver/package/cli.js 解析驱动，需保留 package/ 目录层级
DRIVER_DEST="$RES/runtime/patchright-driver/package"
mkdir -p "$DRIVER_DEST"
cp -R "$DRIVER_PKG/." "$DRIVER_DEST/"
rm -rf "$DRIVER_DEST/.local-browsers"
DRIVER_VERSION_MARKER="$(dirname "$DRIVER_PKG")/.version"
[ -f "$DRIVER_VERSION_MARKER" ] && cp "$DRIVER_VERSION_MARKER" "$RES/runtime/patchright-driver/.version"
[ -f "$DRIVER_DEST/cli.js" ] || { echo "Patchright 驱动缺少 package/cli.js，装配中止"; exit 1; }

# ------------------------------------------------------- 6. jlink 精简 JRE 21
echo "-- jlink 生成精简 JRE"
MODULES="java.base,java.compiler,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.transaction.xa,java.xml,jdk.crypto.ec,jdk.httpserver,jdk.jfr,jdk.management,jdk.naming.dns,jdk.unsupported,jdk.zipfs"
"$JDK_HOME/bin/jlink" --add-modules "$MODULES" --strip-debug --no-man-pages --no-header-files \
  --compress=zip-6 --output "$RES/runtime/jre"
chmod +x "$RES/runtime/jre/bin/java"

# ------------------------------------------------------------ 7. 签名与 dmg
echo "-- ad-hoc 签名"
codesign --force --timestamp=none -s - "$RES/runtime/jre/bin/java" >/dev/null 2>&1 || true
codesign --force --timestamp=none -s - "$RES/runtime/node/bin/node" >/dev/null 2>&1 || true
codesign --force --deep --timestamp=none -s - "$APP_BUNDLE"
codesign --verify --deep --strict "$APP_BUNDLE"

DMG="$DIST_DIR/ZeQi-v$VERSION-mac-$DMG_ARCH.dmg"
rm -f "$DMG"
hdiutil create -volname "$APP_NAME" -srcfolder "$APP_BUNDLE" -ov -format UDZO "$DMG" >/dev/null

# ------------------------------------------------- 8. 驱动/宿主浏览器版本对照
# 轻量版不内置浏览器：打包时把 Patchright 要求的 Chromium 修订号与宿主 Chrome/Edge
# 实际版本打印出来，版本不配对在打包阶段即可可见（不内置浏览器、不新增依赖）。
echo "-- 浏览器版本对照"
if [ -f "$DRIVER_PKG/browsers.json" ]; then
  chromium_block="$(sed -nE '/"name"[[:space:]]*:[[:space:]]*"chromium"/,/\}/p' "$DRIVER_PKG/browsers.json")"
  driver_rev="$(printf '%s' "$chromium_block" | grep -E '"revision"' | head -1 | sed -E 's/.*"revision"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/')"
  driver_bver="$(printf '%s' "$chromium_block" | grep -E '"browserVersion"' | head -1 | sed -E 's/.*"browserVersion"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/')"
  echo "  Patchright chromium: revision=${driver_rev:-未知} browserVersion=${driver_bver:-未知}"
else
  echo "  （未找到 $DRIVER_PKG/browsers.json）"
fi
for host_app in \
  "/Applications/Google Chrome.app/Contents/Info.plist|Google Chrome" \
  "/Applications/Microsoft Edge.app/Contents/Info.plist|Microsoft Edge"; do
  plist="${host_app%%|*}"; host_name="${host_app##*|}"
  if [ -f "$plist" ]; then
    host_ver="$(/usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' "$plist" 2>/dev/null || true)"
    echo "  宿主 $host_name: ${host_ver:-未知}"
  else
    echo "  宿主 $host_name: 未安装"
  fi
done

echo "== 完成 =="
du -sh "$APP_BUNDLE" "$DMG"
echo "安装：cp -R \"$APP_BUNDLE\" /Applications/"
