# See README.md in this directory for the gameplay preflight.
param(
    [Parameter(Mandatory)]
    [string]$PaperJar,
    [string]$MultiverseJar,
    [string]$WorldGuardJar,
    [string]$WorldEditJar,
    [string]$SleepSyncJar,
    [string]$SleepSyncConfig,
    [string]$ProbeConfig,
    [switch]$AcceptEula,
    [switch]$StrawBedsOnly,
    [switch]$InjectUnexpectedStrawMove,
    [string]$RustBedsJar,
    [string]$WorkRoot = [IO.Path]::GetTempPath(),
    [ValidateRange(1, 2147483647)]
    [int]$TimeoutSeconds = 180
)

$ErrorActionPreference = 'Stop'
if ($WorldGuardJar -or $WorldEditJar) {
    if (!$WorldGuardJar -or !$WorldEditJar -or $StrawBedsOnly -or $SleepSyncJar -or $MultiverseJar) {
        throw 'Run the WorldGuard checks separately with both -WorldGuardJar and -WorldEditJar.'
    }
}
if (!$AcceptEula) { throw 'Paper requires agreement to the Minecraft EULA. Pass -AcceptEula if you agree.' }
if ($InjectUnexpectedStrawMove -and (!$MultiverseJar -or $SleepSyncJar)) {
    throw '-InjectUnexpectedStrawMove requires -MultiverseJar and the Straw Bed contention checks.'
}

function Get-JarFile([string]$Path, [string]$Role) {
    if (!(Test-Path -LiteralPath $Path -PathType Leaf) -or [IO.Path]::GetExtension($Path) -ine '.jar') {
        throw "$Role JAR must be an existing .jar file. Path: $Path"
    }
    Get-Item -LiteralPath $Path
}

function Get-DescriptorField([string]$Descriptor, [string]$Field) {
    $entries = [regex]::Matches($Descriptor, "(?m)^${Field}:[ \t]*([^\r\n]*)")
    if ($entries.Count -ne 1) { throw "Expected exactly one '$Field' field in plugin.yml." }
    $scalar = [regex]::Match($entries[0].Groups[1].Value.Trim(),
        '^(?:''(?<value>[^'']+)''|"(?<value>[^"]+)"|(?<value>[^\s#''"]+))[ \t]*(?:#.*)?$')
    if (!$scalar.Success) { throw "Invalid '$Field' field in plugin.yml." }
    $scalar.Groups['value'].Value
}

function Assert-RustBedsJar([string]$Path, [string]$Version, [string]$ApiVersion) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead($Path)
    try {
        $descriptors = @($archive.Entries | Where-Object FullName -CEQ 'plugin.yml')
        if ($descriptors.Count -ne 1) { throw 'Expected exactly one root plugin.yml.' }
        $reader = [IO.StreamReader]::new($descriptors[0].Open())
        try {
            $descriptor = $reader.ReadToEnd()
        } finally {
            $reader.Dispose()
        }
        $fields = [ordered]@{
            name = 'RustBeds'
            version = $Version
            main = 'me.happy.rustbeds.RustBeds'
            'api-version' = $ApiVersion
        }
        foreach ($field in $fields.Keys) {
            $actual = Get-DescriptorField $descriptor $field
            if ($actual -cne $fields[$field]) {
                throw "Expected plugin.yml ${field} '$($fields[$field])', found '$actual'."
            }
        }
        foreach ($entry in @('me/happy/rustbeds/RustBeds.class', 'me/happy/rustbeds/metrics/bstats/bukkit/Metrics.class')) {
            if (!$archive.GetEntry($entry)) { throw "Missing $entry. Use the shaded Maven package." }
        }
    } finally {
        $archive.Dispose()
    }
}

$project = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$target = Join-Path $project 'target'
$pomPath = Join-Path $project 'pom.xml'
$pom = [xml](Get-Content -LiteralPath $pomPath -Raw)
$version = $pom.project.version
$apiVersion = Get-DescriptorField (Get-Content -LiteralPath (Join-Path $project 'src/main/resources/plugin.yml') -Raw) 'api-version'
$artifactName = "$($pom.project.artifactId)-$version.jar"
if (!$RustBedsJar) {
    $RustBedsJar = Join-Path $target $artifactName
    if (!(Test-Path -LiteralPath $RustBedsJar -PathType Leaf)) {
        throw "Expected Maven package at $RustBedsJar. Run mvn clean verify or pass -RustBedsJar."
    }
}
$plugin = Get-JarFile $RustBedsJar 'RustBeds'
$paper = Get-JarFile $PaperJar 'Paper'
$multiverse = if ($MultiverseJar) { Get-JarFile $MultiverseJar 'Multiverse-Core' }
$sleepSync = if ($SleepSyncJar) { Get-JarFile $SleepSyncJar 'SleepSync' }

