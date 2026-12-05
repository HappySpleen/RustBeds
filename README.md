<p align="center">
  <img src="docs/branding/rustbeds-logo-primary.png" alt="RustBeds logo" width="938">
</p>

<p align="center">
  <strong>Saved beds and respawn anchors for Paper servers.</strong><br>
  Let players choose where they respawn while keeping setup simple for server staff.
</p>

<p align="center">
  <a href="https://github.com/HappySpleen/RustBeds/releases">Releases</a> |
  <a href="https://github.com/HappySpleen/RustBeds/wiki">Wiki</a> |
  <a href="CHANGELOG.md">Changelog</a>
</p>

# RustBeds

RustBeds is a Paper plugin that expands Minecraft's single saved bed into a full respawn-point system. Players can save beds and, when enabled, respawn anchors, then choose where they respawn after death.

The plugin is managed through `/beds`, with player menus for saved points and staff menus for admin support. Configuration, commands, permissions, migration notes, language setup, and build details are maintained in the Wiki. The Wiki may trail behind the latest release, so check the [Changelog](CHANGELOG.md) for the most current release notes.

## Requirements

- Paper `26.3`
- Java `25` or newer

### Upgrading to Paper 26.3 with legacy saved beds

**Back up your worlds and `plugins/RustBeds` together and install the Paper 26.3-compatible RustBeds JAR before your first Paper 26.3 startup.** RustBeds must be enabled during the first chunk conversion to save the old bed IDs. If Paper already converted those chunks without RustBeds capturing the IDs, restore the worlds and plugin data from a pre-conversion backup. See the [Wiki upgrade steps](https://github.com/HappySpleen/RustBeds/wiki/Installation#first-paper-263-conversion).

## Wiki

| Page | Contents |
| --- | --- |
| [Installation](https://github.com/HappySpleen/RustBeds/wiki/Installation) | Setup, updates, folder layout, and source builds. |
| [Player Guide](https://github.com/HappySpleen/RustBeds/wiki/Player-Guide) | Saving beds and anchors, using `/beds`, sharing, and primary points. |
| [Admin Guide](https://github.com/HappySpleen/RustBeds/wiki/Admin-Guide) | Staff menus, granting points, reload behavior, and operational notes. |
| [Commands and Permissions](https://github.com/HappySpleen/RustBeds/wiki/Commands-and-Permissions) | Command table, permissions, and legacy aliases. |
| [Configuration](https://github.com/HappySpleen/RustBeds/wiki/Configuration) | Server settings, defaults, and integration options. |
| [Respawn Flow and Safety](https://github.com/HappySpleen/RustBeds/wiki/Respawn-Flow-and-Safety) | Death menu timing, fallback behavior, and safe-location checks. |
| [Languages](https://github.com/HappySpleen/RustBeds/wiki/Languages) | Bundled translations and language selection. |
| [Migration from MultipleBedSpawn](https://github.com/HappySpleen/RustBeds/wiki/Migration-from-MultipleBedSpawn) | Upgrade behavior for older installs. |
| [Releases and Building](https://github.com/HappySpleen/RustBeds/wiki/Releases-and-Building) | Maven builds, release artifacts, and versioning. See also the [gameplay preflight](src/test/README.md). |
| [Branding](https://github.com/HappySpleen/RustBeds/wiki/Branding) | Logos, banners, icons, and usage notes. |

For side-by-side textures and text in Bedrock respawn-point details, place `RustBeds-Bedrock-Details.mcpack` in the `packs` folder of the Geyser instance that accepts the Bedrock connection. Set `bedrock-details-layout-pack: true` in RustBeds' `config.yml`, restart Geyser and Paper, and reconnect the Bedrock client. With the setting disabled, the details screen displays a read-only text list.

## Roadmap

Roadmap notes will be added here as upcoming work is planned.

## Credits

RustBeds began as the original MultipleBedSpawn plugin. Credit goes to the MultipleBedSpawn project for the initial idea and foundation this plugin grew from.

Legacy project pages:

- [Legacy Modrinth page](https://modrinth.com/plugin/multiplebedspawn)
- [Legacy Spigot page](https://www.spigotmc.org/resources/multiple-bed-spawn.107057)
- [Legacy Hangar page](https://hangar.papermc.io/GabiJ/MultipleBedSpawn)
- [Legacy GitHub page](https://github.com/GabiJunkes/MultipleBedSpawn)
