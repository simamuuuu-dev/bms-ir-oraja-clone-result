param(
    [string]$Root,
    [string]$BeatorajaHome,
    [string]$OriginalBat,
    [ValidateRange(1, 4)]
    [int]$Slot = 4,
    [string]$SourcePlayer = 'lr2oraja',
    [string]$SourceJar = 'lr2oraja.jar',
    [string]$SourceJarSha256 = ''
)

$ErrorActionPreference = 'Stop'

function Resolve-FullPath([string]$PathText) {
    [System.IO.Path]::GetFullPath($PathText)
}

$Root = Resolve-FullPath $Root
$BeatorajaHome = Resolve-FullPath $BeatorajaHome
$OriginalBat = Resolve-FullPath $OriginalBat

$watcher = Join-Path $Root 'workers\watch_replay_slot4.ps1'
if (-not (Test-Path -LiteralPath $watcher)) {
    throw "watcher not found: $watcher"
}
if (-not (Test-Path -LiteralPath $OriginalBat)) {
    throw "original bat not found: $OriginalBat"
}
$originalBatText = Get-Content -LiteralPath $OriginalBat -Raw -Encoding Default
if ($originalBatText -match '(?im)(^|[\s"])-javaagent[:=]') {
    throw "public-v1 refuses to launch a bat containing -javaagent. Use an agent-free LR2oraja/EndlessDream launch bat."
}

foreach ($dir in 'logs', 'replays', 'requests', 'results', 'payloads', 'queue', 'records', 'state', 'temp') {
    $path = Join-Path $Root $dir
    if (-not (Test-Path -LiteralPath $path)) {
        New-Item -ItemType Directory -Path $path | Out-Null
    }
}

$logDir = Join-Path $Root 'logs'
$timestamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
$watchLog = Join-Path $logDir "public_v1_watch_slot${Slot}_${timestamp}.log"
$watchErr = Join-Path $logDir "public_v1_watch_slot${Slot}_${timestamp}.err.log"

$watchArgs = @(
    '-NoProfile',
    '-ExecutionPolicy', 'Bypass',
    '-File', $watcher,
    '-Root', $Root,
    '-BeatorajaHome', $BeatorajaHome,
    '-SourcePlayer', $SourcePlayer,
    '-SourceJar', $SourceJar,
    '-SourceJarSha256', $SourceJarSha256,
    '-Slot', ([string]$Slot)
)

Write-Host "[INFO] Starting MNIR public-v1 watcher."
Write-Host "[INFO] Slot=$Slot SourcePlayer=$SourcePlayer SourceJar=$SourceJar SourceJarSha256=$SourceJarSha256"
Write-Host "[INFO] WatchLog=$watchLog"
$watchProcess = Start-Process -FilePath 'powershell' -ArgumentList $watchArgs -WindowStyle Hidden -RedirectStandardOutput $watchLog -RedirectStandardError $watchErr -PassThru

try {
    $originalDir = Split-Path -Parent $OriginalBat
    Write-Host "[INFO] Launching original bat without modification."
    Write-Host "[INFO] OriginalBat=$OriginalBat"
    $gameProcess = Start-Process -FilePath $OriginalBat -WorkingDirectory $originalDir -Wait -PassThru
    exit $gameProcess.ExitCode
} finally {
    if ($watchProcess -and -not $watchProcess.HasExited) {
        Write-Host "[INFO] Stopping MNIR public-v1 watcher."
        Stop-Process -Id $watchProcess.Id -Force -ErrorAction SilentlyContinue
    }
}
