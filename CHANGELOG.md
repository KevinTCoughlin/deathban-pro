# Changelog

All notable changes to DeathBan Pro will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [2.1.0-alpha.1] - 2026-11-24

### Changed

- Player-facing kicks, titles, and login denial use the Adventure API. `kickPlayer` is `kick(Component, PlayerKickEvent.Cause.PLUGIN)`, titles use `showTitle` with the same 10/70/20 tick timings, and ban checks run on `PlayerConnectionValidateLoginEvent` after the existing async preload.
- `messages.yml` and theme strings are parsed as MiniMessage. Values that contain legacy `&` or `§` color codes, including the `§x` hex form, are read with Adventure's legacy serializer instead, so existing configs keep their colors. Placeholders are inserted as plain text.
- Invalid `config.yml` values are reported together in one error. Startup and `/deathban reload` still reject the whole file, and a failed reload keeps the previous configuration.

### Technical

- CI joins a Paper 26.3 server with a headless protocol client (`scripts/e2e/run.sh`) and checks the death-ban title, kick, login denial, return message, a MiniMessage value, and config errors on reload and at startup.
- Kotlin compilation treats all warnings, including Paper deprecations, as errors.

## [Unreleased]

### Changed

- Paper 26.3 smoke, end-to-end, and devcontainer servers use stable build 278. Compile and unit tests use Paper API `26.3.build.278-stable`. The Paper 26.4 alpha smoke lane stays on build 62.

### Added

- Discord webhook notifications (`discord-webhook` in config.yml, off by default) for bans, ban expiry, pardons, and shared-lives changes, each of which can be turned off. The text is the new `discord` section of messages.yml. Names are escaped and mentions are off, so a message cannot ping anyone. Posting runs on a background thread with a 100-message queue that drops and counts overflow, one message every 2 seconds at most, Discord's 429 `retry_after` honored, and a 10-second timeout per request. Only https Discord webhook URLs are accepted, and the token never appears in logs, not even in a config.yml YAML error that quotes the url line. `/deathban webhook [status|test]` shows the masked URL and counters, or posts a test message.
- New-player grace period (`grace-period` in config.yml, off by default). For the configured time after a player first joins, deaths are not recorded, cost no shared life, and do not ban. The player is told when they die and when they join, and `/deathban check` shows the time left.
- Plugin API (experimental, version 1) in `dev.coughlin.deathban.api`, registered with Bukkit's services manager as `DeathBanApi`: whether a player is banned and until when, offense level, ban history, shared pool and lives, new-player grace left, and two actions, `pardon` and `addLife`, which go through the same code as `/deathban pardon` and `/deathban lives add` (history, Discord post, event). Bukkit events on the server thread: a cancellable `DeathBanPreBanEvent` whose ban length a listener can change, `DeathBanBanEvent`, `DeathBanPardonEvent`, `DeathBanExpireEvent` and `DeathBanPoolChangeEvent`. A cancelled ban is no offense and takes no life; in individual mode the death itself is still recorded. See docs/API.md.
- Death-cause rules (`death-causes` in config.yml, none by default). By Minecraft damage type (`out_of_world`, `player_attack`, `generic_kill`, datapack types too), and for deaths a player got the kill for or not: `ignore` (not recorded, no shared life, no ban, no offense), `count`, `multiplier` for the length of the ban that death triggers, or a fixed `ban-duration`. A damage type's own rule wins over the killer rule; the grace period wins over both. Unknown damage types, including old DamageCause names such as `VOID`, are refused at startup and on reload with the damage type to use. Names for causes in the new `death-causes` section of messages.yml are shown in Discord posts, `/deathban history`, and the message a player gets when a death did not count. Ban records now also store the damage type.
- A config.yml key DeathBan Pro does not read is logged as a warning at startup and on `/deathban reload`, with a "Did you mean" hint for a near miss (`max-death`, `Enabled_Worlds`) or a setting at the wrong level (`max-deaths` outside `rolling-window`). So is a world in `enabled-worlds` that is not loaded, and one in `disabled-worlds` that is close to a loaded world's name. `/deathban reload` shows up to eight of these warnings to whoever ran it, as plain text. They are warnings: the setting keeps its default and the rest of the file loads.

### Changed

