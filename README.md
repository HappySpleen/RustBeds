<p align="center">
  <img src="docs/branding/rustbeds-logo-primary.png" alt="RustBeds logo" width="938">
</p>

<p align="center">
  <strong>Saved beds and respawn anchors for Paper servers.</strong><br>
  Let players choose where they respawn while keeping setup simple for server staff.
</p>

<p align="center">
  <a href="https://github.com/HappySpleen/RustBeds/releases">Releases</a> |
  <a href="https://github.com/HappySpleen/RustBeds/wiki">Docs</a> |
  <a href="CHANGELOG.md">Changelog</a> |
  <a href="https://github.com/HappySpleen/RustBeds/wiki/Migration-from-MultipleBedSpawn">Migration guide</a>
</p>

# RustBeds

RustBeds is a Paper plugin that turns Minecraft's single saved bed into a full respawn-point system. Players can register beds and, when enabled, Nether respawn anchors, then choose which saved point to use after death.

The main player workflow lives in one `/beds` menu for managing, renaming, sharing, removing, and choosing primary respawn points. Staff get a matching admin menu for support work, including browsing saved points, teleporting players, granting points, and reloading plugin settings.

RustBeds was previously published as `MultipleBedSpawn`. Current releases use the new name, data folder, command flow, and `rustbeds.*` permission nodes while keeping legacy upgrade paths where they matter.

## Highlights

- Saved beds and respawn anchors with one primary point per player
- Death respawn menu with configurable delay, timeout, and default-spawn fallback
- Safe-location validation that blocks obstructed saved points before teleporting
- Cooldowns, per-player saved-point limits, world filters, linked-world visibility, sharing, and exclusive ownership
- Admin `/beds admin` menus for renaming, removing, teleporting to, and granting saved points
- SQLite persistence in `plugins/RustBeds/respawn-points.db`
- Config and SQLite backups in `plugins/RustBeds/backups`
- Player and admin audit logs in `plugins/RustBeds/Logs`
- Modrinth update notices in console and admin chat, including release, dev, and dev alpha warnings
- Optional Multiverse-Core teleport integration with vanilla teleport fallback
- Bundled language files for `enUS`, `deDE`, `esES`, `frFR`, `ptBR`, `ruRU`, `svSE`, and `zhCH`

## Requirements

- Paper `26.3`
- Java `25` or newer
- Optional: Multiverse-Core 5.8.2 or a compatible 5.x version, only when `teleport-provider: "multiverse"` is configured

## Installation

