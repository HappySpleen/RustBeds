# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

## [1.12.1] - 2026-12-27

Requires **Paper 26.3** and **Java 25 or newer**.

### Fixed
- Players returning through the End exit portal can choose a respawn point from their bed menu again.
- Respawn and admin menus check visible beds, Straw Beds and anchors when opened, even across unloaded chunks. The respawn countdown starts when choices appear, and selections are checked again before use.
- Beds across chunk boundaries keep both halves and nearby landing terrain loaded during respawn verification, preventing a valid selection from failing while neighboring chunks load.
- Admin and sharing menus now show skins for offline players when Paper can find them. Heads update in place, and repeated visits reuse cached results for 10 minutes.
- Respawn menus now block damage and mob targeting without saving temporary immunity as permanent invulnerability. After ruling out intentional protection, admins can use `/beds clearinvulnerability <online-player> confirm` for an affected Survival player.
- RustBeds now blocks regular bed and Straw Bed claims when WorldGuard denies sleep on either half, including automatic Straw Bed claims on placement.
- Destroyed Straw Beds release pending wear for offline players once cleanup succeeds, while their other worn-out beds still wait for them to return.
- The Multiverse Straw Bed preflight ignores unrelated teleports and reports contention failures instead of passing them.
- New stable releases require a final version from upstream main. Previously published releases can still be verified.
- Stable release candidates must pass the release workflow checks before they can be handed off for publishing.
- The staff player list shows a single Close menu control on Java and Bedrock.
- The first player to start sleeping or respawning gets the last shared Straw Bed use. A failed respawn or an early wake frees the use, and a completed sleep counts even if the player disconnects right after waking.
- The server keeps its current Straw Bed usage mode while players are sleeping or respawning at Straw Beds. Retry the reload once those actions have finished.
- If the player who used up a Straw Bed goes offline before it can be removed, the exhausted mat stays protected and waits for that player to return, even across a restart. Wear still respects protection plugins on both halves.
- Open Java bed lists update Straw Bed uses when another owner spends one. Bedrock shows current uses when opening or navigating the menu.
- Remove the redundant SQLite respawn-anchor location index only when an equivalent unique constraint remains.
- Older respawn anchor databases regain protection against duplicate locations during upgrade, even if the existing index only covers some locations. If duplicates already exist, initialization reports the problem and preserves every saved anchor.

## [1.12.0] - 2026-12-11

Requires **Paper 26.3** and **Java 25 or newer**.

### Added
- Native Straw Beds register as sleeping bags when placed or used, with a separate quota and respawn cooldown plus optional sleep and respawn wear.
- Completed Straw Bed sleep spends a use when daylight cycling is disabled and Paper wakes the sleepers.
- Straw Beds support server-wide Separate and Joint usage modes. Separate keeps sleep and respawn usable independently and wears out only after both finite pools are empty. Joint spends both actions from one pool.
- Each physical mat records successful sleeps and respawns across owners and restarts. A mode captures its budget on first activation for that mat. Switching modes counts prior actions toward the new mode and keeps inactive mats in place.
- Older saves kept remaining balances without the original limits. Separate preserves those balances, and Joint caps its initial budget at the smaller known finite balance, including zero. Future use reduces these budgets without guessing past use.

### Fixed
- Deep sleep that ends at natural dawn spends one Straw Bed use. Final wear removes both halves without drops after wake or safe arrival and honors protection plugins that veto removal.
- A rested Straw Bed sleeper uses one charge when the server advances to morning and wakes them in the same tick.
- Straw Beds spend one sleep use when sleep plugins such as SleepSync advance an approved night skip to daylight before Paper's deep-sleep threshold.

## [1.11.4] - 2026-12-05

Requires **Paper 26.3** and **Java 25 or newer**.

