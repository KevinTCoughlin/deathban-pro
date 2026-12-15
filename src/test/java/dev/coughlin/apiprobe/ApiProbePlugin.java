package dev.coughlin.apiprobe;

import dev.coughlin.deathban.api.DeathBanApi;
import dev.coughlin.deathban.api.DeathBanBanEvent;
import dev.coughlin.deathban.api.DeathBanExpireEvent;
import dev.coughlin.deathban.api.DeathBanPardonEvent;
import dev.coughlin.deathban.api.DeathBanPreBanEvent;
import java.util.UUID;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * A plugin that uses DeathBan Pro's API from the outside, for scripts/e2e/run.sh. It is
 * Java, built from the test source set against the API only, so it also shows that the
 * API reads well from Java. It cancels every death ban of {@link #IMMUNE}, logs each API
 * event, and answers {@code /apiprobe status|pardon <player>} through the API.
 */
public final class ApiProbePlugin extends JavaPlugin implements Listener {
    static final String IMMUNE = "DbImmune";

    private DeathBanApi api;

    @Override
    public void onEnable() {
        // DeathBan Pro disables itself on a bad config.yml, and its classes go with it.
        if (!getServer().getPluginManager().isPluginEnabled("DeathBanPro")) {
            getLogger().warning("DeathBan Pro is not enabled");
            return;
        }
        api = getServer().getServicesManager().load(DeathBanApi.class);
        if (api == null) {
            getLogger().severe("DeathBan API not found");
            return;
        }
        getLogger().info("DeathBan API found: version " + api.getApiVersion()
                + " (built against " + DeathBanApi.API_VERSION + "), mode " + api.getMode());
        getServer().getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    public void onPreBan(DeathBanPreBanEvent event) {
        if (IMMUNE.equals(event.getPlayer().getName())) {
            event.setCancelled(true);
            getLogger().info("cancelled the ban of " + IMMUNE + " at offense " + event.getOffenseLevel());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBan(DeathBanBanEvent event) {
        getLogger().info("ban " + event.getPlayer().getName() + " for " + event.getBan().getDuration().toSeconds()
                + "s at offense " + event.getBan().getOffenseLevel());
    }

    @EventHandler
    public void onPardon(DeathBanPardonEvent event) {
        getLogger().info("pardon " + event.getPlayerName() + " by " + event.getActor());
    }

    @EventHandler
    public void onExpire(DeathBanExpireEvent event) {
        getLogger().info("expire " + getServer().getOfflinePlayer(event.getPlayerId()).getName());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (api == null || args.length != 2) {
            return false;
        }
        OfflinePlayer target = getServer().getOfflinePlayerIfCached(args[1]);
        if (target == null) {
            sender.sendMessage("apiprobe: unknown player " + args[1]);
            return true;
        }
        UUID id = target.getUniqueId();
        switch (args[0]) {
            case "status" -> sender.sendMessage("apiprobe: " + args[1] + " banned=" + api.isBanned(id)
                    + " offense=" + api.getOffenseLevel(id) + " history=" + api.getHistory(id).size());
            case "pardon" -> sender.sendMessage("apiprobe: pardoned=" + api.pardon(id, "ApiProbe"));
            default -> {
                return false;
            }
        }
        return true;
    }
}