1. Download the latest `RustBeds-<version>.jar` from [GitHub Releases](https://github.com/HappySpleen/RustBeds/releases).
2. Stop your server.
3. Place the jar in the server's `plugins` folder, replacing the old RustBeds jar if present. Follow the legacy-bed upgrade steps below before starting Paper 26.3 for the first time.
4. Start the server.
5. Review `plugins/RustBeds/config.yml`.
6. Give staff `rustbeds.admin` if they should use `/beds admin` or `/beds reload`.

### Upgrading to Paper 26.3 with legacy saved beds

With the old server stopped, back up your worlds and `plugins/RustBeds` together. **Install the Paper 26.3-compatible RustBeds JAR before the first Paper 26.3 startup.** RustBeds must be enabled when Paper first converts the chunks so it can save the old bed IDs as Paper removes their block-entity data. If chunks were already converted without RustBeds capturing those IDs, restore the worlds and plugin data from a pre-conversion backup to recover their saved beds.

For generated files and their locations, see the [folder layout](https://github.com/HappySpleen/RustBeds/wiki/Installation#folder-layout).

For side-by-side textures and text in Bedrock respawn-point details, place `RustBeds-Bedrock-Details.mcpack` in the `packs` folder of the Geyser instance that accepts the Bedrock connection. Set `bedrock-details-layout-pack: true` in RustBeds' `config.yml`, restart Geyser and Paper, and reconnect the Bedrock client. With the setting disabled, the details screen displays a read-only text list.

## Commands

| Command | Sender | Permission | Purpose |
| --- | --- | --- | --- |
| `/beds` | Player | None | Opens the player's saved respawn-point menu. |
| `/beds admin` | Player | `rustbeds.admin` | Opens the staff respawn-point browser. |
| `/beds reload` | Player or console | `rustbeds.admin` | Reloads config, language files, and storage handles. |

## Permissions

| Permission | Default | Purpose |
| --- | --- | --- |
| `rustbeds.admin` | Operators | Allows `/beds admin` and `/beds reload`. |
| `rustbeds.skipcooldown` | False | Bypasses saved-point cooldowns. |
| `rustbeds.maxcount.<num>` | False | Overrides `max-beds` for a player, up to the plugin cap of 53. |

Legacy `multiplebedspawn.*` aliases still work for servers upgrading from MultipleBedSpawn. New setups should use the `rustbeds.*` nodes.

## Configuration

The shipped [`config.yml`](src/main/resources/config.yml) documents each option inline. The most important areas are:

- `max-beds` and `bed-cooldown` for player limits and reuse timing
- `allowlist`, `denylist`, and `link-worlds` for world visibility
- `spawn-on-sky`, `respawn-menu-open-delay-ticks`, and `respawn-menu-timeout-seconds` for the death-menu flow
- `safe-location-search` for obstruction search radius and required collision-free respawn space
- `offline-respawn-point-destroyed-message-delay-ticks` for the delay before sending queued offline notices
- `exclusive-bed`, `bed-sharing`, and `respawn-anchors-enabled` for gameplay rules
- `audit-log.enabled`, `audit-log.format`, and related audit output controls for player/admin usage logs
- `backups.config` and `backups.database` for config rollback files and database update or scheduled backups
- `update-checker.enabled`, `update-checker.modrinth-project`, and `update-checker.notify-admins` for Modrinth update notices
- `command-on-spawn`, `run-command-as-player`, and `teleport-provider` for integration behavior

Database backups are verified standalone SQLite snapshots that include committed WAL data. Scheduled backups follow the server's local calendar and are checked once per minute while RustBeds is running. Retention runs after a replacement has been verified. If a required pre-upgrade backup fails, RustBeds stops enabling before it opens the database for migration. Fix the backup error in the server log and restart to retry.

`/beds reload` validates `config.yml` and its selected bundled language before applying them. If validation fails, the command reports the setting or YAML error and RustBeds keeps the active settings. At startup, an invalid config stops RustBeds from enabling.

For server-owner explanations, see [Configuration](https://github.com/HappySpleen/RustBeds/wiki/Configuration) and [Respawn Flow and Safety](https://github.com/HappySpleen/RustBeds/wiki/Respawn-Flow-and-Safety).

### Sharing and staff grants

Player invitations can be accepted while sharing is enabled and the request still matches the current ownership setting. The recipient's effective bed limit applies at acceptance. With linked worlds disabled, it applies in the world of the point being added.

The admin **Give point** action intentionally bypasses the recipient's bed limit for known online and offline players. With exclusive ownership enabled, the action transfers the selected owner's point. Otherwise it adds the point to the recipient and keeps the original owner's entry. If the ownership setting changes while a target list is open, the admin must select the grant again.

### Queued offline notices

Each login starts its own delivery delay. RustBeds reads the queued notices when the delay expires and sends them in order to that login's connection. Unsent notices stay queued for a later login if the player disconnects, the server stops during the delay, or the database read fails.

RustBeds acknowledges the server-side send in SQLite. If acknowledgment fails or the server crashes between sending and acknowledgment, the player may see those notices again at the next login. A disconnect can interrupt delivery to the client even after the server sends a notice.

## Metrics

RustBeds reports anonymous plugin usage stats through bStats. Server owners can opt out globally in `plugins/bStats/config.yml`.

## Documentation

| Page | Contents |
| --- | --- |
| [Player Guide](https://github.com/HappySpleen/RustBeds/wiki/Player-Guide) | Saving beds and anchors, using `/beds`, sharing, and primary points. |
| [Admin Guide](https://github.com/HappySpleen/RustBeds/wiki/Admin-Guide) | Staff menus, giving points, reload behavior, and operational notes. |
| [Commands and Permissions](https://github.com/HappySpleen/RustBeds/wiki/Commands-and-Permissions) | Command table, permissions, and legacy aliases. |
| [Languages](https://github.com/HappySpleen/RustBeds/wiki/Languages) | Bundled translations and how language selection works. |
| [Migration from MultipleBedSpawn](https://github.com/HappySpleen/RustBeds/wiki/Migration-from-MultipleBedSpawn) | Upgrade behavior for older installs. |
| [Releases and Building](https://github.com/HappySpleen/RustBeds/wiki/Releases-and-Building) | Maven builds, release artifacts, and versioning. |
| [Branding](https://github.com/HappySpleen/RustBeds/wiki/Branding) | Project logos, banners, icons, and usage notes. |

## Build From Source

Builds require Java 25 and Maven:

```bash
mvn -B -ntp clean package
```

The jar is written to:

```text
target/RustBeds-<version>.jar
```

Release notes are tracked in [`CHANGELOG.md`](CHANGELOG.md) using Keep a Changelog formatting, and RustBeds follows Semantic Versioning starting at `1.0.0`.

## Legacy Project Links

RustBeds began as MultipleBedSpawn. These pages are kept for historical reference:

- [Legacy Spigot page](https://www.spigotmc.org/resources/multiple-bed-spawn.107057)
- [Legacy Hangar page](https://hangar.papermc.io/GabiJ/MultipleBedSpawn)

## Contributing

Bug reports, feature requests, and translation updates are welcome through the repository issue tracker. For translations, copy `src/main/resources/languages/enUS.yml`, rename it for the target locale, update the strings, and open a pull request.
