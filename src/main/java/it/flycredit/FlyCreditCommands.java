package it.flycredit;

import it.flycredit.core.*;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandSendEvent;
import java.util.*;

public final class FlyCreditCommands implements TabExecutor, Listener {
    private final FlyCreditPlugin plugin;
    private final Set<UUID> pendingGifts = new HashSet<>();
    private final Map<Player, Long> lastCommand = new WeakHashMap<>();
    public FlyCreditCommands(FlyCreditPlugin plugin) { this.plugin = plugin; }
    private Player player(CommandSender sender) {
        if (!(sender instanceof Player p)) throw new CreditException("command.playerOnly");
        return p;
    }
    private boolean offersGifts(CommandSender sender) {
        if (!(sender instanceof Player) || !sender.hasPermission("flycredit.pay")) return false;
        var ranks = plugin.playtime();
        return ranks != null && !ranks.recipientGroups().isEmpty();
    }
    private boolean offersStop(Player player) {
        return player.hasPermission("flycredit.use") || plugin.flight().busy(player.getUniqueId());
    }

    // Check the same permissions for canonical commands and aliases, before giving usage or cooldown feedback.
    private void checkAccess(CommandSender sender, String action, int arguments, boolean duration) {
        String permission = switch (action) {
            case "add", "diagnostics" -> "flycredit.admin";
            case "info" -> arguments > 0 ? "flycredit.admin" : null;
            case "give", "send" -> "flycredit.pay";
            default -> duration ? "flycredit.use" : null;
        };
        if (duration || action.equals("give") || action.equals("send")) player(sender);
        if (permission != null && !sender.hasPermission(permission)) throw new CreditException("command.permission");
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        try {
            String name = command.getName().toLowerCase(Locale.ROOT);
            String action;
            String[] parameters = args;
            switch (name) {
                case "flycreditinfo" -> action = "info";
                case "flycreditadd" -> action = "add";
                case "flycredit" -> {
                    action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
                    if (args.length > 0) parameters = Arrays.copyOfRange(args, 1, args.length);
                }
                default -> { return false; }
            }
            boolean duration = !action.isEmpty() && "0123456789+-.,".indexOf(action.charAt(0)) >= 0;
            checkAccess(sender, action, parameters.length, duration);
            boolean stopping = parameters.length == 0 && (action.equals("off") || action.equals("stop"));
            if (sender instanceof Player p && !stopping) {
                long now = System.nanoTime();
                Long last = lastCommand.get(p);
                if (last != null && now - last < 250_000_000L) throw new CreditException("command.cooldown");
                lastCommand.put(p, now);
            }
            if (duration) {
                String invokedName = label.substring(label.lastIndexOf(':') + 1);
                if (parameters.length != 0 || !invokedName.equalsIgnoreCase("flycredit")) throw new CreditException("usage.reserve");
                Player p = player(sender);
                long amount = Amounts.minutes(action);
                if (plugin.flight().active(p.getUniqueId())) throw new CreditException("flight.finishFirst", "/flycredit off");
                plugin.flight().start(p, amount);
                return true;
            }
            switch (action) {
                case "help" -> { arity(parameters, 0, 0, "usage.help"); help(sender); }
                case "info" -> {
                    arity(parameters, 0, 1, sender instanceof Player ? "usage.infoAny" : "usage.inspect");
                    info(sender, parameters.length == 0 ? null : parameters[0]);
                }
                case "off", "stop" -> {
                    arity(parameters, 0, 0, "usage.off");
                    plugin.flight().stopManually(player(sender));
                }
                case "give", "send" -> {
                    arity(parameters, 2, 2, "usage.give");
                    give(player(sender), parameters[0], Amounts.minutes(parameters[1]));
                }
                case "add" -> {
                    arity(parameters, 2, 2, "usage.add");
                    addCredit(sender, parameters[0], parameters[1]);
                }
                case "diagnostics" -> { arity(parameters, 0, 0, "usage.diagnostics"); diagnostics(sender); }
                default -> plugin.message(sender, parameters.length == 0 ? "command.unknownOrDuration" : "command.unknown", "/flycredit help");
            }
        } catch (CreditException ex) { plugin.message(sender, ex.key(), ex.arguments()); }
        catch (Exception | LinkageError ex) { plugin.report(sender, ex); }
        return true;
    }

