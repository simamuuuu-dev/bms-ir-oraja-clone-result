param(
    [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path,
    [string]$BeatorajaHome = '',
    [string]$SourcePlayer = 'lr2oraja',
    [string]$SourceJar = 'lr2oraja.jar',
    [string]$SourceJarSha256 = '',
    [int]$Slot = 4,
    [int]$PollMs = 1000,
    [switch]$Once,
    [switch]$ProcessLatestOnStart
)

$ErrorActionPreference = 'Stop'

function Read-JsonFile([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return $null }
    Get-Content -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json
}

function Write-JsonFile($Value, [string]$Path) {
    $parent = Split-Path -Parent $Path
    if (-not (Test-Path -LiteralPath $parent)) {
        New-Item -ItemType Directory -Path $parent | Out-Null
    }
    $json = $Value | ConvertTo-Json -Depth 12
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, (($json -join [Environment]::NewLine) + [Environment]::NewLine), $utf8NoBom)
}

function Get-Sha256Hex([string]$Path) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    $stream = [System.IO.File]::OpenRead($Path)
    try {
        -join ($sha.ComputeHash($stream) | ForEach-Object { $_.ToString('x2') })
    } finally {
        $stream.Dispose()
        $sha.Dispose()
    }
}

function Resolve-Under([string]$PathText, [string]$Base) {
    if ([System.IO.Path]::IsPathRooted($PathText)) { return [IO.Path]::GetFullPath($PathText) }
    [IO.Path]::GetFullPath((Join-Path $Base $PathText))
}

function Get-ClientHashAuthorization([string]$RootPath, [string]$HomePath, [string]$Player, [string]$JarName) {
    $manifestPath = Join-Path $RootPath 'public_v1_allowed_clients.json'
    if (-not (Test-Path -LiteralPath $manifestPath)) {
        throw "allowed client manifest not found: $manifestPath"
    }
    $jarPath = Resolve-Under $JarName $HomePath
    if (-not (Test-Path -LiteralPath $jarPath)) {
        throw "source player jar not found: $jarPath"
    }
    $sha256 = Get-Sha256Hex $jarPath
    $manifest = Read-JsonFile $manifestPath
    $entry = @($manifest.clients | Where-Object {
        [string]$_.source_player -eq $Player -and
        [string]$_.sha256 -eq $sha256 -and
        $_.authorized -ne $false
    } | Select-Object -First 1)
    if ($entry.Count -eq 0) {
        throw "source player jar sha256 is not authorized for ${Player}: $sha256"
    }
    [pscustomobject]@{
        jar_path = $jarPath
        sha256 = $sha256
        authority = [string]$entry[0].display
    }
}

function Get-ReplayDir([string]$HomePath) {
    $sysPath = Join-Path $HomePath 'config_sys.json'
    $playerName = 'player1'
    $playerPath = 'player'
    if (Test-Path -LiteralPath $sysPath) {
        $sys = Get-Content -LiteralPath $sysPath -Raw -Encoding UTF8 | ConvertFrom-Json
        if ($sys.playername) { $playerName = [string]$sys.playername }
        if ($sys.playerpath) { $playerPath = [string]$sys.playerpath }
    }
    Join-Path (Resolve-Under $playerPath $HomePath) "$playerName\replay"
}

function Get-LatestReplay([string]$ReplayDir, [int]$SlotNumber) {
    if (-not (Test-Path -LiteralPath $ReplayDir)) { return $null }
    $suffix = if ($SlotNumber -le 1) { '.brd' } else { "_$($SlotNumber - 1).brd" }
    Get-ChildItem -LiteralPath $ReplayDir -File -Filter "*$suffix" -ErrorAction SilentlyContinue |
        Where-Object {
            if ($SlotNumber -le 1) {
                $_.Name -notmatch '_(1|2|3)\.brd$'
            } else {
                $true
            }
        } |
        Sort-Object LastWriteTimeUtc -Descending |
        Select-Object -First 1
}

function Wait-FileStable([string]$Path) {
    $previousLength = -1L
    $previousWrite = [datetime]::MinValue
    for ($i = 0; $i -lt 20; $i++) {
        if (-not (Test-Path -LiteralPath $Path)) {
            Start-Sleep -Milliseconds 250
            continue
        }
        $item = Get-Item -LiteralPath $Path
        if ($item.Length -eq $previousLength -and $item.LastWriteTimeUtc -eq $previousWrite) {
            return $true
        }
        $previousLength = $item.Length
        $previousWrite = $item.LastWriteTimeUtc
        Start-Sleep -Milliseconds 250
    }
    return $false
}

