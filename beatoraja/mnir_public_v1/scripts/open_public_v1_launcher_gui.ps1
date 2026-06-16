param(
    [switch]$SelfTest,
    [string]$BatPath = '',
    [ValidateRange(1, 4)]
    [int]$Slot = 4,
    [switch]$CreateWrapperOnly
)

$ErrorActionPreference = 'Stop'

$script:Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$script:BeatorajaHome = (Resolve-Path (Join-Path $script:Root '..')).Path
$script:StatePath = Join-Path $script:Root 'state\public_launcher_config.json'
$script:AllowedClientsPath = Join-Path $script:Root 'public_v1_allowed_clients.json'
$script:AutoSaveLabels = @(
    '保存しない',
    'スコア更新時に保存',
    'スコア同点以上で保存',
    'ミスカウント更新時に保存',
    'ミスカウント同数以下で保存',
    '最大コンボ更新時に保存',
    '最大コンボ同数以上で保存',
    'クリアランプ更新時に保存',
    'クリアランプ同等以上で保存',
    'いずれか更新時に保存',
    '常時保存'
)

function Read-JsonFile([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return $null }
    Get-Content -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json
}

function Write-JsonFile($Value, [string]$Path) {
    $parent = Split-Path -Parent $Path
    if (-not (Test-Path -LiteralPath $parent)) {
        New-Item -ItemType Directory -Path $parent | Out-Null
    }
    $json = $Value | ConvertTo-Json -Depth 8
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

function Resolve-BundledJavaRuntime {
    $candidates = @(
        (Join-Path $script:BeatorajaHome 'jre\bin\java.exe'),
        (Join-Path $script:BeatorajaHome 'jdk\bin\java.exe')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) {
            return [System.IO.Path]::GetFullPath($candidate)
        }
    }
    ''
}

function Get-JavaVersionText([string]$JavaPath) {
    if (-not $JavaPath -or -not (Test-Path -LiteralPath $JavaPath)) { return '' }
    try {
        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $JavaPath
        $psi.Arguments = '-version'
        $psi.UseShellExecute = $false
        $psi.CreateNoWindow = $true
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $process = [System.Diagnostics.Process]::Start($psi)
        if (-not $process.WaitForExit(5000)) {
            try { $process.Kill() } catch {}
            return 'java -version timed out'
        }
        $parts = @(
            $process.StandardOutput.ReadToEnd(),
            $process.StandardError.ReadToEnd()
        ) | Where-Object { $_ }
        ($parts -join "`n").Trim()
    } catch {
        "java -version failed: $($_.Exception.Message)"
    }
}

function Get-JavaMajorVersion([string]$VersionText) {
    $match = [regex]::Match($VersionText, 'version\s+"(?<major>\d+)')
    if ($match.Success) { return [int]$match.Groups['major'].Value }
    $match = [regex]::Match($VersionText, '^(?:openjdk|java)\s+(?<major>\d+)')
    if ($match.Success) { return [int]$match.Groups['major'].Value }
    0
}

function Get-BundledJavaStatus {
    $javaPath = Resolve-BundledJavaRuntime
    if (-not $javaPath) {
        return [pscustomobject]@{
            IsSupported = $false
            JavaPath = ''
            VersionText = ''
            MajorVersion = 0
            Display = 'Java未検出'
            Failure = "clone再計算用の同梱Javaが見つかりません。公式配布版beatorajaに含まれるJava 21以上のjre/bin/java.exeを使用してください。"
        }
    }
    $versionText = Get-JavaVersionText $javaPath
    $major = Get-JavaMajorVersion $versionText
    if ($major -lt 21) {
        return [pscustomobject]@{
            IsSupported = $false
            JavaPath = $javaPath
            VersionText = $versionText
            MajorVersion = $major
            Display = "Java $major は非対応"
            Failure = "clone再計算にはJava 21以上が必要です。現在の同梱JavaはJava $major です。公式配布版beatorajaに含まれるJava 21以上のJREを使用してください。"
        }
    }
    [pscustomobject]@{
        IsSupported = $true
        JavaPath = $javaPath
        VersionText = $versionText
        MajorVersion = $major
        Display = "Java $major OK"
        Failure = ''
    }
}

function Resolve-Under([string]$PathText, [string]$Base) {
    if ([System.IO.Path]::IsPathRooted($PathText)) {
        return [System.IO.Path]::GetFullPath($PathText)
    }
    [System.IO.Path]::GetFullPath((Join-Path $Base $PathText))
}

function Get-AutoSaveLabel([int]$Code) {
    if ($Code -ge 0 -and $Code -lt $script:AutoSaveLabels.Count) {
        return $script:AutoSaveLabels[$Code]
    }
    "不明な設定($Code)"
}

function Get-ReplaySuffixLabel([int]$SlotNumber) {
    if ($SlotNumber -le 1) {
        return '*.brd'
    }
    "*_$($SlotNumber - 1).brd"
}