    private void arity(String[] args, int min, int max, String usageKey) {
        if (args.length < min || args.length > max) throw new CreditException(usageKey);
    }

    private void help(CommandSender sender) {
        var panel = new Chat.Panel(sender, "FlyCredit");
        boolean admin = sender.hasPermission("flycredit.admin");
        if (sender instanceof Player player) {
            if (sender.hasPermission("flycredit.use")) {
                panel.command("usage.reserve", "help.flight");
            }
            if (offersStop(player)) panel.command("usage.off", "help.off");
            if (admin) panel.command("usage.infoAny", "help.infoAny");
            else panel.command("usage.info", "help.info");
            if (offersGifts(sender)) panel.command("usage.give", "help.give");
        } else if (admin) {
            panel.command("usage.inspect", "help.inspect");
        }
        if (admin) {
            panel.command("usage.add", "help.add");
            panel.command("usage.diagnostics", "help.diagnostics");
        }
        panel.command("usage.help", "help.help");
        panel.send();
    }
    private record Target(UUID id, String offlineName) {
        UUID resolve(CreditStore store) throws java.sql.SQLException {
            if (offlineName == null) return id;
            Optional<UUID> stored = store.findName(offlineName);
            if (id == null) return stored.orElseThrow(() -> new CreditException("account.unknown"));
            if (stored.isPresent() && !id.equals(stored.get())) throw new CreditException("account.ambiguous");
            return id;
        }
    }

