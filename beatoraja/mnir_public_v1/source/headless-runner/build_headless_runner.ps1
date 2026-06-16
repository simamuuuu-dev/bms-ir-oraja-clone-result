param(
    [string]$BeatorajaHome = 'D:\beatoraja',
    [string]$OutJar = ''
)

$ErrorActionPreference = 'Stop'

$addonRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
if (-not $OutJar) {
    $OutJar = Join-Path $addonRoot 'runners\oraja-headless-fast-preflight.jar'
}
$srcRoot = Join-Path $PSScriptRoot 'src\main\java'
$buildRoot = Join-Path $addonRoot 'build\headless-runner'
$classes = Join-Path $buildRoot 'classes'
$beatorajaJar = Join-Path $BeatorajaHome 'beatoraja.jar'
$javac = Join-Path $BeatorajaHome 'jdk\bin\javac.exe'
$jar = Join-Path $BeatorajaHome 'jdk\bin\jar.exe'

if (-not (Test-Path -LiteralPath $javac)) { $javac = 'javac' }
if (-not (Test-Path -LiteralPath $jar)) { $jar = 'jar' }
if (-not (Test-Path -LiteralPath $beatorajaJar)) { throw "beatoraja.jar not found: $beatorajaJar" }

if (Test-Path -LiteralPath $buildRoot) {
    Remove-Item -LiteralPath $buildRoot -Recurse -Force
}
New-Item -ItemType Directory -Path $classes | Out-Null
New-Item -ItemType Directory -Path (Split-Path -Parent $OutJar) -Force | Out-Null

$sources = @(Get-ChildItem -LiteralPath $srcRoot -Recurse -Filter '*.java' -File | ForEach-Object { $_.FullName })
if ($sources.Count -eq 0) { throw "No Java sources found in $srcRoot" }

$sourceList = Join-Path $buildRoot 'sources.txt'
$sources | Set-Content -LiteralPath $sourceList -Encoding ASCII

& $javac --release 21 -encoding UTF-8 -cp $beatorajaJar -d $classes "@$sourceList"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

if (Test-Path -LiteralPath $OutJar) {
    Remove-Item -LiteralPath $OutJar -Force
}
& $jar cfe $OutJar org.oraja.headlessprobe.ReplaySlotRequestExporter -C $classes .
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "[OK] Built headless preflight runner: $OutJar"
