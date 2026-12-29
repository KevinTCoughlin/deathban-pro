# DeathBan Pro

[![CI](https://github.com/KevinTCoughlin/deathban-pro/actions/workflows/ci.yml/badge.svg)](https://github.com/KevinTCoughlin/deathban-pro/actions/workflows/ci.yml)
[![codecov](https://codecov.io/gh/KevinTCoughlin/deathban-pro/branch/main/graph/badge.svg)](https://codecov.io/gh/KevinTCoughlin/deathban-pro)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)
[![Minecraft](https://img.shields.io/badge/Minecraft-26.3%2B-brightgreen)](https://www.minecraft.net/)
[![Java](https://img.shields.io/badge/Java-25%2B-orange)](https://adoptium.net/)

Hardcore-style death penalties for Minecraft servers. When players die, they receive temporary bans that escalate with repeated deaths.

🌐 **[View Landing Page](https://kevintcoughlin.com/deathban-pro/)**

## Features

- **Two Modes**: Individual (per-player tracking) or Shared (pooled server/team lives)
- **Rolling Death Window** - Deaths only count within a configurable time period (default: 24 hours)
- **Escalating Bans** - Each offense results in longer ban durations
- **Shared Lives** - Server or team shares a pool of lives; when empty, deaths trigger bans
- **Team Pools** - Create team-based life pools for group play
- **Offense Reset** - Play safely for a period to reset your offense level
- **World Configuration** - Enable/disable in specific worlds
- **New-Player Grace Period** - Optionally, deaths do not count for a while after a player first joins
- **Discord Notifications** - Optional webhook posts for bans, ban expiry, pardons, and shared-lives changes
- **Death-Cause Rules** - Optionally, ignore some causes (the void during a parkour event) or lengthen bans for others (PvP)
- **Plugin API** - Other plugins can query bans, pardon, add shared lives, and listen to (or cancel) bans
- **Full Customization** - All messages, durations, and thresholds are configurable

## Requirements

This build requires **Java 25** and **Paper 26.3**.

- Compile and runtime JDK: 25. Gradle uses `JavaLanguageVersion.of(25)`, and Kotlin uses `jvmToolchain(25)` with `jvmTarget` `JVM_25`.
- Server: Paper 26.3. The compile and test API is Paper API `26.3.build.278-stable`. `plugin.yml` sets `api-version: '26.3'`.
- Paper 26.4 is not a supported target yet: Paper marks every 26.4 build ALPHA. CI does boot the same jar on Paper 26.4 build 62 and checks that the plugin enables, so the move should need no plugin change. A real 26.4 client joining and being death-banned has not been tested.
- Java 21 and Minecraft 1.21 servers should stay on the previous release, [v1.3.0-alpha.2](https://github.com/KevinTCoughlin/deathban-pro/releases/tag/v1.3.0-alpha.2). The JAR is a multi-release archive: on Java 21 the root main class logs that requirement and disables the plugin; Java 25 loads the real plugin from `META-INF/versions/25`.

Minecraft 26.4 Snapshot 5 (October 20, 2026, preview only) makes login encryption and compression wait for an explicit client acknowledgement (`login_finished` / `login_acknowledged`, or `apply_options` / `options_applied`). DeathBan Pro does not use NMS, ProtocolLib, PacketEvents, or a proxy, and it does not send login packets, so that snapshot needs no plugin change. This release is not a 26.4 migration. A proxy or packet library added later has to implement the acknowledgement before 26.4 clients can connect.

## Installation

1. Download a JAR from [GitHub Releases](https://github.com/KevinTCoughlin/deathban-pro/releases) (currently prerelease builds; test on a staging server first)
2. Place `DeathBanPro.jar` in your `plugins` folder
3. Restart your server
4. Edit `plugins/DeathBanPro/config.yml` to customize
5. Use `/deathban reload` to apply changes

## Commands

| Command | Description | Permission |
|---------|-------------|------------|
| `/deathban` | Show help | `deathban.use` |
| `/deathban check [player]` | Check ban status | `deathban.check` / `deathban.check.others` |
| `/deathban lives` | Check shared lives pool | `deathban.use` |
| `/deathban lives add` | Add a life to the pool | `deathban.lives.add` |
| `/deathban lives set <n>` | Set pool lives (admin) | `deathban.admin` |
| `/deathban team create <name>` | Create a team pool | `deathban.team.manage` |
| `/deathban team join <name>` | Join a team pool | `deathban.team.manage` |
| `/deathban team leave` | Leave your team pool | `deathban.team.manage` |
| `/deathban reset <player>` | Reset offense data | `deathban.admin` |
| `/deathban pardon <player>` | Remove active ban | `deathban.admin` |
| `/deathban history <player> [page]` | Recent ban events | `deathban.admin` |
| `/deathban webhook [status]` | Discord webhook URL (masked) and counters | `deathban.admin` |
| `/deathban webhook test` | Post a test message to the Discord webhook | `deathban.admin` |
| `/deathban reload` | Reload configuration | `deathban.admin` |

Team names must be 1–32 characters and may contain lowercase letters, numbers, underscores, and hyphens.

## Permissions

| Permission | Description | Default |
|------------|-------------|---------|
| `deathban.use` | Basic plugin access | true |
| `deathban.check` | Check own status | true |
| `deathban.check.others` | Check other players | op |
| `deathban.admin` | Admin commands | op |
| `deathban.lives.add` | Refill shared life pools | op |
| `deathban.team.manage` | Create teams or change membership | op |
| `deathban.bypass` | Never get banned | op |

### Shared-life permission migration

Refilling lives and creating, joining, or leaving teams now require dedicated permissions in addition to `deathban.use`. They default to operators to prevent ordinary players from bypassing scarcity by refilling lives or moving to fresh pools. Grant `deathban.lives.add` and `deathban.team.manage` only to trusted players. Granting them broadly restores the previous unrestricted behavior; there is no earned-life cost or team-switch cooldown yet.

## Configuration

```yaml
# Mode: "individual" or "shared"
mode: individual

# Shared Lives (when mode: shared)
shared-lives:
  default-lives: 10
  max-lives: 20
  allow-teams: true
  empty-pool-ban: 1h

# Rolling window - deaths within this period count toward ban
rolling-window:
  enabled: true
  duration: 24h
  max-deaths: 3

# Ban durations by offense level
ban-durations:
  1: 1h      # First offense
  2: 6h      # Second offense
  3: 24h    # Third offense
  4: 72h    # Fourth offense
  5: 168h   # Fifth+ offense

# Offense resets after playing safely for this period
offense-reset:
  enabled: true
  clean-period: 168h  # 7 days

# Deaths do not count for this long after a player first joins
grace-period:
  enabled: false
  duration: 1h

# Rules for deaths by cause (none by default: every death counts)
death-causes:
  types:
    out_of_world: ignore
  killed-by-player:
    multiplier: 2

# Post events to a Discord channel
discord-webhook:
  enabled: false
  url: ""
  events:
    ban: true
    expiry: true
    pardon: true
    shared-lives: true
```

A key DeathBan Pro does not read, such as a misspelled `max-death`, is logged as a warning at startup and on `/deathban reload`, with a "Did you mean" hint when a known key is close. So is a world in `enabled-worlds` that is not loaded. `/deathban reload` shows these warnings to whoever ran it. World names match without regard to case.

## New-player grace period

With `grace-period.enabled: true`, a player's deaths do not count until `grace-period.duration` has passed since they first joined the server. Such a death is not recorded, costs no shared life, and bans no one; the player is told that it did not count and how long the grace period has left. Players in the grace period are also told on joining, and `/deathban check` shows the time left to the player and to admins checking them.

The window starts at the server's own first-played time (Bukkit's `getFirstPlayed`) and runs in real time, online or not. Players who joined before DeathBan Pro was installed are usually past it already. It is off by default.

## Death causes

`death-causes` in config.yml gives deaths of some causes their own rule. Without it, or with it empty, every death counts the same, as before. A rule is one of:

| Rule | Effect |
|------|--------|
| `ignore` | The death is not recorded, costs no shared life, bans no one, and is not an offense. The player is told it did not count. |
| `count` | The death counts as usual. Use it to exempt a damage type from the `killed-by-player` or `environment` rule. |
| `multiplier: 2` | The death counts. If it triggers a ban, the ban is that many times as long (above 0, at most 100). |
| `ban-duration: 30m` | The death counts. If it triggers a ban, the ban lasts this long instead of the `ban-durations` or `empty-pool-ban` length. |

```yaml
death-causes:
  types:                 # by Minecraft damage type
    out_of_world: ignore # the void, e.g. during a parkour event
    lava:
      ban-duration: 30m
  killed-by-player:      # a player got the kill
    multiplier: 2
  environment: count     # every other death, mobs included
```

- **Matching:** `types` uses Minecraft's damage types (`out_of_world`, `lava`, `fall`, `player_attack`, `arrow`, `mob_attack`, `generic_kill` for `/kill`), read from Paper's `DamageSource`. Datapack damage types work with their namespace (`mypack:spikes`). A rule under `types` wins over `killed-by-player` and `environment`, so a player who knocks someone into the void is covered by the void rule. `killed-by-player` uses Minecraft's killer, which is also set for a player who knocked the victim into lava or the void shortly before.
- **Validation:** an unknown damage type, a rule that is not one of the four, or a bad multiplier or duration is refused at startup and on `/deathban reload`, with every problem in one message, like the other config errors. Old DamageCause names (`VOID`, `ENTITY_ATTACK`) are refused with the damage type to use.
- **Offenses:** an ignored death is no offense. It does not raise the offense level, does not count toward `rolling-window.max-deaths`, and does not restart the `offense-reset` clean period. A `multiplier` or `ban-duration` changes only the length of the ban that death triggers. The offense level still goes up for it, and the next ban escalates as usual.
- **Shared lives:** an ignored death costs no life and is not posted to Discord. Other deaths take a life as before; with the pool empty, the rule changes the length of the `empty-pool-ban`.
- **Grace period:** it comes first. A death in it never counts, whatever its cause, and the player gets the grace message.
- **Names:** the `death-causes` section of messages.yml has `ignored`, the message a player gets when a death did not count (`""` turns it off), and `names`, plain-text names for damage types (`out_of_world: "the void"`). A named cause is shown by that name in that message, Discord posts and `/deathban history`. Unnamed causes are shown as before. A name for a damage type the server does not know is logged as a warning.
- **Records:** the recorded cause is still the old name (`VOID`, `FALL`), so history and themes read as before. Ban records also store the damage type, which is how names apply to bans recorded earlier. Bans from older versions have none and show the recorded cause.

## Discord webhook

DeathBan Pro can post to a Discord channel when a player is death-banned (with the cause, duration and offense level, or the empty shared pool), when a ban ends, when an admin pardons someone, and when a shared pool loses a life to a death or is refilled or set by a command. Each of those can be turned off under `discord-webhook.events`.

1. In Discord: Channel settings > Integrations > Webhooks > New Webhook > Copy Webhook URL.
2. In `config.yml`, set `discord-webhook.enabled: true` and paste the URL into `discord-webhook.url`.
3. Run `/deathban reload`, then `/deathban webhook test`. The reply says whether Discord accepted the message.

The URL must be `https://discord.com/api/webhooks/<id>/<token>` (discordapp.com, ptb.discord.com and canary.discord.com also work, and `?thread_id=<id>` is allowed). Anything else is refused at startup and on reload. The token in that URL lets anyone post to the channel, so DeathBan Pro never logs it: logs, errors and `/deathban webhook status` show only the host and webhook id.

Messages are plain message text, not embeds, so they show in Discord's push notifications and are edited in one place: the `discord` section of `messages.yml`. Those templates are Discord markdown (`**bold**`, `<t:{return_epoch}:R>` for a time in each reader's own time zone), not MiniMessage. Player, team and admin names are escaped, so they cannot add formatting, links or mentions, and every message is sent with mentions turned off, so nothing in it can ping `@everyone`, `@here`, a role or a user. An empty template turns that one message off.

Posting happens on a background thread, so a slow or unreachable Discord never holds up the server. Messages go out at most one every 2 seconds (Discord allows 30 a minute per channel), and DeathBan Pro waits as long as Discord asks when it answers 429 or reports an empty rate-limit bucket. Each request times out after 10 seconds. Up to 100 messages wait in line; past that, new ones are dropped and counted in `/deathban webhook status`. On shutdown, queued messages get 2 seconds to go out.

A ban's end is posted within about 10 seconds while the server is running. Bans that end while the server is off are not posted.

## Messages

Player-facing text lives in `plugins/DeathBanPro/messages.yml`. Each value is parsed as MiniMessage (`<red>`, `<bold>`, `<#ff5555>`). When a value contains legacy color codes (`&c`, `§c`, and the other standard `&` / `§` codes, including the `§x` hex form), DeathBan Pro reads it with Adventure's legacy serializer instead. Existing configs keep the same colors. Placeholders such as `{player}` and `{duration}` are inserted as plain text, so a player name cannot change the message's formatting.

The death-ban title, subtitle and kick text (`ban.title`, `ban.subtitle`, `ban.kick-message`, `shared-lives.kick-message`) come from the active theme. The shipped values repeat the default theme. A value you change replaces the theme's text; a value left as shipped does not, so a theme such as `halloween` keeps its own wording until you edit that key.

## Ban history

Use `/deathban history <player> [page]` with `deathban.admin` to see the latest 100 events, newest first, ten per page. Ban, expiry, pardon, and reset events survive restarts and offense resets. Records include the original cause, duration, offense level, shared pool, and administrator name when available. Expirations are recorded when login, history lookup, or a later ban/reset discovers them, using the original expiry time. Earlier events removed by older versions cannot be reconstructed.

## Optional scoreboards with PlaceholderAPI

Install a PlaceholderAPI version compatible with your Minecraft server alongside DeathBan Pro and restart (26.2 requires PlaceholderAPI 2.12.3 or later). The built-in expansion registers automatically; no eCloud download is needed. Use these placeholders in compatible scoreboards, menus, or chat plugins:

| Placeholder | Value |
|---|---|
| `%deathban_remaining_lives%` | Individual remaining lives or the player's shared pool lives |
| `%deathban_offense_level%` | Current offense level |
| `%deathban_ban_remaining%` | Formatted remaining ban duration |
| `%deathban_ban_remaining_seconds%` | Remaining whole seconds, minimum zero |
| `%deathban_team%` | Team name, or `none` |
| `%deathban_pool_lives%` | Shared pool lives, or zero in individual mode |
| `%deathban_pool_max_lives%` | Shared pool capacity, or zero in individual mode |

Callbacks run on the server thread and use cached player data without file reads. Unknown placeholders, missing player context, and asynchronous requests remain unresolved. Uncached players use initial values; offline historical lookups should use `/deathban history` or `/deathban check`. Reloading DeathBan Pro updates the expansion's settings automatically; reloading PlaceholderAPI keeps it registered.

## Plugin API

Other plugins can use DeathBan Pro through `DeathBanApi` from Bukkit's services manager (`depend` or `softdepend` on `DeathBanPro`): ask whether a player is banned, until when, their offense level, history, shared pool and grace period, pardon a player, or add a life to a pool. Pardons and lives go through the same code as the commands, so history and Discord posts stay the same. Bukkit events tell them when a ban is about to happen (cancellable, with a changeable length), happened, was pardoned or expired, and when a shared pool's lives change. Cancelling a ban is no offense. The API is experimental (version 1). See [docs/API.md](docs/API.md).

## Themes

DeathBan Pro includes a theme system for customizing the visual and audio experience:

| Theme | Description |
|-------|-------------|
| `default` | Standard red/gray color scheme |
| `halloween` | Spooky theme with skulls, soul particles, and wither sounds |

### Theme Commands

| Command | Description |
|---------|-------------|
| `/deathban theme list` | List available themes |
| `/deathban theme set <id>` | Change the active theme (admin) |
| `/deathban theme preview <id>` | Preview a theme |

### Custom Themes

Create custom themes by implementing the `Theme` interface and packaging as a JAR. Place theme JARs in `plugins/DeathBanPro/themes/`.

> ⚠️ **Security Warning:** Theme JARs execute arbitrary code with the same permissions as the server process. Only install theme JARs from sources you trust.

## Documentation

- **[Plugin API](docs/API.md)** - The public API and events for other plugins, with an example listener
- **[API Reference](docs/API_REFERENCE.md)** - Internal API documentation with code examples for DeathListener, BanManager, OffenseManager, PlayerDataManager, and SharedLivesManager
- **[Architecture Guide](docs/ARCHITECTURE.md)** - System design, component interactions, data flows, and concurrency model
- **[Development Guide](docs/DEVELOPMENT_GUIDE.md)** - Building from source, running tests, IDE setup, and extending the plugin
- **[Troubleshooting Guide](docs/TROUBLESHOOTING.md)** - Common issues, debug logging, performance tuning, and data recovery
- **[Configuration Examples](docs/CONFIGURATION_EXAMPLES.md)** - Real-world examples for hardcore mode, survival, PvP, teams, events, and multi-world setups
- **[Automated Review](docs/AUTOMATED_REVIEW.md)** - detekt checks and OpenAI-backed FOSS PR-Agent activation

## Building

```bash
./gradlew shadowJar
```

The built JAR will be in `build/libs/`.

See the [Development Guide](docs/DEVELOPMENT_GUIDE.md) for detailed build instructions and troubleshooting.

## Development

See [CONTRIBUTING.md](CONTRIBUTING.md) for development setup and guidelines, or check the [Development Guide](docs/DEVELOPMENT_GUIDE.md) for comprehensive information on:

- Building and testing
- IDE setup (IntelliJ, VS Code)
- Adding new features
- Code conventions

## Changelog

See [CHANGELOG.md](CHANGELOG.md) for version history.

## Related Projects

- **[MC Dad Server](https://github.com/KevinTCoughlin/mc-dad-server)** ([landing page](https://kevintcoughlin.com/mc-dad-server/)) — Two-minute Paper 26.3 + Java 25 installer and container image with Geyser + Floodgate Bedrock cross-play, Parkour courses, and daily backups.
- **[minecraft-server](https://github.com/KevinTCoughlin/minecraft-server)** — Config-driven PaperMC 26.3 server setup with custom Kotlin plugins, rootless Podman Quadlet deployment, and VPS hardening scripts.

## License

MIT License - see [LICENSE](LICENSE) for details.