### Fixed
- Bedrock menu buttons use the client's text colors so subtitles stay readable before hover.
- The Java and Bedrock /beds management menus check existing chunks on the visible page to show current bed colors and anchor charges across worlds. Java shows charges as the item count, and Bedrock shows the charge count alongside the matching anchor texture.
- Partial language files keep their translated messages and use the bundled English text for missing or blank entries.
- Audit log retention runs hourly while the server is up. Audit file appends run off the server thread in order, with warnings if writes fail or the queue drops entries.
- Staff owner pages inspect live status only for the points on the displayed page. Opening lists, actions, or details leaves unloaded chunks alone.
- Java and Bedrock can select actions for saved points in unloaded chunks. Actions that require the physical point ask Paper to load existing terrain for the selected point before rechecking it. Rename and remove use saved ownership. Previews show textures and anchor charges only after live verification.
- Respawn teleports that stop responding keep the saved recovery destination and tell the player how to recover. RustBeds waits for the outstanding move to finish before trying another teleport on that connection.
- Staff teleport results keep their original attribution and return to the action menu only from the originating Java screen or Bedrock selection.
- Observed bed and respawn anchor destruction or replacement blocks use of the old identity until cleanup can finish. Cleanup resumes after a restart and preserves any fresh binding at the same position.
- Destruction notices are saved with removal of the old ownership, registry binding, and invitations. Connected players receive their notice after the removal commits.
- Renaming a respawn point updates its name in place, and making a point primary updates only the flags that change. Menus and respawn timeouts choose the same primary when saved flags are missing or duplicated.
- Settings reloads no longer scan offline player saves. Startup checks for legacy ownership until a full pass succeeds. Pending removals check the named players and prevent restored saves from bringing removed points back.
- SQLite backups use shorter temporary filenames on Windows. If SQLite still cannot open a path, the backup log identifies the path and backup phase.
- Stable releases verify the tag and uploaded asset checksums before publishing. Reruns verify published assets without replacing them.

### Changed
- Java respawn and management lists update only slots whose contents changed. Opening a fresh page starts a new refresh interval.
- Staff owner pages count valid saved points in one read for the visible players. Staff grants and player sharing use the same recipient lookup, and Bedrock request lists load point details when a request is opened.
- Paper teleports to unloaded destination chunks use asynchronous chunk loading.
- SQLite indexes speed up loading queued notices, clearing expired invitations, and removing invitations for destroyed respawn points.
- Simplified the README into a short project overview, Wiki index, roadmap placeholder, and MultipleBedSpawn credit.
- Documented the Paper 26.3 and Java 25 requirements, highlighted the first-conversion upgrade steps, and aligned the Wiki installation and build prerequisites.
- Updated the bug report template to request exact RustBeds, Paper, and Java versions, relevant logs, and optional client and teleport provider details. Bug reports have no default assignee.
- Documented the opt-in Paper gameplay preflight and made its runner verify the selected RustBeds JAR, use an isolated temporary directory, and report each required result and failure.
- Added a Paper preflight check for bed and anchor spawn-event ordering, protection, duplicate registrations, and notifications. Retained early bed-spawn cancellation for Paper 26.3 compatibility.

## [1.11.3] - 2026-12-04

Requires **Paper 26.3** and **Java 25 or newer**.

### Fixed

