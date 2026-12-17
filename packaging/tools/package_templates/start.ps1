param(
    [string]$AdvertiseHost = "10.0.2.2",
    [int]$LoginPort = 17810,
    [int]$NoticePort = 17610,
    [int]$LobbyPort = 18080,
    [ValidateSet("auto", "emulator", "usb")]
    [string]$ClientMode = "auto",
    [switch]$ServerOnly,
    [switch]$ReinstallClient,
    [string]$AdbPath = ""
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$jar = Join-Path $root "server\neko-server.jar"

Write-Host "=============================================="
Write-Host "  猫灵相册 · 离线一体包（本地研究 / 非商业）"
Write-Host "=============================================="

if (-not (Get-Command java -ErrorAction SilentlyContinue)) {
    Write-Host "[错误] 未找到 java，请先安装 JDK 21+ 并加入 PATH（已验证 JDK 25）。"
    exit 1
}
if (-not (Test-Path $jar)) {
    Write-Host "[错误] 缺少服务端文件: $jar"
    exit 1
}

function Test-Port([int]$port) {
    try {
        $c = New-Object System.Net.Sockets.TcpClient
        $iar = $c.BeginConnect("127.0.0.1", $port, $null, $null)
        $ok = $iar.AsyncWaitHandle.WaitOne(400, $false)
        if ($ok -and $c.Connected) { $c.Close(); return $true }
        $c.Close()
        return $false
    } catch { return $false }
}

if (Test-Port $LoginPort) {
    Write-Host "[服务端] 端口 $LoginPort 已在监听，视作服务端已运行，跳过启动。"
} else {
    Write-Host "[服务端] 正在启动（登录/配置 $LoginPort | 公告 $NoticePort | 大厅 TCP $LobbyPort）..."
    $argList = @(
        "-jar", "`"$jar`"",
        "--bind", "0.0.0.0",
        "--advertise-host", $AdvertiseHost,
        "--login-port", "$LoginPort",
        "--notice-port", "$NoticePort",
        "--lobby-port", "$LobbyPort",
        "--project-root", "`"$root`""
    )
    Start-Process -FilePath "java" -ArgumentList $argList -WorkingDirectory $root | Out-Null
    $ready = $false
    for ($i = 0; $i -lt 40; $i++) {
        Start-Sleep -Milliseconds 500
        if (Test-Port $LoginPort) { $ready = $true; break }
    }
    if (-not $ready) {
        Write-Host "[错误] 服务端启动超时。请手动运行 server\run.bat 查看日志。"
        exit 1
    }
    Write-Host "[服务端] 已就绪。管理面板: http://127.0.0.1:$LoginPort/admin"
}
Write-Host "[服务端] 存档目录: $(Join-Path $root 'saves')（首次启动为空，无预置账号）"
Write-Host "[服务端] 返回给客户端的大厅地址会跟随客户端实际访问的主机（模拟器 10.0.2.2 / 真机 USB 127.0.0.1）"

if ($ServerOnly) {
    Write-Host "[完成] 仅启动服务端模式。"
    exit 0
}

function Find-Adb {
    if ($AdbPath -and (Test-Path $AdbPath)) { return $AdbPath }
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        "C:\Program Files\Netease\MuMuPlayer-12.0\shell\adb.exe",
        "C:\Program Files\Netease\MuMuPlayer-9.0\shell\adb.exe",
        "C:\Program Files\MuMuPlayer-12.0\shell\adb.exe",
        "D:\Program Files\Netease\MuMuPlayer-12.0\shell\adb.exe",
        "D:\MuMuPlayer-12.0\shell\adb.exe",
        "E:\MuMuPlayer-12.0\shell\adb.exe"
    )
    foreach ($p in $candidates) { if (Test-Path $p) { return $p } }
    if ($env:ANDROID_HOME) {
        $p = Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"
        if (Test-Path $p) { return $p }
    }
    return $null
}

$adb = Find-Adb
if (-not $adb) {
    Write-Host "[客户端] 未找到 adb。服务端已可正常使用，请手动部署客户端："
    Write-Host "  - 模拟器：adb push client\local_override.lua /sdcard/Android/data/com.sevendoc.mlxc.aligames/files/local_override.lua"
    Write-Host "            adb install -r client\mlxc_local_debug.apk"
    Write-Host "  - 真机  ：adb reverse tcp:17810 tcp:17810 ; adb reverse tcp:17610 tcp:17610 ; adb reverse tcp:18080 tcp:18080"
    Write-Host "            adb install -r client\mlxc_local_debug_usb.apk"
    Write-Host "  - 启动  ：adb shell monkey -p com.sevendoc.mlxc.aligames -c android.intent.category.LAUNCHER 1"
    exit 0
}

