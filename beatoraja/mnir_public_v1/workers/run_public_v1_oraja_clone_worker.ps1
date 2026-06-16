param(
    [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path,
    [string]$BeatorajaHome = '',
    [string]$ReplayFile = '',
    [int]$Slot = 4,
    [string]$SourcePlayer = 'lr2oraja',
    [string]$SourceJar = 'lr2oraja.jar',
    [string]$SourceJarSha256 = '',
    [string]$SourceJarHashAuthority = '',
    [string]$TargetJar = '',
    [int]$MaxElapsedMs = 10000,
    [int64]$DriverTickUs = 8333
)

$ErrorActionPreference = 'Stop'
if (Get-Variable -Name PSNativeCommandUseErrorActionPreference -ErrorAction SilentlyContinue) {
    $PSNativeCommandUseErrorActionPreference = $false
}

function Read-JsonFile([string]$Path) {
    if (-not $Path -or -not (Test-Path -LiteralPath $Path)) {
        throw "JSON file not found: $Path"
    }
    Get-Content -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json
}

function Write-JsonFile($Value, [string]$Path, [int]$Depth = 32) {
    $parent = Split-Path -Parent $Path
    if (-not (Test-Path -LiteralPath $parent)) {
        New-Item -ItemType Directory -Path $parent | Out-Null
    }
    $json = $Value | ConvertTo-Json -Depth $Depth
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, (($json -join [Environment]::NewLine) + [Environment]::NewLine), $utf8NoBom)
}

function Write-Utf8TextFile([string[]]$Lines, [string]$Path) {
    $parent = Split-Path -Parent $Path
    if (-not (Test-Path -LiteralPath $parent)) {
        New-Item -ItemType Directory -Path $parent | Out-Null
    }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, (($Lines -join [Environment]::NewLine) + [Environment]::NewLine), $utf8NoBom)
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

function Resolve-BundledJavaRuntime([string]$HomePath) {
    $candidates = @(
        (Join-Path $HomePath 'jre\bin\java.exe'),
        (Join-Path $HomePath 'jdk\bin\java.exe')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) {
            return [System.IO.Path]::GetFullPath($candidate)
        }
    }
    throw "bundled java.exe not found. public-v1 does not use PATH Java; place/use a beatoraja folder with jre\bin\java.exe or jdk\bin\java.exe: $HomePath"
}

function Get-JavaVersionText([string]$JavaPath) {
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

function Get-ClassMajorVersionFromJar([string]$JarPath, [string]$ClassEntry) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [System.IO.Compression.ZipFile]::OpenRead($JarPath)
    try {
        $entry = $archive.GetEntry($ClassEntry)
        if (-not $entry) { throw "class entry not found in jar: $ClassEntry" }
        $stream = $entry.Open()
        try {
            $header = New-Object byte[] 8
            $read = $stream.Read($header, 0, $header.Length)
            if ($read -lt 8) { throw "class entry is too short: $ClassEntry" }
            (($header[6] -shl 8) -bor $header[7])
        } finally {
            $stream.Dispose()
        }
    } finally {
        $archive.Dispose()
    }
}

function Get-NowUnixMs {
    [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
}

function Safe-File([string]$Value) {
    if (-not $Value) { return 'unknown' }
    $Value -replace '[^0-9A-Za-z_.-]', '_'
}

function Convert-JsonFromMixedOutput([string]$Text) {
    $start = $Text.IndexOf('{')
    $end = $Text.LastIndexOf('}')
    if ($start -lt 0 -or $end -lt $start) {
        throw "Command did not return JSON: $Text"
    }
    $Text.Substring($start, $end - $start + 1) | ConvertFrom-Json
}

function Invoke-CapturedProcess([string]$FilePath, [string[]]$ArgumentList, [string]$StdoutPath, [string]$StderrPath) {
    foreach ($path in @($StdoutPath, $StderrPath)) {
        if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path -Force }
    }
    $process = Start-Process -FilePath $FilePath -ArgumentList $ArgumentList -Wait -PassThru -WindowStyle Hidden -RedirectStandardOutput $StdoutPath -RedirectStandardError $StderrPath
    [pscustomobject]@{
        ExitCode = $process.ExitCode
        Stdout = if (Test-Path -LiteralPath $StdoutPath) { Get-Content -LiteralPath $StdoutPath -Raw } else { '' }
        Stderr = if (Test-Path -LiteralPath $StderrPath) { Get-Content -LiteralPath $StderrPath -Raw } else { '' }
    }
}

