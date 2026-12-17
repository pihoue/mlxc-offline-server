param(
    [string]$Bind = "0.0.0.0",
    [string]$AdvertiseHost = "10.0.2.2",
    [int]$LoginPort = 17810,
    [int]$NoticePort = 17610,
    [int]$LobbyPort = 18080,
    [switch]$Rebuild
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$projectRoot = Split-Path -Parent $root

# In the full project layout the canonical build output lives in <project-root>\build\server.
# Standalone clones keep using <repo>\dist.
if ((Test-Path (Join-Path $projectRoot "unpacked")) -or (Test-Path (Join-Path $projectRoot "tools\proto_enums.json"))) {
    $jarPath = Join-Path $projectRoot "build\server\neko-server.jar"
} else {
    $jarPath = Join-Path $root "dist\neko-server.jar"
}

if ($Rebuild -or -not (Test-Path $jarPath)) {
    & (Join-Path $root "build.ps1")
}

& java -jar $jarPath `
    --bind $Bind `
    --advertise-host $AdvertiseHost `
    --login-port $LoginPort `
    --notice-port $NoticePort `
    --lobby-port $LobbyPort `
    --project-root $projectRoot