- Failed Bedrock forms show a retry message for management, admin, and rename menus. Death-menu delivery failures recover at the default spawn, and late responses to failed forms are ignored.
- Bedrock menus refresh point status, bed color, anchor charges, and available actions when opening details or returning to the parent screen. Replaced or unloaded points show without unverified textures or charges.
- Respawn and staff teleports wait for the teleport result before recording success. A failed respawn teleport leaves the pending destination available for recovery and preserves the bed's cooldown.
- Sky-spawn protection begins at respawn. Reopening or paging through the respawn menu keeps the original timeout, and cleanup restores the player's previous state.
- Pending respawn destinations are validated during recovery so malformed saved data cannot interrupt joining.
- Saved bed and anchor destinations require safe footing and standing clearance.
- Queued offline notices wait for the current connection's login delay and are removed only after sending. Disconnecting early preserves them for the next login.
- Java menus and rename prompts apply selections on the next server tick. Rapid clicks apply only the first pending selection, and closing or replacing the view discards that selection.
- Share and transfer acceptance checks current settings, the invitation, the point's physical identity, and the recipient's quota. Staff grants and teleports revalidate their selected point and target.
- Bed and anchor explosions clear the destroyed origin's registration even when collateral damage is cancelled. Only destroyed collateral points are cleared, and replacement beds and anchors receive fresh IDs.
- Registration respects protected bed and anchor interactions, checks both bed halves, and matches anchor spawn events to the exact clicked block. New registry IDs and ownership are saved together.
- Malformed saved points stay available for repair in storage and are skipped in menus. Valid SQLite and legacy points remain usable, and saved coordinates use the same validation as pending respawns and audit output.
- Legacy player bed imports accept only known save classes and reject oversized or deeply nested data. Rejected data is logged and kept for repair and retry.
- Database backups include committed SQLite WAL data and become visible only after verification. Scheduled backups run during server uptime and prune only after a verified replacement. A failed required pre-upgrade backup stops RustBeds before it opens the database for migration.
- Config reloads validate settings and the selected language before applying them. Invalid values and malformed YAML leave the current configuration active and give the reload command a specific error.
- Reloading settings starts a fresh Modrinth check when enabled. Pending responses from earlier settings cannot publish update notices after a reload or shutdown.
- Explicit `rustbeds.admin` settings take precedence over legacy admin grants. Operators still have admin access by default, and explicit `multiplebedspawn.admin` grants still work when the current node is unset.
- World filters apply to linked saved points, including stale menu selections and timeout primary beds, while preserving ownership. Bedrock deaths with old vanilla beds use the server or world manager's ground destination and check that world before sky positioning. Admin teleports that bypass a disabled world are identified in the audit log.

### Changed

- Development prereleases use commit-specific tags and verify the uploaded JAR and optional Bedrock details pack against the build before publishing.
- The Multiverse teleport provider uses the Multiverse-Core 5 API. It requires Multiverse-Core 5.8.2 or a compatible 5.x version.
- The README lists the Paper and Java requirements and explains how to preserve legacy saved beds during the Paper 26.3 upgrade. Stable releases verify those requirements against the build and packaged plugin descriptor.

## [1.11.2] - 2026-12-03

Requires **Paper 26.3** and **Java 25 or newer**.

### P0 hit list

- Bed and respawn anchor registration checks the quota without modifying saved points or loading chunks. With linked worlds enabled, saved points in unloaded worlds still use a slot, as do points that cannot be verified because of a registry read error. Confirmed missing points stop counting toward the limit.
- Unverifiable destinations appear as unavailable in Java and Bedrock menus and retain their saved ownership. A verified destruction event or an explicit removal can delete the saved point.
- Reaching the quota leaves a new bed or anchor unregistered. Interacting with a point the player already owns still works at the limit.
- Accepting a share or transfer and granting a point as an admin now commit ownership and invitation changes together. A failed write preserves both players' saved points and pending requests so the action can be retried.
- Removing the last owner commits the physical UUID cleanup with the ownership change. A failed registry write keeps the saved point and its invitations intact. Confirmations and audit entries follow a successful commit.
- Saved-point lists are validated and bound before replacing existing rows. Validation errors and unsuccessful writes preserve the previous list. Malformed legacy data is reported and stays eligible for import after correction.
- Java and Bedrock admin menus and rename prompts check current admin permissions after opening. Revoked access invalidates the stale view or prompt, including nested teleport and grant screens.
- Java respawn and admin menus and the RustBeds rename anvil cancel drags that touch the top inventory. The items stay on the cursor, and drags confined to the player inventory still work.
- Legacy player data, ownership queues, and anchor mappings import atomically with their completion markers. A missing source can be picked up later. Malformed data and database failures keep the source available for retry.
- Legacy player imports add missing points while preserving existing SQLite entries. Repeated queue records are coalesced, and conflicting anchor mappings leave the registry intact for correction.
- Config updates stage and validate the new YAML before replacing the live file atomically. A backup is required by default, and config files with a newer schema are kept as written.

## [1.11.1] - 2026-12-01

Requires **Paper 26.3** and **Java 25 or newer**.

### Fixed