function Get-PlayerReplayConfig {
    $sysPath = Join-Path $script:BeatorajaHome 'config_sys.json'
    $playerName = 'player1'
    $playerPath = 'player'
    $errors = New-Object System.Collections.Generic.List[string]

    if (Test-Path -LiteralPath $sysPath) {
        try {
            $sys = Read-JsonFile $sysPath
            if ($sys.playername) { $playerName = [string]$sys.playername }
            if ($sys.playerpath) { $playerPath = [string]$sys.playerpath }
        } catch {
            $errors.Add("config_sys.jsonを読めません: $($_.Exception.Message)")
        }
    } else {
        $errors.Add("config_sys.jsonが見つかりません: $sysPath")
    }

    $playerRoot = Resolve-Under $playerPath $script:BeatorajaHome
    $playerConfigPath = Join-Path (Join-Path $playerRoot $playerName) 'config_player.json'
    $autosave = @(0, 0, 0, 0)

    if (Test-Path -LiteralPath $playerConfigPath) {
        try {
            $player = Read-JsonFile $playerConfigPath
            if ($player.autosavereplay) {
                $raw = @($player.autosavereplay)
                for ($i = 0; $i -lt 4; $i++) {
                    if ($i -lt $raw.Count) { $autosave[$i] = [int]$raw[$i] }
                }
            }
        } catch {
            $errors.Add("config_player.jsonを読めません: $($_.Exception.Message)")
        }
    } else {
        $errors.Add("config_player.jsonが見つかりません: $playerConfigPath")
    }

    $slots = @()
    for ($slotNumber = 1; $slotNumber -le 4; $slotNumber++) {
        $code = [int]$autosave[$slotNumber - 1]
        $slots += [pscustomobject]@{
            Slot = $slotNumber
            InternalIndex = $slotNumber - 1
            FilePattern = Get-ReplaySuffixLabel $slotNumber
            Code = $code
            Label = Get-AutoSaveLabel $code
            IsAlways = ($code -eq 10)
        }
    }

    [pscustomobject]@{
        SystemConfigPath = $sysPath
        PlayerName = $playerName
        PlayerPath = $playerPath
        PlayerRoot = $playerRoot
        PlayerConfigPath = $playerConfigPath
        ReplayDir = Join-Path (Join-Path $playerRoot $playerName) 'replay'
        Slots = $slots
        Errors = @($errors)
    }
}

function Get-ExecutableBatText([string]$Content) {
    $lines = $Content -split "`r?`n"
    $kept = foreach ($line in $lines) {
        $trimmed = $line.Trim()
        if (-not $trimmed) { continue }
        if ($trimmed -match '^(?i:rem)(\s|$)') { continue }
        if ($trimmed -match '^::') { continue }
        $line
    }
    ($kept -join "`n")
}

