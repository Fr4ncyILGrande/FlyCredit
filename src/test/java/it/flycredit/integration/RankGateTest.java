package it.flycredit.integration;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.model.user.UserManager;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.mockito.MockMakers;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.luckperms.api.context.ImmutableContextSet;
import net.luckperms.api.model.user.User;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.query.QueryOptions;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RankGateTest {
    private final Set<String> allowed = Set.of("builder", "veteran");
    private User user(String group, boolean expired, boolean contextMatches) {
        User user = mock(User.class);
        InheritanceNode node = mock(InheritanceNode.class);
        ImmutableContextSet context = mock(ImmutableContextSet.class);
        ImmutableContextSet current = mock(ImmutableContextSet.class);
        QueryOptions query = mock(QueryOptions.class);
        when(user.getQueryOptions()).thenReturn(query);
        Group effective = mock(Group.class);
        when(effective.getName()).thenReturn(group);
        when(user.getInheritedGroups(query)).thenReturn(List.of(effective));
        when(query.context()).thenReturn(current);
        when(query.flag(any())).thenReturn(true);
        when(query.satisfies(context)).thenReturn(contextMatches);
        var builder = mock(QueryOptions.Builder.class, RETURNS_SELF);
        var direct = mock(QueryOptions.class);
        when(query.toBuilder()).thenReturn(builder);
        when(builder.build()).thenReturn(direct);
        when(user.resolveInheritedNodes(NodeType.INHERITANCE, direct)).thenReturn(List.of(node));
        when(user.getNodes(NodeType.INHERITANCE)).thenReturn(List.of(node));
        when(node.getValue()).thenReturn(true);
        when(node.getGroupName()).thenReturn(group);
        when(node.hasExpired()).thenReturn(expired);
        when(node.getContexts()).thenReturn(context);
        when(context.isSatisfiedBy(current)).thenReturn(contextMatches);
        return user;
    }
    @Test void checkingSeveralDirectAssignmentsNeedsOnlyOneReadOfTheUsersOwnNodes() {
        User user = user("builder", false, true);
        var query = user.getQueryOptions();
        var direct = query.toBuilder().build();
        var original = user.getNodes(NodeType.INHERITANCE).iterator().next();
        var entries = new ArrayList<InheritanceNode>();
        var context = original.getContexts();
        for (int i = 0; i < 25; i++) {
            var node = mock(InheritanceNode.class);
            when(node.getGroupName()).thenReturn(i % 2 == 0 ? "veteran" : "builder");
            when(node.getValue()).thenReturn(true);
            when(node.getContexts()).thenReturn(context);
            entries.add(node);
        }
        when(user.resolveInheritedNodes(NodeType.INHERITANCE, direct)).thenReturn(entries);
        when(user.getNodes(NodeType.INHERITANCE)).thenReturn(entries);
        clearInvocations(user);
        assertTrue(PlayTimeHook.allowed(user, allowed, false));
        verify(user, times(1)).getNodes(NodeType.INHERITANCE);
        verify(query, times(2)).satisfies(context);
    }

    @Test void temporaryRankFailureDeniesGiftsAndRecoversOnTheNextSuccessfulLookup() throws Exception {
        var api = mock(LuckPerms.class);
        var users = mock(UserManager.class);
        var ptm = mock(Plugin.class);
        var player = mock(Player.class);
        UUID id = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id); when(ptm.isEnabled()).thenReturn(true);
        when(api.getUserManager()).thenReturn(users);
        var active = user("builder", false, true);
        var unavailable = new IllegalStateException("temporarily unavailable");
        when(users.getUser(id)).thenThrow(unavailable).thenThrow(unavailable).thenReturn(active).thenThrow(unavailable);
        var logger = mock(Logger.class);
        try (var provider = mockStatic(LuckPermsProvider.class, withSettings().mockMaker(MockMakers.INLINE))) {
            provider.when(LuckPermsProvider::get).thenReturn(api);
            var ranks = new PlayTimeHook(ptm, allowed, false, logger);
            assertFalse(ranks.canReceive(player)); assertFalse(ranks.canReceive(player));
            assertTrue(ranks.canReceive(player)); assertFalse(ranks.canReceive(player));
            verify(logger, times(2)).log(eq(Level.WARNING), anyString(), same(unavailable));
        }
    }

    @Test void onlyConfiguredDirectGroupsAreAllowed() {
        assertTrue(PlayTimeHook.allowed(user("builder", false, true), allowed, false));
        assertTrue(PlayTimeHook.allowed(user("VETERAN", false, true), allowed, false));
        assertFalse(PlayTimeHook.allowed(user("admin", false, true), allowed, false));
        assertFalse(PlayTimeHook.allowed(user("default", false, true), allowed, false));
    }
    @Test void expiredAndWrongContextGroupsAreDenied() {
        assertFalse(PlayTimeHook.allowed(user("veteran", true, true), allowed, false));
        assertFalse(PlayTimeHook.allowed(user("veteran", false, false), allowed, false));
    }
    @Test void inheritedRankDoesNotAdmitOtherDirectRanksByDefault() {
        User u = user("staff", false, true);
        assertFalse(PlayTimeHook.allowed(u, allowed, false));
        Group inherited = mock(Group.class);
        when(inherited.getName()).thenReturn("builder");
        when(u.getInheritedGroups(any())).thenReturn(List.of(inherited));
        assertFalse(PlayTimeHook.allowed(u, allowed, false));
        assertTrue(PlayTimeHook.allowed(u, allowed, true));
    }
    @Test void rawParentNodeCannotOverrideEffectiveContextualMembership() {
        User u = user("veteran", false, true);
        when(u.getInheritedGroups(any())).thenReturn(List.of());
        assertFalse(PlayTimeHook.allowed(u, allowed, false));
        assertFalse(PlayTimeHook.allowed(u, allowed, true));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"APPLY_INHERITANCE_NODES_WITHOUT_WORLD_CONTEXT,world",
            "APPLY_INHERITANCE_NODES_WITHOUT_SERVER_CONTEXT,server"})
    void aGlobalDirectAssignmentMustApplyInTheActiveContextEvenIfTheGroupIsAlsoInherited(
            net.luckperms.api.query.Flag flag, String contextKey) {
        User user = user("veteran", false, true);
        when(user.getQueryOptions().flag(flag)).thenReturn(false);
        assertFalse(PlayTimeHook.allowed(user, allowed, false));
        assertTrue(PlayTimeHook.allowed(user, allowed, true));
        var node = user.getNodes(NodeType.INHERITANCE).iterator().next();
        when(node.getContexts().containsKey(contextKey)).thenReturn(true);
        assertTrue(PlayTimeHook.allowed(user, allowed, false));
    }

    @Test void theGroupMustHaveAnApplicableDirectNodeUnderTheServersOwnContextRules() {
        User user = user("veteran", false, true);
        var builder = user.getQueryOptions().toBuilder();
        when(user.resolveInheritedNodes(NodeType.INHERITANCE, builder.build())).thenReturn(List.of());
        assertFalse(PlayTimeHook.allowed(user, allowed, false));
        assertTrue(PlayTimeHook.allowed(user, allowed, true));
        verify(builder).flag(net.luckperms.api.query.Flag.RESOLVE_INHERITANCE, false);
    }

    @Test void resolvedNodesFromOtherHoldersNeverCountAsDirectAssignments() {
        User user = user("veteran", false, true);
        var node = user.getNodes(NodeType.INHERITANCE).iterator().next();
        var origin = mock(net.luckperms.api.node.metadata.types.InheritanceOriginMetadata.class);
        var identity = mock(net.luckperms.api.model.PermissionHolder.Identifier.class);
        when(user.getIdentifier()).thenReturn(identity);
        when(origin.wasInherited(identity)).thenReturn(true);
        when(node.getMetadata(net.luckperms.api.node.metadata.types.InheritanceOriginMetadata.KEY))
                .thenReturn(Optional.of(origin));
        assertFalse(PlayTimeHook.allowed(user, allowed, false));
        when(node.getMetadata(net.luckperms.api.node.metadata.types.InheritanceOriginMetadata.KEY))
                .thenReturn(Optional.empty());
        when(user.getNodes(NodeType.INHERITANCE)).thenReturn(List.of());
        assertFalse(PlayTimeHook.allowed(user, allowed, false));
        assertTrue(PlayTimeHook.allowed(user, allowed, true));
    }
}
