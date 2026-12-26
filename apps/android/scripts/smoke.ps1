<#
.SYNOPSIS
  Builds/installs the Android Worker debug APK and performs a basic launch smoke test.

.EXAMPLE
  .\apps\android\scripts\smoke.ps1 -Serial NN7DOJAUA6EQCAZD
#>
param(
    [string]$Serial = "",
    [string]$Apk = "",
    [switch]$SkipInstall,
    [switch]$AlreadyInstalled
)

$ErrorActionPreference = "Stop"

function Find-Adb {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        "$env:ANDROID_HOME\platform-tools\adb.exe",
        "$env:ANDROID_SDK_ROOT\platform-tools\adb.exe",
        "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
    )
    foreach ($path in $candidates) {
        if ($path -and (Test-Path $path)) { return $path }
    }
    throw "未找到 adb，请先安装 Android platform-tools 并配置 ANDROID_HOME。"
}

function Find-NativeDebugApk {
    $dir = Join-Path $PSScriptRoot "..\app\build\outputs\apk\debug"
    if (-not (Test-Path $dir)) { return $null }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    foreach ($file in Get-ChildItem $dir -Filter "*.apk" | Sort-Object LastWriteTime -Descending) {
        $zip = $null
        try {
            $zip = [System.IO.Compression.ZipFile]::OpenRead($file.FullName)
            if ($zip.Entries | Where-Object { $_.FullName -like "lib/arm64-v8a/libbicycle_worker_android.so" }) {
                return $file.FullName
            }
        } catch {
            # ignore unreadable/partial apk and keep looking
        } finally {
            if ($zip) { $zip.Dispose() }
        }
    }
    return $null
}

$adb = Find-Adb
$devices = & $adb devices
$connected = @($devices | Select-String -Pattern '^\S+\s+device$' | ForEach-Object { ($_ -split '\s+')[0] })
if (-not $Serial) {
    if ($connected.Count -eq 0) { throw "没有已连接的 Android 设备。" }
    $Serial = $connected[0]
}
if ($connected -notcontains $Serial) { throw "设备 $Serial 未连接或未授权调试。" }

if (-not $AlreadyInstalled -and -not $SkipInstall) {
    if (-not $Apk) { $Apk = Find-NativeDebugApk }
    if (-not $Apk -or -not (Test-Path $Apk)) {
        Write-Host "未找到含 Rust 原生库的 APK，开始构建完整 arm64 Debug APK..." -ForegroundColor Yellow
        $env:JAVA_HOME = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "C:\Program Files\Android\Android Studio\jbr" }
        & "$PSScriptRoot\..\gradlew.bat" -p apps/android :app:assembleDebug --console=plain
        if ($LASTEXITCODE -ne 0) { throw "APK 构建失败。" }
        $Apk = Find-NativeDebugApk
        if (-not $Apk) { throw "构建完成但未找到含 libbicycle_worker_android.so 的 APK。" }
    }
    Write-Host "安装 APK 到 $Serial : $Apk" -ForegroundColor Cyan
    & $adb -s $Serial install -r $Apk
    if ($LASTEXITCODE -ne 0) {
        throw "安装失败。若提示签名不一致，需要先确认是否卸载旧版并接受配对数据清除（公共模型目录会保留）。"
    }
}

Write-Host "启动 MainActivity 并检查崩溃日志..." -ForegroundColor Cyan
& $adb -s $Serial logcat -c
& $adb -s $Serial shell am force-stop dev.bicycle.app
& $adb -s $Serial shell am start -W -n dev.bicycle.app/.MainActivity | Out-Host
Start-Sleep -Seconds 2

$focus = & $adb -s $Serial shell dumpsys activity activities | Select-String -Pattern 'mResumedActivity|topResumedActivity' | Select-Object -First 3
if (-not ($focus -match 'dev\.bicycle\.app')) {
    throw "应用未进入前台，请手动检查设备屏幕。"
}

$crash = & $adb -s $Serial logcat -d -t 400 | Select-String -Pattern 'FATAL EXCEPTION|Process: dev\.bicycle\.app'
if ($crash) {
    $crash | Out-Host
    throw "检测到应用崩溃日志。"
}

$version = & $adb -s $Serial shell dumpsys package dev.bicycle.app | Select-String -Pattern 'versionName=' | Select-Object -First 1
Write-Host "冒烟通过：$version" -ForegroundColor Green
Write-Host ""
Write-Host "继续按 docs/android-smoke-test.md 手工确认：" -ForegroundColor Yellow
Write-Host "  1. 首次引导页：共享存储授权（必需）、通知、电池优化"
Write-Host "  2. 扫码配对 PC 路由端"
Write-Host "  3. 仓库下载/同步模型，暂停/继续/校验"
Write-Host "  4. 模型页切换默认模型、删除模型"
Write-Host "  5. 杀进程/重启后服务恢复与模型状态一致"
