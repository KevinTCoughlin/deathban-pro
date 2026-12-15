# DeathBan Pro - Plugin API

Other plugins can query DeathBan Pro, pardon players, add shared lives, and listen to its bans. The API lives in `dev.coughlin.deathban.api`. It is interfaces and Bukkit events only; nothing else in the plugin is API.

**Experimental.** Every type is marked `@ApiStatus.Experimental`. Names and behaviour can change in a minor release while `DeathBanApi.API_VERSION` is below 2. The current version is **1**.

## Depending on DeathBan Pro

In your `plugin.yml`:

```yaml
depend: [DeathBanPro]      # or softdepend: [DeathBanPro]
```

DeathBan Pro refuses to enable with an invalid `config.yml`, and its classes are then unavailable. Check that it is enabled before touching any API class:

```java
@Override
public void onEnable() {
    if (!getServer().getPluginManager().isPluginEnabled("DeathBanPro")) {
        return;
    }
    DeathBanApi api = getServer().getServicesManager().load(DeathBanApi.class);
    if (api.getApiVersion() < DeathBanApi.API_VERSION) {
        getLogger().warning("DeathBan Pro is older than the API this plugin was built for");
    }
    getServer().getPluginManager().registerEvents(new DeathBanHooks(), this);
}
```

The registered `DeathBanApi` stays the same across `/deathban reload` and always reads the current configuration. It is unregistered when DeathBan Pro is disabled.

### Building against it

There is no separate API artifact yet. The release jar is a multi-release jar, with the plugin's classes, the API included, under `META-INF/versions/25/`.

- **Java:** add the release jar as `compileOnly`. `javac` from JDK 25 reads multi-release jars, so the API resolves.
- **Kotlin:** the Kotlin compiler does not read `META-INF/versions/`, so the API does not resolve from the release jar. Compile against the API classes from a build of this repository (`build/classes/kotlin/main`) until an API jar is published.

## Threads

Call every `DeathBanApi` method on the server thread. From any other thread they throw `IllegalStateException` and change nothing. Every event is fired on the server thread.

Queries for a player who is not cached read their file. Returned objects (`BanInfo`, `HistoryEntry`, `PoolInfo`) are snapshots and do not change afterwards.

## Queries and actions

| Method | Returns |
|---|---|
| `getApiVersion()` | The running plugin's API version |
| `getMode()` | `INDIVIDUAL` or `SHARED` |
| `isBanned(uuid)` | Whether the player has a death ban that has not ended |
| `getActiveBan(uuid)` | That ban (`BanInfo`: start, end, duration, offense level, cause, damage type, pool), or null |
| `getBanEnd(uuid)` | When it ends, or null |
| `getOffenseLevel(uuid)` | The stored offense level, as `%deathban_offense_level%` shows it |
| `getHistory(uuid)` | Up to 100 `HistoryEntry`s, newest first: `BANNED`, `EXPIRED`, `PARDONED`, `RESET` |
| `getPool(uuid)` | The shared pool the player's deaths draw from, or null in individual mode |
| `getGraceRemaining(offlinePlayer)` | Time left in the new-player grace period, or null |
| `pardon(uuid, actor)` | Ends an active ban, as `/deathban pardon`; false when not banned |
| `addLife(uuid)` | One life into the player's pool, credited to them, as `/deathban lives add`; false in individual mode or when the pool is full |

`pardon` and `addLife` go through the same code as the commands: the pardon or life is saved, recorded in history (pardons), posted to the Discord webhook when that is on, and fires the event below. They do not check permissions; your plugin decides who may use them.

## Events

| Event | When | Cancellable |
|---|---|---|
| `DeathBanPreBanEvent` | A death is about to ban a player. Nothing about the ban is saved yet. | Yes; the duration can also be changed |
| `DeathBanBanEvent` | After the ban is saved, recorded in history and posted to Discord. The kick follows about three seconds later. | No |
| `DeathBanPardonEvent` | After a pardon by command or API is saved. The player may be offline. | No |
| `DeathBanExpireEvent` | Within about ten seconds after a ban ends on its own, while the server runs. | No |
| `DeathBanPoolChangeEvent` | After a shared pool's lives changed: a death (`DEATH`), an added life (`ADD`), or `/deathban lives set` (`SET`). | No |

