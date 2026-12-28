# RustBeds gameplay preflight

Run this preflight once for each candidate JAR you plan to release. The release workflows build and check the packaged artifacts. Maven's `test-compile` compiles the probes and copies their fixtures. The PowerShell runner starts Paper and executes the gameplay assertions.

## Prerequisites

- Windows PowerShell or PowerShell 7 on Windows, a Java 25 or newer JDK with `java` and `jar` on PATH, and Maven.
- A Paper 26.3 server JAR. The runner copies any adjacent Paper `cache`, `libraries`, and `versions` directories into the isolated run. Paper may download missing runtime files.
- Multiverse-Core 5.8.2 for the optional teleport provider checks.
- Agreement to the Minecraft EULA before passing `-AcceptEula`. Each invocation requires this explicit opt-in.

## Run the suite

From the active RustBeds worktree, build the candidate and compile the probe against the same checkout.

```powershell
mvn -B -ntp clean verify
./src/test/Run-RegistrationQuotaProbe.ps1 -PaperJar C:/paper/paper-26.3.jar -AcceptEula
```

The runner resolves its form fixture dependencies from the local Maven cache. If the offline classpath step reports a missing Maven plugin or dependency, run `mvn -B -ntp dependency:build-classpath` with network access and retry.

For the separate WorldGuard check, pass `-WorldGuardJar <path>` and `-WorldEditJar <path>` together. Tested with WorldGuard 7.0.22 and WorldEdit 7.4.6. The probe checks Straw Bed placement, daytime claims across region boundaries, and retrying after the sleep flag changes to allow. Look for `WORLDGUARD_PROBE_PASSED` and `RUSTBEDS_PREFLIGHT_PASSED`.

The default candidate is `target/RustBeds-<pom-version>.jar`. To test a specific copy of that version, pass `-RustBedsJar`. The runner checks the packaged identity, version, Paper API version, main class, and shaded bStats before starting Paper. It reports the source path and SHA-256 of the copy it runs.

Pass `-MultiverseJar` to run the common checks and require the Multiverse teleport completion and Straw Bed contention results. To exercise both modes, run once with this option and once without it.

```powershell
./src/test/Run-RegistrationQuotaProbe.ps1 -PaperJar C:/paper/paper-26.3.jar `
    -RustBedsJar C:/candidates/RustBeds-1.11.4-SNAPSHOT.jar `
    -MultiverseJar C:/paper/multiverse-core-5.8.2.jar -WorkRoot C:/temp -AcceptEula
```

Each run creates its own `rb-*` directory under the system temporary directory or the specified `-WorkRoot`. Use a short path on Windows to leave room for Paper's nested files. The default server timeout is 180 seconds and can be adjusted with `-TimeoutSeconds`.

To verify failure reporting, add `-InjectUnexpectedStrawMove` to a Multiverse run. The runner should exit unsuccessfully and report an overlapping Straw Bed transport call through `RUSTBEDS_PROBE_FAILED`. Expect neither the contention nor the preflight success marker.

## SleepSync compatibility

Pass `-SleepSyncJar` to run only the Straw Bed sleep check with SleepSync's time warp. Leaving during a warp preserves the starting balances. A completed sleep exhausts the sleep pool in Separate and removes the mat in Joint.

```powershell
./src/test/Run-RegistrationQuotaProbe.ps1 -PaperJar C:/paper/paper-26.3.jar `
    -SleepSyncJar C:/paper/SleepSync-0.1.0.jar -AcceptEula
```

For a faster transition that can wake the player before Paper's deep-sleep threshold, pass `-SleepSyncConfig` with a YAML file that sets `defaults.sleep.warmup-seconds` to `1`, `defaults.time-warp.duration-seconds` to `2.0`, and `defaults.time-warp.maximum-clock-rate` to `500.0`. For Joint, pass a RustBeds `-ProbeConfig` with `straw-beds.enabled: true`, `straw-beds.usage-mode: joint`, and `straw-beds.joint-use-limit: 1`.

## Straw Bed restart

From the worktree, run the Straw Bed checks and keep the disposable directory printed as `Run directory`.

```powershell
./src/test/Run-RegistrationQuotaProbe.ps1 -PaperJar C:/paper/paper-26.3.jar -StrawBedsOnly -AcceptEula
```

Wait for the runner to exit successfully, then change to that same directory. Keep the original world, plugins and configuration so the restart can recover pending wear in the same usage mode. With explicit agreement to the Minecraft EULA for this isolated run, start Paper with the following command.

```powershell
java -Xms512M -Xmx1G '-Dcom.mojang.eula.agree=true' '-Drustbeds.probe.straw-beds-restart=true' -jar paper.jar nogui
```

The restart checks that an exhausted mat stays pending until its original player returns. It also checks persisted counters, legacy caps after mode changes, and native wake protection. Expect Paper to shut down with exit code 0 and both `STRAW_BED_RESTART_PROBE_PASSED` and `RUSTBEDS_PREFLIGHT_PASSED` in the server log.

## Results

The common results cover registration and quotas, spawn-event ordering, audit formats, ownership and legacy serialization, config and backup, inventory and admin actions, offline notices, respawn behavior, Bedrock delivery through an isolated Floodgate fixture, update checks, and Straw Bed wear and menus. Multiverse mode adds the teleport completion result. The runner reports every required result and checks the suite completion marker and server exit status. On failure it shows the first reported probe failure or the first missing result and retains the run directory. Read `stdout.log` and `stderr.log` for server output and `logs/latest.log` when Paper reaches file logging.

The spawn-event probe uses Paper's server-side bed and anchor paths and captures outgoing system messages. On Paper 26.3 build 256, the bed proposal reaches the legacy event and then the supported event before bed-enter protection runs. Early cancellation keeps the legacy proposal away from listeners that skip cancelled events. The supported event carries that cancellation forward, and daytime registration and explicit bed denial still use the bed-enter result. Anchors reach the supported event uncancelled so late protection can reject the matching click before registration. The probe checks the original vanilla spawn, saved-point count, and system messages for both Java and Floodgate-marked server players. Client-rendered messages require a separate check in Minecraft.