- World spawn respawns preserve the configured yaw and pitch when players select **Respawn at spawn** or the menu times out and falls back to world spawn.
- Corrected the rotation sent to Multiverse-Core so a horizontal heading can no longer make players look straight down.

## [1.11.0] - 2026-11-24

Requires **Paper 26.3** and **Java 25 or newer**.

### Added

- After death, Java and Bedrock players can see how far each saved bed or respawn anchor is from where they died, alongside its availability or cooldown. Points in another world are labeled accordingly.
- When audit logging is enabled, player deaths are recorded with the world and block coordinates.

### Bedrock menus

- Saved point buttons show the bed’s color or the respawn anchor’s charge level. These icons appear in respawn selection, point management, share and transfer requests, and staff menus.
- Respawn point details now open in a read-only view and display the anchor’s current charges. The optional `RustBeds-Bedrock-Details.mcpack` places each texture beside its details. The default view displays the details as text.

### Fixed

- Interacting with a bed in a RustBeds-managed world preserves the player’s existing Minecraft spawn.
- Geyser shows Bedrock players at their respawn location before opening the death menu, with sky spawn enabled or disabled.
- **Respawn at spawn** sends Bedrock players to world spawn when Minecraft would otherwise fall back to a previously saved vanilla bed.

### Optional Bedrock layout

To enable side-by-side textures and details, place `RustBeds-Bedrock-Details.mcpack` in the `packs` folder of the Geyser instance that accepts your Bedrock connections. Set `bedrock-details-layout-pack: true` in RustBeds’ `config.yml`, restart Geyser and Paper, then reconnect the Bedrock client.

## [1.10.0] - 2026-11-22

RustBeds now targets **Paper 26.3** and requires **Java 25 or newer**. This release adds native Bedrock menus and migrates existing saved beds during the Paper upgrade.

### Added

- Native Bedrock forms for `/beds`, respawn selection after death, saved point management, renaming, share and transfer requests, and `/beds admin`. They work with Geyser-Spigot or a Geyser proxy configured to forward player data to Floodgate on the Paper server. Java players continue to use inventory and anvil menus.
- A **Respawn point details** screen for Bedrock players. Bedrock share and transfer notifications direct players to `/beds requests` to review pending requests.

### Changed

- Physical bed IDs now live in `plugins/RustBeds/respawn-points.db`. RustBeds imports legacy bed IDs as Paper converts world chunks, preserving saved names, ownership, shares, cooldowns, and primary respawn points.
- Updated menu titles, item text, tooltips, the Java rename anvil, and backup version reporting to use current Paper APIs.

### Fixed

- Fixed a Geyser and Floodgate classloader conflict that prevented Bedrock forms from opening through `/beds` or after death.
- Bedrock players stay at their sky spawn while choosing a respawn point when `spawn-on-sky` is enabled. Closing the death form sends them to their default spawn.
- Bed cleanup respects cancelled destruction events, clears pending requests for destroyed points, and prevents a replacement bed from inheriting the old bed’s registration.

### Upgrading from 1.9.0

Stop your old server and back up your worlds and `plugins/RustBeds` together. Test the upgrade on a copy, and **replace the old RustBeds JAR before the copy starts on Paper 26.3 for the first time**. If Paper already converted a chunk without RustBeds capturing its bed IDs, use a backup from before conversion to recover those registrations.

## [1.10.0-pre.2] - 2026-11-20

### Added
- Added native Bedrock forms for respawn selection, bed management, sharing and transfer requests, and admin menus. The forms work with Geyser-Spigot or a Geyser proxy forwarding player data to Floodgate on Paper.

### Fixed
- Fixed a classloader conflict that prevented Geyser and Floodgate from opening Bedrock forms for `/beds` and death respawns.
- Bedrock players stay at their sky spawn while choosing a respawn point when `spawn-on-sky` is enabled.

## [1.10.0-pre.1] - 2026-11-19

### Changed
- This test release targets Paper 26.3 (build 256) and Java 25 or newer.
- RustBeds stores physical bed UUIDs in `respawn-points.db` because beds lost their block entity data in Minecraft 26.2. It imports the old UUIDs as Paper converts chunks, preserving saved names, owners, shares, cooldowns, and primary selections.
- Updated menu titles, item text, tooltips, and the rename anvil to current Paper APIs.

