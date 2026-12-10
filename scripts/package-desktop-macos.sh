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
find_jdk() {
  if [ -n "${ZEQI_JDK_HOME:-}" ] && [ -x "$ZEQI_JDK_HOME/bin/jlink" ]; then echo "$ZEQI_JDK_HOME"; return; fi
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/jlink" ]; then echo "$JAVA_HOME"; return; fi
  local cand
  for cand in "$REPO_ROOT"/../.tools/jdk21/* "$HOME"/.gradle/jdks/* /Library/Java/JavaVirtualMachines/*/Contents/Home; do
    [ -x "$cand/bin/jlink" ] && { echo "$cand"; return; }
  done
  if [ -x /usr/libexec/java_home ]; then
    cand="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
    [ -n "$cand" ] && [ -x "$cand/bin/jlink" ] && { echo "$cand"; return; }
  fi
}
JDK_HOME="$(find_jdk || true)"
[ -n "$JDK_HOME" ] || { echo "未找到包含 jlink 的 JDK 21，请设置 ZEQI_JDK_HOME 或 JAVA_HOME"; exit 1; }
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
  if [ ! -f "$ZIP" ]; then
    echo "-- 下载官方更新包 v$VERSION（跳平台资源）"
    curl -fsSL -o "$ZIP" \
      "https://github.com/banbanzhige/zeqi/releases/download/v$VERSION/zeqi-update-v$VERSION.zip"
  fi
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
NODE_BIN="${ZEQI_NODE_BIN:-$(command -v node || true)}"
if [ -z "$NODE_BIN" ] || ! file -b "$NODE_BIN" | grep -q "$ARCH"; then
  NODE_VER="${ZEQI_NODE_VERSION:-22.24.0}"
  NODE_DIR="$WORK_DIR/node-v$NODE_VER-darwin-$NODE_ARCH"
  if [ ! -x "$NODE_DIR/bin/node" ]; then
    echo "-- 下载 Node v$NODE_VER ($NODE_ARCH)"
    rm -rf "$NODE_DIR" "$WORK_DIR/node.tar.gz"
    curl -fsSL -o "$WORK_DIR/node.tar.gz" \
      "https://nodejs.org/dist/v$NODE_VER/node-v$NODE_VER-darwin-$NODE_ARCH.tar.gz"
    mkdir -p "$NODE_DIR"
    tar xzf "$WORK_DIR/node.tar.gz" -C "$NODE_DIR" --strip-components=1
  fi
  NODE_BIN="$NODE_DIR/bin/node"
fi
echo "-- Node: $NODE_BIN ($("$NODE_BIN" -v))"

# ------------------------------------------------------------- 4. 编译桌面壳
SHELL_BIN="$REPO_ROOT/desktop/src-tauri/target/release/zeqi-desktop"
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

cp -R "$DRIVER_PKG/." "$RES/runtime/patchright-driver/"
rm -rf "$RES/runtime/patchright-driver/.local-browsers"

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

echo "== 完成 =="
du -sh "$APP_BUNDLE" "$DMG"
echo "安装：cp -R \"$APP_BUNDLE\" /Applications/"