- Paper 26.3 smoke, end-to-end, and devcontainer servers use stable build 277. Compile and unit tests use Paper API `26.3.build.277-stable`. The Paper 26.4 alpha smoke lane stays on build 62.

### Added

- `ban.title`, `ban.subtitle`, `ban.kick-message` and `shared-lives.kick-message` in messages.yml now replace the theme's death-ban title, subtitle and kick text when changed from the shipped values. They were read only for the login denial, or not at all.
- Persistent, bounded ban history with `/deathban history <player> [page]` for administrators, including expiry, pardon, reset, cause, duration, offense, and shared pool context.
- Optional built-in PlaceholderAPI expansion for lives, offenses, remaining ban time, teams, and pool capacity.
- Plain-language marketing copy emphasizing the free, open-source MIT license and practical admin features.

### Technical

- The headless-client e2e test installs a test plugin (`./gradlew apiProbeJar`, built from the test source set) that uses the plugin API: it checks the API's events, a query, a pardon and a cancelled ban on a real server.
- CI boots the built jar on Paper 26.4 build 62 as well as 26.3 build 273 and requires the plugin to enable on both. Paper marks 26.4 ALPHA, so the plugin is still compiled, tested, and released against Paper API `26.3.build.273-stable`. `scripts/paper-smoke.sh` takes `PAPER_VERSION` and `PAPER_BUILD` for the same check locally.

### Fixed

- World names in `enabled-worlds` and `disabled-worlds` match without regard to case, as Bukkit's own world lookup does. `disabled-worlds: [World_Lobby]` left deaths counting in `world_lobby`, and `enabled-worlds: [Hardcore]` counted deaths nowhere.
- An unreadable player file is copied aside and logged once per version of the file. It was never cached, so every read copied and logged it again: three times per login attempt, and every 30 seconds from tab completion and the expiry scans, each time a new `.corrupt-` file and a new SEVERE line.
- The return time in kick messages and `/deathban check` names the server's time zone (`Dec 20, 2026 1:30 AM PST`). Without it, players read it as their own time, and in the hour a DST change repeats it named two times an hour apart.
- A Discord 502, 503 or 504 is retried after 2 and then 4 seconds, on the webhook thread. Such a message was failed at once, so a brief Discord outage lost every post in it.
- A config.yml value of the wrong type is refused, naming the key, at startup and on `/deathban reload`. Bukkit read it as the default without a word: `enabled: "false"` (quoted) stayed on, `discord-webhook.enabled: "true"` left the webhook off, `max-deaths: "5"` was 3 and `2.5` was 2, and `enabled-worlds: hardcore` (one name, not a list) banned in every world. A scalar where a section belongs, such as `rolling-window: false`, is refused too.
- A ban written by hand in a player file with an unquoted time (`end-time: 2026-12-20T00:00:00Z`) is kept. YAML reads such a value as a date, which did not parse, so the ban was dropped and the player could join. Death, history and shared-pool times are read the same way.
- A YAML tag in config.yml (`url: !x ...`) is reported as a config error. It escaped startup and `/deathban reload` as an unhandled exception that logged the line, webhook token included. A tag in messages.yml (`ignored: !Not counted`) no longer breaks startup or reload; the default messages are used and the error is logged.
- A config.yml error no longer shows the webhook token when a stray quote cuts the url in two, or when the url is pasted into another setting, such as a duration.
- Tab completion no longer offers `help` without `deathban.use`, or `team` without `deathban.team.manage`.
- A standard YAML tag on a value it cannot hold, such as `max-deaths: !!int abc`, is reported as a config error at startup and on `/deathban reload`. The JDK's `NumberFormatException` got past both Bukkit and the YAML tag handling above, so it escaped unhandled. On the webhook url (`url: !!int https://…`) its message, logged with the stack trace, showed the token with its `_` removed. The token is hidden in that form too now.
- The same tag in messages.yml uses the default messages, as other tags do. In a player or shared-lives file it is an unreadable file: it is copied aside as `<name>.corrupt-<time>` and logged. Before, every read of that player threw, so their login ban check and their deaths failed with an exception.
- A ban, death or last death saved while the server clock was ahead is read back after the clock goes back as starting now. A 1h ban started at a clock a year ahead held the player for a year and an hour; it now lasts 1h from the first read, and the correction is saved at the next reload or shutdown. Such deaths stayed in the rolling window, and held off the offense reset, for as long.
- `theme: Halloween` in config.yml selects the halloween theme. Theme ids are lowercase and `/deathban theme set` lowercases its argument, but the config value was not, so startup fell back to the default theme. `/deathban reload` with a theme that does not exist now warns and uses the default too. It kept the theme that was active, without a word.
- Tab completion of stored player names refreshes every 30 seconds of elapsed time. It used the wall clock, so a clock set back stopped every refresh until the clock caught up.