    private Target identify(String text) {
        if (text == null || text.isBlank()) throw new CreditException("account.unknown");
        try {
            UUID id = UUID.fromString(text);
            if (id.toString().equalsIgnoreCase(text)) return new Target(id, null);
        } catch (IllegalArgumentException ignored) {}
        Player player = plugin.getServer().getPlayerExact(text);
        if (player != null) return new Target(player.getUniqueId(), null);
        // Compare cached offline identities with the ledger in the writer queue. Never start a network lookup.
        OfflinePlayer cached = plugin.getServer().getOfflinePlayerIfCached(text);
        return new Target(cached == null ? null : cached.getUniqueId(), text);
    }
    private CommandSender currentSender(CommandSender sender) {
        return sender instanceof Player p ? plugin.getServer().getPlayer(p.getUniqueId()) : sender;
    }
    private void reportTo(CommandSender current, Throwable error) {
        if (current != null) plugin.report(current, error);
        else if (!(FlyCreditPlugin.causeOf(error) instanceof CreditException)) plugin.failClosed(error);
    }
    private boolean canReply(CommandSender viewer, boolean admin, Throwable error) {
        if (viewer == null || (admin && !viewer.hasPermission("flycredit.admin"))) {
            try {
                if (viewer != null) plugin.message(viewer, "command.permission");
            } finally { if (error != null) reportTo(null, error); }
            return false;
        }
        if (error == null) return true;
        reportTo(viewer, error);
        return false;
    }
    private boolean currentReply(DatabaseWorker writer, Throwable error) {
        if (plugin.database() == writer) return true;
        if (error != null) {
            Throwable cause = FlyCreditPlugin.causeOf(error);
            if (!(cause instanceof CreditException))
                plugin.getLogger().log(java.util.logging.Level.SEVERE, "An operation on the previous FlyCredit database failed.", cause);
        }
        return false;
    }
    private record AccountInfo(UUID id, CreditStore.FlightStats stats) {}
    private void info(CommandSender sender, String target) {
        if (target == null && !(sender instanceof Player)) throw new CreditException("usage.inspect");
        DatabaseWorker writer = plugin.database();
        Target selected = target == null ? new Target(((Player) sender).getUniqueId(), null) : identify(target);
        UUID known = selected.id();
        currentWriter(writer);
        // An old name can belong to an active player. Capture the meter before later commands can change it.
        var live = known == null ? null : plugin.flight().usageSnapshot(known);
        var active = known == null ? plugin.flight().usageSnapshots() : Map.<UUID, CreditStore.Checkpoint>of();
        currentWriter(writer).submit(store -> {
            UUID id = selected.resolve(store);
            return new AccountInfo(id, store.flightStats(id, known == null ? active.get(id) : live));
        }).whenComplete((account, error) -> plugin.onMain(() -> {
            if (!currentReply(writer, error)) return;
            CommandSender viewer = currentSender(sender);
            if (!canReply(viewer, target != null, error)) return;
            var stats = account.stats();
            Chat.Panel panel;
            if (target == null) {
                panel = new Chat.Panel(viewer, "FlyCredit", "account.title");
            } else {
                Player online = plugin.getServer().getPlayer(account.id());
                String accountName = online == null ? stats.name() : online.getName();
                panel = new Chat.Panel(viewer, "FlyCredit", "account.target", accountName == null ? target : accountName);
            }
            panel.field("account.available", Amounts.format(stats.available()));
            panel.field("account.used", Amounts.format(stats.used()));
            if (target != null && (currentSender(sender) != viewer || !canReply(viewer, true, null))) return;
            panel.send();
        }));
    }
    private DatabaseWorker currentWriter(DatabaseWorker writer) {
        if (writer == null || plugin.database() != writer) throw new CreditException("error.busy");
        return writer;
    }
    private void addCredit(CommandSender sender, String target, String text) {
        long millis = Amounts.minutes(text);
        String actor = sender instanceof Player p ? p.getUniqueId().toString() : "CONSOLE";
        DatabaseWorker writer = plugin.database();
        Target selected = identify(target);
        if (currentSender(sender) != sender || !sender.hasPermission("flycredit.admin"))
            throw new CreditException("command.permission");
        // An offline name lookup and its award occupy one position in the writer's queue, even during shutdown.
        currentWriter(writer).submit(s -> s.addCredit(selected.resolve(s), millis, actor))
                .whenComplete((a, ex) -> plugin.onMain(() -> {
                    if (!currentReply(writer, ex)) return;
                    CommandSender viewer = currentSender(sender);
                    if (ex != null) { canReply(viewer, true, ex); return; }
                    boolean adminReply = viewer != null && viewer.hasPermission("flycredit.admin");
                    if (adminReply)
                        plugin.message(viewer, "account.balanceChanged", target, Amounts.format(millis), Amounts.format(a.available()));
                    Player recipient = plugin.getServer().getPlayer(a.uuid());
                    if (recipient != null && (!adminReply || recipient != viewer)) plugin.message(recipient, "account.yourBalance",
                            Amounts.format(millis), Amounts.format(a.available()));
                }));
    }
    private void give(Player from, String targetName, long millis) {
        var ranks = plugin.playtime();
        if (ranks == null) throw new CreditException("error.busy");
        Set<String> groups = ranks.recipientGroups();
        if (groups.isEmpty()) throw new CreditException("transfer.disabled");
        DatabaseWorker writer = plugin.database();
        Player to = plugin.getServer().getPlayerExact(targetName);
        if (to == null || !from.canSee(to)) throw new CreditException("transfer.offline");
        if (from.getUniqueId().equals(to.getUniqueId())) throw new CreditException("transfer.self");
        if (!ranks.canReceive(to)) throw new CreditException("transfer.group");
        UUID sender = from.getUniqueId(), recipient = to.getUniqueId();
        String senderName = from.getName(), recipientName = to.getName();
        // Rank providers may synchronously change visibility, permissions or the connection.
        if (!from.isOnline() || !from.hasPermission("flycredit.pay") || plugin.getServer().getPlayer(sender) != from)
            throw new CreditException("command.permission");
        if (!to.isOnline() || !from.canSee(to) || plugin.getServer().getPlayer(recipient) != to)
            throw new CreditException("transfer.offline");
        currentWriter(writer);
        if (plugin.playtime() != ranks) throw new CreditException("error.busy");
        if (!pendingGifts.add(sender)) throw new CreditException("transfer.pending");
        // The rank assigned by PTM is evaluated through LuckPerms at command acceptance.
        writer.submit(s -> { s.transfer(sender, recipient, millis); return null; })
                .whenComplete((unused, ex) -> plugin.onMain(() -> {
                    pendingGifts.remove(sender);
                    if (!currentReply(writer, ex)) return;
                    Player currentSender = plugin.getServer().getPlayer(sender);
                    if (ex != null) { reportTo(currentSender, ex); return; }
                    String duration = Amounts.format(millis);
                    if (currentSender != null) plugin.message(currentSender, "transfer.sent", recipientName, duration);
                    Player currentRecipient = plugin.getServer().getPlayer(recipient);
                    if (currentRecipient != null) plugin.message(currentRecipient, "transfer.received", senderName, duration);
                }));
    }
    private void diagnostics(CommandSender sender) {
        var ranks = plugin.playtime();
        var claims = plugin.claimAccess();
        if (ranks == null || claims == null) throw new CreditException("error.busy");
        var panel = new Chat.Panel(sender, "FlyCredit", "diagnostics.title");
        panel.detail("diagnostics.server", plugin.getServer().getVersion(), System.getProperty("java.version"));
        for (String name : List.of("GriefDefender", "LuckPerms", "PlayTimeManager")) {
            var dependency = plugin.getServer().getPluginManager().getPlugin(name);
            if (dependency == null) panel.detail("diagnostics.missing", name);
            else panel.detail(dependency.isEnabled() ? "diagnostics.enabled" : "diagnostics.disabled",
                    name, dependency.getPluginMeta().getVersion());
        }
        List<String> guestTypes = claims.guestTypeIds();
        if (guestTypes.isEmpty()) panel.detail("diagnostics.ownersOnly");
        else panel.detail("diagnostics.guestTypes", String.join(", ", guestTypes));
        Set<String> groups = ranks.recipientGroups();
        if (groups.isEmpty()) {
            panel.detail("diagnostics.transfersOff");
        } else {
            String mode = ranks.inheritedRecipients()
                    ? "diagnostics.inherited" : "diagnostics.direct";
            panel.detail("diagnostics.groups", String.join(", ", groups), panel.language().text(mode));
            if (sender instanceof Player p) {
                panel.detail(ranks.canReceive(p) ? "diagnostics.canReceive" : "diagnostics.cannotReceive");
            }
        }
        if (!sender.hasPermission("flycredit.admin")) throw new CreditException("command.permission");
        if (plugin.playtime() != ranks || plugin.claimAccess() != claims) throw new CreditException("error.busy");
        panel.send();
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void commandList(PlayerCommandSendEvent event) {
        event.getCommands().removeIf(name -> {
            String normalized = name.toLowerCase(Locale.ROOT);
            return normalized.startsWith("flycredit:")
                    || normalized.equals("flycreditadd") || normalized.equals("flycreditinfo");
        });
    }
    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> choices = new ArrayList<>();
        boolean admin = sender.hasPermission("flycredit.admin");
        String name = command.getName().toLowerCase(Locale.ROOT);
        String action = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        if (name.equals("flycredit")) {
            if (args.length <= 1) {
                choices.add("help");
                if (sender instanceof Player || admin) choices.add("info");
                if (sender instanceof Player player && offersStop(player)) choices.add("off");
                if (offersGifts(sender)) choices.add("give");
                if (admin) choices.addAll(List.of("add", "diagnostics"));
            } else if (args.length == 2) {
                if ((action.equals("give") || action.equals("send")) && offersGifts(sender)) {
                    return playerNames(sender, true, prefix);
                } else if (admin && (action.equals("info") || action.equals("add"))) {
                    return playerNames(sender, false, prefix);
                }
            }
        } else if (admin && args.length == 1 && Set.of("flycreditadd", "flycreditinfo").contains(name)) {
            return playerNames(sender, false, prefix);
        }
        return choices.stream().filter(x -> x.toLowerCase(Locale.ROOT).startsWith(prefix)).sorted().toList();
    }
    private List<String> playerNames(CommandSender sender, boolean gift, String prefix) {
        // Bukkit exposes a live view. Detach matching names before querying visibility or ranks.
        var candidates = plugin.getServer().getOnlinePlayers().stream()
                .filter(p -> prefix.isEmpty() || p.getName().regionMatches(true, 0, prefix, 0, prefix.length()))
                .toList();
        var ranks = plugin.playtime();
        if (gift && sender instanceof Player viewer) {
            if (ranks == null) return List.of();
            candidates = candidates.stream().filter(p -> p != viewer && viewer.canSee(p))
                    .filter(p -> plugin.playtime() == ranks && ranks.canReceive(p)).toList();
        }
        // A later rank lookup may have disconnected or hidden an earlier candidate.
        List<String> names = candidates.stream().filter(Player::isOnline)
                .filter(p -> !(sender instanceof Player viewer) || viewer.canSee(p))
                .map(Player::getName).sorted().toList();
        if (gift && (plugin.playtime() != ranks || !sender.hasPermission("flycredit.pay"))) return List.of();
        return gift || sender.hasPermission("flycredit.admin") ? names : List.of();
    }
}
