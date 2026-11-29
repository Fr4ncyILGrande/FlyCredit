package it.flycredit;

import it.flycredit.core.*;
import it.flycredit.integration.*;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.PluginManager;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;

public final class FlyCreditPlugin extends JavaPlugin implements Listener, FlightService.Host {
    private DatabaseWorker database;
    private FlightService flight;
    private PlayTimeHook playtime;
    private ClaimAccess claimAccess;
    private boolean failed;
    private volatile boolean stopping;
    private volatile long generation;
    private PlayerObservations observations;
    @Override public void onEnable() {
        long startup = ++generation;
        stopping = false;
        failed = false;
        try {
            if (database != null) {
                database.close();
                if (!current(startup)) return;
                database = null;
            }
            observations = new PlayerObservations(this);
            // A declared dependency may have failed during onEnable. Check before
            // resolving its API or opening storage, even when the loader found its JAR.
            PluginManager manager = getServer().getPluginManager();
            requireDependencies(manager);
            if (!current(startup)) return;
            saveDefaultConfig();
            var configPath = getDataFolder().toPath().resolve("config.yml");
            if (!java.nio.file.Files.isRegularFile(configPath)) throw new IOException("Could not open config.yml.");
            try {
                ConfigComments.update(configPath);
            } catch (IOException ex) {
                // A read-only but valid config can still be used when a comment update cannot be installed.
                var existing = new org.bukkit.configuration.file.YamlConfiguration();
                existing.load(configPath.toFile());
                getLogger().warning("Could not update config.yml: " + ex.getMessage());
            }
            reloadConfig();
            Set<String> groups = new TreeSet<>();
            Object recipients = getConfig().get("transfer.allowed-recipient-groups");
            if (recipients instanceof List<?> entries) {
                for (Object value : entries) {
                    if (value instanceof String name && !name.isBlank()) groups.add(name.strip().toLowerCase(Locale.ROOT));
                }
            } else if (recipients != null) {
                getLogger().warning("transfer.allowed-recipient-groups must be a YAML list. Transfers are disabled.");
            }
            String mode = getConfig().getString("transfer.membership", "DIRECT").strip().toUpperCase(Locale.ROOT);
            if (!Set.of("DIRECT", "INHERITED").contains(mode)) throw new IllegalArgumentException("transfer.membership must be DIRECT or INHERITED.");
            var ranks = new PlayTimeHook(manager.getPlugin("PlayTimeManager"), groups, mode.equals("INHERITED"), getLogger());
            if (!current(startup)) return;
            var claims = ClaimAccess.fromConfig(getConfig(), getLogger());
            var service = new FlightService(this, claims);
            if (!current(startup)) return;
            playtime = ranks;
            claimAccess = claims;
            flight = service;
            database = new DatabaseWorker();
            // Storage recovery precedes every accepted command or settlement in this worker's FIFO.
            var opening = database.openAndRecover(configPath.resolveSibling("flycredit.db"));
            FlyCreditCommands commands = new FlyCreditCommands(this);
            for (String name : List.of("flycredit", "flycreditinfo", "flycreditadd")) {
                var registered = Objects.requireNonNull(getCommand(name));
                if (!current(startup)) return;
                registered.setExecutor(commands);
                registered.setTabCompleter(commands);
            }
            for (Listener listener : List.of(service, commands, service.landings())) {
                if (!current(startup)) return;
                manager.registerEvents(listener, this);
            }
            for (Player player : List.copyOf(getServer().getOnlinePlayers())) {
                if (!current(startup)) return;
                service.restorePlayer(player);
            }
            if (!current(startup)) return;
            manager.registerEvents(this, this);
            if (!current(startup)) return;
            getServer().getScheduler().runTaskTimer(this, currentTask(startup, service::tick), 1L, 1L);
            if (!current(startup)) return;
            getServer().getScheduler().runTaskTimer(this, currentTask(startup, observations::tick), 40L, 20L);
            if (!current(startup)) return;
            String transfers = groups.isEmpty()
                    ? "Transfers are disabled. Set transfer.allowed-recipient-groups to enable /flycredit give."
                    : "Recipient groups: " + groups + " (" + mode + ").";
            List<String> guestTypes = claims.guestTypeIds();
            String access = guestTypes.isEmpty() ? "Only claim owners can fly."
                    : "Guests need one of these personal claim trust types: " + String.join(", ", guestTypes) + ".";
            opening.whenComplete((recovered, error) -> {
                if (!current(startup)) return;
                if (error != null) {
                    getLogger().log(Level.SEVERE, "Could not open and recover FlyCredit storage.", causeOf(error));
                    onMain(() -> { if (generation == startup) failClosed(error); });
                } else {
                    if (recovered > 0) getLogger().info("Recovered interrupted flight sessions: " + recovered);
                    getLogger().info("FlyCredit enabled. " + access + " " + transfers);
                }
            });
        } catch (Exception | LinkageError ex) {
            if (!current(startup)) return;
            getLogger().log(Level.SEVERE, "FlyCredit startup failed. Flight has not been enabled.", ex);
            getServer().getPluginManager().disablePlugin(this);
        }
    }
    static void requireDependencies(PluginManager manager) {
        for (String name : List.of("GriefDefender", "LuckPerms", "PlayTimeManager")) {
            var dependency = manager.getPlugin(name);
            if (dependency == null || !dependency.isEnabled()) {
                throw new IllegalStateException(name + " is "
                        + (dependency == null ? "missing" : "disabled")
                        + ". FlyCredit cannot start the database or enable flight. Check the first error from "
                        + name + " in the server log.");
            }
        }
    }
    @Override public void onDisable() {
        long shutdown = ++generation;
        stopping = true;
        var writer = database;
        try { if (flight != null) flight.stopAll(true); }
        finally {
            if (writer != null) {
                try {
                    writer.close();
                    if (database == writer) database = null;
                } catch (Exception ex) {
                    getLogger().log(Level.SEVERE, "Database shutdown did not finish. Reservations will be recovered on the next startup.", ex);
                }
            }
            if (generation == shutdown) {
                flight = null;
                playtime = null;
                claimAccess = null;
                observations = null;
            }
        }
    }
    private boolean current(long expected) { return !stopping && generation == expected; }
    public DatabaseWorker database() { return database; }
    public FlightService flight() { return flight; }
    public PlayTimeHook playtime() { return playtime; }
    ClaimAccess claimAccess() { return claimAccess; }
    private Runnable currentTask(long scheduledGeneration, Runnable task) {
        return () -> {
            if (!current(scheduledGeneration)) return;
            try { task.run(); } catch (Exception | LinkageError ex) {
                if (current(scheduledGeneration)) failClosed(ex);
            }
        };
    }
    public void onMain(Runnable task) {
        long scheduledGeneration = generation;
        if (!isEnabled() || stopping) return;
        try { getServer().getScheduler().runTask(this, currentTask(scheduledGeneration, task)); }
        catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { /* Stopping; outstanding reserves recover at boot. */ }
    }
    public <T> void persist(DatabaseWorker.Operation<T> op) {
        long owner = generation;
        database.critical(op).whenComplete((result, error) -> {
            if (error != null) {
                getLogger().log(Level.SEVERE, "FlyCredit could not save pending changes.", error);
                onMain(() -> { if (current(owner)) failClosed(error); });
            }
        });
    }
    @Override public void message(CommandSender sender, String key, Object... arguments) {
        Chat.notice(sender, key, arguments);
    }
    public void report(CommandSender sender, Throwable error) {
        Throwable cause = causeOf(error);
        if (cause instanceof CreditException expected) {
            message(sender, expected.key(), expected.arguments());
            return;
        }
        try { message(sender, "error.unexpected"); }
        catch (RuntimeException | LinkageError chatError) {
            if (chatError != cause) cause.addSuppressed(chatError);
        } finally { failClosed(cause); }
    }
    static Throwable causeOf(Throwable error) {
        while (error.getCause() != null && (error instanceof CompletionException || error instanceof ExecutionException))
            error = error.getCause();
        return error;
    }
    public void failClosed(Throwable error) {
        if (failed) return;
        failed = true;
        getLogger().log(Level.SEVERE, "Stopping FlyCredit to protect account balances. Check the database and plugin dependencies.", error);
        if (!stopping) getServer().getPluginManager().disablePlugin(this);
    }
    public org.bukkit.boss.BossBar createFlightBar() {
        return getServer().createBossBar("FlyCredit", org.bukkit.boss.BarColor.GREEN, org.bukkit.boss.BarStyle.SEGMENTED_10);
    }
    public Player onlinePlayer(UUID id) { return getServer().getPlayer(id); }
    public void dependencyLost() { getServer().getPluginManager().disablePlugin(this); }
    public void observe(Player p) {
        if (observations != null) observations.add(p);
    }
    @EventHandler public void join(PlayerJoinEvent e) {
        // The shared sampler retries missing PTM data during the next full pass.
        observe(e.getPlayer());
    }
    @EventHandler public void quit(PlayerQuitEvent e) {
        if (observations != null) observations.remove(e.getPlayer());
    }
}