$testClasses = Join-Path $target 'test-classes'
if (!(Test-Path -LiteralPath (Join-Path $testClasses 'me/happy/rustbeds/RegistrationQuotaProbe.class') -PathType Leaf)) {
    throw 'Compile the probe and copy its test resources with mvn test-compile or mvn clean verify.'
}

$root = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($WorkRoot)
[IO.Directory]::CreateDirectory($root) | Out-Null
$run = Join-Path $root ('rb-' + [guid]::NewGuid().ToString('N').Substring(0, 12))
New-Item -ItemType Directory -Path $run | Out-Null
$plugins = Join-Path $run 'plugins'
$rustBedsData = Join-Path $plugins 'RustBeds'
$stdout = Join-Path $run 'stdout.log'
$stderr = Join-Path $run 'stderr.log'
$latest = Join-Path $run 'logs/latest.log'
Write-Output "RustBeds candidate: $($plugin.FullName)"
Write-Output "Paper: $($paper.FullName)"
if ($multiverse) { Write-Output "Multiverse-Core: $($multiverse.FullName)" } else { Write-Output 'Multiverse-Core: omitted' }
Write-Output "Run directory: $run"
Write-Output "Logs: stdout=$stdout; stderr=$stderr; Paper=$latest"

New-Item -ItemType Directory -Path $rustBedsData | Out-Null
$stagedPlugin = Join-Path $plugins $artifactName
if ($WorldGuardJar) {
    Copy-Item -LiteralPath (Get-JarFile $WorldGuardJar 'WorldGuard').FullName -Destination (Join-Path $plugins 'WorldGuard.jar')
    Copy-Item -LiteralPath (Get-JarFile $WorldEditJar 'WorldEdit').FullName -Destination (Join-Path $plugins 'WorldEdit.jar')
}
Copy-Item -LiteralPath $plugin.FullName -Destination $stagedPlugin
try {
    Assert-RustBedsJar $stagedPlugin $version $apiVersion
} catch {
    throw "Invalid RustBeds artifact '$($plugin.FullName)'. $($_.Exception.Message)"
}
$hash = (Get-FileHash -LiteralPath $stagedPlugin -Algorithm SHA256).Hash
Write-Output "Verified RustBeds $version (SHA-256 $hash)"

Copy-Item -LiteralPath $paper.FullName -Destination (Join-Path $run 'paper.jar')
if ($multiverse) {
    Copy-Item -LiteralPath $multiverse.FullName -Destination (Join-Path $plugins 'Multiverse-Core.jar')
}
if ($sleepSync) {
    Copy-Item -LiteralPath $sleepSync.FullName -Destination (Join-Path $plugins 'SleepSync.jar')
    if ($SleepSyncConfig) {
        $sleepSyncData = Join-Path $plugins 'SleepSync'
        New-Item -ItemType Directory -Path $sleepSyncData | Out-Null
        Copy-Item -LiteralPath $SleepSyncConfig -Destination (Join-Path $sleepSyncData 'config.yml')
    }
}
foreach ($directory in @('cache', 'libraries', 'versions')) {
    $cached = Join-Path $paper.DirectoryName $directory
    if (Test-Path -LiteralPath $cached -PathType Container) {
        Copy-Item -LiteralPath $cached -Destination $run -Recurse
    }
}

@'
name: RegistrationQuotaProbe
version: 1
main: me.happy.rustbeds.RegistrationQuotaProbe
api-version: '26.3'
depend: [RustBeds, floodgate]
softdepend: [Multiverse-Core, SleepSync, WorldGuard]
commands:
  rustbeds-probe-spawn:
    description: Records a confirmed default respawn during the probe
'@ | Set-Content -LiteralPath (Join-Path $run 'plugin.yml')
$jarArguments = @('--create', '--file', (Join-Path $plugins 'RegistrationQuotaProbe.jar'),
    '-C', $run, 'plugin.yml', '-C', $testClasses, 'me/happy/rustbeds')
& jar @jarArguments
if ($LASTEXITCODE -ne 0) { throw 'Could not package the probe plugin.' }

