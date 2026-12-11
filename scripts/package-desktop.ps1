<#
.SYNOPSIS
    一键打包择栖 ZeQi Windows 便携桌面分发包（Tauri 2 轻量壳 + 精简 JRE 21 + Patchright + 可选内置开源 Chromium）。
.EXAMPLE
    .\scripts\package-desktop.ps1
    产出 ~95MB 轻量版便携包（自动优先本机 Chrome，兜底 Windows 原生 Edge）。
.EXAMPLE
    .\scripts\package-desktop.ps1 -IncludeChrome
    产出全内置便携版。参数 -ChromeDir 指向已验证来源的开源 Chromium x64 目录。
.PARAMETER OutDir
指定项目发布目录下的产物子目录。相对路径以项目发布目录为基准，可通过 ZEQI_DIST_ROOT 设置项目发布目录。
#>
[CmdletBinding()]
param(
    [switch]$IncludeChrome,
    [string]$ChromeDir = '',
    [switch]$SkipFrontend,
    [switch]$SkipBackend,
    [switch]$SkipTauri,
    [switch]$SkipZip,
    [switch]$EmitUpdateArtifacts,
    [switch]$SkipSign,
    [string]$SigningKeyPath = '',
    [string]$MinShellVersion = '',
    [string]$FullPackageUrl = '',
    [string[]]$Highlights = @(),
    [string[]]$MirrorBaseUrls = @(),
    [switch]$KeepExistingChecksums,
    [string]$OutDir = '',
    [string]$Version = ''
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
Set-Location $RepoRoot
. (Join-Path $PSScriptRoot 'ReleasePathSafety.ps1')
$DefaultMinShellVersion = '1.1.0'
$UpdatePublicKey = '94b5b312f441ff6cb719f09f798e38d416987d7d10690f15aae14a391156d56a'

function Resolve-AppVersion {
    param([string]$OverrideVersion)
    if ($OverrideVersion -and $OverrideVersion.Trim()) {
        return ($OverrideVersion.Trim() -replace '^[vV]', '')
    }
    $gradleFile = Join-Path $RepoRoot 'build.gradle.kts'
    if (Test-Path $gradleFile) {
        $content = Get-Content $gradleFile -Raw -Encoding UTF8
        if ($content -match '(?m)^\s*version\s*=\s*"([^"]+)"') {
            return $Matches[1].Trim()
        }
    }
    throw '无法从 build.gradle.kts 解析版本号，请通过 -Version 参数显式指定'
}

function Resolve-Jdk21Home {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\jlink.exe'))) {
        return $env:JAVA_HOME
    }
    $candidates = @(
        (Join-Path $RepoRoot '..\.tools\jdk21'),
        "$env:USERPROFILE\.gradle\jdks"
    )
    foreach ($dir in $candidates) {
        if (Test-Path $dir) {
            $found = Get-ChildItem $dir -Directory -ErrorAction SilentlyContinue |
                Where-Object { Test-Path (Join-Path $_.FullName 'bin\jlink.exe') } |
                Select-Object -First 1
            if ($found) { return $found.FullName }
        }
    }
    throw '未找到包含 jlink.exe 的 JDK 21，请设置 JAVA_HOME 或将 JDK 21 放于 ..\.tools\jdk21'
}

function Resolve-NodeExe {
    $cmd = Get-Command node.exe -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $fallback = 'C:\Program Files\nodejs\node.exe'
    if (Test-Path $fallback) { return $fallback }
    throw '未找到 node.exe，请先安装 Node.js'
}

function Get-DirSizeMB([string]$PathToMeasure) {
    if (-not (Test-Path -LiteralPath $PathToMeasure)) { return 0.0 }
    $item = Get-Item -LiteralPath $PathToMeasure
    if ($item -is [System.IO.FileInfo]) {
        return [math]::Round($item.Length / 1MB, 2)
    }
    $sum = (Get-ChildItem -LiteralPath $PathToMeasure -Recurse -File -ErrorAction SilentlyContinue | Measure-Object Length -Sum).Sum
    if ($null -eq $sum) { $sum = 0 }
    return [math]::Round($sum / 1MB, 2)
}

function Write-PackageChecksums([string]$Existing, [string]$Destination, [System.Collections.IDictionary]$Updates, [bool]$KeepExisting) {
    $entries = [ordered]@{}
    if ($KeepExisting -and (Test-Path -LiteralPath $Existing)) {
        foreach ($line in Get-Content -LiteralPath $Existing -Encoding UTF8) {
            if ($line -match '^(?<hash>[a-f0-9]{64})\s+\*?(?<name>[^\\/:]+)$') {
                $entries[$Matches.name] = $Matches.hash.ToLowerInvariant()
            }
        }
    }
    foreach ($name in $Updates.Keys) { $entries[$name] = $Updates[$name] }
    [IO.File]::WriteAllLines($Destination, [string[]]@(
        foreach ($name in $entries.Keys) { "$($entries[$name])  $name" }
    ), [Text.UTF8Encoding]::new($false))
}

function Assert-SemVer([string]$Value) {
    $numeric = '(?:0|[1-9][0-9]*)'
    $pre = "(?:$numeric|[0-9]*[A-Za-z-][0-9A-Za-z-]*)"
    if ($Value -cnotmatch "^${numeric}\.${numeric}\.${numeric}(?:-${pre}(?:\.${pre})*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$") {
        throw "更新资产需要有效的语义化版本号：$Value"
    }
}

function Get-BootJarVersion([string]$Jar, [string]$Commit) {
    Assert-NoReparsePoint $Jar
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead($Jar)
    try {
        if ($Commit -and -not $archive.GetEntry("BOOT-INF/classes/dist/_next/static/$Commit/_buildManifest.js")) {
            throw '后端 JAR 嵌入的前端资源与发布提交不匹配'
        }
        foreach ($name in 'BOOT-INF/classes/META-INF/build-info.properties', 'META-INF/build-info.properties') {
            $entry = $archive.GetEntry($name)
            if (-not $entry) { continue }
            $reader = [IO.StreamReader]::new($entry.Open())
            try {
                $info = $reader.ReadToEnd()
                if ($info -match '(?m)^build\.version\s*=\s*([^\r\n]+)') { return $Matches[1].Trim() }
            } finally { $reader.Dispose() }
        }
        throw '后端运行包缺少 build.version，请重新构建 bootJar'
    } finally { $archive.Dispose() }
}