Write-Host "[客户端] 使用 adb: $adb"
$devLines = @(& $adb devices 2>$null | Where-Object { $_ -match "\tdevice$" })
if ($devLines.Count -eq 0) {
    Write-Host "[客户端] 未检测到已连接的模拟器/真机。请先启动 MuMu 12（或连接真机并开启 USB 调试），再重新运行本脚本。"
    Write-Host "[提示] 服务端仍在运行，管理面板: http://127.0.0.1:$LoginPort/admin"
    exit 0
}
$serial = ($devLines[0] -split "\t")[0]
$adbBase = @("-s", $serial)
Write-Host "[客户端] 目标设备: $serial"

# Decide emulator (10.0.2.2) vs real device (USB + adb reverse + 127.0.0.1)
$model = "unknown"
if ($ClientMode -eq "emulator") {
    $isEmulator = $true
} elseif ($ClientMode -eq "usb") {
    $isEmulator = $false
} else {
    $qemu = (& $adb @adbBase shell getprop ro.kernel.qemu 2>$null | Out-String).Trim()
    $model = (& $adb @adbBase shell getprop ro.product.model 2>$null | Out-String).Trim()
    $isEmulator = ($qemu -eq "1") -or ($model -match "MuMu|Emulator|sdk_gphone|Android SDK built for")
}

if ($isEmulator) {
    $modeTag = "emulator"
    $apkPath = Join-Path $root "client\mlxc_local_debug.apk"
    Write-Host "[客户端] 检测到模拟器（型号: $model），使用 10.0.2.2 补丁客户端。"
} else {
    $modeTag = "usb"
    $apkPath = Join-Path $root "client\mlxc_local_debug_usb.apk"
    Write-Host "[客户端] 检测到真机（型号: $model），使用 127.0.0.1 + adb reverse 模式。"
    Write-Host "[客户端] 配置 adb reverse 端口转发（真机通过数据线/USB 调试连接本机）..."
    foreach ($port in @($LoginPort, $NoticePort, $LobbyPort)) {
        $revOut = (& $adb @adbBase reverse "tcp:$port" "tcp:$port" 2>&1 | Out-String).Trim()
        if ($LASTEXITCODE -ne 0) {
            Write-Host "[警告] adb reverse tcp:$port 失败: $revOut"
            Write-Host "       真机需要保持 USB 调试连接；若使用无线网络，请改用局域网 IP 重新生成 APK（见 README）。"
        }
    }
}

if (-not (Test-Path $apkPath)) {
    Write-Host "[错误] 缺少客户端 APK: $apkPath"
    exit 1
}

$markerPath = "/sdcard/Android/data/com.sevendoc.mlxc.aligames/files/.client_mode"
& $adb @adbBase shell mkdir -p /sdcard/Android/data/com.sevendoc.mlxc.aligames/files 2>$null | Out-Null
Write-Host "[客户端] 推送 local_override.lua ..."
& $adb @adbBase push (Join-Path $root "client\local_override.lua") /sdcard/Android/data/com.sevendoc.mlxc.aligames/files/local_override.lua | Out-Host

$installed = & $adb @adbBase shell pm path com.sevendoc.mlxc.aligames 2>$null
$currentMode = (& $adb @adbBase shell "cat $markerPath 2>/dev/null" 2>$null | Out-String).Trim()
if ($ReinstallClient -or -not $installed -or $currentMode -ne $modeTag) {
    Write-Host "[客户端] 安装补丁 APK: $([System.IO.Path]::GetFileName($apkPath))（约 2.2 GB，可能需要几分钟）..."
    & $adb @adbBase install -r $apkPath | Out-Host
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[错误] APK 安装失败。若设备已装过官方/其他签名版本，请先执行: adb uninstall com.sevendoc.mlxc.aligames 后重试。"
        exit 1
    }
    & $adb @adbBase shell "echo $modeTag > $markerPath" 2>$null | Out-Null
} else {
    Write-Host "[客户端] 已安装对应模式 ($modeTag) 的补丁客户端，跳过 APK 安装（需要重装请加 -ReinstallClient）。"
}

Write-Host "[客户端] 启动游戏 ..."
& $adb @adbBase shell monkey -p com.sevendoc.mlxc.aligames -c android.intent.category.LAUNCHER 1 | Out-Host

Write-Host ""
Write-Host "[完成] 游戏登录弹窗中输入账号名：首次点击「创建并登录」，之后点击「登录」。"
Write-Host "[提示] 管理面板: http://127.0.0.1:$LoginPort/admin（可查看/重置账号存档）"
if ($modeTag -eq "usb") {
    Write-Host "[提示] 真机模式依赖 adb reverse 转发：请保持数据线/USB 调试连接，不要拔线或重启 adb。"
}