$Root = (Resolve-Path $Root).Path
if (-not $BeatorajaHome) {
    $BeatorajaHome = (Resolve-Path (Join-Path $Root '..')).Path
}

$hashAuth = Get-ClientHashAuthorization $Root $BeatorajaHome $SourcePlayer $SourceJar
if ($SourceJarSha256 -and $SourceJarSha256.ToLowerInvariant() -ne $hashAuth.sha256) {
    throw "source player jar sha256 mismatch: gui=$SourceJarSha256 actual=$($hashAuth.sha256)"
}
$SourceJarSha256 = $hashAuth.sha256

$stateDir = Join-Path $Root 'state'
if (-not (Test-Path -LiteralPath $stateDir)) { New-Item -ItemType Directory -Path $stateDir | Out-Null }
$statePath = Join-Path $stateDir "watch_slot${Slot}_${SourcePlayer}.json"
$worker = Join-Path $PSScriptRoot 'run_public_v1_oraja_clone_worker.ps1'
if (-not (Test-Path -LiteralPath $worker)) { throw "worker not found: $worker" }

$replayDir = Get-ReplayDir $BeatorajaHome
Write-Host "[INFO] Watching replay slot $Slot for $SourcePlayer."
Write-Host "[INFO] SourceJar=$SourceJar"
Write-Host "[INFO] SourceJarSHA256=$SourceJarSha256"
Write-Host "[INFO] SourceJarAuthority=$($hashAuth.authority)"
Write-Host "[INFO] ReplayDir=$replayDir"
Write-Host "[INFO] Root=$Root"

$state = Read-JsonFile $statePath
if (-not $state) {
    $state = [pscustomobject]@{ last_path = ''; last_write_utc = ''; initialized_at = (Get-Date).ToString('o') }
}

if (-not $ProcessLatestOnStart -and -not $state.last_path) {
    $latest = Get-LatestReplay $replayDir $Slot
    if ($latest) {
        $state.last_path = $latest.FullName
        $state.last_write_utc = $latest.LastWriteTimeUtc.ToString('o')
        Write-JsonFile $state $statePath
        Write-Host "[INFO] Initial latest replay is marked as already seen: $($latest.Name)"
    }
}

$forceFirstProcess = [bool]$ProcessLatestOnStart
do {
    $latest = Get-LatestReplay $replayDir $Slot
    if ($latest) {
        $writeUtc = $latest.LastWriteTimeUtc.ToString('o')
        $isNew = ($forceFirstProcess -or [string]$state.last_path -ne $latest.FullName -or [string]$state.last_write_utc -ne $writeUtc)
        if ($isNew) {
            Write-Host "[INFO] New slot $Slot replay detected: $($latest.FullName)"
            if (Wait-FileStable $latest.FullName) {
                try {
                    $text = (& powershell -NoProfile -ExecutionPolicy Bypass -File $worker -Root $Root -BeatorajaHome $BeatorajaHome -ReplayFile $latest.FullName -Slot $Slot -SourcePlayer $SourcePlayer -SourceJar $SourceJar -SourceJarSha256 $SourceJarSha256 -SourceJarHashAuthority $hashAuth.authority | Out-String)
                    if ($LASTEXITCODE -ne 0) {
                        throw "worker exited with code ${LASTEXITCODE}: $text"
                    }
                    Write-Host $text
                    $state | Add-Member -NotePropertyName last_path -NotePropertyValue $latest.FullName -Force
                    $state | Add-Member -NotePropertyName last_write_utc -NotePropertyValue $writeUtc -Force
                    $state | Add-Member -NotePropertyName last_processed_at -NotePropertyValue (Get-Date).ToString('o') -Force
                    Write-JsonFile $state $statePath
                } catch {
                    Write-Host "[ERROR] Failed to process replay: $($_.Exception.Message)" -ForegroundColor Red
                    if ($Once) { throw }
                }
            } else {
                Write-Host "[WARN] Replay file did not become stable yet: $($latest.FullName)"
            }
        }
    }
    $forceFirstProcess = $false
    if ($Once) { break }
    Start-Sleep -Milliseconds $PollMs
} while ($true)