function Add-PackageOutput(
    [System.Collections.IDictionary]$Outputs, [string]$Destination, [string]$Source
) {
    foreach ($existing in $Outputs.Keys) {
        if ($existing -ieq $Destination -or
            $existing.StartsWith($Destination + '\', [StringComparison]::OrdinalIgnoreCase) -or
            $Destination.StartsWith($existing + '\', [StringComparison]::OrdinalIgnoreCase)) {
            throw "发布目的地冲突：$Destination 与 $existing"
        }
    }
    $Outputs.Add($Destination, $Source)
}

function Assert-OwnedUpdateAssets([string]$Directory, [bool]$Signed) {
    if (-not (Test-Path -LiteralPath $Directory)) { return }
    Assert-NoReparsePoint $Directory -Tree
    try {
        $manifestPath = Join-Path $Directory 'update-manifest.json'
        $manifest = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($manifest.schemaVersion -ne 1 -or $manifest.version -cne $AppVersion -or -not $manifest.components) {
            throw '既有目录的清单不是本次发布版本'
        }
        $allowed = @('update-manifest.json')
        foreach ($property in $manifest.components.PSObject.Properties) {
            $asset = [string]$property.Value.asset
            if ($asset -notmatch '^[A-Za-z0-9][A-Za-z0-9._+-]*$' -or $asset -in $allowed) {
                throw '既有目录的清单包含非法或重复资产'
            }
            $allowed += $asset
        }
        if ($Signed) {
            $allowed += 'update-manifest.json.sig'
            $signTool = Join-Path $RepoRoot 'scripts\SignUpdateManifest.java'
            $sig = Join-Path $Directory 'update-manifest.json.sig'
            & (Join-Path $JdkHome 'bin\java.exe') $signTool verify $UpdatePublicKey $manifestPath $sig
            if ($LASTEXITCODE -ne 0) { throw '既有目录的签名不属于择栖正式发布' }
        }
        foreach ($child in Get-ChildItem -LiteralPath $Directory -Force) {
            if ($child.PSIsContainer -or $child.Name -notin $allowed) {
                throw "既有目录存在其他文件：$($child.Name)"
            }
        }
    } catch {
        throw "发布资产目录不可替换：$Directory。$($_.Exception.Message)"
    }
}

function Publish-PackageOutputs([System.Collections.IDictionary]$Outputs, [string]$Recovery) {
    $saved = [ordered]@{}
    $installed = [ordered]@{}
    New-Item -ItemType Directory -Path $Recovery | Out-Null
    try {
        foreach ($destination in $Outputs.Keys) {
            if (Test-Path -LiteralPath $destination) {
                $backup = Join-Path $Recovery ([IO.Path]::GetFileName($destination))
                Move-Item -LiteralPath $destination -Destination $backup
                $saved[$destination] = $backup
            }
            Move-Item -LiteralPath $Outputs[$destination] -Destination $destination
            $installed[$destination] = $Outputs[$destination]
        }
    } catch {
        foreach ($destination in $installed.Keys) {
            Move-Item -LiteralPath $destination -Destination $installed[$destination]
        }
        foreach ($destination in $saved.Keys) {
            Move-Item -LiteralPath $saved[$destination] -Destination $destination
        }
        throw
    }
}

function Get-CleanBuildCommit {
    $commit = git rev-parse --verify HEAD
    if ($LASTEXITCODE -ne 0 -or $commit -cnotmatch '^[0-9a-f]{40}$') { throw '无法确定发布构建的 Git 提交' }
    $dirty = git status --porcelain --untracked-files=normal
    if ($LASTEXITCODE -ne 0 -or $dirty) { throw '发布构建要求 Git 工作区干净，请先提交改动' }
    return $commit
}

function Assert-ChromiumSource([string]$Directory, [int]$RequiredMajor) {
    Assert-NoReparsePoint $Directory -Tree
    $exe = Join-Path $Directory 'chrome.exe'
    $dll = Join-Path $Directory 'chrome.dll'
    $license = Join-Path $Directory 'LICENSE'
    foreach ($file in @($exe, $dll, $license)) {
        if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { throw "Chromium 分发目录缺少 $file" }
    }
    foreach ($file in @($exe, $dll)) {
        $version = [Diagnostics.FileVersionInfo]::GetVersionInfo($file)
        if ($version.ProductName -ine 'Chromium' -or $version.FileDescription -match 'Google Chrome') {
            throw "仅能分发 Chromium 开源构建。检测到 $($version.ProductName) ($($version.FileDescription))"
        }
        if ($version.FileMajorPart -ne $RequiredMajor) {
            throw "Chromium 版本 $($version.FileVersion) 与 Patchright 要求的主版本 $RequiredMajor 不兼容"
        }
    }
    $reader = [IO.BinaryReader]::new([IO.File]::OpenRead($exe))
    try {
        if ($reader.ReadUInt16() -ne 0x5a4d) { throw 'Chromium 缺少 Windows PE 头' }
        $reader.BaseStream.Position = 0x3c
        $reader.BaseStream.Position = $reader.ReadUInt32()
        if ($reader.ReadUInt32() -ne 0x4550 -or $reader.ReadUInt16() -ne 0x8664) {
            throw 'Chromium 必须为 Windows x64 构建'
        }
    } finally {
        $reader.Dispose()
    }
    if ((Get-Content -LiteralPath $license -Raw -Encoding UTF8) -notmatch
        '(?is)Copyright[^\r\n]*Chromium Authors.*Redistribution and use in source and binary forms.*Neither the name.*THIS SOFTWARE IS PROVIDED') {
        throw 'Chromium LICENSE 缺少 Chromium Authors 的 BSD-3-Clause 许可声明'
    }
}

$AppVersion = Resolve-AppVersion -OverrideVersion $Version
if ($AppVersion -notmatch '^[a-zA-Z0-9][a-zA-Z0-9.+-]*$') { throw '无效的包版本号' }
$ResolvedMinShell = if ($MinShellVersion.Trim()) { $MinShellVersion.Trim() -replace '^[vV]', '' } else { $DefaultMinShellVersion }
if ($EmitUpdateArtifacts) {
    Assert-SemVer $AppVersion
    Assert-SemVer $ResolvedMinShell
    if ($FullPackageUrl.Trim()) {
        $FullPackageUrl = $FullPackageUrl.Trim()
        $uri = [Uri]::new($FullPackageUrl, [UriKind]::Absolute)
        if ($uri.Scheme -ne 'https' -or -not $uri.Host -or $uri.UserInfo) { throw '完整包地址必须是 HTTPS 下载链接' }
    }
}
$JdkHome = Resolve-Jdk21Home
$env:JAVA_HOME = $JdkHome
$env:Path = "$JdkHome\bin;$env:USERPROFILE\.cargo\bin;$env:Path"
$NodeExe = Resolve-NodeExe
$env:Path = "$([IO.Path]::GetDirectoryName($NodeExe));$env:Path"

$IsFull = [bool]($IncludeChrome -or $ChromeDir)
$EditionName = if ($IsFull) { 'ZeQi-Portable-Full' } else { 'ZeQi-Portable-Lite' }
$ProjectDist = Resolve-ZeQiDistRoot $env:ZEQI_DIST_ROOT
if (-not $OutDir) { $OutDir = $EditionName }
$PackageDir = (Resolve-PackageOutputPath $OutDir $ProjectDist).TrimEnd('\')
$DistParent = Split-Path -LiteralPath $PackageDir
$Staging = Resolve-PackageOutputPath (Join-Path $ProjectDist '.staging') $ProjectDist
$PackageLeaf = Split-Path -Path $PackageDir -Leaf
$ZipName = "$EditionName-v$AppVersion-win-x64.zip"
$ChecksumName = if ($IsFull) { "SHA256SUMS-v$AppVersion.txt" } else { "SHA256SUMS-Lite-v$AppVersion.txt" }
$TemplateName = 'zeqi.db.template'
$GitCommit = $null
if ($EmitUpdateArtifacts) {
    if (-not $IsFull -or $SkipZip -or $SkipBackend -or $SkipTauri -or $KeepExistingChecksums) {
        throw '发布资产需要完整 Full 压缩包、重新构建后端与桌面壳，以及独立生成的 SHA256SUMS'
    }
    $GitCommit = Get-CleanBuildCommit
}
$ReleaseAssetsLeaf = "release-assets-v$AppVersion"
if ($PackageDir -ieq $Staging -or $PackageDir.StartsWith($Staging + '\', [StringComparison]::OrdinalIgnoreCase) -or
    $PackageLeaf -in @($ZipName, $ChecksumName, $TemplateName, $ReleaseAssetsLeaf, "$ReleaseAssetsLeaf-unsigned")) {
    throw '输出目录与打包保留路径冲突'
}

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "  择栖 ZeQi v$AppVersion Windows 便携桌面打包 ($EditionName)" -ForegroundColor Cyan
Write-Host "  JDK 21 : $JdkHome"
Write-Host "  Node   : $NodeExe"
Write-Host "  输出目录: $PackageDir"
Write-Host "============================================================" -ForegroundColor Cyan

# 1. 构建前端静态资源
if (-not $SkipFrontend) {
    Write-Host "`n[1/7] 构建前端静态资源..." -ForegroundColor Yellow
    Push-Location (Join-Path $RepoRoot 'front')
    try {
        & $NodeExe node_modules/typescript/bin/tsc --noEmit
        if ($LASTEXITCODE -ne 0) { throw 'TypeScript 检查失败' }
        & $NodeExe node_modules/next/dist/bin/next build
        if ($LASTEXITCODE -ne 0) { throw 'Next.js 静态构建失败' }
        & $NodeExe scripts/copy-dist.mjs
        if ($LASTEXITCODE -ne 0) { throw '复制前端产物到 src/main/resources/dist 失败' }
    } finally {
        Pop-Location
    }
}

if ($EmitUpdateArtifacts) {
    $frontendBuild = Join-Path $RepoRoot "src\main\resources\dist\_next\static\$GitCommit\_buildManifest.js"
    if (-not (Test-Path -LiteralPath $frontendBuild -PathType Leaf)) {
        throw '前端静态资源与发布提交不匹配。请在干净工作区重新构建前端并执行 copy-dist.mjs'
    }
}

# 2. 构建精简 bootJar（排除无用 driver-bundle）与 patchright-driver
if (-not $SkipBackend) {
    Write-Host "`n[2/7] 构建后端精简 bootJar..." -ForegroundColor Yellow
    & .\gradlew.bat bootJar --offline --console=plain
    if ($LASTEXITCODE -ne 0) { throw 'Gradle bootJar 构建失败' }
}

$BootJar = Get-ChildItem (Join-Path $RepoRoot 'build\libs') -Filter '*.jar' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notlike '*-plain.jar' } |
    Sort-Object LastWriteTime -Descending |
    Select-Object -First 1
if (-not $BootJar) { throw '未找到 build/libs 下的 bootJar，请移除 -SkipBackend 重新构建' }
if ($EmitUpdateArtifacts -and (Get-BootJarVersion $BootJar.FullName $GitCommit) -cne $AppVersion) {
    throw '后端 JAR 的构建版本与发布版本不一致，请重新构建匹配版本的 bootJar'
}

$PatchrightPkg = Join-Path $RepoRoot 'build\patchright-driver\package'
if (-not (Test-Path (Join-Path $PatchrightPkg 'cli.js'))) {
    Write-Host '  未检测到 patchright-driver，正在自动执行 installPatchrightDriver...' -ForegroundColor Yellow
    & .\gradlew.bat installPatchrightDriver --console=plain
    if ($LASTEXITCODE -ne 0) { throw '自动安装 patchright-driver 失败，请检查网络与 npm 环境' }
}
if (-not (Test-Path (Join-Path $PatchrightPkg 'cli.js'))) {
    throw "未找到 $PatchrightPkg\cli.js，请先运行 .\gradlew.bat installPatchrightDriver"
}

# 3. 编译 Tauri 2 桌面壳 Release
$TauriExe = Join-Path $RepoRoot 'desktop\src-tauri\target\release\zeqi-desktop.exe'
if (-not $SkipTauri) {
    Write-Host "`n[3/7] 编译 Tauri 2 Release 轻量桌面壳..." -ForegroundColor Yellow
    Push-Location (Join-Path $RepoRoot 'desktop\src-tauri')
    try {
        & cargo build --release --offline
        if ($LASTEXITCODE -ne 0) { throw 'Cargo 编译 Tauri 桌面壳失败' }
    } finally {
        Pop-Location
    }
}
if (-not (Test-Path $TauriExe)) { throw "未找到 Tauri 可执行文件: $TauriExe" }

# 4. 在独立目录装配，校验完成后再替换发布文件
Write-Host "`n[4/7] 装配便携目录结构..." -ForegroundColor Yellow
$StageRoot = Resolve-PackageOutputPath (Join-Path $Staging ([Guid]::NewGuid().ToString('N'))) $ProjectDist
$OutDir = Join-Path (Join-Path $StageRoot 'package') $PackageLeaf
$AppDir = Join-Path $OutDir 'app'
$TemplateDir = Join-Path $AppDir 'template'
$RuntimeDir = Join-Path $OutDir 'runtime'
$JreDir = Join-Path $RuntimeDir 'jre'
$NodeDir = Join-Path $RuntimeDir 'node'
$DriverDir = Join-Path $RuntimeDir 'patchright-driver'
$DataDir = Join-Path $OutDir 'data'

New-Item -ItemType Directory -Path $AppDir, $TemplateDir, $RuntimeDir, $NodeDir, $DriverDir, $DataDir -Force | Out-Null

foreach ($source in @($TauriExe, $BootJar.FullName, $NodeExe)) { Assert-NoReparsePoint $source }
Assert-NoReparsePoint $PatchrightPkg -Tree
Copy-Item -LiteralPath $TauriExe -Destination (Join-Path $OutDir 'ZeQi.exe') -Force
Copy-Item -LiteralPath $BootJar.FullName -Destination (Join-Path $AppDir 'zeqi.jar') -Force
Copy-Item -LiteralPath $NodeExe -Destination (Join-Path $NodeDir 'node.exe') -Force
& robocopy $PatchrightPkg (Join-Path $DriverDir 'package') /E /XD .local-browsers /XJ /NFL /NDL /NJH /NJS /NC /NS | Out-Null
if ($LASTEXITCODE -ge 8) { throw "复制 Patchright 驱动失败 (robocopy exit=$LASTEXITCODE)" }
foreach ($legalFile in @('LICENSE', 'NOTICE', 'THIRD_PARTY_NOTICES.md')) {
    $legalSource = Join-Path $RepoRoot $legalFile
    if (-not (Test-Path -LiteralPath $legalSource)) { throw "缺少分发合规文件：$legalFile" }
    Assert-NoReparsePoint $legalSource
    Copy-Item -LiteralPath $legalSource -Destination (Join-Path $OutDir $legalFile) -Force
}
$VersionMarker = Join-Path $RepoRoot 'build\patchright-driver\.version'
if (Test-Path $VersionMarker) {
    Assert-NoReparsePoint $VersionMarker
    Copy-Item -LiteralPath $VersionMarker -Destination (Join-Path $DriverDir '.version') -Force
}

# 5. 使用 jlink 裁剪精简 Java 21 运行时
Write-Host "`n[5/7] 使用 jlink 生成精简 Java 21 JRE..." -ForegroundColor Yellow
$JlinkModules = @(
    'java.base',
    'java.compiler',
    'java.desktop',
    'java.instrument',
    'java.logging',
    'java.management',
    'java.naming',
    'java.net.http',
    'java.prefs',
    'java.rmi',
    'java.scripting',
    'java.security.jgss',
    'java.security.sasl',
    'java.sql',
    'java.transaction.xa',
    'java.xml',
    'jdk.crypto.ec',
    'jdk.httpserver',
    'jdk.jfr',
    'jdk.management',
    'jdk.naming.dns',
    'jdk.unsupported',
    'jdk.zipfs'
) -join ','

& (Join-Path $JdkHome 'bin\jlink.exe') `
    --add-modules $JlinkModules `
    --strip-debug `
    --no-man-pages `
    --no-header-files `
    --compress=zip-6 `
    --output $JreDir
if ($LASTEXITCODE -ne 0) { throw 'jlink 生成精简 JRE 失败' }

# 6. 生成 100% 脱敏的纯净模板库 app/template/zeqi.db
Write-Host "`n[6/7] 生成脱敏纯净模板数据库..." -ForegroundColor Yellow
$SourceDb = Join-Path $RepoRoot 'db\zeqi.db'
if (-not (Test-Path $SourceDb)) {
    throw "未找到源数据库 $SourceDb"
}
Assert-NoReparsePoint $SourceDb
$TemplateToolsDir = Join-Path $StageRoot 'template-tools'
Assert-NoReparsePoint $TemplateToolsDir
New-Item -ItemType Directory -Path $TemplateToolsDir | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem
$bootArchive = [IO.Compression.ZipFile]::OpenRead((Join-Path $AppDir 'zeqi.jar'))
try {
    # 直接使用随便携包分发的 SQLite 驱动和它依赖的日志接口。
    $runtimeLibs = @($bootArchive.Entries | Where-Object {
        $_.FullName -match '^BOOT-INF/lib/(sqlite-jdbc|slf4j-api)-[^/]+\.jar$' -and
        $_.Name -notmatch '-(sources|javadoc)\.jar$'
    })
    if (@($runtimeLibs | Where-Object Name -like 'sqlite-jdbc-*').Count -ne 1) {
        throw '后端运行包中应包含一份 sqlite-jdbc 驱动，请重新构建 bootJar'
    }
    $TemplateClasspath = foreach ($entry in $runtimeLibs) {
        $libraryPath = Join-Path $TemplateToolsDir $entry.Name
        Assert-NoReparsePoint $libraryPath
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $libraryPath)
        $libraryPath
    }
} finally {
    $bootArchive.Dispose()
}
& (Join-Path $JdkHome 'bin\java.exe') -cp ($TemplateClasspath -join [IO.Path]::PathSeparator) (Join-Path $RepoRoot 'scripts\BuildCleanTemplateDb.java') $SourceDb (Join-Path $TemplateDir 'zeqi.db')
if ($LASTEXITCODE -ne 0) { throw '生成纯净模板库失败' }

# 7. 验证并装配全内置 Chromium
if ($IsFull) {
    Write-Host "`n[7/7] 打包内置开源 Chromium 到 runtime/chrome..." -ForegroundColor Yellow
    $ChromeOut = Join-Path $RuntimeDir 'chrome'
    $browsers = Get-Content -LiteralPath (Join-Path $PatchrightPkg 'browsers.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $chromium = $browsers.browsers | Where-Object { $_.name -ceq 'chromium' } | Select-Object -First 1
    if (-not $chromium -or $chromium.browserVersion -notmatch '^(\d+)\.') {
        throw '无法读取 Patchright 对应的 Chromium 版本'
    }
    $requiredMajor = [int]$Matches[1]

    $SrcChrome = $ChromeDir
    if (-not $SrcChrome) { $SrcChrome = $env:ZEQI_CHROME_DIR }
    if (-not $SrcChrome) {
        $portable = Join-Path $RepoRoot 'runtime\chrome'
        $cache = if ($env:PLAYWRIGHT_BROWSERS_PATH -eq '0') {
            Join-Path $PatchrightPkg '.local-browsers'
        } elseif ($env:PLAYWRIGHT_BROWSERS_PATH) {
            [IO.Path]::GetFullPath($env:PLAYWRIGHT_BROWSERS_PATH)
        } else {
            Join-Path $env:LOCALAPPDATA 'ms-playwright'
        }
        $candidates = @(
            $portable,
            (Join-Path $cache "chromium-$($chromium.revision)\chrome-win64"),
            (Join-Path $cache "chromium-$($chromium.revision)\chrome-win")
        )
        $SrcChrome = $candidates | Where-Object {
            Test-Path -LiteralPath (Join-Path $_ 'chrome.exe') -PathType Leaf
        } | Select-Object -First 1
    }
    if (-not $SrcChrome) { throw '请通过 -ChromeDir 指定已核验来源的开源 Chromium x64 便携目录' }
    $SrcChrome = [IO.Path]::GetFullPath($SrcChrome)
    Assert-ChromiumSource $SrcChrome $requiredMajor

    & robocopy $SrcChrome $ChromeOut /E /XJ /XD Installer SetupMetrics Temp /XF new_chrome.exe old_chrome.exe /NFL /NDL /NJH /NJS /NC /NS | Out-Null
    if ($LASTEXITCODE -ge 8) { throw "复制开源 Chromium 失败 (robocopy exit=$LASTEXITCODE)" }
    Assert-ChromiumSource $ChromeOut $requiredMajor
    $StagedChromeExe = Join-Path $ChromeOut 'chrome.exe'
    & $NodeExe (Join-Path $PSScriptRoot 'verify-bundled-chromium.cjs') (Join-Path $DriverDir 'package') $StagedChromeExe
    if ($LASTEXITCODE -ne 0) { throw '内置 Chromium 启动或许可校验失败' }
    # Chromium 在 browser.close() 后可能仍有 helper/crashpad 子进程短暂占用 .pak 句柄，
    # 等待当前暂存目录内的 chrome.exe 子进程完全退出后再执行压缩，避免 Compress-Archive 读锁冲突。
    $chromeWaitDeadline = [DateTime]::UtcNow.AddSeconds(15)
    while ([DateTime]::UtcNow -lt $chromeWaitDeadline) {
        $lingeringChrome = @(Get-CimInstance Win32_Process -Filter "Name='chrome.exe'" -ErrorAction SilentlyContinue |
            Where-Object { $_.ExecutablePath -ieq $StagedChromeExe })
        if ($lingeringChrome.Count -eq 0) { break }
        Start-Sleep -Milliseconds 300
    }
    $remainingChrome = @(Get-CimInstance Win32_Process -Filter "Name='chrome.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.ExecutablePath -ieq $StagedChromeExe })
    foreach ($proc in $remainingChrome) {
        Stop-Process -Id $proc.ProcessId -Force -ErrorAction SilentlyContinue
    }
    if ($remainingChrome.Count -gt 0) { Start-Sleep -Milliseconds 500 }
} else {
    Write-Host "`n[7/7] 轻量版开发包：跳过内置浏览器" -ForegroundColor Yellow
}

# 写入面向用户的简洁使用说明
$ReadmeText = @"
择栖 ZeQi v$AppVersion — 便携桌面版使用说明
====================================

1. 直接双击 ZeQi.exe 启动（无黑框，首次启动约 3~8 秒自动初始化本地数据库）。
2. 关闭主窗口会最小化到右下角系统托盘，后台监控与 AI 深度研判不受影响；
   如需彻底退出，请右键托盘图标点击「退出择栖」。
3. 抓岗浏览器采用按需懒启动：只有点击「去登录 / 增量快扫 / 全量采集」时才会弹出受控浏览器，
   且默认直连不污染你日常使用的浏览器插件与账号。
4. 你的全部个人数据（数据库、登录态、图片简历、日志）统一保存在本目录的 data\ 文件夹内：
   - 升级新版本时，保留 data\ 文件夹，覆盖其他文件即可无损升级；
   - 如遇到报错，右键托盘点击「打开日志目录」，查看或脱敏提供 launcher.log 与 zeqi.log 以便排查。
5. 许可与防倒卖声明：
   本软件依据 PolyForm Noncommercial License 1.0.0 面向个人求职免费提供，严禁任何商业用途或收费转卖
   （如你通过付费渠道购得本安装包，请警惕倒卖）。官方主页：https://github.com/banbanzhige/zeqi
   完整许可与第三方开源声明请查阅同目录的 LICENSE、NOTICE 与 THIRD_PARTY_NOTICES.md。
"@
[System.IO.File]::WriteAllText((Join-Path $OutDir '使用说明.txt'), $ReadmeText, [System.Text.UTF8Encoding]::new($false))

# 打印详细体积统计
Write-Host "`n================ 便携包体积明细（解压后） ================" -ForegroundColor Green
$Items = @(
    @{ Name = 'ZeQi.exe (Tauri 2 桌面壳)'; Path = (Join-Path $OutDir 'ZeQi.exe') },
    @{ Name = 'app/zeqi.jar (后端+前端)'; Path = (Join-Path $AppDir 'zeqi.jar') },
    @{ Name = 'app/template/zeqi.db (纯净模板库)'; Path = (Join-Path $TemplateDir 'zeqi.db') },
    @{ Name = 'runtime/jre (jlink 精简 Java 21)'; Path = $JreDir },
    @{ Name = 'runtime/node/node.exe'; Path = (Join-Path $NodeDir 'node.exe') },
    @{ Name = 'runtime/patchright-driver'; Path = $DriverDir },
    @{ Name = 'runtime/chrome (内置便携 Chrome)'; Path = (Join-Path $RuntimeDir 'chrome') }
)
foreach ($it in $Items) {
    if (Test-Path $it.Path) {
        Write-Host ("  {0,-38} {1,8:N2} MB" -f $it.Name, (Get-DirSizeMB $it.Path))
    }
}
Write-Host ("  {0,-38} {1,8:N2} MB" -f '目录总计（解压后）', (Get-DirSizeMB $OutDir)) -ForegroundColor Cyan

Assert-NoReparsePoint $StageRoot -Tree
$RequiredFiles = @('ZeQi.exe', 'LICENSE', 'NOTICE', 'THIRD_PARTY_NOTICES.md', 'app/zeqi.jar', 'app/template/zeqi.db',
    'runtime/jre/bin/java.exe', 'runtime/node/node.exe', 'runtime/patchright-driver/package/cli.js')
if ($IsFull) { $RequiredFiles += @('runtime/chrome/chrome.exe', 'runtime/chrome/chrome.dll', 'runtime/chrome/LICENSE') }
foreach ($relative in $RequiredFiles) {
    $file = Get-Item -LiteralPath (Join-Path $OutDir $relative)
    if ($file.PSIsContainer -or $file.Length -le 0) { throw "打包文件无效：$relative" }
}

$ReleaseTemplatePath = Resolve-PackageOutputPath (Join-Path $DistParent $TemplateName) $ProjectDist
$StagedTemplate = Join-Path $StageRoot $TemplateName
Copy-Item -LiteralPath (Join-Path $TemplateDir 'zeqi.db') -Destination $StagedTemplate
$Hashes = [ordered]@{}
$Outputs = [ordered]@{}
Add-PackageOutput $Outputs $PackageDir $OutDir
if (-not $SkipZip) {
    $ZipPath = Resolve-PackageOutputPath (Join-Path $DistParent $ZipName) $ProjectDist
    $StagedZip = Join-Path $StageRoot $ZipName
    Write-Host "`n正在生成分发压缩包: $ZipPath ..." -ForegroundColor Yellow
    Compress-Archive -LiteralPath $OutDir -DestinationPath $StagedZip -CompressionLevel Optimal
    $archive = [IO.Compression.ZipFile]::OpenRead($StagedZip)
    try {
        foreach ($relative in $RequiredFiles) {
            $entryName = "$PackageLeaf/$relative"
            $entry = $archive.GetEntry($entryName)
            if (-not $entry) {
                $entry = $archive.GetEntry($entryName.Replace('/', '\'))
            }
            if (-not $entry) { throw "压缩包缺少文件：$relative" }
            $stream = $entry.Open()
            try {
                $archiveHash = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash
                $stagedHash = (Get-FileHash -LiteralPath (Join-Path $OutDir $relative) -Algorithm SHA256).Hash
                if ($archiveHash -ne $stagedHash) { throw "压缩包文件校验失败：$relative" }
            } finally {
                $stream.Dispose()
            }
        }
    } finally {
        $archive.Dispose()
    }
    $Hashes[$ZipName] = (Get-FileHash -LiteralPath $StagedZip -Algorithm SHA256).Hash.ToLowerInvariant()
    Add-PackageOutput $Outputs $ZipPath $StagedZip
}
if ($IsFull) {
    $Hashes[$TemplateName] = (Get-FileHash -LiteralPath $StagedTemplate -Algorithm SHA256).Hash.ToLowerInvariant()
    Add-PackageOutput $Outputs $ReleaseTemplatePath $StagedTemplate
}

$ReleaseUpdateDir = $null
$SignedUpdateAssets = $false
if ($EmitUpdateArtifacts) {
    Write-Host "`n正在生成自更新器单包资产与签名清单 (v$AppVersion)..." -ForegroundColor Yellow
    $StagedUpdateDir = Join-Path $StageRoot $ReleaseAssetsLeaf
    New-Item -ItemType Directory -Path $StagedUpdateDir -Force | Out-Null

    Assert-NoReparsePoint $DriverDir -Tree
    $BundleAssetName = "zeqi-update-v$AppVersion.zip"
    $BundleAssetPath = Join-Path $StagedUpdateDir $BundleAssetName
    $BundleAllowedEntries = @(
        'app/zeqi.jar',
        'app/template/zeqi.db',
        'LICENSE',
        'NOTICE',
        'THIRD_PARTY_NOTICES.md',
        'runtime/patchright-driver'
    )
    $bundleZip = [IO.Compression.ZipFile]::Open($BundleAssetPath, [IO.Compression.ZipArchiveMode]::Create)
    try {
        # JAR 本身已是 ZIP 压缩包，使用 NoCompression 避免重复压缩耗时
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $bundleZip,
            (Join-Path $AppDir 'zeqi.jar'),
            'app/zeqi.jar',
            [IO.Compression.CompressionLevel]::NoCompression
        ) | Out-Null
        [IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $bundleZip,
            $StagedTemplate,
            'app/template/zeqi.db',
            [IO.Compression.CompressionLevel]::Optimal
        ) | Out-Null
        foreach ($legalName in @('LICENSE', 'NOTICE', 'THIRD_PARTY_NOTICES.md')) {
            [IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $bundleZip,
                (Join-Path $OutDir $legalName),
                $legalName,
                [IO.Compression.CompressionLevel]::Optimal
            ) | Out-Null
        }
        $driverRootFull = [IO.Path]::GetFullPath($DriverDir).TrimEnd('\', '/') + [IO.Path]::DirectorySeparatorChar
        foreach ($driverFile in (Get-ChildItem -LiteralPath $DriverDir -Recurse -File -Force)) {
            $rel = $driverFile.FullName.Substring($driverRootFull.Length).Replace('\', '/')
            [IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $bundleZip,
                $driverFile.FullName,
                "runtime/patchright-driver/$rel",
                [IO.Compression.CompressionLevel]::Optimal
            ) | Out-Null
        }
    } finally {
        $bundleZip.Dispose()
    }
    $BundleSha256 = (Get-FileHash -LiteralPath $BundleAssetPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $BundleSize = (Get-Item -LiteralPath $BundleAssetPath).Length
    $Hashes[$BundleAssetName] = $BundleSha256

    $MirrorList = New-Object System.Collections.Generic.List[string]
    foreach ($m in $MirrorBaseUrls) {
        if ($m -and $m.Trim()) { $MirrorList.Add($m.Trim()) }
    }
    $DefaultMirror = 'https://github.com/banbanzhige/zeqi/releases/download/{tag}/{asset}'
    if (-not $MirrorList.Contains($DefaultMirror)) { $MirrorList.Add($DefaultMirror) }

    $HighlightList = New-Object System.Collections.Generic.List[string]
    foreach ($h in $Highlights) {
        if ($h -and $h.Trim()) { $HighlightList.Add($h.Trim()) }
    }
    if ($HighlightList.Count -eq 0) {
        $changelogFile = Join-Path $RepoRoot 'doc\更新日志.md'
        if (Test-Path -LiteralPath $changelogFile -PathType Leaf) {
            $inSection = $false
            $escapedVer = [regex]::Escape($AppVersion)
            foreach ($line in Get-Content -LiteralPath $changelogFile -Encoding UTF8) {
                if ($line -match "^##\s+v$escapedVer(?:\s|$|·)") {
                    $inSection = $true
                    continue
                }
                if ($inSection -and $line -match '^##\s+') { break }
                if ($inSection -and $line -match '^\s*(?:\d+\.|-|\*)\s+(.+)$') {
                    $clean = ($Matches[1] -replace '\*\*', '' -replace '`', '').Trim()
                    if ($clean) { $HighlightList.Add($clean) }
                    if ($HighlightList.Count -ge 6) { break }
                }
            }
        }
    }
    if ($HighlightList.Count -eq 0) {
        $HighlightList.Add("择栖 ZeQi v$AppVersion 常规功能升级与稳定性优化")
    }

    if ((Get-CleanBuildCommit) -cne $GitCommit) { throw '构建期间 Git HEAD 已变化，请重新打包' }
    $ManifestObj = [ordered]@{
        gitCommit       = $GitCommit
        fullPackageSha256 = $Hashes[$ZipName]
        schemaVersion   = 1
        version         = $AppVersion
        publishedAt     = [DateTimeOffset]::UtcNow.ToString('yyyy-MM-ddTHH:mm:ssZ')
        minShellVersion = $ResolvedMinShell
        releasePageUrl  = "https://github.com/banbanzhige/zeqi/releases/tag/v$AppVersion"
        highlights      = @($HighlightList)
        mirrors         = @($MirrorList)
        components      = [ordered]@{
            bundle = [ordered]@{
                version        = $AppVersion
                kind           = 'zip-bundle'
                target         = '.'
                allowedEntries = @($BundleAllowedEntries)
                asset          = $BundleAssetName
                size           = $BundleSize
                sha256         = $BundleSha256
            }
        }
    }

    $ManifestObj['fullPackageUrl'] = if ($FullPackageUrl) { $FullPackageUrl } else {
        "https://github.com/banbanzhige/zeqi/releases/download/v$AppVersion/$ZipName"
    }

    $ManifestPath = Join-Path $StagedUpdateDir 'update-manifest.json'
    $ManifestJson = ($ManifestObj | ConvertTo-Json -Depth 10) + "`n"
    [System.IO.File]::WriteAllText($ManifestPath, $ManifestJson, [System.Text.UTF8Encoding]::new($false))

    $ResolvedKeyPath = ''
    if (-not $SkipSign) {
        $ResolvedKeyPath = $SigningKeyPath
        if (-not $ResolvedKeyPath -and $env:ZEQI_UPDATE_SIGNING_KEY) { $ResolvedKeyPath = $env:ZEQI_UPDATE_SIGNING_KEY }
        if (-not $ResolvedKeyPath) {
            $KeyCandidates = @(
                (Join-Path (Split-Path -Parent $RepoRoot) '.zeqi-release-signing\zeqi-update-ed25519.pkcs8'),
                (Join-Path $env:USERPROFILE '.zeqi-release-signing\zeqi-update-ed25519.pkcs8')
            )
            foreach ($cand in $KeyCandidates) {
                if ($cand -and (Test-Path -LiteralPath $cand -PathType Leaf -ErrorAction SilentlyContinue)) {
                    $ResolvedKeyPath = $cand
                    break
                }
            }
        }
    }
    if ($ResolvedKeyPath) {
        if (-not (Test-Path -LiteralPath $ResolvedKeyPath -PathType Leaf -ErrorAction SilentlyContinue)) {
            throw '指定的签名私钥文件不存在，请检查 -SigningKeyPath 或 ZEQI_UPDATE_SIGNING_KEY'
        }
        $SigPath = Join-Path $StagedUpdateDir 'update-manifest.json.sig'
        $SignTool = Join-Path $RepoRoot 'scripts\SignUpdateManifest.java'
        & (Join-Path $JdkHome 'bin\java.exe') $SignTool sign $ResolvedKeyPath $ManifestPath $SigPath
        if ($LASTEXITCODE -ne 0) { throw '签名 update-manifest.json 失败' }
        & (Join-Path $JdkHome 'bin\java.exe') $SignTool verify $UpdatePublicKey $ManifestPath $SigPath
        if ($LASTEXITCODE -ne 0) { throw '自检 update-manifest.json.sig 签名失败（私钥与内置公钥不匹配）' }
        Write-Host "✓ 已签发并校验 update-manifest.json.sig" -ForegroundColor Green
        $SignedUpdateAssets = $true
    } elseif (-not $SkipSign) {
        throw '发布资产需要 Ed25519 私钥，可通过 -SigningKeyPath 或 ZEQI_UPDATE_SIGNING_KEY 指定'
    }

    $UpdateAssetsLeaf = if ($SignedUpdateAssets) { $ReleaseAssetsLeaf } else { "$ReleaseAssetsLeaf-unsigned" }
    $ReleaseUpdateDir = Resolve-PackageOutputPath (Join-Path $DistParent $UpdateAssetsLeaf) $ProjectDist
    Assert-NoReparsePoint $StagedUpdateDir -Tree
    foreach ($component in $ManifestObj.components.Values) {
        $asset = Join-Path $StagedUpdateDir $component.asset
        if ((Get-Item -LiteralPath $asset).Length -ne $component.size -or
            (Get-FileHash -LiteralPath $asset -Algorithm SHA256).Hash -ine $component.sha256) {
            throw "发布资产校验失败：$($component.asset)"
        }
    }
    Add-PackageOutput $Outputs $ReleaseUpdateDir $StagedUpdateDir
}

$ChecksumPath = Resolve-PackageOutputPath (Join-Path $DistParent $ChecksumName) $ProjectDist
$StagedChecksums = Join-Path $StageRoot $ChecksumName
Add-PackageOutput $Outputs $ChecksumPath $StagedChecksums

$LockPath = Resolve-PackageOutputPath (Join-Path $Staging 'publish.lock') $ProjectDist
$PublishLock = [IO.File]::Open($LockPath, 'OpenOrCreate', 'ReadWrite', 'None')
try {
    Assert-NoReparsePoint $StageRoot -Tree
    foreach ($destination in $Outputs.Keys) { Assert-NoReparsePoint $destination -Tree }
    if ($ReleaseUpdateDir) { Assert-OwnedUpdateAssets $ReleaseUpdateDir $SignedUpdateAssets }
    if ($IsFull -and -not $SignedUpdateAssets) {
        $existingSigned = Resolve-PackageOutputPath (Join-Path $DistParent $ReleaseAssetsLeaf) $ProjectDist
        if (Test-Path -LiteralPath $existingSigned) {
            throw '输出目录已包含发布资产。请为开发包选择单独的输出目录'
        }
    }
    if (Test-Path -LiteralPath $PackageDir) {
        $unexpected = Get-ChildItem -LiteralPath $PackageDir -Force |
            Where-Object { $_.Name -notin @('ZeQi.exe', 'LICENSE', 'NOTICE', 'THIRD_PARTY_NOTICES.md', 'app', 'runtime', 'data', '使用说明.txt') } |
            Select-Object -First 1
        $personalData = (Test-Path -LiteralPath (Join-Path $PackageDir 'data')) -and
            (Get-ChildItem -LiteralPath (Join-Path $PackageDir 'data') -Force | Select-Object -First 1)
        if (-not (Test-Path -LiteralPath (Join-Path $PackageDir 'ZeQi.exe') -PathType Leaf) -or
            -not (Test-Path -LiteralPath (Join-Path $PackageDir 'app\zeqi.jar') -PathType Leaf) -or
            $unexpected -or $personalData) {
            throw "输出路径包含当前打包无法替换的文件，请选择另一个输出目录：$PackageDir"
        }
    }
    foreach ($destination in $Outputs.Keys) {
        $sourceIsDir = Test-Path -LiteralPath $Outputs[$destination] -PathType Container
        if (-not $sourceIsDir -and (Test-Path -LiteralPath $destination -PathType Container)) {
            throw "发布文件路径已被目录占用：$destination"
        }
    }
    [IO.Directory]::CreateDirectory($DistParent) | Out-Null
    if ($EmitUpdateArtifacts -and (Get-CleanBuildCommit) -cne $GitCommit) {
        throw '发布产物校验期间 Git HEAD 已变化，请重新打包'
    }
    Write-PackageChecksums $ChecksumPath $StagedChecksums $Hashes ([bool]$KeepExistingChecksums)
    Publish-PackageOutputs $Outputs (Join-Path $StageRoot 'previous')
} finally {
    $PublishLock.Dispose()
}

Assert-NoReparsePoint $StageRoot -Tree
Remove-Item -LiteralPath $StageRoot -Recurse -Force
Write-Host "已发布便携包及校验清单：$PackageDir / $ChecksumPath" -ForegroundColor Green