For a death that bans, the order is `DeathBanPreBanEvent`, then `DeathBanBanEvent`. In shared mode a death that takes a life fires only `DeathBanPoolChangeEvent`; a death with the pool empty fires the ban events.

Not fired:

- `DeathBanPreBanEvent` never fires for a player with `deathban.bypass`, in a disabled world, in the new-player grace period, already banned (dying again before the kick), dying of a cause whose `death-causes` rule is `ignore`, or whose death does not reach a ban (below `max-deaths`, or a shared pool with lives left).
- `DeathBanExpireEvent` is not fired for a pardoned or reset ban, or for a ban that ended while the server was off.
- `/deathban reset` fires no event, even when it ends an active ban.
- `DeathBanPoolChangeEvent` is not fired when nothing changed (a full pool, `lives set` to the current number) or when a team pool is created.

### Cancelling a ban

Cancelling `DeathBanPreBanEvent` means the death bans no one and is no offense:

- **Offense level:** not raised.
- **The death itself (individual mode):** still recorded. It stays in the rolling window and restarts the `offense-reset` clean period, like any death below `max-deaths`. The player's next counted death therefore reaches the threshold again and fires another `DeathBanPreBanEvent` at the same offense level. Cancel that one too to keep the player unbanned.
- **Shared mode:** the pool was already empty and stays empty. No life is taken and nothing is recorded.
- **Nothing else happens:** no BANNED history entry, Discord post, title, kick, pool-empty message or `DeathBanBanEvent`. Tell the player yourself if you want them to know.
- **Grace period and `death-causes` `ignore`:** those deaths never reach the event, so there is nothing to cancel.

A later listener can set the event back to not cancelled; Bukkit's usual priority order and `ignoreCancelled` apply.

### Changing the duration

`getComputedDuration()` is the length DeathBan Pro worked out: the `ban-durations` length for the offense level (or `empty-pool-ban` in shared mode), with any `death-causes` `multiplier` or `ban-duration` already applied. `setDuration` replaces it. It must be from one second (`MIN_DURATION`) to `MAX_DURATION`, the same bound as config.yml durations; anything else throws `IllegalArgumentException`. The saved ban, its history entry, the title, the kick message, the Discord post and `DeathBanBanEvent` all use the final duration. The offense level is unchanged, so the next ban escalates as usual.

## Example listener

```java
import dev.coughlin.deathban.api.DeathBanBanEvent;
import dev.coughlin.deathban.api.DeathBanPreBanEvent;
import java.time.Duration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

public final class DeathBanHooks implements Listener {
    // Event staff never get death-banned, and PvP arena deaths ban for five minutes at most.
    @EventHandler(ignoreCancelled = true)
    public void onPreBan(DeathBanPreBanEvent event) {
        if (event.getPlayer().hasPermission("myplugin.eventstaff")) {
            event.setCancelled(true);
        } else if (event.getPlayer().getWorld().getName().equals("arena")) {
            Duration cap = Duration.ofMinutes(5);
            if (event.getDuration().compareTo(cap) > 0) {
                event.setDuration(cap);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBan(DeathBanBanEvent event) {
        event.getPlayer().getServer().broadcast(
            net.kyori.adventure.text.Component.text(
                event.getPlayer().getName() + " is out for " + event.getBan().getDuration().toMinutes() + " minutes"));
    }
}
```

`scripts/e2e/run.sh` installs a small test plugin built the same way (`src/test/java/dev/coughlin/apiprobe/ApiProbePlugin.java`, `./gradlew apiProbeJar`) and checks its events, a query, a pardon and a cancelled ban on a real Paper server.