- A config.yml without a `ban-durations` section uses the default durations (1h, 6h, 24h, 72h, 168h) again. Startup refused it with `ban-durations must contain at least one offense level`, because Bukkit made an empty section from the shipped config.yml's. The shared-mode example in docs/CONFIGURATION_EXAMPLES.md has no such section.
- A config.yml that is not valid YAML, such as one with an unclosed bracket or a tab indent, is refused at startup and by `/deathban reload` with the YAML error. The reply said `ban-durations must contain at least one offense level` instead: Bukkit logs such a file and loads it as empty over the shipped config.yml, and only the empty `ban-durations` section stopped the plugin from running on the shipped defaults.
- `/deathban reload` now applies the config.yml on disk. It applied the file as it was at the reload before, so an edit took two reloads to take effect, a bad file was reported one reload late, and a correction was refused once.
- A death while a ban is already active no longer starts another ban. Respawning during the 60-tick kick, such as instant respawn into lava, keeps the original offense level, shared-life pool, ban window, and single BANNED history entry. The kick already scheduled for that ban still runs. Crash recovery still kicks a ban saved before shutdown and does not apply a new one.
- Legitimate deaths immediately after respawn now count; duplicate death protection follows respawn/quit rather than suppressing all deaths for five seconds.

- **reload() not propagating Settings** — Managers and listeners are now rebuilt on reload so config changes take effect immediately
- **Thread-unsafe async saves in PlayerDataManager** — Player data is now snapshotted before async disk writes to prevent ConcurrentModificationException
- **Thread-unsafe async saves in SharedLivesManager** — Pool data is now snapshotted into immutable records before async serialization
- **Instant.parse(null) crash on corrupted player files** — Null-safe parsing with graceful fallback for corrupted ban timestamps and death records
- **URLClassLoader leak in ThemeManager** — External theme classloaders are now stored and properly closed on reload
- **Tab completion performing disk I/O on main thread** — Stored/banned player names are now cached with async refresh to prevent lag spikes
- **handleLives showing stale pool state** — Pool is now queried after mutation for accurate feedback
- **lives set command bypassing SharedLivesManager** — Now uses proper `setLives()` API with logging, lastModified update, and async save
- **Expired ban cleanup never persisted** — Fixed dead code path in JoinListener so expired ban removal is saved to disk
- **getActiveBans() polluting cache** — Active bans scan no longer permanently caches every player file
- **Corrupted death records aborting entire player load** — Individual death records are now parsed defensively; one bad record no longer loses the whole file
- **Contribution UUID parsing crash** — SharedLivesManager now uses runCatching for contribution UUID parsing, consistent with member parsing
- **Out-of-order async persistence** — Player, pending-ban, and shared-lives saves are serialized and stale snapshots can no longer overwrite newer state
- **Repeated return notifications** — Welcome-back messaging is now shown only when a ban actually expires during login
- **Unsafe async Bukkit API access** — Tab-completion file scans remain asynchronous while player-name lookups run on the server thread
- **Invalid configuration values** — Unsafe modes, thresholds, pool sizes, duration values, and ban-duration levels now fail fast with clear errors
- **Unsafe team and theme IDs** — IDs are validated before use in YAML paths or theme registration
- **Theme loader cleanup** — Failed loads and plugin shutdown now close external theme classloaders reliably

### Changed