### Testing an upgrade
- Back up the worlds and `plugins/RustBeds` together while the old server is stopped. Test with a separate copy and install this JAR before starting the copy on 26.3 for the first time. Remove the old RustBeds JAR from the copy's `plugins` folder.
- If a chunk has already been converted without RustBeds listening, Paper cannot supply its original bed UUID. Test from a backup taken before that conversion.
- Check an existing shared bed and primary point, a new bed, the rename prompt, death and respawn, and an anchor. Break a shared bed, check both owners' menus, and verify that a replacement at the same coordinates has to be registered again.

## [1.9.0] - 2026-05-15

### Added
- Added a Modrinth update checker that reports newer release, dev, and dev alpha builds to the console and online admins.

## [1.8.0] - 2026-05-12

### Added
- Added config-version backups under `plugins/RustBeds/backups/config`, plus an optional fresh-config-on-update mode.
- Added `respawn-points.db` backups under `plugins/RustBeds/backups/DB` for plugin-version updates and scheduled day-based retention.
- Added a red console warning when `backups.config.fresh-on-version-change` replaces `config.yml` with bundled defaults, plus yellow console logs showing created backup file locations.

## [1.7.0] - 2026-05-11

### Changed
- Changed player and admin audit logs from single-line logfmt to multi-line admin-readable entries with aligned details and trace UUIDs.
- Added audit log format controls for readable, JSON Lines, and logfmt output, plus UUID, spawn-coordinate, coordinate-decimal, and divider options.

### Fixed
- Fixed the anvil rename UI leaking its temporary name tag into the player's inventory.

## [1.6.1] - 2026-05-08

### Changed
- Trimmed default audit log lines and added `audit-log.verbose` to restore the full detail level when needed.

## [1.6.0] - 2026-05-06

### Added
- Added configurable player and admin audit logs under `plugins/RustBeds/Logs`, with default 30-day retention and tracking for rename, remove, share/give, and admin teleport actions.

## [1.5.1] - 2026-05-06

### Changed
- Changed respawn point renaming to use an anvil interface instead of chat input.

## [1.5.0] - 2026-05-06

### Added
- Added bStats metrics reporting with shaded bStats `3.2.1` support and config-state charts for anchors, sharing, exclusivity, and teleport provider.

## [1.4.4 (26.1)] - 2026-05-05

### Changed
- Updated the build baseline to Java 25 and Paper API `26.1.2`.
- Refactored respawn point menu internals to share menu item builders, status models, lore formatting, offline-player sorting, and rename prompt handling without changing player-facing behavior.

## [1.4.4] - 2026-05-01

### Changed
- Changed the default safe-location vertical search radius to `0.5` blocks and required collision-free height to `1.5` blocks.

## [1.4.3] - 2026-05-01

### Changed
- Sorted player-list menus with online players first, then player names A to Z.

## [1.4.2] - 2026-05-01

### Added
- Added a clickable pending-request chat link that opens the share or transfer requests page directly with `/beds requests`.

## [1.4.1] - 2026-05-01

### Changed
- Changed player sharing UI text to say transfer or transferred when `exclusive-bed: true` makes requests transfer ownership.

## [1.4.0] - 2026-05-01

### Added
- Added `safe-location-search` config tuning for obstruction search radius and required collision-free respawn height.

## [1.3.0] - 2026-05-01

### Added
- Added pending player share invites with menu-driven accept and deny actions, expiry, and queued offline delivery for known offline recipients.

## [1.2.0] - 2026-05-01

### Added
- Added safe-location validation before saved respawn point teleports, with obstructed points blocked until a nearby 1.625-block-tall non-colliding space is available within 2 blocks horizontally and 0.375 blocks vertically.

## [1.1.4] - 2026-05-01

### Added
- Added temporary darkness and blindness effects while the death respawn menu is open so the background view is as dark as possible.

## [1.1.3] - 2026-05-01

