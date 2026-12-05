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

The default candidate is `target/RustBeds-<pom-version>.jar`. To test a specific copy of that version, pass `-RustBedsJar`. The runner checks the packaged identity, version, Paper API version, main class, and shaded bStats before starting Paper. It reports the source path and SHA-256 of the copy it runs.

Pass `-MultiverseJar` to run the common checks and require the Multiverse teleport completion result. To exercise both modes, run once with this option and once without it.

```powershell
./src/test/Run-RegistrationQuotaProbe.ps1 -PaperJar C:/paper/paper-26.3.jar `
    -RustBedsJar C:/candidates/RustBeds-1.11.4-SNAPSHOT.jar `
    -MultiverseJar C:/paper/multiverse-core-5.8.2.jar -WorkRoot C:/temp -AcceptEula
```

Each run creates its own `rb-*` directory under the system temporary directory or the specified `-WorkRoot`. Use a short path on Windows to leave room for Paper's nested files. The default server timeout is 180 seconds and can be adjusted with `-TimeoutSeconds`.

## Results

The 26 common results cover registration and quotas, spawn-event ordering, audit formats, ownership and legacy serialization, config and backup, inventory and admin actions, offline notices, respawn behavior, Bedrock delivery through an isolated Floodgate fixture, and update checks. Multiverse mode adds one result. The runner reports every required result and checks the suite completion marker and server exit status. On failure it shows the first reported probe failure or the first missing result and retains the run directory. Read `stdout.log` and `stderr.log` for server output and `logs/latest.log` when Paper reaches file logging.

The spawn-event probe uses Paper's server-side bed and anchor paths and captures outgoing system messages. On Paper 26.3 build 256, the bed proposal reaches the legacy event and then the supported event before bed-enter protection runs. Early cancellation keeps the legacy proposal away from listeners that skip cancelled events. The supported event carries that cancellation forward, and daytime registration and explicit bed denial still use the bed-enter result. Anchors reach the supported event uncancelled so late protection can reject the matching click before registration. The probe checks the original vanilla spawn, saved-point count, and system messages for both Java and Floodgate-marked server players. Client-rendered messages require a separate check in Minecraft.
