package it.flycredit.integration;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.metadata.types.InheritanceOriginMetadata;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.context.DefaultContextKeys;
import net.luckperms.api.query.Flag;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.*;
import java.util.logging.Logger;

/** Public PTM methods verified against TheGaBr0/PlayTimeManager 3.6.6. No database writes to PTM. */
public final class PlayTimeHook {
    private final Plugin ptm;
    private final LuckPerms luckPerms;
    private final Set<String> recipientGroups;
    private final boolean inherited;
    private Object onlineUsers;
    private Method getUser;
    private Method getPlaytime;
    private final Logger logger;
    private boolean warned;
    private boolean rankUnavailable;

    public PlayTimeHook(Plugin ptm, Set<String> groups, boolean inherited, Logger logger) throws ReflectiveOperationException {
        this.ptm = Objects.requireNonNull(ptm, "PlayTimeManager is missing.");
        this.logger = logger;
        recipientGroups = Collections.unmodifiableSortedSet(new TreeSet<>(groups));
        this.inherited = inherited;
        // Stable public LuckPerms API; PTM continues to assign and revoke its rank groups.
        luckPerms = LuckPermsProvider.get();
        try {
            ClassLoader loader = ptm.getClass().getClassLoader();
            Class<?> manager = Class.forName("me.thegabro.playtimemanager.Users.OnlineUsersManager", true, loader);
            onlineUsers = manager.getMethod("getInstance").invoke(null);
            getUser = manager.getMethod("getOnlineUserByUUID", String.class);
            getPlaytime = Class.forName("me.thegabro.playtimemanager.Users.OnlineUser", true, loader).getMethod("getPlaytime");
        } catch (ReflectiveOperationException | LinkageError ex) {
            logger.warning("Playtime data is unavailable in this version of PlayTimeManager. Group checks are still active.");
        }
    }
    public Set<String> recipientGroups() { return recipientGroups; }
    public boolean inheritedRecipients() { return inherited; }

    public boolean canReceive(Player player) {
        if (recipientGroups.isEmpty() || !ptm.isEnabled()) return false;
        try {
            User user = luckPerms.getUserManager().getUser(player.getUniqueId());
            boolean eligible = user != null && allowed(user, recipientGroups, inherited);
            rankUnavailable = false;
            return eligible;
        } catch (RuntimeException | LinkageError ex) {
            if (!rankUnavailable) {
                rankUnavailable = true;
                logger.log(java.util.logging.Level.WARNING, "Could not verify gift eligibility with LuckPerms.", ex);
            }
            return false;
        }
    }
    static boolean allowed(User user, Set<String> recipientGroups, boolean inherited) {
        var options = user.getQueryOptions();
        Set<String> candidates = recipientGroups;
        if (!inherited) {
            Set<String> direct = new HashSet<>();
            boolean globalServer = options.flag(Flag.APPLY_INHERITANCE_NODES_WITHOUT_SERVER_CONTEXT);
            boolean globalWorld = options.flag(Flag.APPLY_INHERITANCE_NODES_WITHOUT_WORLD_CONTEXT);
            // Resolve the user's own assignments with LuckPerms' contextual rules, without traversing parents.
            var directQuery = options.toBuilder().flag(Flag.RESOLVE_INHERITANCE, false)
                    .flag(Flag.INCLUDE_NODES_WITHOUT_SERVER_CONTEXT, globalServer)
                    .flag(Flag.INCLUDE_NODES_WITHOUT_WORLD_CONTEXT, globalWorld).build();
            Set<InheritanceNode> ownNodes = null;
            for (var node : user.resolveInheritedNodes(NodeType.INHERITANCE, directQuery)) {
                String group = node.getGroupName().toLowerCase(Locale.ROOT);
                if (!recipientGroups.contains(group) || direct.contains(group) || !node.getValue() || node.hasExpired()) continue;
                var context = node.getContexts();
                if ((!globalServer && !context.containsKey(DefaultContextKeys.SERVER_KEY))
                        || (!globalWorld && !context.containsKey(DefaultContextKeys.WORLD_KEY))
                        || !options.satisfies(context)) continue;
                var origin = node.getMetadata(InheritanceOriginMetadata.KEY);
                if (origin.isPresent()) {
                    if (!origin.get().wasInherited(user.getIdentifier())) direct.add(group);
                } else {
                    if (ownNodes == null) ownNodes = new HashSet<>(user.getNodes(NodeType.INHERITANCE));
                    if (ownNodes.contains(node)) direct.add(group);
                }
                if (direct.size() == recipientGroups.size()) break;
            }
            if (direct.isEmpty()) return false;
            candidates = direct;
        }
        for (var group : user.getInheritedGroups(options)) {
            if (candidates.contains(group.getName().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /** Must be called on the server thread: PTM reads player statistics. */
    public Long playtimeTicks(Player player) {
        if (!ptm.isEnabled() || getPlaytime == null || onlineUsers == null) return null;
        try {
            Object user = getUser.invoke(onlineUsers, player.getUniqueId().toString());
            if (user == null) return null;
            long ticks = ((Number) getPlaytime.invoke(user)).longValue();
            return ticks >= 0 ? ticks : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            if (!warned) { warned = true; logger.warning("Could not read the PlayTimeManager playtime snapshot: " + ex.getMessage()); }
            return null;
        }
    }
}
