package it.flycredit;

import it.flycredit.core.CreditException;
import it.flycredit.core.CreditStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.entity.Player;

/** Samples Bukkit and PlayTimeManager on the server thread, then saves each batch on the database worker. */
final class PlayerObservations {
    private final FlyCreditPlugin plugin;
    private final Map<UUID, Player> observations = new LinkedHashMap<>();
    private CompletableFuture<Void> observing;
    private int observationSecond;
    private int observationBudget = 32;

    PlayerObservations(FlyCreditPlugin plugin) { this.plugin = plugin; }
    void add(Player player) { observations.put(player.getUniqueId(), player); }
    void remove(Player player) {
        UUID id = player.getUniqueId();
        if (observations.get(id) == player) observations.remove(id);
    }

    void tick() {
        if (observationSecond == 0) {
            var players = plugin.getServer().getOnlinePlayers();
            observationBudget = Math.max(32, Math.ceilDiv(players.size(), 60));
            for (Player player : players) add(player);
        }
        observationSecond = (observationSecond + 1) % 60;
        if (observations.isEmpty() || (observing != null && !observing.isDone())) return;
        DatabaseWorker writer = plugin.database();
        if (writer == null || !writer.hasCommandCapacity()) return;
        // Detach the batch before calling another plugin. A synchronous join or quit can change the queue.
        var batch = new ArrayList<Player>(Math.min(observations.size(), observationBudget));
        var next = observations.values().iterator();
        while (batch.size() < observationBudget && next.hasNext()) {
            batch.add(next.next());
            next.remove();
        }
        var snapshots = new ArrayList<CreditStore.Observation>(batch.size());
        for (Player player : batch) {
            UUID id = player.getUniqueId();
            if (plugin.getServer().getPlayer(id) != player) continue;
            String name = player.getName();
            Long ticks = plugin.playtime().playtimeTicks(player);
            if (plugin.database() != writer) return; // The callback disabled or re-enabled the plugin.
            if (plugin.getServer().getPlayer(id) != player) continue;
            Player queued = observations.get(id);
            if (queued == null || queued == player) snapshots.add(new CreditStore.Observation(id, name, ticks));
        }
        if (snapshots.isEmpty()) return;
        observing = writer.submit(s -> { s.observeAll(snapshots); return null; });
        observing.whenComplete((result, error) -> {
            if (error != null) plugin.onMain(() -> {
                if (plugin.database() != writer) return;
                if (FlyCreditPlugin.causeOf(error) instanceof CreditException c && c.key().equals("error.busy")) {
                    for (var sample : snapshots) {
                        Player online = plugin.getServer().getPlayer(sample.player());
                        if (online != null) add(online);
                    }
                } else plugin.report(plugin.getServer().getConsoleSender(), error);
            });
        });
    }
}