function Convert-ToSourceJarSpec([string]$JarPath) {
    $full = [System.IO.Path]::GetFullPath($JarPath)
    $homeRoot = [System.IO.Path]::GetFullPath($script:BeatorajaHome).TrimEnd('\') + '\'
    if ($full.StartsWith($homeRoot, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $full.Substring($homeRoot.Length)
    }
    $full
}

function Get-SourceJarPath([string]$SourceJar) {
    if (-not $SourceJar) { return '' }
    Resolve-Under $SourceJar $script:BeatorajaHome
}

function Expand-BatVariables([string]$Text, [hashtable]$Variables, [string]$BatDir) {
    if (-not $Text) { return '' }
    $expanded = $Text -replace '%~dp0', ($BatDir.TrimEnd('\') + '\')
    for ($pass = 0; $pass -lt 6; $pass++) {
        $before = $expanded
        foreach ($key in @($Variables.Keys)) {
            $expanded = $expanded.Replace("%$key%", [string]$Variables[$key])
        }
        if ($expanded -eq $before) { break }
    }
    $expanded
}

function Resolve-JarCandidate([string]$JarText, [string]$CurrentDir, [string]$BatDir) {
    if (-not $JarText) { return $null }
    $trimmed = $JarText.Trim().Trim('"')
    if (-not $trimmed) { return $null }
    if ([System.IO.Path]::IsPathRooted($trimmed)) {
        return [System.IO.Path]::GetFullPath($trimmed)
    }
    $base = if ($CurrentDir) { $CurrentDir } else { $BatDir }
    [System.IO.Path]::GetFullPath((Join-Path $base $trimmed))
}

function Get-BatJarCandidates([string]$Path, [string]$Content) {
    if (-not (Test-Path -LiteralPath $Path)) { return @() }
    $batDir = Split-Path -Parent ([System.IO.Path]::GetFullPath($Path))
    $currentDir = $batDir
    $variables = @{
        CD = $currentDir
    }
    $lines = (Get-ExecutableBatText $Content) -split "`n"
    $candidates = @()

    foreach ($line in $lines) {
        $trimmed = $line.Trim()
        if (-not $trimmed) { continue }

        $forSet = [regex]::Match($trimmed, '(?i)^\s*for\s+%%(?<loop>[A-Z])\s+in\s+\("(?<target>[^"]+)"\)\s+do\s+set\s+"?(?<var>[^=\s"]+)=%{2}~f[A-Z]"?\s*$')
        if ($forSet.Success) {
            $target = Expand-BatVariables $forSet.Groups['target'].Value $variables $batDir
            $targetPath = if ([System.IO.Path]::IsPathRooted($target)) {
                [System.IO.Path]::GetFullPath($target)
            } else {
                [System.IO.Path]::GetFullPath((Join-Path $currentDir $target))
            }
            $variables[$forSet.Groups['var'].Value] = $targetPath
            continue
        }

        $setMatch = [regex]::Match($trimmed, '(?i)^\s*set\s+"?(?<var>[^=\s"]+)=(?<value>[^"]*)"?\s*$')
        if ($setMatch.Success) {
            $variables[$setMatch.Groups['var'].Value] = Expand-BatVariables $setMatch.Groups['value'].Value $variables $batDir
            continue
        }

        $cdMatch = [regex]::Match($trimmed, '(?i)^\s*cd\s+(?:/d\s+)?(?<dir>.+?)\s*$')
        if ($cdMatch.Success) {
            $dirText = (Expand-BatVariables $cdMatch.Groups['dir'].Value $variables $batDir).Trim().Trim('"')
            if ($dirText) {
                if ([System.IO.Path]::IsPathRooted($dirText)) {
                    $currentDir = [System.IO.Path]::GetFullPath($dirText)
                } else {
                    $currentDir = [System.IO.Path]::GetFullPath((Join-Path $currentDir $dirText))
                }
                $variables['CD'] = $currentDir
            }
            continue
        }

        $expanded = Expand-BatVariables $line $variables $batDir
        $scanText = [regex]::Replace($expanded, '(?i)(^|[\s"])-javaagent[:=]"?[^"\s]+', ' ')
        foreach ($match in [regex]::Matches($scanText, '(?i)(?<jar>[^"\s;=]+\.jar)')) {
            $jarPath = Resolve-JarCandidate $match.Groups['jar'].Value $currentDir $batDir
            if ($jarPath -and (Test-Path -LiteralPath $jarPath)) {
                $sourceSpec = Convert-ToSourceJarSpec $jarPath
                if (-not @($candidates | Where-Object { $_.JarPath -ieq $jarPath }).Count) {
                    $candidates += [pscustomobject]@{
                        JarPath = $jarPath
                        SourceJar = $sourceSpec
                        Name = [System.IO.Path]::GetFileName($jarPath)
                    }
                }
            }
        }
    }
    @($candidates)
}

function Get-ClientHashAuthorization([string]$SourcePlayer, [string]$SourceJar) {
    $jarPath = Get-SourceJarPath $SourceJar
    if (-not $SourceJar) {
        return [pscustomobject]@{
            IsAuthorized = $false
            JarPath = $jarPath
            Sha256 = ''
            SourcePlayer = ''
            SourceJar = $SourceJar
            Display = ''
            Failure = '起動対象jarが認証されていません。'
        }
    }
    if (-not (Test-Path -LiteralPath $jarPath)) {
        return [pscustomobject]@{
            IsAuthorized = $false
            JarPath = $jarPath
            Sha256 = ''
            SourcePlayer = ''
            SourceJar = $SourceJar
            Display = ''
            Failure = "起動対象jarが見つかりません: $jarPath"
        }
    }
    if (-not (Test-Path -LiteralPath $script:AllowedClientsPath)) {
        return [pscustomobject]@{
            IsAuthorized = $false
            JarPath = $jarPath
            Sha256 = ''
            SourcePlayer = ''
            SourceJar = $SourceJar
            Display = ''
            Failure = "許可クライアントmanifestが見つかりません: $script:AllowedClientsPath"
        }
    }

    $sha256 = Get-Sha256Hex $jarPath
    $manifest = Read-JsonFile $script:AllowedClientsPath
    $hashEntries = @($manifest.clients | Where-Object { [string]$_.sha256 -eq $sha256 })
    $entries = if ($SourcePlayer) {
        @($hashEntries | Where-Object { [string]$_.source_player -eq $SourcePlayer })
    } else {
        @($hashEntries)
    }
    $authorized = @($entries | Where-Object { $_.authorized -ne $false } | Select-Object -First 1)
    if ($authorized.Count -gt 0) {
        return [pscustomobject]@{
            IsAuthorized = $true
            JarPath = $jarPath
            Sha256 = $sha256
            SourcePlayer = [string]$authorized[0].source_player
            SourceJar = Convert-ToSourceJarSpec $jarPath
            Display = [string]$authorized[0].display
            Failure = ''
        }
    }

    $knownOther = @($hashEntries | Select-Object -First 1)
    $failure = if ($knownOther.Count -gt 0) {
        "jarのSHA256は既知ですが、公開1.0ではこの起動対象として許可されていません: $($knownOther[0].display)"
    } else {
        "jarのSHA256が公開1.0の許可リストにありません: $sha256"
    }
    [pscustomobject]@{
        IsAuthorized = $false
        JarPath = $jarPath
        Sha256 = $sha256
        SourcePlayer = ''
        SourceJar = Convert-ToSourceJarSpec $jarPath
        Display = ''
        Failure = $failure
    }
}

function Get-CloneEngineAuthorization {
    $jarPath = Join-Path $script:BeatorajaHome 'beatoraja.jar'
    if (-not (Test-Path -LiteralPath $jarPath)) {
        return [pscustomobject]@{
            IsAuthorized = $false
            JarPath = $jarPath
            Sha256 = ''
            Display = ''
            Failure = "oraja clone engine用のbeatoraja.jarが見つかりません。配布物には同梱していないため、beatorajaフォルダ直下にbeatoraja.jarを配置してください: $jarPath"
        }
    }
    if (-not (Test-Path -LiteralPath $script:AllowedClientsPath)) {
        return [pscustomobject]@{
            IsAuthorized = $false
            JarPath = $jarPath
            Sha256 = ''
            Display = ''
            Failure = "許可クライアントmanifestが見つかりません: $script:AllowedClientsPath"
        }
    }

    $sha256 = Get-Sha256Hex $jarPath
    $manifest = Read-JsonFile $script:AllowedClientsPath
    $engines = @($manifest.clone_engines | Where-Object {
        [string]$_.rule -eq 'oraja' -and
        [string]$_.sha256 -eq $sha256
    })
    $authorized = @($engines | Where-Object { $_.authorized -ne $false } | Select-Object -First 1)
    if ($authorized.Count -gt 0) {
        return [pscustomobject]@{
            IsAuthorized = $true
            JarPath = $jarPath
            Sha256 = $sha256
            Display = [string]$authorized[0].display
            Failure = ''
        }
    }

    $knownOther = @($manifest.clone_engines | Where-Object { [string]$_.sha256 -eq $sha256 } | Select-Object -First 1)
    $failure = if ($knownOther.Count -gt 0) {
        "beatoraja.jarのSHA256は既知ですが、oraja clone engineとして許可されていません: $($knownOther[0].display)"
    } else {
        "beatoraja.jarのSHA256が公開1.0の許可リストにありません: $sha256"
    }
    [pscustomObject]@{
        IsAuthorized = $false
        JarPath = $jarPath
        Sha256 = $sha256
        Display = ''
        Failure = $failure
    }
}

function Get-LaunchProfile([string]$Path) {
    $warnings = New-Object System.Collections.Generic.List[string]
    $sourcePlayer = ''
    $sourceJar = ''
    $display = '未認証'
    $isAuthorized = $false
    $authorizationFailure = ''

    $content = ''
    if (Test-Path -LiteralPath $Path) {
        try {
            $content = Get-Content -LiteralPath $Path -Raw -Encoding Default
        } catch {
            $warnings.Add("batの内容を読めません: $($_.Exception.Message)")
        }
    } else {
        $warnings.Add("batが見つかりません")
    }

    $executableText = Get-ExecutableBatText $content
    $haystack = $executableText.ToLowerInvariant()
    $jarCandidates = @(Get-BatJarCandidates $Path $content)
    $candidateAuth = @($jarCandidates | ForEach-Object {
        $auth = Get-ClientHashAuthorization '' $_.SourceJar
        [pscustomobject]@{
            Candidate = $_
            Auth = $auth
        }
    })
    $authorized = @($candidateAuth | Where-Object { $_.Auth.IsAuthorized })

    if ($authorized.Count -eq 1) {
        $hashAuth = $authorized[0].Auth
        $sourcePlayer = $hashAuth.SourcePlayer
        $sourceJar = $hashAuth.SourceJar
        $display = $hashAuth.Display
        $isAuthorized = $true
    } elseif ($authorized.Count -gt 1) {
        $authorizationFailure = "起動bat内に公開1.0で許可済みの本体jarが複数見つかりました。起動対象を1つだけにしてください。"
    } elseif ($jarCandidates.Count -gt 0) {
        $authorizationFailure = "起動bat内のjar候補がSHA256許可リストに一致しません。IR管理者側の許可hashと照合してください。"
    } else {
        $authorizationFailure = "起動batから本体jar候補を抽出できません。"
    }

    if ($haystack -match '(^|[\s"])-javaagent[:=]') {
        $authorizationFailure = "選択したbatにjavaagent記述があります。公開1.0ではagent付きbatを起動しません。agent無しのLR2oraja/EndlessDream起動batを指定してください。"
        $isAuthorized = $false
    }
    if (-not $isAuthorized -and $authorizationFailure) {
        $warnings.Add($authorizationFailure)
    }

    [pscustomobject]@{
        SourcePlayer = $sourcePlayer
        SourceJar = $sourceJar
        Display = $display
        IsAuthorized = $isAuthorized
        AuthorizationFailure = $authorizationFailure
        Authorization = if ($isAuthorized) { "authorized_public_v1_$sourcePlayer" } else { 'unauthorized_public_v1_launcher' }
        DetectedJars = @($jarCandidates | ForEach-Object { $_.SourceJar })
        DetectedJarHashes = @($candidateAuth | ForEach-Object { $_.Auth.Sha256 } | Where-Object { $_ })
        Warnings = @($warnings)
    }
}

function Assert-RequiredFiles([string]$SourcePlayer, [string]$SourceJar) {
    if (-not $SourceJar) {
        throw "起動対象jarが認証されていません。"
    }
    $required = @(
        (Join-Path $script:Root 'workers\watch_replay_slot4.ps1'),
        (Join-Path $script:Root 'workers\run_public_v1_oraja_clone_worker.ps1'),
        (Join-Path $script:Root 'scripts\run_public_v1_session.ps1'),
        (Join-Path $script:Root 'runners\oraja-headless-fast-preflight.jar')
    )
    foreach ($path in $required) {
        if (-not (Test-Path -LiteralPath $path)) {
            throw "必要ファイルが見つかりません: $path"
        }
    }

    $cloneEngine = Get-CloneEngineAuthorization
    if (-not $cloneEngine.IsAuthorized) {
        throw $cloneEngine.Failure
    }
    $javaStatus = Get-BundledJavaStatus
    if (-not $javaStatus.IsSupported) {
        throw $javaStatus.Failure
    }

    $hashAuth = Get-ClientHashAuthorization $SourcePlayer $SourceJar
    if (-not $hashAuth.IsAuthorized) {
        throw $hashAuth.Failure
    }
    $hashAuth
}

function New-TemporaryLaunchBat([string]$OriginalBat, [int]$SlotNumber, [string]$SourcePlayer, [string]$SourceJar, [string]$SourceJarSha256) {
    $tempDir = Join-Path $script:Root 'temp'
    if (-not (Test-Path -LiteralPath $tempDir)) {
        New-Item -ItemType Directory -Path $tempDir | Out-Null
    }
    $timestamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
    $wrapper = Join-Path $tempDir "mnir_public_v1_launch_slot${SlotNumber}_${timestamp}.bat"
    $sessionScript = Join-Path $script:Root 'scripts\run_public_v1_session.ps1'
    $lines = @(
        '@echo off',
        'setlocal EnableExtensions',
        "set ""MNIR_DIR=$script:Root""",
        "set ""BEATORAJA_HOME=$script:BeatorajaHome""",
        "set ""ORIGINAL_BAT=$OriginalBat""",
        "set ""SOURCE_PLAYER=$SourcePlayer""",
        "set ""SOURCE_JAR=$SourceJar""",
        "set ""SOURCE_JAR_SHA256=$SourceJarSha256""",
        "set ""REPLAY_SLOT=$SlotNumber""",
        'echo [INFO] MNIR public-v1 temporary launcher.',
        'echo [INFO] Original bat is not modified.',
        'echo [INFO] Replay slot %REPLAY_SLOT%',
        "powershell -NoProfile -ExecutionPolicy Bypass -File ""$sessionScript"" -Root ""%MNIR_DIR%"" -BeatorajaHome ""%BEATORAJA_HOME%"" -OriginalBat ""%ORIGINAL_BAT%"" -Slot %REPLAY_SLOT% -SourcePlayer ""%SOURCE_PLAYER%"" -SourceJar ""%SOURCE_JAR%"" -SourceJarSha256 ""%SOURCE_JAR_SHA256%""",
        'set "EXITCODE=%ERRORLEVEL%"',
        'endlocal & exit /b %EXITCODE%'
    )
    $text = ($lines -join "`r`n") + "`r`n"
    [System.IO.File]::WriteAllText($wrapper, $text, [System.Text.Encoding]::Default)
    $wrapper
}

function Read-LauncherConfig {
    $config = Read-JsonFile $script:StatePath
    if (-not $config) {
        [pscustomobject]@{ bat_path = ''; slot = 4 }
    } else {
        $config
    }
}

function Save-LauncherConfig([string]$Path, [int]$SlotNumber) {
    Write-JsonFile ([pscustomobject]@{
        bat_path = $Path
        slot = $SlotNumber
        updated_at = (Get-Date).ToString('o')
    }) $script:StatePath
}

function Start-MnirPublicLaunch([string]$Path, [int]$SlotNumber) {
    if (-not (Test-Path -LiteralPath $Path)) {
        throw "batが見つかりません: $Path"
    }
    $profile = Get-LaunchProfile $Path
    if (-not $profile.IsAuthorized) {
        throw $profile.AuthorizationFailure
    }
    $hashAuth = Assert-RequiredFiles $profile.SourcePlayer $profile.SourceJar
    $wrapper = New-TemporaryLaunchBat $Path $SlotNumber $profile.SourcePlayer $profile.SourceJar $hashAuth.Sha256
    Save-LauncherConfig $Path $SlotNumber
    Start-Process -FilePath $wrapper -WorkingDirectory (Split-Path -Parent $Path)
    [pscustomobject]@{ Wrapper = $wrapper; Profile = $profile }
}

if ($SelfTest) {
    $info = Get-PlayerReplayConfig
    Write-Host "Root=$script:Root"
    Write-Host "BeatorajaHome=$script:BeatorajaHome"
    Write-Host "Player=$($info.PlayerName)"
    Write-Host "PlayerConfig=$($info.PlayerConfigPath)"
    foreach ($slotInfo in $info.Slots) {
        Write-Host ("Slot {0}: code={1} label={2} pattern={3}" -f $slotInfo.Slot, $slotInfo.Code, $slotInfo.Label, $slotInfo.FilePattern)
    }
    foreach ($err in $info.Errors) {
        Write-Host "[WARN] $err"
    }
    $javaStatus = Get-BundledJavaStatus
    Write-Host "CloneJavaPath=$($javaStatus.JavaPath)"
    Write-Host "CloneJavaSupported=$($javaStatus.IsSupported)"
    Write-Host "CloneJavaMajor=$($javaStatus.MajorVersion)"
    if ($javaStatus.VersionText) { Write-Host "CloneJavaVersion=$($javaStatus.VersionText -replace '`r?`n', ' / ')" }
    if ($javaStatus.Failure) { Write-Host "[WARN] $($javaStatus.Failure)" }
    $cloneEngine = Get-CloneEngineAuthorization
    Write-Host "CloneEngineJar=$($cloneEngine.JarPath)"
    Write-Host "CloneEngineAuthorized=$($cloneEngine.IsAuthorized)"
    if ($cloneEngine.Sha256) { Write-Host "CloneEngineSHA256=$($cloneEngine.Sha256)" }
    if ($cloneEngine.Display) { Write-Host "CloneEngineAuth=$($cloneEngine.Display)" }
    if ($cloneEngine.Failure) { Write-Host "[WARN] $($cloneEngine.Failure)" }
    if ($BatPath) {
        $profile = Get-LaunchProfile $BatPath
        Write-Host "Detected=$($profile.Display) Authorized=$($profile.IsAuthorized) SourcePlayer=$($profile.SourcePlayer) SourceJar=$($profile.SourceJar)"
        if ($profile.DetectedJars.Count -gt 0) {
            Write-Host "DetectedJars=$($profile.DetectedJars -join ',')"
        }
        foreach ($warn in $profile.Warnings) { Write-Host "[WARN] $warn" }
        if ($profile.IsAuthorized) {
            $hashAuth = Assert-RequiredFiles $profile.SourcePlayer $profile.SourceJar
            Write-Host "JarPath=$($hashAuth.JarPath)"
            Write-Host "JarSHA256=$($hashAuth.Sha256)"
            Write-Host "HashAuth=$($hashAuth.Display)"
        }
        if ($CreateWrapperOnly -and $profile.IsAuthorized) {
            $hashAuth = Get-ClientHashAuthorization $profile.SourcePlayer $profile.SourceJar
            $wrapper = New-TemporaryLaunchBat $BatPath $Slot $profile.SourcePlayer $profile.SourceJar $hashAuth.Sha256
            Write-Host "Wrapper=$wrapper"
        }
    }
    exit 0
}

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
[System.Windows.Forms.Application]::EnableVisualStyles()

$font = New-Object System.Drawing.Font('Meiryo UI', 9)
$form = New-Object System.Windows.Forms.Form
$form.Text = 'MNIR public-v1 launcher'
$form.Font = $font
$form.StartPosition = 'CenterScreen'
$form.FormBorderStyle = 'FixedDialog'
$form.MaximizeBox = $false
$form.MinimizeBox = $true
$form.ClientSize = New-Object System.Drawing.Size(760, 690)

function New-Label([string]$Text, [int]$X, [int]$Y, [int]$W, [int]$H = 22) {
    $label = New-Object System.Windows.Forms.Label
    $label.Text = $Text
    $label.Location = New-Object System.Drawing.Point($X, $Y)
    $label.Size = New-Object System.Drawing.Size($W, $H)
    $label
}

$title = New-Label '公開1.0 起動パネル' 16 14 300 28
$title.Font = New-Object System.Drawing.Font('Meiryo UI', 13, [System.Drawing.FontStyle]::Bold)
$form.Controls.Add($title)

$desc = New-Label '普段使うLR2oraja起動batを選び、選択したリプレイスロットからbeatoraja/oraja cloneリザルトだけを生成します。' 16 45 720 22
$form.Controls.Add($desc)

$form.Controls.Add((New-Label '起動bat' 16 82 80))
$txtBat = New-Object System.Windows.Forms.TextBox
$txtBat.Location = New-Object System.Drawing.Point(96, 80)
$txtBat.Size = New-Object System.Drawing.Size(520, 24)
$form.Controls.Add($txtBat)

$btnBrowse = New-Object System.Windows.Forms.Button
$btnBrowse.Text = '参照...'
$btnBrowse.Location = New-Object System.Drawing.Point(626, 78)
$btnBrowse.Size = New-Object System.Drawing.Size(84, 28)
$form.Controls.Add($btnBrowse)

$form.Controls.Add((New-Label '読み取るリプレイスロット' 16 122 170))
$cmbSlot = New-Object System.Windows.Forms.ComboBox
$cmbSlot.DropDownStyle = 'DropDownList'
$cmbSlot.Location = New-Object System.Drawing.Point(190, 119)
$cmbSlot.Size = New-Object System.Drawing.Size(140, 24)
[void]$cmbSlot.Items.Add('スロット 1')
[void]$cmbSlot.Items.Add('スロット 2')
[void]$cmbSlot.Items.Add('スロット 3')
[void]$cmbSlot.Items.Add('スロット 4')
$form.Controls.Add($cmbSlot)

$form.Controls.Add((New-Label '検出した起動対象' 360 122 120))
$txtDetected = New-Object System.Windows.Forms.TextBox
$txtDetected.Location = New-Object System.Drawing.Point(482, 119)
$txtDetected.Size = New-Object System.Drawing.Size(228, 24)
$txtDetected.ReadOnly = $true
$form.Controls.Add($txtDetected)

$form.Controls.Add((New-Label 'clone再計算Java' 16 160 150))
$txtCloneJava = New-Object System.Windows.Forms.TextBox
$txtCloneJava.Location = New-Object System.Drawing.Point(166, 157)
$txtCloneJava.Size = New-Object System.Drawing.Size(450, 24)
$txtCloneJava.ReadOnly = $true
$form.Controls.Add($txtCloneJava)

$lblCloneJava = New-Label '' 16 188 720 34
$form.Controls.Add($lblCloneJava)

$form.Controls.Add((New-Label 'oraja clone engine' 16 226 150))
$txtCloneEngine = New-Object System.Windows.Forms.TextBox
$txtCloneEngine.Location = New-Object System.Drawing.Point(166, 223)
$txtCloneEngine.Size = New-Object System.Drawing.Size(450, 24)
$txtCloneEngine.ReadOnly = $true
$form.Controls.Add($txtCloneEngine)

$btnOpenHome = New-Object System.Windows.Forms.Button
$btnOpenHome.Text = '配置先を開く'
$btnOpenHome.Location = New-Object System.Drawing.Point(626, 221)
$btnOpenHome.Size = New-Object System.Drawing.Size(110, 28)
$form.Controls.Add($btnOpenHome)

$lblCloneEngine = New-Label '' 16 254 720 36
$form.Controls.Add($lblCloneEngine)

$lblConfig = New-Label '' 16 294 720 42
$form.Controls.Add($lblConfig)

$grid = New-Object System.Windows.Forms.DataGridView
$grid.Location = New-Object System.Drawing.Point(16, 340)
$grid.Size = New-Object System.Drawing.Size(720, 142)
$grid.ReadOnly = $true
$grid.AllowUserToAddRows = $false
$grid.AllowUserToDeleteRows = $false
$grid.AllowUserToResizeRows = $false
$grid.AllowUserToResizeColumns = $false
$grid.RowHeadersVisible = $false
$grid.SelectionMode = 'FullRowSelect'
$grid.MultiSelect = $false
$grid.ColumnHeadersHeightSizeMode = 'DisableResizing'
$grid.AutoSizeColumnsMode = 'None'
[void]$grid.Columns.Add('slot', 'GUIスロット')
[void]$grid.Columns.Add('internal', '内部')
[void]$grid.Columns.Add('pattern', '対象ファイル')
[void]$grid.Columns.Add('setting', '本体設定')
[void]$grid.Columns.Add('status', '確認')
$grid.Columns['slot'].Width = 95
$grid.Columns['internal'].Width = 90
$grid.Columns['pattern'].Width = 110
$grid.Columns['setting'].Width = 245
$grid.Columns['status'].Width = 175
$form.Controls.Add($grid)

$btnRefresh = New-Object System.Windows.Forms.Button
$btnRefresh.Text = '設定再読み込み'
$btnRefresh.Location = New-Object System.Drawing.Point(16, 496)
$btnRefresh.Size = New-Object System.Drawing.Size(130, 30)
$form.Controls.Add($btnRefresh)

$btnRun = New-Object System.Windows.Forms.Button
$btnRun.Text = 'Run'
$btnRun.Location = New-Object System.Drawing.Point(626, 496)
$btnRun.Size = New-Object System.Drawing.Size(110, 30)
$btnRun.Font = New-Object System.Drawing.Font('Meiryo UI', 10, [System.Drawing.FontStyle]::Bold)
$form.Controls.Add($btnRun)

$txtLog = New-Object System.Windows.Forms.TextBox
$txtLog.Location = New-Object System.Drawing.Point(16, 540)
$txtLog.Size = New-Object System.Drawing.Size(720, 130)
$txtLog.Multiline = $true
$txtLog.ScrollBars = 'Vertical'
$txtLog.ReadOnly = $true
$form.Controls.Add($txtLog)

function Append-Log([string]$Message) {
    $txtLog.AppendText(("{0} {1}" -f (Get-Date -Format 'HH:mm:ss'), $Message) + [Environment]::NewLine)
}

function Get-SelectedSlot {
    if ($cmbSlot.SelectedIndex -lt 0) { return 4 }
    $cmbSlot.SelectedIndex + 1
}

$script:UiLaunchOk = $false
$script:UiCloneEngineOk = $false
$script:UiJavaOk = $false

function Update-RunButtonState {
    $btnRun.Enabled = ($script:UiLaunchOk -and $script:UiCloneEngineOk -and $script:UiJavaOk)
}

function Update-JavaView {
    $javaStatus = Get-BundledJavaStatus
    $script:UiJavaOk = [bool]$javaStatus.IsSupported
    if ($javaStatus.IsSupported) {
        $txtCloneJava.Text = "認証OK: $($javaStatus.Display)"
        $txtCloneJava.BackColor = [System.Drawing.Color]::Honeydew
        $lblCloneJava.Text = "path: $($javaStatus.JavaPath)`r`n$($javaStatus.VersionText -replace '`r?`n', ' / ')"
    } else {
        $txtCloneJava.Text = $javaStatus.Display
        $txtCloneJava.BackColor = [System.Drawing.Color]::MistyRose
        $lblCloneJava.Text = $javaStatus.Failure
    }
    Update-RunButtonState
}

function Update-CloneEngineView {
    $cloneEngine = Get-CloneEngineAuthorization
    $script:UiCloneEngineOk = [bool]$cloneEngine.IsAuthorized
    if ($cloneEngine.IsAuthorized) {
        $txtCloneEngine.Text = "認証OK: $($cloneEngine.Display)"
        $txtCloneEngine.BackColor = [System.Drawing.Color]::Honeydew
        $lblCloneEngine.Text = "path: $($cloneEngine.JarPath)`r`nSHA256: $($cloneEngine.Sha256)"
    } else {
        $txtCloneEngine.Text = 'beatoraja.jar 要確認'
        $txtCloneEngine.BackColor = [System.Drawing.Color]::MistyRose
        $lblCloneEngine.Text = $cloneEngine.Failure
    }
    Update-RunButtonState
}

function Update-LaunchProfileView {
    $path = $txtBat.Text.Trim()
    if (-not $path) {
        $txtDetected.Text = ''
        $txtDetected.BackColor = [System.Drawing.SystemColors]::Control
        $script:UiLaunchOk = $false
        Update-RunButtonState
        return
    }
    $profile = Get-LaunchProfile $path
    if ($profile.IsAuthorized) {
        $hashAuth = Get-ClientHashAuthorization $profile.SourcePlayer $profile.SourceJar
        if ($hashAuth.IsAuthorized) {
            $txtDetected.Text = "認証OK: $($hashAuth.Display)"
            $txtDetected.BackColor = [System.Drawing.Color]::Honeydew
            $script:UiLaunchOk = $true
        } else {
            $txtDetected.Text = "SHA256未認証"
            $txtDetected.BackColor = [System.Drawing.Color]::MistyRose
            $script:UiLaunchOk = $false
        }
    } else {
        $txtDetected.Text = "未認証: $($profile.Display)"
        $txtDetected.BackColor = [System.Drawing.Color]::MistyRose
        $script:UiLaunchOk = $false
    }
    Update-RunButtonState
}

function Refresh-ConfigView {
    $info = Get-PlayerReplayConfig
    $selectedSlot = Get-SelectedSlot
    $lblConfig.Text = "player: $($info.PlayerName)    replay: $($info.ReplayDir)`r`nconfig: $($info.PlayerConfigPath)"
    $grid.Rows.Clear()
    foreach ($slotInfo in $info.Slots) {
        $status = if ($slotInfo.IsAlways) { '常時保存 OK' } elseif ($slotInfo.Code -eq 0) { '保存されません' } else { '更新しないプレイは未取得' }
        $row = $grid.Rows.Add("スロット $($slotInfo.Slot)", "index $($slotInfo.InternalIndex)", $slotInfo.FilePattern, "$($slotInfo.Code): $($slotInfo.Label)", $status)
        if ($slotInfo.Slot -eq $selectedSlot) {
            $grid.Rows[$row].DefaultCellStyle.BackColor = if ($slotInfo.IsAlways) { [System.Drawing.Color]::Honeydew } else { [System.Drawing.Color]::MistyRose }
            $grid.Rows[$row].Selected = $true
        }
    }
    foreach ($err in $info.Errors) {
        Append-Log "[WARN] $err"
    }
    Update-JavaView
    Update-CloneEngineView
    Update-LaunchProfileView
}

$config = Read-LauncherConfig
if ($config.bat_path) { $txtBat.Text = [string]$config.bat_path }
$initialSlot = 4
if ($config.slot -ge 1 -and $config.slot -le 4) { $initialSlot = [int]$config.slot }
$cmbSlot.SelectedIndex = $initialSlot - 1

$btnBrowse.Add_Click({
    $dialog = New-Object System.Windows.Forms.OpenFileDialog
    $dialog.Title = 'LR2orajaの起動batを選択'
    $dialog.Filter = 'BAT/CMD (*.bat;*.cmd)|*.bat;*.cmd|すべてのファイル (*.*)|*.*'
    $dialog.InitialDirectory = $script:BeatorajaHome
    if ($txtBat.Text -and (Test-Path -LiteralPath $txtBat.Text)) {
        $dialog.FileName = $txtBat.Text
    }
    if ($dialog.ShowDialog($form) -eq [System.Windows.Forms.DialogResult]::OK) {
        $txtBat.Text = $dialog.FileName
        Update-LaunchProfileView
        Append-Log "起動batを選択しました: $($dialog.FileName)"
    }
})

$btnOpenHome.Add_Click({
    if (Test-Path -LiteralPath $script:BeatorajaHome) {
        Start-Process -FilePath explorer.exe -ArgumentList "`"$script:BeatorajaHome`""
    }
})

$cmbSlot.Add_SelectedIndexChanged({
    Refresh-ConfigView
})

$btnRefresh.Add_Click({
    Refresh-ConfigView
    Append-Log '本体設定を再読み込みしました。'
})

$txtBat.Add_TextChanged({
    Update-LaunchProfileView
})

$btnRun.Add_Click({
    try {
        $path = $txtBat.Text.Trim()
        $slotNumber = Get-SelectedSlot
        if (-not $path) { throw '起動batを指定してください。' }
        if (-not (Test-Path -LiteralPath $path)) { throw "batが見つかりません: $path" }

        $profile = Get-LaunchProfile $path
        if (-not $profile.IsAuthorized) {
            throw $profile.AuthorizationFailure
        }
        $cloneEngine = Get-CloneEngineAuthorization
        if (-not $cloneEngine.IsAuthorized) {
            throw $cloneEngine.Failure
        }
        $javaStatus = Get-BundledJavaStatus
        if (-not $javaStatus.IsSupported) {
            throw $javaStatus.Failure
        }
        $info = Get-PlayerReplayConfig
        $slotInfo = $info.Slots | Where-Object { $_.Slot -eq $slotNumber } | Select-Object -First 1
        $warnings = @()
        $warnings += @($profile.Warnings)
        if ($slotInfo -and -not $slotInfo.IsAlways) {
            $warnings += "選択スロット$slotNumberは「常時保存」ではありません。更新時保存系では、更新しなかったプレイのcloneリザルトを作れません。"
        }
        if ($warnings.Count -gt 0) {
            $message = ($warnings -join [Environment]::NewLine) + [Environment]::NewLine + [Environment]::NewLine + 'このまま起動しますか？'
            $answer = [System.Windows.Forms.MessageBox]::Show($form, $message, '確認', [System.Windows.Forms.MessageBoxButtons]::OKCancel, [System.Windows.Forms.MessageBoxIcon]::Warning)
            if ($answer -ne [System.Windows.Forms.DialogResult]::OK) { return }
        }

        $result = Start-MnirPublicLaunch $path $slotNumber
        Append-Log "一時batを作成しました: $($result.Wrapper)"
        Append-Log "起動しました: $($result.Profile.Display) / スロット $slotNumber"
    } catch {
        Append-Log "[ERROR] $($_.Exception.Message)"
        [System.Windows.Forms.MessageBox]::Show($form, $_.Exception.Message, '起動できません', [System.Windows.Forms.MessageBoxButtons]::OK, [System.Windows.Forms.MessageBoxIcon]::Error) | Out-Null
    }
})

Refresh-ConfigView
Append-Log '公開1.0起動パネルを開きました。'
[void][System.Windows.Forms.Application]::Run($form)
