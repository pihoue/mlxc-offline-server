$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$outDir = Join-Path $root "out"
$distDir = Join-Path $root "dist"

New-Item -ItemType Directory -Force -Path $outDir, $distDir | Out-Null
$sources = Get-ChildItem -Path (Join-Path $root "src") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }

Write-Host "[BUILD] Compiling $($sources.Count) Java files..."
& javac --release 21 -encoding UTF-8 -d $outDir @sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$jarPath = Join-Path $distDir "neko-server.jar"
& jar --create --file $jarPath --main-class com.nekoalbum.server.Main -C $outDir .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "[BUILD] OK -> $jarPath"