$classpath = Join-Path $run 'form-test-classpath.txt'
& mvn -B -ntp -o -f $pomPath dependency:build-classpath "-Dmdep.outputFile=$classpath"
if ($LASTEXITCODE -ne 0) { throw 'Could not resolve the probe form API dependencies.' }
$provider = Join-Path $run 'form-provider'
New-Item -ItemType Directory -Path $provider | Out-Null
Push-Location $provider
try {
    $dependencies = (Get-Content -LiteralPath $classpath -Raw).Trim() -split [IO.Path]::PathSeparator
    foreach ($dependency in $dependencies | Where-Object { $_ -match '[/\\]org[/\\]geysermc[/\\]' }) {
        & jar --extract --file $dependency org/geysermc
        if ($LASTEXITCODE -ne 0) { throw "Could not extract the form API from $dependency." }
    }
} finally {
    Pop-Location
}
@'
name: floodgate
version: 1
main: testsupport.floodgate.FormProbeProvider
api-version: '26.3'
load: STARTUP
'@ | Set-Content -LiteralPath (Join-Path $provider 'plugin.yml')
$jarArguments = @('--create', '--file', (Join-Path $plugins 'ProbeFloodgate.jar'), '-C', $provider, 'plugin.yml',
    '-C', $provider, 'org', '-C', $testClasses, 'testsupport')
& jar @jarArguments
if ($LASTEXITCODE -ne 0) { throw 'Could not package the probe form provider.' }

@'
update-checker:
  enabled: false
'@ | Set-Content -LiteralPath (Join-Path $rustBedsData 'config.yml')
if ($ProbeConfig) {
    Copy-Item -LiteralPath $ProbeConfig -Destination (Join-Path $rustBedsData 'config.yml') -Force
} elseif ($sleepSync) {
    @'
straw-beds:
  enabled: true
  sleep-use-limit: 1
  respawn-use-limit: 1
'@ | Add-Content -LiteralPath (Join-Path $rustBedsData 'config.yml')
}
@'
server-ip=127.0.0.1
server-port=0
view-distance=2
simulation-distance=2
level-type=minecraft:flat
generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1}]}
generate-structures=false
'@ | Set-Content -LiteralPath (Join-Path $run 'server.properties')

$required = @(
    'REGISTRATION_QUOTA_PROBE_PASSED'
    'REGISTRATION_INTERACTION_PROBE_PASSED'
    'SPAWN_EVENT_ORDERING_PROBE_PASSED'
    'AUDIT_LOG_FORMAT_PROBE_PASSED'
    'OWNERSHIP_TRANSACTION_PROBE_PASSED'
    'SAVED_POINT_PERSISTENCE_PROBE_PASSED'
    'LEGACY_IMPORT_PROBE_PASSED'
    'CONFIG_MIGRATION_PROBE_PASSED'
    'RUNTIME_CONFIG_PROBE_PASSED'
    'DATABASE_BACKUP_PROBE_PASSED'
    'RESPAWN_SAFETY_PROBE_PASSED'
    'RESPAWN_MENU_BUDGET_PROBE_PASSED'
    'INVENTORY_DRAG_PROBE_PASSED'
    'EXPLOSION_CLEANUP_PROBE_PASSED'
    'OFFLINE_NOTICE_PROBE_PASSED'
    'BEDROCK_ADMIN_RENAME_DELIVERY_PROBE_PASSED'
    'ADMIN_PERMISSION_PROBE_PASSED'
    'OFFLINE_MENU_SKIN_PROBE_PASSED'
    if ($multiverse) { 'TELEPORT_COMPLETION_PROBE_PASSED' }
    'UPDATE_CHECKER_PROBE_PASSED'
    'JAVA_MENU_CLICK_PROBE_PASSED'
    'RESPAWN_PROTECTION_PROBE_PASSED'
    'PENDING_SPAWN_PROBE_PASSED'
    'BEDROCK_POINT_SNAPSHOT_PROBE_PASSED'
    'BEDROCK_CROSS_WORLD_MENU_PROBE_PASSED'
    'LEGACY_BED_DESTINATION_PROBE_PASSED'
    'WORLD_POLICY_RESPAWN_PROBE_PASSED'
    'BEDROCK_MANAGE_DEATH_DELIVERY_PROBE_PASSED'
    'RESPAWN_SESSION_PROBE_PASSED'
    'STRAW_BED_PROBE_PASSED'
    'STRAW_BED_MENU_PROBE_PASSED'
    'RUSTBEDS_PREFLIGHT_PASSED'
)
$serverArguments = @('-Xms512M', '-Xmx1G', '-Dcom.mojang.eula.agree=true', '-jar', 'paper.jar', 'nogui')
if ($WorldGuardJar) {
    $serverArguments = @('-Drustbeds.probe.worldguard=true') + $serverArguments
    $required = @('WORLDGUARD_PROBE_PASSED', 'RUSTBEDS_PREFLIGHT_PASSED')
}
if ($StrawBedsOnly) {
    $serverArguments = @('-Drustbeds.probe.straw-beds-only=true') + $serverArguments
    $required = @('STRAW_BED_PROBE_PASSED', 'STRAW_BED_MENU_PROBE_PASSED', 'RUSTBEDS_PREFLIGHT_PASSED')
}
if (!$sleepSync -and $multiverse) {
    $required += 'STRAW_BED_CONTENTION_PROBE_PASSED'
}
if ($InjectUnexpectedStrawMove) {
    $serverArguments = @('-Drustbeds.probe.unexpected-straw-move=true') + $serverArguments
}
if ($sleepSync) {
    $serverArguments = @('-Drustbeds.probe.sleepsync=true') + $serverArguments
    $required = @('SLEEPSYNC_STRAW_BED_PROBE_PASSED', 'RUSTBEDS_PREFLIGHT_PASSED')
}
$processOptions = @{
    FilePath = 'java'
    ArgumentList = $serverArguments
    WorkingDirectory = $run
    WindowStyle = 'Hidden'
    RedirectStandardOutput = $stdout
    RedirectStandardError = $stderr
    PassThru = $true
}
$server = $null
$timedOut = $false
$exitCode = $null
try {
    $server = Start-Process @processOptions
    # Windows PowerShell needs the process handle opened before exit to retain ExitCode.
    $null = $server.Handle
    $elapsed = [Diagnostics.Stopwatch]::StartNew()
    while (!$server.WaitForExit(250)) {
        if ($elapsed.Elapsed.TotalSeconds -ge $TimeoutSeconds) {
            $timedOut = $true
            break
        }
    }
    $exitCode = $server.ExitCode
} finally {
    if ($server) {
        try {
            if (!$server.HasExited) {
                $server.Kill()
                $server.WaitForExit()
            }
        } finally {
            $server.Dispose()
        }
    }
}

