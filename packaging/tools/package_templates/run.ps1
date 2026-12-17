param(
    [string]$Bind = "0.0.0.0",
    [string]$AdvertiseHost = "10.0.2.2",
    [int]$LoginPort = 17810,
    [int]$NoticePort = 17610,
    [int]$LobbyPort = 18080
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$jar = Join-Path $PSScriptRoot "neko-server.jar"

& java -jar $jar `
    --bind $Bind `
    --advertise-host $AdvertiseHost `
    --login-port $LoginPort `
    --notice-port $NoticePort `
    --lobby-port $LobbyPort `
    --project-root $root
