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
$jarPath = Join-Path $root "dist\neko-server.jar"
$projectRoot = Split-Path -Parent $root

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