$passed = @{}
$probeFailure = $null
$startupFailure = $null
$uncaughtHookFailure = $null
foreach ($log in @($stdout, $stderr)) {
    foreach ($line in Get-Content -LiteralPath $log) {
        if ($line -cmatch '\[RegistrationQuotaProbe\] ([A-Z_]+_PROBE_PASSED|RUSTBEDS_PREFLIGHT_PASSED)\s*$') {
            $passed[$Matches[1]] = $true
        } elseif (!$probeFailure -and $line -cmatch '\[RegistrationQuotaProbe\] (RUSTBEDS_PROBE_FAILED\b.*)$') {
            $probeFailure = $Matches[1]
        } elseif (!$uncaughtHookFailure -and $line -cmatch '^\s*java\.lang\.AssertionError: (one controllable move belongs to the respawning owner|Overlapping Straw Bed transport call|Unexpected Straw Bed transport call|only one live teleport per connection)') {
            $uncaughtHookFailure = $line.Trim()
        } elseif (!$startupFailure -and $line -match 'Failed to start the minecraft server|Error occurred while enabling|Could not load plugin|^Error: |^Exception in thread ') {
            $startupFailure = $line
        }
    }
}

$missing = @($required | Where-Object { !$passed.ContainsKey($_) })
foreach ($marker in $required) {
    if ($passed.ContainsKey($marker)) { Write-Output "PASS $marker" } else { Write-Output "MISSING $marker" }
}
$failure = $probeFailure
if (!$failure) {
    if ($uncaughtHookFailure) { $failure = "Uncaught transport assertion. $uncaughtHookFailure" }
    elseif ($InjectUnexpectedStrawMove) { $failure = 'The injected transport call did not report a suite failure.' }
    elseif ($timedOut) { $failure = "Paper timed out after $TimeoutSeconds seconds." }
    elseif ($null -eq $exitCode) { $failure = "Could not read Paper's exit code." }
    elseif ($exitCode -ne 0) { $failure = "Paper exited with code $exitCode." }
    elseif ($missing.Count) { $failure = 'Required results are incomplete.' }
    if ($failure -and $startupFailure) { $failure = "$startupFailure ($failure)" }
}
if ($failure) {
    $firstMissing = if ($missing.Count) { " First missing result: $($missing[0])." }
    throw "RustBeds preflight failed. ${failure}${firstMissing} Logs: stdout=$stdout; stderr=$stderr; Paper=$latest"
}
Write-Output "RustBeds preflight passed ($($required.Count - 1) feature results). Logs are in $run."