- Require Java 25 and Paper 26.3. Gradle toolchains use `JavaLanguageVersion.of(25)`; Kotlin uses `jvmToolchain(25)` and `jvmTarget` `JVM_25`. `plugin.yml` `api-version` is `26.3`. Java 21 and Minecraft 1.21 servers should stay on release v1.3.0-alpha.2.
- Compile and unit-test against Paper API `26.3.build.273-stable`. The devcontainer Paper server is pinned to 26.3 build 273. There is no paperweight dev-bundle because this plugin has no NMS. Gradle 9.9.4, Kotlin 2.4.21, and Shadow 9.6.1 are the versions that build this Java 25 plugin. Tests use MockK; MockBukkit is not a dependency.
- Paper 26.3 build 241 stops clamping health to base max health on join. DeathBan does not read or write health, so shared lives and `deathban.bypass` are unchanged.
- Paper 26.3 build 255 calls `BlockSpreadEvent` when fire spreads. DeathBan has no protected arenas or fire-spread rules, so it does not cancel that event.
- On Java 21, a multi-release guard logs that Java 25 and Paper 26.3 are required and disables the plugin. Java 25 loads the real classes from `META-INF/versions/25`.
- Updated plugin.yml usage to include all subcommands (lives, team, theme)
- Added security warning for external theme JARs in Theme interface docs and README
- Release builds now embed and verify the requested version and publish only the shaded plugin JAR
- Release versions are validated as SemVer, with every accepted prerelease form published as a prerelease

### Technical

- Kotlin 2.4.21, `jvmToolchain(25)`, `jvmTarget` `JVM_25`
- Paper API 26.3 build 273; `api-version` is `26.3`
- 131+ unit tests covering core logic

## [1.0.0-beta.1] - 2025-01-25

### Added

- **Theme System**
  - Extensible theme interface for customizing visuals and audio
  - Built-in `default` theme with standard red/gray styling
  - Built-in `halloween` theme with spooky effects (skulls, soul particles, wither sounds)
  - External theme loading from JAR files in `plugins/DeathBanPro/themes/`
  - Theme commands: `/deathban theme list|set|preview`
  - Configurable sound and particle toggles

- **Shared Lives Mode**
  - Server-wide shared lives pool
  - Team-based pools with create/join/leave commands
  - Configurable default and max lives
  - Pool status display and management commands

- **Core Features**
  - Individual mode with rolling death window
  - Escalating ban durations (5 levels by default)
  - Offense reset after clean play period
  - World filtering (enable/disable specific worlds)
  - Full command suite with tab completion
  - bStats metrics integration
  - SpigotMC update checker
  - Crash recovery with pending bans persistence

- **Repository**
  - GitHub Actions CI/CD workflows
  - Issue and PR templates
  - Dependabot configuration
  - Comprehensive documentation

### Technical

- Kotlin 2.3.21 with Java 21 target
- Spigot API 1.21+ compatibility
- Shadow JAR with relocated bStats
- 100+ unit tests covering core logic

## [1.2.0-alpha.1] - 2025-01-25

### Added

- Theme system with DefaultTheme and HalloweenTheme
- Theme commands and tab completion
- Sound and particle effects integration

## [1.1.0-alpha.1] - 2025-01-25

### Added

- Shared lives mode with global and team pools
- Life management commands
- SharedLivesPool persistence

## [1.0.0-alpha.2] - 2025-01-25

### Added

- Unit test suite (TimeUtil, OffenseManager, PlayerData, SharedLivesPool)
- OffenseConfig interface for testability

### Fixed

- Shadow plugin compatibility with Java 21

## [1.0.0-alpha.1] - 2025-01-25

### Added

- Initial implementation
- Individual ban mode with rolling window
- Basic commands (check, reset, pardon, reload)
- Player data persistence
- bStats and update checker

[Unreleased]: https://github.com/KevinTCoughlin/deathban-pro/compare/v1.0.0-beta.1...HEAD
[1.0.0-beta.1]: https://github.com/KevinTCoughlin/deathban-pro/compare/v1.2.0-alpha.1...v1.0.0-beta.1
[1.2.0-alpha.1]: https://github.com/KevinTCoughlin/deathban-pro/compare/v1.1.0-alpha.1...v1.2.0-alpha.1
[1.1.0-alpha.1]: https://github.com/KevinTCoughlin/deathban-pro/compare/v1.0.0-alpha.2...v1.1.0-alpha.1
[1.0.0-alpha.2]: https://github.com/KevinTCoughlin/deathban-pro/compare/v1.0.0-alpha.1...v1.0.0-alpha.2
[1.0.0-alpha.1]: https://github.com/KevinTCoughlin/deathban-pro/releases/tag/v1.0.0-alpha.1
