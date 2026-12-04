# Run after mvn clean package. Pass a Paper 26.3 server JAR and -AcceptEula to start Paper.
param(
    [Parameter(Mandatory)]
    [string]$PaperJar,
    [string]$MultiverseJar,
    [switch]$AcceptEula
)

$ErrorActionPreference = 'Stop'
if (!$AcceptEula) { throw 'Paper requires agreement to the Minecraft EULA. Pass -AcceptEula if you agree.' }
$paper = Get-Item -LiteralPath $PaperJar
$project = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$target = Join-Path $project 'target'
$plugin = Get-ChildItem -LiteralPath $target -Filter 'RustBeds-*.jar' |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
$testClasses = Join-Path $target 'test-classes'
if (!$plugin -or !(Test-Path (Join-Path $testClasses 'me/happy/rustbeds/RegistrationQuotaProbe.class'))) {
    throw 'Run mvn clean package to build RustBeds and compile the probe first.'
}

$run = Join-Path $target ("quota-probe-" + [guid]::NewGuid().ToString('N'))
$plugins = Join-Path $run 'plugins'
$rustBedsData = Join-Path $plugins 'RustBeds'
New-Item -ItemType Directory -Path $rustBedsData | Out-Null
Copy-Item -LiteralPath $plugin.FullName -Destination $plugins
if ($MultiverseJar) {
    Copy-Item -LiteralPath $MultiverseJar -Destination (Join-Path $plugins 'Multiverse-Core.jar')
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
softdepend: [Multiverse-Core]
commands:
  rustbeds-probe-spawn:
    description: Records a confirmed default respawn during the probe
'@ | Set-Content -LiteralPath (Join-Path $run 'plugin.yml')
$jarArguments = @('--create', '--file', (Join-Path $plugins 'RegistrationQuotaProbe.jar'),
    '-C', $run, 'plugin.yml', '-C', $testClasses, 'me/happy/rustbeds')
& jar @jarArguments
if ($LASTEXITCODE -ne 0) { throw 'Could not package the probe plugin.' }

$classpath = Join-Path $run 'form-test-classpath.txt'
& mvn -B -ntp -o -f (Join-Path $project 'pom.xml') dependency:build-classpath "-Dmdep.outputFile=$classpath"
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
@'
server-ip=127.0.0.1
server-port=0
view-distance=2
simulation-distance=2
level-type=minecraft:flat
generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1}]}
generate-structures=false
'@ | Set-Content -LiteralPath (Join-Path $run 'server.properties')

$stdout = Join-Path $run 'stdout.log'
$stderr = Join-Path $run 'stderr.log'
$serverArguments = @('-Xms512M', '-Xmx1G', '-Dcom.mojang.eula.agree=true', '-jar', ('"{0}"' -f $paper.FullName), 'nogui')
$processOptions = @{
    FilePath = 'java'
    ArgumentList = $serverArguments
    WorkingDirectory = $run
    WindowStyle = 'Hidden'
    RedirectStandardOutput = $stdout
    RedirectStandardError = $stderr
    PassThru = $true
}
$server = Start-Process @processOptions
try {
    if (!$server.WaitForExit(60000)) { throw "Paper probe timed out. Logs are in $run." }
    if ($server.ExitCode -ne 0 -or
        !(Select-String -LiteralPath $stdout -Pattern 'REGISTRATION_QUOTA_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'REGISTRATION_INTERACTION_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'OWNERSHIP_TRANSACTION_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'SAVED_POINT_PERSISTENCE_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'LEGACY_IMPORT_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'CONFIG_MIGRATION_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'RUNTIME_CONFIG_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'UPDATE_CHECKER_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'DATABASE_BACKUP_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'INVENTORY_DRAG_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'EXPLOSION_CLEANUP_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'OFFLINE_NOTICE_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'ADMIN_PERMISSION_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'BEDROCK_ADMIN_RENAME_DELIVERY_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'JAVA_MENU_CLICK_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'RESPAWN_SAFETY_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'RESPAWN_MENU_BUDGET_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'RESPAWN_PROTECTION_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'PENDING_SPAWN_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'RESPAWN_SESSION_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'BEDROCK_MANAGE_DEATH_DELIVERY_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'WORLD_POLICY_RESPAWN_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'LEGACY_BED_DESTINATION_PROBE_PASSED' -Quiet) -or
        !(Select-String -LiteralPath $stdout -Pattern 'BEDROCK_POINT_SNAPSHOT_PROBE_PASSED' -Quiet) -or
        ($MultiverseJar -and !(Select-String -LiteralPath $stdout -Pattern 'TELEPORT_COMPLETION_PROBE_PASSED' -Quiet))) {
        throw "Paper probe failed. Logs are in $run."
    }
    Write-Output "All requested RustBeds Paper probes passed. Logs are in $run."
} finally {
    if (!$server.HasExited) { Stop-Process -Id $server.Id }
    $server.Dispose()
}