### Fixed
- Fixed the `/beds admin` selected respawn point action menu so it shows the player's saved bed name, such as `Home`, instead of only a generic admin action title.

## [1.1.2] - 2026-04-29

### Fixed
- Fixed admin **Give point** exclusivity so `exclusive-bed: true` transfers the respawn point away from the selected owner, while `exclusive-bed: false` keeps the original owner as a copy.

## [1.1.1] - 2026-04-29

### Fixed
- Fixed the admin **Give point** action so admins can grant respawn points to known offline players, with offline recipient names shown in red and the received message queued for their next login.

## [1.1.0] - 2026-04-29

### Added
- Added an admin **Give point** action that lets admins grant a saved respawn point to another online player without adding `Shared By` provenance.

### Fixed
- Stopped migrated legacy configs from carrying forward the removed `disable-sleeping` and `remove-beds-gui` options.

## [1.0.0] - 2026-04-29

### Added
- Added the core saved-bed respawn workflow, including bed registration, cooldowns, world filters, linked-world browsing, and optional sky-spawn handling.
- Added a unified `/beds` management flow with rename, remove, share, and primary-point actions for saved respawn points.
- Added admin `/beds admin` menus for browsing owners, managing saved respawn points, and teleporting players to saved beds or anchors.
- Added respawn anchor support with charge tracking, exclusive ownership checks, and cleanup when anchors are destroyed or depleted.
- Added a SQLite-backed `respawn-points.db` store, pending offline notifications, and migration paths from legacy player PDC data plus YAML ownership and anchor registries.
- Added a bundled, comment-preserving `config.yml` with respawn timing, world filters, anchor support, sharing, exclusivity, and teleport-provider options.
- Added configurable teleport-provider support with a Multiverse-Core path and vanilla fallback behavior.
- Added bundled translations for `deDE`, `esES`, `frFR`, `ptBR`, `ruRU`, `svSE`, and `zhCH` alongside `enUS`.

### Changed
- Renamed the project from `MultipleBedSpawn` to `RustBeds`, moved the Java namespace to `me.happy.rustbeds`, and started Semantic Versioning at `1.0.0`.
- Updated the build baseline to Java 21 and Paper `1.21.11`, and migrated command registration to Paper's Brigadier lifecycle.
- Consolidated player workflows under `/beds`, with `admin` and `reload` subcommands replacing older standalone command roots.
- Refactored menus, messaging, and persistence around generic "respawn points" so beds and respawn anchors share the same UI and storage model.
- Switched the plugin data folder to `plugins/RustBeds` and added automatic migration for legacy `config.yml`, `respawn-points.db`, and remaining migration helper files from `plugins/MultipleBedSpawn`.
- Updated the primary permission nodes to `rustbeds.*` while keeping legacy `multiplebedspawn.*` aliases working for existing server setups.
- Preserved stable data keys and serialized-model compatibility so existing saved respawn points continue to load after the rename.

### Fixed
- Fixed ownership validation so exclusive beds and respawn anchors cannot be claimed when another player already owns them.
- Fixed sharing behavior so receivers get default generated names, `Shared By` provenance, and correct copy-vs-transfer semantics.
- Fixed admin management flows to work with `OfflinePlayer` owners instead of requiring every saved-point owner to be online.
- Fixed respawn timeout fallbacks, stale-point cleanup, and destroyed-point notifications for invalid beds and anchors.
- Fixed config initialization so new `config.yml` files keep the bundled comments and older configs are rewritten from the template with comments intact.
- Fixed rename success messages so beds and respawn anchors report the correct point type instead of using a generic bed-only message.
- Fixed teleport fallbacks so invalid `teleport-provider` values or unavailable Multiverse installs do not break respawn teleports.
- Fixed earlier compatibility issues across Spigot/Paper respawn handling, inventory sizing, join flows, invisibility restoration, and end-portal respawns.

### Removed
- Removed the standalone `/renamebed`, `/removebed`, `/sharebed`, and legacy `/respawnbed` command flow in favor of the unified `/beds` menus.
- Removed older ad hoc command-map utilities and superseded menu implementations that were replaced by the current inventory-driven workflow.