function Get-HomeRelativePath([string]$PathText, [string]$HomePath) {
    $full = [System.IO.Path]::GetFullPath($PathText)
    $homeRoot = [System.IO.Path]::GetFullPath($HomePath).TrimEnd('\') + '\'
    if ($full.StartsWith($homeRoot, [System.StringComparison]::OrdinalIgnoreCase)) {
        return $full.Substring($homeRoot.Length)
    }
    $full
}

function Convert-ToLocalDateText($RequestJson, $PayloadCreatedAt) {
    $rawReplayDate = $null
    if ($RequestJson -and $RequestJson.PSObject.Properties['replay_date']) {
        $rawReplayDate = $RequestJson.replay_date
    }

    if ($null -ne $rawReplayDate -and [string]$rawReplayDate -ne '') {
        try {
            $unix = [int64]$rawReplayDate
            $dto = if ($unix -gt 100000000000) {
                [DateTimeOffset]::FromUnixTimeMilliseconds($unix)
            } else {
                [DateTimeOffset]::FromUnixTimeSeconds($unix)
            }
            return $dto.ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss')
        } catch {
        }
    }

    if ($RequestJson -and $RequestJson.PSObject.Properties['created_at'] -and [string]$RequestJson.created_at) {
        try {
            return ([DateTimeOffset]::Parse([string]$RequestJson.created_at)).ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss')
        } catch {
        }
    }

    try {
        return ([DateTimeOffset]::Parse([string]$PayloadCreatedAt)).ToLocalTime().ToString('yyyy-MM-dd HH:mm:ss')
    } catch {
        return [string]$PayloadCreatedAt
    }
}

function Format-GaugePercent($Value) {
    if ($null -eq $Value -or [string]$Value -eq '') { return 'n/a' }
    try {
        return ('{0:0.00000}%' -f [double]$Value)
    } catch {
        return [string]$Value
    }
}

function Get-GaugeLine($GaugeValues, [int]$Type, [string]$Label) {
    $entry = @($GaugeValues | Where-Object { [int]$_.type -eq $Type } | Select-Object -First 1)
    if ($entry.Count -eq 0) {
        return "  ${Label}: n/a"
    }
    $clearName = [string]$entry[0].clear_name
    if ($clearName) {
        return "  ${Label}: $(Format-GaugePercent $entry[0].value) ($clearName)"
    }
    "  ${Label}: $(Format-GaugePercent $entry[0].value)"
}

function Get-JudgeLine($JudgeCounts, [string]$Key, [string]$Label) {
    $prop = $JudgeCounts.PSObject.Properties[$Key]
    if (-not $prop) {
        return "  ${Label}: n/a"
    }
    $value = $prop.Value
    $total = if ($value.PSObject.Properties['total']) { $value.total } else { 0 }
    $early = if ($value.PSObject.Properties['early']) { $value.early } else { 0 }
    $late = if ($value.PSObject.Properties['late']) { $value.late } else { 0 }
    "  ${Label}: $total (FAST $early / SLOW $late)"
}

function Write-HumanSummaryFile($Payload, $RequestJson, [string]$Path) {
    $lines = @(
        'MNIR public-v1 oraja clone summary',
        'This is not an actual oraja play result.',
        '',
        "play_datetime: $(Convert-ToLocalDateText $RequestJson $Payload.created_at)",
        "title: $($Payload.chart.title)",
        "source_player: $($Payload.source_player)",
        "replay_slot: $($Payload.replay_slot)",
        "trace_id: $($Payload.trace_id)",
        '',
        'gauges:',
        (Get-GaugeLine $Payload.gauge.gauge_values 1 'EASY'),
        (Get-GaugeLine $Payload.gauge.gauge_values 2 'NORMAL'),
        (Get-GaugeLine $Payload.gauge.gauge_values 3 'HARD'),
        (Get-GaugeLine $Payload.gauge.gauge_values 4 'EXHARD'),
        '',
        "exscore: $($Payload.result.exscore)",
        '',
        'judges:',
        (Get-JudgeLine $Payload.result.judge_counts 'pg' 'PGREAT'),
        (Get-JudgeLine $Payload.result.judge_counts 'gr' 'GREAT'),
        (Get-JudgeLine $Payload.result.judge_counts 'gd' 'GOOD'),
        (Get-JudgeLine $Payload.result.judge_counts 'bd' 'BAD'),
        (Get-JudgeLine $Payload.result.judge_counts 'pr' 'POOR'),
        (Get-JudgeLine $Payload.result.judge_counts 'ms' 'E.POOR')
    )
    Write-Utf8TextFile $lines $Path
}

function Get-CloneEngineAuthorization([string]$RootPath, [string]$TargetJarPath) {
    $manifestPath = Join-Path $RootPath 'public_v1_allowed_clients.json'
    if (-not (Test-Path -LiteralPath $manifestPath)) {
        throw "allowed client manifest not found: $manifestPath"
    }
    if (-not (Test-Path -LiteralPath $TargetJarPath)) {
        throw "oraja clone engine beatoraja.jar not found. The public package does not include beatoraja.jar; place beatoraja.jar in the beatoraja folder: $TargetJarPath"
    }
    $sha256 = Get-Sha256Hex $TargetJarPath
    $manifest = Read-JsonFile $manifestPath
    $entry = @($manifest.clone_engines | Where-Object {
        [string]$_.rule -eq 'oraja' -and
        [string]$_.sha256 -eq $sha256 -and
        $_.authorized -ne $false
    } | Select-Object -First 1)
    if ($entry.Count -eq 0) {
        throw "oraja clone engine beatoraja.jar sha256 is not authorized: $sha256"
    }
    [pscustomobject]@{
        sha256 = $sha256
        authority = [string]$entry[0].display
    }
}

function Get-LatestProbeResult([string]$ResultsDir, [string]$TraceId) {
    $safeTrace = Safe-File $TraceId
    $latest = Get-ChildItem -LiteralPath $ResultsDir -Filter "worker_result_oraja_native_replay_driver_probe_${safeTrace}_*.json" -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if (-not $latest) {
        throw "No native replay driver result found for trace_id=$TraceId in $ResultsDir"
    }
    $latest.FullName
}

function Update-RecordIndex($Record, [string]$RecordPath, [string]$IndexPath) {
    $entries = @()
    if (Test-Path -LiteralPath $IndexPath) {
        $existing = Read-JsonFile $IndexPath
        $entries = @($existing.entries | Where-Object { [string]$_.record_file -ne $RecordPath })
    }
    $entry = [pscustomobject][ordered]@{
        created_at = $Record.created_at
        trace_id = $Record.trace_id
        source_player = $Record.source_player
        rule = $Record.rule
        title = $Record.chart.title
        sha256 = $Record.chart.sha256
        exscore = $Record.result.exscore
        clear = $Record.result.clear
        clear_name = $Record.result.clear_name
        minbp = $Record.result.minbp
        maxcombo = $Record.result.maxcombo
        actual_play_result = $Record.actual_play_result
        clone_player_result = $Record.clone_player_result
        publication_eligible = $Record.publication_eligible
        record_file = $RecordPath
        human_summary_file = $Record.human_summary_file
    }
    $entries = @($entry) + @($entries)
    $entries = @($entries | Sort-Object { [string]$_.created_at } -Descending | Select-Object -First 500)
    $index = [ordered]@{
        schema_version = 'mnir_public_v1.clone_record_index.v1'
        updated_at = (Get-Date).ToString('o')
        record_count = $entries.Count
        entries = $entries
    }
    Write-JsonFile $index $IndexPath
}

$Root = (Resolve-Path $Root).Path
if (-not $BeatorajaHome) {
    $BeatorajaHome = (Resolve-Path (Join-Path $Root '..')).Path
}
if (-not $TargetJar) {
    $TargetJar = Join-Path $BeatorajaHome 'beatoraja.jar'
}

$Runner = Join-Path $Root 'runners\oraja-headless-fast-preflight.jar'
$Java = Resolve-BundledJavaRuntime $BeatorajaHome

if (-not (Test-Path -LiteralPath $Runner)) { throw "runner jar not found: $Runner" }
$cloneEngineAuth = Get-CloneEngineAuthorization $Root $TargetJar
$cloneEngineJar = Get-HomeRelativePath $TargetJar $BeatorajaHome

foreach ($dir in @('logs', 'replays', 'requests', 'results', 'payloads', 'queue', 'records', 'summaries')) {
    $path = Join-Path $Root $dir
    if (-not (Test-Path -LiteralPath $path)) { New-Item -ItemType Directory -Path $path | Out-Null }
}

$javaVersionText = Get-JavaVersionText $Java
$javaMajorVersion = Get-JavaMajorVersion $javaVersionText
$runnerClassMajorVersion = Get-ClassMajorVersionFromJar $Runner 'org/oraja/headlessprobe/ReplaySlotRequestExporter.class'
if ($javaMajorVersion -gt 0) {
    $maxClassMajorVersion = $javaMajorVersion + 44
    if ($runnerClassMajorVersion -gt $maxClassMajorVersion) {
        throw "runner jar class version $runnerClassMajorVersion is newer than bundled Java major $javaMajorVersion supports. Use the Java 21 public-v1 runner jar or a matching beatoraja bundled JRE."
    }
}
$runtime = [ordered]@{
    java_path = $Java
    java_version = $javaVersionText
    java_major_version = $javaMajorVersion
    runner_class_major_version = $runnerClassMajorVersion
    java_source = 'beatoraja_home_bundled_java_only'
}

$overallStart = Get-NowUnixMs
$cp = "$Runner;$TargetJar"
$exportArgs = @(
    '-cp', $cp,
    'org.oraja.headlessprobe.ReplaySlotRequestExporter',
    '--root', $Root,
    '--beatoraja-home', $BeatorajaHome,
    '--slot', $Slot,
    '--source-player', $SourcePlayer,
    '--source-jar', $SourceJar
)
if ($ReplayFile) {
    $exportArgs += @('--replay-file', (Resolve-Path -LiteralPath $ReplayFile).Path)
}

$exportErr = Join-Path $Root 'logs\last_export_stderr.log'
$exportOut = Join-Path $Root 'logs\last_export_stdout.log'
$exportRun = Invoke-CapturedProcess $Java $exportArgs $exportOut $exportErr
if ($exportRun.ExitCode -ne 0) {
    throw "Replay slot export failed: $($exportRun.Stdout) $($exportRun.Stderr)"
}
$export = Convert-JsonFromMixedOutput $exportRun.Stdout
$Request = [string]$export.request_file
$requestJson = Read-JsonFile $Request

$driverArgs = @(
    '-cp', $cp,
    'org.oraja.headlessprobe.OrajaNativeShellProbe',
    '--root', $Root,
    '--request', $Request,
    '--beatoraja-home', $BeatorajaHome,
    '--target-jar', $TargetJar,
    '--target-jar-role', 'public_v1_oraja_clone_from_lr2oraja_slot4',
    '--drive', 'true',
    '--driver-tick-us', $DriverTickUs,
    '--driver-use-captured-ticks', 'false',
    '--force-rule-set', 'beatoraja'
)
$driverErr = Join-Path $Root 'logs\last_driver_stderr.log'
$driverOut = Join-Path $Root 'logs\last_driver_stdout.log'
$driverRun = Invoke-CapturedProcess $Java $driverArgs $driverOut $driverErr
if ($driverRun.ExitCode -ne 0) {
    throw "Native replay driver failed: $($driverRun.Stdout) $($driverRun.Stderr)"
}

$resultsDir = Join-Path $Root 'results'
$probePath = Get-LatestProbeResult $resultsDir ([string]$requestJson.trace_id)
$probe = Read-JsonFile $probePath
$failures = @($probe.failures)
if ([string]$probe.runner_status -ne 'native_replay_driver_ready') {
    throw "Native replay driver did not become ready: $($probe.runner_status)"
}
if ($failures.Count -gt 0) {
    throw "Native replay driver contains failures: $($failures -join '; ')"
}
if ([int]$probe.elapsed_ms -gt $MaxElapsedMs) {
    throw "Native replay driver elapsed_ms=$($probe.elapsed_ms) exceeds $MaxElapsedMs"
}

$driver = $probe.native_replay_driver
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
$safeTrace = Safe-File ([string]$requestJson.trace_id)
$payloadPath = Join-Path $Root "payloads\ir_payload_oraja_${safeTrace}_$stamp.json"
$queuePath = Join-Path $Root "queue\ir_queue_oraja_${safeTrace}_$stamp.json"
$recordPath = Join-Path $Root "records\clone_player_record_oraja_${safeTrace}_$stamp.json"
$indexPath = Join-Path $Root 'records\clone_player_record_index.json'
$aggregatePath = Join-Path $Root "results\public_v1_oraja_clone_${safeTrace}_$stamp.json"
$dispatchPath = Join-Path $Root "results\ir_dispatch_oraja_${safeTrace}_$stamp.json"
$summaryPath = Join-Path $Root "summaries\clone_summary_oraja_${safeTrace}_$stamp.txt"

$resultAuthority = 'native_beatoraja_engine_batch_validated_replay_slot'
$namespace = "oraja_clone_from_$SourcePlayer".ToLowerInvariant()
$result = [ordered]@{
    notes = $driver.notes
    passnotes = $driver.passnotes
    exscore = $driver.exscore
    maxcombo = $driver.maxcombo
    minbp = $driver.minbp
    clear = $driver.clear
    clear_name = $driver.clear_name
    gauge = $driver.gauge
    selected_gauge_type = $driver.selected_gauge_type
    gauge_value = $driver.gauge_value
    judge_counts = $driver.judge_counts
}

$common = [ordered]@{
    rule = 'oraja'
    target_ir = 'oraja'
    source_player = $SourcePlayer
    source_player_jar = $SourceJar
    source_player_jar_sha256 = $SourceJarSha256
    source_player_jar_hash_authority = $SourceJarHashAuthority
    source_player_jar_hash_verified = [bool]$SourceJarSha256
    clone_engine_jar = $cloneEngineJar
    clone_engine_jar_sha256 = $cloneEngineAuth.sha256
    clone_engine_jar_hash_authority = $cloneEngineAuth.authority
    clone_engine_jar_hash_verified = $true
    actual_play_result = $false
    clone_player_result = $true
    generated_by_clone_player = $true
    clone_result_tier = 'official_rule_clone'
    clone_score_strength = 'official_rule_clone'
    reference_only = $false
    score_namespace = $namespace
    contamination_guard = 'must_not_overwrite_actual_play_scores'
    result_authority = $resultAuthority
    publication_eligible = $true
    source_actual_result_sender = "${SourcePlayer}_stock_ir_path"
    external_tool_actual_result_output = $false
    replay_slot = $Slot
    replay_file = $requestJson.replay_file
    replay_data_file = $requestJson.replay_data_file
    source_request = $Request
    source_probe_result = $probePath
    trace_id = $requestJson.trace_id
    replay_input_fingerprint = $requestJson.replay_input_fingerprint
    replay_pattern_fingerprint = $requestJson.replay_pattern_fingerprint
    human_summary_file = $summaryPath
    runtime = $runtime
}

$payload = [ordered]@{
    schema_version = 'mnir_public_v1.ir_payload.v1'
    created_at = (Get-Date).ToString('o')
    status = 'pending_ir_send'
    rule = $common.rule
    target_ir = $common.target_ir
    actual_play_result = $common.actual_play_result
    clone_player_result = $common.clone_player_result
    generated_by_clone_player = $common.generated_by_clone_player
    clone_result_tier = $common.clone_result_tier
    clone_score_strength = $common.clone_score_strength
    reference_only = $common.reference_only
    score_namespace = $common.score_namespace
    contamination_guard = $common.contamination_guard
    result_authority = $common.result_authority
    publication_eligible = $common.publication_eligible
    user_visible_result_label = "oraja clone result from $SourcePlayer input; not an actual oraja play"
    source_actual_result_sender = $common.source_actual_result_sender
    external_tool_actual_result_output = $false
    source_player = $SourcePlayer
    source_player_jar = $SourceJar
    source_player_jar_sha256 = $common.source_player_jar_sha256
    source_player_jar_hash_authority = $common.source_player_jar_hash_authority
    source_player_jar_hash_verified = $common.source_player_jar_hash_verified
    clone_engine_jar = $common.clone_engine_jar
    clone_engine_jar_sha256 = $common.clone_engine_jar_sha256
    clone_engine_jar_hash_authority = $common.clone_engine_jar_hash_authority
    clone_engine_jar_hash_verified = $common.clone_engine_jar_hash_verified
    trace_id = $common.trace_id
    source_request = $Request
    source_probe_result = $probePath
    replay_slot = $Slot
    replay_file = $common.replay_file
    replay_input_fingerprint = $common.replay_input_fingerprint
    replay_pattern_fingerprint = $common.replay_pattern_fingerprint
    human_summary_file = $common.human_summary_file
    chart = [ordered]@{
        sha256 = $probe.bms_model.sha256
        title = $probe.bms_model.title
        path = $probe.bms_model.path
        mode = $probe.bms_model.mode
        total_notes = $probe.bms_model.total_notes
    }
    result = $result
    gauge = [ordered]@{
        auto_shift = $driver.gauge_auto_shift
        bottom_shiftable_gauge = $driver.bottom_shiftable_gauge
        auto_shift_applied = $driver.gauge_auto_shift_applied
        selected_gauge_before_auto_shift = $driver.selected_gauge_before_auto_shift
        selected_gauge_type = $driver.selected_gauge_type
        gauge_value = $driver.gauge_value
        gauge_value_bits = $driver.gauge_value_bits
        gauge_values = $driver.gauge_values
        gauge_values_bits_csv = $driver.gauge_values_bits_csv
    }
    diagnostics = [ordered]@{
        runtime = $common.runtime
        replay_input_source = $probe.replay_input_source
        tick_source = $driver.tick_source
        driver_tick_us = $driver.driver_tick_us
        keylog_count = $driver.keylog_count
        replay_events_applied = $driver.replay_events_applied
        replay_events_after_capture_end = $driver.replay_events_after_capture_end
        invalid_key_events = $driver.invalid_key_events
        note_end = $driver.note_end
        unjudged_notes = $driver.unjudged_notes
        native_driver_elapsed_ms = $probe.elapsed_ms
        media_loaded = $driver.media_loaded
        gui_created = $driver.gui_created
    }
}
Write-HumanSummaryFile $payload $requestJson $summaryPath
Write-JsonFile $payload $payloadPath

$queue = [ordered]@{
    schema_version = 'mnir_public_v1.ir_queue_record.v1'
    created_at = (Get-Date).ToString('o')
    status = 'pending_ir_send'
    reason = 'target IR sender endpoint/auth is not configured in public-v1 candidate'
    rule = 'oraja'
    target_ir = 'oraja'
    source_payload = $payloadPath
    source_request = $Request
    trace_id = $common.trace_id
    actual_play_result = $false
    clone_player_result = $true
    publication_eligible = $true
    score_namespace = $namespace
    payload = $payload
}
Write-JsonFile $queue $queuePath

$dispatch = [ordered]@{
    schema_version = 'mnir_public_v1.ir_dispatch_result.v1'
    created_at = (Get-Date).ToString('o')
    status = 'queued_not_configured'
    send_attempted = $false
    rule = 'oraja'
    target_ir = 'oraja'
    source_payload = $payloadPath
    queue_file = $queuePath
    trace_id = $common.trace_id
    actual_play_result = $false
    clone_player_result = $true
    publication_eligible = $true
    score_namespace = $namespace
    next_required_step = 'IR owner implements or configures the clone-result sender'
}
Write-JsonFile $dispatch $dispatchPath

$record = [ordered]@{
    schema_version = 'mnir_public_v1.clone_player_record.v1'
    created_at = (Get-Date).ToString('o')
    rule = 'oraja'
    source_player = $SourcePlayer
    source_player_jar = $SourceJar
    source_player_jar_sha256 = $common.source_player_jar_sha256
    source_player_jar_hash_authority = $common.source_player_jar_hash_authority
    source_player_jar_hash_verified = $common.source_player_jar_hash_verified
    clone_engine_jar = $common.clone_engine_jar
    clone_engine_jar_sha256 = $common.clone_engine_jar_sha256
    clone_engine_jar_hash_authority = $common.clone_engine_jar_hash_authority
    clone_engine_jar_hash_verified = $common.clone_engine_jar_hash_verified
    actual_play_result = $false
    clone_player_result = $true
    publication_eligible = $true
    score_namespace = $namespace
    contamination_guard = 'must_not_overwrite_actual_play_scores'
    trace_id = $common.trace_id
    source_request = $Request
    source_probe_result = $probePath
    ir_payload_file = $payloadPath
    ir_queue_file = $queuePath
    human_summary_file = $summaryPath
    runtime = $common.runtime
    chart = $payload.chart
    result = $result
    gauge = $payload.gauge
    diagnostics = $payload.diagnostics
}
Write-JsonFile $record $recordPath
Update-RecordIndex $record $recordPath $indexPath

$elapsedMs = (Get-NowUnixMs) - $overallStart
$aggregate = [ordered]@{
    schema_version = 'mnir_public_v1.oraja_clone_run.v1'
    created_at = (Get-Date).ToString('o')
    status = 'ok'
    trace_id = $common.trace_id
    elapsed_ms = $elapsedMs
    deadline_ms = $MaxElapsedMs
    deadline_ok = ($elapsedMs -le $MaxElapsedMs)
    source_player = $SourcePlayer
    source_player_jar = $SourceJar
    source_player_jar_sha256 = $common.source_player_jar_sha256
    source_player_jar_hash_authority = $common.source_player_jar_hash_authority
    source_player_jar_hash_verified = $common.source_player_jar_hash_verified
    clone_engine_jar = $common.clone_engine_jar
    clone_engine_jar_sha256 = $common.clone_engine_jar_sha256
    clone_engine_jar_hash_authority = $common.clone_engine_jar_hash_authority
    clone_engine_jar_hash_verified = $common.clone_engine_jar_hash_verified
    source_actual_result_sender = $common.source_actual_result_sender
    external_tool_actual_result_output = $false
    outputs = [ordered]@{
        request_file = $Request
        probe_result_file = $probePath
        payload_file = $payloadPath
        queue_file = $queuePath
        dispatch_result_file = $dispatchPath
        clone_player_record_file = $recordPath
        clone_player_record_index_file = $indexPath
        human_summary_file = $summaryPath
    }
    result = $result
}
Write-JsonFile $aggregate $aggregatePath
$aggregate | ConvertTo-Json -Depth 16
