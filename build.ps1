param(
    [string]$BuildDir = ""
)

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$parent = Split-Path -Parent $root

# Single canonical build directory: in the full project layout all generated files go to
# <project-root>\build\ (here build\server\) so server-java\out / server-java\dist are never created.
# When this repository is cloned standalone, fall back to <repo>\dist.
if (-not $BuildDir) {
    if ((Test-Path (Join-Path $parent "unpacked")) -or (Test-Path (Join-Path $parent "tools\proto_enums.json"))) {
        $BuildDir = Join-Path $parent "build\server"
    } else {
        $BuildDir = Join-Path $root "dist"
    }
}
$outDir = Join-Path $BuildDir "classes"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
if (Test-Path $outDir) { Remove-Item -Recurse -Force $outDir; New-Item -ItemType Directory -Force -Path $outDir | Out-Null }

$sources = Get-ChildItem -Path (Join-Path $root "src") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }

Write-Host "[BUILD] Compiling $($sources.Count) Java files -> $outDir"
& javac --release 21 -encoding UTF-8 -d $outDir @sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$jarPath = Join-Path $BuildDir "neko-server.jar"
& jar --create --file $jarPath --main-class com.nekoalbum.server.Main -C $outDir .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "[BUILD] OK -> $jarPath"
